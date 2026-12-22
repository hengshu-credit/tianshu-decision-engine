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
    private AiTestRuns assistant;
    private TestRunStore store;
    private TestRunQueues queues;
    private TestRunLeases leases;
    private final List<String> attempts = new CopyOnWriteArrayList<>();
    private final Map<String,RuleResult> completed = new ConcurrentHashMap<>();
    private final AtomicInteger interruptRow = new AtomicInteger();
    private final Map<Integer,String> unresolved = new ConcurrentHashMap<>();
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
                String pending = unresolved.remove(row);
                if (pending != null) {
                    response.execution().setSuccess(false);
                    response.execution().setExecutionStatus(pending);
                    response.execution().setResult(Map.of("provisional",true));
                    return response;
                }
                completed.put(trace,response.execution());
                return response;
            }
        };
        service = new TestRunService(store,access,data,engine,projects,new ConsoleOperatorResolver(),
                queues,leases,traces,recovery);
        assistant = new AiTestRuns(projects,access,store,data,service,null,null);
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
        assertNull(store.trace(id,1));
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
        assertThrows(IllegalArgumentException.class,()->store.saveProduction(id,"old",order,new RuleResult(),"FAILED_FINAL",false));
        assertTrue(store.results(id).get(0).result().isSuccess());
    }

    @Test public void unknownOutcomeChangedIdentityAndForeignApplicantAreBlocked() {
        var id = submit();
        approve(id);
        interruptRow.set(1);
        assertThrows(IllegalStateException.class,()->execute(id,100,true));
        var resume = confirm(store.results(id).get(0));
        checkpointStatus = "UNKNOWN";
        var detail = service.detail(id);
        assertFalse((Boolean)detail.get("canResume"));
        assertEquals(Boolean.TRUE, detail.get("hasUnknown"));
        assertEquals("UNKNOWN", ((TestRunService.RecoveryInfo)((List<?>)detail.get("recoveries")).get(0)).status());
        assertEquals(1, ((RuleResult)((List<?>)detail.get("results")).get(0)).getAttemptNo());
        assertTrue(detail.get("error").toString().contains("禁止重发"));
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
        store.saveProduction(id,"worker",original,result,"SUCCEEDED",false);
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
        var meta = (List<?>)service.detail(id).get("rowMeta");
        assertEquals("INTERRUPTED",((TestRunService.RowMeta)meta.get(1)).status());
        assertNull(((TestRunService.RowMeta)meta.get(2)).startedAt());
        try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(service.download(id)))) {
            var detail = book.getSheet("结果明细");
            assertEquals("已中断",detail.getRow(2).getCell(3).toString());
            assertEquals("未执行",detail.getRow(3).getCell(3).toString());
            assertEquals("",detail.getRow(3).getCell(1).toString());
            assertEquals("",detail.getRow(3).getCell(4).toString());
            assertEquals("0",book.getSheet("统计摘要").getRow(2).getCell(1).toString());
            assertEquals("2",book.getSheet("统计摘要").getRow(3).getCell(1).toString());
        }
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

    @Test public void waitingAndUnknownAreNotFinalFailuresInSummaryTraceOrWorkbook() throws Exception {
        var request = new TestRunRequest("RULE",1L,3L,source,null,"PRODUCTION",true,
                List.of(Map.of("amount",1),Map.of("amount",2),Map.of("amount",3)),null);
        var id = service.submit(request,true).get("id").toString();
        approve(id);
        unresolved.put(2,"WAITING_EXTERNAL");
        unresolved.put(3,"UNKNOWN");
        service.execute(new TestRunController.Execute(request,id,true,null,null,null));
        await(id,"INTERRUPTED");
        var detail = service.detail(id);
        assertEquals(Map.of("success",1,"failed",0,"completed",1,"remaining",2,"total",3),detail.get("summary"));
        assertNull(((RuleResult)((List<?>)detail.get("results")).get(1)).getResult());
        assertNull(((RuleResult)((List<?>)detail.get("results")).get(2)).getResult());
        var trace = (Map<?,?>)((Map<?,?>)detail.get("traceSummary")).get("root");
        assertEquals(1,((Number)trace.get("executions")).intValue());
        assertEquals(0,((Number)trace.get("failed")).intValue());
        try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(service.download(id)))) {
            assertEquals("等待外部结果",book.getSheet("结果明细").getRow(2).getCell(3).toString());
            assertEquals("状态待核实",book.getSheet("结果明细").getRow(3).getCell(3).toString());
            assertEquals("",book.getSheet("批量回溯").getRow(4).getCell(1).toString());
        }
        assertEquals(3,dispatched.get());
        service.resume(id,confirm(store.results(id).get(1)));
        await(id,"COMPLETED");
        var resumed = service.detail(id);
        assertEquals(Boolean.TRUE,resumed.get("hasUnknown"));
        var records = (List<?>) service.list(false,1,10,null,null).get("records");
        assertEquals(Boolean.TRUE,((Map<?,?>)records.get(0)).get("hasUnknown"));
        assertEquals(2,((Map<?,?>)resumed.get("summary")).get("completed"));
        assertEquals(2,((Number)((Map<?,?>)((Map<?,?>)resumed.get("traceSummary")).get("root")).get("executions")).intValue());
        assertEquals(4,dispatched.get());
    }

    @Test public void resumingQueuedRowPreservesUnknownReceiptAndDoesNotAdvertiseAnotherRetry() throws Exception {
        var request = new TestRunRequest("RULE",1L,3L,source,null,"PRODUCTION",true,
                List.of(Map.of("amount",1),Map.of("amount",2),Map.of("amount",3)),null);
        String id = service.submit(request,true).get("id").toString();
        approve(id);
        interruptRow.set(2);
        service.execute(new TestRunController.Execute(request,id,true,null,null,null));
        await(id,"INTERRUPTED");
        var before = store.results(id);
        checkpointStatus = "UNKNOWN";
        var detail = service.detail(id);
        var statuses = (List<?>) detail.get("recoveries");
        assertEquals(Boolean.TRUE,detail.get("hasUnknown"));
        assertTrue((Boolean)detail.get("canResume"));
        assertFalse(((TestRunService.RecoveryInfo)statuses.get(1)).canResume());
        assertTrue(((TestRunService.RecoveryInfo)statuses.get(2)).canResume());
        assertThrows(IllegalArgumentException.class,()->service.resume(id,confirm(before.get(1))));
        service.resume(id,confirm(before.get(2)));
        await(id,"COMPLETED");
        var after = store.results(id);
        assertEquals(List.of("SUCCEEDED","UNKNOWN","SUCCEEDED"),after.stream().map(TestRunStore.Row::state).toList());
        assertEquals(List.of(1,1,1),after.stream().map(TestRunStore.Row::attempt).toList());
        assertEquals(1,after.get(1).result().getAttemptNo());
        assertFalse(after.get(1).result().isResumed());
        assertNull(after.get(1).result().getResult());
        assertEquals(before.get(1).time(),after.get(1).time());
        assertEquals(before.stream().map(TestRunStore.Row::traceId).toList(),after.stream().map(TestRunStore.Row::traceId).toList());
        assertEquals(before.stream().map(TestRunStore.Row::traceId).toList(),attempts);
        assertEquals(2,dispatched.get());
        var resolved = service.detail(id);
        assertEquals(Boolean.TRUE,resolved.get("hasUnknown"));
        assertEquals(Boolean.FALSE,resolved.get("canResume"));
        assertNull(resolved.get("error"));
        var list = (List<?>)service.list(false,1,10,null,before.get(1).traceId()).get("records");
        assertEquals(Boolean.TRUE,((Map<?,?>)list.get(0)).get("hasUnknown"));
        assertEquals(Map.of("success",2,"failed",0,"remaining",1,"completed",2,"total",3),resolved.get("summary"));
        assertThrows(IllegalArgumentException.class,()->service.resume(id,confirm(after.get(1))));
    }

    @Test public void offlineNoRouteDoesNotAddZeroDurationAndRetainsBusinessTimeOnDownload() throws Exception {
        user = new ConsoleProjectAccess.Scope(5L,Set.of(3L),Set.of("experiment:view","rule:view"));
        schema.getInputs().add(0,TestRunDataService.field("trace_id","追踪号","STRING","SYSTEM"));
        schema.getInputs().add(0,TestRunDataService.field("create_time","时间","STRING","SYSTEM"));
        String time = "2026-12-01T12:00:00";
        var offline = new TestRunRequest("EXPERIMENT",1L,3L,source,null,"OFFLINE",true,
                List.of(Map.of("amount",1,"trace_id","0001","create_time",time),
                        Map.of("amount",2,"trace_id","0002","create_time",time)),null);
        String id = store.create(offline,schema,"分流",5,"owner","offline-lease");
        var missing = new RuleResult();
        missing.setTraceId("0001");
        missing.setExecutionStatus("NO_ROUTE");
        store.saveOffline(id,1,java.time.LocalDateTime.now(),missing);
        var summary = new BatchTraceSummary();
        summary.accept(missing,"EXPERIMENT",null,Map.of());
        store.finish(id,"offline-lease","CANCELLED",null,summary.snapshot());
        var detail = service.detail(id);
        assertEquals(1,((Map<?,?>)detail.get("summary")).get("failed"));
        assertEquals(1,((Map<?,?>)detail.get("summary")).get("remaining"));
        var root = (Map<?,?>)((Map<?,?>)detail.get("traceSummary")).get("root");
        assertEquals(0,((Number)root.get("durationSamples")).intValue());
        try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(service.download(id)))) {
            var sheet = book.getSheet("结果明细");
            assertEquals(time,sheet.getRow(1).getCell(1).toString());
            assertEquals("0001",sheet.getRow(1).getCell(2).toString());
            assertEquals("未匹配分组",sheet.getRow(1).getCell(3).toString());
            assertEquals("已取消",sheet.getRow(2).getCell(3).toString());
            assertEquals("1",book.getSheet("统计摘要").getRow(3).getCell(1).toString());
        }
        assertEquals(0,dispatched.get());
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
            var view = service.detail(id);
            assertEquals(1,((Map<?,?>)view.get("summary")).get("completed"));
            assertEquals("SUCCEEDED",((TestRunService.RowMeta)((List<?>)view.get("rowMeta")).get(0)).status());
            var line = (RuleResult)((List<?>)view.get("results")).get(0);
            assertEquals("repeat",line.getTraceId());
            assertNull(line.getTraces());
            assertEquals(1,((Number)((Map<?,?>)((Map<?,?>)view.get("traceSummary")).get("coverage")).get("noTrace")).intValue());
            assertThrows(IllegalArgumentException.class,()->service.resume(id,new TestRunController.Resume("repeat",0,true)));
        }
        assertTrue(attempts.isEmpty());
        assertEquals(2,dispatched.get());
    }

    @Test public void offlineChangesReuseOtherRowsAndRebuildEvidenceWithoutMutatingHistory() throws Exception {
        schema.getInputs().add(TestRunDataService.field("trace_id","追踪号","STRING","SYSTEM"));
        schema.getInputs().add(TestRunDataService.field("create_time","时间","STRING","SYSTEM"));
        schema.getExecutionIdentity().setModelType("SCRIPT");
        String time = "2026-12-01T12:00:00";
        Map<String,Object> a = Map.of("trace_id","A","amount",1,"create_time",time);
        Map<String,Object> b = Map.of("trace_id","B","amount",2,"create_time",time);
        var original = new TestRunRequest("RULE",1L,3L,source,null,"OFFLINE",true,List.of(a,b),"a".repeat(64));
        String id = store.create(original,schema,"原规则",5,"owner","lease");
        for (int i=0;i<2;i++) {
            var result = new RuleResult();
            result.setTraceId(i==0 ? "A" : "B");
            result.setSuccess(i==0);
            result.setResult(Map.of("old",i));
            result.setTraces(List.of(Map.of("traceKind","RULE","modelType","SCRIPT","status",i==0 ? "SUCCESS" : "FAILED",
                    "traceId",result.getTraceId(),"ruleName","原规则")));
            store.saveOffline(id,i+1,java.time.LocalDateTime.now(),result);
        }
        store.finish(id,"lease","COMPLETED",null,null);
        var saved = store.results(id);
        var trace = service.trace(id,1);
        assertTrue(trace.get("traceInfo").toString().contains("原规则"));
        assertFalse(jdbc.queryForObject("select trace_cipher from rule_test_result where run_id=? and row_no=1",
                String.class,id).contains("原规则"));
        assertThrows(IllegalArgumentException.class,()->service.changeRow(id,2,new TestRunController.RowChange("EDIT",a)));
        var edit = new TestRunController.RowChange("EDIT",Map.of("trace_id","C","amount",0,"create_time",time));
        var updated = service.changeRow(id,2,edit);
        String next = updated.get("id").toString();
        assertNotEquals(id,next);
        assertEquals(1,dispatched.get());
        assertEquals("B",store.results(id).get(1).traceId());
        assertEquals(saved.get(0).time(),store.results(next).get(0).time());
        assertEquals(trace,service.trace(next,1));
        assertEquals("C",store.results(next).get(1).traceId());
        assertNull(store.load(next).snapshot().request().fileDigest());
        assertEquals(2,((Map<?,?>)updated.get("summary")).get("success"));
        var counts = (Map<?,?>)updated.get("traceSummary");
        assertEquals(2,((Map<?,?>)counts.get("root")).get("executions"));
        assertEquals(1,((Map<?,?>)counts.get("coverage")).get("ready"));
        var removed = service.changeRow(next,1,new TestRunController.RowChange("REMOVE",null));
        String reduced = removed.get("id").toString();
        assertEquals(1,dispatched.get());
        assertEquals("C",store.results(reduced).get(0).traceId());
        assertEquals(1,store.results(reduced).get(0).number());
        assertEquals(1,removed.get("rowCount"));
        var added = service.changeRow(reduced,2,new TestRunController.RowChange("ADD",a));
        assertEquals(2,added.get("rowCount"));
        assertEquals(2,dispatched.get());
        schema.getExecutionIdentity().setModelDigest("changed");
        assertThrows(IllegalArgumentException.class,()->service.changeRow(id,2,edit));
        user = new ConsoleProjectAccess.Scope(9L,Set.of(3L),rights);
        // 本人以外的离线任务在查询层即不可见，不暴露记录是否存在。
        assertEquals("测试任务不存在或无权查看",assertThrows(IllegalArgumentException.class,()->service.trace(id,1)).getMessage());
        assertEquals("测试任务不存在或无权查看",assertThrows(IllegalArgumentException.class,()->service.changeRow(id,2,edit)).getMessage());
        assertEquals(2,dispatched.get());
    }

    @Test public void editingCannotReuseProductionApproval() {
        var request = new TestRunRequest("RULE",1L,3L,source,null,"PRODUCTION",true,List.of(Map.of("amount",1)),null);
        String id = service.submit(request,true).get("id").toString();
        approve(id);
        var edit = new TestRunController.RowChange("EDIT",Map.of("amount",2));
        assertThrows(IllegalArgumentException.class,()->service.changeRow(id,1,edit));
        assertEquals("APPROVED",store.load(id).status());
        assertEquals(0,dispatched.get());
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
    @Test public void assistantUsesOnlyOneConfirmedApprovedAndVerifiedOfflineRow() throws Exception {
        schema.getInputs().add(TestRunDataService.field("trace_id","追踪号","STRING","SYSTEM"));
        schema.getInputs().add(TestRunDataService.field("create_time","时间","STRING","SYSTEM"));
        var offline = new TestRunRequest("RULE",1L,3L,source,null,"OFFLINE",true,
                List.of(Map.of("amount",0,"trace_id","A","create_time","2026-12-01T12:00:00"),
                        Map.of("amount",100,"trace_id","B","create_time","2026-12-01T12:00:01")),null);
        String id = (String)service.execute(new TestRunController.Execute(offline,null,false,null,null,null)).get("id");
        await(id,"COMPLETED");
        UUID proof = UUID.fromString(id);
        Map<String,Object> params = Map.of("amount",100);
        assertThrows(IllegalArgumentException.class,()->assistant.submit(new AiTestRuns.Trial(proof,1,params,null,true)));
        assertThrows(IllegalArgumentException.class,()->assistant.submit(new AiTestRuns.Trial(proof,2,params,null,false)));
        assertThrows(IllegalArgumentException.class,()->assistant.submit(new AiTestRuns.Trial(proof,2,offline.rows().get(1),null,true)));
        var pending = assistant.submit(new AiTestRuns.Trial(proof,2,params,null,true)).getData();
        assertEquals("PENDING",pending.get("status"));
        UUID approval = UUID.fromString(pending.get("id").toString());
        var trial = new AiTestRuns.Trial(proof,2,params,approval,true);
        assertThrows(IllegalArgumentException.class,()->assistant.execute(trial));
        approve(approval.toString());
        schema.getRuleBindings().put("7:LATEST","changed");
        assertThrows(IllegalArgumentException.class,()->assistant.execute(trial));
        schema.getRuleBindings().clear();
        assertTrue(attempts.isEmpty());
        assertEquals("COMPLETED",assistant.execute(trial).getData().get("status"));
        assertThrows(IllegalArgumentException.class,()->assistant.execute(trial));
        assertEquals(1,attempts.size());
        assertEquals(3,dispatched.get());
    }

    @Test public void assistantBuildsTheApprovedInputFromTheTypedOfflineRow() throws Exception {
        schema.getInputs().add(TestRunDataService.field("trace_id","追踪号","STRING","SYSTEM"));
        schema.getInputs().add(TestRunDataService.field("create_time","时间","STRING","SYSTEM"));
        schema.getInputs().add(TestRunDataService.field("resultCode","结果码","STRING","INPUT"));
        var offline = new TestRunRequest("RULE",1L,3L,source,null,"OFFLINE",true,
                List.of(Map.of("amount",20000,"resultCode","0","trace_id","A","create_time","2026-12-01T12:00:00")),null);
        String id = (String)service.execute(new TestRunController.Execute(offline,null,false,null,null,null)).get("id");
        await(id,"COMPLETED");
        var proof = UUID.fromString(id);
        assertThrows(IllegalArgumentException.class,()->assistant.submit(new AiTestRuns.Trial(proof,1,
                Map.of("amount","20000","resultCode","0"),null,true)));
        var submitted = assistant.submit(new AiTestRuns.Trial(proof,1,null,null,true)).getData();
        String pending = submitted.get("id").toString();
        assertEquals("PENDING",submitted.get("status"));
        var row = store.load(pending).snapshot().request().rows().get(0);
        assertEquals(Set.of("amount","resultCode"),row.keySet());
        assertEquals(20000,((Number)row.get("amount")).intValue());
        assertEquals("0",row.get("resultCode"));
        assertTrue(attempts.isEmpty());
    }

    @Test public void assistantRejectsFailedIncompleteAndOtherUsersEvidence() {
        var offline = new TestRunRequest("RULE",1L,3L,source,null,"OFFLINE",true,
                List.of(Map.of("amount",0),Map.of("amount",1)),null);
        var id = store.create(offline,schema,"规则",5,"owner","lease");
        var trial = new AiTestRuns.Trial(UUID.fromString(id),1,Map.of("amount",0),null,true);
        assertThrows(IllegalArgumentException.class,()->assistant.submit(trial));
        var result = new RuleResult();
        result.setSuccess(true);
        result.setTraceId("ok");
        store.saveOffline(id,1,java.time.LocalDateTime.now(),result);
        result.setTraceId("bad");
        result.setSuccess(false);
        store.saveOffline(id,2,java.time.LocalDateTime.now(),result);
        store.finish(id,"lease","COMPLETED",null,null);
        assertThrows(IllegalArgumentException.class,()->assistant.submit(trial));
        user = new ConsoleProjectAccess.Scope(9L,Set.of(3L),rights);
        assertThrows(IllegalArgumentException.class,()->assistant.submit(trial));
        assertEquals(0,dispatched.get());
    }
}
