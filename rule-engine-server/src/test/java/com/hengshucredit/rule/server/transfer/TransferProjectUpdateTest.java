package com.hengshucredit.rule.server.transfer;

import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class TransferProjectUpdateTest {
    @Test public void updatedVariableUsesIncomingConfigurationEvenWhenOnlyDefaultChanged() {
        var before = Map.<String,Object>of("varType","NUMBER","varSource","INPUT","defaultValue",1);
        var after = Map.<String,Object>of("varType","NUMBER","varSource","INPUT","defaultValue",2);
        assertEquals("OVERWRITE", TransferProjectUpdate.action(TransferResourceType.VARIABLE, after, before, "ACTIVE", false,null));
        assertEquals("BLOCK", TransferProjectUpdate.action(TransferResourceType.VARIABLE, after, before, "ACTIVE", true,null));
        assertEquals("REUSE", TransferProjectUpdate.action(TransferResourceType.VARIABLE, after, after, "ACTIVE", true,null));
        assertEquals("BLOCK", TransferProjectUpdate.action(TransferResourceType.VARIABLE, after, Map.of("varType","STRING"), "ACTIVE", false,null));
    }

    @Test public void modelIgnoresOperandJsonFormattingAndLocalVersionNumbersButKeepsExecutableChanges() {
        String transform = "{\"kind\":\"FUNCTION\",\"functionId\":7,\"args\":[{\"value\":600},{\"refId\":3}]}";
        String formatted = "{ \"args\" : [ { \"value\" : 600 }, { \"refId\" : 3 } ], \"functionId\" : 7, \"kind\": \"FUNCTION\" }";
        var source = new LinkedHashMap<String,Object>(Map.of("modelContent","YQ==","businessVersion",1,
                "outputFields",List.of(Map.of("fieldName","score","transformOperand",transform))));
        var current = new LinkedHashMap<>(source); current.put("businessVersion",5);
        current.put("outputFields",List.of(Map.of("fieldName","score","transformOperand",formatted)));
        assertEquals("REUSE",TransferProjectUpdate.action(TransferResourceType.MODEL,source,current,"ACTIVE",false,null));
        for (String change : List.of(transform.replace("600","601"),transform.replace("refId\":3","refId\":4"),
                transform.replace("{\"value\":600},{\"refId\":3}","{\"refId\":3},{\"value\":600}"))) {
            source.put("outputFields",List.of(Map.of("fieldName","score","transformOperand",change)));
            assertEquals("OVERWRITE",TransferProjectUpdate.action(TransferResourceType.MODEL,source,current,"ACTIVE",false,null));
        }
        source.put("outputFields",current.get("outputFields")); source.put("modelContent","Yg==");
        assertEquals("OVERWRITE",TransferProjectUpdate.action(TransferResourceType.MODEL,source,current,"ACTIVE",false,null));
    }

    @Test public void billingConditionFormattingDoesNotChangeApiButChangedStepsDo() {
        var current = Map.<String,Object>of("billingCondition","{\"steps\":[\"first\",\"second\"],\"enabled\":true}");
        var formatted = Map.<String,Object>of("billingCondition","{ \"enabled\": true, \"steps\": [ \"first\", \"second\" ] }");
        var changed = Map.<String,Object>of("billingCondition","{\"steps\":[\"second\",\"first\"],\"enabled\":true}");
        assertEquals("REUSE",TransferProjectUpdate.action(TransferResourceType.EXTERNAL_API,formatted,current,"ACTIVE",false,null));
        assertEquals("OVERWRITE",TransferProjectUpdate.action(TransferResourceType.EXTERNAL_API,changed,current,"ACTIVE",false,null));
    }

    @Test public void apiBillingRebindsOnlyItsGeneratedDescriptionAndComparesTheExactPrice() {
        var target = Map.<String,Object>of("billingCode","API_7","targetRefId",7,"description","由 API 条件计费配置自动同步，API ID=7",
                "unitPrice",new java.math.BigDecimal("0.220000"));
        var incoming = new LinkedHashMap<>(target);
        incoming.put("description","由 API 条件计费配置自动同步，API ID=1");
        incoming.put("unitPrice", new java.math.BigDecimal("0.22"));
        TransferResourceComparison.rebindApiBilling(incoming, 7L);
        assertEquals("REUSE", TransferProjectUpdate.action(TransferResourceType.BILLING_CONFIG, incoming, target, "ACTIVE", false, null));
        incoming.put("unitPrice",new java.math.BigDecimal("0.220001"));
        assertEquals("OVERWRITE", TransferProjectUpdate.action(TransferResourceType.BILLING_CONFIG, incoming, target, "ACTIVE", false, null));
        incoming.put("description","客户说明 API ID=1");
        TransferResourceComparison.rebindApiBilling(incoming, 7L);
        assertEquals("客户说明 API ID=1", incoming.get("description"));
    }

    @Test public void targetConnectionAndAuthAreRetainedWhileBusinessMetadataCanChange() {
        var incoming = new LinkedHashMap<String,Object>(Map.of("host","source","password","package-value","description","new"));
        TransferProjectUpdate.preserveConnection(TransferResourceType.DATABASE, incoming, Map.of("host","target","description","old"));
        assertEquals(Map.of("host","target","description","new"), incoming);
    }

    @Test public void reorderedModelFieldsRetainExistingFieldIds() {
        var a = Map.<String,Object>of("fieldName","A","fieldType","NUMBER","id",4);
        var b = Map.<String,Object>of("fieldName","B","fieldType","NUMBER","id",7);
        var incoming = TransferBundle.copyConfiguration(Map.of("inputFields",List.of(b,a)));
        TransferModelFields.prepare(incoming, Map.of("inputFields",List.of(a,b)));
        assertEquals(List.of(7L,4L), ((List<?>)incoming.get("inputFields")).stream().map(x -> ((Map<?,?>)x).get("id")).toList());
    }
}
