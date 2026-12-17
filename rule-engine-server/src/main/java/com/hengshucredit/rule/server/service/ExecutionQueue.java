package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.dto.RuleExperimentExecuteResult;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.auth.ProjectExecutionGuard;
import com.hengshucredit.rule.server.config.ExecutionAdmission;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** A persisted order is the unit of admission. HTTP callers and recovery workers use the same lease. */
@Service
public class ExecutionQueue {
    private static final Logger log = LoggerFactory.getLogger(ExecutionQueue.class);
    @Resource private JdbcTemplate jdbc;
    @Resource private ExecutionOrderLifetime lifetime = ExecutionOrderLifetime.DEFAULT;
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.billing.BillingExecution billingExecution;
    @Resource private ExecutionAdmission admission;
    @Resource private ProjectExecutionGuard projectGuard;
    @Resource private ProjectAuthService authService;
    @Resource private RuleExperimentExecutionStateService experiments;
    @Resource private RuleExperimentService experimentService;
    @Resource private RuleIdempotencyService orders;
    @Resource private RuleExecutionStateService states;
    @Resource private RulePublishedMapper publishedRules;
    @Resource private RuleExecuteService rules;
    @Resource private com.hengshucredit.rule.server.openapi.OpenApiContractService contracts;

    private final ExecutorService recovery = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "accepted-order-recovery");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean scanning = new AtomicBoolean();
    private boolean experimentFirst;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 16, 30,
            TimeUnit.SECONDS, new SynchronousQueue<>(), task -> {
        Thread thread = new Thread(task, "accepted-order-worker");
        thread.setDaemon(true);
        return thread;
    });
    private final java.util.Set<String> assigned = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public boolean enter() {
        int remaining = RequestDeadlineContext.remainingMillis();
        return remaining > 0 && admission.enter(RequestDeadlineContext.currentNanoTime(), remaining);
    }

    public void leave() { admission.leave(); }

    public boolean enter(ProjectAuthContext auth) {
        if (admission == null
                || auth == null
                || admission.forProject(auth.getExecutionProjectId()) == admission) return enter();
        int remaining = RequestDeadlineContext.remainingMillis();
        return remaining > 0
                && admission
                        .forProject(auth.getExecutionProjectId())
                        .enter(RequestDeadlineContext.currentNanoTime(), remaining);
    }

    public void leave(ProjectAuthContext auth) {
        if (admission == null
                || auth == null
                || admission.forProject(auth.getExecutionProjectId()) == admission) leave();
        else admission.forProject(auth.getExecutionProjectId()).leave();
    }

    /** 超级身份代为续跑机构订单时，文件目录和执行权限继续使用接单凭据。 */
    public ProjectAuthContext resumeIdentity(ProjectAuthContext caller, Long projectId, String dispatchJson) {
        if (caller.isInstitutionAccess()) return caller.withExecutionProject(projectId);
        if (!caller.isGlobalAccess() || dispatchJson == null) return caller;
        var saved = JSON.parseObject(dispatchJson, ExecutionDispatch.class);
        if (saved == null || saved.authId() == null || saved.authId() <= 0) return caller;
        var original = authService.queuedContext(projectId, saved);
        return original != null && original.isInstitutionAccess() ? original.withExecutionProject(projectId) : original;
    }

    public ProjectExecutionGuard.Permit permit(ProjectAuthContext auth) {
        return projectGuard.acquire(auth.getAuthId(), auth.getAccessPolicy());
    }

    public <T> ApiResponse<T> defer(boolean experiment, String traceId) {
        String table = experiment ? "rule_experiment_execution_state" : "rule_execution_state";
        String trace = experiment ? "experiment_trace_id" : "root_trace_id";
        try {
        try {
            jdbc.update("UPDATE " + table + " SET lease_until=NOW(6) WHERE " + trace + "=? AND status='QUEUED' AND lease_owner IS NULL", traceId);
        } catch (org.springframework.dao.DataAccessException outage) {
            // 接单事务已经提交。唤醒只是加速，数据库恢复后常规扫描仍可从 QUEUED 接管。
            log.warn("已接单但未能提前唤醒队列，trace={}", traceId);
        }
        } catch (org.springframework.dao.DataAccessException unavailable) {
            // 此处仅提前唤醒；持久接单已经成功，普通扫描按接单时间照常接管。
            log.warn("未能提前唤醒已接收订单，trace={}", traceId, unavailable);
        }
        return pending(traceId);
    }

    public static <T> ApiResponse<T> pending(String traceId) {
        var response = ApiResponse.<T>fail(PlatformCode.RESULT_PENDING, "订单已接收，可按追踪号查询执行结果");
        response.setTraceId(traceId);
        return response;
    }

    public RuleExperimentExecuteResult executeExperiment(RuleExperimentExecutionStateService.Decision claim,
                                                 ProjectAuthContext auth, String code, com.hengshucredit.rule.model.dto.RuleExperimentExecuteRequest request) {
        try {
            var result = experiments.withLease(claim, () -> experimentService.executeForCaller(
                    code, auth, request, claim.getTraceId()));
            experiments.complete(claim, result);
            return result;
        } catch (RuleExperimentExecutionStateService.StrategyInProgress running) {
            experiments.awaitStrategy(claim);
            return null;
        } catch (RuntimeException failure) {
            experiments.release(claim, failure.getMessage());
            throw failure;
        }
    }

    @Scheduled(fixedDelay = 1000, initialDelay = 2000)
    public void recover() {
        if (recovery.isShutdown() || !scanning.compareAndSet(false,true)) return;
        try {
            recovery.execute(() -> {
                try {
                    // 先给同步请求执行机会，再接管失联或已返回待处理状态的请求。
                    experimentFirst = !experimentFirst;
                    for (boolean experiment : List.of(experimentFirst, !experimentFirst)) {
                        try {
                            recoverOne(experiment);
                        } catch (RuntimeException failure) {
                            log.warn("待执行订单领取失败，将继续检查持久队列，experiment={}", experiment, failure);
                        }
                    }
                } finally { scanning.set(false); }
            });
        } catch (RejectedExecutionException shutdown) { scanning.set(false); }
    }

    private record Work(long id, long project, String trace, String status, int attempt, String dispatchJson, boolean missingLease) {}
    private static final class ScanPosition {
        long after;
        long through;
    }
    private final ScanPosition ruleScan = new ScanPosition();
    private final ScanPosition experimentScan = new ScanPosition();

    void recoverOne(boolean experiment) {
        String table = experiment ? "rule_experiment_execution_state" : "rule_execution_state";
        String traceField = experiment ? "experiment_trace_id" : "root_trace_id";
        // 独立于工作线程及租约心跳，即使全部执行槽都被卡住，订单仍有可查询的最终结局。
        stopBatch(table, "status IN ('QUEUED','RUNNING','WAITING_EXTERNAL','PAUSED_ROUTING') AND create_time<=" + lifetime.cutoff()
                        + " AND (dispatch_json IS NOT NULL OR status='QUEUED' OR lease_until IS NULL OR lease_until<=NOW(6))",
                "超过最长处理时间，订单未开始执行", "超过最长处理时间，已停止自动恢复，请核实原处理结果");
        if (!experiment) {
            stopBatch(table, "status IN ('QUEUED','RUNNING','WAITING_EXTERNAL') AND " + ExecutionOrderLifetime.STOPPED_PARENT,
                    "所属实验已终止，子订单未开始执行", "所属实验已终止，请核实原处理结果");
        }
        var scan = experiment ? experimentScan : ruleScan;
        // 一轮只扫描开始时已有的订单，即使持续有新订单，也会回头重试先前没有执行槽的项目。
        if (scan.after == 0) scan.through = jdbc.queryForObject("SELECT COALESCE(MAX(id),0) FROM " + table, Long.class);
        var candidates = jdbc.query("SELECT id,project_id," + traceField + ",status,attempt_no,dispatch_json,lease_until IS NULL FROM " + table
                        + " WHERE id>? AND id<=? AND JSON_EXTRACT(dispatch_json,'$.parentExperimentTrace') IS NULL AND "
                        + "((status='QUEUED' AND (lease_until<=NOW(6) OR (lease_until IS NULL AND update_time<TIMESTAMPADD(MICROSECOND,-?,NOW(6))))) "
                        + "OR (dispatch_json IS NOT NULL AND (status='RUNNING' AND lease_until IS NULL "
                        + "OR status IN ('RUNNING','WAITING_EXTERNAL') AND lease_until<=NOW(6)))) ORDER BY id LIMIT 16",
                (rs,n) -> new Work(rs.getLong(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getInt(5),rs.getString(6),rs.getBoolean(7)),
                scan.after, scan.through, (admission.waitMillis() + 1000) * 1000);
        scan.after = candidates.size() < 16 ? 0 : candidates.get(candidates.size()-1).id();
        if (scan.after == scan.through) scan.after = 0;
        for (Work work : candidates) {
            if (!assigned.add(work.trace())) continue;
            var lane = admission.forProject(work.project());
            if (!lane.tryEnterWorker()) {
                assigned.remove(work.trace());
                continue;
            }
            try {
                workers.execute(
                        () -> {
                            try {
                                dispatch(experiment, table, work);
                            } catch (RuntimeException failure) {
                                log.warn("持久订单接管失败，trace={}", work.trace(), failure);
                            } finally {
                                lane.leave();
                                assigned.remove(work.trace());
                            }
                        });
            } catch (RejectedExecutionException full) {
                lane.leave();
                assigned.remove(work.trace());
                return;
            }
        }
    }

    private void stopBatch(String table, String predicate, String notStarted, String uncertain) {
        // 只读筛选候选行，再按主键复核并更新；空扫描不会持有在途订单的 InnoDB 写锁。
        var ids = jdbc.queryForList("SELECT id FROM " + table + " WHERE " + predicate + " ORDER BY id LIMIT 128", Long.class);
        if (ids.isEmpty()) return;
        String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        var args = new java.util.ArrayList<Object>();
        args.add(notStarted);
        args.add(uncertain);
        args.addAll(ids);
        jdbc.update("UPDATE " + table + " SET error_message=IF(status='QUEUED' AND attempt_no=0,?,?),"
                        + "status=IF(status='QUEUED' AND attempt_no=0,'FAILED_FINAL','OUTCOME_UNKNOWN'),"
                        + "lease_owner=NULL,lease_until=NULL,result_json=NULL,finish_time=NOW(6) "
                        + "WHERE id IN (" + placeholders + ") AND " + predicate, args.toArray());
    }

    private void dispatch(boolean experiment, String table, Work work) {
        if ("RUNNING".equals(work.status()) && work.missingLease()) {
            failBeforeStart(table, work, "运行中的原订单缺少租约，请核实原处理结果");
            return;
        }
        ExecutionDispatch saved;
        try {
            saved = JSON.parseObject(work.dispatchJson(), ExecutionDispatch.class);
            if (saved == null || !saved.hasRecoveryIdentity()) throw new IllegalArgumentException();
            com.hengshucredit.rule.server.openapi.OpenApiContract.IdempotencyConfig.requireRecoveryMode(saved.externalRecoveryMode());
        } catch (RuntimeException invalid) {
            failBeforeStart(table, work, "原订单缺少有效执行凭据或接单上下文损坏");
            return;
        }
        var auth = authService.queuedContext(work.project(), saved);
        if (auth == null) {
            failBeforeStart(table, work, "原项目或执行凭据已停用，订单已终止");
            return;
        }
        if (auth.isInstitutionAccess()) auth = auth.withExecutionProject(work.project());
        try (var permit = permit(auth);
             var deadline = RequestDeadlineContext.limit(auth.getAccessPolicy().getRequestTimeoutMs())) {
            if (experiment) recoverExperiment(work, saved, auth);
            else recoverRule(work, saved, auth);
        } catch (ProjectExecutionGuard.Rejected busy) {
            // 已过期的 RUNNING 租约不能因为项目限流被延长，否则旧 worker 会重新获得写入权。
            if ("QUEUED".equals(work.status()))
                jdbc.update("UPDATE " + table + " SET lease_until=DATE_ADD(NOW(6),INTERVAL 2 SECOND) "
                                + "WHERE id=? AND attempt_no=? AND status='QUEUED' AND lease_owner IS NULL "
                                + "AND (lease_until IS NULL OR lease_until<=NOW(6))", work.id(), work.attempt());
        }
    }

    private void failBeforeStart(String table, Work work, String detail) {
        jdbc.update("UPDATE " + table + " SET status=IF(status='QUEUED' AND attempt_no=0,'FAILED_FINAL','OUTCOME_UNKNOWN'),"
                + "error_message=?,lease_owner=NULL,lease_until=NULL,result_json=NULL,finish_time=NOW(6) "
                + "WHERE id=? AND attempt_no=? AND status=? AND (lease_until IS NULL OR lease_until<NOW(6))",detail,work.id(),work.attempt(),work.status());
    }

    private void recoverExperiment(Work work, ExecutionDispatch saved, ProjectAuthContext auth) {
        var state = experiments.byTrace(work.trace());
        if (billingExecution!=null && !billingExecution.permittedExperiment(work.trace())) {
            failBeforeStart("rule_experiment_execution_state",work,"原实验授权已收回");
            return;
        }
        if (state == null || state.request() == null) {
            failBeforeStart("rule_experiment_execution_state", work, "缺少可恢复的原始实验请求");
            return;
        }
        if ("WAITING_EXTERNAL".equals(work.status())) {
            RuleExperimentExecuteResult original;
            try {
                original = RuleExperimentExecutionStateService.readResult(state.resultJson());
            } catch (RuntimeException invalidResult) {
                failBeforeStart("rule_experiment_execution_state", work, "原实验结果快照损坏，请核实原处理结果");
                return;
            }
            if (!experiments.canPollOriginal(work.trace(), original)) {
                failBeforeStart("rule_experiment_execution_state", work, "原外数回执缺失或状态不明，请核实原处理结果");
                return;
            }
        }
        var claim = experiments.claimAccepted(work.id(),work.attempt(),work.trace());
        if (claim == null) return;
        claim.setExternalRecoveryMode(work.attempt()>0 ? "ORIGINAL_ONLY" : saved.externalRecoveryMode());
        executeExperiment(claim,auth,state.experimentCode(),state.request());
    }

    private void recoverRule(Work work, ExecutionDispatch saved, ProjectAuthContext auth) {
        var state = states.findByRootTraceId(work.trace());
        if (state == null || state.attemptNo()!=work.attempt() || !work.status().equals(state.status())) return;
        if (billingExecution!=null && !billingExecution.permitted(state)) {
            failBeforeStart("rule_execution_state",work,"原规则授权已收回");
            return;
        }
        if ("WAITING_EXTERNAL".equals(work.status()) && !states.canPollOriginal(work.trace(), null)) {
            failBeforeStart("rule_execution_state", work, "原外数回执缺失或状态不明，请核实原处理结果");
            return;
        }
        if (state.currentRevisionId() == null && (state.artifactDigest() == null || state.artifactDigest().isBlank())) {
            failBeforeStart("rule_execution_state", work, "接单记录缺少已发布修订和制品摘要，无法确认原规则");
            return;
        }
        var query = new LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getDefinitionId,state.definitionId()).eq(state.currentRevisionId()!=null,RulePublished::getRevisionId,state.currentRevisionId())
                .eq(state.artifactDigest()!=null,RulePublished::getArtifactDigest,state.artifactDigest())
                .eq(RulePublished::getStatus,1).last("LIMIT 1");
        if (auth.isInstitutionAccess()) RulePublishedMapper.restrictToExecutionProject(query, state.projectId());
        var published = publishedRules.selectOne(query);
        if (published == null || !java.util.Objects.equals(published.getArtifactDigest(), state.artifactDigest())) {
            failBeforeStart("rule_execution_state",work,"接单时的已发布修订当前不可用");
            return;
        }
        if (saved.openContract()) {
            try {
                var contract = contracts.resolve(auth.getAuthId(), auth.getAuthCode(), state.ruleCode());
                if (!java.util.Objects.equals(contract.executionProjectId(), state.projectId()) ||
                        !java.util.Objects.equals(contract.getPublished().getDefinitionId(), state.definitionId()))
                    throw new IllegalArgumentException("开放规则授权已变更");
            } catch (IllegalArgumentException | com.hengshucredit.rule.server.openapi.OpenApiException denied) {
                failBeforeStart("rule_execution_state", work, "原开放规则授权已失效，请核对后恢复");
                return;
            }
        }
        Map<String,Object> params;
        try {
            params = orders.requestParams(state);
            if (params == null || !orders.sameRequest(state, params)) throw new IllegalArgumentException();
        } catch (RuntimeException invalidRequest) {
            failBeforeStart("rule_execution_state", work, "原始规则请求缺失、损坏或摘要不匹配，无法恢复");
            return;
        }
        var claim = orders.resumeAccepted(state,published,params);
        if (!claim.isClaimed()) return;
        try {
            boolean trace = saved.traceEnabled();
            claim.setExternalRecoveryMode(work.attempt()>0 ? "ORIGINAL_ONLY" : saved.externalRecoveryMode());
            RuleResult result = orders.withDecision(claim, () -> rules.executePublished(published,params,work.project(),
                    saved.clientAppName(), auth, trace, saved.recordTrace() == null ? trace : saved.recordTrace()));
            orders.complete(claim,result,null);
        } catch (RuntimeException failure) {
            orders.release(claim,failure.getMessage());
            throw failure;
        } finally {
            orders.clear(claim);
        }
    }

    @Scheduled(fixedDelay = 5000, initialDelay = 30000)
    public void purgeCompleted() {
        states.purgeCompleted(false);
        states.purgeCompleted(true);
    }

    @PreDestroy public void close() { recovery.shutdownNow(); workers.shutdownNow(); }
}
