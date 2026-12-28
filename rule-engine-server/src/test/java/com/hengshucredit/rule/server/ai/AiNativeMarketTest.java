package com.hengshucredit.rule.server.ai;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import org.junit.After;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class AiNativeMarketTest {
    private final Map<Long, Process> processes = new ConcurrentHashMap<>();
    private final Map<Long, Integer> ports = new ConcurrentHashMap<>();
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

    private AiNativeMarket.NativeProcess launch(long user, String origin, boolean restarting, int port) {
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
            ports.put(user, port);
            return new AiNativeMarket.NativeProcess(process, port, origin, "bridge-" + process.pid(),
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

    @Test public void callbackDoesNotStartOrReplaceAProcess() {
        request.getSession();
        request.setParameter("existingOnly", "true");
        var owner = controller(7L, Set.of(AiController.USE));
        assertThrows(IllegalArgumentException.class, () -> owner.nativePluginMarket(request));
        assertTrue(processes.isEmpty());
        var original = market.open(7L, "owner", "https://example.test");
        assertEquals(original, owner.nativePluginMarket(request).getData());
        market.stop(7L, "owner");
        assertThrows(IllegalArgumentException.class, () -> owner.nativePluginMarket(request));
    }

    @Test public void extendedPoolHonorsTheConfiguredBoundaryAndOnlyRegistersAnActiveOwnersPort() throws Exception {
        for (int[] invalid : new int[][]{{1023, 12}, {65535, 2}, {18760, 0}, {18760, 129}}) {
            assertThrows(IllegalArgumentException.class, () -> new AiNativeMarket(null, "", 8080, invalid[0], invalid[1]));
        }
        int available;
        try (var probe = new java.net.ServerSocket(0)) { available = probe.getLocalPort(); }
        var service = new AiNativeMarket(null, "", 8080, available - 11, 12, Duration.ofSeconds(8), this::launch);
        try {
            service.open(11, "owner");
            assertEquals(available, ports.get(11L).intValue());
            assertTrue(service.ownsPort(11, available));
            assertFalse(service.ownsPort(12, available));
            assertFalse(service.ownsPort(11, available + 1));
        } finally {
            service.close();
        }
    }

    @Test(timeout = 12000) public void totalDeadlineInterruptsASlowInstallerAndReleasesTheSingleSlot() throws Exception {
        var child = new java.util.concurrent.atomic.AtomicReference<Process>();
        var service = new AiNativeMarket(null, "", 8080, 18769, 1, Duration.ofSeconds(2),
                (user, origin, restarting, port) -> {
                    if (user != 7) return launch(user, origin, restarting, port);
                    try {
                        child.set(installer("silent"));
                        AiNativeMarket.awaitCommand(child.get(), Duration.ofSeconds(30));
                        throw new AssertionError("静默进程不应正常结束");
                    } catch (InterruptedException cancelled) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(cancelled);
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                });
        try {
            var failure = assertThrows(IllegalArgumentException.class, () -> service.open(7, "owner"));
            assertTrue(failure.getMessage().contains("超时"));
            assertTrue(child.get().waitFor(3, TimeUnit.SECONDS));
            service.stop(7L, "owner");
            service.open(17L, "other");
            assertTrue(service.ownsPort(17, 18769));
            assertFalse(service.ownsPort(7, 18769));
        } finally {
            service.close();
            if (child.get() != null) child.get().destroyForcibly();
        }
    }

    @Test(timeout = 9000) public void expiredSameAccountWaiterNeverStartsALateOperation() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var launchCount = new java.util.concurrent.atomic.AtomicInteger();
        var service = new AiNativeMarket(null, "", 8080, 18760, 10, Duration.ofMillis(800),
                (user, origin, restarting, port) -> {
                    launchCount.incrementAndGet();
                    entered.countDown();
                    // 模拟退出前必须完成的清理，等待者在持锁方释放前已经超时。
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        try { release.await(5, TimeUnit.SECONDS); }
                        catch (InterruptedException again) { Thread.currentThread().interrupt(); }
                    }
                    throw new IllegalStateException("已退出");
                });
        try {
            var first = CompletableFuture.supplyAsync(() ->
                    assertThrows(IllegalArgumentException.class, () -> service.open(7, "first")));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> service.open(7, "second"))
                    .getMessage().contains("超时"));
            assertTrue(first.get(2, TimeUnit.SECONDS).getMessage().contains("超时"));
            release.countDown();
            service.stop(7L, "owner");
            assertEquals(1, launchCount.get());
        } finally {
            release.countDown();
            service.close();
        }
    }

    @Test public void sameSuffixAccountsGetSeparatePortsAndRouteOnlyToTheirOwnProcess() {
        request.getSession();
        var owner = controller(7L, Set.of(AiController.USE));
        var other = controller(17L, Set.of(AiController.USE));
        var original = owner.nativePluginMarket(request).getData();
        other.nativePluginMarket(request);
        int port = ports.get(7L);
        assertNotEquals(ports.get(7L), ports.get(17L));
        assertEquals(original, owner.nativePluginMarket(request).getData());
        var accepted = new MockHttpServletResponse();
        owner.nativeRoute(port, request, accepted);
        assertEquals(204, accepted.getStatus());
        assertEquals(Integer.toString(port), accepted.getHeader("X-Tianshu-Dsh-Port"));
        var denied = new MockHttpServletResponse();
        other.nativeRoute(port, request, denied);
        assertEquals(403, denied.getStatus());
        assertNull(denied.getHeader("X-Tianshu-Dsh-Port"));
        var loggedOut = new MockHttpServletResponse();
        owner.nativeRoute(port, new MockHttpServletRequest(), loggedOut);
        assertEquals(403, loggedOut.getStatus());
        market.stop(7L, "owner");
        assertFalse(market.ownsPort(7L, port));
        assertTrue(market.ownsPort(17L, ports.get(17L)));
    }

    @Test public void slowLauncherDoesNotBlockOtherUsersOrDoubleBookAReservedPort() throws Exception {
        var entered = new CountDownLatch(1);
        var allow = new CountDownLatch(1);
        try (var occupied = new java.net.ServerSocket(0)) {
            // 两个账户首选同一已占用的端口，后一个还必须跳过前一个正在启动的端口。
            int base = Math.min(occupied.getLocalPort(), 65525);
            long first = 10L + occupied.getLocalPort() - base;
            long second = first + 10;
            var service = new AiNativeMarket(null, "", 8080, base, (user, origin, restarting, port) -> {
                if (user == first) {
                    entered.countDown();
                    try {
                        if (!allow.await(12, TimeUnit.SECONDS)) throw new AssertionError("等待另一账户超时");
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(error);
                    }
                }
                return launch(user, origin, restarting, port);
            });
            try {
                var slow = CompletableFuture.supplyAsync(() -> service.open(first, "first"));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var fast = CompletableFuture.supplyAsync(() -> service.open(second, "second"));
                var connected = fast.get(6, TimeUnit.SECONDS);
                allow.countDown();
                assertNotEquals(connected.channel(), slow.get(6, TimeUnit.SECONDS).channel());
                assertNotEquals(ports.get(first), ports.get(second));
                assertFalse(ports.containsValue(occupied.getLocalPort()));
            } finally {
                allow.countDown();
                service.close();
            }
        }
    }

    public static class Installer {
        public static void main(String[] args) throws InterruptedException {
            if (args[0].equals("silent")) Thread.sleep(15000L);
            else System.out.print("x".repeat(400000));
        }
    }

    private static Process installer(String mode) throws Exception {
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", Path.of(Installer.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(),
                Installer.class.getName(), mode).redirectErrorStream(true).start();
    }

    @Test(timeout = 7000) public void installationDeadlineIncludesSilentOutput() throws Exception {
        var silent = installer("silent");
        try {
            assertThrows(IllegalStateException.class, () -> AiNativeMarket.awaitCommand(silent, Duration.ofMillis(400)));
            assertTrue(silent.waitFor(3, TimeUnit.SECONDS));
        } finally {
            silent.destroyForcibly();
        }
    }

    @Test public void installationDrainsLongLinesBeyondTheDiagnosticLimit() throws Exception {
        var result = AiNativeMarket.awaitCommand(installer("large"), Duration.ofSeconds(8));
        assertEquals(0, result.exitCode());
        assertEquals(200000, result.output().length());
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
