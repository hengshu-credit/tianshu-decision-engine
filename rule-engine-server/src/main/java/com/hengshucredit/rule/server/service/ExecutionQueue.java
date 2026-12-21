package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.trace.ServiceTrace;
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

/** 按已持久化的订单调度规则和实验任务。HTTP调用方与恢复线程共用同一个执行租约。 */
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

    /**
     * 登记本次执行占用的队列容量。
     *
     * @return 本次操作是否成功
     */
    public boolean enter() {
        int remaining = RequestDeadlineContext.remainingMillis();
        return remaining > 0 && admission.enter(RequestDeadlineContext.currentNanoTime(), remaining);
    }

    /** 释放本次执行占用的容量。 */
    public void leave() { admission.leave(); }

    /**
     * 登记本次执行占用的队列容量。
     *
     * @param auth 已核验的调用身份、项目范围和凭据归属
     * @return 本次操作是否成功
     */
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

    /**
     * 释放本次执行占用的容量。
     *
     * @param auth 已核验的调用身份、项目范围和凭据归属
     */
    public void leave(ProjectAuthContext auth) {
        if (admission == null
                || auth == null
                || admission.forProject(auth.getExecutionProjectId()) == admission) leave();
        else admission.forProject(auth.getExecutionProjectId()).leave();
    }

    /**
     * 超级身份代为续跑机构订单时，文件目录和执行权限继续使用接单凭据。
     *
     * @param caller 调用方身份
     * @param projectId 业务所属项目的主键
     * @param dispatchJson 分发的JSON文本
     * @return 当前请求的访问身份及授权项目
     */
    public ProjectAuthContext resumeIdentity(ProjectAuthContext caller, Long projectId, String dispatchJson) {
        if (caller.isInstitutionAccess()) return caller.withExecutionProject(projectId);
        if (!caller.isGlobalAccess() || dispatchJson == null) return caller;
        var saved = JSON.parseObject(dispatchJson, ExecutionDispatch.class);
        if (saved == null || saved.authId() == null || saved.authId() <= 0) return caller;
        var original = authService.queuedContext(projectId, saved);
        return original != null && original.isInstitutionAccess() ? original.withExecutionProject(projectId) : original;
    }

    /**
     * 申请调度需要的并发许可。调用入口见 {@code dispatch}。
     *
     * @param auth 已核验的调用身份、项目范围和凭据归属
     * @return 访问许可
     */
    public ProjectExecutionGuard.Permit permit(ProjectAuthContext auth) {
        return projectGuard.acquire(auth.getAuthId(), auth.getAccessPolicy());
    }

    /**
     * 将当前无法执行的订单推迟到后续调度。
     *
     * @param <T> 调用方约定的返回值类型
     * @param experiment 是否当前分流实验
     * @param traceId 执行追踪号
     * @return 封装业务结果和状态的接口响应
     */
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

    /**
     * 汇总尚待处理的订单。调用入口见 {@code defer}。
     *
     * @param <T> 调用方约定的返回值类型
     * @param traceId 执行追踪号
     * @return 封装业务结果和状态的接口响应
     */
    public static <T> ApiResponse<T> pending(String traceId) {
        var response = ApiResponse.<T>fail(PlatformCode.RESULT_PENDING, "订单已接收，可按追踪号查询执行结果");
        response.setTraceId(traceId);
        return response;
    }

    /**
     * 调度持久化的分流实验请求。调用入口见 {@code recoverExperiment}。
     *
     * @param claim 领取
     * @param auth 已核验的调用身份、项目范围和凭据归属
     * @param code 业务编码
     * @param request 分流实验的业务输入和调用选项
     * @return 分组结果及组内规则的执行信息，无可用值时返回 null
     */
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

    /** 领取尚未完成且允许恢复的订单。由调度器按配置周期触发。 */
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

    /**
     * 封装订单调度使用的待执行任务。
     *
     * @param id 目标记录主键
     * @param project 当前项目记录
     * @param trace 当前追踪信息
     * @param status 状态值
     * @param attempt 尝试
     * @param dispatchJson 分发的JSON文本
     * @param missingLease 是否缺失租约
     */
    private record Work(long id, long project, String trace, String status, int attempt, String dispatchJson, boolean missingLease) {}
    /** 记录读取文件时已经处理到的偏移位置。 */
    private static final class ScanPosition {
        long after;
        long through;
    }
    private final ScanPosition ruleScan = new ScanPosition();
    private final ScanPosition experimentScan = new ScanPosition();

    /**
     * 按订单类型恢复单次执行。调用入口见 {@code recover}。
     *
     * @param experiment 是否当前分流实验
     */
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
                            try (var trace = ServiceTrace.order(ExecutionDispatch.originalRequest(work.dispatchJson()), work.trace())) {
                                ServiceTrace.lifecycle("DISPATCH", work.trace(), work.project(), work.attempt(), work.status());
                                dispatch(experiment, table, work);
                            } catch (RuntimeException failure) {
                                try (var trace = ServiceTrace.order(ExecutionDispatch.originalRequest(work.dispatchJson()), work.trace())) {
                                    ServiceTrace.lifecycle("DISPATCH", work.trace(), work.project(), work.attempt(), "ERROR");
                                    ServiceTrace.error(failure);
                                }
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

    /**
     * 停止继续处理当前批次。供 {@code recoverOne} 使用。
     *
     * @param table 目标表
     * @param predicate 判断条件
     * @param notStarted 尚未开始的任务
     * @param uncertain 结果还未确认的调用
     */
    private void stopBatch(String table, String predicate, String notStarted, String uncertain) {
        // 只读筛选候选行，再按主键复核并更新；空扫描不会持有在途订单的 InnoDB 写锁。
        var ids = jdbc.queryForList("SELECT id FROM " + table + " WHERE " + predicate + " ORDER BY id LIMIT 128", Long.class);
        if (ids.isEmpty()) return;
        String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        var args = new java.util.ArrayList<Object>();
        args.add(notStarted);
        args.add(uncertain);
        args.addAll(ids);
        int changed = jdbc.update("UPDATE " + table + " SET error_message=IF(status='QUEUED' AND attempt_no=0,?,?),"
                        + "status=IF(status='QUEUED' AND attempt_no=0,'FAILED_FINAL','OUTCOME_UNKNOWN'),"
                        + "lease_owner=NULL,lease_until=NULL,result_json=NULL,finish_time=NOW(6) "
                        + "WHERE id IN (" + placeholders + ") AND " + predicate, args.toArray());
        if (changed > 0 && ServiceTrace.enabled()) {
            String trace = "rule_execution_state".equals(table) ? "root_trace_id" : "experiment_trace_id";
            try {
                jdbc.query("SELECT project_id," + trace + ",status,attempt_no,dispatch_json FROM " + table
                                + " WHERE id IN (" + placeholders + ") AND status IN ('FAILED_FINAL','OUTCOME_UNKNOWN')"
                                + " AND finish_time IS NOT NULL AND error_message IN (?,?)", rs -> {
                            try (var scope = ServiceTrace.order(ExecutionDispatch.originalRequest(rs.getString(5)), rs.getString(2))) {
                                ServiceTrace.lifecycle("ORDER_STOPPED", rs.getString(2), rs.getLong(1), rs.getInt(4), rs.getString(3));
                            }
                        }, java.util.stream.Stream.concat(ids.stream(), java.util.stream.Stream.of(notStarted, uncertain)).toArray());
            } catch (org.springframework.dao.DataAccessException unavailable) { ServiceTrace.error(unavailable); }
        }
    }

    /**
     * 分派已取得执行权的任务。供 {@code recoverOne} 使用。
     *
     * @param experiment 是否当前分流实验
     * @param table 目标表
     * @param work 任务
     */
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

    /**
     * 执行线程尚未启动时登记派发失败。供 {@code dispatch} 使用。
     *
     * @param table 目标表
     * @param work 任务
     * @param detail 详情
     */
    private void failBeforeStart(String table, Work work, String detail) {
        int changed = jdbc.update("UPDATE " + table + " SET status=IF(status='QUEUED' AND attempt_no=0,'FAILED_FINAL','OUTCOME_UNKNOWN'),"
                + "error_message=?,lease_owner=NULL,lease_until=NULL,result_json=NULL,finish_time=NOW(6) "
                + "WHERE id=? AND attempt_no=? AND status=? AND (lease_until IS NULL OR lease_until<NOW(6))",detail,work.id(),work.attempt(),work.status());
        if (changed == 1) ServiceTrace.lifecycle("DISPATCH_REJECTED", work.trace(), work.project(), work.attempt(),
                "QUEUED".equals(work.status()) && work.attempt() == 0 ? "FAILED_FINAL" : "OUTCOME_UNKNOWN");
    }

    /**
     * 恢复实验分组及关联执行。供 {@code dispatch} 使用。
     *
     * @param work 任务
     * @param saved 已保存的记录
     * @param auth 已核验的调用身份、项目范围和凭据归属
     */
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

    /**
     * 恢复规则订单并衔接已有检查点。供 {@code dispatch} 使用。
     *
     * @param work 任务
     * @param saved 已保存的记录
     * @param auth 已核验的调用身份、项目范围和凭据归属
     */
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
        RulePublishedMapper.restrictToExecutionProject(query, state.projectId());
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

    /** 清理已结束且超过保留范围的订单。 */
    @Scheduled(fixedDelay = 5000, initialDelay = 30000)
    public void purgeCompleted() {
        states.purgeCompleted(false);
        states.purgeCompleted(true);
    }

    /** 关闭订单调度，释放运行期间持有的资源。 */
    @PreDestroy public void close() { recovery.shutdownNow(); workers.shutdownNow(); }
}
