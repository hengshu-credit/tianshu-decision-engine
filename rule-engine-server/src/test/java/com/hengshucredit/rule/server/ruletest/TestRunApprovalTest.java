package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.model.dto.*;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.server.auth.CredentialCipher;
import com.hengshucredit.rule.server.auth.ProjectAuthProperties;
import com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** 用真实数据库条件更新校验审批竞争，隔离执行器只记录获准后的派发次数。 */
public class TestRunApprovalTest {
    private JdbcTemplate jdbc;
    private TestRunService service;
    private TestRunStore store;
    private TestRunQueues queues;
    private TestRunLeases leases;
    private final List<String> attempts = new CopyOnWriteArrayList<>();
    private final Map<String,RuleResult> completed = new ConcurrentHashMap<>();
    private final AtomicInteger interruptRow = new AtomicInteger();
    private volatile String checkpointStatus;
    private final AtomicInteger dispatched = new AtomicInteger();
    private final RuleTestSchema schema = new RuleTestSchema();
    private final RuleTestExecutionSource source = new RuleTestExecutionSource();
    private final Set<String> rights = Set.of("rule:view","approval:view","approval:approve","rule:approve","account:cross-record-view");
    private ConsoleProjectAccess.Scope user = new ConsoleProjectAccess.Scope(5L,Set.of(3L),rights);

