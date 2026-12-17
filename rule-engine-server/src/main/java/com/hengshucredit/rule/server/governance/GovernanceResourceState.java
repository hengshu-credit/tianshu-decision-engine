package com.hengshucredit.rule.server.governance;

/**
 * 资源列表使用的轻量状态，分别记录当前生产版本和未完成申请，避免加载业务配置及凭据。
 *
 * @param resourceId 业务资源主键
 * @param effectiveStatus 业务记录的生效状态
 * @param hasEffectiveVersion 是否已有可定位的生效版本
 * @param requestId 最近申请的主键
 * @param requestStatus 最近申请的流转状态
 * @param action 涉及的生命周期动作
 * @param applicant 申请人标识
 * @param owned 当前账户是否拥有该申请
 * @param hasRuleDraft 是否有编辑中的规则修订
 * @param hasApprovedRuleRevision 是否有已批准的规则修订
 * @param projectId 资源归属项目主键，旧视图可为空
 */
public record GovernanceResourceState(Long resourceId, String effectiveStatus, boolean hasEffectiveVersion,
                                      Long requestId, String requestStatus, String action,
                                      String applicant, boolean owned, boolean hasRuleDraft, boolean hasApprovedRuleRevision, Long projectId) {
    /**
     * 构造未单独携带项目 ID 的资源状态视图，分开展示生产版本和未完成申请。
     *
     * @param resourceId 业务资源主键
     * @param effectiveStatus 资源生效状态
     * @param hasEffectiveVersion 是否已有生效版本
     * @param requestId 审批申请主键
     * @param requestStatus 最近申请的审批状态
     * @param action 本次申请的生命周期动作
     * @param applicant 申请人的身份标识
     * @param owned 是否由当前操作人发起
     * @param hasRuleDraft 是否存在规则草稿
     * @param hasApprovedRuleRevision 是否有已审批的规则修订
     */
    public GovernanceResourceState(Long resourceId, String effectiveStatus, boolean hasEffectiveVersion, Long requestId,
                                   String requestStatus, String action, String applicant, boolean owned, boolean hasRuleDraft, boolean hasApprovedRuleRevision) {
        this(resourceId, effectiveStatus, hasEffectiveVersion, requestId, requestStatus, action, applicant, owned, hasRuleDraft, hasApprovedRuleRevision, null);
    }
}
