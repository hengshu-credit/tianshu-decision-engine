package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.core.engine.QLExpressEngine;
import org.junit.Test;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class AdvancedScorecardOutputTest {
    private final AdvancedScorecardCompiler compiler = new AdvancedScorecardCompiler();
    private final VarContext context = new VarContext(Map.of(), Map.of(), Map.of(
            "VARIABLE:1", "age", "VARIABLE:2", "total", "VARIABLE:3", "grade",
            "VARIABLE:4", "agePart", "VARIABLE:5", "anotherPart", "VARIABLE:6", "cutoff"));

    private JSONObject card() {
        return JSON.parseObject("""
                {"initialScore":100,
                 "resultVar":{"operand":{"kind":"REFERENCE","refId":2,"refType":"VARIABLE","code":"oldTotal"}},
                 "levelVar":{"operand":{"kind":"REFERENCE","refId":3,"refType":"VARIABLE","code":"oldGrade"}},
                 "dimensionGroups":[{"weight":0.5,"dimensions":[{"weight":1.5,
                 "subScoreOperand":{"kind":"REFERENCE","refType":"VARIABLE","refId":4,"code":"oldPart","valueType":"NUMBER"},
                 "rules":[{"conditions":[{"leftOperand":{"kind":"REFERENCE","refType":"VARIABLE","refId":1,"code":"oldAge","valueType":"NUMBER"},
                 "operator":"==","rightOperand":{"kind":"LITERAL","value":18,"valueType":"NUMBER"}}],"score":20}]}]}],
                 "thresholds":[{"min":0,"max":115,"result":"B"},{"min":115,"max":200,"result":"A"}]}
                """);
    }

    private JSONObject dim(JSONObject model) {
        return model.getJSONArray("dimensionGroups").getJSONObject(0).getJSONArray("dimensions").getJSONObject(0);
    }

    private void rejected(JSONObject model, int group, String message) {
        var result = compiler.compile(model.toJSONString(), context);
        assertFalse(result.getCompiledScript(), result.isSuccess());
        assertNull(result.getCompiledScript());
        assertEquals("$.dimensionGroups[" + group + "].dimensions[0].subScoreOperand", result.getErrorPath());
        assertTrue(result.getErrorMessage(), result.getErrorMessage().contains(message));
    }

    @Test public void rejectsAliasesOfTotalLevelInputAndAnotherDimensionByStableId() {
        for (int id : List.of(1, 2, 3)) {
            var model = card();
            dim(model).getJSONObject("subScoreOperand").put("refId", id);
            rejected(model,0,List.of("输入","总分","等级").get(id - 1));
        }
        var model = card();
        model.getJSONArray("dimensionGroups").add(card().getJSONArray("dimensionGroups").getJSONObject(0));
        rejected(model,1,"重复");
    }

    @Test public void checksLaterNestedOperandsAndEnabledThresholdsButNotLiteralData() {
        var model = card();
        var other = card();
        dim(other).getJSONObject("subScoreOperand").put("refId",5);
        var condition = dim(other).getJSONArray("rules").getJSONObject(0).getJSONArray("conditions").getJSONObject(0);
        condition.put("rightOperand",JSON.parseObject("""
                {"kind":"CAST","targetType":"NUMBER","operand":{"kind":"REFERENCE","refId":4,"refType":"VARIABLE","code":"inputAlias"}}
                """));
        model.getJSONArray("dimensionGroups").add(other.getJSONArray("dimensionGroups").getJSONObject(0));
        rejected(model,0,"输入");
        model = card();
        model.getJSONArray("thresholds").getJSONObject(0).put("maxOperand",dim(card()).getJSONObject("subScoreOperand"));
        rejected(model,0,"输入");
        model.remove("levelVar");
        assertTrue(compiler.compile(model.toJSONString(),context).isSuccess());
    }

    @Test public void rejectsInvalidTargetsAndConflictingPaths() {
        for (String target : List.of("{'kind':'LITERAL','value':'10','valueType':'NUMBER'}",
                "{'kind':'REFERENCE','refId':4,'refType':'CONSTANT','code':'CONST'}",
                "{'kind':'REFERENCE','refId':4,'refType':'VARIABLE','code':'part','versionMode':'FIXED','versionId':2}",
                "{'kind':'PATH','code':'part','valueType':'STRING'}",
                "{'kind':'PATH','code':'_dim_0_0'}")) {
            var model = card();
            dim(model).put("subScoreOperand",JSON.parseObject(target));
            rejected(model,0,"子分");
        }
        var model = card();
        dim(model).put("subScoreOperand",JSON.parseObject("{'kind':'PATH','code':'total.part'}"));
        rejected(model,0,"总分");
        model = card();
        dim(model).getJSONArray("rules").getJSONObject(0).put("conditions",JSON.parseArray("[{'varCode':'agePart','operator':'>','value':0}]"));
        rejected(model,0,"输入");
    }

    private Map<?,?> run(JSONObject model, int age) {
        var compiled = compiler.compile(model.toJSONString(), context);
        assertTrue(compiled.getErrorMessage(), compiled.isSuccess());
        var result = new QLExpressEngine().execute(compiled.getCompiledScript(), new HashMap<>(Map.of("age",age)));
        assertTrue(result.getErrorMessage(), result.isSuccess());
        return (Map<?,?>) result.getResult();
    }

    @Test public void rawScoreIsIndependentOfWeightsAndMissingRules() {
        var model = card();
        var extra = card();
        dim(extra).getJSONObject("subScoreOperand").put("refId",5);
        dim(extra).getJSONArray("rules").clear();
        model.getJSONArray("dimensionGroups").add(extra.getJSONArray("dimensionGroups").getJSONObject(0));
        for (int age : List.of(17,18)) {
            var values = run(model,age);
            assertEquals(4,values.size());
            assertEquals(age == 18 ? 115 : 100, ((Number)values.get("total")).intValue());
            assertEquals(age == 18 ? 20 : 0, ((Number)values.get("agePart")).intValue());
            assertEquals(0, ((Number)values.get("anotherPart")).intValue());
            assertEquals(age == 18 ? "A" : "B", values.get("grade"));
        }
        dim(model).put("weight",0);
        assertEquals(20, ((Number)run(model,18).get("agePart")).intValue());
    }

    @Test public void equivalentDecimalWeightsGiveSameExactScoreAndGradeIncludingSubScore() {
        for (String pair : List.of("0.7,0.7","1,0.49")) {
            var model = card();
            var weights = pair.split(",");
            model.put("initialScore",0);
            model.getJSONArray("dimensionGroups").getJSONObject(0).put("weight",new BigDecimal(weights[0]));
            dim(model).put("weight",new BigDecimal(weights[1]));
            dim(model).getJSONArray("rules").getJSONObject(0).put("score",100);
            model.put("thresholds",JSON.parseArray("[{'minInfinite':true,'max':49,'result':'B'},{'min':49,'maxInfinite':true,'result':'A'}]"));
            var result = run(model,18);
            assertEquals("A",result.get("grade"));
            assertEquals(0,new BigDecimal("49").compareTo(new BigDecimal(result.get("total").toString())));
            assertEquals(100,((Number)result.get("agePart")).intValue());
        }
    }
}
