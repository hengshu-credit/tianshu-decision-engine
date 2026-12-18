package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.core.engine.QLExpressEngine;
import com.hengshucredit.rule.model.dto.*;
import com.hengshucredit.rule.model.entity.*;
import com.hengshucredit.rule.server.auth.CredentialCipher;
import com.hengshucredit.rule.server.auth.ProjectAuthProperties;
import com.hengshucredit.rule.server.mapper.RuleExperimentExecutionLogMapper;
import com.hengshucredit.rule.server.mapper.RuleExperimentGroupMapper;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler;
import com.hengshucredit.rule.server.service.*;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.Assert.*;

public class ProductionTestRecoveryTest {
    private static final String TRACE = "QLP000120260715123456789ABCDEF012345";
    private static final LocalDateTime START = LocalDateTime.of(2026,7,15,12,34,56,789123000);
    private final RuleIdempotencyService orders = new RuleIdempotencyService();
    private final MemoryRow row = new MemoryRow();
    private final RuleRuntimeInvoker runtime = new RuleRuntimeInvoker();
    private final List<RuleExecutionLog> logs = new ArrayList<>();
    private final TestRunRequest request = new TestRunRequest("RULE",10L,null,null,null,
            "PRODUCTION",false,List.of(Map.of("n",23)),null);

    private static class MemoryRow extends JdbcTemplate {
        String snapshot;
        boolean lost;
        @Override public Map<String,Object> queryForMap(String sql, Object... args) {
            assertTrue(sql.contains("rule_test_result"));
            assertArrayEquals(new Object[]{"job",1,TRACE},args);
            var values = new LinkedHashMap<String,Object>();
            values.put("checkpoint_cipher",snapshot);
            values.put("started_at",java.sql.Timestamp.valueOf(START));
            return values;
        }
        @Override public int update(String sql,Object... args) {
            assertTrue(sql.contains("attempt_no=?"));
            assertTrue(sql.contains("lease_owner=?"));
            assertTrue(sql.contains("recovery_status='RUNNING'"));
            if (lost) return 0;
            snapshot = (String) args[0];
            return 1;
        }
    }

    private ProductionTestRecovery service() {
        var properties = new ProjectAuthProperties();
        properties.setActiveKeyId("test");
        properties.setMasterKeys(Map.of("test","a local key only for this isolated fixture"));
        var filter = new ConsoleDataPermissionHandler(null) {
            @Override public String filterSql(String sql) { return sql; }
        };
        return new ProductionTestRecovery(row,filter,new CredentialCipher(properties),orders);
    }

    private ApiScenarioExecutionResponse execute(int attempt, Supplier<ApiScenarioExecutionResponse> operation) {
        return service().execute(TRACE,request,1,"job","lease",attempt,operation);
    }

    @Test public void successReturnsTheOriginalResponseEvenIfCommitOfTheTestRowWasInterrupted() {
        assertNull(service().status("job",1,TRACE));
        var result = new RuleResult();
        result.setSuccess(true);
        result.setTraceId(TRACE);
        result.setTraces(List.of(Map.of("traceId",TRACE)));
        result.setResult(Map.of("decision","no"));
        var first = execute(1,() -> new ApiScenarioExecutionResponse(result,"original",null,"report"));
        assertEquals("SUCCEEDED",service().status("job",1,TRACE));
        assertFalse(row.snapshot.contains("decision"));
        result.setTraces(null);
        var second = execute(2,() -> { throw new AssertionError("成功测试不得再次执行"); });
        assertEquals(first.reportId(),second.reportId());
        assertEquals(first.responseJson(),second.responseJson());
        assertEquals(Map.of("decision","no"),second.execution().getResult());
        assertEquals(List.of(Map.of("traceId",TRACE)),service().completed("job",1,TRACE).getTraces());
    }

    @Test public void ignoresNeitherADamagedCheckpointNorALostLease() {
        row.lost = true;
        assertThrows(IllegalStateException.class,() -> execute(1,() -> { throw new AssertionError("租约失效"); }));
        row.lost = false;
        row.snapshot = "damaged";
        assertEquals("UNKNOWN",service().status("job",1,TRACE));
        assertNull(service().completed("job",1,TRACE));
        assertThrows(IllegalStateException.class,() -> execute(2,() -> { throw new AssertionError("断点损坏"); }));
    }

