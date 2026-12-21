package com.hengshucredit.rule.server.controller.sync;

import com.hengshucredit.rule.server.service.ExecutionDispatch;
import com.hengshucredit.rule.server.service.HttpExecutionReceipts;
import com.hengshucredit.rule.server.service.ExecutionOrderResult;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.server.service.ExecutionQueue;
import com.hengshucredit.rule.server.auth.ProjectExecutionGuard;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.openapi.OpenApiContractService;
import com.hengshucredit.rule.server.openapi.OpenOrderResponse;
import com.hengshucredit.rule.server.openapi.OpenResponseRenderer;
import com.hengshucredit.rule.model.dto.RuleExperimentGroupResult;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.model.dto.RuleExperimentExecuteRequest;
import com.hengshucredit.rule.model.dto.RuleExperimentExecuteResult;
import com.hengshucredit.rule.model.dto.RuleExecutionStatus;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.server.service.RuleExperimentService;
import com.hengshucredit.rule.server.service.RuleExecutionStateService;
import com.hengshucredit.rule.server.service.ExecutionOrderResult;
import com.hengshucredit.rule.server.service.RuleExperimentExecutionStateService;
import com.hengshucredit.rule.server.service.RuleDefinitionService;
import com.hengshucredit.rule.server.service.RuleRuntimeCallLogService;
import com.hengshucredit.rule.server.service.RuleIdempotencyService;
import com.alibaba.fastjson.JSON;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;

import java.util.Map;
import java.util.LinkedHashMap;
import java.util.function.Predicate;

/** 面向业务 SDK 和 HTTP 调用方的实验运行及订单查询入口。使用业务凭据确认执行归属，不依赖控制台会话。 */
@RestController
@RequestMapping("/api/rule/runtime")
public class RuleRuntimeController {
    @Resource
    private RuleExperimentService experimentService;
    @Resource private ExecutionQueue executionQueue;
    @Resource private HttpExecutionReceipts receipts;
    @Resource private com.hengshucredit.rule.server.service.RuleProjectService projectService;

    @Resource
    private RuleExecutionStateService stateService;

    @Resource
    private RuleExperimentExecutionStateService experimentStateService;

    @Resource
    private RuleDefinitionService definitionService;

    @Resource
    private RuleRuntimeCallLogService runtimeCallLogService;

    @Resource
    private com.hengshucredit.rule.server.mapper.RulePublishedMapper publishedMapper;

    @Resource
    private com.hengshucredit.rule.server.service.RuleExecuteService executeService;

    @Resource
    private RuleIdempotencyService idempotencyService;
    @Resource private OpenApiContractService openContracts;
    @Resource private OpenResponseRenderer openRenderer;

    /**
     * 从业务请求提取凭据和分流信息，提交一次新的实验执行。
     *
     * @param experimentCode 本次调用的分流实验编码
     * @param request 分流键、业务参数和可选实验版本
     * @param httpRequest 携带业务鉴权与回执信息的 HTTP 请求
     * @return 实验执行结果或可查询的中间状态
     */
    @PostMapping("/experiment/execute/{experimentCode}")
    public ApiResponse<RuleExperimentExecuteResult> executeExperiment(
            @PathVariable String experimentCode,
            @RequestBody(required = false) RuleExperimentExecuteRequest request,
            HttpServletRequest httpRequest) {
        return executeExperiment(experimentCode, request == null ? new RuleExperimentExecuteRequest() : request, httpRequest, null, ProjectAuthContext.from(httpRequest));
    }

