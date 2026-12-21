package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.trace.ServiceTrace;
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

    /**
     * 按发布契约中显式启用的幂等策略处理直接执行，未指定额外的分派上下文。
     *
     * @param published 已发布规则及其执行内容
     * @param projectId 当前业务所属项目主键
     * @param params 按原始字段名提供的执行参数
     * @return 首次执行、重放、冲突或未开启幂等的判定
     */
    public Decision begin(RulePublished published, Long projectId, Map<String, Object> params) {
        return begin(published, projectId, params, null);
    }

    /**
     * 按是否启用持久队列分派规则订单，机构直调保留原始调用身份。
     *
     * @param published 已发布规则及其执行内容
     * @param projectId 当前业务所属项目主键
     * @param params 按原始字段名提供的执行参数
     * @param dispatch 调用时固定的执行身份、应用名及恢复策略
     * @param durableQueue 是否先进行持久化接单
     * @return 排队结果或同步幂等判定
     */
    @org.springframework.transaction.annotation.Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public Decision submit(RulePublished published, Long projectId, Map<String, Object> params,
                           ExecutionDispatch dispatch, boolean durableQueue) {
        if (durableQueue) return enqueue(published, projectId, params, dispatch);
        if (dispatch != null && dispatch.institutionId() != null) return begin(published, projectId, params, dispatch);
        return begin(published, projectId, params);
    }

    /**
     * 从发布契约读取幂等策略并计算业务键，策略关闭时清除本线程的旧状态。
     *
     * @param published 已发布规则及其执行内容
     * @param projectId 当前业务所属项目主键
     * @param params 按原始字段名提供的执行参数
     * @param dispatch 调用时固定的执行身份、应用名及恢复策略
     * @return 当前请求可采用的执行判定
     */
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

    /**
     * 持久化新接收的请求及执行目标。配置幂等键时校验已有业务键，未指定时为本次受理分配独立标识。
     *
     * @param published 已发布规则及其执行内容
     * @param projectId 当前业务所属项目主键
     * @param params 按原始字段名提供的执行参数
     * @param dispatch 调用时固定的执行身份、应用名及恢复策略
     * @return 确认排队、重放或冲突的订单信息
     */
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

    /**
     * 按根追踪号重新读取已接单状态，供回执重试使用。
     *
     * @param trace 关联执行请求的根追踪号
     * @return 对应的执行判定，原状态过期时报告错误
     */
    public Decision replay(String trace) {
        var state = stateService.findByRootTraceId(trace);
        if (state == null) throw new IllegalStateException("规则订单已过保留期");
        return replay(state);
    }

    /**
     * 核对持久化订单的阶段并恢复已完成快照，避免重放时重复执行。
     *
     * @param state 数据库中已有的规则执行订单
     * @return 已验证结果或仍在处理的状态
     */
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

    /**
     * 为实验中的分组规则生成独立订单身份，保存父实验追踪、取值策略与请求时间等恢复信息。
     *
     * @param published 已发布规则及其执行内容
     * @param projectId 当前业务所属项目主键
     * @param params 按原始字段名提供的执行参数
     * @param groupOrder 实验为该组分配的订单身份
     * @param options 本次执行的变量来源解析选项
     * @param appName 本次实验的调用应用名
     * @return 子规则本次的幂等判定
     */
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

    /**
     * 对规范输入计算摘要，按项目和规则原子登记或领取执行租约，重复请求检查内容及修订身份。
     *
     * @param published 已发布规则及其执行内容
     * @param projectId 当前业务所属项目主键
     * @param params 按原始字段名提供的执行参数
     * @param keyHash 用于定位幂等记录的请求键摘要
     * @param ttlSeconds 缓存或状态的有效秒数
     * @param groupDispatch 实验分组的持久化分派信息，普通规则可为空
     * @return 可继续执行的许可、既有回执或冲突状态
     */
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

    /**
     * 读取当前线程正在处理的规则幂等上下文。
     *
     * @return 本层判定，尚未绑定时为空
     */
    public Decision current() { return current.get(); }

    /** 测试订单由测试任务持有租约。引擎只通过此接口读写对应行的加密断点，不领取普通订单。 */
    public record TestCheckpoint(String traceId, int attempt, String snapshot, Map<String,Object> steps,
                                 java.util.function.Consumer<String> save,
                                 VariableResolutionInvocationCache.SourceStepListener listener) {}

    public <T> T withTestCheckpoint(TestCheckpoint checkpoint, Long revision, String digest,
                                    VariableResolutionInvocationCache routing, Callable<T> work) {
        var decision = new Decision(true, null, null, null, Status.CLAIMED, 0, 0, revision, digest);
        decision.test = Objects.requireNonNull(checkpoint);
        decision.setRoutingCalls(routing);
        decision.setExternalRecoveryMode("ORIGINAL_ONLY");
        return withDecision(decision,work);
    }

    /**
     * 在已领取订单中首次记录原始参数与文件信息，支持仅凭追踪号恢复，保留原幂等摘要。
     *
     * @param decision 当前请求的幂等受理判定
     * @param params 按原始字段名提供的执行参数
     */
    public void recordRequestParams(Decision decision, Map<String, Object> params) {
        if (decision == null || !decision.claimed || decision.test != null || decision.requestParams != null) return;
        var captured = ExecutionRequestSnapshot.capture(params);
        decision.requestParams = new ExecutionRequestSnapshot.Snapshot(CanonicalJson.readOrderParams(CanonicalJson.write(captured.params())), captured.files());
    }

    /**
     * 从保存的检查点恢复初次提交的参数和上传内容。
     *
     * @param state 数据库中已有的规则执行订单
     * @return 可用于再次执行的请求参数，旧订单数据缺失时为空
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> requestParams(RuleExecutionStateService.State state) {
        if (state == null || state.checkpointJson() == null || state.checkpointJson().isBlank()) return null;
        JSONObject checkpoint = JSON.parseObject(state.checkpointJson());
        Map<String, Object> params = checkpoint.getObject("requestParams", Map.class);
        return params == null ? null : ExecutionRequestSnapshot.restore(new LinkedHashMap<>(params), checkpoint.getJSONArray("requestFiles"));
    }

    /**
     * 按已持久化的根追踪号恢复可重试执行，要求参数摘要与原订单一致。
     *
     * @param state 数据库中已有的规则执行订单
     * @param published 已发布规则及其执行内容
     * @param params 按原始字段名提供的执行参数
     * @return 恢复后的执行许可或已有订单状态
     */
    public Decision resumeByTrace(RuleExecutionStateService.State state,
                                  RulePublished published,
                                  Map<String, Object> params) {
        return resume(state,published,params,false);
    }

    /**
     * 由后台队列尝试执行已受理的订单，复用其版本与输入信息。
     *
     * @param state 数据库中已有的规则执行订单
     * @param published 已发布规则及其执行内容
     * @param params 按原始字段名提供的执行参数
     * @return 本次领取或重放的判定
     */
    public Decision resumeAccepted(RuleExecutionStateService.State state, RulePublished published, Map<String,Object> params) {
        return resume(state,published,params,true);
    }

    /**
     * 复核计费权限、输入摘要和执行目标后尝试领取，未传参数时从原订单还原。
     *
     * @param state 数据库中已有的规则执行订单
     * @param published 已发布规则及其执行内容
     * @param params 按原始字段名提供的执行参数
     * @param accepted 是否按已接单任务的条件领取
     * @return 当前执行者能否继续运行的判定
     */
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

    /**
     * 比较提交参数的规范快照与原订单输入摘要。
     *
     * @param state 数据库中已有的规则执行订单
     * @param params 按原始字段名提供的执行参数
     * @return 本次输入与接单时一致时为 true
     */
    public boolean sameRequest(RuleExecutionStateService.State state, Map<String,Object> params) {
        return Objects.equals(sha256(CanonicalJson.write(ExecutionRequestSnapshot.capture(params).digestInput())), state.requestDigest());
    }

    /**
     * 为调用绑定当前判定并在持有执行权时启动租约心跳，退出后恢复原有线程上下文。
     *
     * @param <T> 业务任务的结果类型
     * @param decision 当前规则的执行判定
     * @param task 在指定幂等上下文中执行的任务
     * @return 回调的执行结果
     */
    public <T> T withDecision(Decision decision, Callable<T> task) {
        if (task == null) throw new IllegalArgumentException("执行任务不能为空");
        Decision previous = current.get();
        current.set(decision);
        try (var trace = decision == null || !decision.isClaimed() ? null : ServiceTrace.order(
                    decision.state == null ? null : ExecutionDispatch.originalRequest(decision.state.dispatchJson()), decision.getRootTraceId());
             var lease = heartbeat != null && decision != null && decision.isClaimed() && decision.test == null
                ? heartbeat.track(false, decision.state.id(), decision.owner, decision.leaseSeconds) : null) {
            try {
                return task.call();
            } catch (Exception | Error failure) {
                ServiceTrace.error(failure);
                throw failure;
            }
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("幂等执行任务失败", e);
        } finally {
            if (previous == null) current.remove(); else current.set(previous);
        }
    }

    /**
     * 在本层执行结束时清除对应的线程幂等状态，避免复用到后续请求。
     *
     * @param decision 当前请求的幂等受理判定
     */
    public void clear(Decision decision) {
        if (decision == null || current.get() == decision) current.remove();
    }

    /**
     * 在仍持有执行权时保存检查点、实际修订和制品摘要，供中断后继续执行。
     *
     * @param decision 当前请求的幂等受理判定
     * @param checkpointJson 供后续恢复使用的检查点 JSON
     * @param revisionId 规则修订主键
     * @param artifactDigest 执行制品的内容摘要
     */
    public void checkpoint(Decision decision, String checkpointJson, Long revisionId, String artifactDigest) {
        if (decision == null || !decision.claimed) return;
        if (decision.test != null) {
            decision.test.save().accept(checkpointJson);
            return;
        }
        stateService.checkpoint(decision.state.id(), decision.owner, "RUNNING", checkpointJson,
                revisionId, artifactDigest, null, decision.leaseSeconds);
        decision.checkpointJson = checkpointJson;
        decision.diagnostic("CHECKPOINT_SAVED", "RUNNING");
    }

    /**
     * 来源批次完成后从运行上下文补充各来源状态，尝试写入当前根检查点。
     *
     * @param cache 同一根请求内共享的取值缓存
     * @param values 当前执行已绑定的业务字段
     */
    public void checkpointCurrent(VariableResolutionInvocationCache cache, Map<String, Object> values) {
        checkpointCurrent(cache, values,
                com.hengshucredit.rule.core.engine.RuntimeContextBridge.currentSourceStates());
    }

    /**
     * 仅为已领取的订单合并写入中间根检查点。可计费调用另有独立回执，根快照按时间间隔更新。
     *
     * @param cache 同一根请求内共享的取值缓存
     * @param values 当前执行已绑定的业务字段
     * @param sourceStates 各取值来源的中间状态
     */
    public void checkpointCurrent(VariableResolutionInvocationCache cache, Map<String, Object> values,
                                  Map<String, Map<String, Object>> sourceStates) {
        Decision decision = current.get();
        if (decision == null || !decision.claimed) return;
        // Paid calls have their own transactionally fenced receipts. Coalesce intermediate root snapshots.
        if (decision.markCheckpointDue()) checkpoint(decision, snapshotCheckpoint(cache, values, sourceStates),
                decision.currentRevisionId, decision.currentArtifactDigest);
    }

    /**
     * 从原检查点恢复来源和变量值，使用默认的解析选项。
     *
     * @param decision 当前请求的幂等受理判定
     * @param cache 同一根请求内共享的取值缓存
     * @param values 当前执行已绑定的业务字段
     */
    @SuppressWarnings("unchecked")
    public void restoreCheckpoint(Decision decision, VariableResolutionInvocationCache cache,
                                  Map<String, Object> values) {
        restoreCheckpoint(decision, cache, values, null);
    }

    /**
     * 恢复随机值、已完成的取值步骤和各来源进度，再结合独立回执补齐根快照之后完成的调用。
     *
     * @param decision 当前请求的幂等受理判定
     * @param cache 同一根请求内共享的取值缓存
     * @param values 当前执行已绑定的业务字段
     * @param options 本次执行的变量来源解析选项
     */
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
        if (decision.test != null) steps.putAll(decision.test.steps());
        else if (stateService != null && decision.getAttemptNo() > 1) steps.putAll(stateService.externalSteps(decision.getRootTraceId()));
        cache.restoreCompletedSteps(steps);
        if (ServiceTrace.enabled() && decision.getAttemptNo() > 1) decision.diagnostic("CHECKPOINT_RESTORED", "RUNNING");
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

    /**
     * 从调用缓存生成可用于后续恢复的检查点，不另附来源状态表。
     *
     * @param cache 同一根请求内共享的取值缓存
     * @param values 当前执行已绑定的业务字段
     * @return 序列化的恢复快照
     */
    public String snapshotCheckpoint(VariableResolutionInvocationCache cache, Map<String, Object> values) {
        return snapshotCheckpoint(cache, values, null);
    }

    /**
     * 收集来源值、响应、随机值及步骤状态，区分独立回执模式与旧版内嵌快照。
     *
     * @param cache 同一根请求内共享的取值缓存
     * @param values 当前执行已绑定的业务字段
     * @param sourceStates 各取值来源的中间状态
     * @return 带格式版本和恢复信息的检查点 JSON
     */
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

    /**
     * 将本次结果与已记录的执行参数一起编码，再在有效租约内提交结果。
     *
     * @param decision 当前请求的幂等受理判定
     * @param result 当前执行结果及状态
     * @param checkpointJson 供后续恢复使用的检查点 JSON
     */
    @org.springframework.transaction.annotation.Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void complete(Decision decision, RuleResult result, String checkpointJson) {
        completeStored(
                decision,
                result,
                checkpointJson,
                encodeResult(result, decision == null ? null : decision.executionParams));
    }

    /**
     * 以当前格式版本组装规则结果及实验实参并附加完整性校验。
     *
     * @param result 当前执行结果及状态
     * @param params 可选的实验分组执行实参
     * @return 受保护的结果快照 JSON
     */
    static String encodeResult(RuleResult result, Map<String, Object> params) {
        return ExecutionOrderResult.protect(CanonicalJson.write(new StoredResult(result, params, 3)));
    }

    /**
     * 规则幂等结果的持久化结构，分组执行另附已解析的实际输入。
     *
     * @param execution 原始规则执行结果
     * @param experimentResolvedParams 实验调用解析后的参数，可为空
     * @param snapshotVersion 保存时的结果结构版本
     */
    private record StoredResult(
            @com.fasterxml.jackson.annotation.JsonUnwrapped RuleResult execution,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    Map<String, Object> experimentResolvedParams,
            int snapshotVersion) {}

    /**
     * 将实验组的规则返回值和实际执行入参一并保存，便于恢复分组结果。
     *
     * @param decision 当前请求的幂等受理判定
     * @param outcome 本组规则的执行结果及已解析参数
     */
    void completeExperimentGroup(Decision decision, RuleExecuteService.ExecutionOutcome outcome) {
        completeStored(
                decision,
                outcome.getResult(),
                null,
                encodeResult(outcome.getResult(), outcome.getExecuteParams()));
    }

    /**
     * 核验结果追踪号、执行状态和持有的租约，写回结果与检查点并清理本次执行身份。
     *
     * @param decision 当前请求的幂等受理判定
     * @param result 当前执行结果及状态
     * @param checkpointJson 供后续恢复使用的检查点 JSON
     * @param resultJson 已序列化的执行结果快照
     */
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
        decision.diagnostic("FINISHED", status);
        if (customerOrder) billingExecution.settleRule(decision.state, result);
        current.remove();
    }

    /**
     * 使用当前订单及其租约保存单个来源步骤，避免中断后丢失已完成的外部取值。
     *
     * @param decision 当前请求的幂等受理判定
     * @param step 已取得进度或结果的来源步骤
     */
    public void persistStep(Decision decision, VariableResolutionInvocationCache.SourceStep step) {
        if (decision == null || !decision.claimed || step == null) return;
        if (decision.test != null) {
            decision.test.listener().onCompleted(step);
            return;
        }
        stateService.persistLeasedStep(decision.state.id(), decision.owner, decision.state.rootTraceId(), step,
                decision.currentRevisionId, decision.currentArtifactDigest);
    }

    /**
     * 异常时释放当前执行权，持久分派的订单按结果未知处理，避免直接重做可能已收费的操作。
     *
     * @param decision 当前请求的幂等受理判定
     * @param errorMessage 失败原因，成功时可为空
     */
    public void release(Decision decision, String errorMessage) {
        if (decision == null || !decision.claimed) {
            clear(decision);
            return;
        }
        try {
            // 已持久接单并进入执行后抛错，无法据此断言收费请求或其他动作从未发生。
            String status = decision.state.dispatchJson() == null ? "FAILED_RETRYABLE" : "OUTCOME_UNKNOWN";
            stateService.finish(decision.state.id(), decision.owner, status, decision.checkpointJson, null, errorMessage, false, decision.ttlSeconds);
            decision.diagnostic("RELEASED", status);
        } finally {
            current.remove();
        }
    }

    /**
     * 从已发布的开放接口快照中读取幂等选择。
     *
     * @param published 已发布规则及其执行内容
     * @return 规则发布时采用的幂等配置
     */
    private OpenApiContract.IdempotencyConfig config(RulePublished published) {
        if (published == null || published.getOpenApiConfigJson() == null
                || published.getOpenApiConfigJson().isBlank()) return null;
        return OpenApiContractCodec.parse(published.getOpenApiConfigJson()).getIdempotency();
    }

    /**
     * 按输入字段的引用类型和主键查找实际路径，结合配置与本次入参计算请求键。
     *
     * @param published 已发布规则及其执行内容
     * @param projectId 当前业务所属项目主键
     * @param params 按原始字段名提供的执行参数
     * @param config 开放接口启用的幂等键规则
     * @return 可用于定位状态行的业务键计算结果
     */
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

    /**
     * 依据模型类型与实际执行项目生成一次逻辑调用的根标识。
     *
     * @param published 已发布规则及其执行内容
     * @param projectId 当前业务所属项目主键
     * @return 新分配的根追踪号，后续各次恢复沿用
     */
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

    /**
     * 对规范请求或组合键原文计算 SHA-256。
     *
     * @param value 待计算摘要的原始文本
     * @return 小写十六进制摘要
     */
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

    /**
     * 结合请求剩余时间和安全余量确定执行租约，未设置调用期限时使用默认值。
     *
     * @return 30 到 3600 秒之间的租约，未限定时为 120 秒
     */
    private int executionLeaseSeconds() {
        int remaining = RequestDeadlineContext.remainingMillis();
        if (remaining == Integer.MAX_VALUE) return 120;
        return Math.max(30, Math.min(3600, (int) Math.ceil(remaining / 1000.0) + 30));
    }

    /** 本次规则请求的受理结论，区分无需协调、可执行、等待、已完成及冲突。 */
    public enum Status { DISABLED, QUEUED, CLAIMED, COMPLETED, CONFLICT, IN_PROGRESS }

    /** 当前请求的订单判定及本次尝试的恢复现场，记录持有者、已存回执及实际执行目标。 */
    public static final class Decision {
        private TestCheckpoint test;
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

        /**
         * 记录本次运行实际使用的参数，实验组完成时随结果一并保存。
         *
         * @param values 当前执行已绑定的业务字段
         */
        void recordExecutionParams(Map<String, Object> values) { executionParams = values; }
        private VariableResolutionInvocationCache routingCalls;
        /**
         * 将实验路由阶段已经完成的外部来源调用交给当前策略复用。
         *
         * @param calls 路由及取值共享的请求缓存
         */
        void setRoutingCalls(VariableResolutionInvocationCache calls) { routingCalls = calls; }
        /**
         * 读取分组规则可复用的路由取值。
         *
         * @return 实验路由调用缓存，普通规则可为空
         */
        VariableResolutionInvocationCache routingCalls() { return routingCalls; }

        /**
         * 将领取状态、订单、保留时限及真实版本关联到同一个幂等判定。
         *
         * @param claimed 本次调用是否已取得执行权
         * @param state 数据库中已有的规则执行订单
         * @param owner 当前尝试的租约持有者标识
         * @param result 当前执行结果及状态
         * @param status 本次幂等判定的状态类型
         * @param ttlSeconds 缓存或状态的有效秒数
         * @param leaseSeconds 本次领取的租约秒数
         * @param currentRevisionId 当前执行目标的修订主键
         * @param currentArtifactDigest 当前发布制品的摘要
         */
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
            if (state != null) diagnostic(claimed && state.attemptNo() > 1 ? "RESUME" : "DECISION", status.name());
        }

        private void diagnostic(String stage, String status) {
            if (!ServiceTrace.enabled()) return;
            ServiceTrace.lifecycle(stage, getRootTraceId(), state == null ? null : state.projectId(), getAttemptNo(), status);
        }

        /**
         * 为未启用订单协调的调用构造判定。
         *
         * @return 无需领取租约的禁用状态
         */
        static Decision disabled() { return new Decision(false, null, null, null, Status.DISABLED, 0, 0, null, null); }
        /**
         * 从成功领取的订单和实际修订构造执行决定。
         *
         * @param state 数据库中已有的规则执行订单
         * @param owner 当前尝试的租约持有者标识
         * @param ttl 本次订单的保留秒数
         * @param leaseSeconds 本次领取的租约秒数
         * @param revisionId 规则修订主键
         * @param artifactDigest 执行制品的内容摘要
         * @return 当前持有者可执行和保存的判定
         */
        static Decision claimed(RuleExecutionStateService.State state, String owner, int ttl,
                                int leaseSeconds,
                                Long revisionId, String artifactDigest) {
            return new Decision(true, state, owner, null, Status.CLAIMED, ttl, leaseSeconds, revisionId, artifactDigest);
        }
        /**
         * 为已有有效结果构建直接回放判定。
         *
         * @param state 数据库中已有的规则执行订单
         * @param result 当前执行结果及状态
         * @return 携带已验证规则结果的完成状态
         */
        static Decision completed(RuleExecutionStateService.State state, RuleResult result) {
            return new Decision(false, state, null, result, Status.COMPLETED, 0, 0,
                    state == null ? null : state.currentRevisionId(), state == null ? null : state.artifactDigest());
        }
        /**
         * 标记请求已持久化并等待后台领取。
         *
         * @param state 数据库中已有的规则执行订单
         * @return 可凭原追踪号查询的队列状态
         */
        static Decision queued(RuleExecutionStateService.State state) {
            return new Decision(false, state, null, null, Status.QUEUED, 0, 0, state.currentRevisionId(), state.artifactDigest());
        }
        /**
         * 在无法附带原订单时表示请求键冲突。
         *
         * @return 未绑定状态行的冲突判定
         */
        static Decision conflict() { return conflict(null); }
        /**
         * 将幂等键冲突与已有订单关联，供回查原请求。
         *
         * @param state 数据库中已有的规则执行订单
         * @return 携带原状态的冲突判定
         */
        static Decision conflict(RuleExecutionStateService.State state) {
            return new Decision(false, state, null, null, Status.CONFLICT, 0, 0, null, null);
        }
        /**
         * 生成无法附带订单详情的处理中状态。
         *
         * @return 当前调用不可重复运行的判定
         */
        static Decision inProgress() { return inProgress(null); }
        /**
         * 保留已有订单的尝试与追踪信息，向重复请求报告正在执行。
         *
         * @param state 数据库中已有的规则执行订单
         * @return 关联原状态的进行中判定
         */
        static Decision inProgress(RuleExecutionStateService.State state) {
            return new Decision(false, state, null, null, Status.IN_PROGRESS, 0, 0,
                    state == null ? null : state.currentRevisionId(),
                    state == null ? null : state.artifactDigest());
        }
        /**
         * 读取接单后确定的处理分支。
         *
         * @return 当前幂等状态枚举
         */
        public Status getStatus() { return status; }
        /**
         * 检查根检查点是否到写入时机，允许时同时更新时间戳。
         *
         * @return 首次写入或距上一次至少十秒时为 true
         */
        synchronized boolean markCheckpointDue() {
            long now = System.nanoTime();
            if (lastCheckpointNanos != 0 && now - lastCheckpointNanos < java.util.concurrent.TimeUnit.SECONDS.toNanos(10)) return false;
            lastCheckpointNanos = now;
            return true;
        }
        /**
         * 取出已完成订单可直接复用的业务结果。
         *
         * @return 当前判定携带的规则结果，未完成时可为空
         */
        public RuleResult getResult() { return result; }
        /**
         * 设置本次恢复执行处理外数调用的方式。
         *
         * @param mode 恢复外数时采用的缓存或调用策略
         */
        public void setExternalRecoveryMode(String mode) { externalRecoveryMode = OpenApiContract.IdempotencyConfig.requireRecoveryMode(mode); }
        /**
         * 读取当前执行决定采用的外数恢复偏好。
         *
         * @return 已指定的恢复模式，尚未指定时可为空
         */
        public String getExternalRecoveryMode() { return externalRecoveryMode; }
        /**
         * 优先取成功快照中的实验实参，兼容没有保存该信息的旧订单。
         *
         * @param fallback 旧快照无法提供实际参数时的备用映射
         * @return 已记录的分组参数，缺失时返回调用方提供的备用值
         */
        Map<String, Object> experimentParams(Map<String, Object> fallback) {
            if (state == null || state.resultJson() == null) return fallback;
            var values = JSON.parseObject(state.resultJson()).getJSONObject("experimentResolvedParams");
            return values == null ? fallback : values;
        }
        /**
         * 取得本次判定所依据的订单状态。
         *
         * @return 关联的执行状态，没有持久记录时为空
         */
        public RuleExecutionStateService.State state() { return state; }
        /**
         * 读取当前逻辑请求的统一追踪标识。
         *
         * @return 原订单的根追踪号，未绑定时可为空
         */
        public String getRootTraceId() { return test != null ? test.traceId() : state == null ? null : state.rootTraceId(); }
        /**
         * 获取持久层保存的规则运行阶段。
         *
         * @return 原订单的执行状态，未建立订单时可为空
         */
        public String getExecutionStatus() { return status == Status.IN_PROGRESS ? "IN_PROGRESS" : null; }
        /**
         * 获取可用于中断恢复的进度信息。
         *
         * @return 本次执行决定关联的检查点文本
         */
        public String getCheckpointJson() { return test != null ? test.snapshot() : state == null ? null : state.checkpointJson(); }
        /**
         * 读取当前逻辑执行尝试序号。
         *
         * @return 本次运行所对应的尝试次数
         */
        public int getAttemptNo() { return test != null ? test.attempt() : state == null ? 1 : state.attemptNo(); }
        /**
         * 确认该执行决定使用的实际规则修订。
         *
         * @return 当前修订主键
         */
        public Long getCurrentRevisionId() { return currentRevisionId; }
        /**
         * 查询执行时绑定的制品身份。
         *
         * @return 当前制品摘要
         */
        public String getCurrentArtifactDigest() { return currentArtifactDigest; }
        /**
         * 核对本次调用是否已获执行权。
         *
         * @return 持有本轮订单租约时为 true
         */
        public boolean isClaimed() { return claimed; }
    }
}