    @Test public void workspaceDraftAndPublishedResumeWithOriginalClockTraceAndPaidReceipt() {
        for (String type : List.of("WORKSPACE","REVISION","LATEST")) {
            row.snapshot = null;
            logs.clear();
            var sends = new AtomicInteger();
            RuleExecuteService rules = engine(new VariableSourceResolver() {
                @Override public Map<String,Object> resolveInto(Long project, Map<String,Object> values,
                                                                VariableResolveOptions options) {
                    var cache = options.getInvocationCache();
                    assertEquals(TRACE,values.get("trace_id"));
                    assertEquals(START.toString(),values.get("create_time"));
                    if (cache.completedStep("API_CHAIN:1:key")==null) {
                        sends.incrementAndGet();
                        cache.completeStep(step("SUCCESS",Map.of()));
                        throw new IllegalStateException("中断");
                    }
                    values.put("decision",cache.completedStep("API_CHAIN:1:key").getResponse().get("answer"));
                    return values;
                }
            });
            var target = target(type);
            Supplier<ApiScenarioExecutionResponse> work = () -> new ApiScenarioExecutionResponse(
                    rules.testExecuteTarget(target,Map.of()),null,null);
            assertFalse(execute(1,work).execution().isSuccess());
            assertEquals("FAILED_RETRYABLE",service().status("job",1,TRACE));
            var result = execute(2,work).execution();
            assertTrue(result.getErrorMessage(),result.isSuccess());
            assertTrue(result.isResumed());
            assertEquals(2,result.getAttemptNo());
            assertEquals("OK",result.getResult());
            var frame = (RuleTraceFrame)result.getTraces().get(0);
            assertEquals(result.getRevisionId(),frame.getRevisionId());
            assertEquals(1,sends.get());
            assertEquals(2,service().completed("job",1,TRACE).getAttemptNo());
            assertEquals(List.of(1,2),logs.stream().map(RuleExecutionLog::getAttemptNo).toList());
            assertEquals(List.of(TRACE,TRACE),logs.stream().map(RuleExecutionLog::getTraceId).toList());
            assertNull(orders.current());
            assertNull(runtime.currentSession());
        }
    }

    @Test public void waitingCanOnlyContinueWithTheOriginalSupplierTicket() {
        var submitted = new AtomicInteger();
        var rules = engine(new VariableSourceResolver() {
            @Override public Map<String,Object> resolveInto(Long project, Map<String,Object> values,
                                                            VariableResolveOptions options) {
                var cache = options.getInvocationCache();
                var waiting = cache.pendingStep("API_CHAIN:1:key");
                if (waiting==null) {
                    submitted.incrementAndGet();
                    cache.completeStep(step("WAITING_EXTERNAL",Map.of("registrations",Map.of("start","ticket"))));
                    throw new ExternalApiWaitingException("等待回执");
                }
                assertEquals(Map.of("start","ticket"),waiting.getMetadata().get("registrations"));
                cache.completeStep(step("SUCCESS",Map.of()));
                values.put("decision","done");
                return values;
            }
        });
        Supplier<ApiScenarioExecutionResponse> work = () -> new ApiScenarioExecutionResponse(
                rules.testExecuteTarget(target("LATEST"),Map.of()),null,null);
        assertEquals("WAITING_EXTERNAL",execute(1,work).execution().getExecutionStatus());
        assertEquals("WAITING_EXTERNAL",service().status("job",1,TRACE));
        var other = new TestRunRequest("RULE",10L,null,null,null,"PRODUCTION",false,List.of(Map.of("n",24)),null);
        assertThrows(IllegalStateException.class,() ->
                service().execute(TRACE,other,1,"job","lease",2,work));
        assertEquals("done",execute(2,work).execution().getResult());
        assertEquals(1,submitted.get());
    }

    @Test public void completedRuleIsNotRepeatedWhenExpectationWriterFailsAfterBilling() {
        var rules = engine(new VariableSourceResolver() {
            @Override public Map<String,Object> resolveInto(Long project, Map<String,Object> values,
                                                            VariableResolveOptions options) {
                values.put("decision","processed");
                return values;
            }
        });
        var frozen = target("LATEST");
        assertThrows(IllegalStateException.class,() -> execute(1,() -> {
            assertTrue(rules.testExecuteTarget(frozen,Map.of()).isSuccess());
            throw new IllegalStateException("回归报告保存中断");
        }));
        assertEquals(1,logs.size());
        var changed = target("LATEST");
        changed.identity().setRevisionId("101");
        assertThrows(IllegalStateException.class,() -> execute(2,() ->
                new ApiScenarioExecutionResponse(rules.testExecuteTarget(changed,Map.of()),null,null)));
        assertEquals("processed",execute(3,() ->
                new ApiScenarioExecutionResponse(rules.testExecuteTarget(frozen,Map.of()),null,null))
                .execution().getResult());
        assertEquals(1,logs.size());
    }

    @Test public void offlineRowsCannotAcquireAProductionCheckpoint() {
        var input = new TestRunRequest("RULE",10L,null,null,null,"OFFLINE",true,List.of(Map.of()),null);
        assertThrows(IllegalArgumentException.class,() -> service().execute(TRACE,input,1,"job","lease",1,
                () -> { throw new AssertionError("离线测试不能进入生产执行"); }));
        assertNull(row.snapshot);
    }

