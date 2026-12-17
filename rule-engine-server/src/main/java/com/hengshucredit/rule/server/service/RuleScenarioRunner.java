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

/** 为控制台运行和已审核导入共用同一套固定用例执行、断言校验和回归证据记录流程。 */
@org.springframework.stereotype.Service
@lombok.RequiredArgsConstructor
public class RuleScenarioRunner {
    private final RuleApiDocScenarioService scenarioService;
    private final RuleExecuteService executeService;
    private final RuleTestExpectationService expectationService;
    private final RuleTestSchemaService testSchemaService;
    private final RuleRegressionEvidenceService regressionEvidence;

    /**
     * 按用例请求解析执行目标，执行后校验预期并完成服务端证据，异常时登记失败。
     *
     * @param definitionId 规则定义主键
     * @param request 本次操作的请求内容
     * @return 执行结果、响应快照、预期校验和报告标识
     */
    public ApiScenarioExecutionResponse run(
            Long definitionId, ApiScenarioExecutionRequest request) {
        return execute(definitionId,request,false);
    }

    /** 旧控制台运行只做离线断言，不能作为生产发布证据。 */
    public ApiScenarioExecutionResponse runOffline(Long definitionId, ApiScenarioExecutionRequest request) {
        return ModelFileStore.localOnly(() -> execute(definitionId, request, true));
    }

    private ApiScenarioExecutionResponse execute(Long definitionId, ApiScenarioExecutionRequest request, boolean offline) {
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
        return evaluate(definitionId,stored,input,config,expected,projectId,target,params,offline);
    }

    /** 生产审批只授权已经核验的目标、项目和输入，用例只参与证据校验，不能补写执行参数。 */
    public ApiScenarioExecutionResponse approved(RuleTestTargetResolver.Target target, Map<String,Object> params,
            RuleApiDocScenario stored, String config, String expected) {
        String archived = stored.getRequestJson();
        Long archivedProject = expectationService.requestProjectId(archived);
        if (archivedProject != null && !archivedProject.equals(target.projectId())) {
            throw new IllegalArgumentException("固定用例与审批执行项目不一致");
        }
        String input = com.hengshucredit.rule.server.artifact.CanonicalJson.write(expectationService.requestParams(archived))
                .equals(com.hengshucredit.rule.server.artifact.CanonicalJson.write(params)) ? archived
                : expectationService.writeJson(Map.of("params",params));
        return evaluate(target.definition().getId(),stored,input,config,expected,target.projectId(),target,params,false);
    }

    private ApiScenarioExecutionResponse evaluate(Long definitionId, RuleApiDocScenario stored, String input,
            String config, String expected, Long projectId, RuleTestTargetResolver.Target target,
            Map<String,Object> params, boolean offline) {
        var run = offline ? null :
                regressionEvidence.begin(
                        definitionId, stored, target, input, config, expected, projectId);
        try {
            RuleResult execution = offline ? executeService.consoleOffline(definitionId,params,projectId,target) :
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
            String reportId = offline ? null : regressionEvidence.complete(run, execution, validation);
            return new ApiScenarioExecutionResponse(
                    execution, responseSnapshot, validation, reportId);
        } catch (RuntimeException failure) {
            if (!offline) regressionEvidence.fail(run, failure);
            throw failure;
        }
    }
}
