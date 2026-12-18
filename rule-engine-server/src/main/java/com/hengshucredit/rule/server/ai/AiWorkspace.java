package com.hengshucredit.rule.server.ai;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** 一次任务一个隔离环境，模型和客户端不能指定宿主命令、镜像、挂载或网络。 */
@Service
final class AiWorkspace {
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final int LIMIT = 15 << 20;
    private final Map<AiRuntime.Key, Job> jobs = new ConcurrentHashMap<>();
    private final AiRuntime runtime;
    private final AiFiles files;

    AiWorkspace(AiRuntime runtime, AiFiles files) {
        this.runtime = runtime;
        this.files = files;
    }

    record Step(String action, String selector, String value, String filename, String data, String mimeType) {
        Step(String action, String selector, String value) {
            this(action, selector, value, null, null, null);
        }
    }
    record Task(String conversation, String permissionMode, String kind, String command, String url, List<Step> steps,
                Boolean networkAccess) {
        Task(String conversation, String permissionMode, String kind, String command, String url, List<Step> steps) {
            this(conversation, permissionMode, kind, command, url, steps, null);
        }
        void validate(AiCatalog.Capabilities policy) {
            policy.require(kind, permissionMode, networkAccess);
            if ("terminal".equals(kind)) {
                if (command == null || command.isBlank() || command.length() > 32000 || command.indexOf(0) >= 0
                        || url != null || steps != null) throw new IllegalArgumentException("请只提交一段有效的终端命令");
                return;
            }
            if (command != null || url == null || url.length() > 2048 || steps == null || steps.size() > 12)
                throw new IllegalArgumentException("请指定网页地址和最多 12 个步骤");
            URI uri = URI.create(url);
            if (uri.getHost() == null || uri.getRawUserInfo() != null ||
                    !policy.browserOrigins(networkAccess).contains(uri.getScheme() + "://" + uri.getRawAuthority()))
                throw new IllegalArgumentException("网页来源未获授权");
            for (Step step : steps) {
                if (step == null || step.action == null || !Set.of("click","fill","enter","scroll","wait","upload").contains(step.action)
                        || step.selector == null || step.selector.isBlank() || step.selector.length() > 512
                        || ("fill".equals(step.action) ? step.value == null || step.value.length() > 2000 : step.value != null)
                        || ("upload".equals(step.action) ? step.filename == null || step.filename.length() > 255
                        || step.filename.startsWith(".") || step.filename.contains("/") || step.filename.contains("\\")
                        || step.filename.chars().anyMatch(c -> c < 32 || c == 127)
                        || step.data == null || step.data.length() > 14000000
                        || step.mimeType != null && step.mimeType.length() > 128
                        : step.filename != null || step.data != null || step.mimeType != null))
                    throw new IllegalArgumentException("浏览器操作或目标无效");
            }
        }
    }
    record BrowserResult(String title, String url, String text, int requests, int blocked, String screenshot,
                         List<AiFiles.Delivery> deliveries) {}
    record BrowserOutput(String title, String url, String text, int requests, int blocked, String screenshot,
                         List<FileData> files) {}
    record FileData(String name, byte[] data) {}
    record ProcessOutput(int exitCode, String stdout, String stderr, List<FileData> files) {}
    record TerminalResult(int exitCode, String stdout, String stderr, List<AiFiles.Delivery> deliveries) {}
    private record Job(Process process, String container) {
        void cancel() {
            if (!process.isAlive()) return;
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            if (container == null) return;
            // 杀掉 CLI 不会停止 daemon 内的任务。名称由本服务随机分配，容器也有独立的硬超时。
            try {
                var cleanup = new ProcessBuilder("docker", "rm", "-f", container)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
                cleanup.onExit().orTimeout(5, TimeUnit.SECONDS).exceptionally(e -> { cleanup.destroyForcibly(); return null; });
            } catch (IOException ignored) {
                // daemon 暂不可用时由容器内 timeout 和 --rm 负责回收。
            }
        }
    }

