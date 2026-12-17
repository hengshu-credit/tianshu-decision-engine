package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.model.dto.ResolvedField;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleTestExecutionIdentity;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.model.dto.RuleTraceFrame;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelInputField;
import com.hengshucredit.rule.model.entity.RuleModelOutputField;
import com.hengshucredit.rule.model.entity.RuleModelVersion;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import com.hengshucredit.rule.server.service.*;
import org.junit.Before;
import org.junit.Test;

import java.io.Serializable;
import java.lang.reflect.Proxy;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

public class OfflineTestExecutorTest {
    private final RuleRuntimeInvoker invoker = new RuleRuntimeInvoker();
    private final OfflineRuleRuntime runtime = new OfflineRuleRuntime(invoker);
    private final RuleExecuteService rules = new RuleExecuteService();
    private final RuleTestSchema schema = new RuleTestSchema();
    private final ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot =
            new ArtifactRuntimeSnapshotService.RuntimeSnapshot();
    private final Map<String, Object> row = new LinkedHashMap<>();
    private OfflineTestExecutor executor;
    private int predictions;

    @Before public void setup() {
        row.put("create_time", "2003-02-01 14:15:16.123456");
        row.put("trace_id", "01");
        setField(runtime, "functionRegistrar", new FunctionRegistrar());
        setField(runtime, "executionParameterBinder", new ExecutionParameterBinder());
        setField(runtime, "offlineModels", new OfflineModelExecutor() {
            @Override public Map<String, Object> predict(RuleModel model, Map<String, Object> inputs) {
                predictions++;
                assertEquals(3, inputs.get("nativeAmount"));
                return Map.of("score", 870, "rank", 2);
            }
        });
        setField(rules, "runtimeRuleInvoker", invoker);
        setField(rules, "offlineRuntime", runtime);
        setField(rules, "executionParameterBinder", new ExecutionParameterBinder());
        setField(invoker, "traceRegistryService", new RuleTraceRegistryService() {
            @Override protected void insertRegistry(com.hengshucredit.rule.model.entity.RuleTraceRegistry ignored) {
                fail("离线执行不得分配或登记生产追踪号");
            }
        });
        setField(rules, "executionPersistence", new DecisionExecutionPersistence(null, null, 100) {
            @Override public void offer(com.hengshucredit.rule.model.entity.RuleExecutionLog log,
                                        RuleDefinition definition, boolean success, Long time, String error,
                                        com.hengshucredit.rule.server.auth.ProjectAuthContext auth) {
                fail("离线执行不得生成执行日志或计费");
            }
        });
        setField(invoker, "variableSourceResolver", new VariableSourceResolver() {
            @Override public Map<String, Object> resolveInto(Long projectId, Map<String, Object> values, VariableResolveOptions options) {
                throw new AssertionError("子规则不得调用线上变量来源");
            }
        });
        executor = new OfflineTestExecutor(rules);
    }

    private RuleTestTargetResolver.Target target(String script) {
        RuleDefinition definition = new RuleDefinition();
        definition.setId(5L);
        definition.setRuleCode("ROOT");
        definition.setModelType("SCRIPT");
        definition.setProjectId(1L);
        RulePublished published = new RulePublished();
        published.setDefinitionId(5L);
        published.setRuleCode("ROOT");
        published.setVersion(8);
        RuleTestExecutionIdentity identity = new RuleTestExecutionIdentity();
        identity.setVersionNo(8);
        return new RuleTestTargetResolver.Target(definition, 1L, "{}", "SCRIPT", script,
                new RuleFieldAnalyzer.ResolvedFields(List.of(), List.of()), published, snapshot, identity);
    }

    private ResolvedField field(String type, long id, String name, String source) {
        var field = new ResolvedField();
        field.setScriptName(name);
        field.setSourceType(source);
        field.setRefId(id);
        field.setRefType(type);
        schema.getInputs().add(field);
        return field;
    }

    private RuleResult run(String script, boolean batch) {
        RuleResult result = executor.execute(target(script), row, schema, batch);
        assertTrue(result.getErrorMessage(), result.isSuccess());
        assertEquals("01", result.getTraceId());
        assertEquals(Integer.valueOf(8), result.getExecutionIdentity().getVersionNo());
        if (batch) assertNull(result.getTraces());
        else assertFalse(result.getTraces().isEmpty());
        assertNull(invoker.currentSession());
        return result;
    }

