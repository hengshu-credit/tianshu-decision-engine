package com.hengshucredit.rule.model.enums;

import java.util.EnumSet;
import java.util.Set;

/** 统一资源审批单的流程状态。调用 {@link #canTransitionTo} 校验操作后，再由审批服务写入目标状态。 */
public enum GovernanceRequestStatus {
    /** 尚可修改申请快照的草稿。 */
    EDITING,
    /** 申请内容已提交，等待审核。 */
    PENDING,
    /** 审批已通过。 */
    APPROVED,
    /** 审批人已驳回申请。 */
    REJECTED,
    /** 申请已撤销，停止本次流程。 */
    CANCELLED,
    /** 审批期间出现版本等冲突，不能按原申请生效。 */
    CONFLICT;

    /**
     * 判断申请是否仍处于可继续处理的流程中。
     *
     * @return 仅编辑中和待审批返回 true
     */
    public boolean isActive() {
        return this == EDITING || this == PENDING;
    }

    /**
     * 判断申请是否已经结束，便于释放活动申请占用的资源键。
     *
     * @return 已批准、已驳回、已撤销或冲突时为 true
     */
    public boolean isTerminal() {
        return !isActive();
    }

    /**
     * 检查当前审批单能否一步转到目标状态。编辑中可送审或撤销，待审可完成或撤销。
     *
     * @param target 本次操作预期写入的状态
     * @return 仅符合流转规则时为 true，终态及空目标均返回 false
     */
    public boolean canTransitionTo(GovernanceRequestStatus target) {
        if (target == null) return false;
        Set<GovernanceRequestStatus> targets = switch (this) {
            case EDITING -> EnumSet.of(PENDING, CANCELLED);
            case PENDING -> EnumSet.of(
                    APPROVED, REJECTED, CANCELLED, CONFLICT);
            default -> EnumSet.noneOf(GovernanceRequestStatus.class);
        };
        return targets.contains(target);
    }
}
