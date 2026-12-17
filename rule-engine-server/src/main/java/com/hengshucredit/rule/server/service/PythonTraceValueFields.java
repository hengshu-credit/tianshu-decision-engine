package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson2.JSONWriter;
import com.alibaba.fastjson2.annotation.JSONField;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.hengshucredit.rule.model.dto.RuleTraceFrame;
import com.hengshucredit.rule.server.python.protocol.ModelKey;
import com.hengshucredit.rule.server.service.python.PythonInferenceTrace;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 按经签名的项目/模型身份选择少量原生标量；配置只在启动时读取。 */
@Component
public final class PythonTraceValueFields {
    /**
     * 封装Python模型追踪使用的身份信息。
     *
     * @param project 当前项目记录
     * @param model 当前模型配置
     */
    private record Identity(String project, String model) {}
    /**
     * 封装Python模型追踪使用的字段列表。
     *
     * @param inputs 输入集合
     * @param outputs 输出集合
     */
    private record Fields(List<String> inputs, List<String> outputs) {}
    private static final Object OMIT = new Object();
    private static final long MAX_SAFE_INTEGER = (1L << 53) - 1;
    private static final BigDecimal MIN_NORMAL = BigDecimal.valueOf(Double.MIN_NORMAL);
    private final Map<Identity, Fields> models;
    private final List<List<Object>> masks = new ArrayList<>();

    /**
     * 初始化Python模型追踪的运行参数。
     *
     * @param env 环境
     */
    public PythonTraceValueFields(Environment env) {
        String config = env.getProperty("RULE_PYTHON_TRACE_VALUE_FIELDS", "");
        Map<Identity, Fields> configured = Map.of();
        try {
            if (!config.isBlank() && safeMasks(env.getProperty("rule-engine.trace.mask-paths", ""))) {
                configured = readConfig(config);
            }
        } catch (IOException | IllegalArgumentException invalid) {
            LoggerFactory.getLogger(getClass()).warn("Python 追踪字段配置无效，已退回数量摘要");
        }
        models = configured;
    }

    /**
     * 收集可用于脱敏的模型字段路径。
     *
     * @param paths 待处理的路径集合
     * @return 本次操作是否成功
     */
    private boolean safeMasks(String paths) {
        if (paths.isBlank()) return true;
        // 旧路径可能遮盖经过改名、映射或转换的来源。无法证明字段可公开时只保留计数。
        if (paths.length() > 16384) return false;
        for (String path : paths.split(",")) {
            if (path.isBlank()) continue;
            List<Object> tokens = TracePayloadSanitizer.parsePath(path.trim());
            if (tokens.size() < 8 || !index(tokens.get(1))) return false;
            int i = 2;
            while (i + 1 < tokens.size() && "children".equals(tokens.get(i)) && index(tokens.get(i + 1))) i += 2;
            int remaining = tokens.size() - i;
            if ((remaining != 6 && remaining != 7)
                    || !"events".equals(tokens.get(i)) || !index(tokens.get(i + 1))
                    || !"traceSteps".equals(tokens.get(i + 2)) || !index(tokens.get(i + 3))
                    || !List.of("input", "output").contains(tokens.get(i + 4))
                    || !"selectedValues".equals(tokens.get(i + 5))) return false;
            if (remaining == 7 && (!(tokens.get(i + 6) instanceof String field)
                    || "*".equals(field) || TracePayloadSanitizer.WILDCARD.equals(field))) return false;
            masks.add(tokens);
        }
        return true;
    }

    /**
     * 按标识建立追踪字段索引。供 {@code safeMasks} 使用。
     *
     * @param token 用于核验访问身份的令牌
     * @return 本次操作是否成功
     */
    private static boolean index(Object token) {
        return token instanceof Integer || TracePayloadSanitizer.WILDCARD.equals(token);
    }

