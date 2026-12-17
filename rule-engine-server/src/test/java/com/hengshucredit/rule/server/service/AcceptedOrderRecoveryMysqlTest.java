package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.dto.RuleExperimentExecuteResult;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.auth.ProjectExecutionGuard;
import com.hengshucredit.rule.server.config.ExecutionAdmission;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import org.junit.Assume;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

/** 两条独立连接竞争同一个接单记录，使用生产 schema、数据库时钟及实际租约 SQL。 */
public class AcceptedOrderRecoveryMysqlTest {
    @Test(timeout = 1800000)
    public void isolatesFaultedOrdersAndFencesBothKindsOfWorker() throws Exception {
        Assume.assumeTrue(Boolean.getBoolean("acceptedOrderRecovery.integration"));
        ExampleDataImportIntegrationTest.withIsolatedEngine((app, db) -> {
            app.getBean(ExecutionQueue.class).close();
            var rules = app.getBean(RuleExecutionStateService.class);
            var experiments = app.getBean(RuleExperimentExecutionStateService.class);
            var admission = app.getBean(ExecutionAdmission.class);
            ReflectionTestUtils.invokeMethod(admission, "configureCallbacks", "71", 1);
            var lifetime = new ExecutionOrderLifetime(300);
            setField(rules, "lifetime", lifetime);
            setField(experiments, "lifetime", lifetime);
            var heartbeat = new ExecutionLeaseHeartbeat();
            setField(heartbeat, "jdbc", db);
            setField(heartbeat, "lifetime", lifetime);
            var queue = new ExecutionQueue();
            setField(queue, "jdbc", db);
            setField(queue, "admission", admission);
            setField(queue, "lifetime", lifetime);
            setField(queue, "experiments", experiments);
            setField(queue, "states", rules);
            var orders = app.getBean(RuleIdempotencyService.class);
            setField(queue, "orders", orders);
            setField(queue, "publishedRules", app.getBean(RulePublishedMapper.class));
            setField(queue, "projectGuard", new ProjectExecutionGuard(32, System::nanoTime));
            setField(queue, "authService", new ProjectAuthService(null) {
                @Override ProjectAuthContext queuedContext(long projectId, ExecutionDispatch options) {
                    return ProjectAuthContext.direct(projectId, "test", options.authId(), "test", "BASIC");
                }
            });
            try {
                verifyDeadline(db, queue, heartbeat, rules, experiments);
                verifyCompetingClaims(db, rules);
                verifyOtherProjectProgress(db, queue, admission, orders);
            } finally { queue.close(); }
        });
    }

    private static void verifyDeadline(JdbcTemplate db, ExecutionQueue queue, ExecutionLeaseHeartbeat heartbeat,
                                       RuleExecutionStateService rules, RuleExperimentExecutionStateService experiments) {
        rule(db, "hung", 1, "RUNNING", 1);
        rule(db, "queued", 1, "QUEUED", 0);
        rule(db, "waiting", 1, "WAITING_EXTERNAL", 2);
        experiment(db, "parent", "QUEUED", 0);
        long parent = db.queryForObject("SELECT id FROM rule_experiment_execution_state WHERE experiment_trace_id='parent'", Long.class);
        var experimentClaim = experiments.claimAccepted(parent, 0, "parent");
        assertNotNull(experimentClaim);
        db.update("UPDATE rule_experiment_execution_state SET create_time=NOW(6)-INTERVAL 301 SECOND,lease_until=NOW(6)+INTERVAL 20 SECOND");
        db.update("UPDATE rule_execution_state SET create_time=NOW(6)-INTERVAL 301 SECOND");
        db.update("UPDATE rule_execution_state SET lease_owner='stale',lease_until=NOW(6)+INTERVAL 20 SECOND WHERE root_trace_id='hung'");
        rule(db, "child", 1, "RUNNING", 1);
        db.update("UPDATE rule_execution_state SET dispatch_json=JSON_OBJECT('parentExperimentTrace','parent'),"
                + "lease_owner='child-owner',lease_until=NOW(6)+INTERVAL 1 MINUTE WHERE root_trace_id='child'");
        var child = rules.findByRootTraceId("child");
        assertTrue(rules.sameCaller(ProjectAuthContext.direct(1L,"P",1L,"owner","BASIC"), child));
        assertFalse(rules.sameCaller(ProjectAuthContext.direct(1L,"P",2L,"sibling","BASIC"), child));
        long id = rules.findByRootTraceId("hung").id();
        var before = rules.findByRootTraceId("hung").leaseUntil();
        var step = new VariableResolutionInvocationCache.SourceStep("order-api", "EXTERNAL_API", null, null, null, "UNKNOWN",
                null, Map.of(), Map.of(), Map.of());
        var registered = new CountDownLatch(1);
        var stuck = Executors.newSingleThreadExecutor();
        try {
            var interrupted = stuck.submit(() -> {
                try (var lease = heartbeat.track(false, id, "stale", 120)) {
                    registered.countDown();
                    new CountDownLatch(1).await();
                    return false;
                } catch (InterruptedException stopped) { return true; }
            });
            assertTrue(registered.await(5,TimeUnit.SECONDS));
            heartbeat.renew();
            assertTrue(interrupted.get(5,TimeUnit.SECONDS));
        } catch (Exception failure) { throw new AssertionError(failure); }
        finally { stuck.shutdownNow(); }
        assertEquals(before, rules.findByRootTraceId("hung").leaseUntil());
        assertThrows(IllegalStateException.class, () -> rules.persistLeasedStep(id, "stale", "hung", step, 1L, "a"));
        assertThrows(IllegalStateException.class, () -> rules.finish(id, "stale", "SUCCEEDED", "{}", "{}", null));
        var result = new RuleExperimentExecuteResult();
        result.setSuccess(true);
        assertThrows(IllegalStateException.class, () -> experiments.complete(experimentClaim, result));
        queue.recoverOne(true);
        queue.recoverOne(false);
        assertEquals("FAILED_FINAL", rules.findByRootTraceId("queued").status());
        for (String trace : List.of("hung","waiting","child")) {
            var state = rules.findByRootTraceId(trace);
            assertEquals(trace, "OUTCOME_UNKNOWN", state.status());
            assertNull(state.leaseOwner());
            assertNull(state.resultJson());
            assertFalse(rules.claim(state.id(), "late", 120));
        }
        assertEquals("OUTCOME_UNKNOWN", experiments.byTrace("parent").status());
        assertNull(experiments.claimAccepted(parent, 1, "parent"));
        assertThrows(IllegalStateException.class, () -> experiments.complete(experimentClaim, result));
        assertThrows(IllegalStateException.class, () -> rules.checkpoint(id, "stale", "RUNNING", "{}", 1L, "a", null));
        assertEquals(Integer.valueOf(0), db.queryForObject("SELECT COUNT(*) FROM rule_execution_checkpoint WHERE root_trace_id='hung'", Integer.class));
    }