    @Test public void onlyUsesThisRowsValuesAndRestoresClockAfterwards() {
        var previous = RuntimeContextBridge.currentContext();
        long id = 1;
        for (String name : List.of("api","db","list","sftp","derived","stat")) {
            var variable = new RuleVariable();
            variable.setId(id);
            variable.setVarCode(name);
            variable.setVarSource(name.toUpperCase());
            variable.setDefaultValue("99");
            snapshot.getVariables().add(variable);
            field("VARIABLE", id++, name, variable.getVarSource());
        }
        row.put("api", 0);
        row.put("list", false);
        row.put("db", null);
        row.put("__route_random", 42);
        String script = "return [api,db,list,sftp,derived,stat,trace_id,create_time,currentDateTime(),currentDate(),__route_random];";
        assertEquals(java.util.Arrays.asList(0, null, false, null, null, null, "01", "2003-02-01T14:15:16.123456",
                "2003-02-01 14:15:16", "2003-02-01", null), run(script, false).getResult());
        row.remove("api");
        row.put("create_time", "2010-01-02 11:22:33");
        assertEquals(java.util.Arrays.asList(null, "2010-01-02"), run("return [api,currentDate()];", true).getResult());
        assertSame(previous, RuntimeContextBridge.currentContext());
    }

    @Test public void skipsListReadAndWriteApiAndFileDownloadWithoutMakingUpSuccess() {
        assertEquals(java.util.Arrays.asList(null,null,null,null,null), run(
                "return [externalApiValue(2,'amount'),writeRuleList('{}', []),isInLists('abc',[1]),"
                        + "listMatchNumber(['abc'],[1],'ANY_FIELD_ANY_LIST','IN_LIST',[]),"
                        + "imageToBase64WithOptions('https://offline.invalid/image', 1000, '{}')];", true).getResult());
    }

    @Test public void readsOnlySubmittedResponseBodyAndNeverAssumesAnOutcome() {
        field("EXTERNAL_API", 3L, "__api_3", "API").setDependencies(List.of("EXTERNAL_API:3", "API_PATH:body"));
        row.put("__api_3", Map.of("payload", Map.of("amount", 0)));
        assertEquals(java.util.Arrays.asList(0, null, null), run("return [externalApiValue(3,'body.payload.amount'),"
                + "externalApiValue(4,'body.payload.amount'), sourceStatusValue('EXTERNAL_API','3','OUTCOME')];", false).getResult());
    }

    @Test public void directVisualListChecksAreUnknownInBothDirections() {
        var original = target("return [isInLists('a',[1]),!isInLists('a',[1]),"
                + "!(listMatch(['a'],[1],'ANY_FIELD_ANY_LIST','IN_LIST',[])), 'isInLists()'];");
        var visual = new RuleTestTargetResolver.Target(original.definition(), 1L, "{}", "RULE_SET",
                original.compiledScript(), original.fields(), original.published(), snapshot, original.identity());
        var result = executor.execute(visual, row, schema, true);
        assertTrue(result.getErrorMessage(), result.isSuccess());
        assertEquals(List.of(false, false, false, "isInLists()"), result.getResult());
    }

    private void workspaceMetadata() {
        setField(runtime, "functionService", new RuleFunctionService() {
            @Override public List<RuleFunction> listByProject(Long id) { return snapshot.getFunctions(); }
        });
        setField(runtime, "modelService", new RuleModelService() {
            @Override public List<RuleModel> listByProject(Long id) { return snapshot.getModels(); }
        });
        setField(runtime, "variableService", new RuleVariableService() {
            @Override public List<RuleVariable> listByProject(Long id, String source) { return snapshot.getVariables(); }
        });
    }

