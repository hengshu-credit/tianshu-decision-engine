package com.hengshucredit.rule.server.ai;

import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
    private static final String NATIVE_PROFILE = "tianshu-web";
    private static final String PNPM_VERSION = "11.25.0";
    private static final URI PNPM_ARCHIVE = URI.create("https://registry.npmjs.org/pnpm/-/pnpm-" + PNPM_VERSION + ".tgz");
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private static final Pattern ROOT_STORE_DIR = Pattern.compile("(?m)^storeDir[ \\t]*:[^\\r\\n]*$");
    private static final Pattern MODULES_STORE_DIR = Pattern.compile(
            "(?m)^(?:\"storeDir\"|storeDir)[ \\t]*:[ \\t]*(?:\"((?:\\\\.|[^\"\\\\])*)\"|'((?:''|[^'])*)'|([^\\r\\n#,]*?))[ \\t]*,?$");

    public record Page(String url) {}
    private record ProcessResult(int exitCode, String output) {}

    private static final class NativeProcess {
        final Process process;
        final String url;
        final String origin;
        final String bridgeToken;
        final String webToken;
        volatile long lastUsed = System.nanoTime();

        NativeProcess(Process process, String url, String origin, String bridgeToken) {
            this.process = process;
            this.url = url;
            this.origin = origin;
            this.bridgeToken = bridgeToken;
            this.webToken = queryToken(url);
        }
    }

    private final AiRuntime runtime;
    private final String publicOrigin;
    private final int serverPort;
    private final int nativePortBase;
    private final Map<Long, NativeProcess> processes = new ConcurrentHashMap<>();
    private final ScheduledExecutorService cleaner = Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task, "ai-native-market-cleanup");
        thread.setDaemon(true);
        return thread;
    });

    public AiNativeMarket(AiRuntime runtime,
                          @org.springframework.beans.factory.annotation.Value("${TIANSHU_DSH_NATIVE_PUBLIC_ORIGIN:}") String publicOrigin,
                          @org.springframework.beans.factory.annotation.Value("${server.port:8080}") int serverPort,
                          @org.springframework.beans.factory.annotation.Value("${TIANSHU_DSH_NATIVE_PORT_BASE:18760}") int nativePortBase) {
        this.runtime = runtime;
        this.publicOrigin = publicOrigin == null ? "" : publicOrigin.strip();
        this.serverPort = serverPort;
        if (nativePortBase < 1024 || nativePortBase > 65525)
            throw new IllegalArgumentException("TIANSHU_DSH_NATIVE_PORT_BASE 超出端口范围");
        this.nativePortBase = nativePortBase;
        cleaner.scheduleWithFixedDelay(this::collect, 1, 1, TimeUnit.MINUTES);
    }

    public synchronized Page open(long user, String session) {
        return open(user, session, "");
    }

    public synchronized Page open(long user, String session, String requestedOrigin) {
        if (session == null || session.isBlank()) throw new IllegalArgumentException("登录状态无效");
        String effectiveOrigin = publicOrigin.isBlank() ? normalizeOrigin(requestedOrigin) : publicOrigin;
        NativeProcess current = processes.get(user);
        if (current != null && current.process.isAlive() && Objects.equals(current.origin, effectiveOrigin)) {
            current.lastUsed = System.nanoTime();
            return new Page(current.url);
        }
        stop(user);
        try {
            Path home = runtime.profileHome(user);
            secureDirectory(home);
            ensureNativeProfile(home);
            repairPnpmStore(home.resolve("profiles/" + NATIVE_PROFILE));
            ensureMarketInstalled(home);
            NativeProcess started = start(home, user, effectiveOrigin);
            processes.put(user, started);
            return new Page(started.url);
        } catch (IOException | InterruptedException failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalArgumentException("原生 dsh-market 页面启动失败，请检查 Node、pnpm 和 Harness 运行时", failure);
        }
    }

    public synchronized void stop(long user, String session) {
        if (session == null || session.isBlank()) return;
        stop(user);
    }

    /** 仅允许当前存活的账户原生进程使用 SFTP 桥接令牌。 */
    public long bridgeUser(String token) {
        if (token == null || token.isBlank()) throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("SFTP 桥接令牌无效");
        for (var entry : processes.entrySet()) {
            NativeProcess process = entry.getValue();
            if (process.process.isAlive()
                    && (token.equals(process.bridgeToken) || token.equals(process.webToken))) {
                process.lastUsed = System.nanoTime();
                return entry.getKey();
            }
        }
        throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("SFTP 桥接令牌已失效");
    }

    /** 官方 Web 会把自身的 query token 作为 iframe 地址的一部分回传给 Host。 */
    private static String queryToken(String value) {
        try {
            String query = URI.create(value).getQuery();
            if (query == null) return "";
            for (String item : query.split("&")) {
                int separator = item.indexOf('=');
                if (separator > 0 && "token".equals(item.substring(0, separator)))
                    return java.net.URLDecoder.decode(item.substring(separator + 1), StandardCharsets.UTF_8);
            }
        } catch (IllegalArgumentException ignored) {
            // 无 query token 时仅使用进程内桥接令牌。
        }
        return "";
    }

    /**
     * Use a TianShu-owned profile instead of loading arbitrary bundles from the
     * user's old `web` profile. The profile is initialized once from the
     * official web baseline, then only dsh-market and the TianShu bridge are
     * installed into it.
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
    private static void repairPnpmStore(Path profile) throws IOException {
        Path modules = profile.resolve("node_modules/.modules.yaml");
        if (!Files.isRegularFile(modules)) return;
        Matcher modulesMatcher = MODULES_STORE_DIR.matcher(Files.readString(modules, StandardCharsets.UTF_8));
        if (!modulesMatcher.find()) return;
        String recorded = modulesMatcher.group(1) != null
                ? modulesMatcher.group(1).replace("\\\\", "\\").replace("\\\"", "\"")
                : modulesMatcher.group(2) != null
                ? modulesMatcher.group(2).replace("''", "'") : modulesMatcher.group(3).strip();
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
        Path manifest = profile.resolve("package.json");
        Path packageDirectory = profile.resolve("node_modules/dshmarket");
        if (!Files.isRegularFile(manifest) || !Files.isDirectory(packageDirectory)
                || !Files.readString(manifest, StandardCharsets.UTF_8).contains("\"dshmarket\"")) {
            ProcessResult result = runCommand(home, List.of("plugin", "--profile", NATIVE_PROFILE, "add", "dshmarket"), INSTALL_TIMEOUT);
            if (result.exitCode() != 0)
                throw new IllegalStateException("dsh-market 安装失败：" + tail(result.output()));
        }
        ensureTianshuContextInstalled(home);
    }

    private void ensureTianshuContextInstalled(Path home) throws IOException, InterruptedException {
        Path source = runtime.nativeTianshuContextPlugin();
        Path packageJson = source == null ? null : source.resolve("package.json");
        if (source == null || !Files.isRegularFile(packageJson))
            throw new IOException("未部署 dsh-tianshu-context 插件包");
        Path installed = home.resolve("profiles/" + NATIVE_PROFILE + "/node_modules/dsh-tianshu-context/package.json");
        if (Files.isRegularFile(installed)
                && Files.readString(installed, StandardCharsets.UTF_8).contains("\"name\": \"dsh-tianshu-context\"")
                && Files.readString(installed, StandardCharsets.UTF_8).contains("\"version\": \"0.2.1\"")) return;
        ProcessResult result = runCommand(home,
                List.of("plugin", "--profile", NATIVE_PROFILE, "add", source.toAbsolutePath().normalize().toString()), INSTALL_TIMEOUT);
        if (result.exitCode() != 0)
            throw new IllegalStateException("dsh-tianshu-context 安装失败：" + tail(result.output()));
    }

    private NativeProcess start(Path home, long user, String origin) throws IOException, InterruptedException {
        int port = nativePort(user);
        Path settingsPatch = ensureNativeSettingsPatch(home);
        var args = new ArrayList<String>(List.of(NATIVE_PROFILE, "--patch", settingsPatch.toString(), "--no-open", "--host",
                nativeBindHost(), "--port", String.valueOf(port)));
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
        ProcessBuilder builder = createCommand(home, args);
        String bridgeToken = java.util.UUID.randomUUID().toString();
        Path workspaceHome = home.resolve("sftp-ai").toAbsolutePath().normalize();
        secureDirectory(workspaceHome);
        builder.environment().put("HOME", workspaceHome.toString());
        builder.environment().put("USERPROFILE", workspaceHome.toString());
        builder.environment().put("TIANSHU_AI_NATIVE_SFTP_TOKEN", bridgeToken);
        builder.environment().put("TIANSHU_AI_NATIVE_SFTP_URL",
                "http://127.0.0.1:" + serverPort + "/api/ai/native-sftp");
        builder.environment().put("TIANSHU_AI_NATIVE_ENGINE_URL",
                "http://127.0.0.1:" + serverPort + "/api/ai/native-engine");
        Process process = builder.start();
        CompletableFuture<String> ready = new CompletableFuture<>();
        Thread outputReader = new Thread(() -> readOutput(process, ready), "ai-native-market-output");
        outputReader.setDaemon(true);
        outputReader.start();
        try {
            String url = ready.get(START_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            return new NativeProcess(process, publicUrl(url, port, advertised), origin, bridgeToken);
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

    private int nativePort(long user) {
        return nativePortBase + Math.floorMod(user, 10);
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

    /**
     * Keep every visible Harness mode available while limiting this embedded
     * Web profile to the web tools and the TianShu context plugin. Host file,
     * shell, terminal and plugin-manager rows remain disabled below.
     */
    private static String safePresetPatch(String id, int order, String prefix) {
        return "- id: preset-" + id + "\n"
                + "  config:\n"
                + "    id: " + id + "\n"
                + "    order: " + order + "\n"
                + "    plugins:\n"
                + "      - id: persona\n"
                + "        name: '@deepseek-ai/dsh-persona'\n"
                + "        config:\n"
                + "          prefix: '" + prefix + "'\n"
                + "          complete: true\n"
                + "          includeRuntimeContext: false\n"
                + "      - id: latest-reminder\n"
                + "        name: '@deepseek-ai/dsh-latest-reminder'\n"
                + "      - id: tianshu-context\n"
                + "        name: 'dsh-tianshu-context'\n"
                + "      - id: tool-registry-native\n"
                + "        name: '@deepseek-ai/dsh-tool-registry-native'\n"
                + "      - id: tool-web\n"
                + "        name: '@deepseek-ai/dsh-tool-web'\n"
                + "        config:\n"
                + "          fetch: true\n"
                + "          searchTimeoutMs: 60000\n"
                + "      - id: tool-bash\n"
                + "        name: '@deepseek-ai/dsh-tool-bash'\n"
                + "        disabled: !!js process.platform === 'win32'\n"
                + "      - id: tool-pwsh\n"
                + "        name: '@deepseek-ai/dsh-tool-pwsh'\n"
                + "        disabled: !!js process.platform !== 'win32'\n"
                + "      - id: tool-jobs\n"
                + "        name: '@deepseek-ai/dsh-tool-jobs'\n"
                + "      - id: tool-plugin-manager\n"
                + "        name: '@deepseek-ai/dsh-plugin-manager/tools'\n"
                + "      - id: tool-fs\n"
                + "        name: '@deepseek-ai/dsh-tool-fs'\n"
                + "      - id: tool-fs-search\n"
                + "        name: '@deepseek-ai/dsh-tool-fs-search'\n"
                + "        config:\n"
                + "          sampleOverCapGlobResults: false\n"
                + "      - id: compaction\n"
                + "        name: cordis:group\n"
                + "        group: true\n"
                + "        isolate:\n"
                + "          compaction: true\n"
                + "        config:\n"
                + "          - id: compaction-basic\n"
                + "            name: '@deepseek-ai/dsh-compaction-basic'\n"
                + "          - id: command-compact\n"
                + "            name: '@deepseek-ai/dsh-command-compact'\n";
    }

    /**
     * Configure the native Web profile without changing the user's editable profile.
     * The overlay is launcher-scoped, so the user's editable profile remains
     * untouched and the official settings page keeps all other sections.
     */
    private Path ensureNativeSettingsPatch(Path home) throws IOException {
        Path module = runtime.nativeSettingsModule();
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
        Path picker = ensureNativeSftpPackage(home);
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
                + "    - id: tianshu-sftp-directory-picker\n"
                + "      name: '" + pickerName + "'\n"
                // 所有模式都使用同一套天枢上下文、Web、终端和插件管理工具。
                // 宿主文件工具仍由下面的全局禁用项限制。
                + "- id: agent-preset-registry\n"
                + "  config:\n"
                + "    default: chat\n"
                + "- id: preset-chat\n"
                + "  config:\n"
                + "    id: chat\n"
                + "    order: 2\n"
                + "    plugins:\n"
                + "      - id: persona\n"
                + "        name: '@deepseek-ai/dsh-persona'\n"
                + "        config:\n"
                + "          prefix: '该助手为DeepSeek，由深度求索公司创造。'\n"
                + "          complete: true\n"
                + "          includeRuntimeContext: false\n"
                + "      - id: optional-working-directory-context\n"
                + "        name: '@deepseek-ai/dsh-working-directory-context'\n"
                + "        config:\n"
                + "          required: false\n"
                + "      - id: latest-reminder\n"
                + "        name: '@deepseek-ai/dsh-latest-reminder'\n"
                + "      - id: tianshu-context\n"
                + "        name: 'dsh-tianshu-context'\n"
                + "      - id: tool-registry-native\n"
                + "        name: '@deepseek-ai/dsh-tool-registry-native'\n"
                + "      - id: tool-web\n"
                + "        name: '@deepseek-ai/dsh-tool-web'\n"
                + "        config:\n"
                + "          fetch: true\n"
                + "          searchTimeoutMs: 60000\n"
                + "      - id: tool-bash\n"
                + "        name: '@deepseek-ai/dsh-tool-bash'\n"
                + "        disabled: !!js process.platform === 'win32'\n"
                + "      - id: tool-pwsh\n"
                + "        name: '@deepseek-ai/dsh-tool-pwsh'\n"
                + "        disabled: !!js process.platform !== 'win32'\n"
                + "      - id: tool-jobs\n"
                + "        name: '@deepseek-ai/dsh-tool-jobs'\n"
                + "      - id: tool-plugin-manager\n"
                + "        name: '@deepseek-ai/dsh-plugin-manager/tools'\n"
                + "      - id: tool-fs\n"
                + "        name: '@deepseek-ai/dsh-tool-fs'\n"
                + "      - id: tool-fs-search\n"
                + "        name: '@deepseek-ai/dsh-tool-fs-search'\n"
                + "        config:\n"
                + "          sampleOverCapGlobResults: false\n"
                + "      - id: compaction\n"
                + "        name: cordis:group\n"
                + "        group: true\n"
                + "        isolate:\n"
                + "          compaction: true\n"
                + "        config:\n"
                + "          - id: compaction-basic\n"
                + "            name: '@deepseek-ai/dsh-compaction-basic'\n"
                + "          - id: command-compact\n"
                + "            name: '@deepseek-ai/dsh-command-compact'\n"
                + safePresetPatch("standard", 1, "You are a coding assistant for the TianShu decision engine.")
                + safePresetPatch("ptc", 3, "You are a batch-oriented TianShu decision engine assistant.")
                + safePresetPatch("minimal", 4, "You are a minimal TianShu decision engine assistant.")
                + safePresetPatch("cordis", 5, "You are a TianShu assistant that can explain and extend the Harness workspace.")
                + "- id: tool-bash\n  disabled: !!js process.platform === 'win32'\n"
                + "- id: tool-pwsh\n  disabled: !!js process.platform !== 'win32'\n"
                + "- id: tool-jobs\n  disabled: false\n"
                + "- id: ui-sidebar-files\n  disabled: false\n"
                + "- id: ui-sidebar-terminal\n  disabled: false\n"
                + "- id: terminal-controller\n  disabled: false\n"
                + "- id: plugin-manager\n  disabled: false\n"
                + "- id: tool-plugin-manager\n  disabled: false\n"
                + "- id: tool-fs\n  disabled: false\n"
                + "- id: tool-fs-search\n  disabled: false\n"
                + "- id: subprocess\n"
                + "  name: '@deepseek-ai/dsh-subprocess-local'\n"
                + "  disabled: false\n";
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
    private Path ensureNativeSftpPackage(Path home) throws IOException {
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
        return target;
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
            if (!extractor.waitFor(60, TimeUnit.SECONDS) || extractor.exitValue() != 0) {
                destroy(extractor);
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

    private static boolean hasPnpm() {
        try {
            Process process = new ProcessBuilder("pnpm", "--version").redirectErrorStream(true).start();
            boolean completed = process.waitFor(5, TimeUnit.SECONDS);
            if (!completed) destroy(process);
            return completed && process.exitValue() == 0;
        } catch (IOException | InterruptedException failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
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

    private synchronized void collect() {
        long now = System.nanoTime();
        processes.forEach((user, value) -> {
            if (!value.process.isAlive() || now - value.lastUsed > IDLE_NANOS) stop(user);
        });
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
    public synchronized void close() {
        cleaner.shutdownNow();
        processes.keySet().forEach(this::stop);
    }
}
