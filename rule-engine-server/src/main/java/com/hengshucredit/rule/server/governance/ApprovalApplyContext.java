package com.hengshucredit.rule.server.governance;

/**
 * 向资源适配器传递一次审批、工作区写入或投影恢复的完整信息，决定如何处理已有版本和发布副作用。
 *
 * @param requestId 审批申请主键，内部投影操作可为空
 * @param resourceId 目标业务资源主键，首次创建可为空
 * @param nextVersionNo 计划写入的业务版本号
 * @param action 审批或工作区生命周期动作
 * @param snapshot 经过校验的待写入配置
 * @param actor 操作人标识
 * @param sourceVersionId 恢复所依据的历史快照主键
 * @param restoreMode 新建、复用或覆盖历史版本的处理方式
 * @param isolatedPublication 是否独立发布并保留原生产版本
 */
public record ApprovalApplyContext(Long requestId,
                                   Long resourceId,
                                   Integer nextVersionNo,
                                   String action,
                                   ResourceSnapshot snapshot,
                                   String actor,
                                   Long sourceVersionId,
                                   String restoreMode,
                                   boolean isolatedPublication) {
    /**
     * 组装常规审批写入上下文，由调用方选择版本恢复方式。
     *
     * @param requestId 审批申请主键
     * @param resourceId 业务资源主键
     * @param nextVersionNo 本次写入的业务版本号
     * @param action 本次申请的生命周期动作
     * @param snapshot 本次操作的资源快照
     * @param actor 当前操作人标识
     * @param sourceVersionId 恢复来源的版本记录主键
     * @param restoreMode 新建、复用或覆盖业务版本的策略
     */
    public ApprovalApplyContext(Long requestId, Long resourceId, Integer nextVersionNo, String action,
                                ResourceSnapshot snapshot, String actor, Long sourceVersionId, String restoreMode) {
        this(requestId, resourceId, nextVersionNo, action, snapshot, actor, sourceVersionId, restoreMode, false);
    }
    /**
     * 组装默认按新版本写入的审批上下文。
     *
     * @param requestId 审批申请主键
     * @param resourceId 业务资源主键
     * @param nextVersionNo 本次写入的业务版本号
     * @param action 本次申请的生命周期动作
     * @param snapshot 本次操作的资源快照
     * @param actor 当前操作人标识
     * @param sourceVersionId 恢复来源的版本记录主键
     */
    public ApprovalApplyContext(Long requestId, Long resourceId, Integer nextVersionNo, String action,
                                ResourceSnapshot snapshot, String actor, Long sourceVersionId) {
        this(requestId, resourceId, nextVersionNo, action, snapshot, actor, sourceVersionId, "NEW");
    }

    /**
     * 判断本次恢复是否应沿用已有业务版本。
     *
     * @return 仅恢复投影或按复用、覆盖策略恢复历史版本时为 true
     */
    public boolean reuseVersion() { return selectingLatest() || "PROJECTION_RESTORE".equals(action) || "RESTORE".equals(action) && ("REUSE".equals(restoreMode) || "OVERWRITE".equals(restoreMode)); }

    /**
     * 判断是否只恢复生效投影，供适配器跳过发布副作用。
     *
     * @return 动作为 PROJECTION_RESTORE 时为 true
     */
    public boolean projectionOnly() { return "PROJECTION_RESTORE".equals(action); }

    /** 切换已有业务版本，保留版本和修订身份，同时通知运行时刷新。 */
    public boolean selectingLatest() { return "SET_LATEST".equals(action); }

    /**
     * 区分工作区写入与正式审批生效。
     *
     * @return 创建、更新或删除草稿时为 true
     */
    public boolean draftWrite() {
        return "DRAFT_CREATE".equals(action) || "DRAFT_UPDATE".equals(action) || "DRAFT_DELETE".equals(action);
    }

    /**
     * 判断是否需要插入新的主记录，避免已预留 ID 的创建审批重复插入。
     *
     * @return 首次创建草稿或创建时尚无资源 ID 时为 true
     */
    public boolean insertRoot() {
        return "DRAFT_CREATE".equals(action) || "CREATE".equals(action) && resourceId == null;
    }
}
