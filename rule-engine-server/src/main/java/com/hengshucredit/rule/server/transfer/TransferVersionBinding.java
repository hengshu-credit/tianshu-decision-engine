package com.hengshucredit.rule.server.transfer;

/**
 * 用户预检确认的目标资源及版本身份。导入重新核对归属和快照，避免从同号来源主键或版本号推测目标。
 *
 * @param resourceId 目标业务资源主键
 * @param versionId 目标业务版本对应的绑定或快照主键
 * @param fieldId 目标字段主键，整体资源可为空
 * @param expectedSnapshotId 预检时确认的不可变目标快照主键
 */
public record TransferVersionBinding(Long resourceId, Long versionId, Long fieldId, Long expectedSnapshotId) { }
