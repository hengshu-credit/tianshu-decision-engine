package com.hengshucredit.rule.server.ai;

import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsolePermissionCodes;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.RequirePermission;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class AiCatalogTest {
    @Rule public TemporaryFolder root = new TemporaryFolder();

    @Test public void modelMenuGroupsDisplayNamesAndRestrictsEffortsToSelectedConnection() throws Exception {
        var file = root.newFile().toPath();
        Files.writeString(file, """
                {"models":[
                  {"id":"a","model":"deepseek-v4-pro","api":"openai-completions","baseUrl":"https://api.deepseek.com/v1"},
                  {"id":"b","provider":"内部部署","model":"deepseek-v4-pro","api":"openai-completions",
                   "baseUrl":"https://private.example/v1","keyEnv":"TEST_KEY","reasoningEfforts":["high","low"],"defaultEffort":"low"},
                  {"id":"c","model":"unavailable","api":"openai-completions","keyEnv":"MISSING","baseUrl":"https://private.example/v1"},
                  {"id":"d","model":"base","api":"openai-completions","baseUrl":"https://example.org/v1"}],
                 "tools":[]}
                """);
        var catalog = new AiCatalog(new MockEnvironment().withProperty("TEST_KEY","test-secret"), file.toString());
        var options = catalog.options(new ConsoleProjectAccess.Scope(7L,Set.of(),Set.of(AiController.USE)),false,false);
        assertEquals(List.of("a","b","d"),options.models());
        assertEquals("DeepSeek",options.modelOptions().get(0).provider());
        assertEquals("内部部署",options.modelOptions().get(1).provider());
        assertEquals("deepseek-v4-pro",options.modelOptions().get(1).name());
        assertFalse(options.toString().contains("private.example"));
        assertFalse(options.toString().contains("test-secret"));
        assertEquals("high",catalog.model("a").reasoningEffort());
        assertEquals("max",catalog.model("a","max").reasoningEffort());
        assertEquals("deepseek",catalog.model("a","off").thinkingFormat());
        assertEquals("low",catalog.model("b").reasoningEffort());
        assertThrows(IllegalArgumentException.class,()->catalog.model("b","max"));
        assertThrows(IllegalArgumentException.class,()->catalog.model("c"));
        assertNull(catalog.model("d").reasoningEffort());
        assertThrows(IllegalArgumentException.class,()->catalog.model("d","high"));
        Files.writeString(file, Files.readString(file).replace("\"defaultEffort\":\"low\"", "\"defaultEffort\":\"max\""));
        assertThrows(IllegalArgumentException.class,()->new AiCatalog(new MockEnvironment(),file.toString()));
    }

    @Test public void projectOverrideCannotSupplyEntryAndToolStillRequiresItsOwnPermission() throws Exception {
        assertTrue(ConsolePermissionCodes.allCodes().contains(AiController.USE));
        assertEquals(AiController.USE, AiController.class.getAnnotation(RequirePermission.class).value());
        assertFalse(ConsoleProjectAccess.isProjectPermission(AiController.USE));
        var denied = new ConsoleProjectAccess.Scope(7L, Set.of(11L),Set.of("rule:view"),false,true,
                Map.of(11L,Map.of(AiController.USE,"ALLOW")));
        assertFalse(denied.can(AiController.USE,11L));
        var config = root.newFile().toPath();
        Files.writeString(config,"""
                {"models":[{"id":"main","model":"m1","baseUrl":"https://example.org/v1",
                  "api":"openai-completions","keyEnv":"TEST_MODEL_KEY","maxTokens":1024}],
                 "tools":[{"id":"lookup","tool":"read","url":"https://example.org/mcp","projectId":11,
                  "permission":"rule:view","users":[7],"readOnly":true,"oauth":true}]}
                """);
        var catalog = new AiCatalog(new MockEnvironment().withProperty("TEST_MODEL_KEY","test-secret"),config.toString());
        var allowed = new ConsoleProjectAccess.Scope(7L,Set.of(11L),Set.of(AiController.USE,"rule:view"));
        var other = new ConsoleProjectAccess.Scope(8L,Set.of(11L),Set.of(AiController.USE,"rule:view"));
        var wrongProject = new ConsoleProjectAccess.Scope(7L,Set.of(12L),Set.of(AiController.USE,"rule:view"));
        var noView = new ConsoleProjectAccess.Scope(7L,Set.of(11L),Set.of(AiController.USE));
        assertEquals(1,catalog.options(allowed,true,true).tools().size());
        assertFalse(catalog.options(allowed,true,true).toString().contains("test-secret"));
        assertEquals(Long.valueOf(11),catalog.tool("lookup","test",allowed).projectId());
        assertEquals(Map.of("accountId","7","projectId","11","item","abc"),
                catalog.tool("lookup","test",allowed).arguments(Map.of("accountId","55","projectId","12","item","abc")));
        for(var scope:java.util.List.of(other,wrongProject,noView,denied)){
            assertTrue(catalog.options(scope,false,false).tools().isEmpty());
            assertThrows(ConsoleAccessDeniedException.class,()->catalog.tool("lookup","test",scope));
        }
        assertThrows(ConsoleAccessDeniedException.class,()->catalog.tool("lookup",null,allowed));
        assertThrows(IllegalArgumentException.class,()->catalog.model("https://other.example/"));
    }
}
