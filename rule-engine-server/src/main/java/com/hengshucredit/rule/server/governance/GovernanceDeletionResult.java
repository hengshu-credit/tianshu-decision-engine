package com.hengshucredit.rule.server.governance;

/**
 * 删除操作的处理结论，未生效草稿可直接删除，已生效资源则先创建待审批的删除申请。
 *
 * @param deleted 是否已直接完成删除
 * @param approvalRequestId 需审批时创建的申请主键，直接删除时为空
 */
public record GovernanceDeletionResult(boolean deleted, Long approvalRequestId) { }