    static ProcessBuilder terminal(String container) throws IOException {
        String runner = new ClassPathResource("ai/terminal.py").getContentAsString(StandardCharsets.UTF_8);
        return new ProcessBuilder("docker", "run", "--rm", "-i", "--name", container, "--pull=never",
                "--network=none", "--log-driver=none", "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
                "--user=65534:65534", "--pids-limit=48", "--memory=256m", "--memory-swap=256m", "--cpus=1",
                "--tmpfs=/tmp:rw,nosuid,nodev,noexec,size=64m,mode=1777", "--workdir=/tmp",
                "python:3.12-alpine", "timeout", "-s", "KILL", "20", "python3", "-I", "-B", "-c", runner)
                .redirectError(ProcessBuilder.Redirect.DISCARD);
    }

    private synchronized Job start(AiRuntime.Key key, boolean terminal) throws IOException {
        if (jobs.size() >= 8 || jobs.keySet().stream().anyMatch(k -> k.user() == key.user()))
            throw new IllegalArgumentException("隔离工具忙，请等待上一次操作结束");
        String name = terminal ? "tianshu-ai-" + UUID.randomUUID() : null;
        var job = new Job((terminal ? terminal(name) : runtime.browserProcess()).start(), name);
        jobs.put(key, job);
        return job;
    }

    Object run(AiRuntime.Key key, Task task, AiCatalog.Capabilities policy, Runnable check) {
        task.validate(policy);
        boolean terminal = "terminal".equals(task.kind());
        check.run();
        try {
            Job job = start(key, terminal);
            Process process = job.process();
            try {
                process.onExit().orTimeout(35, TimeUnit.SECONDS).exceptionally(error -> { job.cancel(); return null; });
                try (var input = process.getOutputStream()) {
                    JSON.writeValue(input, terminal ? Map.of("command", task.command())
                            : Map.of("task", task, "origins", policy.browserOrigins(task.networkAccess())));
                }
                byte[] output;
                try (var stream = process.getInputStream()) { output = stream.readNBytes(LIMIT + 1); }
                if (output.length > LIMIT || !process.waitFor(2, TimeUnit.SECONDS) || process.exitValue() != 0)
                    throw new IOException("invalid task output");
                Runnable guard = () -> {
                    if (jobs.get(key) != job) throw new IllegalArgumentException("任务已停止");
                    check.run();
                };
                guard.run();
                if (!terminal) {
                    var browser = JSON.readValue(output, BrowserOutput.class);
                    if (browser.files() == null || browser.files().size() > 6)
                        throw new IOException("invalid browser files");
                    var deliveries = new ArrayList<AiFiles.Delivery>();
                    int remaining = AiFiles.MAX_BYTES;
                    for (var file : browser.files()) {
                        if (file == null || file.data() == null || (remaining -= file.data().length) < 0)
                            throw new IOException("invalid browser file");
                        deliveries.add(files.deliverBytes(file.name(), file.data(), true, task.permissionMode(), guard));
                    }
                    guard.run();
                    return new BrowserResult(browser.title(), browser.url(), browser.text(), browser.requests(),
                            browser.blocked(), browser.screenshot(), deliveries);
                }
                var result = JSON.readValue(output, ProcessOutput.class);
                if (result.files() == null || result.files().size() > 6 || result.stdout() == null || result.stderr() == null
                        || result.stdout().length() > 17000 || result.stderr().length() > 17000)
                    throw new IOException("invalid terminal output");
                var deliveries = new ArrayList<AiFiles.Delivery>();
                int remaining = AiFiles.MAX_BYTES;
                for (var file : result.files()) {
                    if (file == null || file.data() == null || (remaining -= file.data().length) < 0 || result.exitCode() != 0)
                        throw new IOException("invalid file output");
                    deliveries.add(files.deliverBytes(file.name(), file.data(), true, task.permissionMode(), guard));
                }
                guard.run();
                return new TerminalResult(result.exitCode(), result.stdout(), result.stderr(), deliveries);
            } finally {
                jobs.remove(key, job);
                job.cancel();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("工具执行中断");
        } catch (IOException failure) {
            throw new IllegalArgumentException(terminal ? "终端不可用、超时或导出无效，请核对 Docker 镜像和文件限制"
                    : "浏览器未完成操作，请检查授权站点、选择器、超时或 Chromium 安装");
        }
    }

    synchronized void stop(AiRuntime.Key key) {
        var job = jobs.remove(key);
        if (job != null) job.cancel();
    }

    @PreDestroy synchronized void close() { jobs.keySet().forEach(this::stop); }
}
