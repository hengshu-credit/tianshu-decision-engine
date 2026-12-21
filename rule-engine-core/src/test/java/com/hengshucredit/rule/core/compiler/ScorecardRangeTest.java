package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.core.engine.QLExpressEngine;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class ScorecardRangeTest {
    private final QLExpressEngine engine = new QLExpressEngine();
    private final List<RuleCompiler> compilers = List.of(new ScorecardCompiler(), new AdvancedScorecardCompiler());
    private final VarContext context = new VarContext(Map.of(), Map.of(), Map.of("VARIABLE:42", "cutoff"));
    private static final String FIELD = """
            {"kind":"REFERENCE","refId":42,"refType":"VARIABLE","code":"oldCutoff","valueType":"DECIMAL"}
            """;

    private String model(String score, String rows) {
        return """
                {"initialScore":%s,"resultVar":{"varCode":"total"},"levelVar":{"varCode":"grade"},"thresholds":[%s]}
                """.formatted(score, rows);
    }

    private Map<?, ?> execute(RuleCompiler compiler, String json, Number cutoff) {
        var compiled = compiler.compile(json, context);
        assertTrue(compiled.getErrorMessage(), compiled.isSuccess());
        assertFalse(compiled.getCompiledScript().contains("oldCutoff"));
        Map<String,Object> params = new HashMap<>();
        params.put("cutoff", cutoff);
        var executed = engine.execute(compiled.getCompiledScript(), params);
        assertTrue(executed.getErrorMessage(), executed.isSuccess());
        return (Map<?,?>) executed.getResult();
    }

    @Test
    public void negativeAndOpenClosedAndUnboundedRanges() {
        for (var compiler : compilers) {
            for (String boundary : List.of("[]", "[)", "(]", "()")) {
                String row = """
                        {"min":-2.5,"max":-1,"rangeBoundary":"%s","result":"A"}
                        """.formatted(boundary);
                assertEquals(boundary.startsWith("[") ? "A" : "未知", execute(compiler, model("-2.5",row),null).get("grade"));
                assertEquals(boundary.endsWith("]") ? "A" : "未知", execute(compiler, model("-1",row),null).get("grade"));
            }
            String ranges = """
                    {"minInfinite":true,"max":-2,"rangeBoundary":"(]","result":"A"},
                    {"min":-2,"maxInfinite":true,"rangeBoundary":"()","result":"B"}
                    """;
            assertEquals("A", execute(compiler,model("-2", ranges),null).get("grade"));
            assertEquals("B", execute(compiler,model("50000", ranges),null).get("grade"));
            assertEquals("A", execute(compiler,model("-9000", ranges),null).get("grade"));
        }
    }

    @Test
    public void dynamicBoundsReadByIdAndNullDoesNotMeanInfinity() {
        String rows = """
                {"minInfinite":true,"maxOperand":%s,"result":"LOW"},
                {"minOperand":%s,"maxInfinite":true,"result":"HIGH"},
                {"operator":"is_null","nullOperand":%s,"result":"ABSENT"}
                """.formatted(FIELD, FIELD, FIELD);
        for (var compiler : compilers) {
            assertEquals("LOW", execute(compiler,model("-5",rows),-4).get("grade"));
            assertEquals("HIGH", execute(compiler,model("-5",rows),-5).get("grade"));
            assertEquals("ABSENT", execute(compiler,model("-5",rows),null).get("grade"));
            assertEquals("未知", execute(compiler,model("-5",rows.replace("is_null","not_null")),null).get("grade"));
            String test = """
                    {"operator":"is_null","result":"NULL"},{"operator":"not_null","result":"NUMBER"}
                    """;
            assertEquals("NUMBER",execute(compiler,model("0",test),null).get("grade"));
        }
    }

    @Test
    public void invalidAndOverlappingBoundsFailBeforeExecution() {
        for (var compiler : compilers) {
            for (String rows : List.of(
                    "{'min':1}", "{'min':1,'max':0}", "{'min':1,'max':1}", "{'min':0,'max':2,'rangeBoundary':'??'}",
                    "{'minInfinite':true,'max':0,'rangeBoundary':'(]'},{'min':0,'maxInfinite':true}",
                    "{'minInfinite':true,'maxInfinite':true},{'min':2,'max':3}",
                    "{'minOperand':" + FIELD.replace("DECIMAL","STRING") + ",'maxInfinite':true}",
                    "{'minOperand':{'kind':'LITERAL','valueType':'NUMBER','value':'bad'},'max':10}")) {
                var result = compiler.compile(model("0",rows),context);
                assertFalse(rows,result.isSuccess());
            }
        }
    }

    @Test
    public void fractionalContributionsAccumulateAtTheBoundary() {
        var card = JSON.parseObject(model("0","{'min':0.3,'max':0.3,'rangeBoundary':'[]','result':'A'}"));
        card.put("scoreItems",JSON.parseArray("[{'condition':'true','score':1,'weight':0.1},{'condition':'true','score':2,'weight':0.1}]"));
        assertEquals("A",execute(new ScorecardCompiler(),card.toJSONString(),null).get("grade"));
    }

    @Test
    public void equalDecimalWeightsDoNotMoveTheGrade() {
        var card = JSON.parseObject(model("0","{'min':49,'max':49,'rangeBoundary':'[]','result':'A'}"));
        card.put("dimensionGroups", JSON.parseArray("[{'weight':0.7,'dimensions':[{'weight':0.7,'rules':[{'score':100}]}]}]"));
        assertEquals("A",execute(new AdvancedScorecardCompiler(),card.toJSONString(),null).get("grade"));
    }
}
