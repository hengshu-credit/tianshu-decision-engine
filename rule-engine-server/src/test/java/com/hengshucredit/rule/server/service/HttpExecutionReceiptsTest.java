package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.controller.sync.RuleSyncController;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Assume;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import static org.junit.Assert.*;

public class HttpExecutionReceiptsTest {
    @Test
    public void keyBindsLongTermCredentialEndpointAndTargetAndNeverUsesTemporaryToken() {
        var caller = ProjectAuthContext.direct(2L, "project", 7L, "cred", "API_KEY");
        String key = HttpExecutionReceipts.key("Order-42", caller, "SYNC", "R");
        assertEquals(key, HttpExecutionReceipts.key("Order-42", caller.withToken(99L, "temp", "ACTIVE"), "SYNC", "R"));
        assertNotEquals(key, HttpExecutionReceipts.key("Order-42", ProjectAuthContext.direct(2L, "project", 8L, "cred2", "API_KEY"), "SYNC", "R"));
        assertNotEquals(key, HttpExecutionReceipts.key("Order-42", caller, "OPEN", "R"));
        assertNotEquals(key, HttpExecutionReceipts.key("Order-42", caller, "SYNC", "S"));
        assertNotEquals(key, HttpExecutionReceipts.key("order-42", caller, "SYNC", "R"));
        assertNull(HttpExecutionReceipts.key(null, caller, "SYNC", "R"));
        for (var invalid : java.util.List.of("", "key with space", "A".repeat(129)))
            assertThrows(IllegalArgumentException.class, () -> HttpExecutionReceipts.key(invalid, caller, "SYNC", "R"));
    }

    @Test
    public void fileContentsAndRecoveryPolicyAreBoundToTheReceipt() {
        var body = Map.<String,Object>of("params", Map.of("file", new MockMultipartFile("file",new byte[]{1})));
        String digest = HttpExecutionReceipts.ruleDigest(body, null);
        assertEquals(digest, HttpExecutionReceipts.ruleDigest(body, null));
        assertNotEquals(digest, HttpExecutionReceipts.ruleDigest(Map.of("params", Map.of("file", new MockMultipartFile("file",new byte[]{2}))), null));
        assertNotEquals(digest, HttpExecutionReceipts.ruleDigest(body, "CACHE_THEN_CALL"));
        assertEquals(PlatformCode.REQUIRED_FIELD_MISSING,
                new RuleSyncController().submitOrder("R", body, new MockHttpServletRequest()).status());
    }

