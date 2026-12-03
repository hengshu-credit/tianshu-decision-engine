package com.hengshucredit.rule.core.compiler;

import com.hengshucredit.rule.core.engine.QLExpressEngine;
import com.hengshucredit.rule.model.dto.RuleResult;
import org.junit.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ScriptPassthroughCompilerTest {

    @Test
    public void sameLineAssignmentsAreReturnedWithoutRegexLineAssumptions() {
        CompileResult result = new ScriptPassthroughCompiler()
                .compile("{\"script\":\"a = input.a; b = input.b;\"}");

        assertTrue(result.getErrorMessage(), result.isSuccess());
        assertTrue(result.getCompiledScript().contains("\"a\": a"));
        assertTrue(result.getCompiledScript().contains("\"b\": b"));
    }

    @Test
    public void invalidQlReturnsQlParseError() {
        CompileResult result = new ScriptPassthroughCompiler()
                .compile("{\"script\":\"_result = {\"}");

        assertFalse(result.isSuccess());
        assertTrue(result.getErrorMessage().contains("QL_PARSE_ERROR"));
    }

    @Test
    public void rawInvalidQlReturnsQlParseErrorInsteadOfThrowing() {
        CompileResult result;
        try {
            result = new ScriptPassthroughCompiler().compile("_result = {");
        } catch (RuntimeException error) {
            fail("原始非法 QL 不应抛出异常: " + error.getMessage());
            return;
        }

        assertFalse(result.isSuccess());
        assertTrue(result.getErrorMessage().contains("QL_PARSE_ERROR"));
    }

    @Test
    public void scriptAssignmentsAreReturnedAsResultMapWhenResultIsNotExplicit() {
        CompileResult compileResult = new ScriptPassthroughCompiler().compile(
                "{\"script\":\"taxAmount = amount * rate\\nfinalAmount = amount + taxAmount\"}");

        assertTrue(compileResult.getErrorMessage(), compileResult.isSuccess());
        assertTrue(compileResult.getCompiledScript().contains("\"taxAmount\": taxAmount"));
        assertTrue(compileResult.getCompiledScript().contains("\"finalAmount\": finalAmount"));

        RuleResult result = new QLExpressEngine().execute(
                compileResult.getCompiledScript(),
                new java.util.LinkedHashMap<String, Object>() {{
                    put("amount", 100);
                    put("rate", 0.13);
                }});

        assertTrue(result.getErrorMessage(), result.isSuccess());
        Map<?, ?> output = (Map<?, ?>) result.getResult();
        assertEquals(13.0, ((Number) output.get("taxAmount")).doubleValue(), 0.000001);
        assertEquals(113.0, ((Number) output.get("finalAmount")).doubleValue(), 0.000001);
    }

    @Test
    public void explicitResultIsKeptUnchanged() {
        String script = "score = 1\n_result = {\"score\": score}\n_result";

        CompileResult compileResult = new ScriptPassthroughCompiler().compile(script);

        assertTrue(compileResult.isSuccess());
        assertEquals(script, compileResult.getCompiledScript());
    }

    @Test
    public void referencedConstantsAreInlinedByStableIdWithoutChangingStringsOrComments() {
        String model = "{\"script\":\"value = EMPTY_STRING\\ntext = \\\"EMPTY_STRING\\\"\\n// EMPTY_STRING\","
                + "\"scriptVarRefs\":[{\"refCode\":\"EMPTY_STRING\",\"varId\":8,\"refType\":\"CONSTANT\"}]}";
        VarContext context = new VarContext(Collections.<Long, String>emptyMap(),
                Collections.<String, String>emptyMap(), Collections.<String, String>emptyMap(),
                Collections.singletonMap(8L, "''"));

        CompileResult compileResult = new ScriptPassthroughCompiler().compile(model, context);

        assertTrue(compileResult.getErrorMessage(), compileResult.isSuccess());
        assertTrue(compileResult.getCompiledScript().contains("value = ''"));
        assertTrue(compileResult.getCompiledScript().contains("text = \"EMPTY_STRING\""));
        assertTrue(compileResult.getCompiledScript().contains("// EMPTY_STRING"));
    }

    @Test
    public void inlinesConstantReadsWithoutChangingMemberPathsOrFunctionNames() {
        String script = """
                label = "🐱 RATE";
                total = RATE + row. /* RATE */ RATE + row['RATE'] + RATE();
                """;
        String model = com.alibaba.fastjson.JSON.toJSONString(Map.of("script", script, "scriptVarRefs",
                java.util.List.of(Map.of("refCode", "RATE", "varId", 8, "refType", "CONSTANT"))));
        var context = new VarContext(Map.of(), Map.of(), Map.of(), Map.of(8L, "3"));
        var compiled = new ScriptPassthroughCompiler().compile(model, context);
        assertTrue(compiled.getErrorMessage(), compiled.isSuccess());
        QLExpressEngine engine = new QLExpressEngine();
        engine.getRunner().addFunction("RATE", (state, args) -> 2);
        var execution = engine.execute(compiled.getCompiledScript(),
                new java.util.LinkedHashMap<>(Map.of("row", Map.of("RATE", 7))));
        assertTrue(execution.getErrorMessage(), execution.isSuccess());
        assertEquals(Map.of("label", "🐱 RATE", "total", 19), execution.getResult());
    }

    @Test
    public void missingReferencedConstantFailsInsteadOfFallingBackToRawJson() {
        String model = "{\"script\":\"value = EMPTY_STRING\","
                + "\"scriptVarRefs\":[{\"refCode\":\"EMPTY_STRING\",\"varId\":99,\"refType\":\"CONSTANT\"}]}";
        VarContext context = new VarContext(Collections.<Long, String>emptyMap(),
                Collections.<String, String>emptyMap(), Collections.<String, String>emptyMap(),
                Collections.<Long, String>emptyMap());

        CompileResult compileResult = new ScriptPassthroughCompiler().compile(model, context);

        assertTrue(!compileResult.isSuccess());
        assertTrue(compileResult.getErrorMessage().contains("99"));
    }

    @Test
    public void blendCalcScriptExecutesWithTraceAndReturnsAssignedOutputs() {
        String script = "{\"script\":\"// 混业场景组合计费脚本\\n"
                + "if (taxpayerQualification == \\\"小规模纳税人\\\") {\\n"
                + "    multiDimRate = 0.03\\n"
                + "    excludingTaxAmount = billingAmount / (1 + multiDimRate)\\n"
                + "    taxAmount = roundTax(excludingTaxAmount * multiDimRate)\\n"
                + "} else {\\n"
                + "    basicAmount = billingAmount * basicServiceRatio\\n"
                + "    basicExcludingTax = basicAmount / (1 + 0.09)\\n"
                + "    basicTax = basicExcludingTax * 0.09\\n"
                + "    vasAmount = billingAmount * vasServiceRatio\\n"
                + "    vasExcludingTax = vasAmount / (1 + 0.06)\\n"
                + "    vasTax = vasExcludingTax * 0.06\\n"
                + "    excludingTaxAmount = roundTax(basicExcludingTax + vasExcludingTax)\\n"
                + "    taxAmount = roundTax(basicTax + vasTax)\\n"
                + "    if (excludingTaxAmount > 0) {\\n"
                + "        multiDimRate = roundTax(taxAmount / excludingTaxAmount)\\n"
                + "    } else {\\n"
                + "        multiDimRate = 0\\n"
                + "    }\\n"
                + "}\\n"
                + "finalAmount = billingAmount\\n"
                + "netAmount = excludingTaxAmount\\n"
                + "vatAmount = taxAmount\"}";

        CompileResult compileResult = new ScriptPassthroughCompiler().compile(script);

        assertTrue(compileResult.getErrorMessage(), compileResult.isSuccess());
        assertTrue(compileResult.getCompiledScript().contains("\"finalAmount\": finalAmount"));
        assertTrue(compileResult.getCompiledScript().contains("\"netAmount\": netAmount"));
        assertTrue(compileResult.getCompiledScript().contains("\"vatAmount\": vatAmount"));

        QLExpressEngine engine = new QLExpressEngine();
        RoundFunctions funcs = new RoundFunctions();
        engine.getRunner().addFunctionOfServiceMethod("roundTax", funcs, "roundTax", new Class<?>[]{Object.class});

        Map<String, Object> context = new HashMap<>();
        context.put("taxpayerQualification", "一般纳税人");
        context.put("billingAmount", 100000);
        context.put("basicServiceRatio", 0.6);
        context.put("vasServiceRatio", 0.4);

        RuleResult result = engine.execute(compileResult.getCompiledScript(), context, true);

        assertTrue(result.getErrorMessage(), result.isSuccess());
        Map<?, ?> output = (Map<?, ?>) result.getResult();
        assertEquals(100000.0, ((Number) output.get("finalAmount")).doubleValue(), 0.000001);
        assertEquals(92781.72, ((Number) output.get("netAmount")).doubleValue(), 0.000001);
        assertEquals(7218.28, ((Number) output.get("vatAmount")).doubleValue(), 0.000001);
    }

    public static class RoundFunctions {
        public double roundTax(Object amount) {
            return new BigDecimal(String.valueOf(amount))
                    .setScale(2, RoundingMode.HALF_UP)
                    .doubleValue();
        }
    }
}