    @Before public void setup() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        jdbc = new JdbcTemplate(new DriverManagerDataSource(url));
        try (var stream = getClass().getResourceAsStream("/sql/schema.sql")) {
            String ddl = new String(Objects.requireNonNull(stream).readAllBytes(),StandardCharsets.UTF_8);
            for (String name : List.of("rule_test_run","rule_test_result")) {
                int begin = ddl.indexOf("CREATE TABLE IF NOT EXISTS `" + name + "`");
                jdbc.execute(ddl.substring(begin,ddl.indexOf(") ENGINE=",begin)+1));
            }
        }
        var keys = new ProjectAuthProperties();
        keys.getMasterKeys().put("auto", UUID.randomUUID().toString());
        keys.validateMasterKeys();
        var projects = new ConsoleProjectAccess() {
            @Override public Scope current() { return user; }
            @Override public <T> T withRecordedReviewer(long id,java.util.function.Supplier<T> action) {
                assertEquals(user.userId().longValue(),id);
                return action.get();
            }
        };
        store = new TestRunStore(jdbc,new ConsoleDataPermissionHandler(projects),new CredentialCipher(keys));
        var access = new TestRunAccess(projects,null,null,null) {
            @Override TestRunRequest resolve(TestRunRequest input) { return input; }
            @Override void require(TestRunRequest request,String action) { projects.requirePermission("rule:view",request.projectId()); }
            @Override String name(TestRunRequest request) { return "测试"; }
        };
        source.setSourceType("WORKSPACE");
        var identity = new RuleTestExecutionIdentity();
        identity.setModelDigest("approved");
        schema.setExecutionIdentity(identity);
        var amount = TestRunDataService.field("amount","金额","NUMBER","INPUT");
        schema.getInputs().add(amount);
        var data = new TestRunDataService() {
            @Override public RuleTestSchema schema(TestRunRequest request) { return schema; }
        };
        var engine = new TestRunEngine(null,null,null,null,null,null,null,null) {
            @Override ApiScenarioExecutionResponse execute(TestRunRequest request,RuleTestSchema fields,
                    Map<String,Object> row, TestRunController.Execute command) {
                assertTrue(TestRunQueues.isolated());
                var result = new RuleResult();
                dispatched.incrementAndGet();
                result.setSuccess(true);
                result.setResult(row);
                result.setTraceId((String)row.get("trace_id"));
                return new ApiScenarioExecutionResponse(result,null,null);
            }
            @Override ApiScenarioExecutionResponse single(TestRunRequest request, RuleTestSchema fields,
                    TestRunController.Execute command,Map<String,Object> view) {
                dispatched.incrementAndGet();
                var result = new RuleResult();
                result.setSuccess(true);
                result.setResult(request.rows().get(0));
                result.setTraceId(UUID.randomUUID().toString());
                result.setTraces(List.of("禁止保存的过程"));
                return new ApiScenarioExecutionResponse(result,"{}",null);
            }
        };
        queues = new TestRunQueues(projects,1,0,1,0,1,0);
        leases = new TestRunLeases(store);
        var traces = new TestRunTraces(null,null,null,null) {
            @Override java.util.function.Supplier<String> allocator(TestRunRequest req, RuleTestSchema fields) {
                return () -> com.hengshucredit.rule.core.trace.TraceIdGenerator.generate("QL","P","0003");
            }
        };
        var recovery = new TestOrderRecovery() {
            @Override public String status(String run,int row,String trace) {
                return completed.containsKey(trace) ? "SUCCEEDED" : checkpointStatus;
            }
            @Override public RuleResult completed(String run,int row,String trace) { return completed.get(trace); }
            @Override public ApiScenarioExecutionResponse execute(String trace,TestRunRequest req,int row,
                    String run,String lease,int attempt,java.util.function.Supplier<ApiScenarioExecutionResponse> operation) {
                if (completed.containsKey(trace)) return new ApiScenarioExecutionResponse(completed.get(trace),"{}",null);
                attempts.add(trace);
                if (interruptRow.compareAndSet(row,0)) throw new IllegalStateException("模拟测试进程异常退出");
                var response = operation.get();
                response.execution().setTraceId(trace);
                response.execution().setAttemptNo(attempt);
                completed.put(trace,response.execution());
                return response;
            }
        };
        service = new TestRunService(store,access,data,engine,projects,new ConsoleOperatorResolver(),
                queues,leases,traces,recovery);
    }

    @After public void stop() {
        if (queues!=null) queues.close();
        if (leases!=null) leases.close();
        if (jdbc!=null) jdbc.execute("DROP ALL OBJECTS");
    }

    private TestRunRequest request(int amount) {
        return new TestRunRequest("RULE",1L,3L,source,null,"PRODUCTION",false,List.of(Map.of("amount",amount)),null);
    }

    private String submit() { return service.submit(request(100),true).get("id").toString(); }

    private void approve(String id) { service.review(id,new TestRunController.Review("APPROVE","通过")); }

    private void execute(String id,int value,boolean confirmed) {
        service.execute(new TestRunController.Execute(request(value),id,confirmed,null,null,null));
    }

    @Test public void bothConfirmationsAndApprovalAreMandatory() {
        assertThrows(IllegalArgumentException.class,()->service.submit(request(100),false));
        assertThrows(IllegalArgumentException.class,()->execute(null,100,true));
        String id = submit();
        assertThrows(IllegalArgumentException.class,()->execute(id,100,true));
        approve(id);
        assertThrows(IllegalArgumentException.class,()->execute(id,100,false));
        assertEquals(0,dispatched.get());
        execute(id,100,true);
        assertEquals(1, dispatched.get());
        assertThrows(IllegalArgumentException.class,()->execute(id,100,true));
        assertEquals("COMPLETED",service.detail(id).get("status"));
        var results = (List<?>)service.detail(id).get("results");
        assertNull(((RuleResult)results.get(0)).getTraces());
    }

    @Test public void fileChangesRejectionAndVersionChangesPreventDispatch() {
        String changed = submit();
        approve(changed);
        assertThrows(IllegalArgumentException.class,()->execute(changed,200,true));
        assertEquals("EXPIRED",service.detail(changed).get("status"));
        String rejected = submit();
        service.review(rejected,new TestRunController.Review("REJECT","驳回"));
        assertThrows(IllegalArgumentException.class,()->execute(rejected,100,true));
        String replaced = submit();
        approve(replaced);
        schema.getRuleBindings().put("10:LATEST","20:digest");
        assertThrows(IllegalArgumentException.class,()->execute(replaced,100,true));
        assertEquals(0,dispatched.get());
    }

    @Test public void concurrentConfirmationsDispatchOnce() throws Exception {
        String id = submit();
        approve(id);
        var pool = Executors.newFixedThreadPool(6);
        var start = new CyclicBarrier(6);
        List<Future<Boolean>> attempts = new ArrayList<>();
        try {
            for(int i=0;i<6;i++) attempts.add(pool.submit(()->{
                start.await(5,TimeUnit.SECONDS);
                try { execute(id,100,true); return true; }
                catch(IllegalArgumentException consumed) { return false; }
            }));
            int success = 0;
            for (var result:attempts) if (result.get(10,TimeUnit.SECONDS)) success++;
            assertEquals(1,success);
            assertEquals(1,dispatched.get());
        } finally { pool.shutdownNow(); }
    }

    @Test public void approvalDoesNotGiveAnotherAccountTheRightToExecute() {
        String id = submit();
        user = new ConsoleProjectAccess.Scope(9L,Set.of(4L),rights);
        assertThrows(IllegalArgumentException.class,()->service.detail(id));
        var withoutCrossRecord = new HashSet<>(rights);
        withoutCrossRecord.remove("account:cross-record-view");
        user = new ConsoleProjectAccess.Scope(9L,Set.of(3L),withoutCrossRecord);
        assertThrows(IllegalArgumentException.class,()->service.detail(id));
        user = new ConsoleProjectAccess.Scope(9L,Set.of(3L),rights);
        approve(id);
        assertThrows(IllegalArgumentException.class,()->execute(id,100,true));
        assertEquals(0,dispatched.get());
    }

    @Test public void replacingOnlyTheWorkbookRequiresNewApproval() {
        var a = new TestRunRequest("RULE",1L,3L,source,null,"PRODUCTION",true,
                List.of(Map.of("amount",100)), "a".repeat(64));
        var b = new TestRunRequest("RULE",1L,3L,source,null,"PRODUCTION",true,a.rows(), "b".repeat(64));
        String approval = service.submit(a,true).get("id").toString();
        approve(approval);
        assertThrows(IllegalArgumentException.class, () -> service.execute(
                new TestRunController.Execute(b,approval,true,null,null,null)));
        assertEquals("EXPIRED",service.detail(approval).get("status"));
        assertTrue(((List<?>)service.detail(approval).get("results")).isEmpty());
    }

    private TestRunController.Resume confirm(TestRunStore.Row order) {
        return new TestRunController.Resume(order.traceId(),order.attempt(),true);
    }

    private void await(String id, String status) throws InterruptedException {
        long end = System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while (!status.equals(store.load(id).status()) && System.nanoTime()<end) Thread.sleep(20);
        assertEquals(status,store.load(id).status());
    }

    @Test public void recoversOriginalSingleTraceAfterInterruptExactlyOnce() {
        var id = submit();
        approve(id);
        interruptRow.set(1);
        assertThrows(IllegalStateException.class,()->execute(id,100,true));
        var order = store.results(id).get(0);
        assertEquals("INTERRUPTED",store.load(id).status());
        assertEquals(List.of(order.traceId()),attempts);
        assertEquals(1L,((Number)service.list(false,1,20,null,order.traceId()).get("total")).longValue());
        assertThrows(IllegalArgumentException.class,()->service.resume(id,new TestRunController.Resume("other",1,true)));
        assertThrows(IllegalArgumentException.class,()->service.resume(id,new TestRunController.Resume(order.traceId(),1,false)));
        assertThrows(IllegalArgumentException.class,()->service.resume(id,new TestRunController.Resume(order.traceId(),0,true)));
        assertEquals("COMPLETED",service.resume(id,confirm(order)).get("status"));
        assertEquals(List.of(order.traceId(),order.traceId()),attempts);
        assertEquals(2,store.results(id).get(0).attempt());
        assertEquals(1,dispatched.get());
        assertThrows(IllegalArgumentException.class,()->service.resume(id,confirm(order)));
        assertEquals(1,store.results(id).size());
    }

    @Test public void expiredLeaseCanBeReclaimedButLateWriterCannotOverwrite() {
        var id = submit();
        approve(id);
        store.claim(store.load(id),5,"old",()->"old-trace");
        var order = store.results(id).get(0);
        store.startRow(id,"old",order);
        assertThrows(IllegalArgumentException.class,()->service.resume(id,confirm(store.results(id).get(0))));
        jdbc.update("UPDATE rule_test_run SET lease_until=TIMESTAMPADD(SECOND,-1,NOW(6)) WHERE id=?",id);
        assertFalse(store.heartbeat(id,"old"));
        var stale = store.load(id);
        assertEquals("INTERRUPTED",stale.status());
        var started = store.results(id).get(0);
        assertTrue((Boolean)service.detail(id).get("canResume"));
        assertEquals("COMPLETED",service.resume(id,confirm(started)).get("status"));
        assertThrows(IllegalArgumentException.class,()->store.reclaim(stale,5,"another"));
        assertThrows(IllegalArgumentException.class,()->store.saveProduction(id,"old",order,new RuleResult(),"FAILED_FINAL"));
        assertTrue(store.results(id).get(0).result().isSuccess());
    }

    @Test public void unknownOutcomeChangedIdentityAndForeignApplicantAreBlocked() {
        var id = submit();
        approve(id);
        interruptRow.set(1);
        assertThrows(IllegalStateException.class,()->execute(id,100,true));
        var resume = confirm(store.results(id).get(0));
        checkpointStatus = "UNKNOWN";
        assertFalse((Boolean)service.detail(id).get("canResume"));
        assertThrows(IllegalArgumentException.class,()->service.resume(id,resume));
        checkpointStatus = null;
        user = new ConsoleProjectAccess.Scope(7L,Set.of(3L),rights);
        assertEquals(0L,((Number)service.list(false,1,20,null,resume.traceId()).get("total")).longValue());
        assertThrows(IllegalArgumentException.class,()->service.resume(id,resume));
        user = new ConsoleProjectAccess.Scope(5L,Set.of(3L),rights);
        schema.getExecutionIdentity().setModelDigest("changed");
        assertThrows(IllegalArgumentException.class,()->service.resume(id,resume));
        assertEquals(0,dispatched.get());
    }

    @Test public void crashAfterLastRowCommitDoesNotMakeCompletedOrderRecoverable() {
        String id = submit();
        approve(id);
        store.claim(store.load(id),5,"worker",()->"saved-trace");
        var original = store.results(id).get(0);
        store.startRow(id,"worker",original);
        var result = new RuleResult();
        result.setTraceId(original.traceId());
        result.setSuccess(true);
        store.saveProduction(id,"worker",original,result,"SUCCEEDED");
        jdbc.update("UPDATE rule_test_run SET lease_until=TIMESTAMPADD(SECOND,-1,NOW(6)) WHERE id=?",id);
        store.finish(id,"worker","CANCELLED",null,null);
        assertEquals("COMPLETED",store.load(id).status());
        assertFalse((Boolean)service.detail(id).get("canResume"));
        assertThrows(IllegalArgumentException.class,()->service.resume(id,confirm(store.results(id).get(0))));
    }

    @Test public void batchRestoresOnlyUnfinishedRowsAndRetainsOrder() throws Exception {
        var batch = new TestRunRequest("RULE",1L,3L,source,null,"PRODUCTION",true,
                List.of(Map.of("amount",1),Map.of("amount",2),Map.of("amount",3)),null);
        var id = service.submit(batch,true).get("id").toString();
        approve(id);
        var command = new TestRunController.Execute(batch,id,true,null,null,null);
        try (var held = queues.reserve(batch)) {
            assertThrows(IllegalArgumentException.class,()->service.execute(command));
            assertEquals("APPROVED",store.load(id).status());
            assertTrue(store.results(id).isEmpty());
        }
        interruptRow.set(2);
        service.execute(command);
        await(id,"INTERRUPTED");
        var rows = store.results(id);
        assertEquals(3,rows.size());
        assertEquals("SUCCEEDED",rows.get(0).state());
        assertEquals("QUEUED",rows.get(2).state());
        assertThrows(IllegalArgumentException.class,()->service.resume(id,confirm(rows.get(0))));
        service.resume(id,confirm(rows.get(1)));
        await(id,"COMPLETED");
        var saved = store.results(id);
        assertEquals(List.of(1,2,1),saved.stream().map(TestRunStore.Row::attempt).toList());
        assertEquals(List.of(rows.get(0).traceId(),rows.get(1).traceId(),rows.get(1).traceId(),rows.get(2).traceId()),attempts);
        assertEquals(3,dispatched.get());
        assertEquals(3,((Map<?,?>)service.detail(id).get("summary")).get("success"));
        assertEquals(3,((Number)((Map<?,?>)((Map<?,?>)service.detail(id).get("traceSummary")).get("root")).get("executions")).intValue());
    }

    @Test public void offlineAlwaysRerunsAndHasNoRecoveryState() throws Exception {
        schema.getInputs().add(TestRunDataService.field("trace_id","追踪号","STRING","SYSTEM"));
        schema.getInputs().add(TestRunDataService.field("create_time","时间","STRING","SYSTEM"));
        var offline = new TestRunRequest("RULE",1L,3L,source,null,"OFFLINE",true,
                List.of(Map.of("amount",1,"trace_id","repeat","create_time","2026-12-01T12:00:00")),null);
        var command = new TestRunController.Execute(offline,null,false,null,null,null);
        for (int i=0;i<2;i++) {
            String id = (String)service.execute(command).get("id");
            await(id,"COMPLETED");
            assertFalse(service.detail(id).containsKey("recoveries"));
            assertThrows(IllegalArgumentException.class,()->service.resume(id,new TestRunController.Resume("repeat",0,true)));
        }
        assertTrue(attempts.isEmpty());
        assertEquals(2,dispatched.get());
    }

    @Test public void nestedBindingsMatchIdVersionAndOriginalExecutionScope() {
        var rule = new RulePublished();
        rule.setDefinitionId(7L);
        rule.setRevisionId(9L);
        rule.setArtifactDigest("artifact");
        schema.getRuleBindings().put("7:LATEST","9:artifact");
        TestRunBindings.run(3L,schema,()->{
            assertEquals(Long.valueOf(3L), TestRunBindings.projectOr(0L));
            TestRunBindings.verify(rule,null);
            assertThrows(IllegalStateException.class,()->TestRunBindings.verify(rule,7L));
            rule.setRevisionId(10L);
            assertThrows(IllegalStateException.class,()->TestRunBindings.verify(rule,null));
            return null;
        });
        assertFalse(TestRunBindings.active());
    }
}
