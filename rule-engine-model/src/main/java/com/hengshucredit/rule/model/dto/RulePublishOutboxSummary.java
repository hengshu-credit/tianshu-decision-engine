package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.time.LocalDateTime;

/** 发布 outbox 管理列表摘要；不返回完整 messageJson。 */
@Data
public class RulePublishOutboxSummary {
    /** 待投递通知记录主键。 */
    private Long id;
    /** 跨重试保持不变的发布操作标识。 */
    private String operationId;
    /** 通知关联的规则定义主键。 */
    private Long definitionId;
    /** 通知所针对的规则修订主键。 */
    private Long revisionId;
    /** 关联的决策制品主键。 */
    private Long artifactId;
    /** 当前处于待投递、处理中、已投递或死信状态。 */
    private String deliveryStatus;
    /** 截至本次查询已执行的重试次数。 */
    private Integer retryCount;
    /** 最近一次投递失败的原因。 */
    private String lastError;
    /** 完整消息 JSON 的 SHA-256 摘要，供核对消息内容。 */
    private String messageDigest;
    /** 消息进入待投递表的时间。 */
    private LocalDateTime createTime;
    /** 投递状态最近一次更新时间。 */
    private LocalDateTime updateTime;
    /** 投递成功的时间。 */
    private LocalDateTime deliveredTime;
    /** 达到重试上限后进入死信的时间。 */
    private LocalDateTime deadLetterTime;
}