    private static void verifyCompetingClaims(JdbcTemplate db, RuleExecutionStateService rules) {
        rule(db, "takeover", 1, "RUNNING", 1);
        db.update("UPDATE rule_execution_state SET lease_owner='old',lease_until=NOW(6)-INTERVAL 1 SECOND WHERE root_trace_id='takeover'");
        long id = rules.findByRootTraceId("takeover").id();
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var claims = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
            for (String owner : List.of("worker1", "worker2"))
                claims.add(pool.submit(() -> {
                    start.await();
                    return rules.claimAttempt(id, owner, 120, 86400, 1L, "a", 1, true);
                }));
            start.countDown();
            assertNotEquals(claims.get(0).get(10,TimeUnit.SECONDS), claims.get(1).get(10,TimeUnit.SECONDS));
        } catch (Exception failure) { throw new AssertionError(failure); }
        finally { pool.shutdownNow(); }
        var claimed = rules.findByRootTraceId("takeover");
        assertEquals(2, claimed.attemptNo());
        assertThrows(IllegalStateException.class, () -> rules.finish(id, "old", "FAILED_RETRYABLE", "{}", null, "late"));
        var step = new VariableResolutionInvocationCache.SourceStep("api", "EXTERNAL_API", null,null,null,"SUCCESS",
                null,Map.of("ok", true),Map.of(),Map.of());
        rules.persistLeasedStep(id, claimed.leaseOwner(), "takeover", step, 1L, "a");
        rules.finish(id, claimed.leaseOwner(), "SUCCEEDED", "{}", "{\"ok\":true}", null);
        assertThrows(IllegalStateException.class, () -> rules.persistLeasedStep(id, "old", "takeover", step, 1L, "a"));
        assertEquals("SUCCEEDED", rules.findByRootTraceId("takeover").status());
    }

    private static void verifyOtherProjectProgress(JdbcTemplate db, ExecutionQueue queue, ExecutionAdmission admission,
                                                  RuleIdempotencyService orders) {
        var blocked = admission.forProject(71L);
        assertTrue(blocked.tryEnterWorker());
        try {
            for (int n=0; n<16; n++) rule(db,"busy"+n,71,"QUEUED",0);
            rule(db,"broken-dispatch",1,"QUEUED",0);
            db.update("UPDATE rule_execution_state SET dispatch_json=JSON_ARRAY('bad') WHERE root_trace_id='broken-dispatch'");
            rule(db,"unpublished",1,"QUEUED",0);
            db.update("INSERT INTO rule_project(id,project_code,project_name) VALUES(1,'linked','已关联'),(2,'removed','已撤销')");
            db.update("INSERT INTO rule_definition(id,project_id,scope,rule_code,rule_name,model_type) VALUES (81,0,'GLOBAL','recover','接管验收','SCRIPT')");
            db.update("INSERT INTO rule_definition_ref(definition_id,project_id) VALUES(81,1),(81,2)");
            db.update("INSERT INTO rule_published(rule_code,definition_id,version,model_type,compiled_script,revision_id,artifact_digest)"
                    + " VALUES ('recover',81,1,'SCRIPT','return 1;',1,'a')");
            rule(db,"revoked",2,"QUEUED",0);
            db.update("UPDATE rule_execution_state SET definition_id=81, checkpoint_json=JSON_OBJECT('requestParams',JSON_OBJECT()) WHERE root_trace_id='revoked'");
            db.update("DELETE FROM rule_definition_ref WHERE definition_id=81 AND project_id=2");
            rule(db,"bad-params",1,"QUEUED",0);
            rule(db,"recoverable",1,"RUNNING",1);
            rule(db,"engine-crashed",1,"QUEUED",0);
            db.update("UPDATE rule_execution_state SET definition_id=81 WHERE root_trace_id IN ('bad-params','recoverable','engine-crashed')");
            db.update("UPDATE rule_execution_state SET checkpoint_json=JSON_OBJECT('requestParams',JSON_OBJECT()) WHERE root_trace_id='engine-crashed'");
            db.update("UPDATE rule_execution_state SET lease_owner='old', checkpoint_json=JSON_OBJECT('requestParams',JSON_OBJECT()),"
                    + "dispatch_json=JSON_OBJECT('authId',1,'externalRecoveryMode','CACHE_THEN_CALL') WHERE root_trace_id='recoverable'");
            var modes = new java.util.concurrent.ConcurrentLinkedQueue<String>();
            setField(queue, "rules", new RuleExecuteService() {
                @Override public RuleResult executePublished(RulePublished publication, Map<String,Object> params, Long project,
                        String app, ProjectAuthContext auth, boolean collectTrace, boolean recordTrace) {
                    if ("engine-crashed".equals(orders.current().getRootTraceId())) throw new IllegalStateException("injected engine fault");
                    modes.add(orders.current().getExternalRecoveryMode());
                    var result = new RuleResult();
                    result.setSuccess(true);
                    result.setResult(1);
                    result.setTraceId(orders.current().getRootTraceId());
                    return result;
                }
            });
            experiment(db, "bad-request", "QUEUED", 0);
            db.update("UPDATE rule_experiment_execution_state SET request_json='{' WHERE experiment_trace_id='bad-request'");
            queue.recoverOne(false);
            queue.recoverOne(false);
            queue.recoverOne(true);
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            String completed = "SELECT (SELECT COUNT(*) FROM rule_execution_state WHERE root_trace_id IN ('broken-dispatch','unpublished','bad-params','revoked') "
                    + "AND status='FAILED_FINAL' AND attempt_no=0) + (SELECT COUNT(*) FROM rule_execution_state "
                    + "WHERE root_trace_id='recoverable' AND status='SUCCEEDED' AND attempt_no=2) + (SELECT COUNT(*) FROM rule_execution_state "
                    + "WHERE root_trace_id='engine-crashed' AND status='OUTCOME_UNKNOWN' AND attempt_no=1) + (SELECT COUNT(*) FROM rule_experiment_execution_state "
                    + "WHERE experiment_trace_id='bad-request' AND status='FAILED_FINAL' AND attempt_no=0)";
            while (System.nanoTime()<until && db.queryForObject(completed, Integer.class)<7) {
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
            }
            assertEquals(Integer.valueOf(7), db.queryForObject(completed, Integer.class));
            assertEquals("FAILED_FINAL",db.queryForObject("SELECT status FROM rule_execution_state WHERE root_trace_id='revoked'",String.class));
            assertEquals(List.of("ORIGINAL_ONLY"), List.copyOf(modes));
            assertEquals(Integer.valueOf(16), db.queryForObject("SELECT COUNT(*) FROM rule_execution_state WHERE project_id=71 AND status='QUEUED'", Integer.class));
        } finally { blocked.leave(); }
    }

    private static void rule(JdbcTemplate db, String trace, long project, String status, int attempt) {
        db.update("INSERT INTO rule_execution_state (project_id,definition_id,rule_code,idempotency_key_hash,request_digest,root_trace_id,"
                + "dispatch_json,status,attempt_no,current_revision_id,current_artifact_digest,lease_until) "
                + "VALUES (?,1,'rule',SHA2(?,256),SHA2('{}',256),?,JSON_OBJECT('authId',1),?,?,1,'a',NOW(6))", project,trace,trace,status,attempt);
    }

    private static void experiment(JdbcTemplate db, String trace, String status, int attempt) {
        db.update("INSERT INTO rule_experiment_execution_state (project_id,experiment_id,experiment_code,request_key_hash,request_digest,"
                + "request_json,experiment_trace_id,config_digest,dispatch_json,status,attempt_no,lease_until) "
                + "VALUES (1,1,'experiment',SHA2(?,256),SHA2('{}',256),'{}',?,'c',JSON_OBJECT('authId',1),?,?,NOW(6))", trace,trace,status,attempt);
    }
}
