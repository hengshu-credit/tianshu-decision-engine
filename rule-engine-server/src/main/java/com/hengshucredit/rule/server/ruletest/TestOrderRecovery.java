package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.model.dto.ApiScenarioExecutionResponse;
import com.hengshucredit.rule.model.dto.RuleResult;
import java.util.function.Supplier;

/** 已批准生产测试的逐单执行边界。重试沿用原追踪号及引擎断点，不接受新业务参数。 */
public interface TestOrderRecovery {
    ApiScenarioExecutionResponse execute(String traceId, TestRunRequest request, int rowNo,
            String runId, String leaseOwner, int attempt, Supplier<ApiScenarioExecutionResponse> operation);

    /** 只读取断点结论，无法确认时不推断成功或失败。 */
    String status(String runId, int rowNo, String traceId);

    /** 批次恢复时只读已完成订单的统计证据，不重新执行它们。 */
    RuleResult completed(String runId, int rowNo, String traceId);
}
