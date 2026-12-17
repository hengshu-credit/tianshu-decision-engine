package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.core.trace.TraceIdGenerator;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.openapi.OpenApiContract;
import com.hengshucredit.rule.server.openapi.OpenApiContractCodec;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;

/** 规则显式幂等键和跨节点恢复状态协调器。 */
@Service
public class RuleIdempotencyService {
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.billing.BillingExecution billingExecution;

    private final ThreadLocal<Decision> current = new ThreadLocal<>();

    @Resource private RuleDefinitionService definitionService;
    @Resource private RuleVariableService variableService;
    @Resource private RuleProjectService projectService;
    @Resource private RuleExecutionStateService stateService;
    @Resource private ExecutionLeaseHeartbeat heartbeat;

    public Decision begin(RulePublished published, Long projectId, Map<String, Object> params) {
        return begin(published, projectId, params, null);
    }

    @org.springframework.transaction.annotation.Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public Decision submit(RulePublished published, Long projectId, Map<String, Object> params,
                           ExecutionDispatch dispatch, boolean durableQueue) {
        if (durableQueue) return enqueue(published, projectId, params, dispatch);
        if (dispatch != null && dispatch.institutionId() != null) return begin(published, projectId, params, dispatch);
        return begin(published, projectId, params);
    }

    private Decision begin(RulePublished published, Long projectId, Map<String, Object> params, ExecutionDispatch dispatch) {
        OpenApiContract.IdempotencyConfig config = config(published);
        if (config == null || !config.isEnabled()) {
            current.remove();
            return Decision.disabled();
        }
        IdempotencyKeyCalculator.Result calculatedKey = resolveKey(published, projectId, params, config);
        String keyHash = calculatedKey.keyHash();
        if (dispatch != null && dispatch.institutionId() != null) {
            keyHash = ExecutionDispatch.credentialKey(keyHash, dispatch.institutionId(), dispatch.authId());
            return begin(published, projectId, params, keyHash, config.getTtlSeconds(), CanonicalJson.write(dispatch));
        }
        return begin(published, projectId, params, keyHash, config.getTtlSeconds(), null);
    }

    @org.springframework.transaction.annotation.Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public Decision enqueue(RulePublished published, Long projectId, Map<String, Object> params, ExecutionDispatch dispatch) {
        var config = config(published);
        boolean keyed = config != null && config.isEnabled();
        int ttl = keyed ? config.getTtlSeconds() : 86400;
        Long scope = projectId == null ? 0L : projectId;
        String key = keyed ? resolveKey(published, scope, params, config).keyHash() : sha256(UUID.randomUUID().toString());
        if (keyed && dispatch != null) {
            var legacy = dispatch.institutionId() == null ? stateService.find(scope, published.getDefinitionId(), key) : null;
            if (legacy != null && legacy.dispatchJson() == null) {
                stateService.deleteExpired(scope, published.getDefinitionId(), key);
                legacy = stateService.find(scope, published.getDefinitionId(), key);
                if (legacy != null && legacy.dispatchJson() == null) throw ExecutionDispatch.unattributedOrder();
            }
            key = dispatch.businessKey(key, legacy == null ? null : legacy.dispatchJson());
            if (billingExecution != null) key = billingExecution.key(key, dispatch, scope, "RULE", published.getDefinitionId());
        }
        var original = ExecutionRequestSnapshot.capture(params);
        String hash = sha256(CanonicalJson.write(original.digestInput()));
        if (keyed) stateService.deleteExpired(scope, published.getDefinitionId(), key);
        String newTrace = newRootTrace(published, scope);
        stateService.enqueue(scope, published.getDefinitionId(), published.getRuleCode(), key, hash, newTrace,
                published.getRevisionId(), published.getArtifactDigest(), ttl,
                CanonicalJson.write(original.checkpoint()), dispatch);
        var state = stateService.find(scope, published.getDefinitionId(), key);
        if (state == null) throw new IllegalStateException("规则订单登记失败");
        // 原业务键可在客户端重试，但不得跨入口用同步协议读取开放订单的原始结果。
        var saved = state.dispatch();
        if (dispatch != null && saved != null && dispatch.openContract() != saved.openContract())
            throw new com.hengshucredit.rule.model.PlatformException(com.hengshucredit.rule.model.PlatformCode.IDEMPOTENCY_CONFLICT,
                    "同一业务键已用于其他调用入口，请按原入口核实");
        if (!hash.equals(state.requestDigest())) return Decision.conflict(state);
        if (newTrace.equals(state.rootTraceId()) && "QUEUED".equals(state.status())) {
            if (billingExecution != null) billingExecution.admitRule(newTrace, dispatch, scope, published, params);
            return Decision.queued(state);
        }
        if (billingExecution != null && dispatch != null)
            billingExecution.checkChannel(dispatch, scope, "RULE", published.getDefinitionId());
        return replay(state);
    }

