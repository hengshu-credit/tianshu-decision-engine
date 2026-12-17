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
        };
        var store = new TestRunStore(jdbc,new ConsoleDataPermissionHandler(projects),new CredentialCipher(keys));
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
        service = new TestRunService(store,access,data,engine,projects,new ConsoleOperatorResolver());
    }

    @After public void stop() {
        if (service!=null) service.close();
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
