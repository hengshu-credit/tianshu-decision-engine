package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleModelInputField;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import java.math.BigInteger;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class VersionMigrationContractTest {
    @Test public void validationStaysOnItsOwnInputAcrossIdRemapping() {
        var selected=Map.of("refType","FIELD_VALIDATION","refId",9,"versionMode","FIXED","versionSource","BUSINESS_VERSION","versionId",800);
        var config=Map.<String,Object>of("inputFieldsJson",List.of(Map.of("varId",7,"refType","DATA_OBJECT",
                "fieldName","request.age","validationOverride",1,"validationRuleIds",CanonicalJson.write(List.of(selected)))));
        var field=new RuleDefinitionInputField();
        field.setVarId(7L); field.setRefType("DATA_OBJECT"); field.setFieldName("request.age");
        var other=new RuleDefinitionInputField();
        other.setVarId(7L); other.setRefType("VARIABLE"); other.setFieldName("request.age");
        var fields=new RuleFieldAnalyzer.ResolvedFields(List.of(field,other),List.of());
        ImportedRuleFieldLabels.apply(ImportedRuleFieldLabels.capture(config),fields);
        assertEquals(Integer.valueOf(1),field.getValidationOverride());
        assertEquals(CanonicalJson.write(List.of(selected)),field.getValidationRuleIds());
        assertNull(other.getValidationRuleIds());
    }

    @Test public void pythonIntegerContractAcceptsOnlyExactIntegralRuleValues() {
        var field=new RuleModelInputField(); field.setFieldName("x"); field.setFieldType("INTEGER");
        var inputs=new HashMap<String,Object>(); inputs.put("x",9.0); inputs.put("native",1.5);
        PythonModelInputs.normalizeBoundIntegers(List.of(field),inputs);
        assertEquals(BigInteger.valueOf(9),inputs.get("x"));
        assertEquals(1.5,inputs.get("native"));
        inputs.put("x",9.01);
        assertThrows(IllegalArgumentException.class,()->PythonModelInputs.normalizeBoundIntegers(List.of(field),inputs));
    }

    @Test public void longErrorSummariesFitMysqlWithoutSplittingUnicode() {
        var error="输入"+"😀".repeat(2500);
        for(int limit:List.of(1024,2048)){
            var bounded=RuleExecutionLogService.limitError(error,limit);
            assertEquals(limit,bounded.codePointCount(0,bounded.length()));
            assertTrue(bounded.endsWith("😀…"));
        }
        assertNull(RuleExecutionLogService.limitError(null,1024));
        assertEquals("原文",RuleExecutionLogService.limitError("原文",1024));
    }
}
