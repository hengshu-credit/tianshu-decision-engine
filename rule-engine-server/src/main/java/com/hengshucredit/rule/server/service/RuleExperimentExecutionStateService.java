package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.trace.ServiceTrace;
import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.core.trace.TraceIdGenerator;
import com.hengshucredit.rule.model.dto.RuleExperimentExecuteResult;
import com.hengshucredit.rule.model.dto.RuleExperimentExecuteRequest;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

/** 在服务端协调实验订单的跨节点幂等、执行租约和结果恢复，分别固定生产组与测试组采用的策略快照。 */
@Service
public class RuleExperimentExecutionStateService {
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.billing.BillingExecution billingExecution;

    @Resource private JdbcTemplate jdbcTemplate;
    @Resource private ExecutionOrderLifetime lifetime = ExecutionOrderLifetime.DEFAULT;
    @Resource private RuleExecutionStateService ruleStates;
    @Resource private ExecutionLeaseHeartbeat heartbeat;
    private final ThreadLocal<Decision> active = new ThreadLocal<>();

    /**
     * 在本次实验持有执行权期间绑定线程上下文，退出时清理或恢复旧身份。
     *
     * @param <T> 实验回调的返回类型
     * @param decision 已取得的执行判定
     * @param job 需要访问当前订单上下文的实验处理逻辑
     * @return 受租约保护的任务结果
     */
    public <T> T withLease(Decision decision, java.util.function.Supplier<T> job) {
        Decision previous = active.get();
        try (var trace = decision == null || decision.state == null ? null : ServiceTrace.order(
                     ExecutionDispatch.originalRequest(decision.state.dispatchJson()), decision.getTraceId());
             var lease = heartbeat != null && decision != null && decision.isClaimed()
                ? heartbeat.track(true, decision.state.id(), decision.owner, 120) : null) {
            active.set(decision);
            return job.get();
        } finally {
            if (previous == null) active.remove(); else active.set(previous);
        }
    }

    /**
     * 为当前实验创建或复用路由取值缓存，恢复已完成步骤并监听后续进度。
     *
     * @param traceId 本次调用的追踪号
     * @return 同一订单共享的来源缓存，未持有租约时可为空
     */
    VariableResolutionInvocationCache routingCache(String traceId) {
        Decision decision = active.get();
        if (decision == null || !decision.isClaimed() || !traceId.equals(decision.getTraceId())) return null;
        if (decision.routingCalls != null) return decision.routingCalls;
        var cache = new VariableResolutionInvocationCache();
        if (decision.getAttemptNo() > 1 && !"CACHE_THEN_CALL".equals(decision.externalRecoveryMode)) cache.restoreCompletedSteps(ruleStates.externalSteps(traceId));
        cache.setSourceStepListener(step -> {
            ruleStates.persistExperimentStep(decision.state.id(), decision.owner, traceId, step);
        });
        decision.routingCalls = cache;
        return cache;
    }

    /**
     * 判断当前线程是否绑定持有执行权的实验订单。
     *
     * @return 已有且已领取的订单上下文返回 true
     */
    boolean hasLease() { return active.get() != null && active.get().isClaimed(); }

    /**
     * 取得当前实验执行的追踪标识。
     *
     * @return 持有租约时返回实验追踪号，其他情况为空
     */
    String activeTrace() { return hasLease() ? active.get().getTraceId() : null; }

    /** 当接单与执行时配置或分组策略不一致时阻止按新的配置继续原订单。 */
    public static class ConfigurationConflict extends IllegalStateException {
        /**
         * 为实验订单保存不可继续执行的配置冲突说明。
         *
         * @param message 需要调用方核实原配置的原因
         */
        ConfigurationConflict(String message) { super(message); }
    }

    /**
     * 核对实际实验指纹和接单时的冻结配置，发生变化时抛出配置冲突。
     *
     * @param digest 本次核对的配置或请求摘要
     */
    void verifyConfig(String digest) {
        if (hasLease() && !java.util.Objects.equals(active.get().configDigest, digest))
            throw new ConfigurationConflict("接单时的实验配置已变更，请核对原版本后恢复");
    }

    /**
     * 登记本次实验的生产组和实际规则修订，重试时校验仍为同一策略。
     *
     * @param groupId 实验组主键
     * @param rule 命中分组准备执行的已发布规则
     */
    void pinStrategy(Long groupId, com.hengshucredit.rule.model.entity.RulePublished rule) {
        pinStrategy("$.strategy", groupId, rule);
    }

    /**
     * 以测试组主键分开保存对应策略，避免和生产组或其他测试组混用。
     *
     * @param groupId 实验组主键
     * @param rule 命中分组准备执行的已发布规则
     */
    void pinTestStrategy(Long groupId, com.hengshucredit.rule.model.entity.RulePublished rule) {
        pinStrategy("$.testStrategy" + groupId, groupId, rule);
    }

