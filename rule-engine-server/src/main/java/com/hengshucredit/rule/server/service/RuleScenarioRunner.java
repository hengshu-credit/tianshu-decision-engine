package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.dto.ApiScenarioExecutionRequest;
import com.hengshucredit.rule.model.dto.ApiScenarioExecutionResponse;
import com.hengshucredit.rule.model.dto.ResolvedField;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleTestSchemaRequest;
import com.hengshucredit.rule.model.dto.TestExpectationResult;
import com.hengshucredit.rule.model.entity.RuleApiDocScenario;

import java.util.List;
import java.util.Map;

/** Runs the same saved scenario and records the same regression evidence from the console or a reviewed import. */
@org.springframework.stereotype.Service
@lombok.RequiredArgsConstructor
public class RuleScenarioRunner {
    private final RuleApiDocScenarioService scenarioService;
    private final RuleExecuteService executeService;
    private final RuleTestExpectationService expectationService;
    private final RuleTestSchemaService testSchemaService;
    private final RuleRegressionEvidenceService regressionEvidence;

    public ApiScenarioExecutionResponse run(
            Long definitionId, ApiScenarioExecutionRequest request) {
        if (request == null) throw new IllegalArgumentException("测试请求不能为空");
        RuleApiDocScenario stored =
                request.getScenarioId() == null
                        ? null
                        : scenarioService.getForExecution(definitionId, request.getScenarioId());
        String input =
                request.getRequestJson() != null
                        ? request.getRequestJson()
                        : stored == null ? null : stored.getRequestJson();
        String config =
                request.getExpectationJson() != null
                        ? request.getExpectationJson()
                        : stored == null ? null : stored.getExpectationJson();
        String expected =
                request.getExpectedResponseJson() != null
                        ? request.getExpectedResponseJson()
                        : stored == null ? null : stored.getResponseJson();
        Map<String, Object> params = expectationService.requestParams(input);
        Long projectId =
                request.getProjectId() != null
                        ? request.getProjectId()
                        : expectationService.requestProjectId(input);
        com.hengshucredit.rule.server.service.RuleTestTargetResolver.Target target =
                request.getExecutionSource() == null
                        ? null
                        : executeService.resolveTestTarget(
                                definitionId, request.getExecutionSource(), null, null, projectId);
        var run =
                regressionEvidence.begin(
                        definitionId, stored, target, input, config, expected, projectId);
        try {
            RuleResult execution =
                    target == null
                            ? executeService.testExecute(definitionId, params, projectId)
                            : executeService.testExecuteTarget(target, params);
            String responseSnapshot = expectationService.writeExecutionSnapshot(execution);
            List<ResolvedField> outputs = List.of();
            String schemaError = null;
            if (expectationService.needsOutputSchema(config) && execution.isSuccess()) {
                try {
                    if (target != null) outputs = testSchemaService.outputFields(target);
                    else {
                        RuleTestSchemaRequest schemaRequest = new RuleTestSchemaRequest();
                        schemaRequest.setTargetType("RULE");
                        schemaRequest.setTargetId(definitionId);
                        schemaRequest.setProjectId(projectId);
                        outputs = testSchemaService.build(schemaRequest).getOutputs();
                    }
                } catch (RuntimeException unavailable) {
                    schemaError = unavailable.getMessage();
                }
            }
            TestExpectationResult validation =
                    expectationService.evaluate(config, expected, responseSnapshot, outputs);
            if (schemaError != null) {
                validation.setStatus("INVALID");
                validation.setMessage("输出字段结构读取失败，无法校验预期：" + schemaError);
            }
            String reportId = regressionEvidence.complete(run, execution, validation);
            return new ApiScenarioExecutionResponse(
                    execution, responseSnapshot, validation, reportId);
        } catch (RuntimeException failure) {
            regressionEvidence.fail(run, failure);
            throw failure;
        }
    }
}
