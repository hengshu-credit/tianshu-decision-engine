package com.hengshucredit.rule.server.derived;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.sql.Types;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/** 在逻辑日志写入事务内维护历史字段和小时汇总，重试覆盖原成功记录时同步撤销旧贡献。 */
@Repository
public class HistoryFieldIndex {
    private final JdbcTemplate jdbc;

    /**
     * 共享执行日志事务的数据库访问入口，保证索引与结果一起提交。
     *
     * @param jdbc 查询和写入业务库的JDBC模板
     */
    public HistoryFieldIndex(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /**
     * 仅接纳有起始时间和字段快照的正式成功执行。
     *
     * @param log 待入索引的根执行日志
     * @return 该日志是否参与历史进件统计
     */
    public static boolean eligible(RuleExecutionLog log) {
        return log != null && Integer.valueOf(1).equals(log.getSuccess()) && log.getStartedAt() != null
                && log.getHistoryFields() != null
                && ("CLIENT_SERVER".equals(log.getSource()) || "EXPERIMENT_LIVE".equals(log.getSource()));
    }

    /**
     * 删除旧索引并扣减对应汇总，当前结果符合条件时重建根记录、数值索引与小时计数。
     *
     * @param previous 替换前的逻辑执行结果
     * @param current 当前有效执行结果
     */
    public void replace(RuleExecutionLog previous, RuleExecutionLog current) {
        if (eligible(previous) && jdbc.update("DELETE FROM rule_history_root WHERE log_id=? AND log_create_time=?",
                previous.getId(), Timestamp.valueOf(previous.getCreateTime())) > 0) {
            updateBucket(previous, JSON.parseObject(previous.getHistoryFields()).getJSONObject("fields"), -1);
        }
        if (!eligible(current)) return;
        var snapshot = JSON.parseObject(current.getHistoryFields());
        if (snapshot.getIntValue("version") != 1 || snapshot.getJSONObject("fields") == null) {
            throw new IllegalStateException("历史字段快照无效，无法建立进件索引");
        }
        var time = Timestamp.valueOf(current.getCreateTime());
        var started = Timestamp.valueOf(current.getStartedAt());
        jdbc.update("INSERT INTO rule_history_root (log_id,log_create_time,trace_id,execution_project_id,project_code,"
                        + "actor_user_id,root_rule_id,started_at) VALUES (?,?,?,?,?,?,?,?)",
                current.getId(), time, current.getTraceId(), current.getExecutionProjectId(), current.getProjectCode(),
                current.getActorUserId(), current.getRootRuleId(), started);
        var fields = snapshot.getJSONObject("fields");
        // Only numbers and explicit nulls can certify a coordinate. Missing index entries use the
        // original snapshot/API exception path, just like a legacy X row. Keep full bucket coverage.
        var entries = new TreeMap<>(fields).entrySet().stream()
                .filter(entry -> entry.getValue() == null || entry.getValue() instanceof Number).toList();
        jdbc.batchUpdate("INSERT INTO rule_history_numeric_field (log_id,log_create_time,field_key,numeric_value,"
                        + "value_kind,execution_project_id,started_at) VALUES (?,?,?,?,?,?,?)", entries, 256,
                (ps, entry) -> {
                    Object value = entry.getValue();
                    ps.setLong(1, current.getId());
                    ps.setTimestamp(2, time);
                    ps.setString(3, entry.getKey());
                    if (value instanceof Number number) ps.setDouble(4, number.doubleValue());
                    else ps.setNull(4, Types.DOUBLE);
                    ps.setString(5, value == null ? "Z" : "N");
                    ps.setObject(6, current.getExecutionProjectId(), Types.BIGINT);
                    ps.setTimestamp(7, started);
                });
        updateBucket(current, fields, 1);
    }

    /**
     * 按项目和根规则维护小时统计，先更新修订号再按固定字段顺序增减计数，避免旧缓存继续命中。
     *
     * @param log 待入索引的根执行日志
     * @param fields 按稳定标识记录的字段值
     * @param delta 新增为1，撤销为负1
     */
    private void updateBucket(RuleExecutionLog log, Map<String, Object> fields, int delta) {
        var hour = Timestamp.valueOf(log.getStartedAt().truncatedTo(java.time.temporal.ChronoUnit.HOURS));
        long project = log.getExecutionProjectId() == null ? 0 : log.getExecutionProjectId();
        long rule = log.getRootRuleId() == null ? 0 : log.getRootRuleId();
        // Version and summaries commit with the logical row, including replacements in a closed hour.
        jdbc.update("INSERT INTO rule_history_bucket_revision(execution_project_id,bucket_hour,root_rule_id,revision)"
                + " VALUES (?,?,?,1) ON DUPLICATE KEY UPDATE revision=revision+1", project, hour, rule);
        // All writers acquire a bucket's root first and then its field keys in a consistent order.
        Map<String, Object> keys = new LinkedHashMap<>();
        keys.put("", null);
        keys.putAll(new TreeMap<>(fields));
        jdbc.batchUpdate("INSERT INTO rule_history_bucket(bucket_hour,execution_project_id,root_rule_id,field_key,"
                        + "sample_count,numeric_count,null_count,min_value,max_value) VALUES(?,?,?,?,?,?,?,?,?) AS incoming "
                        + "ON DUPLICATE KEY UPDATE sample_count=rule_history_bucket.sample_count+incoming.sample_count,"
                        + "numeric_count=rule_history_bucket.numeric_count+incoming.numeric_count,null_count=rule_history_bucket.null_count+incoming.null_count,"
                        + "min_value=COALESCE(LEAST(rule_history_bucket.min_value,incoming.min_value),rule_history_bucket.min_value,incoming.min_value),"
                        + "max_value=COALESCE(GREATEST(rule_history_bucket.max_value,incoming.max_value),rule_history_bucket.max_value,incoming.max_value)",
                keys.entrySet(), 256, (ps, entry) -> {
                    Object value = entry.getValue();
                    ps.setTimestamp(1, hour);
                    ps.setLong(2, project);
                    ps.setLong(3, rule);
                    ps.setString(4, entry.getKey());
                    ps.setInt(5, delta);
                    ps.setInt(6, value instanceof Number ? delta : 0);
                    ps.setInt(7, !entry.getKey().isEmpty() && value == null ? delta : 0);
                    Double number = value instanceof Number n && delta > 0 ? n.doubleValue() : null;
                    ps.setObject(8, number, Types.DOUBLE);
                    ps.setObject(9, number, Types.DOUBLE);
                });
    }
}