    @Test(timeout=1800000)
    public void keepsLateReceiptsAndResultsWhenTheBusinessKeyCanBeReused() throws Exception {
        Assume.assumeTrue(Boolean.getBoolean("httpReceipts.integration"));
        ExampleDataImportIntegrationTest.withIsolatedEngine((app, db) -> {
            app.getBean(ExecutionQueue.class).close();
            var receipts = app.getBean(HttpExecutionReceipts.class);
            var rules = app.getBean(RuleExecutionStateService.class);
            db.update("INSERT INTO rule_project(id,project_code,project_name) VALUES(1,'P','回执测试')");
            db.update("INSERT INTO rule_project_auth(id,project_id,auth_code,auth_name,auth_type,lookup_key,secret_ciphertext) "
                    + "VALUES(1,1,'credential','回执测试','API_KEY',SHA2('receipt',256),'test')");
            db.update("INSERT INTO rule_experiment(id,project_id,experiment_code,experiment_name,status) VALUES(2,1,'E','回执实验',1)");
            var caller = ProjectAuthContext.direct(1L,"P",1L,"credential","API_KEY");
            var dispatch = ExecutionDispatch.of(caller, "app", false, null);
            String digest = HttpExecutionReceipts.digest("input");
            // 模拟执行耗时已超过最短 60 秒业务 TTL，而执行租约仍有效。
            rules.enqueue(1L, 11L, "R", "business", digest, "original", 1L, "a", 60, "{}", dispatch);
            long id = rules.findByRootTraceId("original").id();
            assertTrue(rules.claimAttempt(id, "worker", 120, 60, 1L, "a", 0, true));
            db.update("UPDATE rule_execution_state SET expire_time=NOW(6)-INTERVAL 1 SECOND WHERE id=?", id);
            rules.finish(id, "worker", "SUCCEEDED", "{}", "{\"snapshotVersion\":2,\"success\":true,\"result\":42}", null, false, 60);
            assertEquals(60, (int)db.queryForObject("SELECT TIMESTAMPDIFF(SECOND,finish_time,expire_time) FROM rule_execution_state WHERE id=?",Integer.class,id));
            assertNull(db.queryForObject("SELECT http_receipt_until FROM rule_execution_state WHERE id=?",java.sql.Timestamp.class,id));

            // 在业务 TTL 临近届满时，用一个新的 HTTP 键绑定原成功单，随后丢失回执。
            db.update("UPDATE rule_execution_state SET expire_time=NOW(6)+INTERVAL 1 SECOND WHERE id=?", id);
            receipts.accept("late", caller, () -> new HttpExecutionReceipts.Registration<>(true, digest, id, null, null));
            db.update("UPDATE rule_execution_state SET expire_time=NOW(6)-INTERVAL 1 SECOND WHERE id=?", id);
            rules.purgeCompleted(false);
            rules.deleteExpired(1L,11L,"business");
            assertNull(rules.find(1L,11L,"business"));
            rules.enqueue(1L, 11L, "R", "business", digest, "replacement", 1L, "a", 60, "{}", dispatch);
            assertEquals("replacement", rules.find(1L,11L,"business").rootTraceId());
            var replay = assertThrows(HttpExecutionReceipts.Replay.class, () ->
                    receipts.accept("late", caller, () -> { throw new AssertionError("旧 HTTP 键触发了新执行"); }));
            assertEquals("original", replay.receipt().trace());
            assertEquals(42, rules.completedResult(rules.findByRootTraceId("original")).getResult());
            assertTrue(db.queryForObject("SELECT http_receipt_until>NOW(6)+INTERVAL 7 DAY FROM rule_execution_state WHERE id=?",Boolean.class,id));
            db.update("UPDATE rule_execution_state SET http_receipt_until=NOW(6)-INTERVAL 1 SECOND WHERE id=?", id);
            rules.purgeCompleted(false);
            assertNull(rules.findByRootTraceId("original"));
            assertEquals(0,(int)db.queryForObject("SELECT COUNT(*) FROM rule_http_execution_receipt WHERE receipt_key='late'",Integer.class));

            var experiments = app.getBean(RuleExperimentExecutionStateService.class);
            var request = new com.hengshucredit.rule.model.dto.RuleExperimentExecuteRequest();
            request.setRequestKey("experiment-business");
            var first = experiments.enqueue(1L, 2L, "E", request, "config", dispatch);
            long experimentId = first.getStateId();
            receipts.accept("experiment", caller, () -> new HttpExecutionReceipts.Registration<>(true, digest, null, experimentId, null));
            var running = experiments.claimAccepted(experimentId,0,first.getTraceId());
            db.update("UPDATE rule_experiment_execution_state SET expire_time=NOW(6)-INTERVAL 1 SECOND,http_receipt_until=NOW(6)+INTERVAL 1 SECOND WHERE id=?",experimentId);
            var result = new com.hengshucredit.rule.model.dto.RuleExperimentExecuteResult();
            result.setExperimentTraceId(first.getTraceId());
            result.setSuccess(true);
            experiments.complete(running,result);
            assertTrue(db.queryForObject("SELECT expire_time=finish_time+INTERVAL 1 DAY AND http_receipt_until>=finish_time+INTERVAL 8 DAY "
                    + "FROM rule_experiment_execution_state WHERE id=?",Boolean.class,experimentId));
            db.update("UPDATE rule_experiment_execution_state SET expire_time=NOW(6)-INTERVAL 1 SECOND WHERE id=?",experimentId);
            rules.purgeCompleted(true);
            var next = experiments.enqueue(1L, 2L, "E", request, "config", dispatch);
            assertNotEquals(first.getTraceId(),next.getTraceId());
            assertEquals("SUCCEEDED", experiments.byTrace(first.getTraceId()).status());
            db.update("UPDATE rule_experiment_execution_state SET http_receipt_until=NOW(6)-INTERVAL 1 SECOND WHERE id=?",experimentId);
            rules.purgeCompleted(true);
            assertNull(experiments.byTrace(first.getTraceId()));
            assertEquals(0,(int)db.queryForObject("SELECT COUNT(*) FROM rule_http_execution_receipt WHERE receipt_key='experiment'",Integer.class));
        });
    }