    /**
     * 在有效租约下写入或核对分组及规则制品标识，执行权或配置已变更时拒绝继续。
     *
     * @param path 分派记录中保存该策略的 JSON 路径
     * @param groupId 实验组主键
     * @param rule 命中分组准备执行的已发布规则
     */
    private void pinStrategy(String path, Long groupId, com.hengshucredit.rule.model.entity.RulePublished rule) {
        if (!hasLease()) return;
        Decision decision = active.get();
        var selection = new java.util.LinkedHashMap<String,Object>();
        selection.put("groupId", groupId);
        selection.put("definitionId", rule.getDefinitionId());
        selection.put("revisionId", rule.getRevisionId());
        selection.put("artifactDigest", rule.getArtifactDigest());
        String pin = CanonicalJson.write(selection);
        // Lease and selection are checked in the same write, before any group source or action starts.
        int changed = jdbcTemplate.update("UPDATE rule_experiment_execution_state SET dispatch_json=JSON_SET(COALESCE(dispatch_json,JSON_OBJECT()),?,CAST(? AS JSON)), "
                        + "lease_until=DATE_ADD(NOW(6),INTERVAL 120 SECOND) WHERE id=? AND lease_owner=?" + lifetime.liveLease()
                        + " AND (JSON_EXTRACT(dispatch_json,?) IS NULL OR JSON_EXTRACT(dispatch_json,?)=CAST(? AS JSON))",
                path, pin, decision.state.id(), decision.owner, path, path, pin);
        if (changed != 1) throw new ConfigurationConflict("实验订单执行权、分组或策略修订已变更，请核对后恢复");
    }

    /** 显式要求恢复时先尝试缓存取值，未命中时允许再次调用来源。 */
    void explicitFreshPolicy() {
        if (hasLease()) active.get().externalRecoveryMode = "CACHE_THEN_CALL";
    }

    /**
     * 查询当前实验恢复外数时采用的模式。
     *
     * @return 当前执行选项，未绑定执行决定时可为空
     */
    String externalRecoveryMode() { return active.get() == null ? null : active.get().externalRecoveryMode; }

    /**
     * 核验业务键、请求摘要与配置后登记实验订单，重复提交按已有状态处理。
     *
     * @param projectId 当前业务所属项目主键
     * @param experimentId 分流实验主键
     * @param experimentCode 分流实验编码
     * @param request 实验运行请求及其版本选择
     * @param configDigest 当前实验配置的指纹
     * @param dispatch 本次调用的分派来源及恢复参数
     * @return 已排队、冲突或既有订单回放的判定
     */
    @org.springframework.transaction.annotation.Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public Decision enqueue(Long projectId, Long experimentId, String experimentCode, RuleExperimentExecuteRequest request,
                            String configDigest, ExecutionDispatch dispatch) {
        boolean keyed = request.getRequestKey() != null && !request.getRequestKey().isBlank();
        String key = sha256(keyed ? request.getRequestKey().trim() : UUID.randomUUID().toString());
        if (keyed && dispatch != null) {
            var legacy = dispatch.institutionId() == null ? find(projectId, experimentId, key) : null;
            if (legacy != null && legacy.dispatchJson() == null) {
                deleteExpired(projectId, experimentId, key);
                legacy = find(projectId, experimentId, key);
                if (legacy != null && legacy.dispatchJson() == null) throw ExecutionDispatch.unattributedOrder();
            }
            key = dispatch.businessKey(key, legacy == null ? null : legacy.dispatchJson());
            if (billingExecution != null) key = billingExecution.key(key,dispatch,projectId,"EXPERIMENT",experimentId);
        }
        String json = CanonicalJson.write(request);
        String digest = sha256(json);
        if (keyed) deleteExpired(projectId, experimentId, key);
        String trace = newTrace(projectId);
        jdbcTemplate.update("INSERT INTO rule_experiment_execution_state "
                        + "(project_id,experiment_id,experiment_code,request_key_hash,request_digest,request_json,experiment_trace_id,config_digest,"
                        + "status,attempt_no,dispatch_json,expire_time) VALUES (?,?,?,?,?,?,?,?,'QUEUED',0,?,DATE_ADD(NOW(6),INTERVAL 1 DAY)) "
                        + "ON DUPLICATE KEY UPDATE id=id",
                projectId, experimentId, experimentCode, key, digest, json, trace, configDigest, CanonicalJson.write(dispatch));
        var state = find(projectId, experimentId, key);
        if (state == null) throw new IllegalStateException("实验订单登记失败");
        if (!digest.equals(state.requestDigest())) return Decision.conflict(state);
        if (trace.equals(state.experimentTraceId()) && "QUEUED".equals(state.status())) {
            if (billingExecution != null) billingExecution.admitExperiment(trace,dispatch,projectId,experimentId,request);
            return Decision.queued(state);
        }
        return replay(state);
    }

