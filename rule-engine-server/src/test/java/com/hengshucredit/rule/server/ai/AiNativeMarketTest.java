package com.hengshucredit.rule.server.ai;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import org.junit.After;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class AiNativeMarketTest {
    private final Map<Long, Process> processes = new HashMap<>();
    private final AiNativeMarket market = new AiNativeMarket(null, "", 8080, 18760, this::launch);
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private String behavior = "empty";

    /** 只替换 Harness 启动器，真实子进程的退出、通道和令牌均交由 AiNativeMarket 管理。 */
    public static class StandIn {
        public static void main(String[] args) throws IOException {
            var json = new ObjectMapper();
            String user = args[0];
            String mode = args[1];
            var tasks = json.createArrayNode();
            if (!mode.equals("empty")) {
                tasks.addObject().put("sessionId", user + "-first").put("turn", 42);
                tasks.addObject().put("sessionId", user + "-second").putObject("goal").put("revision", 2);
            }
            boolean restored = false;
            System.out.println("dsh web: http://127.0.0.1/" + ProcessHandle.current().pid());
            try (var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    var command = json.readTree(line);
                    String id = UUID.fromString(command.path("id").asText()).toString();
                    var response = json.createObjectNode().put("id", id).put("ok", true);
                    // 无关输出和过期回执不能满足当前请求。
                    System.out.println("TIANSHU_RESTART invalid");
                    System.out.println("TIANSHU_RESTART {\"ok\":false,\"id\":\"" + UUID.randomUUID() + "\"}");
                    if ("snapshot".equals(command.path("action").asText())) {
                        if (mode.equals("snapshot-failure")) response.put("ok", false).put("error", "private-failure");
                        else response.set("tasks", tasks);
                    } else if ("restore".equals(command.path("action").asText()) && !restored
                            && "true".equals(args[2]) && tasks.equals(command.get("tasks"))) {
                        restored = true;
                        if (mode.equals("restore-failure")) response.put("ok", false);
                        else response.put("resumed", 1).put("failed", 1);
                    } else {
                        response.put("ok", false);
                    }
                    System.out.println("TIANSHU_RESTART " + response);
                }
            }
        }
    }

    private AiNativeMarket.NativeProcess launch(long user, String origin, boolean restarting) {
        var previous = processes.get(user);
        if (previous != null) assertFalse("必须等旧进程退出才能重新启动", previous.isAlive());
        try {
            var java = Path.of(System.getProperty("java.home"), "bin", "java");
            var classPath = new java.util.StringJoiner(File.pathSeparator);
            for (var type : new Class<?>[]{StandIn.class, ObjectMapper.class, JsonProperty.class, JsonParser.class}) {
                classPath.add(Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
            }
            var process = new ProcessBuilder(java.toString(), "-cp", classPath.toString(), StandIn.class.getName(),
                    Long.toString(user), behavior, Boolean.toString(restarting)).start();
            processes.put(user, process);
            return new AiNativeMarket.NativeProcess(process, origin, "bridge-" + process.pid(),
                    url -> origin + "/" + process.pid());
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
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

    @Test public void restartTransfersOnlyCurrentAccountTasksAndReportsOutcomesOnce() throws IOException {
        behavior = "partial";
        var first = market.open(7L, "owner");
        var other = market.open(8L, "other");
        assertThrows(IllegalArgumentException.class, () -> market.restart(8L, "other", "", first.channel()));
        var next = market.restart(7L, "owner", "", first.channel());
        assertEquals(1, next.resumed());
        assertEquals(1, next.failed());
        assertNotEquals(first.channel(), next.channel());
        assertEquals(other, market.open(8L, "other"));
        assertEquals(new AiNativeMarket.Page(next.url(), next.channel()), market.open(7L, "owner"));
        assertFalse(new ObjectMapper().writeValueAsString(next).contains("7-first"));
    }

    @Test public void snapshotFailureLeavesOriginalInstanceAndBridgeAlive() {
        behavior = "snapshot-failure";
        var current = market.open(7L, "owner");
        var original = processes.get(7L);
        var failure = assertThrows(IllegalArgumentException.class,
                () -> market.restart(7L, "owner", "", current.channel()));
        assertFalse(failure.getMessage().contains("private-failure"));
        assertTrue(original.isAlive());
        assertEquals(current, market.open(7L, "owner"));
        assertEquals(7L, market.bridgeUser("bridge-" + original.pid()));
    }

    @Test public void restoreFailureDoesNotRestartTheNewInstance() {
        behavior = "restore-failure";
        var current = market.open(7L, "owner");
        var next = market.restart(7L, "owner", "", current.channel());
        assertEquals(0, next.resumed());
        assertEquals(2, next.failed());
        assertNotEquals(current.channel(), next.channel());
        assertEquals(next.channel(), market.open(7L, "owner").channel());
        assertTrue(processes.get(7L).isAlive());
    }

    @Test public void alreadyExitedInstanceStartsWithoutRestoringUnknownTasks() throws InterruptedException {
        behavior = "partial";
        var current = market.open(7L, "owner");
        assertTrue(processes.get(7L).destroyForcibly().waitFor(5, TimeUnit.SECONDS));
        var next = market.restart(7L, "owner", "", current.channel());
        assertNotEquals(current.channel(), next.channel());
        assertEquals(0, next.resumed());
        assertEquals(0, next.failed());
    }
}
