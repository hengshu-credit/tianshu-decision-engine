package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.compiler.CompileResult;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import com.hengshucredit.rule.server.mapper.RuleDefinitionContentMapper;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.Serializable;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.*;

public class RuleCompileServiceTest {

    @Test
    public void invalidVersionStopsAllCompilePathsBeforeWorkspaceWrite() {
        RuleDefinitionContent content = new RuleDefinitionContent();
        content.setModelJson("{\"script\":\"return 1;\"}");
        content.setCompiledScript("return 0;");
        content.setCompileStatus(1);
        RuleCompileService service = new RuleCompileService() {
            @Override protected void requireLocalWorkspace(RuleDefinition definition, RuleDefinitionContent stored) {
                assertSame(content, stored);
            }
        };
        ReflectionTestUtils.setField(service, "definitionService", new RuleDefinitionService() {
            @Override public RuleDefinition getById(Serializable id) {
                RuleDefinition definition = new RuleDefinition();
                definition.setId(7L);
                definition.setProjectId(3L);
                definition.setModelType("SCRIPT");
                return definition;
            }
            @Override public RuleDefinitionContent getContent(Long id) { return content; }
        });
        ReflectionTestUtils.setField(service, "ruleCallCycleService", new RuleCallCycleService() {
            @Override public String validateNoCycle(Long id, String model) { return null; }
        });
        ReflectionTestUtils.setField(service, "resourceVersions", new ResourceVersionService() {
            @Override public void validate(Object tree, Long projectId) {
                assertEquals(Long.valueOf(3), projectId);
                assertEquals("return 1;", ((Map<?, ?>) tree).get("script"));
                throw new IllegalArgumentException("固定版本已不可用");
            }
        });
        ReflectionTestUtils.setField(service, "contentMapper", Proxy.newProxyInstance(
                RuleDefinitionContentMapper.class.getClassLoader(), new Class<?>[]{RuleDefinitionContentMapper.class},
                (proxy, method, args) -> { throw new AssertionError("前置校验失败不得回写工作区"); }));

        for (CompileResult result : Arrays.asList(service.compile(7L),
                service.compilePreview(7L, content.getModelJson(), null),
                service.compileSyntaxPreview(7L, content.getModelJson(), "SCRIPT"))) {
            assertFalse(result.isSuccess());
            assertEquals("固定版本已不可用", result.getErrorMessage());
        }
        assertEquals(Integer.valueOf(1), content.getCompileStatus());
        assertEquals("return 0;", content.getCompiledScript());
    }

    @Test
    public void syntaxPreviewSeparatesCyclePolicyAndDoesNotExecuteScript() {
        RuleCompileService service = expressionService(true);
        ReflectionTestUtils.setField(service, "ruleCallCycleService", new RuleCallCycleService() {
            @Override public String validateNoCycle(Long id, String model) { return "RULE_CALL_CYCLE: cycle"; }
        });
        String payload = "{\"script\":\"return 42;\"}";
        assertFalse(service.compilePreview(7L, payload, "SCRIPT").isSuccess());
        CompileResult syntax = service.compileSyntaxPreview(7L, payload, "SCRIPT");
        assertTrue(syntax.getErrorMessage(), syntax.isSuccess());
        assertEquals("return 42;", syntax.getCompiledScript());
        assertFalse(service.compileSyntaxPreview(7L, "{\"script\":\"return {\"}", "SCRIPT").isSuccess());
        CompileSideEffectProbe probe = new CompileSideEffectProbe();
        com.hengshucredit.rule.core.engine.QLExpressEngineFactory.getInstance()
                .addFunctionOfServiceMethod("__designerCompileProbe", probe, "invoke", new Class<?>[]{});
        CompileResult withAction = service.compileSyntaxPreview(7L,
                "{\"script\":\"return __designerCompileProbe();\"}", "SCRIPT");
        assertTrue(withAction.getErrorMessage(), withAction.isSuccess());
        assertEquals(0, probe.calls);
    }

    public static class CompileSideEffectProbe {
        int calls;
        public int invoke() { return ++calls; }
    }

    @Test
    public void previewCompilationRejectsBlankModelJson() {
        RuleCompileService service = new RuleCompileService();
        ReflectionTestUtils.setField(service, "definitionService", new RuleDefinitionService() {
            @Override
            public RuleDefinition getById(Serializable id) {
                RuleDefinition definition = new RuleDefinition();
                definition.setId(10L);
                definition.setProjectId(1L);
                definition.setModelType("SCRIPT");
                return definition;
            }
        });

        CompileResult result = service.compilePreview(10L, "  ", "SCRIPT");

        assertFalse(result.isSuccess());
    }

