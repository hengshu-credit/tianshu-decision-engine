package com.hengshucredit.rule.core.compiler;

import com.hengshucredit.rule.core.engine.QLExpressEngine;
import com.hengshucredit.rule.model.dto.RuleResult;
import org.junit.Before;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ScorecardCompilerTest {

    private ScorecardCompiler compiler;
    private QLExpressEngine engine;

    @Before
    public void setUp() {
        compiler = new ScorecardCompiler();
        engine = new QLExpressEngine();
    }

    @Test
    public void emptyExplicitOutputIsReportedAtTheScoreFieldBeforeScriptGeneration() {
        CompileResult result=compiler.compile("{\"resultVar\":{\"varCode\":\"\",\"operand\":null},\"scoreItems\":[]}");
        assertFalse(result.isSuccess());
        assertEquals("$.resultVar",result.getErrorPath());
        assertNull(result.getCompiledScript());
    }

    @Test
    public void test结构化条件优先于旧Condition文本并使用VarContext() {
        Map<Long, String> varIdMap = new LinkedHashMap<>();
        varIdMap.put(32L, "applicant.version");
        varIdMap.put(33L, "testResult");
        Map<String, String> refMap = new LinkedHashMap<>();
        refMap.put("VARIABLE:32", "applicant.version");
        refMap.put("VARIABLE:33", "testResult");
        VarContext ctx = new VarContext(varIdMap, new LinkedHashMap<String, String>(), refMap);

        CompileResult result = compiler.compile("{\n" +
                "  \"initialScore\": 2,\n" +
                "  \"scoreItems\": [{\n" +
                "    \"condVar\": \"version\",\n" +
                "    \"condOperator\": \">=\",\n" +
                "    \"condValue\": \"10\",\n" +
                "    \"condVarType\": \"NUMBER\",\n" +
                "    \"condition\": \"oldVersion >= 10\",\n" +
                "    \"score\": 1,\n" +
                "    \"weight\": 1,\n" +
                "    \"_varId\": 32,\n" +
                "    \"_refType\": \"VARIABLE\"\n" +
                "  }],\n" +
                "  \"resultVar\": {\"varCode\":\"resultCode\", \"_varId\":33, \"_refType\":\"VARIABLE\", \"varType\":\"NUMBER\"}\n" +
                "}", ctx);

        assertTrue(result.getErrorMessage(), result.isSuccess());
        String script = result.getCompiledScript();
        assertTrue(script.contains("applicant.version >= 10"));
        assertTrue(script.contains("testResult = testResult + 1.0"));
        assertFalse(script.contains("oldVersion"));
        assertFalse(script.contains("resultCode"));
    }

    @Test
    public void test字符串条件值会按变量类型加引号并可执行() {
        CompileResult compileResult = compiler.compile("{\n" +
                "  \"initialScore\": 0,\n" +
                "  \"scoreItems\": [{\n" +
                "    \"condVar\": \"customerType\",\n" +
                "    \"condOperator\": \"==\",\n" +
                "    \"condValue\": \"VIP\",\n" +
                "    \"condVarType\": \"STRING\",\n" +
                "    \"score\": 10,\n" +
                "    \"weight\": 1\n" +
                "  }],\n" +
                "  \"resultVar\": {\"varCode\":\"score\", \"varType\":\"NUMBER\"}\n" +
                "}");

        assertTrue(compileResult.getErrorMessage(), compileResult.isSuccess());
        assertTrue(compileResult.getCompiledScript().contains("customerType == \"VIP\""));

        Map<String, Object> context = new LinkedHashMap<>();
        context.put("customerType", "VIP");
        RuleResult result = engine.execute(compileResult.getCompiledScript(), context);

        assertTrue(result.getErrorMessage(), result.isSuccess());
        Map<?, ?> output = (Map<?, ?>) result.getResult();
        assertEquals(10.0, ((Number) output.get("score")).doubleValue(), 0.000001);
    }

    @Test
    public void test统一操作数支持路径条件字段引用值和等级结果() {
        CompileResult result = compiler.compile("{"
                + "\"initialScore\":0,"
                + "\"resultVar\":{\"operand\":{\"kind\":\"PATH\",\"value\":\"decision.score\",\"code\":\"decision.score\"}},"
                + "\"scoreItems\":[{"
                + "\"leftOperand\":{\"kind\":\"PATH\",\"value\":\"request.age\",\"code\":\"request.age\",\"valueType\":\"NUMBER\"},"
                + "\"condOperator\":\">=\","
                + "\"rightOperand\":{\"kind\":\"REFERENCE\",\"refId\":1,\"refType\":\"VARIABLE\",\"value\":\"adultAge\",\"code\":\"adultAge\",\"valueType\":\"NUMBER\"},"
                + "\"score\":10,\"weight\":1}],"
                + "\"levelVar\":{\"varCode\":\"riskLevel\"},"
                + "\"thresholds\":[{\"min\":10,\"max\":20,\"resultOperand\":{\"kind\":\"REFERENCE\",\"refId\":2,\"refType\":\"VARIABLE\",\"value\":\"passLevel\",\"code\":\"passLevel\"}}]}"
        );

        assertTrue(result.getErrorMessage(), result.isSuccess());
        assertTrue(result.getCompiledScript().contains("request.age >= adultAge"));
        assertTrue(result.getCompiledScript().contains("decision.score = decision.score + 10.0"));
        assertTrue(result.getCompiledScript().contains("riskLevel = passLevel"));
    }

    @Test
    public void thresholdsUseLeftClosedRightOpenBoundaryAtSharedEndpoint() {
        CompileResult compileResult = compiler.compile(thresholdModel("0", "250", "250", "350"));

        assertTrue(compileResult.getErrorMessage(), compileResult.isSuccess());
        RuleResult result = engine.execute(compileResult.getCompiledScript(), new LinkedHashMap<String, Object>());

        assertTrue(result.getErrorMessage(), result.isSuccess());
        assertEquals("HIGH", ((Map<?, ?>) result.getResult()).get("riskLevel"));
    }

    @Test
    public void rejectsOverlappingThresholds() {
        CompileResult result = compiler.compile(thresholdModel("0", "250", "200", "350"));

        assertFalse(result.isSuccess());
        assertTrue(result.getErrorMessage().contains("重叠"));
    }

    private String thresholdModel(String firstMin, String firstMax, String secondMin, String secondMax) {
        return "{"
                + "\"initialScore\":250,\"resultVar\":{\"varCode\":\"score\",\"varType\":\"NUMBER\"},"
                + "\"thresholds\":[{\"min\":" + firstMin + ",\"max\":" + firstMax + ",\"result\":\"LOW\",\"resultVar\":\"riskLevel\"},"
                + "{\"min\":" + secondMin + ",\"max\":" + secondMax + ",\"result\":\"HIGH\",\"resultVar\":\"riskLevel\"}]}";
    }
}
