package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import org.junit.Test;

import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

public class AdvancedScorecardFieldsTest {
    private static final String MODEL = """
            {"resultVar":{"varCode":"total"},"levelVar":{"varCode":"grade"},
             "thresholds":[{"min":0,"max":100,"result":"B"}],
             "dimensionGroups":[{"dimensions":[
               {"subScoreOperand":{"kind":"REFERENCE","refType":"VARIABLE","refId":9007199254740993,"code":"Age_Part","valueType":"NUMBER","label":"年龄子分"},
                "rules":[{"conditions":[{"leftOperand":{"kind":"REFERENCE","refType":"VARIABLE","refId":11,"code":"age"}}]}]},
               {"subScoreOperand":{"kind":"PATH","refType":"DATA_OBJECT","refId":32,"code":"profile.limitPart","valueType":"DECIMAL","label":"额度子分"},"rules":[]}
             ]}]}
            """;

    @Test public void nestedGroupsCollectBothOperandsAndIgnoreObsoleteFlatConditions() {
        var model = JSON.parseObject(MODEL);
        var first = model.getJSONArray("dimensionGroups").getJSONObject(0).getJSONArray("dimensions")
                .getJSONObject(0).getJSONArray("rules").getJSONObject(0);
        first.put("conditionRoot",JSON.parseObject("""
                {"type":"group","op":"OR","children":[{"type":"group","op":"AND","children":[
                 {"type":"leaf","operator":">","leftOperand":{"kind":"REFERENCE","refType":"DATA_OBJECT","refId":7,"code":"customer.limit"},
                  "rightOperand":{"kind":"REFERENCE","refType":"VARIABLE","refId":8,"code":"minimum"}}]}]}
                """));
        var json = model.toJSONString();
        var inputs = new RuleFieldAnalyzer().extractDirectModelInputFields(json,"SCORE_ADV");
        assertEquals(List.of("DATA_OBJECT:7","VARIABLE:8"),inputs.stream().map(f -> f.getRefType()+":"+f.getVarId()).toList());
        assertEquals(Set.of("customer.limit","minimum"),new RuleModelVarParser().parse(json,"SCORE_ADV").getInputCodes());
    }

    @Test public void exposesOnlyConfiguredOutputsWithStableIdentityAndType() {
        var analyzer = new RuleFieldAnalyzer();
        var fields = analyzer.extractOutputFields(MODEL,"SCORE_ADV");
        assertEquals(List.of("total","Age_Part","profile.limitPart","grade"),
                fields.stream().map(RuleDefinitionOutputField::getScriptName).toList());
        assertEquals(List.of(0,1,2,3),fields.stream().map(RuleDefinitionOutputField::getSortOrder).toList());
        assertEquals(Long.valueOf(9007199254740993L),fields.get(1).getVarId());
        assertEquals("VARIABLE",fields.get(1).getRefType());
        assertEquals("年龄子分",fields.get(1).getFieldLabel());
        assertEquals("NUMBER",fields.get(1).getFieldType());
        assertEquals(Long.valueOf(32),fields.get(2).getVarId());
        assertEquals("DATA_OBJECT",fields.get(2).getRefType());
        assertEquals("DECIMAL",fields.get(2).getFieldType());
        assertEquals(1,analyzer.extractInputFields(MODEL,"SCORE_ADV").size());
        assertEquals("age",analyzer.extractInputFields(MODEL,"SCORE_ADV").get(0).getScriptName());
    }

    @Test public void parserKeepsSubScoresOutOfInputsAndClearingRemovesTheOutput() {
        var parser = new RuleModelVarParser();
        var result = parser.parse(MODEL,"SCORE_ADV");
        assertEquals(Set.of("total","Age_Part","profile.limitPart","grade"),result.getOutputCodes());
        assertEquals(Set.of("age"),result.getInputCodes());
        var model = JSON.parseObject(MODEL);
        model.getJSONArray("dimensionGroups").getJSONObject(0).getJSONArray("dimensions")
                .getJSONObject(0).remove("subScoreOperand");
        model.remove("levelVar");
        assertEquals(Set.of("total","profile.limitPart"),parser.parse(model.toJSONString(),"SCORE_ADV").getOutputCodes());
        assertEquals(2,new RuleFieldAnalyzer().extractOutputFields(model.toJSONString(),"SCORE_ADV").size());
    }
}
