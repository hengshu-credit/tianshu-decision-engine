package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.core.trace.ServiceTrace;
import com.hengshucredit.rule.model.dto.ApiScenarioExecutionResponse;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.auth.CredentialCipher;
import com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler;
import com.hengshucredit.rule.server.service.RuleExecuteService.ExecutionOutcome;
import com.hengshucredit.rule.server.service.RuleIdempotencyService;
import com.hengshucredit.rule.server.service.VariableResolutionInvocationCache;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Supplier;

/** 生产测试的检查点归属审批行。业务订单的键、自动派发器和结果查询均不可见。 */
@Service
@RequiredArgsConstructor
public class ProductionTestRecovery implements TestOrderRecovery {
    private final JdbcTemplate jdbc;
    private final ConsoleDataPermissionHandler filter;
    private final CredentialCipher cipher;
    private final RuleIdempotencyService orders;
    private static final ThreadLocal<Attempt> CURRENT = new ThreadLocal<>();

    public static Attempt current() { return CURRENT.get(); }

    /** 每个分组、条件规则与普通规则各自持有原始追踪号、来源回执、根快照和成功结果。 */
    private static final class Stage {
        public String trace;
        public String identity;
        public String snapshot;
        public Map<String,Object> steps = new LinkedHashMap<>();
        public String status;
        public RuleResult result;
        public Map<String,Object> params;
    }

    private record Checkpoint(String runId, int rowNo, String trace, LocalDateTime time, String digest,
                              Map<String,Stage> stages, Map<String,String> selections,
                              ApiScenarioExecutionResponse response, String diagnosticRequestId) {
        String status() {
            if (response != null && response.execution().isSuccess()) return "SUCCEEDED";
            boolean waiting = false;
            for (var stage : stages.values()) {
                if ("UNKNOWN".equals(stage.status) || "OUTCOME_UNKNOWN".equals(stage.status)) return "UNKNOWN";
                for (var value : stage.steps.values()) {
                    if (!(value instanceof Map<?,?> step)) return "UNKNOWN";
                    if (!"EXTERNAL_API".equals(step.get("sourceType"))) continue;
                    if (!(step.get("metadata") instanceof Map<?,?> metadata)) return "UNKNOWN";
                    Object status = step.get("status");
                    if ("UNKNOWN".equals(status) && metadata.get("providerKey")==null
                            || "SUCCESS".equals(status) && step.get("response")==null
                            || metadata.get("blockedStepId")!=null || Boolean.TRUE.equals(metadata.get("manualRetry"))) {
                        return "UNKNOWN";
                    }
                    if ("WAITING_EXTERNAL".equals(status)) waiting = true;
                }
            }
            String state = response == null ? null : response.execution().getExecutionStatus();
            if ("UNKNOWN".equals(state) || "OUTCOME_UNKNOWN".equals(state)) return "UNKNOWN";
            if ("FAILED_FINAL".equals(state)) return state;
            return waiting || "WAITING_EXTERNAL".equals(state) ? "WAITING_EXTERNAL" : "FAILED_RETRYABLE";
        }
    }

    private Checkpoint load(String runId, int rowNo, String trace, String digest) {
        var row = jdbc.queryForMap(filter.filterSql("""
                SELECT r.started_at,r.checkpoint_cipher FROM rule_test_result r
                 WHERE r.run_id=? AND r.row_no=? AND r.trace_id=?
                """),runId,rowNo,trace);
        var time = row.get("started_at") instanceof java.sql.Timestamp stamp
                ? stamp.toLocalDateTime() : (LocalDateTime) row.get("started_at");
        String encoded = (String)row.get("checkpoint_cipher");
        if (encoded==null) return digest==null ? null : new Checkpoint(runId,rowNo,trace,time,digest,
                new LinkedHashMap<>(),new LinkedHashMap<>(),null,ServiceTrace.requestId());
        try {
            var saved = TestRunCodec.read(cipher.decrypt(encoded),Checkpoint.class);
            if (saved==null || !runId.equals(saved.runId()) || rowNo!=saved.rowNo() || !trace.equals(saved.trace())
                    || !time.equals(saved.time()) || digest!=null && !digest.equals(saved.digest())
                    || saved.stages()==null || saved.selections()==null
                    || saved.response()!=null && (saved.response().execution()==null
                    || !trace.equals(saved.response().execution().getTraceId()))) {
                throw new IllegalArgumentException("断点与原测试不符");
            }
            return saved;
        } catch (IllegalArgumentException invalid) {
            throw new InvalidCheckpoint(invalid);
        }
    }

