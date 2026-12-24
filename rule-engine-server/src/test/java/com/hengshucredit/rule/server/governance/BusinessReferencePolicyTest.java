package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.server.service.ValidationBindings;
import org.junit.Test;
import java.util.List;
import java.util.Map;
import static org.junit.Assert.*;

public class BusinessReferencePolicyTest {
    @Test public void rejectsLegacyOperandsAndScriptCallsWithoutBreakingLiteralsOrBindingIds() {
        String raw = """
                {"input":{"kind":"REFERENCE","refType":"VARIABLE","refId":352,"versionMode":"FIXED","versionId":376}}
                """;
        var refs = SimpleEntityGovernedResourceAdapter.dependenciesIn(raw);
        assertEquals("SNAPSHOT", refs.get(0).versionSelection().versionSource());
        assertThrows(IllegalArgumentException.class, () -> BusinessReferencePolicy.check(refs));
        assertThrows(IllegalArgumentException.class, () -> BusinessReferencePolicy.checkRule(raw));
        for (String call : List.of("resourceVersionValue('VARIABLE','352','376','')",
                "invokeFunctionVersionById('7','FUNCTION_HISTORY:4',1)")) {
            String script = "{\"script\":\"return " + call + ";\"}";
            assertThrows(IllegalArgumentException.class, () -> BusinessReferencePolicy.checkRule(script));
        }
        BusinessReferencePolicy.checkRule("""
                {"script":"return resourceVersionValue('VARIABLE',352,'BUSINESS_VERSION:376','');",
                "action":{"kind":"RULE_CALL","ruleId":5,"versionMode":"FIXED","versionBindingId":24},
                "literal":{"kind":"LITERAL","value":{"versionMode":"FIXED","versionId":1}}}
                """);
    }

    @Test public void separateListSelectionsKeepOwnerAndBusinessIdentityWithoutAnExtraLatestEdge() {
        String json = """
                {"listIds":[4,5],"sourceVersions":[{"refType":"LIST_LIBRARY","refId":"5",
                "versionMode":"FIXED","versionSource":"BUSINESS_VERSION","versionId":"9007199254740995"}]}
                """;
        var refs = BusinessReferencePolicy.check(SimpleEntityGovernedResourceAdapter.dependenciesIn(json));
        assertEquals(2,refs.size());
        assertNull(refs.get(0).versionSelection());
        assertEquals(new DependencyVersionSelection("LIST_LIBRARY",5L,"BUSINESS_VERSION",9007199254740995L),
                refs.get(1).versionSelection());
        assertThrows(IllegalArgumentException.class, () ->
                SimpleEntityGovernedResourceAdapter.dependenciesIn(json.replace("[4,5]","[4,6]")));
        assertThrows(IllegalArgumentException.class, () ->
                SimpleEntityGovernedResourceAdapter.dependenciesIn(json.replace("BUSINESS_VERSION","SNAPSHOT")));
    }

    @Test public void fieldValidationSupportsMixedLatestAndBusinessReferencesAndRejectsInvalidAnchors() {
        var selected = Map.of("refId", 5, "refType", "FIELD_VALIDATION", "versionId", "92",
                "versionMode", "FIXED", "versionSource", "BUSINESS_VERSION");
        assertEquals(List.of(7L,5L), ValidationBindings.ids(List.of(7,selected)));
        assertEquals(selected, ValidationBindings.read(List.of(7,selected)).get(1));
        assertThrows(IllegalArgumentException.class, () -> ValidationBindings.read(List.of(5,selected)));
        assertThrows(IllegalArgumentException.class, () -> ValidationBindings.read(List.of(Map.of("refId",5))));
    }

    @Test public void keepsOtherSourceBindingsDistinctFromHistoricalRevisions() {
        for (var entry : Map.of("DATABASE","dbDatasourceId","SFTP","sftpDatasourceId","EXTERNAL_API","apiConfigId").entrySet()) {
            String json = """
                    {"%s":7,"sourceVersions":[{"refType":"%s","refId":7,"versionMode":"FIXED",
                    "versionSource":"BUSINESS_VERSION","versionId":"82"}]}
                    """.formatted(entry.getValue(),entry.getKey());
            var refs = SimpleEntityGovernedResourceAdapter.dependenciesIn(json);
            assertEquals(1,refs.size());
            assertEquals(entry.getKey(),refs.get(0).targetResourceType());
            assertEquals(Long.valueOf(82),refs.get(0).versionSelection().versionId());
        }
    }
}
