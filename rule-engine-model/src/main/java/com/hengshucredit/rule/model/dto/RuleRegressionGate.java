package com.hengshucredit.rule.model.dto;

import lombok.Data;
import java.util.ArrayList;
import java.util.List;

/** 发布前对启用的固定用例逐项核对回归证据。按允许标记决定能否继续，通过明细区分缺失、过期和失败。 */
@Data
public class RuleRegressionGate {
    /** 所有启用的固定用例均通过时允许继续，无启用用例时也允许继续。 */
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
    /** 当前能否继续发布及需补测的汇总说明。 */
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
