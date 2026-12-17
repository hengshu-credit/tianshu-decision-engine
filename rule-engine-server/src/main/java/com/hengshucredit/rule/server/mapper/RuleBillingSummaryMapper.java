package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleBillingSummary;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDate;
import java.time.LocalDateTime;

/** 按自然日更新计费汇总。刷新任务先锁定日期，再在同一事务内按账户、项目、计费项、凭据和币种汇总。 */
@Mapper
public interface RuleBillingSummaryMapper extends BaseMapper<RuleBillingSummary> {
    /**
     * 创建或锁定当天的汇总控制行，串行化相同日期的并发刷新。
     *
     * @param date 账单汇总所属的自然日
     */
    @Insert("INSERT INTO rule_billing_summary_lock (summary_date) VALUES (#{date}) "
            + "ON DUPLICATE KEY UPDATE summary_date=rule_billing_summary_lock.summary_date")
    void lockDate(@Param("date") LocalDate date);

    /**
     * 用一条 SQL 将同一时间区间的明细按账户和计费维度分组写入，避免把全天数据加载到应用内存。
     *
     * @param date 账单汇总所属的自然日
     * @param begin 计费发生时间下限，包含该时刻
     * @param end 计费发生时间上限，不包含该时刻
     * @return 生成的汇总记录数
     */
    @Options(timeout = 120)
    @Insert("""
            INSERT INTO rule_billing_summary
              (actor_user_id, summary_date, project_id, project_code, billing_code, billing_target, target_ref_id,
               auth_id, auth_code, auth_type, currency, total_count, success_count, fail_count,
               total_quantity, total_amount, avg_cost_time_ms, billing_config_id, request_count, charged_count, billed_unit_price, min_unit_price, max_unit_price)
            SELECT grouped.actor_user_id, #{date}, grouped.project_id, grouped.project_code, grouped.billing_code,
                   grouped.billing_target, grouped.target_ref_id, grouped.auth_id,
                   first_record.auth_code, first_record.auth_type, grouped.currency,
                   grouped.total_count, grouped.success_count, grouped.fail_count,
                   grouped.total_quantity, grouped.total_amount, grouped.avg_cost_time_ms, grouped.config_id,
                   grouped.request_count, grouped.charged_count, grouped.unit_price, grouped.min_unit_price, grouped.max_unit_price
            FROM (
              SELECT actor_user_id, project_id, CAST(project_code AS BINARY) AS project_code,
                     CAST(billing_code AS BINARY) AS billing_code,
                     CAST(billing_target AS BINARY) AS billing_target, target_ref_id, auth_id,
                     CAST(currency AS BINARY) AS currency, MIN(id) AS first_id,
                     CASE WHEN COUNT(billing_config_id)=COUNT(*) AND MIN(billing_config_id)=MAX(billing_config_id)
                          THEN MIN(billing_config_id) END AS config_id,
                     CASE WHEN COUNT(NULLIF(request_id,''))=COUNT(*) THEN COUNT(DISTINCT CAST(request_id AS BINARY)) END AS request_count,
                     SUM(CASE WHEN quantity>0 THEN 1 ELSE 0 END) AS charged_count,
                     MIN(unit_price) AS min_unit_price, MAX(unit_price) AS max_unit_price,
                     CASE WHEN MIN(unit_price)=MAX(unit_price) THEN MIN(unit_price) END AS unit_price,
                     COUNT(*) AS total_count, SUM(CASE WHEN success=1 THEN 1 ELSE 0 END) AS success_count,
                     SUM(CASE WHEN success=1 THEN 0 ELSE 1 END) AS fail_count,
                     SUM(COALESCE(quantity,0)) AS total_quantity, SUM(COALESCE(amount,0)) AS total_amount,
                     ROUND(SUM(COALESCE(cost_time_ms,0))/COUNT(*),2) AS avg_cost_time_ms
              FROM rule_billing_record
              WHERE occur_time >= #{begin} AND occur_time < #{end}
              GROUP BY actor_user_id, project_id, CAST(project_code AS BINARY), CAST(billing_code AS BINARY),
                       CAST(billing_target AS BINARY), target_ref_id, auth_id, CAST(currency AS BINARY)
            ) grouped
            JOIN rule_billing_record first_record ON first_record.id=grouped.first_id
            """)
    int aggregateDate(@Param("date") LocalDate date, @Param("begin") LocalDateTime begin, @Param("end") LocalDateTime end);
}