    @Test public void childUsesRootInputAndClockAndDoesNotEnterProductionResolvers() {
        workspaceMetadata();
        var child = new RulePublished();
        child.setDefinitionId(9L);
        child.setRuleCode("CHILD");
        child.setProjectCode("test");
        child.setVersion(3);
        child.setRevisionId(88L);
        child.setArtifactDigest("childDigest");
        child.setArtifactId(70L);
        setField(invoker, "artifactRuntimeSnapshotService", new ArtifactRuntimeSnapshotService() {
            @Override public RuntimeSnapshot load(Long artifactId, Long definitionId, Long projectId) {
                assertTrue(ModelFileStore.isLocalOnly());
                assertEquals(Long.valueOf(70L), artifactId);
                assertEquals(Long.valueOf(9L), definitionId);
                return new RuntimeSnapshot();
            }
        });
        child.setModelType("SCRIPT");
        child.setCompiledScript("return [trace_id,currentDate(),amount,missingSource,writeRuleList('{}',[])];");
        setField(invoker, "definitionService", new RuleDefinitionService() {
            @Override public RuleDefinition getById(Serializable id) {
                assertEquals(9L, id);
                var definition = new RuleDefinition();
                definition.setId(9L);
                definition.setRuleCode("CHILD");
                definition.setModelType("SCRIPT");
                definition.setProjectId(1L);
                return definition;
            }
        });
        setField(invoker, "publishedMapper", Proxy.newProxyInstance(RulePublishedMapper.class.getClassLoader(),
                new Class<?>[]{RulePublishedMapper.class}, (proxy, method, args) -> child));
        field("VARIABLE", 11L, "amount", "INPUT");
        field("VARIABLE", 12L, "missingSource", "DB");
        row.put("amount", 0);
        var result = run("return executeRuleById('9');", false);
        assertEquals(java.util.Arrays.asList("01", "2003-02-01", 0, null, null), result.getResult());
        assertEquals(1, ((RuleTraceFrame) result.getTraces().get(0)).getChildren().size());

        var observed = new java.util.ArrayList<RuleTraceFrame>();
        var batchResult = OfflineTestExecutor.withBatchTrace(observed::add,
                () -> run("if(false){executeRuleById('9');}\nexecuteRuleById('9');\nreturn executeRuleById('9');", true));
        assertNull(batchResult.getTraces());
        assertEquals(1, observed.size());
        var root = observed.get(0);
        assertEquals(Long.valueOf(5L), root.getRuleId());
        assertEquals(Integer.valueOf(8), root.getRuleVersion());
        assertEquals("SCRIPT", root.getModelType());
        assertFalse(root.getExpressionTrace().isEmpty());
        assertEquals(2, root.getChildren().size());
        for (var call : root.getChildren()) {
            assertEquals(Long.valueOf(9), call.getRuleId());
            assertEquals(Integer.valueOf(3), call.getRuleVersion());
            assertEquals(Long.valueOf(88), call.getRevisionId());
            assertEquals("childDigest", call.getArtifactDigest());
            assertEquals("SUCCESS", call.getStatus());
            assertFalse(call.getExpressionTrace().isEmpty());
            assertEquals("CALL_SITE", ((Map<?, ?>) call.getEvents().get(0)).get("type"));
        }
        assertEquals("QL:2:1", ((Map<?, ?>) root.getChildren().get(0).getEvents().get(0)).get("site"));
        assertEquals("QL:3:8", ((Map<?, ?>) root.getChildren().get(1).getEvents().get(0)).get("site"));
        var summary = new BatchTraceSummary();
        var evidence = new RuleResult();
        evidence.setSuccess(batchResult.isSuccess());
        evidence.setTraces(List.of(root));
        summary.accept(evidence, root.getModelType(), root.getModelJson(), row);
        var aggregate = summary.snapshot();
        assertEquals(2, ((Map<?, ?>) aggregate.get("root")).get("childCalls"));
        var rootPath = (Map<?, ?>) ((List<?>) aggregate.get("rootPaths")).get(0);
        var children = (List<?>) rootPath.get("children");
        assertEquals(List.of("QL:2:1", "QL:3:8"), children.stream().map(Map.class::cast)
                .filter(path -> "rule".equals(path.get("kind"))).map(path -> path.get("site")).toList());
        run("return 5;", true);
        assertEquals(1, observed.size());
        assertFalse(ModelFileStore.isLocalOnly());
    }

    @Test public void batchTraceScopesSurviveExceptionsAndDoNotCaptureInlineConditions() {
        workspaceMetadata();
        var observed = new java.util.ArrayList<RuleTraceFrame>();
        OfflineTestExecutor.withBatchTrace(observed::add, () -> {
            assertEquals(true, executor.evaluateCondition(1L, "1 == 1", row, schema));
            assertThrows(IllegalArgumentException.class, () -> OfflineTestExecutor.withBatchTrace(
                    frame -> { throw new IllegalArgumentException("停止汇总"); }, () -> run("return 1;", true)));
            return run("return 2;", true);
        });
        assertEquals(1, observed.size());
        assertNull(invoker.currentSession());
    }

    @Test public void oldConsoleWithoutParamsGetsAParseableOfflineClock() {
        setField(rules, "consoleTestData", new TestRunDataService() {
            @Override public RuleTestSchema offlineSchema(RuleTestTargetResolver.Target selected) { return schema; }
        });
        var result = rules.consoleOffline(5L, null, 1L, target("return currentDateTime();"));
        assertTrue(result.getErrorMessage(), result.isSuccess());
        assertNotNull(TestRunDataService.businessTime(result.getResult()));
    }