    private static final class InvalidCheckpoint extends IllegalStateException {
        InvalidCheckpoint(Throwable cause) { super("测试执行断点损坏或不属于本次审批，已阻止重复调用",cause); }
    }

    @Override public String status(String runId,int rowNo,String traceId) {
        try {
            var saved = load(runId,rowNo,traceId,null);
            return saved==null ? null : saved.status();
        } catch (InvalidCheckpoint invalid) { return "UNKNOWN"; }
    }

    @Override public RuleResult completed(String runId,int rowNo,String traceId) {
        try {
            var saved = load(runId,rowNo,traceId,null);
            return saved==null || saved.response()==null ? null : saved.response().execution();
        } catch (InvalidCheckpoint invalid) { return null; }
    }

    @Override public ApiScenarioExecutionResponse execute(String traceId, TestRunRequest request, int rowNo,
            String runId, String leaseOwner, int attempt, Supplier<ApiScenarioExecutionResponse> operation) {
        if (!"PRODUCTION".equals(request.mode()) || rowNo<1 || rowNo>request.rows().size() || attempt<1) {
            throw new IllegalArgumentException("生产测试订单无效");
        }
        // 不为批次的每一行重复计算整份文件的摘要。完整审批摘要已在任务领取时复核。
        var digest = TestRunCodec.digest(Arrays.asList(request.targetType(),request.targetId(),request.projectId(),
                request.executionSource(),request.versionId(),request.scenarioId(),request.rows().get(rowNo-1)));
        var saved = load(runId,rowNo,traceId,digest);
        var status = saved.status();
        if ("SUCCEEDED".equals(status) || "FAILED_FINAL".equals(status)) return saved.response();
        if ("UNKNOWN".equals(status)) {
            var result = saved.response()==null ? new RuleResult() : saved.response().execution();
            result.setExecutionStatus(status);
            result.setTraceId(traceId);
            result.setErrorMessage("原外数请求受理状态无法确认，已阻止重复调用，请核实原回执");
            return new ApiScenarioExecutionResponse(result,null,null);
        }
        var active = new Attempt(saved,leaseOwner,attempt);
        var previous = CURRENT.get();
        CURRENT.set(active);
        try (var scope = ServiceTrace.order(saved.diagnosticRequestId(), traceId)) {
            if (attempt > 1) ServiceTrace.lifecycle("RESUME", traceId, request.projectId(), attempt, "RUNNING");
            active.persist();
            var response = operation.get();
            var result = response.execution();
            if (!traceId.equals(result.getTraceId())) throw new IllegalStateException("生产测试未返回原订单追踪号");
            result.setAttemptNo(attempt);
            result.setResumed(attempt>1);
            active.finish(response);
            return response;
        } finally {
            active.close();
            if (previous==null) CURRENT.remove(); else CURRENT.set(previous);
        }
    }

    /** 一笔测试的一次尝试。来源解析可能并行，发送前的意图和完成回执必须串行落库。 */
    public final class Attempt {
        private final String lease;
        private final int number;
        private final Checkpoint saved;
        private boolean stopped;

        private Attempt(Checkpoint saved, String lease, int number) {
            this.saved = saved;
            this.lease = lease;
            this.number = number;
        }

        public String traceId() { return saved.trace(); }
        public LocalDateTime time() { return saved.time(); }

        /** 生产组路由完成后保存条件轨迹，恢复时仅回填证据。 */
        public List<Map<String,Object>> routeFrames() { return TestRunBindings.routes(); }

        public boolean started(String key) { return saved.stages().containsKey(key); }

        private synchronized void persist() {
            write(saved);
        }

