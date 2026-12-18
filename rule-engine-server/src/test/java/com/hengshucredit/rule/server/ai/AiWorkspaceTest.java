package com.hengshucredit.rule.server.ai;

import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Files;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

public class AiWorkspaceTest {
    @Rule public TemporaryFolder root = new TemporaryFolder();

    @Test public void deploymentGrantsAreIndependentAndOnlyApplyToCurrentAccount() throws Exception {
        var config = root.newFile().toPath();
        Files.writeString(config, """
                {"tools":[],"models":[],"workspace":{"browserUsers":[1],"terminalUsers":[2],
                "browserOrigins":["https://example.org","http://localhost:8080"]}}
                """);
        var catalog = new AiCatalog(new MockEnvironment(), config.toString());
        var browser = catalog.capabilities(new ConsoleProjectAccess.Scope(1L,Set.of(),Set.of(AiController.USE)));
        var terminal = catalog.capabilities(new ConsoleProjectAccess.Scope(2L,Set.of(),Set.of(AiController.USE)));
        var denied = catalog.capabilities(new ConsoleProjectAccess.Scope(2L,Set.of(),Set.of()));
        var task = new AiWorkspace.Task("conversation", "workspace-write", "terminal", "echo hello", null, null);
        task.validate(terminal);
        terminal.require("auto", "danger-full-access");
        assertThrows(ConsoleAccessDeniedException.class, () -> task.validate(denied));
        assertThrows(ConsoleAccessDeniedException.class, () -> task.validate(browser));
        assertThrows(ConsoleAccessDeniedException.class, () -> terminal.require("terminal","read-only"));
        assertThrows(ConsoleAccessDeniedException.class, () -> terminal.require("browser","danger-full-access"));
        new AiWorkspace.Task("conversation","workspace-write","browser",null,"https://example.org/page",
                List.of(new AiWorkspace.Step("click","#id",null))).validate(browser);
        assertThrows(IllegalArgumentException.class, () -> new AiWorkspace.Task("conversation","workspace-write",
                "browser",null,"https://example.org/page",List.of(),false).validate(browser));
        new AiWorkspace.Task("conversation","read-only","browser",null,"http://localhost:8080/page",
                List.of(),false).validate(browser);
        new AiWorkspace.Task("conversation","read-only","browser",null,"https://example.org/page",
                List.of(),true).validate(browser);
        new AiWorkspace.Task("conversation","workspace-write","browser",null,"https://example.org/page",
                List.of(new AiWorkspace.Step("upload","input[type=file]",null,"note.txt","SGVsbG8=","text/plain"))).validate(browser);
        assertThrows(IllegalArgumentException.class, () -> new AiWorkspace.Task("conversation","workspace-write",
                "browser",null,"https://example.org",List.of(new AiWorkspace.Step("upload","input[type=file]",
                        null,"../secret.txt","SGVsbG8=","text/plain"))).validate(browser));
        for (var url : List.of("https://example.org.evil/page","file:///etc/passwd","https://user@example.org",
                "http://example.org","https://example.org:8443")) {
            assertThrows(IllegalArgumentException.class, () -> new AiWorkspace.Task("conversation","workspace-write",
                    "browser",null,url,List.of()).validate(browser));
        }
        assertThrows(IllegalArgumentException.class, () -> new AiWorkspace.Task("conversation","workspace-write",
                "browser",null,"https://example.org",List.of(new AiWorkspace.Step("evaluate","body",null))).validate(browser));
        var args = AiWorkspace.terminal("test").command();
        assertTrue(args.containsAll(List.of("--network=none","--read-only","--cap-drop=ALL",
                "--security-opt=no-new-privileges","--user=65534:65534","--pull=never","--rm")));
        assertFalse(args.contains(task.command()));
    }
}