    /**
     * 按追踪号恢复已受理实验的状态，过期订单报告不可用。
     *
     * @param trace 关联执行请求的根追踪号
     * @return 已有结果或尚在处理的判定
     */
    public Decision replay(String trace) {
        var state = readState("experiment_trace_id=?", trace);
        if (state == null) throw new IllegalStateException("实验订单已过保留期");
        return replay(state);
    }

    /**
     * 按持久化阶段选择已完成结果或仍在处理状态，成功快照必须通过核验。
     *
     * @param state 当前订单在数据库中的状态快照
     * @return 当前实验的回放判定
     */
    private Decision replay(State state) {
        if (billingExecution != null) billingExecution.checkExperiment(state.experimentTraceId());
        if ("SUCCEEDED".equals(state.status()) && state.resultJson() != null) {
            try { return Decision.completed(state, readSuccessfulResult(state.resultJson(), state.experimentTraceId())); }
            catch (com.hengshucredit.rule.model.PlatformException invalid) {
                if (invalid.platformStatus() != com.hengshucredit.rule.model.PlatformCode.EXECUTION_UNKNOWN) throw invalid;
            }
        }
        return Decision.inProgress(state);
    }

    /**
     * 兼容未提供分派参数的实验启动或恢复请求。
     *
     * @param projectId 当前业务所属项目主键
     * @param experimentId 分流实验主键
     * @param experimentCode 分流实验编码
     * @param request 实验运行请求及其版本选择
     * @param configDigest 当前实验配置的指纹
     * @param traceId 本次调用的追踪号
     * @return 是否允许本次运行以及已有结果
     */
    @org.springframework.transaction.annotation.Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public Decision begin(Long projectId, Long experimentId, String experimentCode,
                          RuleExperimentExecuteRequest request, String configDigest,
                          String traceId) {
        return begin(projectId, experimentId, experimentCode, request, configDigest, traceId, null);
    }

    /**
     * 对新请求或原追踪号恢复执行做幂等检查，核对实验指纹并尝试领取执行权。
     *
     * @param projectId 当前业务所属项目主键
     * @param experimentId 分流实验主键
     * @param experimentCode 分流实验编码
     * @param request 实验运行请求及其版本选择
     * @param configDigest 当前实验配置的指纹
     * @param traceId 本次调用的追踪号
     * @param dispatch 本次调用的分派来源及恢复参数
     * @return 本次执行许可、重放、冲突或处理中的判定
     */
    @org.springframework.transaction.annotation.Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public Decision begin(Long projectId, Long experimentId, String experimentCode, RuleExperimentExecuteRequest request,
                          String configDigest, String traceId, ExecutionDispatch dispatch) {
        String requestKey = request == null ? null : request.getRequestKey();
        boolean keyed = requestKey != null && !requestKey.isBlank();
        if (!keyed && traceId == null) return Decision.disabled();
        State original = traceId == null ? null : readState("experiment_trace_id=? AND project_id=? AND experiment_id=?", traceId, projectId, experimentId);
        if (traceId != null && original == null) return Decision.conflict();
        String keyHash = original == null ? sha256(requestKey.trim()) : original.keyHash();
        if (original == null && dispatch != null) keyHash = ExecutionDispatch.credentialKey(keyHash, dispatch.institutionId(), dispatch.authId());
        String requestJson = CanonicalJson.write(request);
        String requestDigest = sha256(requestJson);
        if (original == null) deleteExpired(projectId, experimentId, keyHash);
        State state = original == null ? find(projectId, experimentId, keyHash) : original;
        if (state == null) {
            String owner = UUID.randomUUID().toString();
            String rootTrace = traceId == null || traceId.isBlank() ? newTrace(projectId) : traceId;
            int inserted = jdbcTemplate.update("INSERT IGNORE INTO rule_experiment_execution_state "
                            + "(project_id, experiment_id, experiment_code, request_key_hash, request_digest, request_json, "
                            + "experiment_trace_id, config_digest, dispatch_json, status, attempt_no, lease_owner, lease_until, expire_time) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'RUNNING', 1, ?, DATE_ADD(NOW(6), INTERVAL 120 SECOND), "
                            + "DATE_ADD(NOW(6), INTERVAL 86400 SECOND))",
                    projectId, experimentId, experimentCode, keyHash, requestDigest, requestJson, rootTrace, configDigest, dispatch == null ? null : CanonicalJson.write(dispatch), owner);
            state = find(projectId, experimentId, keyHash);
            if (inserted == 1) return Decision.claimed(state, owner, configDigest);
        }
        if (traceId != null && !traceId.equals(state.experimentTraceId())) return Decision.conflict();
        if (!requestDigest.equals(state.requestDigest())) return Decision.conflict();
        if ("SUCCEEDED".equals(state.status())) return replay(state);
        if (!configDigest.equals(state.configDigest()) && state.dispatchJson() != null && !canAdoptRoutingRepair(state, request)) return Decision.conflict();
        String owner = UUID.randomUUID().toString();
        boolean claimed = jdbcTemplate.update("UPDATE rule_experiment_execution_state SET lease_owner=?, "
                        + "lease_until=DATE_ADD(NOW(6), INTERVAL 120 SECOND), expire_time=DATE_ADD(NOW(6), INTERVAL 86400 SECOND), "
                        + "attempt_no=attempt_no+1, config_digest=?, request_json=COALESCE(request_json,?), status='RUNNING', result_json=NULL, finish_time=NULL "
                        + "WHERE id=? AND (status<>'SUCCEEDED' OR config_digest<>?) "
                        + ExecutionOrderLifetime.RECLAIMABLE + lifetime.withinWindow()
                        + " AND (lease_owner IS NULL OR lease_until<NOW(6) OR lease_owner=?) AND attempt_no=? "
                        + "AND (dispatch_json IS NULL OR config_digest=? OR (status='PAUSED_ROUTING' AND JSON_EXTRACT(dispatch_json,'$.strategy') IS NULL))",
                owner, configDigest, requestJson, state.id(), configDigest, owner, state.attemptNo(), configDigest) == 1;
        if (!claimed && !configDigest.equals(state.configDigest())) return Decision.conflict();
        if (!claimed) return Decision.inProgress(state);
        return Decision.claimed(find(projectId, experimentId, keyHash), owner, configDigest);
    }