        private synchronized void close() { stopped = true; }

        private synchronized void finish(ApiScenarioExecutionResponse response) {
            var completed = new Checkpoint(saved.runId(),saved.rowNo(),saved.trace(),saved.time(),saved.digest(),
                    saved.stages(),saved.selections(),response,saved.diagnosticRequestId());
            response.execution().setExecutionStatus(completed.status());
            write(completed);
            stopped = true;
        }

        private void write(Checkpoint checkpoint) {
            if (stopped) throw new IllegalStateException("测试断点写入已停止");
            try {
                int changed = jdbc.update("""
                        UPDATE rule_test_result SET checkpoint_cipher=?
                         WHERE run_id=? AND row_no=? AND trace_id=? AND attempt_no=? AND recovery_status='RUNNING'
                           AND EXISTS (SELECT 1 FROM rule_test_run t WHERE t.id=? AND t.lease_owner=?
                               AND (t.lease_until>NOW(6) OR t.status='CANCELLED'))
                        """,cipher.encrypt(CanonicalJson.write(checkpoint)),saved.runId(),saved.rowNo(),saved.trace(),
                        number,saved.runId(),lease);
                if (changed!=1) throw new IllegalStateException("测试执行租约已失效，禁止继续原尝试");
                ServiceTrace.lifecycle("CHECKPOINT_SAVED", saved.trace(), null, number,
                        checkpoint == saved ? "RUNNING" : checkpoint.status());
            } catch (RuntimeException error) {
                stopped = true;
                throw error;
            }
        }

        public <T> T selection(String name,Class<T> type) {
            String value = saved.selections().get(name);
            return value==null ? null : TestRunCodec.read(value,type);
        }

        public synchronized void select(String name,Object value) {
            saved.selections().put(name,CanonicalJson.write(value));
            persist();
        }

        private synchronized void snapshot(Stage stage,String json) {
            stage.snapshot = json;
            persist();
        }

        private synchronized void step(Stage stage,VariableResolutionInvocationCache.SourceStep step) {
            stage.steps.put(step.getSourceKey(),step.toMap());
            persist();
        }

        public VariableResolutionInvocationCache routingCache() {
            var stage = saved.stages().computeIfAbsent("ROUTE",key -> new Stage());
            var cache = new VariableResolutionInvocationCache();
            cache.restoreCompletedSteps(stage.steps);
            cache.setSourceStepListener(receipt -> step(stage,receipt));
            return cache;
        }

        public boolean succeeded(String key) {
            var stage = saved.stages().get(key);
            return stage!=null && stage.result!=null && stage.result.isSuccess();
        }

        public ExecutionOutcome rule(String key,Long id,Long revision,String digest,Supplier<String> allocate,
                                     VariableResolutionInvocationCache routing, Supplier<ExecutionOutcome> operation) {
            var stage = saved.stages().computeIfAbsent(key,k -> new Stage());
            String identity = TestRunCodec.digest(Arrays.asList(id,revision,digest));
            if (stage.trace==null) {
                stage.identity = identity;
                stage.trace = allocate.get();
                persist();
            } else if (!identity.equals(stage.identity)) {
                throw new IllegalStateException("测试规则修订或制品与断点不符，无法继续执行");
            }
            if (succeeded(key)) return new ExecutionOutcome(stage.result,stage.params);
            var checkpoint = new RuleIdempotencyService.TestCheckpoint(stage.trace,number,stage.snapshot,
                    new LinkedHashMap<>(stage.steps),json -> snapshot(stage,json),receipt -> step(stage,receipt));
            var outcome = orders.withTestCheckpoint(checkpoint,revision,digest,routing,operation::get);
            if (!stage.trace.equals(outcome.getResult().getTraceId())) throw new IllegalStateException("测试规则追踪号不符");
            synchronized (this) {
                stage.status = outcome.getResult().getExecutionStatus();
                if (outcome.getResult().isSuccess()) {
                    stage.result = outcome.getResult();
                    stage.params = outcome.getExecuteParams();
                }
                persist();
            }
            return outcome;
        }
    }
}
