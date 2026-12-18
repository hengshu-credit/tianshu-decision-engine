package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.hengshucredit.rule.core.engine.QLExpressEngine;
import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.server.mapper.RuleFunctionMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.After;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class RuleFunctionServiceTest {
    @Test
    public void globalClientRoutesSameNamedFunctionsByCurrentProjectId() {
        var first = scriptFunction("sameName", "[]", "return 1;");
        var second = scriptFunction("sameName", "[]", "return 2;");
        var shared = scriptFunction("shared", "[]", "return 3;");
        first.setScope("PROJECT"); first.setProjectId(42L);
        second.setScope("PROJECT"); second.setProjectId(77L);
        shared.setScope("GLOBAL"); shared.setProjectId(0L);
        var a = new RuleProject();
        a.setId(42L); a.setProjectCode("New_Code");
        var b = new RuleProject();
        b.setId(77L); b.setProjectCode("new_code");
        var service = new RuleFunctionService();
        ReflectionTestUtils.setField(service, "functionMapper", Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{RuleFunctionMapper.class},
                (proxy, method, args) -> List.of(shared, first, second)));
        var batches = new ArrayList<Object>();
        ReflectionTestUtils.setField(service, "projectMapper", Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{RuleProjectMapper.class}, (proxy, method, args) -> {
                    batches.add(args[0]);
                    return List.of(b, a);
                }));
        var synced = service.listAllEnabled();
        assertEquals("New_Code", synced.get(1).getProjectCode());
        assertEquals("new_code", synced.get(2).getProjectCode());
        org.junit.Assert.assertNull(synced.get(0).getProjectCode());
        assertEquals(List.of(java.util.Set.of(42L, 77L)), batches);
    }

    @Test
    public void signatureImpactPreservesExactTypesAndUsesStableConsumerIds() {
        RuleFunction current = javaFunction("My_Calc", "[{\"name\":\"amount\",\"type\":\"NUMBER\",\"javaType\":\"double\"}]", "sample.Calculator", "calculate");
        current.setId(9007199254740993L); current.setReturnType("NUMBER");
        RuleFunctionService service = serviceWithFunction(current);
        ReflectionTestUtils.setField(service, "lineageService", new RuleLineageService() {
            @Override public List<Map<String,Object>> directReferenceConsumers(String type, Long id) {
                assertEquals("FUNCTION", type); assertEquals(current.getId(), id);
                return List.of(Map.of("id", "RULE:9007199254740994", "type", "RULE", "refId", 9007199254740994L, "label", "审批"));
            }
        });
        RuleFunction proposed = com.alibaba.fastjson.JSON.parseObject(com.alibaba.fastjson.JSON.toJSONString(current), RuleFunction.class);
        proposed.setParamsJson("[{\"name\":\"amount\",\"label\":\"金额\",\"type\":\"NUMBER\",\"javaType\":\"double\"}]");
        assertTrue(service.signatureImpact(proposed).changes().isEmpty());
        proposed.setParamsJson("[{\"name\":\"amount\",\"type\":\"NUMBER\",\"javaType\":\"java.lang.Double\"}]");
        var report = service.signatureImpact(proposed);
        assertEquals(List.of("参数名称、顺序或类型"), report.changes());
        assertTrue(report.beforeSignature().contains("[double]"));
        assertTrue(report.afterSignature().contains("[java.lang.Double]"));
        assertEquals(9007199254740994L, report.consumers().get(0).get("refId"));
        assertEquals("My_Calc", proposed.getFuncCode());
        RuleFunctionService hidden = new RuleFunctionService() { @Override public RuleFunction getById(Long id) { return null; } };
        org.junit.Assert.assertThrows(IllegalArgumentException.class, () -> hidden.signatureImpact(proposed));
    }

    public static class VersionOne { @com.hengshucredit.rule.core.function.ScriptCallable public int value() { return 1; } }
    public static class VersionTwo { @com.hengshucredit.rule.core.function.ScriptCallable public int value() { return 2; } }

    @Test
    public void frozenJavaFunctionVersionsRemainIndependentOnOneEngine() {
        RuleFunction first = javaFunction("versioned", "[]", VersionOne.class.getName(), "value");
        first.setId(77L);
        RuleFunction second = javaFunction("versioned", "[]", VersionTwo.class.getName(), "value");
        second.setId(77L);
        RuleFunctionService service = serviceWithFunction(first);

        assertEquals(1, service.invokeSnapshot(first, List.of()));
        assertEquals(2, service.invokeSnapshot(second, List.of()));
        assertEquals(1, service.invokeSnapshot(first, List.of()));
    }

    @After
    public void clearRuntimeContext() {
        RuntimeContextBridge.clear();
    }

    @Test
    public void testFunctionExecutesScriptFunctionWithContextParams() {
        RuleFunction function = scriptFunction("roundTax", "[{\"name\":\"amount\",\"type\":\"NUMBER\"}]",
                "scaled = amount * 100 + 0.5; return (scaled - scaled % 1) / 100;");
        function.setId(1L);

        RuleFunctionService service = serviceWithFunction(function);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("amount", 12.345);

        Map<String, Object> result = service.testFunction(1L, params);

        assertEquals(true, result.get("success"));
        assertEquals("roundTax", result.get("functionCode"));
        assertEquals(12.35, ((Number) result.get("result")).doubleValue(), 0.000001);
    }

    @Test
    public void testFunctionRejectsInvalidParamName() {
        RuleFunction function = scriptFunction("roundTax", "[{\"name\":\"bad-name\",\"type\":\"NUMBER\"}]",
                "return 1;");
        function.setId(1L);

        RuleFunctionService service = serviceWithFunction(function);

        try {
            service.testFunction(1L, new LinkedHashMap<>());
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("函数参数名"));
            return;
        }
        throw new AssertionError("Expected IllegalArgumentException");
    }

    @Test
    public void upgradedPdoKeepsLegacyNamedSamplesAndValidatesCallsByActualFunctionId() {
        RuleFunction pdo = BuiltinFunctionCatalog.definitions().stream()
                .filter(fn -> "scoreByBadRatePdo".equals(fn.getFuncCode())).findFirst().orElseThrow();
        pdo.setId(86L);
        var service = serviceWithFunction(pdo);
        var oldSample = Map.<String, Object>of("bad_rate", 0.2, "base_score", 600, "base_odds", 2,
                "pdo", 20, "direction", "ASC");
        assertEquals("620.00", service.testFunction(86L, oldSample).get("result").toString());
        assertEquals("580.00", service.invokeSnapshot(pdo, List.of(.2, 600, 2, 20, "DESC")).toString());
        org.junit.Assert.assertNull(service.invokeSnapshot(pdo, List.of(1, 600, 2, 20, "ASC")));
        assertEquals("580.00", service.invokeSnapshot(pdo, Arrays.asList(.1, 600, null, .25, 3, 20, "DESC")).toString());
        org.junit.Assert.assertThrows(IllegalArgumentException.class,
                () -> service.invokeSnapshot(pdo, Arrays.asList(1, 600, null, .25, 3, 20, "DESC")));

        RuleFunction sameCode = javaFunction(pdo.getFuncCode(), pdo.getParamsJson(), "example.CustomPdo", pdo.getImplMethod());
        sameCode.setId(87L); sameCode.setScope("GLOBAL"); sameCode.setProjectId(0L);
        var context = service.compileMetadata(List.of(pdo, sameCode)).context(Map.of(), Map.of());
        assertEquals(pdo.getFuncCode(), context.resolveFunction(86L, 5));
        assertEquals(pdo.getFuncCode(), context.resolveFunction(86L, 7));
        org.junit.Assert.assertThrows(IllegalArgumentException.class, () -> context.resolveFunction(86L, 6));
        org.junit.Assert.assertThrows(IllegalArgumentException.class, () -> context.resolveFunction(87L, 5));
    }

    @Test
    public void testFunctionExecutesCoreJavaJsonFunction() {
        RuleFunction function = javaFunction("jsonSum",
                "[{\"name\":\"json\",\"type\":\"OBJECT\"},{\"name\":\"path\",\"type\":\"STRING\"}]",
                "com.hengshucredit.rule.core.function.DecisionBuiltinFunctions",
                "jsonSum");
        function.setId(2L);

        RuleFunctionService service = serviceWithFunction(function);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("json", sampleJson());
        params.put("path", "$.orders[?(@.status='SUCCESS')].amount");

        Map<String, Object> result = service.testFunction(2L, params);

        assertEquals(true, result.get("success"));
        assertEquals("jsonSum", result.get("functionCode"));
        assertEquals(20.0, ((Number) result.get("result")).doubleValue(), 0.000001);
    }

    @Test
    public void invokeFunctionBindsOrderedArguments() {
        RuleFunction function = scriptFunction("roundTax", "[{\"name\":\"amount\",\"type\":\"NUMBER\"}]",
                "scaled = amount * 100 + 0.5; return (scaled - scaled % 1) / 100;");
        function.setId(1L);
        function.setStatus(1);
        RuleFunctionService service = serviceWithFunction(function);

        Object result = ReflectionTestUtils.invokeMethod(service, "invoke", 1L, Arrays.asList(12.345));

        assertEquals(12.35, ((Number) result).doubleValue(), 0.000001);
    }

    @Test
    public void invokeFunctionInsideRuleDoesNotTreatOuterConstantsAsInnerParameters() {
        RuleFunction function = javaFunction("imageToBase64",
                "[{\"name\":\"image\",\"type\":\"STRING\"},{\"name\":\"timeoutMs\",\"type\":\"NUMBER\"}]",
                "com.hengshucredit.rule.core.function.ImageInputFunctions",
                "imageToBase64");
        function.setId(2L);
        function.setStatus(1);
        RuleFunctionService service = serviceWithFunction(function);
        RuntimeContextBridge.registerConstant("NULL_NUMBER", null);

        Object result = ReflectionTestUtils.invokeMethod(service, "invoke", 2L,
                Arrays.asList("AQID", 10000d));

        assertEquals("AQID", result);
        try {
            RuntimeContextBridge.setValue("NULL_NUMBER", 1);
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("NULL_NUMBER"));
            return;
        }
        throw new AssertionError("Expected outer constant protection to remain active");
    }

    @Test
    public void invokeFunctionRejectsArgumentCountAndDisabledFunction() {
        RuleFunction function = scriptFunction("roundTax", "[{\"name\":\"amount\",\"type\":\"NUMBER\"}]", "return amount;");
        function.setId(1L);
        function.setStatus(1);
        RuleFunctionService service = serviceWithFunction(function);
        try {
            ReflectionTestUtils.invokeMethod(service, "invoke", 1L, Arrays.asList(1, 2));
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("参数数量"));
        }

        function.setStatus(0);
        try {
            ReflectionTestUtils.invokeMethod(service, "invoke", 1L, Arrays.asList(1));
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("停用"));
            return;
        }
        throw new AssertionError("Expected disabled function error");
    }

    @Test
    @SuppressWarnings("unchecked")
    public void managementPagesOrderByLatestUpdateThenId() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), ""), RuleFunction.class);
        List<String> sqlSegments = new ArrayList<>();
        RuleFunctionMapper mapper = (RuleFunctionMapper) Proxy.newProxyInstance(
                RuleFunctionMapper.class.getClassLoader(), new Class<?>[]{RuleFunctionMapper.class},
                (proxy, method, args) -> {
                    if ("selectPage".equals(method.getName())) {
                        sqlSegments.add(((LambdaQueryWrapper<RuleFunction>) args[1]).getSqlSegment());
                        return args[0];
                    }
                    return null;
                });
        RuleFunctionService service = new RuleFunctionService();
        ReflectionTestUtils.setField(service, "functionMapper", mapper);

        service.pageByProject(null, 1, 10, null, null, null, null, null, null);
        service.pageAll(1, 10, null, null, null, null, null, null, null);

        assertEquals(2, sqlSegments.size());
        for (String sqlSegment : sqlSegments) {
            assertLatestUpdateOrder(sqlSegment);
        }
    }

    private static RuleFunctionService serviceWithFunction(RuleFunction function) {
        RuleFunctionService service = new RuleFunctionService() {
            @Override
            public RuleFunction getById(Long id) {
                return function.getId().equals(id) ? function : null;
            }
        };
        ReflectionTestUtils.setField(service, "qlExpressEngine", new QLExpressEngine());
        ReflectionTestUtils.setField(service, "functionRegistrar", new FunctionRegistrar());
        return service;
    }

    private static RuleFunction scriptFunction(String funcCode, String paramsJson, String implScript) {
        RuleFunction function = new RuleFunction();
        function.setFuncCode(funcCode);
        function.setFuncName(funcCode);
        function.setImplType("SCRIPT");
        function.setParamsJson(paramsJson);
        function.setImplScript(implScript);
        return function;
    }

    private static RuleFunction javaFunction(String funcCode, String paramsJson, String implClass, String implMethod) {
        RuleFunction function = new RuleFunction();
        function.setFuncCode(funcCode);
        function.setFuncName(funcCode);
        function.setImplType("JAVA");
        function.setParamsJson(paramsJson);
        function.setImplClass(implClass);
        function.setImplMethod(implMethod);
        return function;
    }

    private static Map<String, Object> sampleJson() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("orders", Arrays.asList(
                order("SUCCESS", 12.5),
                order("FAIL", 3.0),
                order("SUCCESS", 7.5)
        ));
        return root;
    }

    private static Map<String, Object> order(String status, double amount) {
        Map<String, Object> order = new LinkedHashMap<>();
        order.put("status", status);
        order.put("amount", amount);
        return order;
    }

    private static void assertLatestUpdateOrder(String sqlSegment) {
        String normalized = sqlSegment.replace("`", "").replace(" ", "").toLowerCase();
        assertTrue(sqlSegment, normalized.contains("orderbyupdate_timedesc,iddesc")
                || normalized.contains("orderbyupdatetimedesc,iddesc"));
    }
}
