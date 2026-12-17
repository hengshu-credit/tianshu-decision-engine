package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 规则或函数变更的待投递通知。投递方按租约领取，失败后重试，接收方按操作标识去重。 */
@Data
@TableName("rule_publish_outbox")
public class RulePublishOutbox {
    /** 发布消息投递记录主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 发布操作的全局唯一标识，用于消息去重。 */
    private String operationId;
    /** 规则定义标识。 */
    private Long definitionId;
    /** 规则修订标识。 */
    private Long revisionId;
    /** 决策制品标识。 */
    private Long artifactId;
    /** 待投递的规则或函数变更通知 JSON。 */
    private String messageJson;
    /** 消息投递状态，PENDING=待投递，DELIVERING=领取处理中，DELIVERED=已投递，DEAD_LETTER=进入死信。 */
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
    /** 超过重试上限后进入死信的时间。 */
    private LocalDateTime deadLetterTime;
    /** 本次投递领取令牌，用于防止过期执行者回写。 */
    private String claimToken;
    /** 当前执行租约的到期时间。 */
    private LocalDateTime leaseUntil;
}