    @Test public void inlineConditionUsesConstantsAndScriptFunctionsButNotNativeMethods() {
        workspaceMetadata();
        var constant = new RuleVariable();
        constant.setId(50L);
        constant.setVarCode("cutoff");
        constant.setVarSource("CONSTANT");
        constant.setVarType("INTEGER");
        constant.setDefaultValue("2");
        snapshot.getVariables().add(constant);
        var function = new RuleFunction();
        function.setId(10L);
        function.setFuncCode("getDay");
        function.setImplType("SCRIPT");
        function.setParamsJson("[]");
        function.setImplScript("return currentDate();");
        snapshot.getFunctions().add(function);
        var blocked = new RuleFunction();
        blocked.setId(11L);
        blocked.setFuncCode("customMethod");
        blocked.setImplType("JAVA");
        blocked.setImplClass("should.never.be.Loaded");
        snapshot.getFunctions().add(blocked);
        assertEquals(true, executor.evaluateCondition(1L, "getDay() == '2003-02-01' && cutoff == 2", row, schema));
        assertThrows(IllegalArgumentException.class,
                () -> executor.evaluateCondition(1L, "invokeFunctionById('11')", row, schema));
        assertNull(invoker.currentSession());
    }

    private void model() {
        var model = new RuleModel();
        model.setId(22L);
        model.setModelCode("risk");
        model.setModelFormat("PMML");
        model.setModelContent("fixture");
        var input = new RuleModelInputField();
        input.setFieldName("nativeAmount");
        input.setFieldType("INTEGER");
        input.setRefType("VARIABLE");
        input.setVarId(7L);
        input.setDefaultValue("3");
        model.setInputFields(List.of(input));
        field("VARIABLE", 7L, "amount", "INPUT");
        var score = new RuleModelOutputField();
        score.setId(33L);
        score.setFieldName("score");
        var rank = new RuleModelOutputField();
        rank.setId(34L);
        rank.setFieldName("rank");
        model.setOutputFields(List.of(score, rank));
        snapshot.getModels().add(model);
        field("MODEL_OUTPUT", 33L, "risk.score", "MODEL").setDependencies(List.of("MODEL:22"));
        field("MODEL_OUTPUT", 34L, "risk.rank", "MODEL").setDependencies(List.of("MODEL:22"));
    }

    @Test public void reusesExistingOutputBeforeDependenciesAndFillsOnlyMissingOnes() {
        model();
        row.put("risk", Map.of("score", 0));
        assertEquals(0, run("return risk.score;", true).getResult());
        assertNull(run("return risk.rank;", true).getResult());
        assertEquals(0, predictions);
        row.put("amount", 3);
        assertEquals(0, run("return risk.score;", true).getResult());
        assertEquals(0, predictions);
        assertEquals(List.of(0,2,2), run("return [risk.score,risk.rank,risk.rank];", true).getResult());
        assertEquals(1, predictions);
        assertEquals(Map.of("score", 0), row.get("risk"));
        var cleared = new LinkedHashMap<String,Object>();
        cleared.put("score", null);
        row.put("risk", cleared);
        assertNull(run("return risk.score;", true).getResult());
        assertEquals(1, predictions);
    }

    @Test public void onlyUsesTheSelectedFrozenModelVersionWhenAnOutputIsAbsent() {
        model();
        var model = snapshot.getModels().remove(0);
        schema.getInputs().removeIf(input -> "MODEL".equals(input.getSourceType()));
        field("MODEL_OUTPUT", 33L, "historicalScore", "MODEL").setDependencies(List.of("VERSION:18"));
        var version = new RuleModelVersion();
        version.setId(18L);
        version.setModelId(22L);
        var frozen = new com.alibaba.fastjson.JSONObject();
        frozen.put("payload", com.alibaba.fastjson.JSON.toJSON(version));
        snapshot.getResourceVersions().put("MODEL_OUTPUT:33@18", frozen);
        setField(runtime, "modelVersions", new ModelVersionTestService() {
            @Override public RuleModel executableModel(RuleModelVersion selected) {
                assertEquals(Long.valueOf(18L), selected.getId());
                return model;
            }
        });
        row.put("amount", 3);
        String script = "return resourceVersionValue('MODEL_OUTPUT','33','18','');";
        row.put("historicalScore", null);
        assertNull(run(script, true).getResult());
        assertEquals(0, predictions);
        row.remove("historicalScore");
        assertEquals(870, run(script, true).getResult());
        assertEquals(1, predictions);
    }