    /**
     * 按实验主键、尝试号与追踪号领取已接收的异步任务。
     *
     * @param id 实验执行状态主键
     * @param attempt 队列任务预期的尝试序号
     * @param trace 关联执行请求的根追踪号
     * @return 成功取得租约的决定，未满足领取条件时为空
     */
    public Decision claimAccepted(long id, int attempt, String trace) {
        String owner = UUID.randomUUID().toString();
        int changed = jdbcTemplate.update("UPDATE rule_experiment_execution_state SET status='RUNNING',attempt_no=attempt_no+1,"
                        + "lease_owner=?,lease_until=DATE_ADD(NOW(6),INTERVAL 120 SECOND),expire_time=DATE_ADD(NOW(6),INTERVAL 1 DAY),"
                        + "finish_time=NULL,result_json=NULL WHERE id=? AND experiment_trace_id=? AND attempt_no=? AND "
                        + "(status='QUEUED' OR (status IN ('RUNNING','WAITING_EXTERNAL') AND lease_until<=NOW(6)))"
                        + lifetime.withinWindow(), owner,id,trace,attempt);
        if (changed != 1) return null;
        State claimed = readState("id=? AND lease_owner=?", id,owner);
        if (claimed == null) throw new IllegalStateException("实验订单执行权已失效");
        return Decision.claimed(claimed,owner,claimed.configDigest());
    }

    /**
     * 组内策略尚未完成时调整当前实验的等待状态及执行租约。
     *
     * @param decision 当前请求的幂等受理判定
     */
    public void awaitStrategy(Decision decision) {
        jdbcTemplate.update("UPDATE rule_experiment_execution_state SET status='QUEUED',lease_owner=NULL,"
                        + "lease_until=DATE_ADD(NOW(6),INTERVAL 3 SECOND) WHERE id=? AND lease_owner=?" + lifetime.liveLease(),
                decision.state.id(), decision.owner);
    }

    /** 表示子策略仍在执行，外层实验需等待已有结果。 */
    public static class StrategyInProgress extends RuntimeException {}

    /**
     * 结合路由暂停标记、待完成状态及生产组检查点判断能否继续轮询。
     *
     * @param trace 关联执行请求的根追踪号
     * @param result 实际实验结果及各组信息
     * @return 可按原外数任务继续查询时为 true
     */
    boolean canPollOriginal(String trace, RuleExperimentExecuteResult result) {
        if (result == null || result.routingPaused() || result.platformStatus() != com.hengshucredit.rule.model.PlatformCode.RESULT_PENDING) return false;
        String child = result.getProductionGroup() == null ? trace : result.getProductionGroup().getTraceId();
        return child != null && ruleStates.canPollOriginal(trace, child);
    }

    /**
     * 实验结果持久化的版本包装，用于区分历史序列化格式。
     *
     * @param snapshotVersion 执行快照结构版本号
     * @param result 生产组、测试组及执行结论
     */
    private record Snapshot(int snapshotVersion,
                            @com.fasterxml.jackson.annotation.JsonUnwrapped RuleExperimentExecuteResult result) { }

    /**
     * 用当前快照版本序列化并保护结果，保留可核验的完整性信息。
     *
     * @param result 实际实验结果及各组信息
     * @return 带校验信息的快照文本，空结果写为 null 文本
     */
    static String writeResult(RuleExperimentExecuteResult result) {
        return result == null ? "null" : ExecutionOrderResult.protect(CanonicalJson.write(new Snapshot(3, result)));
    }

