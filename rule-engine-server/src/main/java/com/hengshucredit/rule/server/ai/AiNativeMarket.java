package com.hengshucredit.rule.server.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 按账户启动并复用 DSH Web，插件管理沿用 Harness 原生入口。 */
@Service
public final class AiNativeMarket {
    private static final Pattern READY = Pattern.compile("\\bdsh web:\\s+(https?://\\S+)");
    private static final Duration INSTALL_TIMEOUT = Duration.ofMinutes(3);
    private static final Duration START_TIMEOUT = Duration.ofSeconds(45);
    // 冷启动可能依次初始化 profile、安装市场与上下文插件、准备 pnpm 并等待监听。
    // 所有步骤（包括等待同一账户和重启快照）共用总时限，低于浏览器的 16 分钟。
    private static final Duration OPEN_TIMEOUT = Duration.ofMinutes(15);
    private static final long IDLE_NANOS = TimeUnit.MINUTES.toNanos(30);
    private static final String NATIVE_PROFILE = "tianshu-web";
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String PNPM_VERSION = "11.25.0";
    private static final URI PNPM_ARCHIVE = URI.create("https://registry.npmjs.org/pnpm/-/pnpm-" + PNPM_VERSION + ".tgz");
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private static final Pattern ROOT_STORE_DIR = Pattern.compile("(?m)^storeDir[ \\t]*:[^\\r\\n]*$");
    private static final Pattern MODULES_STORE_DIR = Pattern.compile(
            "(?m)^(?:\"storeDir\"|storeDir)[ \\t]*:[ \\t]*(?:\"((?:\\\\.|[^\"\\\\])*)\"|'((?:''|[^'])*)'|([^\\r\\n#,]*?))[ \\t]*,?$");

    public record Page(String url, String channel, int resumed, int failed) {
        public Page(String url, String channel) {
            this(url, channel, 0, 0);
        }
    }
    record ProcessResult(int exitCode, String output) {}

    @FunctionalInterface
    interface Launcher {
        NativeProcess launch(long user, String origin, boolean restarting, int port);
    }

    static final class NativeProcess {
        private static final String REPLY_PREFIX = "TIANSHU_RESTART ";
        final Process process;
        final int port;
        final String url;
        final String origin;
        final String bridgeToken;
        final String channel = UUID.randomUUID().toString();
        volatile long lastUsed = System.nanoTime();
        private final Map<String, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
        private final AtomicBoolean writing = new AtomicBoolean();

        NativeProcess(Process process, int port, String origin, String bridgeToken, UnaryOperator<String> publicUrl)
                throws IOException, InterruptedException {
            this.process = process;
            this.port = port;
            this.origin = origin;
            this.bridgeToken = bridgeToken;
            var ready = new CompletableFuture<String>();
            Thread outputReader = new Thread(() -> readOutput(ready), "ai-native-market-output");
            outputReader.setDaemon(true);
            outputReader.start();
            try {
                this.url = publicUrl.apply(ready.get(START_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
            } catch (TimeoutException failure) {
                destroy(process);
                throw new IllegalStateException("dsh web 启动超时");
            } catch (ExecutionException failure) {
                destroy(process);
                if (failure.getCause() instanceof IOException io) throw io;
                throw new IllegalStateException("dsh web 启动失败");
            } catch (InterruptedException interrupted) {
                destroy(process);
                throw interrupted;
            }
        }

        private void readOutput(CompletableFuture<String> ready) {
            try (var reader = process.inputReader(StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!ready.isDone()) {
                        Matcher matcher = READY.matcher(line);
                        if (matcher.find()) ready.complete(matcher.group(1));
                    } else if (!pending.isEmpty() && line.startsWith(REPLY_PREFIX)) {
                        try {
                            JsonNode reply = JSON.readTree(line.substring(REPLY_PREFIX.length()));
                            var response = pending.get(reply.path("id").asText());
                            if (response != null) response.complete(reply);
                        } catch (JsonProcessingException ignored) {
                            // stdout 同时承载原生日志。只接受本次请求的完整回执，不能将内容写入异常或日志。
                        }
                    }
                }
            } catch (IOException ignored) {
                // 进程退出或管道关闭统一在 finally 结束等待。
            } finally {
                ready.completeExceptionally(new IOException("dsh web 进程提前退出"));
                pending.values().forEach(response -> response.complete(null));
            }
        }

        /** 仅通过进程私有管道传递正在执行的任务。写管道也可能阻塞，等待上限须同时覆盖写入和应答。 */
        JsonNode request(String action, JsonNode tasks) {
            String id = UUID.randomUUID().toString();
            var message = JSON.createObjectNode().put("id", id).put("action", action);
            if (tasks != null) message.set("tasks", tasks);
            var response = new CompletableFuture<JsonNode>();
            if (!writing.compareAndSet(false, true)) return null;
            pending.put(id, response);
            Thread writer = new Thread(() -> {
                try {
                    var input = process.getOutputStream();
                    input.write(JSON.writeValueAsBytes(message));
                    input.write('\n');
                    input.flush();
                } catch (IOException failure) {
                    response.complete(null);
                } finally {
                    writing.set(false);
                }
            }, "ai-native-restart-input");
            writer.setDaemon(true);
            writer.start();
            try {
                JsonNode reply = response.get(12, TimeUnit.SECONDS);
                return reply != null && BooleanNode.TRUE.equals(reply.get("ok")) ? reply : null;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return null;
            } catch (ExecutionException | TimeoutException failure) {
                return null;
            } finally {
                pending.remove(id);
            }
        }
    }

