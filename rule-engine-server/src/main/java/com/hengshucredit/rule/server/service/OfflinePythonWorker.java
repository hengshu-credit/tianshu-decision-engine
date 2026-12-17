package com.hengshucredit.rule.server.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.model.entity.RuleModel;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 只读预置的专属根文件系统。宿主仅通过匿名管道传输模型入参和输出，不继承宿主环境。 */
final class OfflinePythonWorker {
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final int LIMIT = 8 << 20;
    private static final String PROGRAM = """
            import json, pathlib, sys, contextlib, resource
            resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
            with contextlib.redirect_stdout(sys.stderr):
                from tianshu_runtime.contract import ModelExecutor
                config = json.loads(pathlib.Path('/execution.json').read_bytes())
                request = json.load(sys.stdin)
                for key, expected in request['identity'].items():
                    if config.get(key) != expected:
                        raise ValueError('offline model identity mismatch')
                config.pop('warmupCases', None)
                worker = ModelExecutor(pathlib.Path('/model'), config)
                try:
                    output = worker.execute(request['inputs'])
                finally:
                    worker.shutdown()
            json.dump(output, sys.stdout, allow_nan=False)
            """;

    private OfflinePythonWorker() {}

    static final class Unavailable extends IllegalStateException {
        Unavailable(String message) { super(message); }
    }

    static ProcessBuilder command(Path root) {
        var builder = new ProcessBuilder(List.of("/usr/bin/bwrap", "--unshare-all", "--unshare-net",
                "--new-session", "--die-with-parent", "--cap-drop", "ALL", "--clearenv",
                "--ro-bind", root.toString(), "/", "--tmpfs", "/tmp", "--dev", "/dev", "--proc", "/proc",
                "--chdir", "/model", "/usr/bin/python3", "-I", "-B", "-c", PROGRAM));
        builder.environment().clear();
        return builder.redirectError(ProcessBuilder.Redirect.DISCARD);
    }

    static Map<String, Object> predict(String base, RuleModel model, Map<String, Object> inputs, int timeout) {
        if (base == null || base.isBlank() || !Files.isExecutable(Path.of("/usr/bin/bwrap"))) {
            throw new Unavailable("尚未配置独立 Python 离线环境或系统无法提供网络隔离");
        }
        try {
            var config = JSON.readTree(model.getModelConfig());
            String execution = config.path("executionDigest").asText();
            var identity = new java.util.LinkedHashMap<String, String>();
            for (String key : List.of("executionDigest", "envDigest", "packageDigest", "contractDigest")) {
                String digest = config.path(key).asText();
                if (!digest.matches("[0-9a-f]{64}")) throw new Unavailable("缺少 Python 执行版本摘要");
                identity.put(key, digest);
            }
            if (!identity.get("packageDigest").equals(model.getModelDigest())) throw new Unavailable("Python 模型版本不匹配");
            Path basePath = Path.of(base).toRealPath();
            Path root = basePath.resolve(execution);
            if (basePath.getParent() == null || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(root.resolve("execution.json"), LinkOption.NOFOLLOW_LINKS)
                    || !Files.isDirectory(root.resolve("model"), LinkOption.NOFOLLOW_LINKS)) {
                throw new Unavailable("未预装选定版本的 Python 离线模型及依赖");
            }
            byte[] input = JSON.writeValueAsBytes(Map.of("identity", identity, "inputs", inputs));
            if (input.length > LIMIT) throw new Unavailable("Python 离线输入超过限制");
            Process process = command(root).start();
            try {
                process.onExit().orTimeout(timeout, TimeUnit.MILLISECONDS).exceptionally(failure -> {
                    process.destroyForcibly();
                    return null;
                });
                try (var stdin = process.getOutputStream()) { stdin.write(input); }
                byte[] output;
                try (var stdout = process.getInputStream()) { output = stdout.readNBytes(LIMIT + 1); }
                if (output.length > LIMIT || !process.waitFor(timeout, TimeUnit.MILLISECONDS) || process.exitValue() != 0) {
                    throw new Unavailable("Python 离线环境校验或推理失败");
                }
                return JSON.readValue(output, new TypeReference<Map<String, Object>>() {});
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
        } catch (IOException error) {
            throw new Unavailable("Python 离线环境不可用或返回无效");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Unavailable("Python 离线推理被中断");
        }
    }
}
