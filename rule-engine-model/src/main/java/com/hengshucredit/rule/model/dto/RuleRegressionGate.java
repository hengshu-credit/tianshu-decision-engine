package com.hengshucredit.rule.model.dto;

import lombok.Data;
import java.util.ArrayList;
import java.util.List;

/** 启用的固定用例执行摘要。保留原有响应字段，配置能否发布由预检报告独立判定。 */
@Data
public class RuleRegressionGate {
    /** 所有启用用例均有有效通过证据或无启用用例时为 true。 */
    private boolean allowed;
    /** 本规则启用的固定用例总数。 */
    private int requiredCount;
    /** 最新证据有效且执行与预期校验均通过的用例数。 */
    private int passedCount;
    /** 当前修订缺少执行证据的用例数。 */
    private int missingCount;
    /** 因内容、依赖或用例变化而证据失效的用例数。 */
    private int staleCount;
    /** 已有未过期证据但尚未通过的用例数，包含执行中用例。 */
    private int failedCount;
    /** 本次固定用例的复核说明。 */
    private String message;
    /** 各启用场景对应的报告标识和校验状态。 */
    private List<CaseStatus> cases = new ArrayList<>();
    /**
     * 单条固定用例在本次发布前的校验结论。按场景或报告标识打开对应详情。
     *
     * @param scenarioId 测试场景主键的字符串形式
     * @param scenarioName 当前场景名称
     * @param reportId 本次核对的报告主键，缺少报告时为空
     * @param status 通过、缺失、失效、运行中或预期校验状态
     */
    public record CaseStatus(String scenarioId, String scenarioName, String reportId, String status) { }
}