    @Test public void unconfirmedSideEffectStopsRetryEvenIfTheProcessDiedBeforeRootSnapshot() {
        var rules = engine(new VariableSourceResolver() {
            @Override public Map<String,Object> resolveInto(Long project, Map<String,Object> values,
                                                            VariableResolveOptions options) {
                options.getInvocationCache().completeStep(step("UNKNOWN",Map.of()));
                throw new AssertionError("worker stopped");
            }
        });
        assertThrows(AssertionError.class,() -> execute(1,() -> new ApiScenarioExecutionResponse(
                rules.testExecuteTarget(target("WORKSPACE"),Map.of()),null,null)));
        assertEquals("UNKNOWN",service().status("job",1,TRACE));
        var result = execute(2,() -> { throw new AssertionError("不得重复提交未确认请求"); }).execution();
        assertFalse(result.isSuccess());
        assertEquals("UNKNOWN",result.getExecutionStatus());
    }

    private static VariableResolutionInvocationCache.SourceStep step(String status,Map<String,Object> metadata) {
        return new VariableResolutionInvocationCache.SourceStep("API_CHAIN:1:key","EXTERNAL_API",null,null,null,
                status,null,"SUCCESS".equals(status) ? Map.of("answer","OK") : null,Map.of(),metadata);
    }

    @Test public void interruptedExperimentKeepsRouteGroupTraceAndCompletedProduction() {
        var experiment = new RuleExperiment();
        experiment.setId(5L);
        experiment.setStatus(1);
        experiment.setProjectId(1L);
        experiment.setExperimentCode("routing");
        experiment.setRoutingMode("CONDITION");
        experiment.setConditionRuleCode("risk");
        experiment.setTestRoutingMode("RATIO");
        var groups = List.of(group(7L,"CHAMPION"),group(8L,"TEST"));
        experiment.setGroups(groups);
        var split = new RuleExperimentService() {
            @Override public RuleExperiment getDetail(Long id) { return experiment; }
        };
        RulePublished rule = target("LATEST").published();
        rule.setArtifactDigest("frozen");
        ReflectionTestUtils.setField(split,"executionParameterBinder",new ExecutionParameterBinder());
        ReflectionTestUtils.setField(split,"definitionService",new RuleDefinitionService() {
            @Override public boolean isDefinitionAvailableInProject(Long id,Long project) { return true; }
            @Override public RuleDefinition getById(java.io.Serializable id) { return target("WORKSPACE").definition(); }
            @Override public RuleDefinitionContent getContent(Long id) { return null; }
            @Override public List<RuleDefinitionInputField> listInputFields(Long id) { return List.of(); }
            @Override public List<RuleDefinitionOutputField> listOutputFields(Long id) { return List.of(); }
        });
        var groupLogs = new ArrayList<RuleExperimentExecutionLog>();
        ReflectionTestUtils.setField(split,"groupMapper",mapper(RuleExperimentGroupMapper.class,
                (proxy,method,args) -> groups));
        ReflectionTestUtils.setField(split,"publishedMapper",mapper(RulePublishedMapper.class,
                (proxy,method,args) -> "selectList".equals(method.getName()) ? List.of(rule) : rule));
        ReflectionTestUtils.setField(split,"executionLogMapper",mapper(RuleExperimentExecutionLogMapper.class,
                (proxy,method,args) -> {
                    if ("selectCount".equals(method.getName())) return (long)groupLogs.size();
                    groupLogs.add((RuleExperimentExecutionLog)args[0]);
                    return 1;
                }));
        var calls = new LinkedHashMap<String,List<String>>();
        ReflectionTestUtils.setField(split,"executeService",new RuleExecuteService() {
            @Override public ExecutionOutcome executePublishedWithOptions(RulePublished published, Map<String,Object> params,
                    Long projectId,String app, VariableResolveOptions options,String source,
                    com.hengshucredit.rule.server.auth.ProjectAuthContext auth,boolean collect,boolean record,boolean persist) {
                var decision = orders.current();
                assertNotNull(decision);
                var traces = calls.computeIfAbsent(source,k -> new ArrayList<>());
                traces.add(decision.getRootTraceId());
                if ("EXPERIMENT_TEST".equals(source)) {
                    assertTrue(options.isDryRun());
                    assertEquals(START,options.getListMatchTime());
                    if (traces.size()==1) throw new IllegalStateException("空跑中断");
                }
                var result = new RuleResult();
                result.setSuccess(true);
                result.setRevisionId(99L);
                result.setTraceId(decision.getRootTraceId());
                result.setResult("CHAMPION");
                result.setTraces(List.of(Map.of("ruleId",10)));
                return new ExecutionOutcome(result,Map.of());
            }
        });
        var schema = new RuleTestSchema();
        var identity = new RuleTestExecutionIdentity();
        identity.setModelDigest(com.hengshucredit.rule.server.artifact.Sha256Digests.text(
                split.executionFingerprint(experiment)+":frozen:frozen:frozen"));
        schema.setExecutionIdentity(identity);
        var engine = new TestRunEngine(null,null,split,null,null,null,null,null);
        var input = new TestRunRequest("EXPERIMENT",5L,1L,null,null,"PRODUCTION",true,List.of(Map.of()),null);
        Supplier<ApiScenarioExecutionResponse> work = () -> engine.execute(input,schema,Map.of(),null);
        assertThrows(IllegalStateException.class,() -> service().execute(TRACE,input,1,"job","lease",1,work));
        assertEquals("FAILED_RETRYABLE",service().status("job",1,TRACE));
        var recovered = service().execute(TRACE,input,1,"job","lease",2,work).execution();
        assertEquals(TRACE,recovered.getTraceId());
        assertEquals(3,recovered.getTraces().size());
        assertEquals("CHAMPION",recovered.getResult());
        assertEquals(1,calls.get("EXPERIMENT_ROUTE").size());
        assertEquals(1,calls.get("SERVER").size());
        assertEquals(2,calls.get("EXPERIMENT_TEST").size());
        assertEquals(calls.get("EXPERIMENT_TEST").get(0),calls.get("EXPERIMENT_TEST").get(1));
        assertNotEquals(calls.get("SERVER").get(0),calls.get("EXPERIMENT_TEST").get(0));
        assertEquals(List.of("PRODUCTION","TEST"),groupLogs.stream().map(RuleExperimentExecutionLog::getStage).toList());
        assertTrue(groupLogs.stream().allMatch(log -> TRACE.equals(log.getExperimentTraceId())));
    }

