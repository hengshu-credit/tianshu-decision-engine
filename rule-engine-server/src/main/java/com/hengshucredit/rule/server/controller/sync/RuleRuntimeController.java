package com.hengshucredit.rule.server.controller.sync;

import com.hengshucredit.rule.server.service.ExecutionDispatch;
import com.hengshucredit.rule.server.service.HttpExecutionReceipts;
import com.hengshucredit.rule.server.service.ExecutionOrderResult;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.server.service.ExecutionQueue;
import com.hengshucredit.rule.server.auth.ProjectExecutionGuard;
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

/** 面向业务 SDK/HTTP 的项目运行入口，不暴露控制台会话。 */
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

    @PostMapping("/experiment/execute/{experimentCode}")
    public ApiResponse<RuleExperimentExecuteResult> executeExperiment(
            @PathVariable String experimentCode,
            @RequestBody(required = false) RuleExperimentExecuteRequest request,
            HttpServletRequest httpRequest) {
        return executeExperiment(experimentCode, request == null ? new RuleExperimentExecuteRequest() : request, httpRequest, null, ProjectAuthContext.from(httpRequest));
    }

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
            String recoveryMode = com.hengshucredit.rule.server.openapi.OpenApiContract.IdempotencyConfig.requireRecoveryMode(
                    httpRequest.getParameter("externalRecoveryMode"));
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
                    if (!requestDigest.equals(replay.receipt().digest())) {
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

    private boolean experimentReleasedWithoutUncertainty(RuleExperimentExecutionStateService.Decision decision, String error) {
        if (decision == null) return true;
        try {
            experimentStateService.release(decision, error);
            return decision.state() == null || decision.state().dispatchJson() == null;
        }
        catch (RuntimeException unavailable) { return false; }
    }

    private ApiResponse<RuleExperimentExecuteResult> uncertainExperiment(String trace) {
        var response = ApiResponse.<RuleExperimentExecuteResult>fail(PlatformCode.EXECUTION_UNKNOWN, "暂时无法确认实验订单结果，请按追踪号核实");
        response.setTraceId(trace);
        return response;
    }

    private record PreparedExperiment(ProjectAuthContext caller, RuleExperimentExecutionStateService.Decision decision) {}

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

    private static void markUnverified(RuleExecutionStatus status) {
        status.setPollingDisposition("REVIEW");
        status.setResult(null);
        status.setErrorMessage("订单结果无法验证，请按追踪号核实");
    }

    private ApiResponse<?> orderOutcome(String trace, String state, int attempt, String disposition, String error) {
        var meta = Map.of("traceId",trace,"status",state,"attemptNo",attempt,"pollingDisposition",disposition);
        var response = "PENDING".equals(disposition)
                ? ApiResponse.fail(PlatformCode.RESULT_PENDING, "订单已登记，正在处理", meta)
                : ApiResponse.fail("FAILED".equals(disposition) ? PlatformCode.RESULT_ERROR : PlatformCode.EXECUTION_UNKNOWN,
                    error == null || error.isBlank() ? "订单状态 " + state + "，请按追踪号核实" : error, meta);
        response.setTraceId(trace);
        return response;
    }

    /** 单独读取已完成订单结果，客户端超时后不必重复提交执行请求。 */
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

    /** 使用原订单入参按 trace 恢复可重试执行；服务端校验摘要以防止跨订单恢复。 */
    @PostMapping("/executions/{traceId}/resume")
    public ApiResponse<?> resumeExecution(@PathVariable String traceId,
                                @RequestBody(required = false) Map<String, Object> params,
                                HttpServletRequest httpRequest) {
        ProjectAuthContext auth = ProjectAuthContext.from(httpRequest);
        if (auth == null || (!auth.isGlobalAccess() && auth.getProjectId() == null)) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.TOKEN_INVALID, "Unauthorized project token");
        }
        RuleExecutionStateService.State state = stateService.findByRootTraceId(traceId);
        if (state == null) {
            var experiment = experimentByTrace(traceId, auth);
            if (experiment != null) {
                if ("SUCCEEDED".equals(experiment.status()) && params != null && (experiment.request() == null ||
                        !com.hengshucredit.rule.server.artifact.CanonicalJson.write(params).equals(
                                com.hengshucredit.rule.server.artifact.CanonicalJson.write(experiment.request().getParams()))))
                    return ApiResponse.fail(PlatformCode.IDEMPOTENCY_CONFLICT, "恢复入参与原实验订单不一致");
                if ("FAILED_FINAL".equals(experiment.status()) || "OUTCOME_UNKNOWN".equals(experiment.status()) || "SUCCEEDED".equals(experiment.status()))
                    return getExecutionResult(traceId, httpRequest);
                if (experiment.request() == null) return ApiResponse.fail(PlatformCode.RESOURCE_CONFLICT, "历史实验未保存原请求，请按原订单号重试");
                if (params != null) experiment.request().setParams(params);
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
            String recoveryMode = com.hengshucredit.rule.server.openapi.OpenApiContract.IdempotencyConfig.requireRecoveryMode(
                    httpRequest.getParameter("externalRecoveryMode"));
            decision = idempotencyService.resumeByTrace(state, published, resumeParams);
            decision.setExternalRecoveryMode(recoveryMode);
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

    /** 已登记为开放接口的订单，不能通过通用结果、状态或续跑取得内部执行快照。 */
    private RuleResult visibleResult(RuleExecutionStateService.State state, RuleResult raw) {
        var saved = state.dispatch();
        return saved != null && saved.openContract()
                ? OpenOrderResponse.project(saved.openResponse(), raw, state.rootTraceId(), openRenderer) : raw;
    }

    /** 只复制实验的公开业务输出。内部组及其轨迹仍保存在服务端，供恢复、审计与结算使用。 */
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
    private RuleExperimentExecutionStateService.TraceRequest experimentByTrace(String trace, ProjectAuthContext auth) {
        if (experimentStateService == null) return null;
        var found = experimentStateService.byTrace(trace);
        return found != null && ExecutionDispatch.sameCaller(auth, found.dispatchJson())
                && (billingExecution == null || billingExecution.permittedExperiment(trace))
                && ownsProject(auth, found.projectId())
                ? found : null;
    }

    private boolean ownsProject(ProjectAuthContext auth, Long projectId) {
        if (auth.isInstitutionAccess()) return projectService.isInstitutionProjectAvailable(auth, projectId);
        return auth.isGlobalAccess() || java.util.Objects.equals(projectId, auth.getProjectId());
    }

    private boolean canReadState(ProjectAuthContext auth, RuleExecutionStateService.State state, boolean allowLegacyStatus) {
        if (state == null || state.parentExperimentTrace() != null || !stateService.sameCaller(auth, state)) return false;
        if (billingExecution != null && !billingExecution.permitted(state)) return false;
        if (ownsProject(auth, state.projectId())) return true;
        return allowLegacyStatus && !auth.isInstitutionAccess() && (state.projectId() == null || state.projectId() == 0)
                && definitionService.isDefinitionAvailableInProject(state.definitionId(), auth.getProjectId());
    }

    private boolean isTerminalSuccess(RuleExecutionStateService.State state) {
        return state != null && "SUCCEEDED".equals(state.status());
    }

    /**
     * 按规则执行返回中的 callId 取一次 API 外数调用的原始请求/响应。
     * 只允许同一项目的业务令牌读取，避免把控制台日志查询接口暴露给业务侧。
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
