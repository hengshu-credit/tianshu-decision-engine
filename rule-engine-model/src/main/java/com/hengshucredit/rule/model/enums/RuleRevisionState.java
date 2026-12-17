package com.hengshucredit.rule.model.enums;

/** 单份规则修订的生命周期。变更前由调用方校验当前状态，历史修订可作为新草稿的来源。 */
public enum RuleRevisionState {
    /** 可以继续编辑、送审或删除的草稿。 */
    DRAFT,
    /** 已提交，等待批准或驳回。 */
    REVIEW,
    /** 审核未通过，保留本次修订。 */
    REJECTED,
    /** 已获批准，尚未发布。 */
    APPROVED,
    /** 已发布，允许后续下线。 */
    PUBLISHED,
    /** 修订已经下线，保留历史记录。 */
    OFFLINE,
    /** 草稿已删除，结束本修订的流程。 */
    DELETED;

    /**
     * 检查同一修订的单步流转，覆盖草稿送审或删除、审核决定、批准后发布及下线。
     *
     * @param target 拟写入的修订状态
     * @return 允许本次转换时为 true，空目标及未定义的转换返回 false
     */
    public boolean canTransitionTo(RuleRevisionState target) {
        if (target == null) return false;
        if (this == DRAFT) return target == REVIEW || target == DELETED;
        if (this == REVIEW) {
            return target == REJECTED || target == APPROVED;
        }
        if (this == APPROVED) return target == PUBLISHED;
        return this == PUBLISHED && target == OFFLINE;
    }
}
