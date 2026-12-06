package com.hengshucredit.rule.server.service.python;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** 一次实际模型调用的诊断。默认记录计数、耗时、协议状态与身份，可选标量按部署配置投影。 */
public final class PythonInferenceTrace {
    private static final ObjectMapper READER = new ObjectMapper();
    private static final Map<String, String> LABELS = Map.of(
            "INFER_RECEIVE", "Runtime 接收请求", "WORKER_QUEUE", "等待 Python 工作进程",
            "WORKER_EXECUTE", "Python 工作进程执行", "INFER_COMPLETE", "Runtime 完成推理");
    private static final Set<String> OUTCOMES = Set.of("SUCCESS", "TIMEOUT", "CANCELLED", "UNAVAILABLE",
            "NOT_ACCEPTED", "UNKNOWN_OUTCOME", "INVALID_INPUT", "MODEL_ERROR");
    private String traceId = "";
    private static final class Steps extends ArrayList<Map<String, Object>> {
        private static final long serialVersionUID = 1L;
    }
    private Steps steps;

    public static boolean isStageList(Object value) { return value instanceof Steps; }

    public void bind(String traceId, boolean enabled) {
        this.traceId = traceId;
        if (enabled) steps = new Steps();
    }

    public boolean enabled() { return steps != null; }
    public List<Map<String, Object>> steps() { return steps; }
    String traceId() { return traceId; }

    public Stage start(String type, String label) {
        if (!enabled()) return null;
        Stage stage = new Stage(type, label, steps.size() + 1, traceId);
        steps.add(stage.data);
        return stage;
    }

    public static Map<String, Object> map(PythonInferenceTrace trace, String type, String label,
                                          Map<String, Object> input, Supplier<Map<String, Object>> operation) {
        if (trace == null || !trace.enabled()) return operation.get();
        try (Stage stage = trace.start(type, label)) {
            stage.data.put("input", Map.of("fieldCount", input.size()));
            Map<String, Object> result = operation.get();
            stage.data.put("output", Map.of("fieldCount", result.size()));
            stage.success();
            return result;
        }
    }

    public static final class Stage implements AutoCloseable {
        private final Map<String, Object> data = new LinkedHashMap<>();
        private final long started = System.nanoTime();

        private Stage(String type, String label, int sequence, String traceId) {
            data.put("type", type);
            data.put("label", label);
            data.put("sequence", sequence);
            data.put("traceId", traceId);
            data.put("status", "FAILED");
        }

        public void success() { data.put("status", "SUCCESS"); }

        public void writebackCounts(int outputFields, int contextFields) {
            data.put("input", Map.of("fieldCount", outputFields));
            data.put("output", Map.of("contextFieldCount", contextFields));
        }
        @Override public void close() { data.put("durationMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)); }
        void request(String task, String attempt, Map<String, Object> input) {
            data.put("taskId", task);
            data.put("attemptId", attempt);
            data.put("input", input);
        }
        void outcome(String code) { data.put("outcome", OUTCOMES.contains(code) ? code : "MODEL_ERROR"); }
        void response(Map<String, Object> output) { data.put("output", output); }

        /** 可选遥测即使损坏也不影响已校验的预测；未知字段和阶段不进入引擎日志。 */
        void runtimeStages(ByteString bytes) {
            if (bytes.isEmpty() || bytes.size() > 8192) return;
            try {
                JsonNode root = READER.readTree(bytes.newInput());
                if (root == null || !data.get("traceId").equals(root.path("traceId").textValue())
                        || !data.get("taskId").equals(root.path("taskId").textValue())
                        || !data.get("attemptId").equals(root.path("attemptId").textValue())) return;
                JsonNode stages = root.path("stages");
                if (!stages.isArray() || stages.size() > 16) return;
                List<Map<String, Object>> children = new ArrayList<>();
                for (JsonNode remote : stages) {
                    String type = remote.path("stage").asText("");
                    String outcome = remote.path("outcome").asText("");
                    if (!LABELS.containsKey(type) || !OUTCOMES.contains(outcome)) continue;
                    Map<String, Object> child = new LinkedHashMap<>();
                    child.put("sequence", children.size() + 1);
                    child.put("type", type);
                    child.put("label", LABELS.get(type));
                    child.put("outcome", outcome);
                    child.put("status", "SUCCESS".equals(outcome) ? "SUCCESS" : "FAILED");
                    for (String id : List.of("traceId", "taskId", "attemptId")) child.put(id, data.get(id));
                    if (nonnegative(remote.path("elapsedMs"))) child.put("durationMs", remote.get("elapsedMs").longValue());
                    if (nonnegative(remote.path("inputBytes"))) child.put("input", Map.of("bytes", remote.get("inputBytes").longValue()));
                    if (nonnegative(remote.path("outputBytes"))) child.put("output", Map.of("bytes", remote.get("outputBytes").longValue()));
                    String generation = remote.path("generation").asText("");
                    if (generation.matches("[0-9a-f]{32}")) child.put("generation", generation);
                    children.add(child);
                }
                if (!children.isEmpty()) data.put("children", children);
            } catch (IOException invalidDiagnostics) {
                // 舍弃可选的旧版或不兼容摘要。Java 观测的发送、结果和耗时仍然有效。
            }
        }

        private static boolean nonnegative(JsonNode node) {
            return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= 0;
        }
    }
}