    /**
     * 校验实验快照后按格式版本反序列化，兼容旧版对象引用。
     *
     * @param json 已持久化的订单内容
     * @return 还原的分流结果，空快照返回 null
     */
    public static RuleExperimentExecuteResult readResult(String json) {
        if (json == null || "null".equals(json)) return null;
        json = ExecutionOrderResult.verified(json);
        // Legacy experiment snapshots may contain FastJSON object references.
        if (!json.contains("\"$ref\"")) return CanonicalJson.readSnapshot(json, RuleExperimentExecuteResult.class);
        var raw = JSON.parseObject(json, com.alibaba.fastjson.parser.Feature.DisableSpecialKeyDetect);
        return raw.getIntValue("snapshotVersion") >= 2
                ? CanonicalJson.readSnapshot(json, RuleExperimentExecuteResult.class)
                : JSON.parseObject(json, RuleExperimentExecuteResult.class);
    }

    /**
     * 校验成功状态、平台码及追踪号是否匹配原实验订单。
     *
     * @param json 已持久化的订单内容
     * @param traceId 本次调用的追踪号
     * @return 可向原调用方返回的已验证实验结果
     */
    public static RuleExperimentExecuteResult readSuccessfulResult(String json, String traceId) {
        try {
            var result = readResult(json);
            if (result == null || !result.isSuccess() || result.getPlatformCode() != null &&
                    !com.hengshucredit.rule.model.PlatformCode.SUCCESS.code().equals(result.getPlatformCode()) || result.getExperimentTraceId() != null
                    && !java.util.Objects.equals(traceId, result.getExperimentTraceId())) throw ExecutionOrderResult.invalidSnapshot();
            return result;
        } catch (IllegalArgumentException | com.alibaba.fastjson.JSONException invalid) { throw ExecutionOrderResult.invalidSnapshot(); }
    }

    /**
     * 在持有租约期间核对实验结果，保存最终或等待状态并更新关联回执与结算。
     *
     * @param decision 当前请求的幂等受理判定
     * @param result 实际实验结果及各组信息
     */
    @org.springframework.transaction.annotation.Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void complete(Decision decision, RuleExperimentExecuteResult result) {
        if (decision == null || !decision.claimed) return;
        if (decision.state.dispatchJson() != null && (result == null || result.getExperimentTraceId() != null
                && !java.util.Objects.equals(result.getExperimentTraceId(), decision.getTraceId())))
            throw new IllegalStateException("引擎未返回原订单的有效实验结果");
        boolean customerOrder = billingExecution != null && decision.state.dispatchJson()!=null && result!=null
                && !result.routingPaused()
                && result.platformStatus()!=com.hengshucredit.rule.model.PlatformCode.RESULT_PENDING
                && result.platformStatus()!=com.hengshucredit.rule.model.PlatformCode.EXECUTION_UNKNOWN
                && billingExecution.managed(decision.getTraceId());
        String status = result != null && result.isSuccess() ? "SUCCEEDED"
                        : result != null && result.routingPaused() ? "PAUSED_ROUTING"
                        : result != null && result.platformStatus() == com.hengshucredit.rule.model.PlatformCode.RESULT_PENDING
                        ? "WAITING_EXTERNAL" : result != null && result.platformStatus() == com.hengshucredit.rule.model.PlatformCode.EXECUTION_UNKNOWN
                        ? "OUTCOME_UNKNOWN" : customerOrder ? "FAILED_FINAL" : "FAILED_RETRYABLE";
        int changed = jdbcTemplate.update("UPDATE rule_experiment_execution_state SET status=?, result_json=?, "
                        + "error_message=LEFT(?,1024), lease_owner=NULL, lease_until=CASE WHEN ? THEN DATE_ADD(NOW(6),INTERVAL 30 SECOND) ELSE NULL END, "
                        + "expire_time=TIMESTAMPADD(DAY,1,NOW(6)), " + lifetime.renewBoundReceipt() + ", finish_time=NOW(6) "
                        + "WHERE id=? AND lease_owner=?" + lifetime.liveLease(),
                status,
                writeResult(result), result == null ? "实验结果为空" : result.getErrorMessage(),
                !"CACHE_THEN_CALL".equals(decision.externalRecoveryMode) && canPollOriginal(decision.getTraceId(), result), decision.state.id(), decision.owner);
        if (changed != 1) throw new IllegalStateException("实验执行租约已失效，无法提交旧尝试结果");
        ServiceTrace.lifecycle("EXPERIMENT_FINISHED", decision.getTraceId(), decision.state.projectId(), decision.getAttemptNo(), status);
        if (customerOrder) billingExecution.settleExperiment(decision.getTraceId(),result);
    }

    /**
     * 判断暂停路由的订单是否可以采用修复后的实验配置。
     *
     * @param state 当前订单在数据库中的状态快照
     * @param request 实验运行请求及其版本选择
     * @return 仅非固定版本且尚未绑定具体策略的暂停路由可采用修复
     */
    private boolean canAdoptRoutingRepair(State state, RuleExperimentExecuteRequest request) {
        return "PAUSED_ROUTING".equals(state.status()) && request != null && !"FIXED".equals(request.getVersionMode())
                && state.dispatchJson() != null && JSON.parseObject(state.dispatchJson()).get("strategy") == null;
    }

