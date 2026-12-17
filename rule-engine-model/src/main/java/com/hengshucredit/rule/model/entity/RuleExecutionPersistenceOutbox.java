package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 规则执行日志或计费落库失败后的补偿事件。重试时只处理尚未完成的部分，沿用原执行和计费快照。 */
@Data
@TableName("rule_execution_persistence_outbox")
public class RuleExecutionPersistenceOutbox {
    /** 执行持久化补偿记录主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 执行持久化事件的全局唯一标识，用于重复投递去重。 */
    private String eventId;
    /** 待保存的执行日志快照 JSON。 */
    private String logJson;
    /** 执行时规则定义及计费归属快照 JSON。 */
    private String definitionJson;
    /** 接受执行事件时冻结的计费事实。 */
    private String billingSnapshotJson;
    /** 执行是否成功，0=否，1=是。 */
    private Integer success;
    /** 执行耗时，单位毫秒。 */
    private Long costTimeMs;
    /** 失败原因或异常说明。 */
    private String errorMessage;
    /** 所属项目标识，关联 rule_project.id，0 表示全局资源。 */
    private Long projectId;
    /** 所属项目编码快照。 */
    private String projectCode;
    /** 鉴权配置标识。 */
    private Long authId;
    /** 鉴权配置编码快照。 */
    private String authCode;
    /** 调用时采用的鉴权类型，区分长期凭据、临时令牌和全局签名。 */
    private String authType;
    /** 临时访问令牌标识。 */
    private Long tokenId;
    /** 临时访问令牌编码快照。 */
    private String tokenCode;
    /** 鉴权阶段，DIRECT=长期凭据直接认证，VALID=临时令牌有效期，GRACE=临时令牌宽限期。 */
    private String authPhase;
    /** 日志是否仍需落库，0=无需或已完成，1=待补偿。 */
    private Integer logPending;
    /** 计费是否仍需落库，0=无需或已完成，1=待补偿。 */
    private Integer billingPending;
    /** 持久化补偿状态，PENDING=待处理，DELIVERED=已完成。 */
    private String deliveryStatus;
    /** 已重试次数。 */
    private Integer retryCount;
    /** 允许下一次重试的时间。 */
    private LocalDateTime nextRetryTime;
    /** 最近一次投递失败原因。 */
    private String lastError;
    /** 记录创建时间。 */
    private LocalDateTime createTime;
    /** 记录最后更新时间。 */
    private LocalDateTime updateTime;
    /** 消息或持久化事件成功投递时间。 */
    private LocalDateTime deliveredTime;
    /** 本次投递领取令牌，用于防止过期执行者回写。 */
    private String claimToken;
    /** 当前执行租约的到期时间。 */
    private LocalDateTime leaseUntil;
}
