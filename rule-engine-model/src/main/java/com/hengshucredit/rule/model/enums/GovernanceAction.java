package com.hengshucredit.rule.model.enums;

/** 资源审批通过后要执行的业务操作。创建草稿时指定，审批单进度由 {@link GovernanceRequestStatus} 表示。 */
public enum GovernanceAction {
    /** 新增业务资源。 */
    CREATE,
    /** 按草稿更新现有资源。 */
    UPDATE,
    /** 将已停用的资源恢复为可用。 */
    ENABLE,
    /** 暂停使用并保留配置。 */
    DISABLE,
    /** 申请删除目标资源。 */
    DELETE,
    /** 以历史版本的内容申请恢复。 */
    RESTORE
}
