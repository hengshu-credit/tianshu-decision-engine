package com.hengshucredit.rule.server.service;
import com.alibaba.fastjson.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class RuleScriptVersionReferencesTest {

    @Test public void fixedReadsDoNotAlsoFetchLiveSourcesThroughSelectorMetadata() {
        var model=JSONObject.parseObject("""
                {"script":"return resourceVersionValue('VARIABLE','37','BUSINESS_VERSION:8','');",
                 "scriptVarRefs":[{"refType":"VARIABLE","varId":37,"refCode":"age"}],
                 "operand":{"kind":"REFERENCE","refType":"VARIABLE","refId":37,"versionId":8,
                            "versionMode":"FIXED","versionSource":"BUSINESS_VERSION","code":"age"}}
                """);
        assertTrue(OperandDependencyCollector.collectReferenceDisplayCodes(model,"VARIABLE").isEmpty());
        model.put("other",JSONObject.parseObject("""
                {"kind":"REFERENCE","refType":"VARIABLE","refId":37,"code":"age"}
                """));
        assertEquals(java.util.Set.of("age"),OperandDependencyCollector.collectReferenceDisplayCodes(model,"VARIABLE"));
        model.put("script","return invokeFunctionById('73', 1);");
        assertTrue(OperandDependencyCollector.collectReferences(model).stream()
                .anyMatch(r -> "FUNCTION".equals(r.getRefType()) && r.getRefId()==73L));
    }

    @Test public void stablePathOperandsParticipateInDependencyClosure() {
        var model = JSONObject.parseObject("{\"leftOperand\":{\"kind\":\"PATH\","
                + "\"refType\":\"DATA_OBJECT\",\"refId\":268,\"value\":\"metrics.found\"},"
                + "\"manual\":{\"kind\":\"PATH\",\"value\":\"unbound.path\"}}");
        var refs = OperandDependencyCollector.collectReferences(model);
        assertEquals(1, refs.size());
        assertEquals(Long.valueOf(268), refs.get(0).getRefId());
        assertEquals("DATA_OBJECT", refs.get(0).getRefType());
    }
    @Test public void literalIdCallsAreCollectedButCommentsAndStringsAreNotCalls() {
        JSONObject model = new JSONObject();
        model.put("script", "// executeRuleById('99')\n text = \"executeRuleById('98')\"; executeRuleVersionById('22', '81'); executeRuleById(dynamicId);");
        var references = OperandDependencyCollector.collectReferences(model);
        assertEquals(1, references.size());
        assertEquals(Long.valueOf(22), references.get(0).getRefId());
        assertEquals("FIXED", references.get(0).getVersionMode());
        assertEquals(Long.valueOf(81), references.get(0).getVersionBindingId());
    }

    @Test public void variableReferenceDisplayCodesCanBeAddedToRuntimeResolutionSet() {
        JSONObject model = new JSONObject();
        JSONObject operand = new JSONObject();
        operand.put("kind", "REFERENCE");
        operand.put("refType", "VARIABLE");
        operand.put("refId", 37L);
        operand.put("code", "age");
        model.put("leftOperand", operand);
        model.put("other", "not-an-operand");

        assertEquals(java.util.Set.of("age"),
                OperandDependencyCollector.collectReferenceDisplayCodes(model, "VARIABLE"));
    }
}
