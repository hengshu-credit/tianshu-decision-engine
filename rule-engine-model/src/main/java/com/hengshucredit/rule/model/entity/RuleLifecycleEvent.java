package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 一次规则修订状态变更。按修订主键追溯操作者、来源与前后状态，用摘要核对当时内容和预检结果。 */
@Data
@TableName("rule_lifecycle_event")
public class RuleLifecycleEvent {
    /** 修订状态变更事件主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 规则定义标识。 */
    private Long definitionId;
    /** 规则修订标识。 */
    private Long revisionId;
    /** 本次修订操作，记录编辑、审核、发布、下线或存量迁移等变化。 */
    private String action;
    /** 操作前的修订状态，首条事件可为空。 */
    private String fromState;
    /** 本次操作完成后的修订状态。 */
    private String toState;
    /** 事件操作人标识。 */
    private String actor;
    /** 操作意见或原因。 */
    private String comment;
    /** 内容规范快照的 SHA-256 摘要。 */
    private String contentDigest;
    /** 发布前校验报告的 SHA-256 摘要。 */
    private String validationReportDigest;
    /** 决策制品的 SHA-256 摘要。 */
    private String artifactDigest;
    /** 事件请求来源，CONSOLE=控制台操作，MIGRATION=存量规则迁移。 */
    private String requestSource;
    /** 关联制品部署记录标识。 */
    private Long deploymentId;
    /** 事件附加详情 JSON。 */
    private String detailsJson;
    /** 记录创建时间。 */
    private LocalDateTime createTime;
}
