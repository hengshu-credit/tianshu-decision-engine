package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.core.engine.QLExpressEngine;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class AdvancedScorecardTreeTest {
    private final VarContext context = new VarContext(Map.of(), Map.of(), Map.of(
            "VARIABLE:1", "age", "VARIABLE:2", "income", "VARIABLE:3", "part", "DATA_OBJECT:1", "customer.limit"));
    private final AdvancedScorecardCompiler compiler = new AdvancedScorecardCompiler();

    private JSONObject model() {
        return JSON.parseObject("""
                {"initialScore":100,"resultVar":{"varCode":"total"},"dimensionGroups":[{"weight":0.5,"dimensions":[
                {"subScoreOperand":{"kind":"REFERENCE","refType":"VARIABLE","refId":3,"code":"oldPart","valueType":"NUMBER"},"rules":[
                 {"score":20,"conditionRoot":{"type":"group","op":"AND","children":[
                   {"type":"leaf","leftOperand":{"kind":"REFERENCE","refType":"VARIABLE","refId":1,"code":"oldAge","valueType":"NUMBER"},
                    "operator":">=","rightOperand":{"kind":"LITERAL","valueType":"NUMBER","value":18}},
                   {"type":"group","op":"OR","children":[
                    {"type":"leaf","leftOperand":{"kind":"REFERENCE","refType":"VARIABLE","refId":2,"code":"oldIncome","valueType":"NUMBER"},
                     "operator":">","rightOperand":{"kind":"LITERAL","valueType":"NUMBER","value":5000}},
                    {"type":"leaf","leftOperand":{"kind":"REFERENCE","refType":"DATA_OBJECT","refId":1,"code":"oldLimit","valueType":"NUMBER"},
                     "operator":">","rightOperand":{"kind":"LITERAL","valueType":"NUMBER","value":10}}
                   ]}]}},
                 {"conditions":[],"score":-4}]}]}]}
                """);
    }

    private JSONObject rule(JSONObject model) {
        return model.getJSONArray("dimensionGroups").getJSONObject(0).getJSONArray("dimensions").getJSONObject(0)
                .getJSONArray("rules").getJSONObject(0);
    }

    @Test public void nestedOrStaysInsideAndAndOnlyFirstBandScores() {
        var compiled = compiler.compile(model().toJSONString(), context);
        assertTrue(compiled.getErrorMessage(), compiled.isSuccess());
        assertTrue(compiled.getCompiledScript().contains("(income > 5000 || customer.limit > 10)"));
        var engine = new QLExpressEngine();
        for (int age : List.of(17,18)) for (int income : List.of(5000,5001)) for (int limit : List.of(10,11)) {
            var result = engine.execute(compiled.getCompiledScript(), new HashMap<>(Map.of(
                    "age",age,"income",income,"customer",Map.of("limit",limit))));
            assertTrue(result.getErrorMessage(),result.isSuccess());
            int raw = age >= 18 && (income > 5000 || limit > 10) ? 20 : -4;
            Map<?,?> values = (Map<?,?>)result.getResult();
            assertEquals(raw,((Number)values.get("part")).intValue());
            assertEquals(100 + raw / 2,((Number)values.get("total")).intValue());
        }
    }

    @Test public void rejectsBrokenTreeAndNestedSubScoreConflict() {
        for (String root : List.of("{}", "{'type':'group','op':'X','children':[]}",
                "{'type':'group','children':[{'type':'group','children':[]}]}",
                "{'type':'leaf','operator':'=='}")) {
            var m = model();
            rule(m).put("conditionRoot", JSON.parseObject(root));
            var result = compiler.compile(m.toJSONString(),context);
            assertFalse(result.isSuccess());
            assertEquals("$.dimensionGroups[0].dimensions[0].rules[0].conditionRoot",result.getErrorPath());
        }
        var model = model();
        rule(model).getJSONObject("conditionRoot").getJSONArray("children").getJSONObject(1)
                .getJSONArray("children").getJSONObject(1).getJSONObject("leftOperand").put("refType","VARIABLE");
        rule(model).getJSONObject("conditionRoot").getJSONArray("children").getJSONObject(1)
                .getJSONArray("children").getJSONObject(1).getJSONObject("leftOperand").put("refId",3);
        var result = compiler.compile(model.toJSONString(),context);
        assertFalse(result.isSuccess());
        assertTrue(result.getErrorMessage().contains("子分"));
    }
}
