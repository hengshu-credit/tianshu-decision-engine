package com.hengshucredit.rule.server.ai;

import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import org.junit.After;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class AiNativeMarketTest {
    private final Map<Long, Process> processes = new HashMap<>();
    private final AiNativeMarket market = new AiNativeMarket(null, "", 8080, 18760, this::launch);
    private final MockHttpServletRequest request = new MockHttpServletRequest();

    /** 只替换 Harness 启动器，真实子进程的退出、通道和令牌均交由 AiNativeMarket 管理。 */
    public static class StandIn {
        public static void main(String[] args) throws InterruptedException {
            Thread.sleep(60_000);
        }
    }

    private AiNativeMarket.NativeProcess launch(long user, String origin) {
        var previous = processes.get(user);
        if (previous != null) assertFalse("必须等旧进程退出才能重新启动", previous.isAlive());
        try {
            var java = Path.of(System.getProperty("java.home"), "bin", "java");
            var classes = StandIn.class.getProtectionDomain().getCodeSource().getLocation().toURI();
            var process = new ProcessBuilder(java.toString(), "-cp", Path.of(classes).toString(),
                    StandIn.class.getName()).start();
            processes.put(user, process);
            return new AiNativeMarket.NativeProcess(process, origin + "/" + process.pid(), origin, "bridge-" + process.pid());
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        } catch (java.net.URISyntaxException failure) {
            throw new AssertionError(failure);
        }
    }

    private AiController controller(long user, Set<String> permissions) {
        var access = new ConsoleProjectAccess() {
            @Override public Scope current() { return new Scope(user, Set.of(), permissions); }
        };
        var files = new AiFiles(access, null, null, null, null);
        return new AiController(files, null, null, null, market, null, null, access, null, null, null, null, null, null);
    }

    @After public void close() {
        market.close();
    }

    @Test public void restartReplacesOnlyTheConfirmedProcessAndRevokesItsBridge() {
        request.getSession();
        request.addHeader("X-Forwarded-Host", "console.example.org");
        request.addHeader("X-Forwarded-Proto", "https");
        var owner = controller(7L, Set.of(AiController.USE));
        var other = controller(8L, Set.of(AiController.USE));
        var original = owner.nativePluginMarket(request).getData();
        var untouched = other.nativePluginMarket(request).getData();
        var restart = new AiController.NativeRestart(original.channel());
        String oldToken = "bridge-" + processes.get(7L).pid();
        String otherToken = "bridge-" + processes.get(8L).pid();
        assertEquals(7L, market.bridgeUser(oldToken));
        assertThrows(IllegalArgumentException.class, () -> other.restartNativePluginMarket(restart, request));
        var replacement = owner.restartNativePluginMarket(restart, request).getData();
        assertTrue(replacement.url().startsWith("https://console.example.org/"));
        assertNotEquals(original.channel(), replacement.channel());
        assertThrows(ConsoleAccessDeniedException.class, () -> market.bridgeUser(oldToken));
        assertEquals(7L, market.bridgeUser("bridge-" + processes.get(7L).pid()));
        assertThrows(IllegalArgumentException.class, () -> owner.restartNativePluginMarket(restart, request));
        assertEquals(replacement, owner.nativePluginMarket(request).getData());
        assertEquals(untouched, other.nativePluginMarket(request).getData());
        assertEquals(8L, market.bridgeUser(otherToken));
    }

    @Test public void missingLoginPermissionOrChannelCannotStopAnInstance() {
        var owner = controller(7L, Set.of(AiController.USE));
        request.getSession();
        var original = owner.nativePluginMarket(request).getData();
        var restart = new AiController.NativeRestart(original.channel());
        assertThrows(ConsoleAccessDeniedException.class,
                () -> owner.restartNativePluginMarket(restart, new MockHttpServletRequest()));
        assertThrows(ConsoleAccessDeniedException.class,
                () -> controller(7L, Set.of()).restartNativePluginMarket(restart, request));
        assertThrows(IllegalArgumentException.class,
                () -> owner.restartNativePluginMarket(new AiController.NativeRestart(null), request));
        assertThrows(IllegalArgumentException.class, () -> market.restart(7L, "", "", original.channel()));
        assertEquals(original, owner.nativePluginMarket(request).getData());
    }
}