    @Test(timeout=180000)
    public void simultaneousRequestsKeepOneOrderAndReturnItsFailureAfterPublicationIsOffline() throws Exception {
        Assume.assumeTrue(Boolean.getBoolean("httpReceipts.integration"));
        ExampleDataImportIntegrationTest.withIsolatedEngine((app, db) -> {
            db.update("INSERT INTO rule_project(id,project_code,project_name,trace_scope_code) VALUES(1,'HTTP','接单验收','0001')");
            db.update("INSERT INTO rule_definition(id,project_id,project_code,rule_code,rule_name,scope,model_type,status) "
                    + "VALUES(11,1,'HTTP','R','接单规则','PROJECT','SCRIPT',1)");
            db.update("INSERT INTO rule_published(rule_code,definition_id,project_code,version,model_type,compiled_script) "
                    + "VALUES('R',11,'HTTP',1,'SCRIPT','return 42;')");
            db.update("INSERT INTO rule_project_auth(id,project_id,auth_code,auth_name,auth_type,lookup_key,secret_ciphertext) "
                    + "VALUES(12,1,'auth','接单测试','API_KEY',SHA2('test',256),'test')");
            var controller = app.getBean(RuleSyncController.class);
            var auth = ProjectAuthContext.direct(1L,"HTTP",12L,"auth","API_KEY");
            String key = UUID.randomUUID().toString();
            var body = Map.<String,Object>of("params", Map.of("id",42));
            var start = new CountDownLatch(1);
            var calls = java.util.stream.IntStream.range(0,6).mapToObj(i -> CompletableFuture.supplyAsync(() -> {
                try { if (!start.await(5,TimeUnit.SECONDS)) throw new AssertionError("测试启动超时"); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new AssertionError(error); }
                return controller.submitOrder("R", body, request(auth, key));
            })).toList();
            start.countDown();
            String trace = calls.get(0).join().getTraceId();
            assertNotNull(trace);
            for (var call : calls) assertEquals(trace, call.join().getTraceId());
            assertEquals(1, (int)db.queryForObject("SELECT COUNT(*) FROM rule_execution_state", Integer.class));
            assertEquals(1, (int)db.queryForObject("SELECT COUNT(*) FROM rule_http_execution_receipt", Integer.class));
            db.update("UPDATE rule_published SET status=0 WHERE definition_id=11");
            db.update("UPDATE rule_execution_state SET status='FAILED_FINAL',error_message='验收故障',lease_owner=NULL,lease_until=NULL WHERE root_trace_id=?", trace);
            var replay = controller.submitOrder("R", body, request(auth.withToken(5L,"new","ACTIVE"),key));
            assertFalse(replay.isSuccess());
            assertEquals(trace, replay.getTraceId());
            assertTrue(replay.getDetail(), replay.getDetail().contains("验收故障"));
            var conflict = controller.submitOrder("R", Map.of("params",Map.of("id",43)), request(auth,key));
            assertEquals(PlatformCode.IDEMPOTENCY_CONFLICT, conflict.status());
            assertEquals(trace,conflict.getTraceId());
            var other = controller.submitOrder("R", body, request(ProjectAuthContext.direct(1L,"HTTP",13L,"other","API_KEY"), key));
            assertEquals(PlatformCode.RULE_NOT_FOUND, other.status());
            assertNull(other.getTraceId());
            assertEquals(1, (int)db.queryForObject("SELECT COUNT(*) FROM rule_http_execution_receipt", Integer.class));
            verifyOpenContractAfterOffline(app, db, auth, key);
            verifyExperimentAfterOffline(app, db, auth, key);
        });
    }