    /**
     * 核验实验执行权限并登记或恢复订单，处理重放、容量限制、等待外数与最终结果。
     *
     * @param experimentCode 本次运行或恢复的实验编码
     * @param request 分流键、业务参数和可选实验版本
     * @param httpRequest 携带业务鉴权与回执信息的 HTTP 请求
     * @param resumeTrace 恢复原实验时使用的追踪号，首次调用为空
     * @param auth 已验证的项目、机构或全局调用身份
     * @return 实验结果和追踪号，状态不明时提示继续核对
     */
    private ApiResponse<RuleExperimentExecuteResult> executeExperiment(String experimentCode, RuleExperimentExecuteRequest request,
                                                                      HttpServletRequest httpRequest, String resumeTrace, ProjectAuthContext auth) {
        if (auth == null || (!auth.isGlobalAccess() && auth.getProjectId() == null)) {
            return ApiResponse.fail(PlatformCode.TOKEN_INVALID, "Unauthorized project token");
        }
        RuleExperimentExecutionStateService.Decision activeDecision = null;
        boolean admitted = false;
        ProjectExecutionGuard.Permit permit = null;
        String acceptedTrace = null;
        ProjectAuthContext admissionCaller = auth;
        try {
            String recoveryMode = ExecutionRecoveryMode.resolve(request.getExternalRecoveryMode());
            boolean submit = executionQueue != null && resumeTrace == null;
            String key = resumeTrace == null ? HttpExecutionReceipts.key(httpRequest.getHeader(HttpExecutionReceipts.HEADER),
                    auth, "EXPERIMENT", experimentCode) : null;
            PreparedExperiment prepared;
            if (key == null) prepared = prepareExperiment(experimentCode, request, auth, recoveryMode, resumeTrace, submit);
            else {
                String requestDigest = HttpExecutionReceipts.requestDigest(java.util.Arrays.asList(request, recoveryMode));
                try {
                    prepared = receipts.accept(key, auth, () -> {
                        var fresh = prepareExperiment(experimentCode, request, auth, recoveryMode, null, true);
                        var decision = fresh.decision();
                        Long id = decision.getStatus() == RuleExperimentExecutionStateService.Status.CONFLICT ? null : decision.getStateId();
                        return new HttpExecutionReceipts.Registration<>(fresh, requestDigest, null, id, null);
                    });
                } catch (HttpExecutionReceipts.Replay replay) {
                    acceptedTrace = replay.receipt().trace();
                    String savedDigest = replay.receipt().digest();
                    if (!requestDigest.equals(savedDigest) && !(ExecutionRecoveryMode.DEFAULT.equals(recoveryMode)
                            && HttpExecutionReceipts.requestDigest(java.util.Arrays.asList(request, null)).equals(savedDigest))) {
                        var conflict = ApiResponse.<RuleExperimentExecuteResult>fail(PlatformCode.IDEMPOTENCY_CONFLICT, null);
                        conflict.setTraceId(acceptedTrace);
                        return conflict;
                    }
                    prepared = new PreparedExperiment(auth, experimentStateService.replay(acceptedTrace));
                }
            }
            admissionCaller = prepared.caller();
            var decision = prepared.decision();
            acceptedTrace = decision.getTraceId();
            activeDecision = decision.isClaimed() ? decision : null;
            if (decision.getStatus() == RuleExperimentExecutionStateService.Status.COMPLETED) {
                var completed = ApiResponse.ok(publicExperiment(decision.getResult()));
                completed.setTraceId(acceptedTrace);
                return completed;
            }
            if (decision.getStatus() == RuleExperimentExecutionStateService.Status.CONFLICT) {
                var conflict = ApiResponse.<RuleExperimentExecuteResult>fail(PlatformCode.IDEMPOTENCY_CONFLICT, null);
                conflict.setTraceId(acceptedTrace);
                return conflict;
            }
            if (decision.getStatus() == RuleExperimentExecutionStateService.Status.IN_PROGRESS) {
                var state = decision.state();
                if (state != null && !"PENDING".equals(ExecutionOrderResult.disposition(state.status(), state.leaseUntil())))
                    return ExecutionOrderResult.failure("SUCCEEDED".equals(state.status()) ? "OUTCOME_UNKNOWN" : state.status(), acceptedTrace, state.attemptNo(), null);
                var response = ApiResponse.<RuleExperimentExecuteResult>fail(PlatformCode.EXECUTION_IN_PROGRESS, state == null ? null : state.status());
                response.setTraceId(acceptedTrace);
                return response;
            }
            if (submit) {
                admitted = executionQueue.enter(admissionCaller);
                if (!admitted) return executionQueue.defer(true, acceptedTrace);
                permit = executionQueue.permit(auth);
            }
            if (decision.getStatus() == RuleExperimentExecutionStateService.Status.QUEUED) {
                var claim = experimentStateService.claimAccepted(decision.getStateId(),decision.getAttemptNo(),acceptedTrace);
                if (claim == null) {
                    var existing = experimentStateService.replay(acceptedTrace);
                    if (existing.getStatus() == RuleExperimentExecutionStateService.Status.COMPLETED)
                        return ApiResponse.ok(publicExperiment(existing.getResult()));
                    var state = existing.state();
                    if (!"PENDING".equals(ExecutionOrderResult.disposition(state.status(), state.leaseUntil())))
                        return ExecutionOrderResult.failure("SUCCEEDED".equals(state.status()) ? "OUTCOME_UNKNOWN" : state.status(),
                                acceptedTrace, state.attemptNo(), null);
                    return ExecutionQueue.pending(acceptedTrace);
                }
                decision = claim;
                activeDecision = claim;
            }
            decision.setExternalRecoveryMode(submit ? decision.acceptedRecoveryMode() : recoveryMode);
            final var running = decision;
            RuleExperimentExecuteResult result = experimentStateService.withLease(running, () -> experimentService.executeForCaller(
                    experimentCode, auth, request, running.getTraceId()));
            experimentStateService.complete(decision, result);
            activeDecision = null;
            if (result == null) return ExecutionOrderResult.failure("FAILED_RETRYABLE", acceptedTrace, decision.getAttemptNo(), "实验执行结果为空");
            return ApiResponse.ok(publicExperiment(result));
        } catch (RuleExperimentExecutionStateService.ConfigurationConflict mismatch) {
            if (!experimentReleasedWithoutUncertainty(activeDecision, mismatch.getMessage())) return uncertainExperiment(acceptedTrace);
            var response = ApiResponse.<RuleExperimentExecuteResult>fail(PlatformCode.RESOURCE_CONFLICT, mismatch.getMessage());
            response.setTraceId(acceptedTrace);
            return response;
        } catch (RuleExperimentExecutionStateService.StrategyInProgress running) {
            try { if (activeDecision != null) experimentStateService.awaitStrategy(activeDecision); }
            catch (RuntimeException unavailable) { return uncertainExperiment(acceptedTrace); }
            return ExecutionQueue.pending(acceptedTrace);
        } catch (ProjectExecutionGuard.Rejected busy) {
            return acceptedTrace == null ? ApiResponse.fail(PlatformCode.CAPACITY_EXCEEDED,null)
                    : executionQueue.defer(true, acceptedTrace);
        } catch (IllegalArgumentException | PlatformException e) {
            if (!experimentReleasedWithoutUncertainty(activeDecision, e.getMessage())) return uncertainExperiment(acceptedTrace);
            var response = ApiResponse.<RuleExperimentExecuteResult>fail(e);
            response.setTraceId(acceptedTrace);
            return response;
        } catch (RuntimeException e) {
            if (!experimentReleasedWithoutUncertainty(activeDecision, e.getMessage())) return uncertainExperiment(acceptedTrace);
            var failed = ApiResponse.<RuleExperimentExecuteResult>fail(com.hengshucredit.rule.model.PlatformCode.SYSTEM_ERROR, "实验执行异常");
            failed.setTraceId(acceptedTrace);
            return failed;
        } finally {
            if (permit != null) permit.close();
            if (admitted) executionQueue.leave(admissionCaller);
        }
    }