    public Decision replay(String trace) {
        var state = stateService.findByRootTraceId(trace);
        if (state == null) throw new IllegalStateException("规则订单已过保留期");
        return replay(state);
    }

    private Decision replay(RuleExecutionStateService.State state) {
        if (billingExecution != null) billingExecution.checkRule(state);
        if ("SUCCEEDED".equals(state.status()) && state.resultJson() != null) {
            try { return Decision.completed(state, stateService.completedResult(state)); }
            catch (com.hengshucredit.rule.model.PlatformException invalid) {
                if (invalid.platformStatus() != com.hengshucredit.rule.model.PlatformCode.EXECUTION_UNKNOWN) throw invalid;
            }
        }
        return Decision.inProgress(state);
    }

    Decision beginExperiment(RulePublished published, Long projectId, Map<String, Object> params, String groupOrder,
                             VariableResolveOptions options, String appName) {
        var group = options.getExperimentGroup();
        var dispatch = new LinkedHashMap<String,Object>();
        dispatch.put("parentExperimentTrace", group.traceId());
        dispatch.put("experimentGroup", group);
        dispatch.put("dryRun", options.isDryRun());
        dispatch.put("skipApiSources", options.isSkipApiSources());
        dispatch.put("clientAppName", appName);
        dispatch.put("listMatchTime", options.getListMatchTime());
        String key = sha256("EXPERIMENT:" + groupOrder);
        var auth = options.getProjectAuthContext();
        if (auth != null) {
            dispatch.put("authId", auth.getAuthId());
            dispatch.put("tokenId", auth.getTokenId());
            if (auth.isGlobalAccess()) dispatch.put("globalKeyId", auth.getAuthCode());
            if (auth.isInstitutionAccess()) {
                dispatch.put("institutionId", auth.getInstitutionId());
                key = ExecutionDispatch.credentialKey(key, auth.getInstitutionId(), auth.getAuthId());
            }
        }
        return begin(published, projectId, params, key, 86400, CanonicalJson.write(dispatch));
    }