    private static void verifyOpenContractAfterOffline(org.springframework.context.ApplicationContext app,
            org.springframework.jdbc.core.JdbcTemplate db, ProjectAuthContext auth, String key) {
        db.update("UPDATE rule_published SET status=1, open_api_config_json=? WHERE definition_id=11",
                "{\"enabled\":true,\"responseHeaders\":{\"X-Receipt-Policy\":\"original\"}}");
        var controller = app.getBean(com.hengshucredit.rule.server.controller.open.OpenRuleController.class);
        var headers = new org.springframework.http.HttpHeaders();
        headers.set("X-Auth-Code",auth.getAuthCode());
        headers.set(HttpExecutionReceipts.HEADER,key);
        var first = controller.execute("R",Map.of("id",42),headers,request(auth,key));
        String trace = first.getHeaders().getFirst("X-Trace-Id");
        assertEquals("original", first.getHeaders().getFirst("X-Receipt-Policy"));
        assertEquals(1, (int)db.queryForObject("SELECT COUNT(*) FROM rule_execution_state WHERE root_trace_id=?",Integer.class,trace));
        db.update("UPDATE rule_published SET status=0,open_api_config_json=NULL WHERE definition_id=11");
        var replay = controller.execute("R",Map.of("id",42),headers,request(auth,key));
        assertEquals(trace,replay.getHeaders().getFirst("X-Trace-Id"));
        assertEquals("original",replay.getHeaders().getFirst("X-Receipt-Policy"));
        var conflict = controller.execute("R",Map.of("id",43),headers,request(auth,key));
        assertEquals(409,conflict.getStatusCode().value());
        assertEquals(trace,conflict.getHeaders().getFirst("X-Trace-Id"));
        headers.set("X-Auth-Code","wrong");
        var denied = controller.execute("R",Map.of("id",42),headers,request(auth,key));
        assertNotEquals(trace,denied.getHeaders().getFirst("X-Trace-Id"));
    }

    private static void verifyExperimentAfterOffline(org.springframework.context.ApplicationContext app,
            org.springframework.jdbc.core.JdbcTemplate db, ProjectAuthContext auth, String key) {
        db.update("INSERT INTO rule_experiment(project_id,project_code,experiment_code,experiment_name,status) "
                + "VALUES(1,'HTTP','E','空实验',1)");
        var controller = app.getBean(com.hengshucredit.rule.server.controller.sync.RuleRuntimeController.class);
        var input = new com.hengshucredit.rule.model.dto.RuleExperimentExecuteRequest();
        input.setParams(Map.of("order","a"));
        input.setRequestKey("business-A");
        var first = controller.executeExperiment("E",input,request(auth,key));
        assertNotNull(first.getTraceId());
        var sameBusiness = controller.executeExperiment("E",input,request(auth,key+"b"));
        assertEquals(first.getTraceId(),sameBusiness.getTraceId());
        db.update("UPDATE rule_experiment_execution_state SET dispatch_json=NULL, request_key_hash=SHA2(?,256) WHERE experiment_trace_id=?",
                "business-A",first.getTraceId());
        var legacy = controller.executeExperiment("E",input,request(auth,key+"legacy"));
        assertEquals(PlatformCode.EXECUTION_UNKNOWN,legacy.status());
        assertNull(legacy.getTraceId());
        db.update("UPDATE rule_experiment SET status=0 WHERE experiment_code='E'");
        db.update("UPDATE rule_experiment_execution_state SET status='OUTCOME_UNKNOWN',error_message='等待人工核实' WHERE experiment_trace_id=?",first.getTraceId());
        var replay = controller.executeExperiment("E",input,request(auth,key));
        assertEquals(first.getTraceId(),replay.getTraceId());
        assertEquals(PlatformCode.EXECUTION_UNKNOWN, replay.status());
        input.setRequestKey("business-B");
        var conflict = controller.executeExperiment("E",input,request(auth,key));
        assertEquals(PlatformCode.IDEMPOTENCY_CONFLICT,conflict.status());
        assertEquals(first.getTraceId(),conflict.getTraceId());
        assertEquals(1, (int)db.queryForObject("SELECT COUNT(*) FROM rule_experiment_execution_state",Integer.class));
    }

