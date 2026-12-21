package com.hengshucredit.rule.server.ai;

import com.hengshucredit.rule.server.security.ConsolePermissionCodes;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import org.junit.Test;

import java.util.*;
import static org.junit.Assert.*;

public class EngineGuideTest {
    @Test public void registryAndPromptFollowAccountPermissions(){
        var scope=new ConsoleProjectAccess.Scope(2L,Set.of(1L),Set.of(AiController.USE,"rule:view","lineage:view"));
        var names=EngineGuide.visible(scope).stream().map(EngineGuide.Tool::name).toList();
        assertTrue(names.containsAll(List.of("resource_lineage","rule_revision","rule_summary")));
        assertFalse(names.contains("prepare_permissions"));
        assertFalse(names.contains("prepare_design"));
        var known=ConsolePermissionCodes.allCodes();
        assertEquals(90,EngineGuide.BOOK.tools().size());
        assertTrue(names.contains("inspect_resources"));
        assertFalse(names.contains("prepare_delete"));
        assertTrue(EngineGuide.visible(new ConsoleProjectAccess.Scope(2L, Set.of(1L), Set.of("rule:delete")))
                .stream().anyMatch(tool -> tool.name().equals("prepare_delete")));
        assertTrue(EngineGuide.BOOK.tools().stream().map(EngineGuide.Tool::name)
                .toList().containsAll(List.of("order_find","order_timeline","execution_funnel","external_api_health")));
        assertFalse(names.contains("prepare_review"));
        assertFalse(names.contains("prepare_python_patch"));
        for(var tool:EngineGuide.BOOK.tools()){
            for(var code:tool.permission().split("\\|"))assertTrue(code,known.contains(code));
            assertFalse(tool.description().isBlank());
            assertTrue(tool.schema().containsKey("inputSchema"));
        }
        String prompt=EngineGuide.prompt("builtin/rule-design",scope,"workspace-write");
        assertTrue(prompt.contains("rule_revision"));
        assertFalse(prompt.contains("prepare_design"));
        assertEquals("高风险",AiEngineMcp.risk("account:role-assign"));
    }
    @Test public void permissionModeLimitsProposalsWithoutGrantingBusinessAccess(){
        var scope=new ConsoleProjectAccess.Scope(2L,Set.of(1L),Set.of(AiController.USE,"approval:view","approval:approve"));
        String read=EngineGuide.prompt("builtin/review",scope,"read-only");
        assertTrue(read.contains("approval_diff"));
        assertFalse(read.contains("prepare_review"));
        String write=EngineGuide.prompt("builtin/review",scope,"workspace-write");
        assertTrue(write.contains("prepare_review"));
        assertTrue(write.contains("需用户预览并确认"));
        String full=EngineGuide.prompt("builtin/review",scope,"danger-full-access");
        assertTrue(full.contains("prepare_review"));
        assertTrue(full.contains("无需询问"));
        assertFalse(full.contains("prepare_rule_submit"));
        assertThrows(IllegalArgumentException.class,()->EngineGuide.prompt("builtin/review",scope,"unknown"));
    }
    @Test public void tracePreservesChildrenExpressionResultsAndMissingTime() throws Exception {
        var trace=EngineEvidence.trace("""
         [{"ruleId":81,"durationMs":120,"events":[{"nodeName":"API","elapsedMs":85,"status":"ERROR"}],
           "expressionTrace":[[{"type":"VARIABLE","token":"age","value":18},{"type":"OP","value":false}]],
           "children":[{"ruleId":56,"durationMs":10,"events":[{"type":"RETURN","result":"REJECT"}]}]}]
         """,0,10);
        var data=EngineEvidence.clean(trace);
        assertEquals(6,data.path("steps").size());
        assertEquals("expression",data.at("/steps/2/tree").asText());
        assertEquals(18,data.at("/steps/2/value").asInt());
        assertFalse(data.at("/steps/3/value").asBoolean(true));
        assertEquals("API",data.at("/firstError/nodeName").asText());
        assertEquals(85,data.at("/hotspots/1/ms").asInt());
        assertFalse(data.at("/steps/2").has("durationMs"));
        assertEquals("REJECT",data.at("/steps/5/result").asText());
        assertEquals(false,EngineEvidence.trace(null,0,1).get("traceAvailable"));
        var page=EngineEvidence.trace("{\"events\":[{\"value\":1},{\"value\":2}]}",1,1);
        assertEquals(2,page.get("nextOffset"));
        assertEquals(1,EngineEvidence.clean(page).at("/steps/0/value").asInt());
    }
    @Test public void malformedRequestsAndSecretsAreExcluded() throws Exception {
        var tool=EngineGuide.BOOK.tools().stream().filter(t->t.name().equals("rule_summary")).findFirst().orElseThrow();
        assertThrows(IllegalArgumentException.class,()->tool.validate(EngineGuide.JSON.createObjectNode().put("id",0)));
        assertThrows(IllegalArgumentException.class,()->tool.validate(EngineGuide.JSON.createObjectNode().put("id","12").put("url","unexpected")));
        String safe=EngineEvidence.clean(Map.of("password","sensitive","token","sensitive","nested","{\"phone\":\"12345678900\"}")).toString();
        assertFalse(safe.contains("sensitive"));
        assertFalse(safe.contains("12345678900"));
    }
}