    @Test
    public void expressionCompilationUsesStableReferencesWithoutReadingOrUpdatingRuleContent() {
        RuleCompileService service = expressionService(true);
        Map<String, Object> operand = operation(
                reference(9L, "VARIABLE", "age"),
                "+",
                function(31L, "oldProjectRisk", reference(10L, "VARIABLE", "score")));

        CompileResult result = service.compileExpression(7L, operand);

        assertTrue(result.getErrorMessage(), result.isSuccess());
        assertEquals("(current_age + projectRisk(current_score))", result.getCompiledScript());
        assertEquals("QLEXPRESS", result.getCompiledType());
    }

    @Test
    public void expressionCompilationRejectsMissingOrStaleManagedReferences() {
        RuleCompileService service = expressionService(true);

        assertFalse(service.compileExpression(7L, Collections.<String, Object>emptyMap()).isSuccess());
        assertFalse(service.compileExpression(7L, reference(999L, "VARIABLE", "age")).isSuccess());
        assertFalse(service.compileExpression(7L, function(999L, "missing", reference(9L, "VARIABLE", "age"))).isSuccess());
        assertFalse(service.compileExpression(7L, function(31L, "projectRisk",
                reference(9L, "VARIABLE", "age"), reference(10L, "VARIABLE", "score"))).isSuccess());
        assertFalse(expressionService(false).compileExpression(7L, reference(9L, "VARIABLE", "age")).isSuccess());
    }

    @Test public void nativeFunctionExpressionRetainsSelectedIdWithoutRewritingDisplayCode() {
        var result = expressionService(true, true).compileExpression(7L, function(31L, "oldProjectRisk", reference(9L, "VARIABLE", "age")));
        assertTrue(result.getErrorMessage(), result.isSuccess());
        assertEquals("invokeFunctionById(\"31\", current_age)", result.getCompiledScript());
    }

    private RuleCompileService expressionService(final boolean definitionExists) {
        return expressionService(definitionExists, false);
    }

    private RuleCompileService expressionService(final boolean definitionExists, boolean nativeFunctions) {
        RuleCompileService service = new RuleCompileService();
        ReflectionTestUtils.setField(service, "definitionService", new RuleDefinitionService() {
            @Override
            public RuleDefinition getById(Serializable id) {
                if (!definitionExists) return null;
                RuleDefinition definition = new RuleDefinition();
                definition.setId(7L);
                definition.setProjectId(1L);
                return definition;
            }

            @Override
            public com.hengshucredit.rule.model.entity.RuleDefinitionContent getContent(Long definitionId) {
                throw new AssertionError("表达式编译不应读取或修改规则内容");
            }
        });
        ReflectionTestUtils.setField(service, "variableService", new RuleVariableService() {
            @Override
            public Map<String, String> buildRefScriptNameMap(Long projectId) {
                Map<String, String> values = new LinkedHashMap<>();
                values.put("VARIABLE:9", "current_age");
                values.put("VARIABLE:10", "current_score");
                return values;
            }

            @Override
            public Map<Long, String> buildRefConstantExpressionMap(Long projectId) {
                return Collections.emptyMap();
            }
        });
        ReflectionTestUtils.setField(service, "functionService", new RuleFunctionService() {
            @Override
            public java.util.List<com.hengshucredit.rule.model.entity.RuleFunction> listByProject(Long projectId) {
                var function = new com.hengshucredit.rule.model.entity.RuleFunction();
                function.setId(31L); function.setFuncCode("projectRisk");
                function.setParamsJson("[{\"name\":\"value\",\"type\":\"NUMBER\"}]");
                function.setImplType(nativeFunctions ? "JAVA" : "QLEXPRESS");
                return java.util.List.of(function);
            }
        });
        return service;
    }

    private Map<String, Object> reference(Long id, String refType, String code) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("kind", "REFERENCE");
        value.put("refId", id);
        value.put("refType", refType);
        value.put("code", code);
        return value;
    }

    @SafeVarargs
    private final Map<String, Object> function(Long id, String code, Map<String, Object>... args) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("kind", "FUNCTION");
        value.put("functionId", id);
        value.put("functionCode", code);
        value.put("args", Arrays.asList(args));
        return value;
    }

    private Map<String, Object> operation(Map<String, Object> left, String operator, Map<String, Object> right) {
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("operand", left);
        Map<String, Object> second = new LinkedHashMap<>();
        second.put("operator", operator);
        second.put("operand", right);
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("kind", "OPERATION");
        value.put("terms", Arrays.asList(first, second));
        return value;
    }
}