    private Decision begin(RulePublished published, Long projectId, Map<String, Object> params, String keyHash, int ttlSeconds, String groupDispatch) {
        String requestHash = sha256(CanonicalJson.write(ExecutionRequestSnapshot.capture(params).digestInput()));
        Long stateProjectId = projectId == null ? 0L : projectId;
        int leaseSeconds = executionLeaseSeconds();
        // An experiment trace is unique for its lifetime, including a long wait for repair.
        boolean experimentGroup = groupDispatch != null && JSON.parseObject(groupDispatch).containsKey("parentExperimentTrace");
        if (!experimentGroup) stateService.deleteExpired(stateProjectId, published.getDefinitionId(), keyHash);
        RuleExecutionStateService.State state = stateService.find(stateProjectId, published.getDefinitionId(), keyHash);
        try {
            if (state == null) {
                String rootTraceId = newRootTrace(published, projectId);
                String owner = UUID.randomUUID().toString();
                RuleExecutionStateService.Creation creation = stateService.create(stateProjectId, published.getDefinitionId(), published.getRuleCode(), keyHash,
                        requestHash, rootTraceId, published.getRevisionId(), published.getArtifactDigest(), owner, leaseSeconds,
                        ttlSeconds, groupDispatch);
                state = creation.state();
                if (creation.inserted()) {
                    Decision decision = Decision.claimed(state, owner, ttlSeconds, leaseSeconds,
                            published.getRevisionId(), published.getArtifactDigest());
                    current.set(decision);
                    recordRequestParams(decision, params);
                    decision.checkpointJson = CanonicalJson.write(decision.requestParams.checkpoint());
                    stateService.checkpoint(state.id(), owner, "RUNNING", decision.checkpointJson, published.getRevisionId(),
                            published.getArtifactDigest(), null, leaseSeconds);
                    return decision;
                }
            }
            if (!requestHash.equals(state.requestDigest())) {
                current.remove();
                return Decision.conflict();
            }
            boolean samePublished = Objects.equals(state.currentRevisionId(), published.getRevisionId())
                    && Objects.equals(state.artifactDigest(), published.getArtifactDigest());
            if ("SUCCEEDED".equals(state.status()) && state.resultJson() != null && samePublished) {
                Decision decision =
                        Decision.completed(
                                state,
                                stateService.completedResult(state));
                current.remove();
                return decision;
            }
            String owner = UUID.randomUUID().toString();
            if (!samePublished && experimentGroup) return Decision.conflict();
            boolean claimed = stateService.claimAttempt(state.id(), owner, leaseSeconds, ttlSeconds,
                    published.getRevisionId(), published.getArtifactDigest(), state.attemptNo(), false);
            if (!claimed) {
                current.remove();
                return Decision.inProgress(state);
            }
            RuleExecutionStateService.State claimedState = stateService.find(
                    stateProjectId, published.getDefinitionId(), keyHash);
            if (claimedState != null) state = claimedState;
            Decision decision = Decision.claimed(state, owner, ttlSeconds, leaseSeconds,
                    published.getRevisionId(), published.getArtifactDigest());
            current.set(decision);
            recordRequestParams(decision, params);
            return decision;
        } catch (RuntimeException error) {
            current.remove();
            throw error;
        }
    }

    public Decision current() { return current.get(); }