    private RuleExperimentGroup group(long id,String type) {
        var group = new RuleExperimentGroup();
        group.setId(id);
        group.setStatus(1);
        group.setRuleId(10L);
        group.setGroupType(type);
        group.setGroupCode(type);
        group.setVersionMode("LATEST");
        group.setTrafficRatio(java.math.BigDecimal.valueOf(100));
        return group;
    }

    private <T> T mapper(Class<T> type,java.lang.reflect.InvocationHandler handler) {
        return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},handler));
    }

    private RuleTestTargetResolver.Target target(String type) {
        var definition = new RuleDefinition();
        definition.setId(10L);
        definition.setRuleCode("risk");
        definition.setModelType("SCRIPT");
        var identity = new RuleTestExecutionIdentity();
        identity.setDefinitionId("10");
        identity.setSourceType(type);
        if (!"WORKSPACE".equals(type)) identity.setRevisionId("99");
        RulePublished published = null;
        if ("LATEST".equals(type)) {
            published = new RulePublished();
            published.setDefinitionId(10L);
            published.setRevisionId(99L);
            published.setModelType("SCRIPT");
            published.setCompiledScript("decision");
            published.setRuleCode("risk");
            published.setModelJson("{}");
        }
        return new RuleTestTargetResolver.Target(definition,null,"{}","SCRIPT","decision",
                new RuleFieldAnalyzer.ResolvedFields(List.of(),List.of()),published,null,identity);
    }

    private RuleExecuteService engine(VariableSourceResolver resolver) {
        var service = new RuleExecuteService();
        ReflectionTestUtils.setField(service,"definitionService",new RuleDefinitionService() {
            @Override public RuleDefinition getById(java.io.Serializable id) { return target("WORKSPACE").definition(); }
            @Override public List<RuleDefinitionInputField> listInputFields(Long id) { return List.of(); }
        });
        ReflectionTestUtils.setField(service,"functionService",new RuleFunctionService() {
            @Override public List<RuleFunction> listByProject(Long id) { return List.of(); }
        });
        ReflectionTestUtils.setField(service,"runtimeRuleInvoker",runtime);
        ReflectionTestUtils.setField(service,"qlExpressEngine",new QLExpressEngine());
        ReflectionTestUtils.setField(service,"executionParameterBinder",new ExecutionParameterBinder());
        ReflectionTestUtils.setField(service,"variableSourceResolver",resolver);
        ReflectionTestUtils.setField(service,"functionRegistrar",new FunctionRegistrar());
        ReflectionTestUtils.setField(service,"idempotencyService",orders);
        ReflectionTestUtils.setField(service,"logService",new RuleExecutionLogService() {
            @Override public void saveLogical(RuleExecutionLog log) { logs.add(log); }
        });
        ReflectionTestUtils.setField(service,"billingService",new RuleBillingService() {
            @Override public void recordEngineExecution(RuleDefinition rule, boolean success,Long cost,
                    String error,com.hengshucredit.rule.server.auth.ProjectAuthContext auth) { }
        });
        return service;
    }
}
