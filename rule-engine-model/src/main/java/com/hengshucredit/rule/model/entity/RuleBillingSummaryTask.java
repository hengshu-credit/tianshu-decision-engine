package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDate;
import java.time.LocalDateTime;

/** 指定日期的异步汇总任务。提交后用任务标识查询进度，完成后可核对参与统计的明细数与生成行数。 */
@Data
@TableName("rule_billing_summary_task")
public class RuleBillingSummaryTask {
    /** 日汇总刷新任务的唯一标识。 */
    @TableId(type = IdType.INPUT)
    private String taskId;
    /** 计费汇总所属自然日。 */
    private LocalDate summaryDate;
    /** 任务状态，PENDING=待处理，RUNNING=处理中，SUCCEEDED=成功，FAILED=失败。 */
    private String status;
    /** 发起汇总刷新的账户标识。 */
    private String applicant;
    /** 刷新后生成的汇总行数。 */
    private Integer summaryCount;
    /** 参与本次汇总的明细记录数。 */
    private Long recordCount;
    /** 失败原因或异常说明。 */
    private String errorMessage;
    /** 任务提交时间。 */
    private LocalDateTime requestedAt;
    /** 任务开始处理时间。 */
    private LocalDateTime startedAt;
    /** 处理完成时间。 */
    private LocalDateTime completedAt;
}
