package com.hengshucredit.rule.server.dashboard;

import java.time.LocalDateTime;

/**
 * 描述一次看板查询的时间范围、项目及规则筛选条件。
 *
 * @param projectId 业务所属项目的主键
 * @param projectCode 项目编码
 * @param ruleCode 规则调用编码
 * @param ruleName 规则名称
 * @param startTime 时间范围起点
 * @param endTime 时间范围终点
 */
public record DashboardCriteria(Long projectId,
                                String projectCode,
                                String ruleCode,
                                String ruleName,
                                LocalDateTime startTime,
                                LocalDateTime endTime) {

    /**
     * 使用默认配置完成看板查询条件的初始化。
     *
     * @param projectId 业务所属项目的主键
     * @param projectCode 项目编码
     * @param startTime 时间范围起点
     * @param endTime 时间范围终点
     */
    public DashboardCriteria(Long projectId,
                             String projectCode,
                             LocalDateTime startTime,
                             LocalDateTime endTime) {
        this(projectId, projectCode, null, null, startTime, endTime);
    }

    /**
     * 判断查询是否限定了具体规则。
     *
     * @return 查询是否限定了具体规则
     */
    public boolean hasRuleFilter() {
        return ruleCode != null || ruleName != null;
    }
}