    /** 记录原始订单入参，支持仅凭 trace_id 跨节点恢复；不改变幂等摘要。 */
    public void recordRequestParams(Decision decision, Map<String, Object> params) {
        if (decision == null || !decision.claimed || decision.requestParams != null) return;
        var captured = ExecutionRequestSnapshot.capture(params);
        decision.requestParams = new ExecutionRequestSnapshot.Snapshot(CanonicalJson.readOrderParams(CanonicalJson.write(captured.params())), captured.files());
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> requestParams(RuleExecutionStateService.State state) {
        if (state == null || state.checkpointJson() == null || state.checkpointJson().isBlank()) return null;
        JSONObject checkpoint = JSON.parseObject(state.checkpointJson());
        Map<String, Object> params = checkpoint.getObject("requestParams", Map.class);
        return params == null ? null : ExecutionRequestSnapshot.restore(new LinkedHashMap<>(params), checkpoint.getJSONArray("requestFiles"));
    }

    /** 按已持久化的 root trace 恢复一次可重试执行，要求入参摘要与原订单一致。 */
    public Decision resumeByTrace(RuleExecutionStateService.State state,
                                  RulePublished published,
                                  Map<String, Object> params) {
        return resume(state,published,params,false);
    }

    public Decision resumeAccepted(RuleExecutionStateService.State state, RulePublished published, Map<String,Object> params) {
        return resume(state,published,params,true);
    }

    private Decision resume(RuleExecutionStateService.State state, RulePublished published, Map<String,Object> params,
                            boolean accepted) {
        if (state == null || published == null) throw new IllegalArgumentException("订单执行状态或规则版本不存在");
        if (billingExecution != null) billingExecution.checkRule(state);
        if (params == null) params = requestParams(state);
        if (params == null) throw new IllegalArgumentException("订单检查点未保存原始入参，无法仅凭 trace_id 恢复");
        if (!sameRequest(state, params)) {
            throw new IllegalArgumentException("恢复入参与原订单不一致，拒绝重复或串单执行");
        }
        OpenApiContract.IdempotencyConfig config = config(published);
        int ttlSeconds = config == null ? 86400 : config.getTtlSeconds();
        String owner = UUID.randomUUID().toString();
        int leaseSeconds = executionLeaseSeconds();
        if (!stateService.claimAttempt(state.id(), owner, leaseSeconds, ttlSeconds,
                published.getRevisionId(), published.getArtifactDigest(), state.attemptNo(), accepted)) {
            return Decision.inProgress(state);
        }
        RuleExecutionStateService.State claimed = stateService.find(state.projectId(), state.definitionId(), state.keyHash());
        Decision decision = Decision.claimed(claimed == null ? state : claimed, owner, ttlSeconds,
                leaseSeconds, published.getRevisionId(), published.getArtifactDigest());
        current.set(decision);
        recordRequestParams(decision, params);
        return decision;
    }

    public boolean sameRequest(RuleExecutionStateService.State state, Map<String,Object> params) {
        return Objects.equals(sha256(CanonicalJson.write(ExecutionRequestSnapshot.capture(params).digestInput())), state.requestDigest());
    }

    public <T> T withDecision(Decision decision, Callable<T> task) {
        if (task == null) throw new IllegalArgumentException("执行任务不能为空");
        Decision previous = current.get();
        current.set(decision);
        try (var lease = heartbeat != null && decision != null && decision.isClaimed()
                ? heartbeat.track(false, decision.state.id(), decision.owner, decision.leaseSeconds) : null) {
            return task.call();
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("幂等执行任务失败", e);
        } finally {
            if (previous == null) current.remove(); else current.set(previous);
        }
    }

    public void clear(Decision decision) {
        if (decision == null || current.get() == decision) current.remove();
    }

    public void checkpoint(Decision decision, String checkpointJson, Long revisionId, String artifactDigest) {
        if (decision == null || !decision.claimed) return;
        stateService.checkpoint(decision.state.id(), decision.owner, "RUNNING", checkpointJson,
                revisionId, artifactDigest, null, decision.leaseSeconds);
        decision.checkpointJson = checkpointJson;
    }

    /** 在来源批次完成后立即落盘，避免只有整个脚本结束时才有检查点。 */
    public void checkpointCurrent(VariableResolutionInvocationCache cache, Map<String, Object> values) {
        checkpointCurrent(cache, values,
                com.hengshucredit.rule.core.engine.RuntimeContextBridge.currentSourceStates());
    }

    public void checkpointCurrent(VariableResolutionInvocationCache cache, Map<String, Object> values,
                                  Map<String, Map<String, Object>> sourceStates) {
        Decision decision = current.get();
        if (decision == null || !decision.claimed) return;
        // Paid calls have their own transactionally fenced receipts. Coalesce intermediate root snapshots.
        if (decision.markCheckpointDue()) checkpoint(decision, snapshotCheckpoint(cache, values, sourceStates),
                decision.currentRevisionId, decision.currentArtifactDigest);
    }

    @SuppressWarnings("unchecked")
    public void restoreCheckpoint(Decision decision, VariableResolutionInvocationCache cache,
                                  Map<String, Object> values) {
        restoreCheckpoint(decision, cache, values, null);
    }

    @SuppressWarnings("unchecked")
    public void restoreCheckpoint(Decision decision, VariableResolutionInvocationCache cache,
                                  Map<String, Object> values, VariableResolveOptions options) {
        if (decision == null || cache == null || decision.getAttemptNo() < 2 && decision.getCheckpointJson() == null) return;
        JSONObject checkpoint = decision.getCheckpointJson() == null ? new JSONObject() : JSON.parseObject(decision.getCheckpointJson());
        com.hengshucredit.rule.core.engine.RuntimeContextBridge.restoreRandomValues(checkpoint.getObject("randomValues", Map.class));
        if (java.util.Objects.equals(checkpoint.getLong("listActionRevision"), decision.getCurrentRevisionId())
                && java.util.Objects.equals(checkpoint.getString("listActionArtifact"), decision.getCurrentArtifactDigest())) {
            cache.listActions().restore(checkpoint.getJSONArray("pendingListActions"));
        }
        if (cache.freshExternalCalls()) return;
        // 只恢复外数/名单/数据库/模型等不可重复来源的输出；纯 QL 赋值必须随新规则重新计算。
        Map<String, Object> resolved = checkpoint.getObject("resolvedValues", Map.class);
        if ("SOURCE".equalsIgnoreCase(checkpoint.getString("resolvedValuesScope"))
                && resolved != null && values != null) values.putAll(resolved);
        Map<String, Object> responses = checkpoint.getObject("responses", Map.class);
        if (responses != null) responses.forEach((key, value) -> {
            if (value instanceof Map) cache.restoreResponse(key, (Map<String, Object>) value);
        });
        Map<String, Object> variables = checkpoint.getObject("variables", Map.class);
        if (variables != null) variables.forEach((key, value) -> cache.restoreVariableResult(key, null, value));
        Map<String, Object> fields = checkpoint.getObject("fieldResults", Map.class);
        if (fields != null) fields.forEach(cache::restoreFieldResult);
        Map<String, String> fingerprints = checkpoint.getObject("sourceFingerprints", Map.class);
        cache.restoreSourceFingerprints(fingerprints);
        Map<String, Object> sourceResponseKeys = checkpoint.getObject("sourceResponseKeys", Map.class);
        cache.restoreSourceResponseKeys(sourceResponseKeys);
        Map<String, Object> snapshot = checkpoint.getObject("steps", Map.class);
        Map<String, Object> steps = snapshot == null ? new LinkedHashMap<>() : new LinkedHashMap<>(snapshot);
        if (stateService != null && decision.getAttemptNo() > 1) steps.putAll(stateService.externalSteps(decision.getRootTraceId()));
        cache.restoreCompletedSteps(steps);
        if (options != null) {
            Map<String, Map<String, Object>> sourceStates = checkpoint.getObject("sourceStates", Map.class);
            options.mergeSourceStates(sourceStates);
            steps.forEach((key, value) -> {
                VariableResolutionInvocationCache.SourceStep step =
                        VariableResolutionInvocationCache.SourceStep.fromMap(String.valueOf(key), value);
                if (step != null) options.mergeSourceStates(step.getSourceStates());
            });
        }
    }

    public String snapshotCheckpoint(VariableResolutionInvocationCache cache, Map<String, Object> values) {
        return snapshotCheckpoint(cache, values, null);
    }

    public String snapshotCheckpoint(VariableResolutionInvocationCache cache, Map<String, Object> values,
                                     Map<String, Map<String, Object>> sourceStates) {
        Map<String, Object> checkpoint = new LinkedHashMap<>();
        boolean separateReceipts = cache != null && cache.hasSourceStepListener();
        checkpoint.put("version", separateReceipts ? 3 : 2);
        checkpoint.put("resolvedValuesScope", "SOURCE");
        checkpoint.put("resolvedValues", cache == null ? Map.of() : cache.snapshotSourceValues());
        checkpoint.put("responses", cache == null ? Map.of() : cache.snapshotResponses(separateReceipts));
        checkpoint.put("variables", cache == null ? Map.of() : cache.snapshotVariableResults());
        checkpoint.put("fieldResults", cache == null ? Map.of() : cache.snapshotFieldResults());
        checkpoint.put("sourceFingerprints", cache == null ? Map.of() : cache.snapshotSourceFingerprints());
        checkpoint.put("sourceResponseKeys", cache == null ? Map.of() : cache.snapshotSourceResponseKeys());
        checkpoint.put("steps", cache == null ? Map.of() : cache.snapshotCompletedSteps(separateReceipts));
        checkpoint.put("randomValues", com.hengshucredit.rule.core.engine.RuntimeContextBridge.randomSnapshot());
        checkpoint.put("sourceStates", sourceStates == null ? Map.of() : sourceStates);
        Decision decision = current.get();
        if (decision != null && cache != null && !cache.listActions().isEmpty()) {
            checkpoint.put("listActionRevision", decision.getCurrentRevisionId());
            checkpoint.put("listActionArtifact", decision.getCurrentArtifactDigest());
            checkpoint.put("pendingListActions", cache.listActions().snapshot());
        }
        if (decision != null && decision.requestParams != null) {
            checkpoint.put("requestParams", decision.requestParams.params());
            if (!decision.requestParams.files().isEmpty()) checkpoint.put("requestFiles", decision.requestParams.files());
        }
        return CanonicalJson.write(checkpoint);
    }

    @org.springframework.transaction.annotation.Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void complete(Decision decision, RuleResult result, String checkpointJson) {
        completeStored(
                decision,
                result,
                checkpointJson,
                encodeResult(result, decision == null ? null : decision.executionParams));
    }

    static String encodeResult(RuleResult result, Map<String, Object> params) {
        return ExecutionOrderResult.protect(CanonicalJson.write(new StoredResult(result, params, 3)));
    }

    private record StoredResult(
            @com.fasterxml.jackson.annotation.JsonUnwrapped RuleResult execution,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    Map<String, Object> experimentResolvedParams,
            int snapshotVersion) {}

    void completeExperimentGroup(Decision decision, RuleExecuteService.ExecutionOutcome outcome) {
        completeStored(
                decision,
                outcome.getResult(),
                null,
                encodeResult(outcome.getResult(), outcome.getExecuteParams()));
    }

    private void completeStored(Decision decision, RuleResult result, String checkpointJson, String resultJson) {
        if (decision == null || !decision.claimed) {
            clear(decision);
            return;
        }
        if (decision.state.dispatchJson() != null && (result == null || result.getTraceId() != null
                && !Objects.equals(result.getTraceId(), decision.getRootTraceId())))
            throw new IllegalStateException("引擎未返回原订单的有效规则结果");
        String status = result != null && result.isSuccess() ? "SUCCEEDED"
                : result != null && "WAITING_EXTERNAL".equals(result.getExecutionStatus())
                ? "WAITING_EXTERNAL"
                : result != null && "UNKNOWN".equals(result.getExecutionStatus())
                ? "UNKNOWN_RETRYABLE" : "FAILED_RETRYABLE";
        boolean customerOrder = billingExecution != null && decision.state.dispatch()!=null && result!=null
                && ("SUCCEEDED".equals(status) || "FAILED_RETRYABLE".equals(status))
                && billingExecution.managed(decision.getRootTraceId());
        if (customerOrder && "FAILED_RETRYABLE".equals(status)) status = "FAILED_FINAL";
        String effectiveCheckpoint = checkpointJson == null ? decision.checkpointJson : checkpointJson;
        boolean pollOriginal = "WAITING_EXTERNAL".equals(status) && decision.state.dispatch() != null
                && !"CACHE_THEN_CALL".equals(decision.externalRecoveryMode) && stateService.canPollOriginal(decision.getRootTraceId(), null);
        stateService.finish(decision.state.id(), decision.owner, status, effectiveCheckpoint,
                resultJson, result == null ? "规则执行结果为空" : result.getErrorMessage(), pollOriginal, decision.ttlSeconds);
        if (customerOrder) billingExecution.settleRule(decision.state, result);
        current.remove();
    }

    public void persistStep(Decision decision, VariableResolutionInvocationCache.SourceStep step) {
        if (decision == null || !decision.claimed || step == null) return;
        stateService.persistLeasedStep(decision.state.id(), decision.owner, decision.state.rootTraceId(), step,
                decision.currentRevisionId, decision.currentArtifactDigest);
    }

    public void release(Decision decision, String errorMessage) {
        if (decision == null || !decision.claimed) {
            clear(decision);
            return;
        }
        try {
            // 已持久接单并进入执行后抛错，无法据此断言收费请求或其他动作从未发生。
            String status = decision.state.dispatchJson() == null ? "FAILED_RETRYABLE" : "OUTCOME_UNKNOWN";
            stateService.finish(decision.state.id(), decision.owner, status, decision.checkpointJson, null, errorMessage, false, decision.ttlSeconds);
        } finally {
            current.remove();
        }
    }

    private OpenApiContract.IdempotencyConfig config(RulePublished published) {
        if (published == null || published.getOpenApiConfigJson() == null
                || published.getOpenApiConfigJson().isBlank()) return null;
        return OpenApiContractCodec.parse(published.getOpenApiConfigJson()).getIdempotency();
    }

    private IdempotencyKeyCalculator.Result resolveKey(RulePublished published, Long projectId, Map<String, Object> params,
                              OpenApiContract.IdempotencyConfig config) {
        List<RuleDefinitionInputField> fields = definitionService.listInputFields(published.getDefinitionId());
        Map<String, String> paths = new LinkedHashMap<>();
        if (fields != null) for (RuleDefinitionInputField field : fields) {
            if (field == null || field.getVarId() == null || field.getRefType() == null
                    || field.getScriptName() == null || field.getScriptName().isBlank()) continue;
            paths.put(field.getRefType().trim().toUpperCase() + ":" + field.getVarId(), field.getScriptName().trim());
        }
        JSONObject json = JSON.parseObject(published.getOpenApiConfigJson());
        if (json == null) throw new IllegalArgumentException("幂等键配置无效");
        JSONObject idempotency = json.getJSONObject("idempotency");
        if (idempotency == null) idempotency = json;
        Map<String, Object> values = new LinkedHashMap<>();
        if (params != null) values.putAll(params);
        var referenced = OpenApiContractCodec.idempotencyReferences(OpenApiContractCodec.parse(published.getOpenApiConfigJson()));
        if (variableService != null && referenced.stream().anyMatch(key -> key.startsWith("CONSTANT:"))) {
            Map<String, Object> constants = variableService.buildRefConstantValueMap(projectId);
            Map<String, Object> trusted = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : constants.entrySet()) {
                if (!referenced.contains(entry.getKey())) continue;
                String path = "__idempotencyConstants." + entry.getKey().replace(':', '_');
                paths.put(entry.getKey(), path);
                trusted.put(entry.getKey().replace(':', '_'), entry.getValue());
            }
            values.put("__idempotencyConstants", trusted);
        }
        return IdempotencyKeyCalculator.calculate(idempotency, values, paths);
    }