    /**
     * 异常退出时释放有效租约，已登记分派的处理结果标为待核实，其他失败可重试。
     *
     * @param decision 当前请求的幂等受理判定
     * @param errorMessage 失败原因，成功时可为空
     */
    public void release(Decision decision, String errorMessage) {
        if (decision == null || !decision.claimed) return;
        int changed = jdbcTemplate.update("UPDATE rule_experiment_execution_state SET status=IF(dispatch_json IS NULL,'FAILED_RETRYABLE','OUTCOME_UNKNOWN'), "
                        + "error_message=LEFT(?,1024), lease_owner=NULL, lease_until=NULL, finish_time=NOW(6) "
                        + "WHERE id=? AND lease_owner=?" + lifetime.liveLease(),
                errorMessage, decision.state.id(), decision.owner);
        if (changed == 1) ServiceTrace.lifecycle("EXPERIMENT_RELEASED", decision.getTraceId(), decision.state.projectId(),
                decision.getAttemptNo(), decision.state.dispatchJson() == null ? "FAILED_RETRYABLE" : "OUTCOME_UNKNOWN");
    }

    /**
     * 根据项目归属分配实验追踪号，全局实验使用全局作用域。
     *
     * @param projectId 当前业务所属项目主键
     * @return 带实验类型和范围编码的追踪号
     */
    private static String newTrace(Long projectId) {
        return projectId == null || projectId == 0
                ? TraceIdGenerator.generate("EX", "G", TraceIdGenerator.GLOBAL_SCOPE_CODE)
                : TraceIdGenerator.generate("EX", "P", TraceIdGenerator.projectScopeCode(projectId));
    }

    /**
     * 按追踪号查询实验时返回的订单、原请求及恢复所需的执行阶段。
     *
     * @param projectId 当前业务所属项目主键
     * @param experimentCode 分流实验编码
     * @param request 实验运行请求及其版本选择
     * @param status 实验订单所处的阶段
     * @param attemptNo 本次执行尝试的序号
     * @param resultJson 已序列化的执行结果快照
     * @param error 上次执行的错误说明
     * @param expireTime 执行状态过期时间
     * @param dispatchJson 序列化保存的分派信息
     * @param leaseUntil 本次执行租约的截止时刻
     */
    public record TraceRequest(Long projectId, String experimentCode, RuleExperimentExecuteRequest request, String status,
                               int attemptNo, String resultJson, String error, LocalDateTime expireTime, String dispatchJson,
                               LocalDateTime leaseUntil) {
        /**
         * 兼容未返回租约时刻的查询记录，租约截止字段留空。
         *
         * @param projectId 当前业务所属项目主键
         * @param experimentCode 分流实验编码
         * @param request 实验运行请求及其版本选择
         * @param status 实验订单所处的阶段
         * @param attemptNo 本次执行尝试的序号
         * @param resultJson 已序列化的执行结果快照
         * @param error 上次执行的错误说明
         * @param expireTime 执行状态过期时间
         * @param dispatchJson 序列化保存的分派信息
         */
        public TraceRequest(Long projectId, String experimentCode, RuleExperimentExecuteRequest request, String status,
                            int attemptNo, String resultJson, String error, LocalDateTime expireTime, String dispatchJson) {
            this(projectId, experimentCode, request, status, attemptNo, resultJson, error, expireTime, dispatchJson, null);
        }
    }

    /**
     * 按实验追踪号读取原请求及当前状态，供查询和恢复前核对调用方。
     *
     * @param traceId 本次调用的追踪号
     * @return 订单摘要及可验证的请求，未找到时为空
     */
    public TraceRequest byTrace(String traceId) {
        return jdbcTemplate.query("SELECT project_id,experiment_code,request_json,status,attempt_no,result_json,error_message," + RuleExecutionStateService.RESULT_EXPIRY + ",dispatch_json,lease_until,request_digest "
                + "FROM rule_experiment_execution_state WHERE experiment_trace_id=? AND (expire_time>NOW(6) OR http_receipt_until>NOW(6) OR status IN ('QUEUED','RUNNING','FAILED_FINAL','OUTCOME_UNKNOWN') OR dispatch_json IS NOT NULL AND status<>'SUCCEEDED')",
                (rs, ignored) -> new TraceRequest(rs.getLong(1), rs.getString(2),
                        originalRequest(rs.getString(3), rs.getString(11)), rs.getString(4),
                        rs.getInt(5), rs.getString(6), rs.getString(7), rs.getObject(8, LocalDateTime.class), rs.getString(9),
                        rs.getObject(10, LocalDateTime.class)), traceId)
                .stream().findFirst().orElse(null);
    }

