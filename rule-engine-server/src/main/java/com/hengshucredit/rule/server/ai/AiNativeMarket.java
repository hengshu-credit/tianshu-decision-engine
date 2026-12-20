package com.hengshucredit.rule.server.ai;

import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 启动并复用 dsh web 原生页面，让插件市场使用 Harness 自己的页面和交互。 */
@Service
public final class AiNativeMarket {
    private static final Pattern READY = Pattern.compile("\\bdsh web:\\s+(https?://\\S+)");
    private static final Duration INSTALL_TIMEOUT = Duration.ofMinutes(3);
    private static final Duration START_TIMEOUT = Duration.ofSeconds(45);
    private static final long IDLE_NANOS = TimeUnit.MINUTES.toNanos(30);

    public record Page(String url) {}
    private record Key(long user, String session) {}
    private record ProcessResult(int exitCode, String output) {}

    private static final class NativeProcess {
        final Process process;
        final String url;
        volatile long lastUsed = System.nanoTime();

        NativeProcess(Process process, String url) {
            this.process = process;
            this.url = url;
        }
    }

    private final AiRuntime runtime;
    private final Map<Key, NativeProcess> processes = new ConcurrentHashMap<>();
    private final ScheduledExecutorService cleaner = Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task, "ai-native-market-cleanup");
        thread.setDaemon(true);
        return thread;
    });

    public AiNativeMarket(AiRuntime runtime) {
        this.runtime = runtime;
        cleaner.scheduleWithFixedDelay(this::collect, 1, 1, TimeUnit.MINUTES);
    }

    public synchronized Page open(long user, String session) {
        if (session == null || session.isBlank()) throw new IllegalArgumentException("登录状态无效");
        Key key = new Key(user, session);
        NativeProcess current = processes.get(key);
        if (current != null && current.process.isAlive()) {
            current.lastUsed = System.nanoTime();
            return new Page(current.url);
        }
        stop(key);
        try {
            Path home = runtime.profileHome(user);
            secureDirectory(home);
            ensureMarketInstalled(home);
            NativeProcess started = start(home);
            processes.put(key, started);
            return new Page(started.url);
        } catch (IOException | InterruptedException failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalArgumentException("原生 dsh-market 页面启动失败，请检查 Node、pnpm 和 Harness 运行时", failure);
        }
    }

    public synchronized void stop(long user, String session) {
        if (session == null || session.isBlank()) return;
        stop(new Key(user, session));
    }

    private void ensureMarketInstalled(Path home) throws IOException, InterruptedException {
        Path profile = home.resolve("profiles/web");
        Path manifest = profile.resolve("package.json");
        Path packageDirectory = profile.resolve("node_modules/dshmarket");
        if (Files.isRegularFile(manifest) && Files.isDirectory(packageDirectory)
                && Files.readString(manifest, StandardCharsets.UTF_8).contains("\"dshmarket\"")) return;
        ProcessResult result = runCommand(home, List.of("plugin", "--profile", "web", "add", "dshmarket"), INSTALL_TIMEOUT);
        if (result.exitCode() != 0)
            throw new IllegalStateException("dsh-market 安装失败：" + tail(result.output()));
    }

    private NativeProcess start(Path home) throws IOException, InterruptedException {
        ProcessBuilder builder = createCommand(home, List.of("web", "--no-open", "--host", "127.0.0.1", "--port", "0"));
        Process process = builder.start();
        CompletableFuture<String> ready = new CompletableFuture<>();
        Thread outputReader = new Thread(() -> readOutput(process, ready), "ai-native-market-output");
        outputReader.setDaemon(true);
        outputReader.start();
        try {
            String url = ready.get(START_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            return new NativeProcess(process, url);
        } catch (java.util.concurrent.TimeoutException failure) {
            destroy(process);
            throw new IllegalStateException("dsh web 启动超时");
        } catch (ExecutionException failure) {
            destroy(process);
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            if (cause instanceof IOException io) throw io;
            throw new IllegalStateException("dsh web 启动失败", cause);
        }
    }

    private void readOutput(Process process, CompletableFuture<String> ready) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                Matcher matcher = READY.matcher(line);
                if (matcher.find()) ready.complete(matcher.group(1));
            }
            if (!ready.isDone()) ready.completeExceptionally(new IOException("dsh web 进程提前退出"));
        } catch (IOException failure) {
            if (!ready.isDone()) ready.completeExceptionally(failure);
        }
    }

    private ProcessResult runCommand(Path home, List<String> args, Duration timeout) throws IOException, InterruptedException {
        Process process = createCommand(home, args).start();
        String output;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder text = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null && text.length() < 200_000) text.append(line).append('\n');
            output = text.toString();
        }
        if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
            destroy(process);
            throw new IllegalStateException("dsh-market 安装超时");
        }
        return new ProcessResult(process.exitValue(), output);
    }

    private ProcessBuilder createCommand(Path home, List<String> args) {
        Path cli = runtime.dshCliEntry();
        var command = new ArrayList<String>();
        command.add(runtime.nodeCommand());
        command.add(cli.toString());
        command.addAll(args);
        ProcessBuilder builder = new ProcessBuilder(command).directory(cli.getParent().getParent().getParent().toFile());
        Map<String, String> environment = builder.environment();
        String path = environment.get("PATH");
        if (path == null) path = environment.get("Path");
        environment.clear();
        copyEnvironment(environment, "PATH", path);
        for (String name : List.of("SYSTEMROOT", "WINDIR", "PATHEXT", "SYSTEMDRIVE", "COMSPEC", "LANG", "APPDATA", "LOCALAPPDATA"))
            copyEnvironment(environment, name, System.getenv(name));
        Path temp = home.resolve("tmp");
        try {
            Files.createDirectories(temp);
        } catch (IOException failure) {
            throw new IllegalStateException("无法创建 Harness 临时目录", failure);
        }
        environment.put("DSH_HOME", home.toString());
        environment.put("HOME", home.toString());
        environment.put("USERPROFILE", home.toString());
        environment.put("TMP", temp.toString());
        environment.put("TEMP", temp.toString());
        environment.put("TMPDIR", temp.toString());
        environment.put("DO_NOT_TRACK", "1");
        builder.redirectErrorStream(true);
        return builder;
    }

    private static void copyEnvironment(Map<String, String> environment, String name, String value) {
        if (value != null && !value.isBlank()) environment.put(name, value);
    }

    private static void secureDirectory(Path path) throws IOException {
        Files.createDirectories(path);
        try {
            Files.setPosixFilePermissions(path, Set.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
        } catch (UnsupportedOperationException ignored) {
            // Windows ACLs are inherited from the application data directory.
        }
    }

    private synchronized void collect() {
        long now = System.nanoTime();
        processes.forEach((key, value) -> {
            if (!value.process.isAlive() || now - value.lastUsed > IDLE_NANOS) stop(key);
        });
    }

    private void stop(Key key) {
        NativeProcess current = processes.remove(key);
        if (current != null) destroy(current.process);
    }

    private static void destroy(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    private static String tail(String text) {
        String value = text == null ? "" : text.strip();
        return value.length() <= 1000 ? value : value.substring(value.length() - 1000);
    }

    @PreDestroy
    public synchronized void close() {
        cleaner.shutdownNow();
        processes.keySet().forEach(this::stop);
    }
}