    private String newRootTrace(RulePublished published, Long projectId) {
        String scope = "0000";
        if (projectId != null && projectId > 0) {
            var project = projectService.getById(projectId);
            scope = project != null && project.getTraceScopeCode() != null
                    ? project.getTraceScopeCode() : TraceIdGenerator.projectScopeCode(projectId);
        }
        String type = TraceIdGenerator.ruleTypeCode(published.getModelType() == null ? "SCRIPT" : published.getModelType());
        return TraceIdGenerator.generate(type, projectId == null || projectId <= 0 ? "G" : "P", scope);
    }

    private String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte item : digest) result.append(String.format("%02x", item & 0xff));
            return result.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private int executionLeaseSeconds() {
        int remaining = RequestDeadlineContext.remainingMillis();
        if (remaining == Integer.MAX_VALUE) return 120;
        return Math.max(30, Math.min(3600, (int) Math.ceil(remaining / 1000.0) + 30));
    }

    public enum Status { DISABLED, QUEUED, CLAIMED, COMPLETED, CONFLICT, IN_PROGRESS }

    public static final class Decision {
        private final boolean claimed;
        private final RuleExecutionStateService.State state;
        private final String owner;
        private final RuleResult result;
        private final Status status;
        private final int ttlSeconds;
        private final int leaseSeconds;
        private final Long currentRevisionId;
        private final String currentArtifactDigest;
        private String externalRecoveryMode;
        private String checkpointJson;
        private long lastCheckpointNanos;
        private ExecutionRequestSnapshot.Snapshot requestParams;
        private Map<String, Object> executionParams;

        void recordExecutionParams(Map<String, Object> values) { executionParams = values; }
        private VariableResolutionInvocationCache routingCalls;
        void setRoutingCalls(VariableResolutionInvocationCache calls) { routingCalls = calls; }
        VariableResolutionInvocationCache routingCalls() { return routingCalls; }

        private Decision(boolean claimed, RuleExecutionStateService.State state, String owner,
                         RuleResult result, Status status, int ttlSeconds, int leaseSeconds,
                         Long currentRevisionId, String currentArtifactDigest) {
            this.claimed = claimed;
            this.state = state;
            this.owner = owner;
            this.result = result;
            this.status = status;
            this.ttlSeconds = ttlSeconds;
            this.leaseSeconds = leaseSeconds;
            this.currentRevisionId = currentRevisionId;
            this.currentArtifactDigest = currentArtifactDigest;
            this.checkpointJson = state == null ? null : state.checkpointJson();
        }

        static Decision disabled() { return new Decision(false, null, null, null, Status.DISABLED, 0, 0, null, null); }
        static Decision claimed(RuleExecutionStateService.State state, String owner, int ttl,
                                int leaseSeconds,
                                Long revisionId, String artifactDigest) {
            return new Decision(true, state, owner, null, Status.CLAIMED, ttl, leaseSeconds, revisionId, artifactDigest);
        }
        static Decision completed(RuleExecutionStateService.State state, RuleResult result) {
            return new Decision(false, state, null, result, Status.COMPLETED, 0, 0,
                    state == null ? null : state.currentRevisionId(), state == null ? null : state.artifactDigest());
        }
        static Decision queued(RuleExecutionStateService.State state) {
            return new Decision(false, state, null, null, Status.QUEUED, 0, 0, state.currentRevisionId(), state.artifactDigest());
        }
        static Decision conflict() { return conflict(null); }
        static Decision conflict(RuleExecutionStateService.State state) {
            return new Decision(false, state, null, null, Status.CONFLICT, 0, 0, null, null);
        }
        static Decision inProgress() { return inProgress(null); }
        static Decision inProgress(RuleExecutionStateService.State state) {
            return new Decision(false, state, null, null, Status.IN_PROGRESS, 0, 0,
                    state == null ? null : state.currentRevisionId(),
                    state == null ? null : state.artifactDigest());
        }
        public Status getStatus() { return status; }
        synchronized boolean markCheckpointDue() {
            long now = System.nanoTime();
            if (lastCheckpointNanos != 0 && now - lastCheckpointNanos < java.util.concurrent.TimeUnit.SECONDS.toNanos(10)) return false;
            lastCheckpointNanos = now;
            return true;
        }
        public RuleResult getResult() { return result; }
        public void setExternalRecoveryMode(String mode) { externalRecoveryMode = OpenApiContract.IdempotencyConfig.requireRecoveryMode(mode); }
        public String getExternalRecoveryMode() { return externalRecoveryMode; }
        Map<String, Object> experimentParams(Map<String, Object> fallback) {
            if (state == null || state.resultJson() == null) return fallback;
            var values = JSON.parseObject(state.resultJson()).getJSONObject("experimentResolvedParams");
            return values == null ? fallback : values;
        }
        public RuleExecutionStateService.State state() { return state; }
        public String getRootTraceId() { return state == null ? null : state.rootTraceId(); }
        public String getExecutionStatus() { return status == Status.IN_PROGRESS ? "IN_PROGRESS" : null; }
        public String getCheckpointJson() { return state == null ? null : state.checkpointJson(); }
        public int getAttemptNo() { return state == null ? 1 : state.attemptNo(); }
        public Long getCurrentRevisionId() { return currentRevisionId; }
        public String getCurrentArtifactDigest() { return currentArtifactDigest; }
        public boolean isClaimed() { return claimed; }
    }
}