    @Test public void aDifferentModelVersionCannotReuseAnUnrelatedOutput() {
        model();
        var model = snapshot.getModels().get(0);
        model.setCurrentVersion(4);
        model.setModelDigest("selected");
        schema.getInputs().get(1).setDependencies(List.of("MODEL:22", "DIGEST:another", "MODEL_VERSION:3"));
        row.put("risk", Map.of("score", 400));
        assertNull(run("return risk.score;", true).getResult());
        assertEquals(0, predictions);
    }

    @Test public void runsRealPmmlInTheOfflinePool() {
        model();
        var model = snapshot.getModels().get(0);
        model.setModelContent("""
            <PMML xmlns="http://www.dmg.org/PMML-4_4" version="4.4"><Header/>
              <DataDictionary numberOfFields="2">
                <DataField name="nativeAmount" optype="continuous" dataType="double"/>
                <DataField name="score" optype="continuous" dataType="double"/>
              </DataDictionary>
              <RegressionModel functionName="regression">
                <MiningSchema><MiningField name="nativeAmount"/><MiningField name="score" usageType="target"/></MiningSchema>
                <RegressionTable intercept="7"><NumericPredictor name="nativeAmount" coefficient="2"/></RegressionTable>
              </RegressionModel>
            </PMML>
            """);
        row.put("amount", 4);
        var models = new OfflineModelExecutor();
        try {
            setField(runtime, "offlineModels", models);
            assertEquals(15d, ((Number) run("return risk.score;", true).getResult()).doubleValue(), 0d);
        } finally { models.close(); }
    }

    @Test public void runsRepositoryOnnxWithoutCallingAnOnlineModel() throws Exception {
        var models = new OfflineModelExecutor();
        try (var stream = getClass().getResourceAsStream("/onnx-smoke/generic-add.onnx")) {
            assertNotNull(stream);
            var model = new RuleModel();
            model.setModelFormat("ONNX");
            model.setModelContent(Base64.getEncoder().encodeToString(stream.readAllBytes()));
            model.setModelConfig("{\"onnxTaskType\":\"GENERIC\"}");
            var raw = models.predict(model, Map.of("Feature.Input", List.of(List.of(1, 2)), "Offset", List.of(List.of(3, 4))));
            assertEquals(List.of(List.of(4f,6f)), raw.get("Score.Output"));
        } finally { models.close(); }
    }

    @Test public void pythonReusesTheRecordedScoreOrExplainsWhyOfflineInferenceCannotRun() {
        model();
        snapshot.getModels().get(0).setModelFormat("PYTHON_PACKAGE");
        var models = new OfflineModelExecutor();
        try {
            setField(runtime, "offlineModels", models);
            row.put("amount", 4);
            row.put("risk", Map.of("score", false));
            assertEquals(false, run("return risk.score;", true).getResult());
            var missing = run("return risk.rank;", true);
            assertNull(missing.getResult());
            assertEquals("OFFLINE_MODEL_UNAVAILABLE", missing.getExecutionIssues().get(0).getCode());
            assertTrue(missing.getExecutionIssues().get(0).getMessage().contains("Python"));
        } finally { models.close(); }
    }

    @Test public void missingLocalModelStillAllowsRecordedOutputsAndDoesNotCallSharedStorage() {
        model();
        var model = snapshot.getModels().get(0);
        var files = new ModelFileStore("target/unused-offline-models", 1024, 0, null,
                new com.hengshucredit.rule.server.sftp.SftpObjectStore(null, null));
        model.setProjectId(1L);
        model.setModelFileName("risk.pmml");
        model.setModelDigest("1".repeat(64));
        model.setModelContent("ts-file-v1:models/1/11/risk--" + model.getModelDigest() + ".pmml");
        row.put("amount", 3);
        row.put("risk", Map.of("score", 0));
        var models = new OfflineModelExecutor();
        try {
            setField(models, "modelFiles", files);
            setField(runtime, "offlineModels", models);
            var reused = run("return risk.score;", true);
            assertEquals(0, reused.getResult());
            assertNull(reused.getExecutionIssues());
            var partial = run("return [risk.score, risk.rank];", true);
            assertEquals(java.util.Arrays.asList(0, null), partial.getResult());
            assertEquals("OFFLINE_MODEL_UNAVAILABLE", partial.getExecutionIssues().get(0).getCode());
            assertTrue(partial.getExecutionIssues().get(0).getMessage().contains("本地未找到"));
        } finally { models.close(); }
    }
}
