package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 对指定规则修订执行送审、审批或发布等操作。按操作需要提交预期内容摘要、锁版本和变更原因。 */
@Data
public class RuleLifecycleActionRequest {
    /** 本次修订操作的变更说明或审批意见。 */
    private String comment;
    /** 需要确认破坏性变更等发布风险时填写的原因。 */
    private String forcePublishReason;
    /** 确认操作时所见的内容摘要，供检查内容是否已变更。 */
    private String expectedContentDigest;
    /** 读取修订时的乐观锁版本，防止操作过期草稿。 */
    private Integer expectedLockVersion;
}
