package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 审批单的一次操作及状态变化。按审批单主键追溯提交、审核、撤销和冲突经过。 */
@Data
@TableName("governance_approval_event")
public class GovernanceApprovalEvent {
    /** 审批事件主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 审批单 ID。 */
    private Long requestId;
    /** 触发本次事件的草稿、送审、审核、撤销或冲突操作。 */
    private String action;
    /** 操作前的审批状态，首条事件可为空。 */
    private String fromStatus;
    /** 本次操作完成后的审批状态。 */
    private String toStatus;
    /** 执行本次审批操作的账户标识。 */
    private String actor;
    /** 操作意见。 */
    private String comment;
    /** 事件详情 JSON。 */
    private String detailsJson;
    /** 发生时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
