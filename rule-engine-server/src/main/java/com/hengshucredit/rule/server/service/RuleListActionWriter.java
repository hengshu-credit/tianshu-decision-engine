package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.core.action.ListWriteConfig;
import com.hengshucredit.rule.core.util.MissingValueSemantics;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import javax.sql.DataSource;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 使用独立的单连接写入池，接收回执、名单记录与审计日志在同一事务中提交，避免占用规则查询连接。 */
@Service
public class RuleListActionWriter implements AutoCloseable {
    private final HikariDataSource writePool;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    /**
     * 从主数据源复制连接设置，创建专用写入池并限制数据库等待时间。
     *
     * @param dataSource 用于读取连接配置的业务数据源
     * @throws SQLException 初始化名单写入连接失败
     */
    @org.springframework.beans.factory.annotation.Autowired
    public RuleListActionWriter(DataSource dataSource) throws SQLException {
        HikariConfig config = new HikariConfig();
        dataSource.unwrap(HikariDataSource.class).copyStateTo(config);
        config.setPoolName("rule-list-write"); config.setMaximumPoolSize(1); config.setMinimumIdle(0);
        config.setConnectionTimeout(1000); config.setInitializationFailTimeout(-1);
        config.setRegisterMbeans(false);
        writePool = new HikariDataSource(config);
        jdbc = new JdbcTemplate(writePool); jdbc.setQueryTimeout(5);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(writePool));
        transaction.setTimeout(10);
    }

    /**
     * 直接使用外部管理的写入连接和事务，关闭时不接管连接池生命周期。
     *
     * @param jdbc 查询和写入业务库的JDBC模板
     * @param transaction 控制回执与记录原子写入的事务模板
     */
    RuleListActionWriter(JdbcTemplate jdbc, TransactionTemplate transaction) {
        this.writePool = null; this.jdbc = jdbc; this.transaction = transaction;
    }

    /**
     * 兼容未携带来源规则快照的任务，使用原动作时刻计算有效期。
     *
     * @param taskId 用于防止重复执行的任务标识
     * @param projectId 业务所属项目主键，空值表示全局
     * @param config 写名单动作及其有效期配置
     * @param values 与内容类型一一对应的字段值
     * @param actionTime 原规则动作发生时间，用于计算有效期
     * @return 实际发生变化的记录数
     */
    int write(String taskId, Long projectId, JSONObject config, List<?> values, LocalDateTime actionTime) {
        return write(taskId, projectId, config, values, actionTime, null);
    }

    /**
     * 先按任务标识登记回执，再按主键顺序锁定名单库并逐项写入，同时保存规则与实验归因。
     *
     * @param taskId 用于防止重复执行的任务标识
     * @param projectId 业务所属项目主键，空值表示全局
     * @param config 写名单动作及其有效期配置
     * @param values 与内容类型一一对应的字段值
     * @param actionTime 原规则动作发生时间，用于计算有效期
     * @param rule 可选的规则与实验来源快照
     * @return 实际变更条数，任务已处理时返回零
     */
    int write(String taskId, Long projectId, JSONObject config, List<?> values,
              LocalDateTime actionTime, JSONObject rule) {
        LocalDateTime expires = validateRequest(config, values, actionTime);
        List<Long> ids = config.getJSONArray("listIds").stream().map(id -> ListWriteConfig.positiveLong(id, "名单 ID")).distinct().sorted().toList();
        String rootTraceId = rule == null ? null : rule.getString(rule.containsKey("rootTraceId") ? "rootTraceId" : "traceId");
        String ruleCode = rule == null ? null : rule.getString("code");
        String ruleVersion = rule == null || rule.get("version") == null ? null : String.valueOf(rule.get("version"));
        String revisionId = rule == null ? null : rule.getString("revisionId");
        String artifactDigest = rule == null ? null : rule.getString("artifactDigest");
        // 附加来源保存稳定 ID 的字符串快照，避免前端大整数舍入，也兼容无来源的旧任务。
        JSONObject source = new JSONObject(true);
        if (rule != null) {
            for (String key : List.of("id", "traceId", "experimentId", "groupId", "groupType", "experimentTraceId", "outcome")) {
                if (rule.get(key) != null) source.put(key, rule.getString(key));
            }
        }
        String sourceJson = source.isEmpty() ? null : source.toJSONString();
        Long actorUserId = rule == null ? null : rule.getLong("actorUserId");
        Integer count = transaction.execute(status -> {
            int accepted = jdbc.update("INSERT IGNORE INTO rule_list_action_receipt (task_id, project_id, root_trace_id, rule_code, rule_version, revision_id, artifact_digest, action_source) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    taskId, projectId, rootTraceId, ruleCode, ruleVersion, revisionId, artifactDigest, sourceJson);
            if (accepted == 0) return 0;
            for (Long id : ids) {
                var libraries = jdbc.queryForList("SELECT scope, project_id, status FROM rule_list_library WHERE id = ? FOR UPDATE", id);
                if (libraries.isEmpty()) throw new IllegalArgumentException("名单不存在: " + id);
                var library = libraries.get(0);
                if (((Number) library.get("status")).intValue() != 1 || !"GLOBAL".equals(library.get("scope"))
                        && !Objects.equals(projectId, library.get("project_id") == null ? null : ((Number) library.get("project_id")).longValue())) throw new IllegalArgumentException("名单已停用或不属于当前项目: " + id);
            }
            int changed = 0;
            for (Long id : ids) for (int i = 0; i < values.size(); i++) {
                Object value = values.get(i);
                if (MissingValueSemantics.isMissing(value)) continue;
                changed += writeRecord(id, config.getJSONArray("itemTypes").getString(i), String.valueOf(value), config.getString("operation"), actionTime, expires,
                        taskId, rootTraceId, ruleCode, ruleVersion, revisionId, artifactDigest, sourceJson, actorUserId);
            }
            jdbc.update("UPDATE rule_list_action_receipt SET changed_count = ? WHERE task_id = ?", changed, taskId);
            return changed;
        });
        return count == null ? 0 : count;
    }

    /**
     * 校验动作结构、字段数量和标量长度，拒绝不晚于原动作时间的失效时间。
     *
     * @param config 写名单动作及其有效期配置
     * @param values 与内容类型一一对应的字段值
     * @param actionTime 原规则动作发生时间，用于计算有效期
     * @return 按原动作时刻算出的失效时间，长期有效时为空
     */
    static LocalDateTime validateRequest(JSONObject config, List<?> values, LocalDateTime actionTime) {
        ListWriteConfig.validate(config);
        var types = config.getJSONArray("itemTypes");
        if (values == null || types.size() != values.size()) throw new IllegalArgumentException("名单字段与内容类型数量不一致");
        for (Object value : values) {
            if (MissingValueSemantics.isMissing(value)) continue;
            if (value instanceof Map || value instanceof java.util.Collection || value.getClass().isArray()) throw new IllegalArgumentException("名单内容请选择具体字段，不能写入整个对象或集合");
            if (String.valueOf(value).length() > 512) throw new IllegalArgumentException("名单内容不能超过512个字符");
        }
        LocalDateTime expires = ListWriteConfig.expiresAt(config, actionTime);
        if (expires != null && !expires.isAfter(actionTime)) throw new IllegalArgumentException("名单失效时间必须晚于动作执行时间");
        return expires;
    }

    /**
     * 锁定同库同类型同内容的记录，按新增、覆盖、合并或移除语义决定是否落库和记录审计。
     *
     * @param listId 名单库主键
     * @param type 名单内容类别
     * @param content 非空标量的文本形式
     * @param operation 名单变更动作
     * @param now 原动作生效时刻
     * @param expires 预期失效时刻，空表示长期
     * @param taskId 用于防止重复执行的任务标识
     * @param rootTraceId 根执行追踪标识
     * @param ruleCode 来源规则编码
     * @param ruleVersion 来源规则版本文本
     * @param revisionId 来源修订主键文本
     * @param artifactDigest 来源制品摘要
     * @param sourceJson 包含追踪与实验归因的来源快照
     * @param actorUserId 触发操作的控制台账户主键
     * @return 实际改变一项返回 1，跳过返回 0
     */
    private int writeRecord(Long listId, String type, String content, String operation,
                            LocalDateTime now, LocalDateTime expires, String taskId,
                            String rootTraceId, String ruleCode, String ruleVersion,
                            String revisionId, String artifactDigest, String sourceJson, Long actorUserId) {
        var rows = jdbc.queryForList("SELECT id, status, effective_time, expire_time FROM rule_list_record WHERE list_id = ? AND item_type = ? AND item_content = ? FOR UPDATE", listId, type, content);
        Map<String, Object> previous = rows.isEmpty() ? null : rows.get(0);
        boolean enabled = previous != null && ((Number) previous.get("status")).intValue() == 1;
        LocalDateTime previousEnd = previous == null ? null : date(previous.get("expire_time"));
        boolean active = enabled && (previousEnd == null || !previousEnd.isBefore(now));
        if ("REMOVE".equals(operation) && !enabled || "ADD_ONLY".equals(operation) && active) return 0;
        LocalDateTime start = now, end = expires;
        if ("MERGE".equals(operation) && active) {
            LocalDateTime previousStart = date(previous.get("effective_time"));
            if (previousStart == null || previousStart.isBefore(start)) start = previousStart;
            if (previousEnd == null || end != null && previousEnd.isAfter(end)) end = previousEnd;
        }
        String change = "REMOVE".equals(operation) ? "DELETE" : previous == null ? "ADD" : "UPDATE";
        String reason = "规则动作：" + operation;
        if (previous == null) jdbc.update("INSERT INTO rule_list_record (list_id,item_type,item_content,effective_time,expire_time,reason,last_operation,status) VALUES (?,?,?,?,?,?,?,1)", listId, type, content, start, end, reason, change);
        else if ("REMOVE".equals(operation)) jdbc.update("UPDATE rule_list_record SET status=0,last_operation='DELETE',reason=? WHERE id=?", reason, previous.get("id"));
        else jdbc.update("UPDATE rule_list_record SET effective_time=?,expire_time=?,reason=?,last_operation=?,status=1 WHERE id=?", start, end, reason, change, previous.get("id"));
        jdbc.update("INSERT INTO rule_list_record_log (list_id,record_id,item_type,item_content,effective_time,expire_time,reason,operation,operator,task_id,root_trace_id,rule_code,rule_version,revision_id,artifact_digest,action_source,actor_user_id) SELECT list_id,id,item_type,item_content,effective_time,expire_time,reason,last_operation,?,?,?,?,?,?,?,?,? FROM rule_list_record WHERE list_id=? AND item_type=? AND item_content=?",
                "规则任务:" + taskId, taskId, rootTraceId, ruleCode, ruleVersion, revisionId, artifactDigest,
                sourceJson, actorUserId, listId, type, content);
        return 1;
    }

    /**
     * 将数据库中的有效期按本地时间还原，空值继续表示无限制。
     *
     * @param value 数据库时间戳或本地日期时间
     * @return 可比较的本地日期时间或空值
     */
    private static LocalDateTime date(Object value) {
        return value == null ? null : value instanceof Timestamp stamp ? stamp.toLocalDateTime() : (LocalDateTime) value;
    }

    /** 应用关闭时只释放本实例自行创建的专用写入池。 */
    @Override @PreDestroy public void close() { if (writePool != null) writePool.close(); }
}
