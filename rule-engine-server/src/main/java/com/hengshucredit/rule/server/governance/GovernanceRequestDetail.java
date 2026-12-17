package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.model.entity.GovernanceApprovalEvent;

import java.util.List;

/**
 * 审批详情页的授权数据，聚合申请、差异、流转事件及版本记录，凭据只公开变化标记。
 *
 * @param request 申请公开视图
 * @param diff 目标与变更配置的差异
 * @param events 按流转顺序排列的审批事件
 * @param dependencies 补充可用展示字段的上游依赖
 * @param versions 当前资源可见的版本列表
 * @param credentialChanged 受保护凭据的摘要是否与基线不同
 */
public record GovernanceRequestDetail(
        GovernanceRequestView request,
        ResourceDiff diff,
        List<GovernanceApprovalEvent> events,
        List<java.util.Map<String, Object>> dependencies,
        List<GovernanceVersionView> versions,
        boolean credentialChanged) {
}