    /**
     * 先用请求摘要核对存储原文再反序列化，避免使用损坏数据恢复。
     *
     * @param json 已持久化的订单内容
     * @param digest 本次核对的配置或请求摘要
     * @return 校验一致的实验请求，失配或解析错误时为空
     */
    private RuleExperimentExecuteRequest originalRequest(String json, String digest) {
        if (json == null || !sha256(json).equals(digest)) return null;
        try {
            return JSON.parseObject(json, RuleExperimentExecuteRequest.class);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    /**
     * 在给定项目的同一实验内按幂等键摘要检索订单。
     *
     * @param projectId 当前业务所属项目主键
     * @param experimentId 分流实验主键
     * @param keyHash 用于定位幂等记录的请求键摘要
     * @return 已有实验状态，未命中时为空
     */
    public State find(Long projectId, Long experimentId, String keyHash) {
        return readState("project_id=? AND experiment_id=? AND request_key_hash=?", projectId,experimentId,keyHash);
    }

    /**
     * 按内部条件统一加载实验执行状态和租约元信息。
     *
     * @param predicate 固定 SQL 筛选片段
     * @param args 与查询占位符对应的绑定参数
     * @return 首个匹配的状态，无匹配记录时为空
     */
    private State readState(String predicate, Object... args) {
        return jdbcTemplate.query("SELECT id, project_id, experiment_id, experiment_code, request_key_hash, request_digest, "
                        + "experiment_trace_id, config_digest, status, attempt_no, result_json, error_message, lease_owner, lease_until, expire_time, dispatch_json "
                        + "FROM rule_experiment_execution_state WHERE " + predicate + " LIMIT 1",
                (rs, row) -> new State(rs.getLong("id"), rs.getLong("project_id"), rs.getLong("experiment_id"),
                        rs.getString("experiment_code"), rs.getString("request_key_hash"), rs.getString("request_digest"),
                        rs.getString("experiment_trace_id"), rs.getString("config_digest"), rs.getString("status"),
                        rs.getInt("attempt_no"), rs.getString("result_json"), rs.getString("error_message"),
                        rs.getString("lease_owner"), rs.getObject("lease_until", LocalDateTime.class),
                        rs.getObject("expire_time", LocalDateTime.class), rs.getString("dispatch_json")), args)
                .stream().findFirst().orElse(null);
    }

    /**
     * 按项目和实验的业务键清理符合保留期策略的历史订单。
     *
     * @param projectId 当前业务所属项目主键
     * @param experimentId 分流实验主键
     * @param keyHash 用于定位幂等记录的请求键摘要
     */
    private void deleteExpired(Long projectId, Long experimentId, String keyHash) {
        ruleStates.deleteExpiredBusinessKey(true, projectId, experimentId, keyHash);
    }

    /**
     * 计算实验业务键或请求原文的 SHA-256 摘要。
     *
     * @param value 用于精确比较的原始文本
     * @return 十六进制摘要文本
     */
    private String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(digest.length * 2);
            for (byte b : digest) out.append(String.format("%02x", b & 0xff));
            return out.toString();
        } catch (Exception e) { throw new IllegalStateException("实验幂等键摘要失败", e); }
    }

    /** 实验受理结果类型，用于区分无需幂等、已领取、已完成、冲突、排队和执行中。 */
    public enum Status { DISABLED, QUEUED, CLAIMED, COMPLETED, CONFLICT, IN_PROGRESS }

    /** 当前实验订单的处理决定，只有取得租约的调用方可以推进执行并提交结果。 */
    public static final class Decision {
        /**
         * 从本次决定关联的持久化状态恢复分派上下文。
         *
         * @return 原分派选项，没有记录时为空
         */
        ExecutionDispatch dispatch() {
            return state == null || state.dispatchJson() == null ? null : JSON.parseObject(state.dispatchJson(), ExecutionDispatch.class);
        }
        /**
         * 读取接单时固定的外数恢复模式。
         *
         * @return 初次受理的恢复约定，未记录时为空
         */
        public String acceptedRecoveryMode() {
            var options = dispatch();
            return options == null ? null : options.externalRecoveryMode();
        }
        private String externalRecoveryMode;
        private VariableResolutionInvocationCache routingCalls;
        /**
         * 调整本轮恢复中使用的外部来源策略。
         *
         * @param mode 本次继续调用或复用结果的方式
         */
        public void setExternalRecoveryMode(String mode) { externalRecoveryMode = mode; }
        private final boolean claimed;
        private final State state;
        private final String owner;
        private final RuleExperimentExecuteResult result;
        private final Status status;
        private final String configDigest;

        /**
         * 组合实验判定状态、租约、结果与配置指纹。
         *
         * @param claimed 当前执行者是否已领取订单
         * @param state 当前订单在数据库中的状态快照
         * @param owner 当前尝试的租约持有者标识
         * @param result 实际实验结果及各组信息
         * @param status 实验订单所处的阶段
         * @param configDigest 当前实验配置的指纹
         */
        private Decision(boolean claimed, State state, String owner, RuleExperimentExecuteResult result,
                         Status status, String configDigest) {
            this.claimed = claimed; this.state = state; this.owner = owner;
            this.result = result; this.status = status; this.configDigest = configDigest;
            if (state != null) ServiceTrace.lifecycle(claimed && state.attemptNo() > 1 ? "EXPERIMENT_RESUME" : "EXPERIMENT_DECISION",
                    state.experimentTraceId(), state.projectId(), state.attemptNo(), status.name());
        }