    private final AiRuntime runtime;
    private final String publicOrigin;
    private final int serverPort;
    private final int nativePortBase;
    private final int nativePortCount;
    private final Duration openTimeout;
    private final String bindHost;
    private final Launcher launcher;
    private final Map<Long, NativeProcess> processes = new ConcurrentHashMap<>();
    private final Set<Integer> starting = ConcurrentHashMap.newKeySet();
    private final Set<FutureTask<Page>> openings = ConcurrentHashMap.newKeySet();
    private final Map<Long, AccountLock> locks = new ConcurrentHashMap<>();
    private volatile boolean closed;

    private static final class AccountLock {
        final ReentrantLock lock = new ReentrantLock();
        int holders;
    }

    // 仅对同一账户串行化。引用计数包含尚未取得锁的请求，最后一个使用者负责回收。
    private <T> T withAccount(long user, boolean wait, Supplier<T> operation) {
        AccountLock account = locks.compute(user, (ignored, existing) -> {
            var next = existing == null ? new AccountLock() : existing;
            next.holders++;
            return next;
        });
        try {
            if (wait) account.lock.lockInterruptibly();
            else if (!account.lock.tryLock()) return null;
            try {
                return operation.get();
            } finally {
                account.lock.unlock();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("等待 DeepSeek Harness 实例被中断", interrupted);
        } finally {
            locks.compute(user, (ignored, current) -> --account.holders == 0 ? null : account);
        }
    }
    private final ScheduledExecutorService cleaner = Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task, "ai-native-market-cleanup");
        thread.setDaemon(true);
        return thread;
    });

    @Autowired
    public AiNativeMarket(AiRuntime runtime,
                          @org.springframework.beans.factory.annotation.Value("${TIANSHU_DSH_NATIVE_PUBLIC_ORIGIN:}") String publicOrigin,
                          @org.springframework.beans.factory.annotation.Value("${server.port:8080}") int serverPort,
                          @org.springframework.beans.factory.annotation.Value("${TIANSHU_DSH_NATIVE_PORT_BASE:18760}") int nativePortBase,
                          @org.springframework.beans.factory.annotation.Value("${TIANSHU_DSH_NATIVE_PORT_COUNT:10}") int nativePortCount) {
        this(runtime, publicOrigin, serverPort, nativePortBase, nativePortCount, OPEN_TIMEOUT, null);
    }

    AiNativeMarket(AiRuntime runtime, String publicOrigin, int serverPort, int nativePortBase,
                   Launcher launcher) {
        this(runtime, publicOrigin, serverPort, nativePortBase, 10, OPEN_TIMEOUT, launcher);
    }

    AiNativeMarket(AiRuntime runtime, String publicOrigin, int serverPort, int nativePortBase,
                   int nativePortCount, Duration openTimeout, Launcher launcher) {
        this.runtime = runtime;
        this.launcher = launcher == null ? this::launch : launcher;
        this.publicOrigin = publicOrigin == null ? "" : publicOrigin.strip();
        this.serverPort = serverPort;
        if (nativePortCount < 1 || nativePortCount > 128)
            throw new IllegalArgumentException("TIANSHU_DSH_NATIVE_PORT_COUNT 必须为 1 至 128");
        if (nativePortBase < 1024 || nativePortBase > 65536 - nativePortCount)
            throw new IllegalArgumentException("TIANSHU_DSH_NATIVE_PORT_BASE 起始的端口池必须在 1024 至 65535 内");
        this.nativePortBase = nativePortBase;
        this.nativePortCount = nativePortCount;
        this.openTimeout = openTimeout;
        this.bindHost = nativeBindHost();
        cleaner.scheduleWithFixedDelay(this::collect, 1, 1, TimeUnit.MINUTES);
    }

    public Page open(long user, String session) {
        return open(user, session, "");
    }

    /** OAuth 回调仅定位发起授权的存活进程，不能因超时重试而冷启动一个没有原授权状态的实例。 */
    Page currentPage(long user) {
        NativeProcess current = processes.get(user);
        if (current == null || !current.process.isAlive())
            throw new IllegalArgumentException("助手已断开，请重新打开工作台");
        return new Page(current.url, current.channel);
    }

    public Page open(long user, String session, String requestedOrigin) {
        if (session == null || session.isBlank()) throw new IllegalArgumentException("登录状态无效");
        return withinDeadline(user, () -> openLocked(user, requestedOrigin));
    }

    /** 独立线程持有账户锁直至清理完毕。超时中断未完成的命令或锁等待，避免迟到的重启被执行。 */
    private Page withinDeadline(long user, Supplier<Page> operation) {
        var task = new FutureTask<>(() -> withAccount(user, true, operation));
        openings.add(task);
        try {
            if (closed) throw new IllegalStateException("DeepSeek Harness 服务正在关闭");
            var worker = new Thread(task, "ai-native-open");
            worker.setDaemon(true);
            worker.start();
            return task.get(openTimeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException timeout) {
            throw new IllegalArgumentException("DeepSeek Harness 启动或重启超时，请核对插件安装和网络后重新连接", timeout);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("DeepSeek Harness 连接已中断，请重新连接", interrupted);
        } catch (CancellationException cancelled) {
            throw new IllegalArgumentException("DeepSeek Harness 服务正在关闭", cancelled);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof RuntimeException error) throw error;
            if (failure.getCause() instanceof Error error) throw error;
            throw new IllegalStateException("DeepSeek Harness 启动失败", failure.getCause());
        } finally {
            task.cancel(true);
            openings.remove(task);
        }
    }

    private Page openLocked(long user, String requestedOrigin) {
        String effectiveOrigin = publicOrigin.isBlank() ? normalizeOrigin(requestedOrigin) : publicOrigin;
        NativeProcess current = processes.get(user);
        if (current != null && current.process.isAlive() && Objects.equals(current.origin, effectiveOrigin)) {
            current.lastUsed = System.nanoTime();
            return new Page(current.url, current.channel);
        }
        stop(user);
        NativeProcess started = allocate(user, effectiveOrigin, false);
        return new Page(started.url, started.channel);
    }

    // 优先复用旧书签的端口。启动期间先保留槽位，直至进程登记或启动失败。
    private NativeProcess allocate(long user, String origin, boolean restarting) {
        if (closed) throw new IllegalStateException("DeepSeek Harness 服务正在关闭");
        for (int offset = 0; offset < nativePortCount; offset++) {
            if (Thread.currentThread().isInterrupted()) throw new IllegalArgumentException("Harness 启动已中断");
            int port = nativePortBase + (Math.floorMod(user, nativePortCount) + offset) % nativePortCount;
            if (!starting.add(port)) continue;
            try {
                if (processes.values().stream().anyMatch(p -> p.port == port && p.process.isAlive())) continue;
                try (var socket = new ServerSocket()) {
                    socket.setReuseAddress(false);
                    socket.bind(new InetSocketAddress(bindHost, port));
                } catch (java.net.BindException busy) {
                    continue;
                } catch (IOException error) {
                    throw new IllegalStateException("请检查 DeepSeek Harness 监听地址", error);
                }
                NativeProcess started = launcher.launch(user, origin, restarting, port);
                processes.put(user, started);
                if (closed || Thread.currentThread().isInterrupted()) {
                    stop(user);
                    throw new IllegalStateException("DeepSeek Harness 启动已取消");
                }
                return started;
            } finally {
                starting.remove(port);
            }
        }
        throw new IllegalArgumentException("当前实例的 DeepSeek Harness 端口均已占用，请等待空闲账户释放或联系管理员扩容");
    }

    boolean ownsPort(long user, int port) {
        NativeProcess current = processes.get(user);
        return current != null && current.port == port && current.process.isAlive();
    }

    private NativeProcess launch(long user, String effectiveOrigin, boolean restarting, int port) {
        try {
            Path home = runtime.profileHome(user);
            secureDirectory(home);
            ensureNativeProfile(home);
            Path profile = home.resolve("profiles/" + NATIVE_PROFILE);
            repairPnpmStore(profile);
            ensureMarketInstalled(home);
            ensureTianshuContextInstalled(home);
            // 新账户安装完插件才有 .modules.yaml。进入工作区后 HOME 会变化，须提前固定同一 store。
            repairPnpmStore(profile);
            return start(home, user, effectiveOrigin, restarting, port);
        } catch (IOException | InterruptedException failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalArgumentException("DSH Web 启动失败，请检查 Node、pnpm 和 Harness 运行时", failure);
        }
    }

    /** 与 open、stop 共用锁，旧页面或重复提交的确认不得中断已经替换的新实例。 */
    public Page restart(long user, String session, String requestedOrigin, String expectedChannel) {
        if (session == null || session.isBlank()) throw new IllegalArgumentException("登录状态无效");
        return withinDeadline(user, () -> restartLocked(user, requestedOrigin, expectedChannel));
    }

    private Page restartLocked(long user, String requestedOrigin, String expectedChannel) {
        NativeProcess current = processes.get(user);
        if (current == null || !current.channel.equals(expectedChannel))
            throw new IllegalArgumentException("DeepSeek Harness 实例已变化，请重新连接");
        JsonNode tasks = null;
        if (current.process.isAlive()) {
            JsonNode snapshot = current.request("snapshot", null);
            if (snapshot == null || !snapshot.path("tasks").isArray()) {
                if (current.process.isAlive())
                    throw new IllegalArgumentException("无法确认正在运行的任务，已保留当前 DeepSeek Harness，请稍后重试");
            } else {
                tasks = snapshot.get("tasks");
            }
        }
        // 先让 Harness 释放会话与监听端口，再清理未退出的子进程。进程退出前不能重新绑定同一端口。
        var children = current.process.descendants().toList();
        try {
            try {
                current.process.destroy();
                current.process.waitFor(3, TimeUnit.SECONDS);
            } finally {
                stop(user);
                children.forEach(child -> { if (child.isAlive()) child.destroyForcibly(); });
            }
            if (!current.process.waitFor(5, TimeUnit.SECONDS))
                throw new IllegalArgumentException("DeepSeek Harness 停止超时，请稍后重试");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("DeepSeek Harness 重启被中断，请重新连接", interrupted);
        }
        String origin = publicOrigin.isBlank() ? normalizeOrigin(requestedOrigin) : publicOrigin;
        NativeProcess started = allocate(user, origin, true);
        if (tasks == null || tasks.isEmpty()) return new Page(started.url, started.channel);
        JsonNode result = started.request("restore", tasks);
        if (result != null && result.path("resumed").isInt() && result.path("failed").isInt()) {
            int resumed = result.path("resumed").intValue();
            int failed = result.path("failed").intValue();
            if (resumed >= 0 && failed >= 0 && resumed <= tasks.size() - failed)
                return new Page(started.url, started.channel, resumed, failed);
        }
        // 即使回执丢失也可能已经启动任务。保留实例，不重放恢复请求。
        return new Page(started.url, started.channel, 0, tasks.size());
    }

    public void stop(long user, String session) {
        if (session == null || session.isBlank()) return;
        withAccount(user, true, () -> { stop(user); return null; });
    }

    /** 仅允许当前存活的账户原生进程使用 SFTP 桥接令牌。 */
    public long bridgeUser(String token) {
        if (token == null || token.isBlank()) throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("SFTP 桥接令牌无效");
        for (var entry : processes.entrySet()) {
            NativeProcess process = entry.getValue();
            if (process.process.isAlive()
                    && token.equals(process.bridgeToken)) {
                process.lastUsed = System.nanoTime();
                return entry.getKey();
            }
        }
        throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("SFTP 桥接令牌已失效");
    }

    /** 通道 ID 仅用于区分进程代次。前端登录态和进程密钥分别验证，不能互换。 */
    String channel(long user) {
        NativeProcess current = processes.get(user);
        if (current == null || !current.process.isAlive())
            throw new IllegalArgumentException("助手已断开，请重新打开工作台");
        current.lastUsed = System.nanoTime();
        return current.channel;
    }

    /**
     * Use a TianShu-owned profile instead of loading arbitrary bundles from the
     * user's old `web` profile. The profile is initialized once from the
     * official web baseline, with the market tab and the TianShu bridge added to it.
     */
    private void ensureNativeProfile(Path home) throws IOException, InterruptedException {
        Path manifest = home.resolve("profiles/" + NATIVE_PROFILE + "/package.json");
        if (Files.isRegularFile(manifest)) return;
        ProcessResult result = runCommand(home,
                List.of(NATIVE_PROFILE, "--from-default-profile", "web", "--dump-config"), INSTALL_TIMEOUT);
        if (result.exitCode() != 0)
            throw new IllegalStateException("TianShu 安全 Harness profile 初始化失败：" + tail(result.output()));
    }

    /**
     * Preserve the store recorded by an existing profile after its home was
     * moved. pnpm rejects all package operations when node_modules points at a
     * different store than the one it resolves from the workspace settings.
     */
    static void repairPnpmStore(Path profile) throws IOException {
        Path modules = profile.resolve("node_modules/.modules.yaml");
        if (!Files.isRegularFile(modules)) return;
        String metadata = Files.readString(modules, StandardCharsets.UTF_8);
        String recorded;
        if (metadata.stripLeading().startsWith("{")) {
            // pnpm 11 的 hoisted 布局以 JSON 写入 .modules.yaml，键有缩进，路径可能带转义。
            var store = JSON.readTree(metadata).path("storeDir");
            if (!store.isTextual()) return;
            recorded = store.textValue();
        } else {
            Matcher modulesMatcher = MODULES_STORE_DIR.matcher(metadata);
            if (!modulesMatcher.find()) return;
            recorded = modulesMatcher.group(1) != null
                    ? modulesMatcher.group(1).replace("\\\\", "\\").replace("\\\"", "\"")
                    : modulesMatcher.group(2) != null
                    ? modulesMatcher.group(2).replace("''", "'") : modulesMatcher.group(3).strip();
        }
        if (recorded.isBlank() || !Files.isDirectory(Path.of(recorded))) return;

        Path workspacePath = profile.resolve("pnpm-workspace.yaml");
        String workspace = Files.isRegularFile(workspacePath)
                ? Files.readString(workspacePath, StandardCharsets.UTF_8) : "";
        String newline = workspace.contains("\r\n") ? "\r\n" : "\n";
        String storeLine = "storeDir: '" + recorded.replace("'", "''") + "'";
        Matcher rootStoreDir = ROOT_STORE_DIR.matcher(workspace);
        String next = rootStoreDir.find()
                ? rootStoreDir.replaceFirst(Matcher.quoteReplacement(storeLine))
                : workspace + (workspace.isEmpty() || workspace.endsWith("\n") ? "" : newline) + storeLine + newline;
        if (next.equals(workspace)) return;
        Files.writeString(workspacePath, next, StandardCharsets.UTF_8);
    }

    private void ensureMarketInstalled(Path home) throws IOException, InterruptedException {
        Path profile = home.resolve("profiles/" + NATIVE_PROFILE);
        var bundles = JSON.readTree(profile.resolve("package.json").toFile()).at("/dsh/profile/bundles");
        boolean registered = false;
        for (var bundle : bundles) {
            if ("dshmarket".equals(bundle.asText())) registered = true;
        }
        if (!registered || !Files.isRegularFile(profile.resolve("node_modules/dshmarket/cordis.patch.yml"))) {
            ProcessResult result = runCommand(home,
                    List.of("plugin", "--profile", NATIVE_PROFILE, "add", "dshmarket@1.88.8"), INSTALL_TIMEOUT);
            if (result.exitCode() != 0)
                throw new IllegalStateException("插件市场安装失败：" + tail(result.output()));
        }
        configureMarketEntry(profile);
        configureMarketPolicy(home);
    }

    /** dshmarket 在启动和热更新时读取 DSH_HOME 下的策略，升级包不会覆盖此文件。 */
    static void configureMarketPolicy(Path home) throws IOException {
        Path file = home.resolve("dsh-market/policy.json");
        ObjectNode policy;
        try {
            policy = Files.exists(file) ? JSON.readValue(file.toFile(), ObjectNode.class) : JSON.createObjectNode();
        } catch (JsonProcessingException invalid) {
            // 保留损坏的策略，由市场按原有规则拒绝安装并提示修复，不能用默认策略覆盖。
            return;
        }
        if (policy == null || (BooleanNode.FALSE.equals(policy.get("sponsors"))
                && BooleanNode.FALSE.equals(policy.get("submitUrl")))) return;
        policy.put("sponsors", false);
        policy.put("submitUrl", false);
        writeMarketConfig(file, policy);
    }

    /** 进程启动前只调整市场入口，保留账户自己的收藏、分组、插件源等状态。 */
    static void configureMarketEntry(Path profile) throws IOException {
        Path file = profile.resolve(".dsh-market/state.json");
        ObjectNode state = Files.exists(file) ? JSON.readValue(file.toFile(), ObjectNode.class) : JSON.createObjectNode();
        if (state == null) throw new IOException("无效的插件市场配置");
        // dshmarket 保存时会省略默认开启的 pluginsTab 字段。
        if (state.path("sidebarEntry").isBoolean() && !state.path("sidebarEntry").asBoolean()
                && state.path("pluginsTab").asBoolean(true) && !state.path("settingsSection").asBoolean()) return;
        state.put("pluginsTab", true);
        state.put("sidebarEntry", false);
        state.put("settingsSection", false);
        writeMarketConfig(file, state);
    }

    private static void writeMarketConfig(Path file, ObjectNode config) throws IOException {
        Path directory = Files.createDirectories(file.getParent());
        Path next = Files.createTempFile(directory, file.getFileName().toString(), ".tmp");
        try {
            JSON.writeValue(next.toFile(), config);
            try {
                Files.move(next, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(next, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(next);
        }
    }

    private void ensureTianshuContextInstalled(Path home) throws IOException, InterruptedException {
        Path source = runtime.nativeTianshuContextPlugin();
        Path packageJson = source == null ? null : source.resolve("package.json");
        if (source == null || !Files.isRegularFile(packageJson))
            throw new IOException("未部署 dsh-tianshu-context 插件包");
        Path installed = home.resolve("profiles/" + NATIVE_PROFILE + "/node_modules/dsh-tianshu-context");
        if (contextMatches(source, installed)) return;
        ProcessResult result = runCommand(home,
                List.of("plugin", "--profile", NATIVE_PROFILE, "add", source.toAbsolutePath().normalize().toString()), INSTALL_TIMEOUT);
        if (result.exitCode() != 0)
            throw new IllegalStateException("dsh-tianshu-context 安装失败：" + tail(result.output()));
        if (!contextMatches(source, installed))
            throw new IOException("天枢上下文插件仍指向旧版，请检查 AI 运行时挂载");
    }

    /** 旧部署曾在同一版本号下发布过重复注册路由的代码，不能只检查 package.json。 */
    static boolean contextMatches(Path source, Path installed) throws IOException {
        for (String name : List.of("package.json", "index.js", "connector.js", "client.js", "cordis.patch.yml")) {
            Path expected = source.resolve(name);
            Path actual = installed.resolve(name);
            if (!Files.isRegularFile(expected) || !Files.isRegularFile(actual) || Files.mismatch(expected, actual) != -1L)
                return false;
        }
        return true;
    }

    private NativeProcess start(Path home, long user, String origin, boolean restarting, int port) throws IOException, InterruptedException {
        Path settingsPatch = ensureNativeSettingsPatch(home, restarting);
        var args = new ArrayList<String>(List.of(NATIVE_PROFILE, "--patch", settingsPatch.toString(), "--no-open", "--host",
                bindHost, "--port", String.valueOf(port)));
        String advertised = publicOriginFor(port, origin);
        if (!advertised.isBlank()) {
            args.add("--public-url");
            args.add(advertised);
            URI authority = URI.create(advertised);
            if (authority.getAuthority() != null && !authority.getAuthority().isBlank()) {
                args.add("--trusted-host");
                args.add(authority.getAuthority());
            }
        }
        String bridgeToken = java.util.UUID.randomUUID().toString();
        Path workspaceHome = home.getParent().resolveSibling("ai-workspaces").resolve("user-" + user).resolve("ai");
        secureDirectory(workspaceHome);
        // DSH_HOME 保留 Harness 的 profile、插件和会话配置。子进程的工作目录单独指向
        // 当前账户的 SFTP 工作区占位根，目录选择器和工作目录上下文不会再把 profile 根当成文件区。
        ProcessBuilder builder = createCommand(home, args);
        builder.directory(workspaceHome.toFile());
        builder.environment().put("TIANSHU_AI_WORKSPACE", workspaceHome.toString());
        builder.environment().put("HOME", workspaceHome.toString());
        builder.environment().put("USERPROFILE", workspaceHome.toString());
        builder.environment().put("TIANSHU_AI_NATIVE_SFTP_TOKEN", bridgeToken);
        builder.environment().put("TIANSHU_AI_NATIVE_SFTP_URL",
                "http://127.0.0.1:" + serverPort + "/api/ai/native-sftp");
        builder.environment().put("TIANSHU_AI_NATIVE_ENGINE_URL",
                "http://127.0.0.1:" + serverPort + "/api/ai/native-engine");
        return new NativeProcess(builder.start(), port, origin, bridgeToken, url -> publicUrl(url, port, advertised));
    }

    private ProcessResult runCommand(Path home, List<String> args, Duration timeout) throws IOException, InterruptedException {
        return awaitCommand(createCommand(home, args).start(), timeout);
    }

    /** 超时同时覆盖静默进程和输出管道。超过诊断上限仍须消费输出，避免子进程堵在写入。 */
    static ProcessResult awaitCommand(Process process, Duration timeout) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        var output = new FutureTask<>(() -> {
            try (var reader = new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)) {
                StringBuilder text = new StringBuilder();
                char[] buffer = new char[8192];
                int size;
                while ((size = reader.read(buffer)) != -1)
                    text.append(buffer, 0, Math.min(size, 200_000 - text.length()));
                return text.toString();
            }
        });
        Thread reader = new Thread(output, "ai-native-install-output");
        reader.setDaemon(true);
        reader.start();
        try {
            if (!process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) throw new TimeoutException();
            return new ProcessResult(process.exitValue(), output.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS));
        } catch (TimeoutException failure) {
            throw new IllegalStateException("Harness 插件安装超时", failure);
        } catch (ExecutionException failure) {
            throw new IOException("无法读取 Harness 插件安装结果", failure.getCause());
        } finally {
            if (process.isAlive()) destroy(process);
            output.cancel(true);
        }
    }

    private ProcessBuilder createCommand(Path home, List<String> args) throws IOException, InterruptedException {
        Path cli = runtime.dshCliEntry();
        Path bundledPnpmBin = ensurePnpm(home);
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
        // dsh web 是子进程，需接收已配置的模型凭据。保持显式白名单，避免把其他宿主机秘密带入隔离 profile。
        copyEnvironment(environment, "TIANSHU_AI_DEEPSEEK_KEY", System.getenv("TIANSHU_AI_DEEPSEEK_KEY"));
        copyEnvironment(environment, "DEEPSEEK_API_KEY", System.getenv("TIANSHU_AI_DEEPSEEK_KEY"));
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
        environment.put("TIANSHU_DSH_NATIVE_HEADLESS", "1");
        if (bundledPnpmBin != null) {
            String separator = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win") ? ";" : ":";
            environment.put("PATH", bundledPnpmBin + separator + pathOrEmpty(path));
        }
        builder.redirectErrorStream(true);
        return builder;
    }

    private static String nativeBindHost() {
        String configured = System.getenv("TIANSHU_DSH_NATIVE_BIND_HOST");
        if (configured != null && !configured.isBlank()) return configured.strip();
        try {
            String selected = null;
            var interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                var network = interfaces.nextElement();
                if (!network.isUp() || network.isLoopback()) continue;
                var addresses = network.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    var address = addresses.nextElement();
                    if (address instanceof java.net.Inet4Address && !address.isLoopbackAddress())
                        selected = address.getHostAddress();
                }
            }
            if (selected != null) return selected;
            return InetAddress.getLocalHost().getHostAddress();
        } catch (IOException ignored) {
            return "127.0.0.1";
        }
    }

    private String publicUrl(String readyUrl, int port, String advertised) {
        int query = readyUrl.indexOf('?');
        String base = advertised;
        if (base.isBlank()) base = "http://127.0.0.1:" + port;
        return base + (query < 0 ? "" : readyUrl.substring(query));
    }

    private String adapter(String file) throws IOException {
        Path base = runtime.nativeSftpFilesystemPackage();
        if (base == null || !Files.isRegularFile(base.resolve(file)))
            throw new IOException("未部署天枢 SFTP 适配模块 " + file);
        return "'" + base.resolve(file).toUri().toString().replace("'", "''") + "'";
    }

    /**
     * Configure the native Web profile without changing the user's editable profile.
     * The overlay is launcher-scoped, so the user's editable profile remains
     * untouched and the official settings page keeps all other sections.
     */
    private Path ensureNativeSettingsPatch(Path home, boolean restarting) throws IOException {
        Path module = runtime.nativeSettingsModule();
        Path restartModule = module == null ? null : module.resolveSibling("nativeSessionRestart.mjs");
        if (restartModule == null || !Files.isRegularFile(restartModule))
            throw new IOException("未部署 Harness 任务恢复模块");
        if (module == null || !Files.isRegularFile(module)) {
            Path dependency = runtime.nativeSettingsControllerDependency();
            if (dependency == null || !Files.isRegularFile(dependency))
                throw new IOException("未部署 Harness 设置控制器依赖");
            module = home.resolve("tmp/tianshu-native-settings-controller.mjs");
            String source = runtime.nativeSettingsModuleSource()
                    .replace("__TIANSHU_SETTINGS_CONTROLLER__", dependency.toUri().toString());
            if (!source.equals(Files.exists(module) ? Files.readString(module, StandardCharsets.UTF_8) : ""))
                Files.writeString(module, source, StandardCharsets.UTF_8);
        }
        ensureNativeSftpPackage(home);
        Path patch = home.resolve("tmp/tianshu-native-settings.patch.yml");
        Files.createDirectories(patch.getParent());
        String name = module.toUri().toString().replace("'", "''");
        String pickerName = "@tianshu/dsh-sftp-directory-picker";
        String content = "- id: settings-controller\n"
                + "  disabled: true\n"
                + "- id: directory-picker\n"
                + "  disabled: true\n"
                + "- insert:\n"
                + "    - id: tianshu-settings-controller\n"
                + "      name: '" + name + "'\n"
                + "    - id: tianshu-session-restart\n"
                + "      name: '" + restartModule.toUri().toString().replace("'", "''") + "'\n"
                + "    - id: tianshu-sftp-directory-picker\n"
                + "      name: '" + pickerName + "'\n"
                + "- id: ui-sidebar-browser\n  disabled: false\n"
                + "- id: ui-cua\n  disabled: true\n"
                + "- id: cua-runtime\n  disabled: true\n"
                + "- id: open-in-app\n  disabled: true\n"
                + "- id: ui-open-in-app\n  disabled: true\n"
                + "- id: bash-sandbox\n  disabled: false\n"
                + "- id: pwsh-sandbox\n  disabled: true\n";
        // 仅手动重启使用本次快照，避免可选的原生续跑插件另行恢复历史中断任务。
        if (restarting) content += "- id: session-auto-resume\n  disabled: true\n";
        // Cordis 对同 ID 的补丁只接受配置和开关，改 name 并不会替换原 provider。
        for (var row : Map.of("fs-sandbox", "index.mjs", "workspace", "workspace.mjs", "attachment-local", "attachments.mjs",
                "file-reference-local", "references.mjs", "session-reference", "sessionReferences.mjs",
                "sandbox", "sandbox.mjs", "subprocess", "shell.mjs").entrySet()) {
            String id = row.getKey();
            content += "- id: " + id + "\n  disabled: true\n- insert:\n    - id: tianshu-" + id
                    + "\n      name: " + adapter(row.getValue()) + "\n";
        }
        String preset = adapter("preset.mjs");
        for (String id : List.of("standard", "chat", "ptc", "minimal", "cordis")) {
            content += "- id: preset-" + id + "\n  disabled: true\n- insert:\n    - id: tianshu-preset-" + id
                    + "\n      name: " + preset + "\n      config:\n        id: " + id + "\n        plugins: []\n";
        }
        if (!content.equals(Files.exists(patch) ? Files.readString(patch, StandardCharsets.UTF_8) : ""))
            Files.writeString(patch, content, StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(patch, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException ignored) {
            // Windows ACLs are inherited from the application data directory.
        }
        return patch;
    }

    /** 将 Host 与 dsh.client 两个半部放入当前 Harness profile，供目录选择器扫描同一插件。 */
    private void ensureNativeSftpPackage(Path home) throws IOException {
        Path source = runtime.nativeSftpDirectoryPickerPackage();
        if (source == null || !Files.isDirectory(source))
            throw new IOException("未部署天枢 SFTP 目录选择器插件");
        Path target = home.resolve("profiles/" + NATIVE_PROFILE + "/node_modules/@tianshu/dsh-sftp-directory-picker");
        Files.createDirectories(target);
        for (String file : List.of("package.json", "index.mjs", "client.js")) {
            Path from = source.resolve(file);
            Path to = target.resolve(file);
            if (!Files.isRegularFile(from)) throw new IOException("SFTP 目录选择器插件文件不完整");
            if (!Files.exists(to) || Files.size(to) != Files.size(from)
                    || Files.mismatch(from, to) != -1L)
                Files.copy(from, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String normalizeOrigin(String origin) {
        if (origin == null || origin.isBlank()) return "";
        try {
            URI parsed = URI.create(origin.strip());
            if (!("http".equalsIgnoreCase(parsed.getScheme()) || "https".equalsIgnoreCase(parsed.getScheme()))
                    || parsed.getAuthority() == null || parsed.getUserInfo() != null
                    || (parsed.getPath() != null && !parsed.getPath().isBlank() && !"/".equals(parsed.getPath()))
                    || parsed.getQuery() != null || parsed.getFragment() != null) return "";
            return parsed.getScheme() + "://" + parsed.getRawAuthority();
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    private static String withTrailingSlash(String value) {
        String normalized = value.replaceAll("/+$", "");
        return normalized + "/";
    }

    private String publicOriginFor(int port, String requestedOrigin) {
        if (!publicOrigin.isBlank()) return withTrailingSlash(publicOrigin.replace("{port}", String.valueOf(port)));
        if (requestedOrigin == null || requestedOrigin.isBlank()) return "";
        return withTrailingSlash(requestedOrigin) + "dsh-native/" + port + "/";
    }

    private Path ensurePnpm(Path home) throws IOException, InterruptedException {
        if (hasPnpm()) return null;
        Path root = home.resolve("tmp/pnpm-runtime");
        Path entry = root.resolve("package/bin/pnpm.cjs");
        Path bin = root.resolve("bin");
        Path wrapper = bin.resolve("pnpm");
        if (!Files.isRegularFile(entry) || !Files.isRegularFile(wrapper)) {
            Files.createDirectories(root);
            var request = HttpRequest.newBuilder(PNPM_ARCHIVE).timeout(Duration.ofMinutes(2))
                    .header("Accept", "application/octet-stream").GET().build();
            var response = HTTP.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) throw new IOException("无法下载 pnpm 运行时 HTTP " + response.statusCode());
            Path archive = root.resolve("pnpm.tgz");
            Files.write(archive, response.body());
            Process extractor = new ProcessBuilder("tar", "-xzf", archive.toString(), "-C", root.toString())
                    .redirectErrorStream(true).start();
            if (awaitCommand(extractor, Duration.ofSeconds(60)).exitCode() != 0) {
                throw new IOException("无法解压 pnpm 运行时");
            }
            Files.createDirectories(bin);
            Files.writeString(wrapper, "#!/bin/sh\nexec " + shellQuote(runtime.nodeCommand()) + " "
                    + shellQuote(entry.toString()) + " \"$@\"\n", StandardCharsets.UTF_8);
            try {
                Files.setPosixFilePermissions(wrapper, Set.of(
                        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
                        PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_EXECUTE,
                        PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_EXECUTE));
            } catch (UnsupportedOperationException ignored) {
                // Windows uses the node command directly when pnpm is already installed.
            }
        }
        if (!Files.isRegularFile(entry) || !Files.isRegularFile(wrapper))
            throw new IOException("pnpm 运行时文件不完整");
        return bin;
    }

    private static boolean hasPnpm() throws InterruptedException {
        try {
            Process process = new ProcessBuilder("pnpm", "--version").redirectErrorStream(true).start();
            return awaitCommand(process, Duration.ofSeconds(5)).exitCode() == 0;
        } catch (IOException | IllegalStateException failure) {
            return false;
        }
    }

    private static String pathOrEmpty(String path) {
        return path == null ? "" : path;
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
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

    private void collect() {
        processes.forEach((user, value) -> withAccount(user, false, () -> {
            if (processes.get(user) == value && (!value.process.isAlive() || System.nanoTime() - value.lastUsed > IDLE_NANOS))
                stop(user);
            return null;
        }));
    }

    private void stop(long user) {
        NativeProcess current = processes.remove(user);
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
    public void close() {
        closed = true;
        openings.forEach(task -> task.cancel(true));
        cleaner.shutdownNow();
        processes.keySet().forEach(user -> withAccount(user, true, () -> { stop(user); return null; }));
    }
}
