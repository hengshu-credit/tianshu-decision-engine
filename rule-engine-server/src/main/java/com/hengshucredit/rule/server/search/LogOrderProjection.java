package com.hengshucredit.rule.server.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 业务单号只从已留存的根执行入参或实际实验组请求键取得，模块通过同一项目的执行追踪关联。 */
final class LogOrderProjection {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> INPUT_KEYS = List.of("request_id", "orderNo", "requestId",
            "applyNo", "applicationNo", "loanNo");
    // 已排队但尚未领取的记录在首次发送时会读取新字段。
    // 已领取的记录还需递增外部版本号，避免迟到的旧批次覆盖新内容。
    private static final String REQUEUE =
            " SET es_revision=es_revision+1,es_attempts=0,es_due_at=CURRENT_TIMESTAMP(6) WHERE ";
    private static final String CLAIMED_OR_DELIVERED = " AND (es_due_at IS NULL OR es_attempts>0)";
    private final JdbcTemplate jdbc;

    /**
     * 通过执行与实验记录关联日志的订单号检索字段。
     *
     * @param jdbc 查询日志原始记录的数据库入口
     */
    LogOrderProjection(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /**
     * 只从原始输入的根属性提取非空文本或整数订单号，保留原大小写。
     *
     * @param input 执行输入的 JSON 文本
     * @return 不超过 256 字符的订单号，无合法值时为 null
     */
    static String orderNumber(String input) {
        if (input == null || input.isBlank()) return null;
        try {
            JsonNode params = JSON.readTree(input);
            if (params == null || !params.isObject()) return null;
            for (String key : INPUT_KEYS) {
                JsonNode value = params.path(key);
                if (!value.isTextual() && !value.isIntegralNumber()) continue;
                String order = value.asText();
                if (!order.isBlank() && order.length() <= 256) return order;
            }
        } catch (IOException ignored) {
            // Older or truncated audit inputs remain available as recorded.
        }
        return null;
    }

    /**
     * 从根执行日志中领取的订单关联信息，用新旧单号判断是否重新投递下游日志。
     *
     * @param id 执行记录主键
     * @param time 执行日志创建时间
     * @param trace 根执行追踪号
     * @param project 实际执行项目主键
     * @param source 请求来源类型
     * @param previous 此前保存的检索单号
     * @param order 本次从输入提取的业务单号
     */
    private record Root(long id, LocalDateTime time, String trace, Long project, String source,
                        String previous, String order) {}
    /**
     * 一条仍需核对关联的实验分组记录，支持早期缺少项目主键的日志。
     *
     * @param id 分组执行记录主键
     * @param trace 子规则执行追踪号
     * @param project 本次实际执行项目主键
     * @param experiment 所属实验主键
     * @param parent 父实验追踪号
     */
    private record Group(long id, String trace, Long project, long experiment, String parent) {}
    /**
     * 唯一确定的实验父请求信息，用于向相关执行与调用日志补充检索维度。
     *
     * @param trace 实验执行追踪号
     * @param requestKey 实验请求键，可作为关联的业务单号
     */
    private record Experiment(String trace, String requestKey) {}
    /**
     * 从同项目根执行记录取得的关联信息，供调用日志沿用订单和实验归属。
     *
     * @param order 已提取的业务单号
     * @param source 根执行的请求来源
     */
    private record Identity(String order, String source) {}

    /**
     * 在独立批次锁读尚未处理的执行记录和实验分组，关联信息变化时重新排队相关日志。
     *
     * @param transaction 管理每批检查与重新排队的事务模板
     */
    void prepare(TransactionTemplate transaction) {
        transaction.executeWithoutResult(status -> {
            var roots = jdbc.query("SELECT id,create_time,trace_id,execution_project_id,source,es_order_no,input_params"
                            + " FROM rule_execution_log WHERE es_order_checked=0 ORDER BY id LIMIT 25 FOR UPDATE SKIP LOCKED",
                    (rs,i) -> new Root(rs.getLong(1), rs.getObject(2, LocalDateTime.class), rs.getString(3),
                            rs.getObject(4, Long.class), rs.getString(5), rs.getString(6), orderNumber(rs.getString(7))));
            for (Root root : roots) {
                jdbc.update("UPDATE rule_execution_log SET es_order_no=?,es_order_checked=1 WHERE id=? AND create_time=?",
                        root.order(), root.id(), root.time());
                if (!Objects.equals(root.previous(), root.order()) || !experiments(root.trace(), root.project(), root.source()).isEmpty()) {
                    jdbc.update("UPDATE rule_execution_log" + REQUEUE + "id=? AND create_time=?" + CLAIMED_OR_DELIVERED,
                            root.id(), root.time());
                    requeueCalls(root.trace(), root.project());
                }
            }
        });
        // The group log and its rule result can commit in either order (also during replay).
        transaction.executeWithoutResult(status -> {
            var groups = jdbc.query("SELECT id,child_trace_id,execution_project_id,experiment_id,experiment_trace_id"
                            + " FROM rule_experiment_execution_log"
                            + " WHERE es_order_checked=0 ORDER BY id LIMIT 25 FOR UPDATE SKIP LOCKED",
                    (rs,i) -> new Group(rs.getLong(1), rs.getString(2), rs.getObject(3, Long.class), rs.getLong(4), rs.getString(5)));
            for (Group group : groups) {
                Long project = group.project() == null ? historicalProject(group) : group.project();
                jdbc.update("UPDATE rule_experiment_execution_log SET execution_project_id=?,es_order_checked=1 WHERE id=?",
                        project, group.id());
                if (group.trace() != null && project != null) {
                    jdbc.update("UPDATE rule_execution_log" + REQUEUE + "trace_id=?"
                                    + " AND execution_project_id=? AND source IN ('EXPERIMENT_LIVE','EXPERIMENT_TEST','EXPERIMENT_PRODUCTION')"
                                    + CLAIMED_OR_DELIVERED, group.trace(), project);
                    requeueCalls(group.trace(), project);
                }
            }
        });
    }

    /**
     * 从实验执行状态和追踪登记核对旧日志的项目归属。
     *
     * @param group 项目归属缺失的实验分组记录
     * @return 唯一确定的项目主键，缺少或冲突时为 null
     */
    private Long historicalProject(Group group) {
        if (group.parent() == null) return null;
        var projects = jdbc.query("SELECT project_id FROM rule_experiment_execution_state WHERE experiment_trace_id=? AND experiment_id=?"
                        + " UNION SELECT COALESCE(project_id,0) FROM rule_trace_registry WHERE trace_id=? AND resource_id=?"
                        + " AND resource_type='EXPERIMENT' AND (project_id IS NOT NULL OR scope_type='G')",
                (rs,i) -> rs.getLong(1), group.parent(), group.experiment(), group.parent(), group.experiment());
        return projects.size() == 1 ? projects.get(0) : null;
    }

    /**
     * 将同项目同一根追踪下已领取或已投递的调用记录重新排队。
     *
     * @param trace 根执行追踪号
     * @param project 归属项目主键
     */
    private void requeueCalls(String trace, Long project) {
        if (trace != null)
            jdbc.update("UPDATE rule_runtime_call_log" + REQUEUE + "es_order_trace_id=? AND project_id <=> ?"
                    + CLAIMED_OR_DELIVERED, trace, project);
    }

    /**
     * 仅当实验来源和项目内的子追踪能唯一定位父请求时关联实验。
     *
     * @param trace 子规则追踪号
     * @param project 归属项目主键
     * @param source 模拟接口来源标识
     * @return 唯一父实验及其请求键，无法确定时为空列表
     */
    private List<Experiment> experiments(String trace, Long project, String source) {
        if (trace == null || project == null || source == null
                || !List.of("EXPERIMENT_LIVE", "EXPERIMENT_TEST", "EXPERIMENT_PRODUCTION").contains(source)) return List.of();
        var links = jdbc.query("SELECT DISTINCT experiment_id,experiment_trace_id,request_key COLLATE utf8mb4_0900_bin FROM rule_experiment_execution_log"
                        + " WHERE child_trace_id=? AND execution_project_id=? AND experiment_trace_id IS NOT NULL LIMIT 2",
                (rs,i) -> new Experiment(rs.getString(2), rs.getString(3)), trace, project);
        // 同一项目有相同子追踪指向两个不同的父单时，保留本行输入订单号。
        return links.size() == 1 ? links : List.of();
    }

    /**
     * 将业务输入订单号及唯一父实验的请求键、追踪号补入执行文档。
     *
     * @param doc 接收检索字段的文档映射
     * @param trace 当前执行追踪号
     * @param project 归属项目主键
     * @param source 模拟接口来源标识
     * @param order 从原始输入提取的订单号
     */
    void execution(Map<String,Object> doc, String trace, Long project, String source, String order) {
        var orders = new LinkedHashSet<String>();
        var traces = new LinkedHashSet<String>();
        if (order != null) orders.add(order);
        for (var group : experiments(trace, project, source)) {
            if (group.trace() != null) traces.add(group.trace());
            if (group.requestKey() != null && !group.requestKey().isBlank()) orders.add(group.requestKey());
        }
        if (!orders.isEmpty()) doc.put("order_no", List.copyOf(orders));
        if (!traces.isEmpty()) doc.put("experiment_trace_id", List.copyOf(traces));
    }

    /**
     * 共享锁读同项目最新一次根执行尝试，将订单和实验信息补到调用文档。
     *
     * @param doc 接收检索字段的文档映射
     * @param root 所属根规则的追踪号
     * @param project 归属项目主键
     */
    void call(Map<String,Object> doc, String root, Long project) {
        if (root == null) return;
        // A new call may commit after prepare() has requeued the existing children but before its
        // root update commits. A locking read waits for that update instead of copying the old key.
        var matches = jdbc.query("SELECT es_order_no,source FROM rule_execution_log WHERE trace_id=? AND execution_project_id <=> ?"
                        + " ORDER BY COALESCE(attempt_no,1) DESC,create_time DESC,id DESC LIMIT 1 FOR SHARE",
                (rs,i) -> new Identity(rs.getString(1), rs.getString(2)), root, project);
        if (!matches.isEmpty()) {
            doc.put("root_trace_id", root);
            execution(doc, root, project, matches.get(0).source(), matches.get(0).order());
        }
    }
}
