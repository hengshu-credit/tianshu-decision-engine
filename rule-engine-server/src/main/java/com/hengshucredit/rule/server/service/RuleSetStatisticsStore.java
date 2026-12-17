package com.hengshucredit.rule.server.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/** 与原执行日志共用事务，按实际持久化的归属、时间和尝试身份写入统计，避免信任外部派生字段。 */
@Service
public class RuleSetStatisticsStore {
    static final int FORMAT_VERSION = 2;
    private final JdbcTemplate jdbc;
    /**
     * 复用执行日志事务的数据库访问组件。
     *
     * @param jdbc 查询和写入业务库的JDBC模板
     */
    public RuleSetStatisticsStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /**
     * 重试替换旧结果前删除对应统计头，使旧事件不再进入有效统计。
     *
     * @param id 规则执行日志主键
     * @param time 定位原日志分区的创建时间
     */
    void invalidate(long id, LocalDateTime time) {
        // Queries join events to this header. Backfill replaces the old events in one transaction.
        jdbc.update("DELETE FROM rule_execution_statistics WHERE id=? AND create_time=?",id,time);
    }

    /**
     * 从指定日志读取权威归属后保存统计投影，缺少原日志或写入失败时报告异常。
     *
     * @param id 规则执行日志主键
     * @param time 定位原日志分区的创建时间
     * @param json 已提取的规则集事件数组
     * @param status 追踪提取的覆盖状态
     */
    void persist(long id, LocalDateTime time, String json, String status) {
        if (time == null) throw new IllegalStateException("统计快照缺少日志物理位置");
        int written = jdbc.update("""
            INSERT INTO rule_execution_statistics (id,create_time,trace_id,attempt_no,project_code,rule_set_stats_json,rule_set_stats_status,format_version)
            SELECT id,create_time,trace_id,attempt_no,project_code,?, ?,2 FROM rule_execution_log WHERE id=? AND create_time=?
            ON DUPLICATE KEY UPDATE trace_id=VALUES(trace_id),attempt_no=VALUES(attempt_no),project_code=VALUES(project_code),
                rule_set_stats_json=VALUES(rule_set_stats_json),rule_set_stats_status=VALUES(rule_set_stats_status),format_version=2
            """, json, status, id, time);
        if (written == 0 && !Integer.valueOf(1).equals(jdbc.queryForObject("SELECT COUNT(*) FROM rule_execution_statistics "
                + "WHERE id=? AND create_time=? AND rule_set_stats_json=CAST(? AS JSON) AND rule_set_stats_status=?", Integer.class, id, time, json, status))) {
            throw new IllegalStateException("规则集统计快照未写入");
        }
        jdbc.update("DELETE FROM rule_set_statistics_event WHERE log_id=? AND create_time=?", id, time);
        if ("[]".equals(json)) return;
        // 只在写入时展开一次JSON；父帧和规则项采用显式kind，读取时直接使用结构化字段。
        jdbc.update("""
            INSERT INTO rule_set_statistics_event
              (log_id,create_time,frame_index,item_index,kind,rule_key,item_key,rule_id,parent_code,rule_code,rule_name,cost,hit,failed)
            SELECT ?,?,frame_index,0,'RULE',rule_key,'',rule_id,rule_code,rule_code,rule_name,cost,hit,failed
            FROM JSON_TABLE(CAST(? AS JSON),'$[*]' COLUMNS(frame_index FOR ORDINALITY,rule_key VARCHAR(80) PATH '$.key',
              rule_id BIGINT PATH '$.ruleId',rule_code LONGTEXT PATH '$.ruleCode',rule_name LONGTEXT PATH '$.ruleName',
              cost BIGINT PATH '$.cost',hit INT PATH '$.hit',failed INT PATH '$.failed')) frames
            UNION ALL
            SELECT ?,?,frame_index,item_index,'ITEM',rule_key,item_key,rule_id,parent_code,rule_code,rule_name,0,hit,0
            FROM JSON_TABLE(CAST(? AS JSON),'$[*]' COLUMNS(frame_index FOR ORDINALITY,rule_key VARCHAR(80) PATH '$.key',
              rule_id BIGINT PATH '$.ruleId',parent_code LONGTEXT PATH '$.ruleCode',NESTED PATH '$.items[*]' COLUMNS(
              item_index FOR ORDINALITY,item_key VARCHAR(64) PATH '$.key',rule_code LONGTEXT PATH '$.ruleCode',
              rule_name LONGTEXT PATH '$.ruleName',hit INT PATH '$.hit'))) items WHERE item_index IS NOT NULL AND item_key IS NOT NULL
            """, id,time,json,id,time,json);
    }
}