    /**
     * 读取追踪需要的Python模型配置。
     *
     * @param config 当前使用的配置
     * @return 追踪需要的Python模型配置
     * @throws IOException 解析模型追踪字段配置失败
     */
    private static Map<Identity, Fields> readConfig(String config) throws IOException {
        if (config.length() > 65536) throw new IllegalArgumentException();
        JsonNode root = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build().readTree(config);
        if (root == null || !root.isObject()) throw new IllegalArgumentException();
        Map<Identity, Fields> result = new HashMap<>();
        for (var project : root.properties()) {
            if (!validId(project.getKey(), true) || !project.getValue().isObject()) throw new IllegalArgumentException();
            for (var model : project.getValue().properties()) {
                var entry = model.getValue();
                if (result.size() >= 256 || !validId(model.getKey(), false) || !entry.isObject()
                        || entry.properties().stream().anyMatch(p -> !List.of("inputs", "outputs").contains(p.getKey())))
                    throw new IllegalArgumentException();
                result.put(new Identity(project.getKey(), model.getKey()), new Fields(names(entry.path("inputs")), names(entry.path("outputs"))));
            }
        }
        return Map.copyOf(result);
    }

    /**
     * 判断标识能否用于定位字段。供 {@code readConfig} 使用。
     *
     * @param id 目标记录的标识
     * @param global 是否全局
     * @return 满足条件时返回 true，否则返回 false
     */
    private static boolean validId(String id, boolean global) {
        return (global && "0".equals(id)) || (id.matches("[1-9][0-9]{0,18}") && Long.parseLong(id) > 0);
    }

