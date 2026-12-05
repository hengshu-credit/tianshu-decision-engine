package com.hengshucredit.rule.server.governance;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.model.ModelFileFormat;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.service.python.PythonRuntimeClient;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** MySQL 记录审核决定和领取代号；网络预热在事务外执行，最终生效重新校验审批。 */
@Service
public class PythonModelRollouts {
    @Resource private JdbcTemplate jdbc;
    @Resource private ConsoleProjectAccess projects;
    @Resource private PythonRuntimeClient runtime;
    @Resource private com.hengshucredit.rule.server.service.python.PythonResidencyService residency;
    @Resource @Lazy private GovernanceApprovalService approvals;
    private final AtomicBoolean running = new AtomicBoolean();
    private final java.util.concurrent.ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "python-model-rollout");
        thread.setDaemon(true);
        return thread;
    });
    private static final ThreadLocal<Decision> COMMITTING = new ThreadLocal<>();

    record Decision(long requestId, long modelId, long userId, String reviewer, String comment,
                    String snapshotDigest, String executionDigest, String dependencyDigest, Long baseVersionId, String state) {
        boolean matches(GovernanceApprovalRequest request) {
            return requestId == request.getId() && modelId == request.getResourceId() && "PENDING".equals(request.getStatus())
                    && snapshotDigest.equals(request.getSnapshotDigest()) && request.getSubmittedSnapshotJson() != null
                    && snapshotDigest.equals(Sha256Digests.text(request.getSubmittedSnapshotJson()))
                    && Objects.equals(dependencyDigest, request.getDependencyDigest()) && Objects.equals(baseVersionId, request.getBaseVersionId());
        }
    }

    static boolean candidate(GovernanceApprovalRequest request, ResourceSnapshot snapshot) {
        return "MODEL".equals(request.getResourceType()) && !List.of("DELETE", "DISABLE").contains(request.getAction())
                && ModelFileFormat.PYTHON.equals(JSON.parseObject(snapshot.snapshotJson()).getString("modelFormat"));
    }

    boolean enqueue(GovernanceApprovalRequest request, String actor, String comment, ResourceSnapshot snapshot) {
        var scope = projects.current();
        if (scope == null || scope.userId() == null) throw new IllegalArgumentException("批准 Python 模型需要已登录的审核账户");
        RuleModel model = JSON.parseObject(snapshot.snapshotJson(), RuleModel.class);
        model.setId(request.getResourceId());
        runtime.verifyBinding(model);
        String digest = JSON.parseObject(model.getModelConfig()).getString("executionDigest");
        int inserted = jdbc.update("""
                INSERT INTO rule_python_model_rollout
                (request_id,model_id,reviewer_user_id,reviewer_name,review_comment,snapshot_digest,execution_digest,dependency_digest,base_version_id,state)
                SELECT ?,?,?,?,?,?,?,?,?,'QUEUED' FROM DUAL WHERE NOT EXISTS
                (SELECT 1 FROM rule_python_model_rollout WHERE request_id=?)
                """, request.getId(), model.getId(), scope.userId(), actor, comment, request.getSnapshotDigest(), digest,
                request.getDependencyDigest(), request.getBaseVersionId(), request.getId());
        if (inserted != 0) return true;
        Decision original = decision(request.getId());
        if (!original.matches(request) || !original.executionDigest.equals(digest) || "INVALID".equals(original.state))
            throw new IllegalStateException("Python 发布审批决定已失效，请刷新申请");
        if (original.userId != scope.userId()) return false;
        return jdbc.update("""
                UPDATE rule_python_model_rollout SET state='QUEUED',claim_token=NULL,lease_until=NULL,error_message=NULL
                WHERE request_id=? AND state='FAILED'
                """, request.getId()) == 1;
    }

    private Decision decision(long id) {
        return jdbc.queryForObject("""
                SELECT request_id,model_id,reviewer_user_id,reviewer_name,review_comment,snapshot_digest,execution_digest,dependency_digest,base_version_id,state
                FROM rule_python_model_rollout WHERE request_id=?
                """, (rs,row) -> new Decision(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4), rs.getString(5),
                rs.getString(6), rs.getString(7), rs.getString(8), rs.getObject(9, Long.class),rs.getString(10)), id);
    }

    public Map<String,Object> status(long requestId, long modelId) {
        List<Map<String,Object>> rows = jdbc.queryForList("""
                SELECT state,error_message AS errorMessage,execution_digest AS executionDigest,decided_at AS decidedAt,updated_at AS updatedAt
                FROM rule_python_model_rollout WHERE request_id=? AND model_id=?
                """, requestId, modelId);
        return rows.isEmpty() ? Map.of("state", "NOT_STARTED") : rows.get(0);
    }

    void invalidate(long requestId) {
        jdbc.update("""
                UPDATE rule_python_model_rollout SET state='INVALID',claim_token=NULL,lease_until=NULL
                WHERE request_id=? AND state NOT IN ('COMPLETED','INVALID')
                """, requestId);
    }

    @Scheduled(fixedDelayString = "${rule-engine.python-runtime.rollout-poll-ms:3000}", initialDelay = 3000)
    public void poll() {
        if (!running.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try { runOne(); }
            catch (RuntimeException error) { org.slf4j.LoggerFactory.getLogger(getClass()).warn("Python 模型发布调度暂不可用", error); }
            finally { running.set(false); }
        });
    }

    void runOne() {
        List<Long> pending = jdbc.queryForList("""
                SELECT request_id FROM rule_python_model_rollout WHERE state='QUEUED'
                OR (state IN ('PREPARING','READY') AND lease_until<CURRENT_TIMESTAMP(3))
                ORDER BY decided_at,request_id LIMIT 1
                """, Long.class);
        if (pending.isEmpty()) return;
        long id = pending.get(0);
        String token = UUID.randomUUID().toString();
        if (jdbc.update("""
                UPDATE rule_python_model_rollout SET state='PREPARING',claim_token=?,lease_until=TIMESTAMPADD(MINUTE,10,CURRENT_TIMESTAMP(3))
                WHERE request_id=? AND (state='QUEUED' OR (state IN ('PREPARING','READY') AND lease_until<CURRENT_TIMESTAMP(3)))
                """, token, id) == 0) return;
        try {
            Decision original = decision(id);
            projects.withRecordedReviewer(original.userId, () -> {
                GovernanceApprovalRequest request = approvals.requireRequest(id);
                if (!original.matches(request)) { invalidate(id); return null; }
                projects.requirePermission("model:approve", request.getProjectId());
                projects.requirePermission("approval:approve", request.getProjectId());
                RuleModel model = JSON.parseObject(request.getSubmittedSnapshotJson(), RuleModel.class);
                model.setId(request.getResourceId());
                runtime.verifyReady(model);
                if (jdbc.update("""
                        UPDATE rule_python_model_rollout SET state='READY',lease_until=TIMESTAMPADD(SECOND,30,CURRENT_TIMESTAMP(3))
                        WHERE request_id=? AND state='PREPARING' AND claim_token=?
                        """, id, token) == 1) {
                    approvals.finishPythonRollout(id, token);
                    if (residency != null) residency.poll();
                }
                return null;
            });
        } catch (RuntimeException error) {
            String message = Objects.toString(error.getMessage(), "Python 发布候选未就绪");
            String state = error instanceof com.hengshucredit.rule.server.security.ConsoleAccessDeniedException ? "INVALID" : "FAILED";
            jdbc.update("""
                    UPDATE rule_python_model_rollout SET state=?,error_message=?,lease_until=NULL
                    WHERE request_id=? AND claim_token=? AND state IN ('PREPARING','READY')
                    """, state,message.substring(0, Math.min(message.length(), 512)), id, token);
        }
    }

    Decision lockReady(GovernanceApprovalRequest request, String token) {
        var row = jdbc.queryForList("""
                SELECT request_id FROM rule_python_model_rollout WHERE request_id=? AND state='READY' AND claim_token=?
                AND lease_until>CURRENT_TIMESTAMP(3) FOR UPDATE
                """, Long.class, request.getId(), token);
        if (row.isEmpty()) throw new IllegalStateException("Python 发布候选就绪证明已过期");
        Decision original = decision(request.getId());
        if (!original.matches(request)) throw new IllegalStateException("Python 发布审批快照已变化");
        return original;
    }

    <T> T complete(Decision original, Supplier<T> callback) {
        return projects.withRecordedReviewer(original.userId, () -> {
            COMMITTING.set(original);
            try { return callback.get(); }
            finally { COMMITTING.remove(); }
        });
    }

    void finished(long requestId, boolean applied) {
        int count = jdbc.update("""
                UPDATE rule_python_model_rollout SET state=?,lease_until=NULL
                WHERE request_id=? AND state='READY' AND lease_until>CURRENT_TIMESTAMP(3)
                """, applied ? "COMPLETED" : "INVALID", requestId);
        if (count != 1) throw new IllegalStateException("候选就绪证据已过期，请重试预热");
    }

    public static void requireReadyDecision(RuleModel model) {
        Decision original = COMMITTING.get();
        if (original == null || !Objects.equals(model.getId(), original.modelId)
                || !original.executionDigest.equals(JSON.parseObject(model.getModelConfig()).getString("executionDigest")))
            throw new IllegalStateException("Python 模型版本需经审批并取得有效的候选预热证明方可生效");
    }

    @PreDestroy void close() { worker.shutdownNow(); }
}
