package com.hengshucredit.rule.server.governance;

import java.util.List;

/**
 * 资源接入统一审批的契约，定义如何加载、校验和比较快照，如何提取依赖及应用或撤销审批动作。
 */
public interface GovernedResourceAdapter {
    /**
     * 声明审批注册表分派此适配器所用的唯一类型。
     *
     * @return 受治理的业务资源类型码
     */
    String resourceType();

    /**
     * 从当前业务记录还原可供审批比对的生效配置。
     *
     * @param resourceId 业务资源主键
     * @return 包括必要子项和受保护数据的资源快照
     */
    ResourceSnapshot loadEffective(Long resourceId);

    /**
     * 发布独立业务版本后、恢复原生产投影前捕获实际写入的快照。
     *
     * @param applied 主记录的实际写入结果
     * @return 含实际资源与子项主键的生效快照
     */
    default ResourceSnapshot loadApplied(AppliedResource applied) { return loadEffective(applied.resourceId()); }

    /**
     * 保存前按资源契约整理草稿，分离公开字段与敏感内容。
     *
     * @param draft 待处理的资源草稿快照
     * @return 供审批比对和应用的配置快照
     */
    ResourceSnapshot normalizeDraft(ResourceSnapshot draft);

    /**
     * 检查待生效配置是否符合该资源的业务约束。
     *
     * @param draft 待处理的资源草稿快照
     * @return 预检问题列表，通过时为空
     */
    List<GovernanceIssue> validate(ResourceSnapshot draft);

    /**
     * 按生命周期动作预检配置，默认沿用内容校验，具体实现可额外限制删除和停用。
     *
     * @param draft 待处理的资源草稿快照
     * @param action 本次申请的生命周期动作
     * @return 预检问题列表，通过时为空
     */
    default List<GovernanceIssue> validate(ResourceSnapshot draft,
                                           String action) {
        return validate(draft);
    }

    /**
     * 提取需要在提交时冻结、审批时复核的上游依赖。
     *
     * @param draft 待处理的资源草稿快照
     * @return 带引用路径和目标主键的依赖列表
     */
    List<ResourceDependencyRef> collectDependencies(ResourceSnapshot draft);

    /**
     * 对比两个版本的业务配置，供审批页面展示。
     *
     * @param left 变更前的快照
     * @param right 变更后的快照
     * @return 按配置路径列出的变化
     */
    ResourceDiff diff(ResourceSnapshot left, ResourceSnapshot right);

    /**
     * 执行已核准的资源写入或工作区操作，调用方使用返回身份建立版本和引用。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @return 实际写入的主键、版本及生效状态
     */
    AppliedResource apply(ApprovalApplyContext context);

    /**
     * 发布其他业务版本后用原快照恢复生产记录，通过投影恢复动作跳过发布副作用。
     *
     * @param id 业务资源主键
     * @param snapshot 发布前保存的生产快照
     * @param actor 当前操作人标识
     */
    default void restoreLatest(Long id, ResourceSnapshot snapshot, String actor) {
        apply(new ApprovalApplyContext(null, id, 0, "PROJECTION_RESTORE", snapshot, actor, null));
    }

    /**
     * 选择是否支持单独落库的未生效工作区，启用后草稿写入不得触发发布。
     *
     * @return 默认不支持
     */
    default boolean supportsDraftWorkspace() { return false; }

    /**
     * 申请未生效即结束时，允许使用暂存流程的适配器恢复原生效内容，默认无需清理。
     *
     * @param resourceId 业务资源主键
     * @param effectiveSnapshot 原有生效快照
     * @param actor 当前操作人标识
     * @param comment 本次操作说明
     * @param terminalStatus 申请最终状态
     */
    default void onApprovalTerminated(Long resourceId,
                                      ResourceSnapshot effectiveSnapshot,
                                      String actor,
                                      String comment,
                                      String terminalStatus) {
    }

    /**
     * 提供申请主键以便清理特定暂存记录，默认转交不依赖主键的兼容入口。
     *
     * @param resourceId 业务资源主键
     * @param effectiveSnapshot 原有生效快照
     * @param actor 当前操作人标识
     * @param comment 本次操作说明
     * @param terminalStatus 申请最终状态
     * @param requestId 审批申请主键
     */
    default void onApprovalTerminated(Long resourceId, ResourceSnapshot effectiveSnapshot,
                                      String actor, String comment, String terminalStatus, Long requestId) {
        onApprovalTerminated(resourceId, effectiveSnapshot, actor, comment, terminalStatus);
    }

    /**
     * 创建审批终止时按申请身份清理服务端暂存内容，默认转交兼容回调。
     *
     * @param requestSnapshot 已整理并保存的创建快照
     * @param actor 当前操作人标识
     * @param comment 本次操作说明
     * @param status 申请最终状态
     * @param requestId 审批申请主键
     */
    default void onCreateApprovalTerminated(ResourceSnapshot requestSnapshot,String actor,String comment,String status,Long requestId) {
        onCreateApprovalTerminated(requestSnapshot,actor,comment,status);
    }

    /**
     * 供无需申请主键的创建流程处理终止事件，默认保留原状态。
     *
     * @param requestSnapshot 已保存的创建快照
     * @param actor 当前操作人标识
     * @param comment 本次操作说明
     * @param terminalStatus 申请最终状态
     */
    default void onCreateApprovalTerminated(
            ResourceSnapshot requestSnapshot,
            String actor,
            String comment,
            String terminalStatus) {
    }
}