    /**
     * 收集允许处理的字段名。供 {@code readConfig} 使用。
     *
     * @param values 按字段名或资源键组织的取值
     * @return 允许处理的字段名列表
     */
    private static List<String> names(JsonNode values) {
        if (values.isMissingNode()) return List.of();
        if (!values.isArray() || values.size() > 16) throw new IllegalArgumentException();
        List<String> names = new ArrayList<>();
        for (var value : values) {
            String name = value.textValue();
            if (name == null || name.isBlank() || name.length() > 128 || name.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException();
            if (!names.contains(name)) names.add(name);
        }
        return List.copyOf(names);
    }

    /**
     * 筛选时只读获准的顶层键；不序列化或迭代预测报文。
     *
     * @param model 当前模型配置
     * @param input 是否输入数据
     * @param values 按字段名或资源键组织的取值
     * @param bytes 原始字节序列
     * @return 根据追踪配置筛选出的字段摘要
     */
    public Map<String, Object> summary(ModelKey model, boolean input, Map<String, Object> values, int bytes) {
        Map<String, Object> counts = Map.of("fieldCount", values.size(), "bytes", bytes);
        if (models.isEmpty()) return counts;
        Fields fields = models.get(new Identity(model.getProjectId(), model.getModelId()));
        if (fields == null) return counts;
        Map<String, Object> selected = new LinkedHashMap<>();
        for (String name : input ? fields.inputs() : fields.outputs()) {
            Object value = values.get(name);
            if (value == null && !values.containsKey(name)) continue;
            Object projected = scalar(value);
            if (projected != OMIT) selected.put(name, projected);
        }
        return selected.isEmpty() ? counts : new Pending(counts, selected);
    }

    /**
     * 判断当前值是否为标量。供 {@code summary} 使用。
     *
     * @param value 待处理的原值
     * @return 标量
     */
    private static Object scalar(Object value) {
        if (value == null || value instanceof Boolean || value instanceof Byte || value instanceof Short
                || value instanceof Integer) return value;
        if (value instanceof Long n) {
            return n >= -MAX_SAFE_INTEGER && n <= MAX_SAFE_INTEGER ? n : exact("integer", n.toString());
        }
        if (value.getClass() == BigInteger.class) {
            BigInteger n = (BigInteger) value;
            if (n.abs().bitLength() > 112) return OMIT;
            return n.abs().bitLength() <= 53 ? n : exact("integer", n.toString());
        }
        BigDecimal decimal;
        if (value.getClass() == BigDecimal.class) {
            decimal = (BigDecimal) value;
            if (decimal.scale() < -308 || decimal.scale() > 308 || decimal.unscaledValue().bitLength() > 112) return OMIT;
        } else if (value instanceof Float n && Float.isFinite(n)) {
            if (Float.floatToRawIntBits(n) == Integer.MIN_VALUE) return exact("decimal", "-0.0");
            decimal = new BigDecimal(n.toString());
        } else if (value instanceof Double n && Double.isFinite(n)) {
            if (Double.doubleToRawLongBits(n) == Long.MIN_VALUE) return exact("decimal", "-0.0");
            decimal = BigDecimal.valueOf(n);
        } else {
            return OMIT;
        }
        BigDecimal normalized = decimal.stripTrailingZeros();
        boolean safe = normalized.scale() <= 0
                ? normalized.abs().compareTo(BigDecimal.valueOf(MAX_SAFE_INTEGER)) <= 0
                : normalized.precision() <= 15 && normalized.abs().compareTo(MIN_NORMAL) >= 0;
        return safe ? value : exact("decimal", decimal.toString());
    }

    // 浏览器 JSON.parse 会将数值转换为二进制 double；仅从已校验数值生成精确文本。
    /**
     * 按完整路径核对字段。供 {@code scalar} 使用。
     *
     * @param type 用于选择处理分支的类型
     * @param number 数值
     * @return 包含{@code type}、{@code exact}字段的映射
     */
    private static Map<String, String> exact(String type, String number) {
        return Map.of("type", type, "exact", number);
    }

    /** 规则帧完成前，Map 只有计数，因此模块日志、检查点及异常返回不能抢先序列化原值。 */
    private static final class Pending extends LinkedHashMap<String, Object> {
        private static final long serialVersionUID = 1L;
        final Map<String, Object> selected;
        /**
         * 构造待处理，供Python模型追踪使用。
         *
         * @param counts 计数
         * @param selected 当前选中项
         */
        Pending(Map<String, Object> counts, Map<String, Object> selected) { super(counts); this.selected = selected; }
    }

    /**
     * 显式 null 必须区别于未出现的原生字段，包括持久化所用的 Fastjson。
     *
     * @param fieldCount 字段数量
     * @param bytes 原始字节序列
     * @param selectedValues 所选取值
     */
    public record Summary(Object fieldCount, Object bytes,
            @JSONField(serializeFeatures = JSONWriter.Feature.WriteNulls) Object selectedValues) {}

    /**
     * 发布经处理的追踪字段数据。调用入口见 {@code RuleRuntimeInvoker.completeRoot}。
     *
     * @param root 遍历的根节点
     */
    public void publish(RuleTraceFrame root) {
        if (!models.isEmpty()) publish(root, List.of("$", 0));
    }

    /**
     * 发布经处理的追踪字段数据。供 {@code RuleRuntimeInvoker.completeRoot} 使用。
     *
     * @param frame 调用帧
     * @param path 路径片段集合
     */
    private void publish(RuleTraceFrame frame, List<Object> path) {
        for (int i = 0; i < frame.getEvents().size(); i++) {
            if (!(frame.getEvents().get(i) instanceof Map<?, ?> event)
                    || !PythonInferenceTrace.isStageList(event.get("traceSteps"))) continue;
            List<?> steps = (List<?>) event.get("traceSteps");
            for (int j = 0; j < steps.size(); j++) {
                if (!(steps.get(j) instanceof Map<?, ?> stage) || !"PYTHON_INFER".equals(stage.get("type"))) continue;
                for (String side : List.of("input", "output")) {
                    if (!(stage.get(side) instanceof Pending pending)) continue;
                    List<Object> target = new ArrayList<>(path);
                    target.addAll(List.of("events", i, "traceSteps", j, side, "selectedValues"));
                    @SuppressWarnings("unchecked")
                    Map<String, Object> owned = (Map<String, Object>) stage;
                    owned.put(side, new Summary(pending.get("fieldCount"), pending.get("bytes"), masked(pending.selected, target)));
                }
            }
        }
        for (int i = 0; i < frame.getChildren().size(); i++) {
            List<Object> child = new ArrayList<>(path);
            child.addAll(List.of("children", i));
            publish(frame.getChildren().get(i), child);
        }
    }

    /**
     * 读取经过遮罩处理的目标值。供 {@code publish} 使用。
     *
     * @param values 本次处理的键值表，原地更新
     * @param target 目标数据集合
     * @return 经过遮罩处理的目标值
     */
    private Object masked(Map<String, Object> values, List<Object> target) {
        for (List<Object> mask : masks) {
            if (mask.size() != target.size() && mask.size() != target.size() + 1) continue;
            boolean matches = true;
            for (int i = 0; i < target.size(); i++) {
                Object token = mask.get(i);
                if (!token.equals(target.get(i)) && !(TracePayloadSanitizer.WILDCARD.equals(token) && target.get(i) instanceof Integer)) {
                    matches = false;
                    break;
                }
            }
            if (!matches) continue;
            if (mask.size() == target.size()) return "******";
            String field = (String) mask.get(target.size());
            if (values.containsKey(field)) values.put(field, "******");
        }
        return values;
    }
}
