package com.hengshucredit.rule.server.governance;

/**
 * 当前账户可见项目范围内的任务数量，个人申请统计包含其已识别的历史名称。
 *
 * @param pendingCount 全部待审批申请数
 * @param myDraftCount 本人编辑中的草稿数
 * @param myRequestCount 本人提交或创建的申请总数
 * @param completedCount 已批准、驳回、取消或冲突的申请数
 */
public record GovernanceApprovalSummary(
        long pendingCount,
        long myDraftCount,
        long myRequestCount,
        long completedCount) {
}
