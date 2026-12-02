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
    // Already queued, unclaimed rows will load the new projection on their first delivery.
    // A claimed row needs a new external version so that an in-flight old bulk cannot win.
    private static final String REQUEUE =
            " SET es_revision=es_revision+1,es_attempts=0,es_due_at=CURRENT_TIMESTAMP(6) WHERE ";
    private static final String CLAIMED_OR_DELIVERED = " AND (es_due_at IS NULL OR es_attempts>0)";
    private final JdbcTemplate jdbc;

    LogOrderProjection(JdbcTemplate jdbc) { this.jdbc = jdbc; }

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

    private record Root(long id, LocalDateTime time, String trace, Long project, String source,
                        String previous, String order) {}
    private record Group(long id, String trace, Long project, long experiment, String parent) {}
    private record Experiment(String trace, String requestKey) {}
    private record Identity(String order, String source) {}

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

    private Long historicalProject(Group group) {
        if (group.parent() == null) return null;
        var projects = jdbc.query("SELECT project_id FROM rule_experiment_execution_state WHERE experiment_trace_id=? AND experiment_id=?"
                        + " UNION SELECT COALESCE(project_id,0) FROM rule_trace_registry WHERE trace_id=? AND resource_id=?"
                        + " AND resource_type='EXPERIMENT' AND (project_id IS NOT NULL OR scope_type='G')",
                (rs,i) -> rs.getLong(1), group.parent(), group.experiment(), group.parent(), group.experiment());
        return projects.size() == 1 ? projects.get(0) : null;
    }

    private void requeueCalls(String trace, Long project) {
        if (trace != null)
            jdbc.update("UPDATE rule_runtime_call_log" + REQUEUE + "es_order_trace_id=? AND project_id <=> ?"
                    + CLAIMED_OR_DELIVERED, trace, project);
    }

    private List<Experiment> experiments(String trace, Long project, String source) {
        if (trace == null || project == null || source == null
                || !List.of("EXPERIMENT_LIVE", "EXPERIMENT_TEST", "EXPERIMENT_PRODUCTION").contains(source)) return List.of();
        var links = jdbc.query("SELECT DISTINCT experiment_id,experiment_trace_id,request_key COLLATE utf8mb4_0900_bin FROM rule_experiment_execution_log"
                        + " WHERE child_trace_id=? AND execution_project_id=? AND experiment_trace_id IS NOT NULL LIMIT 2",
                (rs,i) -> new Experiment(rs.getString(2), rs.getString(3)), trace, project);
        // 同一项目有相同子追踪指向两个不同的父单时，保留本行输入订单号。
        return links.size() == 1 ? links : List.of();
    }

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
