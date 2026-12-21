package com.hengshucredit.rule.server.artifact;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.IOException;
import java.util.Map;

/** 为制品清单和冻结快照统一 JSON 编解码。写入时排序对象属性与映射键，Java 时间使用稳定文本表示。 */
public final class CanonicalJson {
    // 恢复选项单独保存在 ExecutionDispatch，避免改变历史实验的请求快照及业务摘要。
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(value = "externalRecoveryMode", allowSetters = true)
    private interface ExperimentSnapshot {}

    private static final JsonMapper MAPPER = JsonMapper.builder()
            .addMixIn(com.hengshucredit.rule.model.dto.RuleExperimentExecuteRequest.class, ExperimentSnapshot.class)
            .addModule(new JavaTimeModule())
            .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true)
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false)
            .build();
    // 老版本迁移包把模型原件内嵌在一个 Base64 字段中；只扩大该组件入口的读取预算。
    private static final JsonMapper MODEL_COMPONENT_MAPPER = JsonMapper.builder(
            com.fasterxml.jackson.core.JsonFactory.builder().streamReadConstraints(
                    com.fasterxml.jackson.core.StreamReadConstraints.builder().maxStringLength(512 * 1024 * 1024).build()).build())
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    /** 通过静态入口复用已配置的映射器。 */
    private CanonicalJson() {
    }

    /**
     * 比较两个文档而不改写存储文本，忽略对象字段顺序，保留字符串内容和数组顺序。
     *
     * @param left 待比较的原始文本
     * @param right 另一份JSON文本
     * @return 原文相同或两份完整 JSON 结构等价时为真
     */
    public static boolean sameDocument(String left, String right) {
        if (java.util.Objects.equals(left, right)) return true;
        if (left == null || right == null) return false;
        var reader = MAPPER.readerFor(com.fasterxml.jackson.databind.JsonNode.class)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        try {
            var parsed = reader.readTree(left);
            return parsed != null && !parsed.isMissingNode() && parsed.equals(reader.readTree(right));
        } catch (IOException invalid) {
            return false;
        }
    }

    /**
     * 为摘要、签名和归档组件生成稳定编码。
     *
     * @param value 可序列化的对象
     * @return 规范化的 UTF-8 JSON 字节
     */
    public static byte[] writeBytes(Object value) {
        try {
            return MAPPER.writeValueAsBytes(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("无法序列化规范 JSON", e);
        }
    }

    /**
     * 为数据库快照或审计字段生成可重复的序列化结果。
     *
     * @param value 待写入的对象
     * @return 规范 JSON 文本
     */
    public static String write(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("无法序列化规范 JSON", e);
        }
    }

    /**
     * 解码以对象为根的二进制清单，格式异常时报告无效 JSON。
     *
     * @param value 待解析的JSON字节
     * @return 按原字段名索引的值
     */
    public static Map<String, Object> readMap(byte[] value) {
        try {
            return MAPPER.readValue(value, new TypeReference<>() { });
        } catch (IOException e) {
            throw new IllegalArgumentException("JSON 格式无效", e);
        }
    }

    /**
     * 兼容旧模型组件内嵌的大段 Base64 原件，规范化其他字段后恢复原件字符串。
     *
     * @param value 旧迁移包内的模型组件字节
     * @return 保留模型原件的迁移组件数据
     */
    public static Map<String, Object> readLegacyModelComponent(byte[] value) {
        try {
            Map<String, Object> row = MODEL_COMPONENT_MAPPER.readValue(value, new TypeReference<>() { });
            if (!(row.get("configuration") instanceof Map<?, ?> cfg)) throw new IllegalArgumentException("模型迁移配置无效");
            Object original = cfg.remove("modelContent");
            Map<String, Object> normalized = readMap(writeBytes(row));
            if (original != null) {
                if (!(original instanceof String)) throw new IllegalArgumentException("模型原件编码无效");
                @SuppressWarnings("unchecked") Map<String, Object> restored = (Map<String, Object>) normalized.get("configuration");
                restored.put("modelContent", original);
            }
            return normalized;
        } catch (IOException e) { throw new IllegalArgumentException("模型迁移 JSON 格式无效", e); }
    }

    /**
     * 用模型专用的字符串长度预算读取冻结版本，避免扩大普通业务 JSON 的读取限制。
     *
     * @param json 可能含大段模型内容的快照文本
     * @return 保留高精度小数的模型快照映射
     */
    public static Map<String,Object> readModelSnapshot(String json) {
        try { return MODEL_COMPONENT_MAPPER.readValue(json, new TypeReference<>() { }); }
        catch (IOException e) { throw new IllegalArgumentException("模型版本快照 JSON 无效", e); }
    }

    /**
     * 按指定类型恢复执行快照，业务映射保留精确小数和显式空值，兼容未知字段。
     *
     * @param <T> 快照对应的Java类型
     * @param value 执行快照JSON文本
     * @param type 反序列化使用的目标类
     * @return 按目标类型还原的执行数据
     */
    public static <T> T readSnapshot(String value, Class<T> type) {
        try {
            return MAPPER.readerFor(type)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .without(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .readValue(value);
        } catch (IOException invalid) {
            throw new IllegalArgumentException("执行快照格式无效", invalid);
        }
    }

    /**
     * 将数据库中的对象型 JSON 读为普通字段映射。
     *
     * @param value 待解析的JSON文本
     * @return 按 JSON 属性名组织的映射
     */
    public static Map<String, Object> readMap(String value) {
        try {
            return MAPPER.readValue(value, new TypeReference<>() { });
        } catch (IOException e) {
            throw new IllegalArgumentException("JSON 格式无效", e);
        }
    }

    /**
     * 恢复订单入参时以高精度小数读取浮点值，避免回放时丢失精度。
     *
     * @param value 订单入参快照文本
     * @return 订单快照中的输入字段
     */
    public static Map<String, Object> readOrderParams(String value) {
        try {
            return MAPPER.readerFor(new TypeReference<Map<String,Object>>() {})
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readValue(value);
        } catch (IOException invalid) { throw new IllegalArgumentException("订单入参快照无效", invalid); }
    }
}
