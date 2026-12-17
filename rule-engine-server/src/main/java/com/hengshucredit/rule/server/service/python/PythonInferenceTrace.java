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
    /** 标记引擎生成的阶段列表，日志投影时可与模型返回的普通列表区分。 */
    private static final class Steps extends ArrayList<Map<String, Object>> {
        private static final long serialVersionUID = 1L;
    }
    private Steps steps;

    /**
     * 记录追踪值之前判断对象是否来自本组件。
     *
     * @param value 待投影的追踪值
     * @return 是否为引擎创建的阶段列表
     */
    public static boolean isStageList(Object value) { return value instanceof Steps; }

    /**
     * 调用开始前绑定追踪标识，开启采集时新建有序阶段列表。
     *
     * @param traceId 本次模型调用的追踪标识
     * @param enabled 是否采集阶段明细
     */
    public void bind(String traceId, boolean enabled) {
        this.traceId = traceId;
        if (enabled) steps = new Steps();
    }

    /**
     * 进入阶段前判断是否需要记录诊断。
     *
     * @return 本次调用是否已分配阶段列表
     */
    public boolean enabled() { return steps != null; }
    /**
     * 在模型调用日志中附加本次执行的阶段信息。
     *
     * @return 按开始顺序排列的阶段，未开启采集时为空引用
     */
    public List<Map<String, Object>> steps() { return steps; }
    /**
     * 向运行时提交预测时沿用本次调用的追踪标识。
     *
     * @return 与任务及尝试标识共同用于关联的追踪号
     */
    String traceId() { return traceId; }

    /**
     * 将新阶段追加到追踪列表，调用方用自动关闭记录耗时并显式标记成功。
     *
     * @param type 阶段类型标识
     * @param label 阶段显示名称
     * @return 待填充的阶段，未启用时返回空引用
     */
    public Stage start(String type, String label) {
        if (!enabled()) return null;
        Stage stage = new Stage(type, label, steps.size() + 1, traceId);
        steps.add(stage.data);
        return stage;
    }

    /**
     * 包装一次字段映射操作，只向可选追踪写入映射前后的字段数。
     *
     * @param trace 可为空的调用追踪
     * @param type 阶段类型标识
     * @param label 阶段显示名称
     * @param input 用于统计输入字段数的映射
     * @param operation 实际执行的字段转换
     * @return 原映射操作产生的字段集合
     */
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

    /** 跟踪单次模型调用中的一个步骤。初始状态为失败，正常完成时调用 success，退出时由 close 记录耗时。 */
    public static final class Stage implements AutoCloseable {
        private final Map<String, Object> data = new LinkedHashMap<>();
        private final long started = System.nanoTime();

        /**
         * 初始化阶段名称、顺序和关联信息并开始计时。
         *
         * @param type 阶段类型标识
         * @param label 阶段显示名称
         * @param sequence 从1开始的阶段序号
         * @param traceId 本次模型调用的追踪标识
         */
        private Stage(String type, String label, int sequence, String traceId) {
            data.put("type", type);
            data.put("label", label);
            data.put("sequence", sequence);
            data.put("traceId", traceId);
            data.put("status", "FAILED");
        }

        /** 业务操作完整执行后将当前阶段标为成功，异常退出时保留初始失败状态。 */
        public void success() { data.put("status", "SUCCESS"); }

        /**
         * 在模型输出写回上下文后记录前后字段规模。
         *
         * @param outputFields 模型输出字段数
         * @param contextFields 写回后上下文字段数
         */
        public void writebackCounts(int outputFields, int contextFields) {
            data.put("input", Map.of("fieldCount", outputFields));
            data.put("output", Map.of("contextFieldCount", contextFields));
        }
        /** 退出阶段时按单调时钟差计算耗时，以整毫秒存入追踪记录。 */
        @Override public void close() { data.put("durationMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)); }
        /**
         * 调用运行时前记录任务归属及受控的输入摘要。
         *
         * @param task 任务标识
         * @param attempt 单次尝试标识
         * @param input 按追踪配置投影的请求信息
         */
        void request(String task, String attempt, Map<String, Object> input) {
            data.put("taskId", task);
            data.put("attemptId", attempt);
            data.put("input", input);
        }
        /**
         * 接收运行时结果码，未知值统一归为模型错误。
         *
         * @param code 协议返回的推理结果码
         */
        void outcome(String code) { data.put("outcome", OUTCOMES.contains(code) ? code : "MODEL_ERROR"); }
        /**
         * 校验预测结果后补入输出摘要。
         *
         * @param output 按追踪配置投影的响应信息
         */
        void response(Map<String, Object> output) { data.put("output", output); }

        /**
         * 核对追踪、任务和尝试标识后接入至多 16 个已知阶段。损坏或超限的摘要直接丢弃，已校验的预测结果不受影响。
         *
         * @param bytes 运行时返回的可选阶段摘要，最多8192字节
         */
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

        /**
         * 记录远端耗时或字节数前排除负数、小数和溢出值。
         *
         * @param node 远端摘要中的数值节点
         * @return 该值能否作为非负长整数记录
         */
        private static boolean nonnegative(JsonNode node) {
            return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= 0;
        }
    }
}
