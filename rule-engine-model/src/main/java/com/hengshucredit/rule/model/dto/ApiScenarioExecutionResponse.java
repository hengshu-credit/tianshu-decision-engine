package com.hengshucredit.rule.model.dto;

/**
 * 一次场景试跑的结果。分别检查规则执行和预期校验，已记录的报告可用于查询回归证据。
 *
 * @param execution 规则实际执行结果
 * @param responseJson 按本次执行生成的响应快照
 * @param validation 独立的预期校验结果
 * @param reportId 服务端生成的回归报告标识，未记录时可为空
 */
public record ApiScenarioExecutionResponse(RuleResult execution, String responseJson,
                                           TestExpectationResult validation, String reportId) {
    /**
     * 包装无需关联回归报告的试跑结果，将报告标识留空。
     *
     * @param execution 规则执行结果
     * @param responseJson 本次实际响应的 JSON 快照
     * @param validation 预期比较结果
     */
    public ApiScenarioExecutionResponse(RuleResult execution, String responseJson, TestExpectationResult validation) {
        this(execution, responseJson, validation, null);
    }
}