    /**
     * 异常时释放实验执行资格，检查是否还有不能确认的分派状态。
     *
     * @param decision 本次实验的幂等决定
     * @param error 本次异常原因
     * @return 能够确认没有待核实分派时为 true
     */
    private boolean experimentReleasedWithoutUncertainty(RuleExperimentExecutionStateService.Decision decision, String error) {
        if (decision == null) return true;
        try {
            experimentStateService.release(decision, error);
            return decision.state() == null || decision.state().dispatchJson() == null;
        }
        catch (RuntimeException unavailable) { return false; }
    }

    /**
     * 返回暂时无法确认实验结果的响应，让调用方核实原订单。
     *
     * @param trace 原始执行订单的追踪号
     * @return 附原追踪号的结果未知响应
     */
    private ApiResponse<RuleExperimentExecuteResult> uncertainExperiment(String trace) {
        var response = ApiResponse.<RuleExperimentExecuteResult>fail(PlatformCode.EXECUTION_UNKNOWN, "暂时无法确认实验订单结果，请按追踪号核实");
        response.setTraceId(trace);
        return response;
    }

    /**
     * 实验通过访问校验后的分派信息。
     *
     * @param caller 包含实际执行项目的调用身份
     * @param decision 实验订单受理或恢复的判定
     */
    private record PreparedExperiment(ProjectAuthContext caller, RuleExperimentExecutionStateService.Decision decision) {}