        /**
         * 为无需启用幂等协调的调用构造判定。
         *
         * @return 不持有租约的禁用状态
         */
        static Decision disabled() { return new Decision(false, null, null, null, Status.DISABLED, null); }
        /**
         * 标记当前尝试已获得实验执行权。
         *
         * @param state 当前订单在数据库中的状态快照
         * @param owner 当前尝试的租约持有者标识
         * @param digest 本次核对的配置或请求摘要
         * @return 含持有者与配置摘要的可执行决定
         */
        static Decision claimed(State state, String owner, String digest) { return new Decision(true, state, owner, null, Status.CLAIMED, digest); }
        /**
         * 为已完成的请求附上核验过的结果。
         *
         * @param state 当前订单在数据库中的状态快照
         * @param result 实际实验结果及各组信息
         * @return 可直接返回的重放决定
         */
        static Decision completed(State state, RuleExperimentExecuteResult result) { return new Decision(false, state, null, result, Status.COMPLETED, state.configDigest()); }
        /**
         * 在没有可关联状态行时报告幂等冲突。
         *
         * @return 不包含订单快照的冲突决定
         */
        static Decision conflict() { return conflict(null); }
        /**
         * 在重复键与请求内容不一致时保留原订单信息。
         *
         * @param state 当前订单在数据库中的状态快照
         * @return 可供核对原订单的冲突决定
         */
        static Decision conflict(State state) { return new Decision(false, state, null, null, Status.CONFLICT, null); }
        /**
         * 为其他执行者仍在处理的请求生成状态提示。
         *
         * @param state 当前订单在数据库中的状态快照
         * @return 不持有执行权的进行中决定
         */
        static Decision inProgress(State state) { return new Decision(false, state, null, null, Status.IN_PROGRESS, state.configDigest()); }
        /**
         * 标记已受理但尚未运行的实验订单。
         *
         * @param state 当前订单在数据库中的状态快照
         * @return 可按原标识查询的排队决定
         */
        static Decision queued(State state) { return new Decision(false, state, null, null, Status.QUEUED, state.configDigest()); }
        /**
         * 选择实验处理分支前读取幂等判定。
         *
         * @return 本次受理状态枚举
         */
        public Status getStatus() { return status; }
        /**
         * 获取已完成实验可直接复用的结果。
         *
         * @return 原实验结果，其他决定可为空
         */
        public RuleExperimentExecuteResult getResult() { return result; }
        /**
         * 获取与本次判定关联的实验追踪号。
         *
         * @return 原订单标识，不关联状态时为空
         */
        public String getTraceId() { return state == null ? null : state.experimentTraceId(); }
        /**
         * 读取本次判定依据的持久化状态。
         *
         * @return 关联订单，无记录时可为空
         */
        public State state() { return state; }
        /**
         * 为持久化操作取出已存在的实验订单主键。
         *
         * @return 当前状态行主键，调用前须确认已绑定订单
         */
        public long getStateId() { return state.id(); }
        /**
         * 读取当前实验尝试的序号。
         *
         * @return 状态中保存的序号，无状态时默认 1
         */
        public int getAttemptNo() { return state == null ? 1 : state.attemptNo(); }
        /**
         * 确认当前执行者能否运行及写回本次实验。
         *
         * @return 决定已授予执行租约时为 true
         */
        public boolean isClaimed() { return claimed; }
    }

    /**
     * 实验执行状态的不可变读取结果，包含业务键、输入与配置指纹以及租约和回执身份。
     *
     * @param id 实验执行状态主键
     * @param projectId 当前业务所属项目主键
     * @param experimentId 分流实验主键
     * @param experimentCode 分流实验编码
     * @param keyHash 用于定位幂等记录的请求键摘要
     * @param requestDigest 本次原始请求内容的摘要
     * @param experimentTraceId 分流实验的根追踪号
     * @param configDigest 当前实验配置的指纹
     * @param status 实验订单所处的阶段
     * @param attemptNo 本次执行尝试的序号
     * @param resultJson 已序列化的执行结果快照
     * @param errorMessage 失败原因，成功时可为空
     * @param leaseOwner 本次执行持有的租约标识
     * @param leaseUntil 本次执行租约的截止时刻
     * @param expireTime 执行状态过期时间
     * @param dispatchJson 序列化保存的分派信息
     */
    public record State(Long id, Long projectId, Long experimentId, String experimentCode,
                        String keyHash, String requestDigest, String experimentTraceId,
                        String configDigest, String status, int attemptNo, String resultJson,
                        String errorMessage, String leaseOwner, LocalDateTime leaseUntil,
                        LocalDateTime expireTime, String dispatchJson) { }
}