    @Test(timeout=180000)
    public void catalogPreviewAndAdmissionUseTheSamePublishedChannelAndCredential() throws Exception {
        Assume.assumeTrue(Boolean.getBoolean("httpReceipts.integration"));
        ExampleDataImportIntegrationTest.withIsolatedEngine((app, db) -> {
            app.getBean(ExecutionQueue.class).close();
            db.update("INSERT INTO rule_project(id,project_code,project_name) VALUES(7,'SALE','账单权限')");
            db.update("INSERT INTO rule_project_auth(id,project_id,auth_code,auth_name,auth_type,lookup_key,secret_ciphertext) "
                    + "VALUES(24,7,'CALLER','接单账户','API_KEY',SHA2('auth',256),'test')");
            db.update("INSERT INTO rule_definition(id,project_id,rule_code,rule_name,scope,model_type,status) "
                    + "VALUES(31,0,'PUBLIC_RULE','全局规则','GLOBAL','SCRIPT',1)");
            db.update("INSERT INTO rule_definition_ref(definition_id,project_id) VALUES(31,7)");
            db.update("INSERT INTO rule_published(rule_code,definition_id,version,model_type,compiled_script) "
                    + "VALUES('PUBLIC_RULE',31,1,'SCRIPT','return 42;')");
            var control = app.getBean(com.hengshucredit.rule.server.billing.BillingControlController.class);
            var catalog = app.getBean(com.hengshucredit.rule.server.billing.BillingProducts.class)
                    .catalog(app.getBean(com.hengshucredit.rule.server.billing.BillingAccess.class));
            assertTrue(catalog.stream().anyMatch(p -> p.linked() && p.projectId()==7 && !p.openEnabled()));
            assertTrue(catalog.stream().anyMatch(p -> !p.linked() && p.projectId()==0));
            var input = com.alibaba.fastjson.JSON.parseObject("""
                    {"projectId":7,"authId":24,"productType":"RULE","apiId":31,"channel":"OPEN"}
                    """);
            assertEquals("BLOCKED",control.preview(input).getData().get("status"));
            input.put("channel","SYNC");
            assertEquals("LEGACY",control.preview(input).getData().get("status"));
            var caller = ProjectAuthContext.direct(7L,"SALE",24L,"CALLER","API_KEY");
            var api = app.getBean(RuleSyncController.class);
            var accepted = api.submitOrder("PUBLIC_RULE",Map.of("params",Map.of()),request(caller,"first"));
            assertNotNull(accepted.getTraceId());
            db.update("UPDATE rule_project_auth SET status=0 WHERE id=24");
            assertEquals("BLOCKED",control.preview(input).getData().get("status"));
            var denied = api.submitOrder("PUBLIC_RULE",Map.of("params",Map.of()),request(caller,"second"));
            assertEquals(PlatformCode.PRODUCT_UNAUTHORIZED,denied.status());
            assertEquals(Integer.valueOf(1),db.queryForObject("SELECT COUNT(*) FROM rule_execution_state",Integer.class));
            assertThrows(IllegalArgumentException.class, () -> app.getBean(ProjectAuthService.class).deleteAuth(7L,24L,null));
            assertEquals(Long.valueOf(24),db.queryForObject("SELECT id FROM rule_project_auth WHERE id=24",Long.class));
        });
    }

    private static MockHttpServletRequest request(ProjectAuthContext auth, String key) {
        var request = new MockHttpServletRequest();
        auth.attach(request);
        request.addHeader(HttpExecutionReceipts.HEADER, key);
        return request;
    }
}
