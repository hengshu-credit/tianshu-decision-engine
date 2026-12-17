package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleBillingSummaryTask;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDate;

/** 管理日账单刷新任务队列。领取任务使用行锁跳过并发处理中的记录，写入结果时校验原状态。 */
@Mapper
public interface RuleBillingSummaryTaskMapper extends BaseMapper<RuleBillingSummaryTask> {
    /**
     * 登记待处理任务。唯一键已存在时保留原任务，调用方可继续查询当天活动任务。
     *
     * @param id 日汇总任务标识
     * @param date 账单汇总所属的自然日
     * @param applicant 提交刷新请求的账户标识
     */
    @Options(timeout = 2)
    @Insert("INSERT INTO rule_billing_summary_task (task_id, summary_date, status, applicant) "
            + "VALUES (#{id}, #{date}, 'PENDING', #{applicant}) "
            + "ON DUPLICATE KEY UPDATE task_id=rule_billing_summary_task.task_id")
    void enqueue(@Param("id") String id, @Param("date") LocalDate date, @Param("applicant") String applicant);

    /**
     * 按活动日期读取尚未结束的汇总任务。
     *
     * @param date 账单汇总所属的自然日
     * @return 当前活动任务，查询日期没有在途任务时为空
     */
    @Select("SELECT * FROM rule_billing_summary_task WHERE active_date=#{date}")
    RuleBillingSummaryTask active(@Param("date") LocalDate date);

    /**
     * 按请求时间和任务标识倒序查询最近一条刷新任务。
     *
     * @param date 账单汇总所属的自然日
     * @return 当天的最近任务，包含终态，未提交时为空
     */
    @Select("SELECT * FROM rule_billing_summary_task WHERE summary_date=#{date} "
            + "ORDER BY requested_at DESC, task_id DESC LIMIT 1")
    RuleBillingSummaryTask latest(@Param("date") LocalDate date);

    /**
     * 按提交顺序锁定一个待处理或运行中任务，跳过已被其他事务锁定的行。
     *
     * @return 本事务可处理的首个任务，无可领取任务时为空
     */
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("SELECT * FROM rule_billing_summary_task WHERE status IN ('PENDING','RUNNING') "
            + "ORDER BY requested_at, task_id LIMIT 1 FOR UPDATE SKIP LOCKED")
    RuleBillingSummaryTask nextUnlocked();

    /**
     * 尝试在当前事务内锁定指定任务，跳过其他执行者已持锁的记录。
     *
     * @param id 日汇总任务标识
     * @return 锁定的任务，缺失或被其他事务占用时为空
     */
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("SELECT * FROM rule_billing_summary_task WHERE task_id=#{id} FOR UPDATE SKIP LOCKED")
    RuleBillingSummaryTask lockTask(@Param("id") String id);

    /**
     * 仅将待处理任务改为运行中，第一次启动时写入开始时间。
     *
     * @param id 日汇总任务标识
     */
    @Update("UPDATE rule_billing_summary_task SET status='RUNNING', started_at=COALESCE(started_at,CURRENT_TIMESTAMP(6)) "
            + "WHERE task_id=#{id} AND status='PENDING'")
    void start(@Param("id") String id);

    /**
     * 运行中任务成功时记录汇总行数、明细总量和完成时间，并清空旧错误。
     *
     * @param id 日汇总任务标识
     * @param date 账单汇总所属的自然日
     * @param count 本次写入的汇总行数
     */
    @Update("UPDATE rule_billing_summary_task SET status='SUCCEEDED', summary_count=#{count}, "
            + "record_count=(SELECT COALESCE(SUM(total_count),0) FROM rule_billing_summary WHERE summary_date=#{date}), "
            + "completed_at=CURRENT_TIMESTAMP(6), error_message=NULL WHERE task_id=#{id} AND status='RUNNING'")
    void complete(@Param("id") String id, @Param("date") LocalDate date, @Param("count") int count);

    /**
     * 将运行中任务标记为失败并保存结束时间与原因。
     *
     * @param id 日汇总任务标识
     * @param message 供任务查询展示的失败说明
     */
    @Update("UPDATE rule_billing_summary_task SET status='FAILED', completed_at=CURRENT_TIMESTAMP(6), "
            + "error_message=#{message} WHERE task_id=#{id} AND status='RUNNING'")
    void fail(@Param("id") String id, @Param("message") String message);
}