    /**
     * 核验可调用的启用实验，按指定版本或当前配置生成指纹，再选择排队、执行或恢复。
     *
     * @param code 实验编码
     * @param request 分流键、业务参数和可选实验版本
     * @param auth 已验证的项目、机构或全局调用身份
     * @param recoveryMode 外部来源恢复处理策略
     * @param resumeTrace 恢复原实验时使用的追踪号，首次调用为空
     * @param submit 是否先将实验登记入队
     * @return 实际调用身份及对应的实验订单决策
     */
    private PreparedExperiment prepareExperiment(String code, RuleExperimentExecuteRequest request, ProjectAuthContext auth,
                                                 String recoveryMode, String resumeTrace, boolean submit) {
        var experiment = experimentService.getOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.hengshucredit.rule.model.entity.RuleExperiment>()
                .eq(com.hengshucredit.rule.model.entity.RuleExperiment::getExperimentCode, code)
                .eq(com.hengshucredit.rule.model.entity.RuleExperiment::getStatus, 1));
        if (!experimentService.availableToCaller(experiment, auth))
            throw new PlatformException(PlatformCode.RESOURCE_NOT_FOUND, "Experiment not found");
        Long projectId = experiment.getProjectId() == null ? Long.valueOf(0) : experiment.getProjectId();
        var caller = auth.isInstitutionAccess() ? auth.withExecutionProject(projectId) : auth;
        var dispatch = ExecutionDispatch.of(auth, request.getClientAppName(), true, recoveryMode);
        String digest = "FIXED".equals(request.getVersionMode()) ? experimentService.fixedFingerprint(experiment,request.getVersionId())
                : experimentService.executionFingerprint(experiment);
        var decision = submit ? experimentStateService.enqueue(projectId, experiment.getId(), code, request, digest, dispatch)
                : experimentStateService.begin(projectId, experiment.getId(), code, request, digest, resumeTrace, dispatch);
        return new PreparedExperiment(caller, decision);
    }

    /**
     * 校验订单调用者与项目归属后查询规则或实验进度，对无法验证的结果标记人工核对。
     *
     * @param traceId 逻辑执行的根追踪号
     * @param httpRequest 携带业务鉴权与回执信息的 HTTP 请求
     * @return 当前状态、轮询建议及可展示的结果或中间步骤
     */
    @GetMapping("/executions/{traceId}")
    public ApiResponse<RuleExecutionStatus> getExecutionStatus(@PathVariable String traceId,
                                                       HttpServletRequest httpRequest) {
        ProjectAuthContext auth = ProjectAuthContext.from(httpRequest);
        if (auth == null || (!auth.isGlobalAccess() && auth.getProjectId() == null)) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.TOKEN_INVALID, "Unauthorized project token");
        }
        RuleExecutionStateService.State state = stateService.findByRootTraceId(traceId);
        if (state == null) {
            var experiment = experimentByTrace(traceId, auth);
            if (experiment != null) {
                RuleExecutionStatus status = new RuleExecutionStatus();
                status.setTraceId(traceId);
                status.setStatus(experiment.status());
                status.setPollingDisposition(ExecutionOrderResult.disposition(experiment.status(), experiment.leaseUntil()));
                status.setAttemptNo(experiment.attemptNo());
                status.setExpireTime(experiment.expireTime());
                try {
                    if ("SUCCEEDED".equals(experiment.status())) {
                        var completed = RuleExperimentExecutionStateService.readSuccessfulResult(experiment.resultJson(), traceId);
                        var group = completed.getProductionGroup();
                        if (group != null && group.isSuccess()) {
                            var business = new RuleResult();
                            business.setTraceId(traceId);
                            business.setSuccess(true);
                            business.setResult(group.getResult());
                            status.setResult(business);
                        }
                    }
                } catch (com.hengshucredit.rule.model.PlatformException | IllegalArgumentException | com.alibaba.fastjson.JSONException invalid) {
                    markUnverified(status);
                }
                return ApiResponse.ok(status);
            }
        }
        if (!canReadState(auth, state, true)) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "Execution status not found");
        }
        RuleExecutionStatus status = new RuleExecutionStatus();
        status.setTraceId(state.rootTraceId());
        status.setStatus(state.status());
        status.setPollingDisposition(ExecutionOrderResult.disposition(state.status(), state.leaseUntil()));
        status.setAttemptNo(state.attemptNo());
        var dispatch = state.dispatch();
        boolean open = dispatch != null && dispatch.openContract();
        if (!open) {
            status.setRevisionId(state.currentRevisionId());
            status.setArtifactDigest(state.artifactDigest());
            status.setErrorMessage(state.errorMessage());
        }
        status.setExpireTime(state.expireTime());
        if (isTerminalSuccess(state)) {
            try {
                if (open && dispatch.openResponse() == null) status.setPollingDisposition("REVIEW");
                else status.setResult(visibleResult(state, stateService.completedResult(state)));
            } catch (com.hengshucredit.rule.model.PlatformException invalid) {
                markUnverified(status);
            }
        } else if (!open) {
            status.setIntermediate(intermediateState(state));
        }
        return ApiResponse.ok(status);
    }

    /**
     * 从检查点中选取步骤状态和允许公开的元信息，排除敏感输入及原始报文。
     *
     * @param state 按根追踪号读取的规则订单状态
     * @return 脱敏后的进度，解析异常时仅提示存在检查点
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> intermediateState(RuleExecutionStateService.State state) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", state.status());
        result.put("attemptNo", state.attemptNo());
        result.put("traceId", state.rootTraceId());
        result.put("errorMessage", state.errorMessage());
        if (state.checkpointJson() == null || state.checkpointJson().isBlank()) return result;
        try {
            Map<String, Object> checkpoint = JSON.parseObject(state.checkpointJson(), Map.class);
            Object sourceStates = checkpoint.get("sourceStates");
            if (sourceStates instanceof Map<?, ?>) result.put("sourceStates", sourceStates);
            Object steps = checkpoint.get("steps");
            if (steps instanceof Map<?, ?> rawSteps) {
                Map<String, Object> safeSteps = new LinkedHashMap<>();
                rawSteps.forEach((key, value) -> {
                    if (!(value instanceof Map<?, ?> raw)) return;
                    Map<String, Object> safe = new LinkedHashMap<>();
                    for (String field : new String[]{"sourceKey", "sourceType", "status"}) {
                        if (raw.containsKey(field)) safe.put(field, raw.get(field));
                    }
                    if (raw.get("metadata") instanceof Map<?, ?> metadata) {
                        Map<String, Object> safeMetadata = new LinkedHashMap<>();
                        for (String field : new String[]{"scriptName", "variableId", "apiConfigId",
                                "kind", "stepId", "completedStepIds", "taskId", "traceId", "resultMode", "callId"}) {
                            if (metadata.containsKey(field)) safeMetadata.put(field, metadata.get(field));
                        }
                        if (!safeMetadata.isEmpty()) safe.put("metadata", safeMetadata);
                    }
                    safeSteps.put(String.valueOf(key), safe);
                });
                result.put("steps", safeSteps);
            }
        } catch (RuntimeException ignored) {
            result.put("checkpointAvailable", true);
        }
        return result;
    }

    /**
     * 当已保存结果无法核实，原地清空返回结果并将轮询建议改为 REVIEW。
     *
     * @param status 待交给调用方的执行状态对象
     */
    private static void markUnverified(RuleExecutionStatus status) {
        status.setPollingDisposition("REVIEW");
        status.setResult(null);
        status.setErrorMessage("订单结果无法验证，请按追踪号核实");
    }

    /**
     * 为未取得最终结果的订单生成等待、失败或需核实的响应。
     *
     * @param trace 原始执行订单的追踪号
     * @param state 订单当前阶段
     * @param attempt 本次执行尝试序号
     * @param disposition 建议调用方采用的轮询处理方式
     * @param error 已知的失败或未决原因
     * @return 携带追踪号、阶段和尝试序号的统一响应
     */
    private ApiResponse<?> orderOutcome(String trace, String state, int attempt, String disposition, String error) {
        var meta = Map.of("traceId",trace,"status",state,"attemptNo",attempt,"pollingDisposition",disposition);
        var response = "PENDING".equals(disposition)
                ? ApiResponse.fail(PlatformCode.RESULT_PENDING, "订单已登记，正在处理", meta)
                : ApiResponse.fail("FAILED".equals(disposition) ? PlatformCode.RESULT_ERROR : PlatformCode.EXECUTION_UNKNOWN,
                    error == null || error.isBlank() ? "订单状态 " + state + "，请按追踪号核实" : error, meta);
        response.setTraceId(trace);
        return response;
    }

    /**
     * 单独读取已完成订单的结果，客户端超时后可凭原追踪号查询，无需再次提交。
     *
     * @param traceId 逻辑执行的根追踪号
     * @param httpRequest 携带业务鉴权与回执信息的 HTTP 请求
     * @return 已验证的规则或实验结果，尚未完成时返回状态和轮询提示
     */
    @GetMapping("/executions/{traceId}/result")
    public ApiResponse<?> getExecutionResult(@PathVariable String traceId,
                                   HttpServletRequest httpRequest) {
        ProjectAuthContext auth = ProjectAuthContext.from(httpRequest);
        if (auth == null || (!auth.isGlobalAccess() && auth.getProjectId() == null)) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.TOKEN_INVALID, "Unauthorized project token");
        }
        RuleExecutionStateService.State state = stateService.findByRootTraceId(traceId);
        if (state == null) {
            var experiment = experimentByTrace(traceId, auth);
            if (experiment != null) {
                String disposition = ExecutionOrderResult.disposition(experiment.status(), experiment.leaseUntil());
                if ("SUCCEEDED".equals(disposition)) {
                    try {
                        var response = ApiResponse.ok(publicExperiment(RuleExperimentExecutionStateService.readSuccessfulResult(experiment.resultJson(), traceId)));
                        response.setTraceId(traceId);
                        return response;
                    } catch (com.hengshucredit.rule.model.PlatformException invalid) {
                        return orderOutcome(traceId,experiment.status(),experiment.attemptNo(),"REVIEW",invalid.getDetail());
                    }
                }
                return orderOutcome(traceId,experiment.status(),experiment.attemptNo(),disposition,null);
            }
        }
        if (!canReadState(auth, state, false)) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "Execution result not found");
        }
        var dispatch = state.dispatch();
        boolean open = dispatch != null && dispatch.openContract();
        if (!isTerminalSuccess(state)) {
            return orderOutcome(traceId,state.status(),state.attemptNo(),ExecutionOrderResult.disposition(state.status(),state.leaseUntil()),open ? null : state.errorMessage());
        }
        try {
            var response = ApiResponse.ok(open ? visibleResult(state, stateService.completedResult(state)) : stateService.publicResult(state));
            response.setTraceId(traceId);
            return response;
        } catch (com.hengshucredit.rule.model.PlatformException invalid) {
            return orderOutcome(traceId,state.status(),state.attemptNo(),"REVIEW",invalid.getDetail());
        }
    }

    /**
     * 使用原订单参数按追踪号恢复可重试执行，复核调用主体与输入摘要，避免跨订单恢复。
     *
     * @param traceId 逻辑执行的根追踪号
     * @param body 可选的恢复策略和原单业务参数
     * @param httpRequest 携带业务鉴权与回执信息的 HTTP 请求
     * @return 恢复执行或重放的业务结果及订单状态
     */
    @PostMapping("/executions/{traceId}/resume")
    public ApiResponse<?> resumeExecution(@PathVariable String traceId,
                                @RequestBody(required = false) Map<String, Object> body,
                                HttpServletRequest httpRequest) {
        ProjectAuthContext auth = ProjectAuthContext.from(httpRequest);
        if (auth == null || (!auth.isGlobalAccess() && auth.getProjectId() == null)) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.TOKEN_INVALID, "Unauthorized project token");
        }
        RuleExecutionStateService.State state = stateService.findByRootTraceId(traceId);
        if (state == null) {
            var experiment = experimentByTrace(traceId, auth);
            if (experiment != null) {
                Predicate<Map<String, Object>> matchesOriginal = candidate -> experiment.request() != null
                        && CanonicalJson.write(candidate).equals(CanonicalJson.write(experiment.request().getParams()));
                ExecutionRecoveryMode.Resume resume;
                try { resume = ExecutionRecoveryMode.resume(body, matchesOriginal); }
                catch (IllegalArgumentException | PlatformException invalid) { return ApiResponse.fail(invalid); }
                var params = resume.params();
                if ("SUCCEEDED".equals(experiment.status()) && params != null && !matchesOriginal.test(params))
                    return ApiResponse.fail(PlatformCode.IDEMPOTENCY_CONFLICT, "恢复入参与原实验订单不一致");
                if ("FAILED_FINAL".equals(experiment.status()) || "OUTCOME_UNKNOWN".equals(experiment.status()) || "SUCCEEDED".equals(experiment.status()))
                    return getExecutionResult(traceId, httpRequest);
                if (experiment.request() == null) return ApiResponse.fail(PlatformCode.RESOURCE_CONFLICT, "历史实验未保存原请求，请按原订单号重试");
                if (params != null) experiment.request().setParams(params);
                experiment.request().setExternalRecoveryMode(resume.mode());
                var original = executionQueue == null ? auth : executionQueue.resumeIdentity(auth, experiment.projectId(), experiment.dispatchJson());
                if (original == null) return ApiResponse.fail(PlatformCode.PERMISSION_DENIED, null);
                return executeExperiment(experiment.experimentCode(), experiment.request(), httpRequest, traceId, original);
            }
        }
        if (!canReadState(auth, state, false)) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "Execution state not found");
        }
        var executionAuth = executionQueue == null ? auth : executionQueue.resumeIdentity(auth, state.projectId(), state.dispatchJson());
        if (executionAuth == null) return ApiResponse.fail(PlatformCode.PERMISSION_DENIED, null);
        var originalDispatch = state.dispatch();
        if (originalDispatch != null && originalDispatch.openContract()) {
            if (originalDispatch.openResponse() == null)
                return orderOutcome(traceId,state.status(),state.attemptNo(),"REVIEW","缺少原开放接口响应契约，请使用原接单回执核实");
            try {
                var contract = openContracts.resolve(executionAuth.getAuthId(), executionAuth.getAuthCode(), state.ruleCode());
                if (!java.util.Objects.equals(contract.executionProjectId(), state.projectId())
                        || !java.util.Objects.equals(contract.getPublished().getDefinitionId(), state.definitionId()))
                    return ApiResponse.fail(PlatformCode.PERMISSION_DENIED, null);
            } catch (com.hengshucredit.rule.server.openapi.OpenApiException denied) {
                return ApiResponse.fail(PlatformCode.PERMISSION_DENIED, null);
            }
        }
        ExecutionRecoveryMode.Resume resume;
        try { resume = ExecutionRecoveryMode.resume(body, candidate -> idempotencyService.sameRequest(state, candidate)); }
        catch (IllegalArgumentException | PlatformException invalid) { return ApiResponse.fail(invalid); }
        var params = resume.params();
        if (isTerminalSuccess(state) || "FAILED_FINAL".equals(state.status()) || "OUTCOME_UNKNOWN".equals(state.status())) {
            if (params != null && !idempotencyService.sameRequest(state, params)) return ApiResponse.fail(PlatformCode.IDEMPOTENCY_CONFLICT, null);
            return getExecutionResult(traceId, httpRequest);
        }
        if (originalDispatch != null && state.currentRevisionId() == null && (state.artifactDigest() == null || state.artifactDigest().isBlank()))
            return orderOutcome(traceId,state.status(),state.attemptNo(),"REVIEW","接单时的规则修订和制品摘要均缺失，请人工核实");
        var publishedQuery = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getDefinitionId, state.definitionId()).eq(RulePublished::getStatus, 1);
        com.hengshucredit.rule.server.mapper.RulePublishedMapper.restrictToExecutionProject(publishedQuery, state.projectId());
        if (state.currentRevisionId() != null) {
            publishedQuery.eq(RulePublished::getRevisionId, state.currentRevisionId());
        } else {
            publishedQuery.last("LIMIT 1");
        }
        RulePublished published = publishedMapper.selectOne(publishedQuery);
        if (published == null) return ApiResponse.fail(PlatformCode.RULE_NOT_FOUND, "Published rule not found");
        if (state.artifactDigest() != null && !state.artifactDigest().equals(published.getArtifactDigest()))
            return ApiResponse.fail(PlatformCode.RESOURCE_CONFLICT, "原订单的策略制品已变化，请核对策略修订后恢复");
        Map<String, Object> resumeParams = params == null ? idempotencyService.requestParams(state) : params;
        if (resumeParams == null) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_CONFLICT, "订单检查点未保存原始入参，请提供原订单入参恢复");
        RuleIdempotencyService.Decision decision;
        try {
            decision = idempotencyService.resumeByTrace(state, published, resumeParams);
            decision.setExternalRecoveryMode(resume.mode());
        } catch (IllegalArgumentException error) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_CONFLICT, error.getMessage());
        }
        if (!decision.isClaimed()) {
            var latest = stateService.findByRootTraceId(traceId);
            if (latest != null && !"RUNNING".equals(latest.status()) && !"QUEUED".equals(latest.status()))
                return getExecutionResult(traceId, httpRequest);
            var busy = ApiResponse.fail(PlatformCode.EXECUTION_IN_PROGRESS, "相同订单正在其他节点执行或等待领取");
            busy.setTraceId(traceId);
            return busy;
        }
        try {
            RuleResult result = idempotencyService.withDecision(decision, () -> {
                return executeService.executePublished(published,
                            resumeParams,
                            state.projectId(), originalDispatch == null ? "RUNTIME_RESUME" : originalDispatch.clientAppName(), executionAuth,
                            originalDispatch == null || originalDispatch.traceEnabled(),
                            originalDispatch == null || (originalDispatch.recordTrace() == null ? originalDispatch.traceEnabled() : originalDispatch.recordTrace()));
            });
            idempotencyService.complete(decision, result, null);
            return ApiResponse.ok(visibleResult(state, result));
        } catch (RuntimeException error) {
            idempotencyService.release(decision, error.getMessage());
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.SYSTEM_ERROR, originalDispatch != null && originalDispatch.openContract() ? "恢复执行失败，请按追踪号核实" : "恢复执行失败: " + error.getMessage());
        }
    }

    /**
     * 按接单时的接口类型选择查询结果。开放接口必须使用当时冻结的响应契约做投影。
     *
     * @param state 包含原始分派信息的订单状态
     * @param raw 已保存的引擎执行结果
     * @return 调用者可见的规则结果
     */
    private RuleResult visibleResult(RuleExecutionStateService.State state, RuleResult raw) {
        var saved = state.dispatch();
        return saved != null && saved.openContract()
                ? OpenOrderResponse.project(saved.openResponse(), raw, state.rootTraceId(), openRenderer) : raw;
    }

    /**
     * 对外返回实验执行状态和生产组的业务结果，避免暴露其他组的内部执行信息。
     *
     * @param internal 包含各分组详情的内部执行结果
     * @return 只保留对外字段的实验结果副本
     */
    private static RuleExperimentExecuteResult publicExperiment(RuleExperimentExecuteResult internal) {
        var result = new RuleExperimentExecuteResult();
        result.setExperimentTraceId(internal.getExperimentTraceId());
        result.setExperimentCode(internal.getExperimentCode());
        result.setSuccess(internal.isSuccess());
        result.setPlatformCode(internal.getPlatformCode());
        result.setExecuteTimeMs(internal.getExecuteTimeMs());
        var production = internal.getProductionGroup();
        if (production != null) {
            var business = new RuleExperimentGroupResult();
            business.setSuccess(production.isSuccess());
            if (production.isSuccess()) business.setResult(production.getResult());
            result.setProductionGroup(business);
        }
        return result;
    }

    @jakarta.annotation.Resource private com.hengshucredit.rule.server.billing.BillingExecution billingExecution;
    /**
     * 查找当前调用者、项目和计费权限均允许读取的实验订单。
     *
     * @param trace 原始执行订单的追踪号
     * @param auth 已验证的项目、机构或全局调用身份
     * @return 可访问的实验请求，未命中或不允许读取时为空
     */
    private RuleExperimentExecutionStateService.TraceRequest experimentByTrace(String trace, ProjectAuthContext auth) {
        if (experimentStateService == null) return null;
        var found = experimentStateService.byTrace(trace);
        return found != null && ExecutionDispatch.sameCaller(auth, found.dispatchJson())
                && (billingExecution == null || billingExecution.permittedExperiment(trace))
                && ownsProject(auth, found.projectId())
                ? found : null;
    }

    /**
     * 按凭据类型校验执行项目，机构凭据还需确认项目当前可用。
     *
     * @param auth 已验证的项目、机构或全局调用身份
     * @param projectId 订单实际所属项目主键
     * @return 当前调用主体获准访问指定项目时为 true
     */
    private boolean ownsProject(ProjectAuthContext auth, Long projectId) {
        if (auth.isInstitutionAccess()) return projectService.isInstitutionProjectAvailable(auth, projectId);
        return auth.isGlobalAccess() || java.util.Objects.equals(projectId, auth.getProjectId());
    }

    /**
     * 先核验同一调用人和计费许可，再校验项目归属。兼容查询可复核旧全局规则的项目关联。
     *
     * @param auth 已验证的项目、机构或全局调用身份
     * @param state 按根追踪号读取的规则订单状态
     * @param allowLegacyStatus 是否允许对历史全局规则按项目可用性兼容判断
     * @return 该主体可以读取这份状态时为 true
     */
    private boolean canReadState(ProjectAuthContext auth, RuleExecutionStateService.State state, boolean allowLegacyStatus) {
        if (state == null || state.parentExperimentTrace() != null || !stateService.sameCaller(auth, state)) return false;
        if (billingExecution != null && !billingExecution.permitted(state)) return false;
        if (ownsProject(auth, state.projectId())) return true;
        return allowLegacyStatus && !auth.isInstitutionAccess() && (state.projectId() == null || state.projectId() == 0)
                && definitionService.isDefinitionAvailableInProject(state.definitionId(), auth.getProjectId());
    }

    /**
     * 检查规则订单是否已明确成功结束。
     *
     * @param state 按根追踪号读取的规则订单状态
     * @return 状态存在且为 SUCCEEDED 时为 true
     */
    private boolean isTerminalSuccess(RuleExecutionStateService.State state) {
        return state != null && "SUCCEEDED".equals(state.status());
    }

    /**
     * 按调用标识读取一次外数请求与响应。普通令牌限定在本项目，机构凭据和受计费范围限制的凭据禁止读取。
     *
     * @param callId 执行结果中关联的逻辑外数调用标识
     * @param httpRequest 携带业务鉴权与回执信息的 HTTP 请求
     * @return 受控报文详情，未找到或未授权时返回对应错误
     */
    @GetMapping("/external-calls/{callId}")
    public ApiResponse<Map<String, Object>> getExternalCallPayload(@PathVariable String callId,
                                                           HttpServletRequest httpRequest) {
        ProjectAuthContext auth = ProjectAuthContext.from(httpRequest);
        if (auth == null || (!auth.isGlobalAccess() && auth.getProjectId() == null)) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.TOKEN_INVALID, "Unauthorized project token");
        }
        if (auth.isInstitutionAccess() || billingExecution != null
                && billingExecution.syncScope(auth.getAuthId(), auth.getProjectId()).restricted())
            return ApiResponse.fail(PlatformCode.PERMISSION_DENIED, null);
        Map<String, Object> payload = runtimeCallLogService.payloadByCallId(callId,
                auth.isGlobalAccess() ? null : auth.getProjectId());
        if (payload == null || payload.isEmpty()) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "External call not found");
        return ApiResponse.ok(payload);
    }
}
