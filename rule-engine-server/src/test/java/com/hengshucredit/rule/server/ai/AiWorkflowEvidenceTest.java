package com.hengshucredit.rule.server.ai;

import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;
import org.junit.Test;

import java.util.*;
import static org.junit.Assert.*;

public class AiWorkflowEvidenceTest {
    private EngineGuide.Tool tool(String name) {
        return EngineGuide.BOOK.tools().stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    @Test public void discoveryAndGraphUseTheirOwnSupportedTypesAndPreserveCodes() {
        var args = EngineGuide.JSON.createObjectNode().put("resourceType","rule").put("code","Post_Tier");
        var lookup = tool("inspect_resources").arguments(args);
        assertEquals("RULE",lookup.path("resourceType").asText());
        assertEquals("Post_Tier",lookup.path("code").asText());
        assertEquals("rule",args.path("resourceType").asText());
        for (var pair : Map.of("API","EXTERNAL_API","DB","DATABASE","LIST","LIST_LIBRARY",
                "DATASOURCE","EXTERNAL_DATASOURCE","CONSTANT","CONSTANT").entrySet()) {
            args.put("resourceType",pair.getKey());
            assertEquals(pair.getValue(),tool("inspect_resources").arguments(args).path("resourceType").asText());
        }
        assertThrows(EngineGuide.ArgumentError.class,()->tool("inspect_resources").arguments(args.put("resourceType","unknown")));
        var candidate = EngineGuide.JSON.createObjectNode().put("nodeType","experiment");
        assertEquals("EXPERIMENT",tool("resource_find").arguments(candidate).path("nodeType").asText());
        assertThrows(EngineGuide.ArgumentError.class,()->tool("resource_lineage").arguments(candidate.put("nodeId","8")));
        assertEquals("UPSTREAM",tool("resource_lineage").arguments(candidate.put("nodeType","api")
                .put("direction","upstream")).path("direction").asText());
        assertThrows(EngineGuide.ArgumentError.class,()->tool("resource_lineage").arguments(candidate.put("direction","unknown")));
        assertThrows(EngineGuide.ArgumentError.class,()->tool("resource_find").arguments(
                EngineGuide.JSON.createObjectNode().put("nodeType","DATA_FIELD")));
    }

    @Test public void aliasesAreScopedAndDoNotChangeBusinessInput() {
        var id=UUID.randomUUID().toString();
        var batch=EngineGuide.JSON.createObjectNode().put("batchId",id);
        assertEquals(id,tool("inspect_test").arguments(batch).path("id").asText());
        assertThrows(EngineGuide.ArgumentError.class,()->tool("inspect_test").arguments(batch.deepCopy().put("id","other")));
        var approval=tool("prepare_production").arguments(batch.put("rowNo",2));
        assertEquals(id,approval.path("offlineRunId").asText());
        assertFalse(approval.has("params"));
        batch.putObject("params").put("batchId","keep").put("amount","20000");
        assertEquals("keep",tool("prepare_production").arguments(batch).at("/params/batchId").asText());
        assertTrue(tool("prepare_production").arguments(batch).at("/params/amount").isTextual());
        for (var pair:Map.of("EXTERNAL_API","API","DATABASE","DB","LIST_LIBRARY","LIST","CONSTANT","VARIABLE",
                "EXTERNAL_DATASOURCE","DATASOURCE","DATA_OBJECT_FIELD","DATA_FIELD").entrySet()) {
            var node=EngineGuide.JSON.createObjectNode().put("resourceType",pair.getKey()).put("resourceId","89");
            assertEquals(pair.getValue(),tool("resource_lineage").arguments(node).path("nodeType").asText());
            assertThrows(EngineGuide.ArgumentError.class,()->tool("resource_lineage").arguments(node.put("nodeId","90")));
        }
        tool("approval_pending").arguments(EngineGuide.JSON.createObjectNode());
        tool("approval_pending").arguments(EngineGuide.JSON.createObjectNode().put("projectId","0"));
        assertThrows(EngineGuide.ArgumentError.class,()->tool("transfer_plan").arguments(
                EngineGuide.JSON.createObjectNode().put("planId","8").put("approvalRequestId","9")));
    }

    @Test public void fullCountsPrecedePaginationAndMembersDoNotShareRowIdentities() {
        for (int size : List.of(132,354,708,1062)) {
            var items=new ArrayList<Map<String,Object>>();
            var actual=new ArrayList<Map<String,Object>>();
            for(int i=0;i<size;i++) {
                String member=i%2==0?"SUPPLIER":"CREDIT";
                String key="RULE:"+(i/2+1);
                items.add(Map.of("member",member,"key",key,"selected",true,"resourceType","RULE","plannedAction",i<9?"REUSE":"NEW_VERSION",
                        "delivery",i<9?"DRAFT":"PUBLISH","requiresOverwrite",i==27,"password","never-send","pageSettingCount",2));
                actual.add(Map.of("member",member,"sourceKey",key,"targetId",i+1234,"status","PUBLISHED"));
            }
            var detail=Map.<String,Object>of("planId",7,"approvalStatus","APPROVED","planStatus","STAGED","packageKind","PROJECT_SET",
                    "resources",items,"execution",Map.of("resources",actual),"packageEntries",items);
            var args=EngineGuide.JSON.createObjectNode().put("view","PLAN").put("offset",20).put("limit",8);
            var page=EngineEvidence.clean(AiTransferEvidence.describe(detail,args));
            assertEquals(size,page.at("/summary/selected").asInt());
            assertTrue(page.path("reviewable").asBoolean());
            assertEquals(size*2,page.at("/summary/plannedRuleCases").asInt());
            assertEquals(size,page.at("/summary/ruleCasesByMember/CREDIT").asInt());
            assertEquals(size/2,page.at("/summary/sharedKeyCount").asInt());
            assertEquals(2,page.at("/summary/sharedKeyExamples/0/members").size());
            assertFalse(page.path("restricted").asBoolean(true));
            assertEquals(size-9,page.at("/summary/delivery/PUBLISH").asInt());
            assertEquals(9,page.at("/summary/actions/REUSE").asInt());
            assertEquals(1,page.at("/summary/overwrite").asInt());
            assertEquals(28,page.path("nextOffset").asInt());
            assertEquals("1254",page.at("/rows/0/actual/targetId").asText());
            assertEquals("1255",page.at("/rows/1/actual/targetId").asText());
            assertFalse(page.toString().contains("never-send"));
            assertFalse(page.has("failureStamp"));
            assertEquals(size/2,AiTransferEvidence.describe(detail,args.put("member","CREDIT")).get("matched"));
            var copies = new ArrayList<>(items);
            copies.set(0,items.get(1));
            var mismatched = new HashMap<>(detail);
            mismatched.put("packageEntries",copies);
            assertEquals(false,AiTransferEvidence.describe(mismatched,args).get("reviewable"));
        }
    }

    @Test public void incompleteReceiptNeverProvesZeroOverwritesOrAuthorizesRecovery() {
        var detail=Map.<String,Object>of("planStatus","FAILED","failureStamp","private",
                "resources",List.of(Map.of("resourceCode","private")),
                "packageEntries",List.of(Map.of("selected",true,"restricted",true)));
        var result=AiTransferEvidence.describe(detail,EngineGuide.JSON.createObjectNode().put("view","PLAN"));
        assertEquals(true,result.get("restricted"));
        assertFalse(result.containsKey("summary"));
        assertFalse(result.toString().contains("private"));
    }

    @Test public void unknownOrIncompleteChoicesCannotBeApprovedButCanBeInspected() {
        var item = Map.of("key","RULE:1","resourceType","RULE","plannedAction","CREATE","delivery","UNKNOWN");
        var receipt = new HashMap<String,Object>();
        receipt.put("resources", List.of(item));
        receipt.put("packageEntries", List.of(Map.of("key","RULE:1","selected",true)));
        var args = EngineGuide.JSON.createObjectNode().put("view","PLAN");
        var result = EngineEvidence.clean(AiTransferEvidence.describe(receipt,args));
        assertEquals(1,result.at("/summary/unknownChoices").asInt());
        assertEquals(1,result.path("rows").size());
        assertFalse(result.path("reviewable").asBoolean(true));
        receipt.put("resources", List.of(Map.of("key","RULE:1","resourceType","RULE","plannedAction","CREATE","delivery","PUBLISH")));
        assertEquals(true,AiTransferEvidence.describe(receipt,args).get("reviewable"));
        receipt.put("packageEntries",List.of());
        assertEquals(false,AiTransferEvidence.describe(receipt,args).get("reviewable"));
    }

    @Test public void providerFieldsAreBoundedAndRawSecretsAreNeverReadIntoResult() {
        var log=new RuleRuntimeCallLog();
        log.setModuleType("DATASOURCE");
        log.setActionType("API_INVOKE");
        log.setResponseStatus(200);
        log.setRawResponseBody("{\"code\":\"ERROR\",\"reason\":\"AUTHORIZATION_SFTP_FILE_MISSING\","
                +"\"billable\":false,\"serial\":\"hidden\",\"secret\":\"hidden\",\"message\":\"hidden\"}");
        var evidence=EngineEvidence.clean(AiProviderEvidence.extract(log));
        assertEquals("AUTHORIZATION_SFTP_FILE_MISSING",evidence.path("reason").asText());
        assertFalse(evidence.path("billable").asBoolean(true));
        assertFalse(evidence.toString().contains("hidden"));
        assertTrue(evidence.path("next").asText().contains("授权书"));
        log.setRawResponseBody("cut-off");
        log.setResponseBody("{\"body\":{\"reason\":\"GUARANTEE_SFTP_FILE_MISSING\"}}");
        assertEquals("GUARANTEE_SFTP_FILE_MISSING", AiProviderEvidence.extract(log).path("reason").asText());
        log.setResponseBody("{\"code\":\"AUTHORIZATION_SFTP_FILE_MISSING\"}");
        assertTrue(AiProviderEvidence.extract(log).path("next").asText().contains("授权书"));
        log.setActionType("TOKEN_CACHE_HIT");
        assertTrue(AiProviderEvidence.extract(log).isEmpty());
        log.setActionType("API_INVOKE");
        log.setResponseBody("{\"reason\":\"private raw value\",\"code\":\"SECRET_TOKEN\"}");
        assertTrue(AiProviderEvidence.extract(log).isEmpty());
    }
}
