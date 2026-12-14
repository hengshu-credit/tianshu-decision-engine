package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.core.engine.QLExpressEngine;
import com.hengshucredit.rule.core.engine.RuleTerminationSignal;
import com.hengshucredit.rule.core.engine.ExecutionCapacityException;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleTraceFrame;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import com.hengshucredit.rule.model.entity.RuleDataObjectField;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.Serializable;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class RuleRuntimeInvokerTest {
    @Test public void institutionalChildRulesKeepTheRootProjectAndRejectOtherGrantedProjects() {
        var invoker = new RuleRuntimeInvoker();
        var owner = new java.util.concurrent.atomic.AtomicLong(7);
        ReflectionTestUtils.setField(invoker, "definitionService", new ContextDefinitionService() {
            @Override public RuleDefinition getById(Serializable id) {
                var definition = super.getById(id);
                definition.setScope(owner.get() == 0 ? "GLOBAL" : "PROJECT");
                definition.setProjectId(owner.get());
                return definition;
            }
            @Override public RuleDefinitionContent getContent(Long id) {
                var content = super.getContent(id);
                content.setCompiledScript("return 17;");
                return content;
            }
        });
        ReflectionTestUtils.setField(invoker, "projectService", new GlobalProjectService());
        ReflectionTestUtils.setField(invoker, "variableSourceResolver", new VariableSourceResolver() {
            @Override public Map<String, Object> resolveInto(Long projectId, Map<String, Object> target,
                                                             VariableResolveOptions options) {
                assertEquals(Long.valueOf(7L), projectId);
                assertEquals(Long.valueOf(7L), options.getProjectAuthContext().getExecutionProjectId());
                return target;
            }
        });
        ReflectionTestUtils.setField(invoker, "qlExpressEngine", new QLExpressEngine());
        ReflectionTestUtils.setField(invoker, "executionParameterBinder", new ExecutionParameterBinder());
        installPublishedFixture(invoker);
        var grant = new com.hengshucredit.rule.server.auth.GlobalProjectGrant(
                com.hengshucredit.rule.server.auth.GlobalProjectGrant.Mode.SELECTED, java.util.Set.of(7L, 8L));
        var auth = com.hengshucredit.rule.server.auth.ProjectAuthContext.institution(19L, 22L, "I22", "BASIC", null, true, grant);
        invoker.enter("ROOT", 7L, null, new LinkedHashMap<>());
        try {
            var opts = VariableResolveOptions.defaults();
            opts.setProjectAuthContext(auth.withExecutionProject(7L));
            invoker.setSourceExecutionPolicy(opts);
            assertEquals(17, invoker.executeRuleById("2"));
            owner.set(0);
            assertEquals(17, invoker.executeRuleById("2"));
            owner.set(8);
            org.junit.Assert.assertThrows(IllegalArgumentException.class, () -> invoker.executeRuleById("2"));
        } finally { invoker.exit(); }
    }

    @Test
    public void nestedRootRestoresParentSessionAndRuntimeWrites() {
        RuleRuntimeInvoker invoker = new RuleRuntimeInvoker();
        Map<String, Object> parentValues = new LinkedHashMap<>();
        invoker.enter("PARENT", 0L, null, parentValues);
        RuleExecutionSession parent = invoker.currentSession();
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setDryRun(true);
        invoker.setSourceExecutionPolicy(options);
        try {
            Map<String, Object> childValues = new LinkedHashMap<>();
            invoker.enter("INTERNAL_DATASOURCE", 0L, null, childValues);
            try {
                RuntimeContextBridge.setValue("childResult", 2);
                assertEquals(2, childValues.get("childResult"));
            } finally { invoker.exit(); }
            assertSame(parent, invoker.currentSession());
            assertSame(parent.getRequestContext(), RuntimeContextBridge.currentContext());
            assertTrue(invoker.currentSession().childSourceOptions().isDryRun());
            RuntimeContextBridge.setValue("parentResult", 3);
            assertEquals(3, parentValues.get("parentResult"));
            assertFalse(parentValues.containsKey("childResult"));
        } finally { invoker.exit(); }
        assertEquals(null, invoker.currentSession());
    }

    @Test
    public void nestedShadowRuleKeepsSourceRestrictionsAndCannotSubmitListWrites() {
        RuleRuntimeInvoker invoker = new RuleRuntimeInvoker();
        ReflectionTestUtils.setField(invoker, "definitionService", new ContextDefinitionService() {
            @Override public RuleDefinitionContent getContent(Long id) {
                RuleDefinitionContent content = super.getContent(id);
                content.setCompiledScript("writeRuleList(\"{}\", [])");
                return content;
            }
        });
        ReflectionTestUtils.setField(invoker, "projectService", new GlobalProjectService());
        VariableResolveOptions[] observed = new VariableResolveOptions[1];
        ReflectionTestUtils.setField(invoker, "variableSourceResolver", new VariableSourceResolver() {
            @Override public Map<String, Object> resolveInto(Long projectId, Map<String, Object> values, VariableResolveOptions options) {
                observed[0] = options;
                return values;
            }
        });
        ReflectionTestUtils.setField(invoker, "ruleActions", new RuleActionRuntimeService());
        ReflectionTestUtils.setField(invoker, "qlExpressEngine", new QLExpressEngine());
        ReflectionTestUtils.setField(invoker, "executionParameterBinder", new ExecutionParameterBinder());
        installPublishedFixture(invoker);
        invoker.enter("PARENT", 0L, null, new LinkedHashMap<>(), true);
        try {
            VariableResolveOptions policy = VariableResolveOptions.defaults();
            policy.setDryRun(true); policy.setSkipApiSources(true); policy.setForceRefreshSource(true);
            policy.setListMatchTime(java.time.LocalDateTime.of(2026, 10, 27, 0, 0));
            invoker.setSourceExecutionPolicy(policy);
            assertEquals("SKIPPED_DRY_RUN", ((Map<?, ?>) invoker.executeRuleById("2")).get("status"));
            assertNotNull(observed[0]);
            assertTrue(observed[0].isSkipApiSources());
            assertTrue(observed[0].isForceRefreshSource());
            assertEquals(policy.getListMatchTime(), observed[0].getListMatchTime());
            invoker.setOfflineReplay(true);
            assertEquals("SKIPPED_REPLAY", ((Map<?, ?>) invoker.executeRuleById("2")).get("status"));
            assertTrue(observed[0].isOfflineReplay());
            assertTrue(observed[0].isDryRun());
        } finally { invoker.exit(); }
    }

    @Test
    public void nestedRuleResolvesItsReferencedModelOutput() {
        RuleRuntimeInvoker invoker = new RuleRuntimeInvoker();
        ReflectionTestUtils.setField(invoker, "definitionService", new ContextDefinitionService() {
            @Override public RuleDefinition getById(Serializable id) {
                RuleDefinition definition = super.getById(id);
                definition.setModelType("RULE_SET");
                return definition;
            }
            @Override public RuleDefinitionContent getContent(Long id) {
                RuleDefinitionContent content = super.getContent(id);
                content.setCompiledScript("score_f1.score");
                content.setModelJson("{\"rules\":[{\"conditionRoot\":{\"type\":\"leaf\",\"varCode\":\"score_f1.score\","
                        + "\"_varId\":81,\"_refType\":\"MODEL_OUTPUT\",\"operator\":\">\",\"value\":\"0\"}}]}");
                return content;
            }
        });
        ReflectionTestUtils.setField(invoker, "projectService", new GlobalProjectService());
        ReflectionTestUtils.setField(invoker, "variableSourceResolver", new VariableSourceResolver() {
            @Override public Map<String, Object> resolveInto(Long projectId, Map<String, Object> target,
                                                            VariableResolveOptions options) {
                if (options.getRequiredScriptNames().contains("score_f1.score")) {
                    target.put("score_f1", Map.of("score", 650));
                }
                return target;
            }
        });
        ReflectionTestUtils.setField(invoker, "qlExpressEngine", new QLExpressEngine());
        ReflectionTestUtils.setField(invoker, "executionParameterBinder", new ExecutionParameterBinder());
        ReflectionTestUtils.setField(invoker, "ruleFieldAnalyzer", new RuleFieldAnalyzer());
        installPublishedFixture(invoker);
        invoker.enter("PARENT", 0L, null, new LinkedHashMap<>(), true);
        try { assertEquals(650, invoker.executeRuleById("2")); }
        finally { invoker.exit(); }
    }

    public static class CapacityDelegate {
        public Object rejectModel() {
            throw new ExecutionCapacityException(ExecutionCapacityException.Resource.PMML_MODEL_LOADING, "model capacity unavailable");
        }
    }

    @Test
    public void nestedModelCapacityEscapesParentAndMarksChildThrottled() {
        RuleRuntimeInvoker invoker = new RuleRuntimeInvoker();
        QLExpressEngine engine = new QLExpressEngine();
        ReflectionTestUtils.setField(invoker, "definitionService", new ContextDefinitionService() {
            @Override public RuleDefinitionContent getContent(Long id) {
                RuleDefinitionContent content = super.getContent(id);
                content.setCompiledScript("return rejectModel();");
                return content;
            }
        });
        ReflectionTestUtils.setField(invoker, "projectService", new GlobalProjectService());
        ReflectionTestUtils.setField(invoker, "variableSourceResolver", new PassThroughVariableResolver());
        ReflectionTestUtils.setField(invoker, "qlExpressEngine", engine);
        ReflectionTestUtils.setField(invoker, "executionParameterBinder", new ExecutionParameterBinder());
        installPublishedFixture(invoker);
        invoker.register(engine.getRunner());
        engine.getRunner().addFunctionOfServiceMethod("rejectModel", new CapacityDelegate(), "rejectModel", new Class<?>[]{});
        Map<String, Object> values = new LinkedHashMap<>();
        invoker.enter("PARENT", 0L, null, values, true);
        try {
            ExecutionCapacityException failure = org.junit.Assert.assertThrows(ExecutionCapacityException.class,
                    () -> engine.execute("executeRuleById('2'); setRuntimeValue('afterChild', true);", values, true));
            assertEquals(ExecutionCapacityException.Resource.PMML_MODEL_LOADING, failure.getResource());
            assertFalse(values.containsKey("afterChild"));
            assertEquals("THROTTLED", invoker.currentSession().getRootTrace().getChildren().get(0).getStatus());
            RuleResult result = new RuleResult();
            result.setSuccess(false);
            result.setExecutionStatus("THROTTLED");
            invoker.completeRoot(result);
            assertEquals("THROTTLED", ((RuleTraceFrame) result.getTraces().get(0)).getStatus());
        } finally {
            invoker.exit();
        }
    }

    @Test
    public void frozenChildFunctionDoesNotReplaceParentAndFailureRestoresParent() {
        RuleRuntimeInvoker invoker = new RuleRuntimeInvoker();
        QLExpressEngine engine = new QLExpressEngine();
        FunctionRegistrar registrar = new FunctionRegistrar();
        RuleFunction first = new RuleFunction();
        first.setId(77L); first.setFuncCode("versioned"); first.setImplType("JAVA");
        first.setImplClass(FunctionRegistrarTest.VersionOne.class.getName()); first.setImplMethod("value");
        RuleFunction second = new RuleFunction();
        second.setId(77L); second.setFuncCode("versioned"); second.setImplType("JAVA");
        second.setImplClass(FunctionRegistrarTest.VersionTwo.class.getName()); second.setImplMethod("value");
        var snapshot = new ArtifactRuntimeSnapshotService.RuntimeSnapshot();
        snapshot.getFunctions().add(second);
        ReflectionTestUtils.setField(snapshot, "compiledScript", "return versioned();");
        ReflectionTestUtils.setField(snapshot, "modelJson", "{\"script\":\"return versioned();\"}");
        RulePublished published = new RulePublished();
        published.setDefinitionId(2L); published.setArtifactId(701L); published.setRuleCode("CHILD");
        published.setProjectCode("target_project"); published.setModelType("SCRIPT");
        ReflectionTestUtils.setField(invoker, "publishedMapper", Proxy.newProxyInstance(
                RulePublishedMapper.class.getClassLoader(), new Class<?>[]{RulePublishedMapper.class},
                (proxy, method, args) -> "selectOne".equals(method.getName()) ? published : null));
        ReflectionTestUtils.setField(invoker, "definitionService", new ContextDefinitionService());
        ReflectionTestUtils.setField(invoker, "projectService", new GlobalProjectService());
        ReflectionTestUtils.setField(invoker, "variableSourceResolver", new VariableSourceResolver());
        ReflectionTestUtils.setField(invoker, "qlExpressEngine", engine);
        ReflectionTestUtils.setField(invoker, "executionParameterBinder", new ExecutionParameterBinder());
        ReflectionTestUtils.setField(invoker, "functionRegistrar", registrar);
        ReflectionTestUtils.setField(invoker, "ruleFieldAnalyzer", new RuleFieldAnalyzer() {
            @Override public List<RuleDefinitionInputField> extractDirectModelInputFields(String json, String type) {
                throw new AssertionError("frozen child must not analyze live fields");
            }
        });
        ReflectionTestUtils.setField(invoker, "artifactRuntimeSnapshotService", new ArtifactRuntimeSnapshotService() {
            @Override public RuntimeSnapshot load(Long artifact, Long definition, Long project) { return snapshot; }
        });
        invoker.register(engine.getRunner());
        Map<String, Object> values = new LinkedHashMap<>();
        invoker.enter("PARENT", 9L, "target_project", values, false);
        try (var ignored = invoker.currentSession().getRequestContext().bindFunctions(
                registrar.prepareFunctions(Collections.singletonList(first), engine.getRunner()))) {
            RuleResult result = engine.execute("return versioned() + executeRuleById('2') + versioned();", values);
            assertTrue(result.getErrorMessage(), result.isSuccess());
            assertEquals(4, result.getResult());
            ReflectionTestUtils.setField(snapshot, "compiledScript", "return missingChildFunction();");
            org.junit.Assert.assertThrows(IllegalStateException.class, () -> invoker.executeRuleById("2"));
            assertEquals(1, engine.execute("return versioned();", values).getResult());
        } finally {
            invoker.exit();
        }
    }

    @Test
    public void childRuleAlsoAssemblesMappedDataObjectField() {
        RuleRuntimeInvoker invoker = new RuleRuntimeInvoker();
        QLExpressEngine engine = new QLExpressEngine();
        RuleDefinitionInputField requestAge = new RuleDefinitionInputField();
        requestAge.setVarId(30L);
        requestAge.setRefType("DATA_OBJECT");
        requestAge.setScriptName("request.age");
        requestAge.setFieldType("NUMBER");
        RuleDataObjectField mappedField = new RuleDataObjectField();
        mappedField.setId(30L);
        mappedField.setRefVariableId(9L);
        RuleVariable ageVariable = new RuleVariable();
        ageVariable.setId(9L);
        ageVariable.setVarCode("age");
        ageVariable.setVarLabel("年龄");
        ageVariable.setScriptName("age");
        ageVariable.setVarType("NUMBER");
        ageVariable.setVarSource("INPUT");
        ageVariable.setStatus(1);
        DataObjectFieldReferenceResolver delegate =
                new DataObjectFieldReferenceResolver();
        DataObjectFieldReferenceResolver.ReferencePlan plan =
                delegate.resolveSnapshot(
                        Collections.singletonList(requestAge),
                        Collections.singletonList(mappedField),
                        Collections.singletonList(ageVariable));

        ReflectionTestUtils.setField(invoker, "definitionService",
                new MappingChildDefinitionService());
        ReflectionTestUtils.setField(invoker, "projectService", new GlobalProjectService());
        ReflectionTestUtils.setField(invoker, "variableSourceResolver",
                new PassThroughVariableResolver());
        ReflectionTestUtils.setField(invoker, "qlExpressEngine", engine);
        ReflectionTestUtils.setField(invoker, "executionParameterBinder",
                new ExecutionParameterBinder());
        ReflectionTestUtils.setField(invoker, "ruleFieldAnalyzer",
                new RuleFieldAnalyzer() {
                    @Override
                    public List<RuleDefinitionInputField> extractDirectModelInputFields(
                            String modelJson, String modelType) {
                        return Collections.singletonList(requestAge);
                    }
                });
        ReflectionTestUtils.setField(invoker, "dataObjectFieldReferenceResolver",
                new DataObjectFieldReferenceResolver() {
                    @Override
                    public ReferencePlan resolveLive(
                            List<RuleDefinitionInputField> directFields) {
                        return plan;
                    }
                });
        installPublishedFixture(invoker);
        invoker.register(engine.getRunner());

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("age", "18");
        invoker.enter("PARENT", 0L, null, values, true);
        try {
            RuleResult result = engine.execute(
                    "executeRuleById(\"8\")", values, true);

            assertTrue(result.getErrorMessage(), result.isSuccess());
            assertEquals(Double.valueOf(18D), result.getResult());
            assertEquals(Double.valueOf(18D),
                    ((Map<?, ?>) values.get("request")).get("age"));
        } finally {
            invoker.exit();
        }
    }

    @Test
    public void childCurrentRuleReturnAllowsParentToContinue() {
        RuleRuntimeInvoker invoker = new RuleRuntimeInvoker();
        QLExpressEngine engine = new QLExpressEngine();
        ReflectionTestUtils.setField(invoker, "definitionService", new CurrentRuleReturnDefinitionService());
        ReflectionTestUtils.setField(invoker, "projectService", new GlobalProjectService());
        ReflectionTestUtils.setField(invoker, "variableSourceResolver", new PassThroughVariableResolver());
        ReflectionTestUtils.setField(invoker, "qlExpressEngine", engine);
        ReflectionTestUtils.setField(invoker, "executionParameterBinder", new ExecutionParameterBinder());
        installPublishedFixture(invoker);
        invoker.register(engine.getRunner());

        Map<String, Object> values = new LinkedHashMap<>();
        invoker.enter("PARENT", 0L, null, values, true);
        try {
            RuleResult result = engine.execute("childResult = executeRuleById(\"5\"); "
                    + "setRuntimeValue(\"parentContinued\", true); childResult", values, true);

            assertTrue(result.getErrorMessage(), result.isSuccess());
            assertEquals("CHILD", ((Map<?, ?>) result.getResult()).get("decision"));
            assertEquals(Boolean.TRUE, values.get("parentContinued"));
            assertFalse(values.containsKey("childAfterEnd"));
        } finally {
            invoker.exit();
        }
    }

    @Test
    public void childAllRulesTerminationStopsParentAndKeepsRootOutputContract() {
        RuleRuntimeInvoker invoker = new RuleRuntimeInvoker();
        QLExpressEngine engine = new QLExpressEngine();
        NestedTerminationDefinitionService definitionService = new NestedTerminationDefinitionService();
        ReflectionTestUtils.setField(invoker, "definitionService", definitionService);
        ReflectionTestUtils.setField(invoker, "projectService", new GlobalProjectService());
        ReflectionTestUtils.setField(invoker, "variableSourceResolver", new PassThroughVariableResolver());
        ReflectionTestUtils.setField(invoker, "qlExpressEngine", engine);
        ReflectionTestUtils.setField(invoker, "executionParameterBinder", new ExecutionParameterBinder());
        installPublishedFixture(invoker);
        invoker.register(engine.getRunner());

        RuleDefinition root = new RuleDefinition();
        root.setId(10L);
        root.setProjectId(0L);
        root.setRuleCode("PARENT");
        root.setRuleName("父规则");
        root.setModelType("RULE_SET");
        root.setScope("GLOBAL");
        Map<String, Object> values = new LinkedHashMap<>();
        invoker.enter(root, null, values, values, true, "{}");
        try {
            try {
                engine.execute("executeRuleById(\"4\"); "
                        + "setRuntimeValue(\"parentAfterChild\", true)", values, true);
                fail("子规则的整体结束节点应终止父规则");
            } catch (RuleTerminationSignal expected) {
                Map<String, Object> result = invoker.collectTerminationResult();
                assertEquals("STOP", result.get("decision"));
                assertTrue(result.containsKey("notAssigned"));
                assertEquals(null, result.get("notAssigned"));
                assertFalse(values.containsKey("parentAfterChild"));
                assertFalse(values.containsKey("childAfterEnd"));
            }
        } finally {
            invoker.exit();
        }
    }

    @Test
    public void runtimeBridgeWritesComputedValuesIntoCurrentExecutionFrame() {
        RuleRuntimeInvoker invoker = new RuleRuntimeInvoker();
        Map<String, Object> context = new LinkedHashMap<>();
        invoker.enter("JCLTest", 1L, "TIANSHU", context);
        try {
            RuntimeContextBridge.setValue("age", 22);
            RuntimeContextBridge.setValue("result.decision", "PASS");

            assertEquals(Integer.valueOf(22), context.get("age"));
            assertEquals("PASS", ((Map<?, ?>) context.get("result")).get("decision"));
            assertEquals("JCLTest", RuntimeContextBridge.currentRule().get("code"));
            assertEquals(Long.valueOf(1L), RuntimeContextBridge.currentRule().get("projectId"));
            assertEquals("TIANSHU", RuntimeContextBridge.currentRule().get("projectCode"));
        } finally {
            invoker.exit();
        }

        RuntimeContextBridge.setValue("afterExit", true);
        assertFalse(context.containsKey("afterExit"));
        assertEquals(Collections.emptyMap(), RuntimeContextBridge.currentRule());
    }

    @Test
    public void testModeDoesNotExecuteUnpublishedChildDraft() {
        RuleRuntimeInvoker invoker = new RuleRuntimeInvoker();
        ReflectionTestUtils.setField(invoker, "definitionService", new TestDefinitionService());
        ReflectionTestUtils.setField(invoker, "publishedMapper", Proxy.newProxyInstance(RulePublishedMapper.class.getClassLoader(),
                new Class<?>[]{RulePublishedMapper.class}, (proxy, method, args) -> null));
        ReflectionTestUtils.setField(invoker, "projectService", new GlobalProjectService());
        ReflectionTestUtils.setField(invoker, "variableSourceResolver", new PassThroughVariableResolver());
        ReflectionTestUtils.setField(invoker, "qlExpressEngine", new QLExpressEngine());
        ReflectionTestUtils.setField(invoker, "executionParameterBinder", new ExecutionParameterBinder());

        Map<String, Object> context = new LinkedHashMap<>();
        context.put("age", "22");
        invoker.enter("JCLTest", 0L, null, context, true);
        try {
            org.junit.Assert.assertThrows(IllegalArgumentException.class, () -> invoker.executeRuleById("1"));
            assertEquals("JCLTest", RuntimeContextBridge.currentRule().get("code"));
        } finally {
            invoker.exit();
        }
    }

    @Test
    public void nestedRuleUsesItsRealNameAndRestoresParentRuntimeContext() {
        RuleRuntimeInvoker invoker = new RuleRuntimeInvoker();
        ReflectionTestUtils.setField(invoker, "definitionService", new ContextDefinitionService());
        ReflectionTestUtils.setField(invoker, "projectService", new GlobalProjectService());
        ReflectionTestUtils.setField(invoker, "variableSourceResolver", new PassThroughVariableResolver());
        ReflectionTestUtils.setField(invoker, "qlExpressEngine", new QLExpressEngine());
        ReflectionTestUtils.setField(invoker, "executionParameterBinder", new ExecutionParameterBinder());

        installPublishedFixture(invoker);
        invoker.enter("PARENT", 0L, null, new LinkedHashMap<String, Object>(), true);
        try {
            RuntimeContextBridge.putSourceState("VARIABLE", 12L, "OUTCOME", "SUCCESS");
            var before = RuntimeContextBridge.currentSourceStates();
            assertEquals("子规则", invoker.executeRuleById("2"));
            assertEquals("PARENT", RuntimeContextBridge.currentRule().get("code"));
            org.junit.Assert.assertSame(before, RuntimeContextBridge.currentSourceStates());
            assertEquals("SUCCESS", before.get("VARIABLE:12").get("OUTCOME"));
            RuntimeContextBridge.putSourceState("VARIABLE", 12L, "OUTCOME", "FAILED");
            assertEquals("SUCCESS", before.get("VARIABLE:12").get("OUTCOME"));
        } finally {
            invoker.exit();
        }
    }

    @Test
    public void childWithoutDeclaredInputsDoesNotResolveEveryProjectSource() {
        RuleRuntimeInvoker invoker = new RuleRuntimeInvoker();
        RequiredNamesRecordingResolver variableResolver = new RequiredNamesRecordingResolver();
        ReflectionTestUtils.setField(invoker, "definitionService", new ContextDefinitionService());
        ReflectionTestUtils.setField(invoker, "projectService", new GlobalProjectService());
        ReflectionTestUtils.setField(invoker, "variableSourceResolver", variableResolver);
        ReflectionTestUtils.setField(invoker, "qlExpressEngine", new QLExpressEngine());
        ReflectionTestUtils.setField(invoker, "executionParameterBinder", new ExecutionParameterBinder());

        installPublishedFixture(invoker);
        invoker.enter("PARENT", 0L, null, new LinkedHashMap<String, Object>(), true);
        try {
            assertEquals("子规则", invoker.executeRuleById("2"));
            assertNotNull(variableResolver.requiredScriptNames);
            assertTrue(variableResolver.requiredScriptNames.isEmpty());
        } finally {
            invoker.exit();
        }
    }

    @Test
    public void childRuleContinuesOnExactSameSessionAndValuesMap() {
        RuleRuntimeInvoker invoker = new RuleRuntimeInvoker();
        ReflectionTestUtils.setField(invoker, "definitionService", new SharedSessionDefinitionService());
        ReflectionTestUtils.setField(invoker, "projectService", new GlobalProjectService());
        RecordingChildVariableResolver variableResolver = new RecordingChildVariableResolver();
        ReflectionTestUtils.setField(invoker, "variableSourceResolver", variableResolver);
        ReflectionTestUtils.setField(invoker, "qlExpressEngine", new QLExpressEngine());
        ReflectionTestUtils.setField(invoker, "executionParameterBinder", new ExecutionParameterBinder());

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("CREDIT_AMOUNT", 1000);
        installPublishedFixture(invoker);
        invoker.enter("PARENT", 0L, null, values, true);
        try {
            RuleExecutionSession session = invoker.currentSession();
            assertNotNull(session);
            assertSame(values, session.getValues());

            assertEquals(3000, ((Number) invoker.executeRuleById("3")).intValue());
            assertSame(session, invoker.currentSession());
            assertSame(values, session.getValues());
            assertEquals(3000, ((Number) values.get("CREDIT_AMOUNT")).intValue());

            RuleResult rootResult = new RuleResult();
            rootResult.setSuccess(true);
            rootResult.setExecuteTimeMs(2L);
            rootResult.setTraces(Collections.<Object>singletonList("ROOT_RAW_TRACE"));
            invoker.completeRoot(rootResult);

            assertNotNull(rootResult.getTraceId());
            assertEquals(1, rootResult.getTraces().size());
            RuleTraceFrame root = (RuleTraceFrame) rootResult.getTraces().get(0);
            assertEquals(rootResult.getTraceId(), root.getTraceId());
            assertEquals(1, root.getChildren().size());
            RuleTraceFrame child = root.getChildren().get(0);
            assertTrue(child.getTraceId().startsWith("RSG0000"));
            assertEquals("{\"rules\":[{\"ruleCode\":\"CREDIT_CHILD\"}]}", child.getModelJson());
            assertNotEquals(root.getTraceId(), child.getTraceId());
            assertEquals(child.getTraceId(), variableResolver.ruleTraceIdDuringResolve);
            assertFalse(child.getExpressionTrace().isEmpty());
        } finally {
            invoker.exit();
        }
    }

    @Test
    public void childRuntimeOutputsOverrideEarlierParentAssignments() {
        RuleRuntimeInvoker invoker = new RuleRuntimeInvoker();
        QLExpressEngine engine = new QLExpressEngine();
        ReflectionTestUtils.setField(invoker, "definitionService", new NestedSharedOutputDefinitionService());
        ReflectionTestUtils.setField(invoker, "projectService", new GlobalProjectService());
        ReflectionTestUtils.setField(invoker, "variableSourceResolver", new PassThroughVariableResolver());
        ReflectionTestUtils.setField(invoker, "qlExpressEngine", engine);
        ReflectionTestUtils.setField(invoker, "executionParameterBinder", new ExecutionParameterBinder());
        installPublishedFixture(invoker);
        invoker.register(engine.getRunner());

        Map<String, Object> values = new LinkedHashMap<>();
        invoker.enter("PARENT", 0L, null, values, true);
        try {
            RuleResult result = engine.execute(
                    "face_verification_pass = true; "
                            + "setRuntimeValue(\"face_verification_pass\", face_verification_pass); "
                            + "face_verification_reason = \"PASS\"; "
                            + "setRuntimeValue(\"face_verification_reason\", face_verification_reason); "
                            + "executeRuleById(\"6\")",
                    values, true);

            assertTrue(result.getErrorMessage(), result.isSuccess());
            assertEquals(Boolean.FALSE, values.get("face_verification_pass"));
            assertEquals("FACENOX_LIVENESS_FAILED", values.get("face_verification_reason"));
            assertEquals(101, ((Number) values.get("result")).intValue());
        } finally {
            invoker.exit();
        }
    }

    @Test
    public void eachOutermostExecutionCreatesDifferentSession() {
        RuleRuntimeInvoker invoker = new RuleRuntimeInvoker();
        Map<String, Object> firstValues = new LinkedHashMap<>();
        invoker.enter("FIRST", 0L, null, firstValues, true);
        RuleExecutionSession firstSession = invoker.currentSession();
        invoker.exit();

        Map<String, Object> secondValues = new LinkedHashMap<>();
        invoker.enter("SECOND", 0L, null, secondValues, true);
        try {
            assertNotSame(firstSession, invoker.currentSession());
            assertSame(secondValues, invoker.currentSession().getValues());
        } finally {
            invoker.exit();
        }
    }

    @Test
    public void publishedChildExecutesFrozenArtifactDependencies() {
        RuleRuntimeInvoker invoker = new RuleRuntimeInvoker();
        QLExpressEngine engine = new QLExpressEngine();
        FrozenChildResolver resolver = new FrozenChildResolver();
        ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot =
                new ArtifactRuntimeSnapshotService.RuntimeSnapshot();
        RuleDefinitionInputField frozenInput = new RuleDefinitionInputField();
        frozenInput.setScriptName("frozenScore");
        frozenInput.setFieldType("INTEGER");
        snapshot.getInputFields().add(frozenInput);
        RuleVariable frozenVariable = new RuleVariable();
        frozenVariable.setId(88L);
        frozenVariable.setScriptName("frozenScore");
        snapshot.getVariables().add(frozenVariable);

        RulePublished published = new RulePublished();
        published.setDefinitionId(2L);
        published.setArtifactId(701L);
        published.setRuleCode("CHILD");
        published.setProjectCode("target_project");
        published.setModelType("SCRIPT");
        published.setModelJson("{\"script\":\"frozenScore\"}");
        published.setCompiledScript("frozenScore");
        RulePublishedMapper mapper = (RulePublishedMapper) Proxy.newProxyInstance(
                RulePublishedMapper.class.getClassLoader(),
                new Class<?>[]{RulePublishedMapper.class},
                (proxy, method, args) -> "selectOne".equals(method.getName()) ? published : null);

        ReflectionTestUtils.setField(invoker, "publishedMapper", mapper);
        ReflectionTestUtils.setField(invoker, "definitionService", new ContextDefinitionService());
        ReflectionTestUtils.setField(invoker, "projectService", new GlobalProjectService());
        ReflectionTestUtils.setField(invoker, "variableSourceResolver", resolver);
        ReflectionTestUtils.setField(invoker, "qlExpressEngine", engine);
        ReflectionTestUtils.setField(invoker, "executionParameterBinder", new ExecutionParameterBinder());
        ReflectionTestUtils.setField(invoker, "functionRegistrar", new FunctionRegistrar());
        ReflectionTestUtils.setField(invoker, "artifactRuntimeSnapshotService",
                new ArtifactRuntimeSnapshotService() {
                    @Override
                    public RuntimeSnapshot load(Long artifactId, Long definitionId, Long executionProjectId) {
                        assertEquals(Long.valueOf(701L), artifactId);
                        assertEquals(Long.valueOf(2L), definitionId);
                        return snapshot;
                    }
                });

        invoker.enter("PARENT", 9L, "target_project", new LinkedHashMap<String, Object>(), false);
        try {
            assertEquals(Integer.valueOf(73), invoker.executeRuleById("2"));
            assertTrue(resolver.snapshotCalled);
            assertFalse(resolver.currentCalled);
            assertSame(snapshot.getVariables(), resolver.variables);
        } finally {
            invoker.exit();
        }
    }

    @Test
    public void artifactRootCollectsOnlyFrozenOutputContract() {
        RuleRuntimeInvoker invoker = new RuleRuntimeInvoker();
        ReflectionTestUtils.setField(invoker, "definitionService", new TerminationOutputDefinitionService());
        ReflectionTestUtils.setField(invoker, "projectService", new GlobalProjectService());
        RuleDefinition definition = new RuleDefinition();
        definition.setId(20L);
        definition.setProjectId(9L);
        definition.setRuleCode("FROZEN_OUTPUT");
        definition.setRuleName("冻结输出规则");
        definition.setModelType("SCRIPT");
        definition.setScope("PROJECT");
        RuleDefinitionOutputField frozen = new RuleDefinitionOutputField();
        frozen.setScriptName("frozenOutput");
        ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot =
                new ArtifactRuntimeSnapshotService.RuntimeSnapshot();
        snapshot.getOutputFields().add(frozen);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("frozenOutput", "FROZEN");
        values.put("currentOutput", "CURRENT");

        invoker.enterArtifact(definition, 9L, "target_project", values,
                Collections.<String, Object>emptyMap(), false, "{}",
                snapshot);
        try {
            Map<String, Object> output = invoker.collectTerminationResult();
            assertEquals(Collections.<String, Object>singletonMap("frozenOutput", "FROZEN"), output);
        } finally {
            invoker.exit();
        }
    }

    @Test
    public void parentArtifactResolvesLatestChildInsteadOfBundledOldSnapshot() {
        RuleRuntimeInvoker invoker = new RuleRuntimeInvoker();
        QLExpressEngine engine = new QLExpressEngine();
        FrozenChildResolver resolver = new FrozenChildResolver();
        ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot =
                new ArtifactRuntimeSnapshotService.RuntimeSnapshot();
        RuleVariable variable = new RuleVariable();
        variable.setId(88L);
        variable.setScriptName("frozenScore");
        snapshot.getVariables().add(variable);
        ArtifactRuntimeSnapshotService.NestedRuleSnapshot child =
                new ArtifactRuntimeSnapshotService.NestedRuleSnapshot();
        child.setDefinitionId(2L);
        child.setRuleCode("CHILD");
        child.setRuleName("冻结子规则");
        child.setModelType("SCRIPT");
        child.setCompiledScript("frozenScore");
        child.setModelJson("{\"script\":\"frozenScore\"}");
        RuleDefinitionInputField input = new RuleDefinitionInputField();
        input.setScriptName("frozenScore");
        input.setFieldType("INTEGER");
        child.setInputFields(Collections.singletonList(input));
        snapshot.getNestedRules().add(child);
        RulePublished latest = new RulePublished();
        latest.setDefinitionId(2L); latest.setRuleCode("CHILD"); latest.setVersion(2); latest.setArtifactId(702L);
        latest.setCompiledScript("return 99;"); latest.setModelJson("{\"script\":\"return 99;\"}");
        ArtifactRuntimeSnapshotService.RuntimeSnapshot childSnapshot = new ArtifactRuntimeSnapshotService.RuntimeSnapshot();
        ReflectionTestUtils.setField(childSnapshot, "compiledScript", "return 99;");
        ReflectionTestUtils.setField(invoker, "artifactRuntimeSnapshotService", new ArtifactRuntimeSnapshotService() {
            @Override public RuntimeSnapshot load(Long artifactId, Long definitionId, Long projectId) {
                assertEquals(Long.valueOf(702), artifactId); return childSnapshot;
            }
        });
        RulePublishedMapper forbiddenMapper = (RulePublishedMapper) Proxy.newProxyInstance(
                RulePublishedMapper.class.getClassLoader(),
                new Class<?>[]{RulePublishedMapper.class},
                (proxy, method, args) -> {
                    return latest;
                });
        ReflectionTestUtils.setField(invoker, "publishedMapper", forbiddenMapper);
        ReflectionTestUtils.setField(invoker, "definitionService", new ContextDefinitionService());
        ReflectionTestUtils.setField(invoker, "projectService", new GlobalProjectService());
        ReflectionTestUtils.setField(invoker, "variableSourceResolver", resolver);
        ReflectionTestUtils.setField(invoker, "qlExpressEngine", engine);
        ReflectionTestUtils.setField(invoker, "executionParameterBinder", new ExecutionParameterBinder());
        ReflectionTestUtils.setField(invoker, "functionRegistrar", new FunctionRegistrar());
        RuleDefinition root = new RuleDefinition();
        root.setId(10L);
        root.setProjectId(9L);
        root.setRuleCode("PARENT");
        root.setRuleName("父规则");
        root.setModelType("SCRIPT");
        root.setScope("PROJECT");

        invoker.enterArtifact(root, 9L, "target_project", new LinkedHashMap<String, Object>(),
                Collections.<String, Object>emptyMap(), false, "{}", snapshot);
        try {
            assertEquals(Integer.valueOf(99), invoker.executeRuleById("2"));
            assertTrue(resolver.snapshotCalled);
            assertFalse(resolver.currentCalled);
        } finally {
            invoker.exit();
        }
    }

    /** Explicit published projection for the shared-context and termination behavior tests. */
    private static void installPublishedFixture(RuleRuntimeInvoker invoker) {
        RuleDefinitionService definitions = (RuleDefinitionService) ReflectionTestUtils.getField(invoker, "definitionService");
        RuleDefinition definition = definitions.getById(1L);
        RuleDefinitionContent content = definitions.getContent(definition.getId());
        RulePublished published = new RulePublished();
        published.setDefinitionId(definition.getId()); published.setRuleCode(definition.getRuleCode());
        published.setVersion(1); published.setStatus(1); published.setModelType(definition.getModelType());
        published.setCompiledScript(content.getCompiledScript()); published.setModelJson(content.getModelJson());
        ReflectionTestUtils.setField(invoker, "publishedMapper", Proxy.newProxyInstance(RulePublishedMapper.class.getClassLoader(),
                new Class<?>[]{RulePublishedMapper.class}, (proxy, method, args) -> published));
    }

    private static class TestDefinitionService extends RuleDefinitionService {
        @Override
        public RuleDefinition getById(Serializable id) {
            RuleDefinition definition = new RuleDefinition();
            definition.setId(1L);
            definition.setProjectId(0L);
            definition.setRuleCode("JCZR");
            definition.setStatus(1);
            return definition;
        }

        @Override
        public RuleDefinitionContent getContent(Long definitionId) {
            RuleDefinitionContent content = new RuleDefinitionContent();
            content.setDefinitionId(definitionId);
            content.setCompileStatus(1);
            content.setCompiledScript("age < 18 ? \"MINOR\" : \"PASS\"");
            return content;
        }

        @Override
        public List<RuleDefinitionInputField> listInputFields(Long definitionId) {
            RuleDefinitionInputField age = new RuleDefinitionInputField();
            age.setScriptName("age");
            age.setFieldType("INTEGER");
            return Collections.singletonList(age);
        }
    }

    private static class GlobalProjectService extends RuleProjectService {
        @Override
        public RuleProject getById(Serializable id) {
            return null;
        }
    }

    private static class FrozenChildResolver extends VariableSourceResolver {
        private boolean currentCalled;
        private boolean snapshotCalled;
        private List<RuleVariable> variables;

        @Override
        public Map<String, Object> resolveInto(Long projectId, Map<String, Object> target,
                                               VariableResolveOptions options) {
            currentCalled = true;
            throw new AssertionError("已发布子规则不得读取当前项目变量");
        }

        @Override
        public Map<String, Object> resolveIntoSnapshot(List<RuleVariable> variables,
                                                       List<RuleModel> models,
                                                       List<RuleFunction> functions,
                                                       Map<String, Object> target,
                                                       VariableResolveOptions options) {
            snapshotCalled = true;
            this.variables = variables;
            target.put("frozenScore", 73);
            return target;
        }
    }

    private static class ContextDefinitionService extends RuleDefinitionService {
        @Override
        public RuleDefinition getById(Serializable id) {
            RuleDefinition definition = new RuleDefinition();
            definition.setId(2L);
            definition.setProjectId(0L);
            definition.setRuleCode("CHILD");
            definition.setRuleName("子规则");
            definition.setStatus(1);
            return definition;
        }

        @Override
        public RuleDefinitionContent getContent(Long definitionId) {
            RuleDefinitionContent content = new RuleDefinitionContent();
            content.setDefinitionId(definitionId);
            content.setCompileStatus(1);
            content.setCompiledScript("currentRuleName()");
            return content;
        }

        @Override
        public List<RuleDefinitionInputField> listInputFields(Long definitionId) {
            return Collections.emptyList();
        }
    }

    private static class TerminationOutputDefinitionService extends RuleDefinitionService {
        @Override
        public List<RuleDefinitionOutputField> listOutputFields(Long definitionId) {
            RuleDefinitionOutputField current = new RuleDefinitionOutputField();
            current.setScriptName("currentOutput");
            return Collections.singletonList(current);
        }
    }

    private static class SharedSessionDefinitionService extends RuleDefinitionService {
        @Override
        public RuleDefinition getById(Serializable id) {
            RuleDefinition definition = new RuleDefinition();
            definition.setId(3L);
            definition.setProjectId(0L);
            definition.setRuleCode("CREDIT_CHILD");
            definition.setRuleName("授信额度子规则");
            definition.setModelType("RULE_SET");
            definition.setScope("GLOBAL");
            definition.setStatus(1);
            return definition;
        }

        @Override
        public RuleDefinitionContent getContent(Long definitionId) {
            RuleDefinitionContent content = new RuleDefinitionContent();
            content.setDefinitionId(definitionId);
            content.setCompileStatus(1);
            content.setCompiledScript("CREDIT_AMOUNT = 3000; CREDIT_AMOUNT");
            content.setModelJson("{\"rules\":[{\"ruleCode\":\"CREDIT_CHILD\"}]}");
            return content;
        }

        @Override
        public List<RuleDefinitionInputField> listInputFields(Long definitionId) {
            RuleDefinitionInputField amount = new RuleDefinitionInputField();
            amount.setScriptName("CREDIT_AMOUNT");
            amount.setFieldType("INTEGER");
            return Collections.singletonList(amount);
        }
    }

    private static class NestedSharedOutputDefinitionService extends RuleDefinitionService {
        @Override
        public RuleDefinition getById(Serializable id) {
            RuleDefinition definition = new RuleDefinition();
            definition.setId(6L);
            definition.setProjectId(0L);
            definition.setRuleCode("FACE_RESULT_CHILD");
            definition.setRuleName("人脸核验结论子规则");
            definition.setModelType("RULE_SET");
            definition.setScope("GLOBAL");
            definition.setStatus(1);
            return definition;
        }

        @Override
        public RuleDefinitionContent getContent(Long definitionId) {
            RuleDefinitionContent content = new RuleDefinitionContent();
            content.setDefinitionId(definitionId);
            content.setCompileStatus(1);
            content.setCompiledScript("face_verification_pass = false; "
                    + "setRuntimeValue(\"face_verification_pass\", face_verification_pass); "
                    + "face_verification_reason = \"FACENOX_LIVENESS_FAILED\"; "
                    + "setRuntimeValue(\"face_verification_reason\", face_verification_reason); "
                    + "result = 101; setRuntimeValue(\"result\", result); result");
            return content;
        }

        @Override
        public List<RuleDefinitionInputField> listInputFields(Long definitionId) {
            return Collections.emptyList();
        }
    }

    private static class NestedTerminationDefinitionService extends RuleDefinitionService {
        @Override
        public RuleDefinition getById(Serializable id) {
            RuleDefinition definition = new RuleDefinition();
            definition.setId(4L);
            definition.setProjectId(0L);
            definition.setRuleCode("TERMINATING_CHILD");
            definition.setRuleName("整体终止子规则");
            definition.setModelType("FLOW");
            definition.setScope("GLOBAL");
            definition.setStatus(1);
            return definition;
        }

        @Override
        public RuleDefinitionContent getContent(Long definitionId) {
            RuleDefinitionContent content = new RuleDefinitionContent();
            content.setDefinitionId(definitionId);
            content.setCompileStatus(1);
            content.setCompiledScript("setRuntimeValue(\"decision\", \"STOP\"); "
                    + "terminateAllRules(); "
                    + "setRuntimeValue(\"childAfterEnd\", true)");
            content.setModelJson("{}");
            return content;
        }

        @Override
        public List<RuleDefinitionInputField> listInputFields(Long definitionId) {
            return Collections.emptyList();
        }

        @Override
        public List<RuleDefinitionOutputField> listOutputFields(Long definitionId) {
            RuleDefinitionOutputField decision = new RuleDefinitionOutputField();
            decision.setScriptName("decision");
            RuleDefinitionOutputField notAssigned = new RuleDefinitionOutputField();
            notAssigned.setScriptName("notAssigned");
            return java.util.Arrays.asList(decision, notAssigned);
        }
    }

    private static class CurrentRuleReturnDefinitionService extends RuleDefinitionService {
        @Override
        public RuleDefinition getById(Serializable id) {
            RuleDefinition definition = new RuleDefinition();
            definition.setId(5L);
            definition.setProjectId(0L);
            definition.setRuleCode("RETURNING_CHILD");
            definition.setRuleName("返回子规则");
            definition.setModelType("FLOW");
            definition.setScope("GLOBAL");
            definition.setStatus(1);
            return definition;
        }

        @Override
        public RuleDefinitionContent getContent(Long definitionId) {
            RuleDefinitionContent content = new RuleDefinitionContent();
            content.setDefinitionId(definitionId);
            content.setCompileStatus(1);
            content.setCompiledScript("_result = {\"decision\": \"CHILD\"}; return _result; "
                    + "setRuntimeValue(\"childAfterEnd\", true)");
            return content;
        }

        @Override
        public List<RuleDefinitionInputField> listInputFields(Long definitionId) {
            return Collections.emptyList();
        }
    }

    private static class MappingChildDefinitionService extends RuleDefinitionService {
        @Override
        public RuleDefinition getById(Serializable id) {
            RuleDefinition definition = new RuleDefinition();
            definition.setId(8L);
            definition.setProjectId(0L);
            definition.setRuleCode("MAPPED_CHILD");
            definition.setRuleName("对象映射子规则");
            definition.setModelType("SCRIPT");
            definition.setScope("GLOBAL");
            definition.setStatus(1);
            return definition;
        }

        @Override
        public RuleDefinitionContent getContent(Long definitionId) {
            RuleDefinitionContent content = new RuleDefinitionContent();
            content.setDefinitionId(definitionId);
            content.setCompileStatus(1);
            content.setCompiledScript("request.age");
            content.setModelJson("{\"script\":\"request.age\"}");
            return content;
        }

        @Override
        public List<RuleDefinitionInputField> listInputFields(Long definitionId) {
            RuleDefinitionInputField age = new RuleDefinitionInputField();
            age.setVarId(9L);
            age.setRefType("VARIABLE");
            age.setScriptName("age");
            age.setFieldType("NUMBER");
            return Collections.singletonList(age);
        }
    }

    private static class RecordingChildVariableResolver extends VariableSourceResolver {
        private String ruleTraceIdDuringResolve;

        @Override
        public Map<String, Object> resolveInto(Long projectId, Map<String, Object> target,
                                               VariableResolveOptions options) {
            Object traceId = RuntimeContextBridge.currentRule().get("traceId");
            ruleTraceIdDuringResolve = traceId == null ? null : String.valueOf(traceId);
            Map<String, Object> resolvedCopy = new LinkedHashMap<>(target);
            target.putAll(resolvedCopy);
            return target;
        }
    }

    private static class RequiredNamesRecordingResolver extends VariableSourceResolver {
        private java.util.Set<String> requiredScriptNames;

        @Override
        public Map<String, Object> resolveInto(Long projectId, Map<String, Object> target,
                                               VariableResolveOptions options) {
            requiredScriptNames = options.getRequiredScriptNames();
            return target;
        }
    }

    private static class PassThroughVariableResolver extends VariableSourceResolver {
        @Override
        public Map<String, Object> resolveInto(Long projectId, Map<String, Object> target,
                                               VariableResolveOptions options) {
            return target;
        }
    }
}
