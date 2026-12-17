package com.hengshucredit.rule.server.artifact;

import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** 将规则字段解析结果冻结为输入和输出 JSON Schema，顶层只接受明确声明的属性，嵌套结构沿用各字段约束。 */
public class RuleSchemaService {
    private static final String JSON_SCHEMA_DRAFT = "https://json-schema.org/draft/2020-12/schema";

    /**
     * 使用规则字段自身的类型与默认值构造双方契约。
     *
     * @param inputFields 解析出的规则输入字段
     * @param outputFields 解析出的规则输出字段
     * @return 未附加自定义属性覆盖的输入输出快照
     */
    public SchemaSnapshot build(List<RuleDefinitionInputField> inputFields,
                                List<RuleDefinitionOutputField> outputFields) {
        return build(inputFields, outputFields,
                Collections.emptyMap(), Collections.emptyMap());
    }

    /**
     * 按原名合并属性覆盖，仅纳入有效字段。无默认值的输入及全部有效输出标记为必填。
     *
     * @param inputFields 解析出的规则输入字段
     * @param outputFields 解析出的规则输出字段
     * @param inputOverrides 按输入字段原名指定的属性覆盖
     * @param outputOverrides 按输出字段原名指定的属性覆盖
     * @return 字段名与必填列表排序稳定的契约快照
     */
    public SchemaSnapshot build(
            List<RuleDefinitionInputField> inputFields,
            List<RuleDefinitionOutputField> outputFields,
            Map<String, Map<String, Object>> inputOverrides,
            Map<String, Map<String, Object>> outputOverrides) {
        Map<String, Object> inputProperties = new TreeMap<>();
        List<String> requiredInputs = new ArrayList<>();
        if (inputFields != null) {
            for (RuleDefinitionInputField field : inputFields) {
                if (!active(field.getStatus())) {
                    continue;
                }
                putExactField(inputProperties, field.getFieldName(),
                        field.getFieldLabel(), field.getFieldType(),
                        override(inputOverrides, field.getFieldName()));
                if (field.getDefaultValue() == null || field.getDefaultValue().isBlank()) {
                    requiredInputs.add(field.getFieldName());
                }
            }
        }

        Map<String, Object> outputProperties = new TreeMap<>();
        List<String> requiredOutputs = new ArrayList<>();
        if (outputFields != null) {
            for (RuleDefinitionOutputField field : outputFields) {
                if (!active(field.getStatus())) {
                    continue;
                }
                putExactField(outputProperties, field.getFieldName(),
                        field.getFieldLabel(), field.getFieldType(),
                        override(outputOverrides, field.getFieldName()));
                requiredOutputs.add(field.getFieldName());
            }
        }
        requiredInputs.sort(String::compareTo);
        requiredOutputs.sort(String::compareTo);
        return new SchemaSnapshot(schema(inputProperties, requiredInputs),
                schema(outputProperties, requiredOutputs));
    }

    /**
     * 按原始字段名保存属性，缺失标题时使用字段标签，拒绝空白或重复字段名。
     *
     * @param properties 按原字段名索引的属性定义
     * @param fieldName 用户填写的原始字段名
     * @param fieldLabel 用于补充标题的字段标签
     * @param fieldType 规则平台声明的字段类型
     * @param override 优先采用的完整属性定义，可为空
     */
    private void putExactField(Map<String, Object> properties, String fieldName,
                               String fieldLabel, String fieldType,
                               Map<String, Object> override) {
        if (fieldName == null || fieldName.isBlank()) {
            throw new IllegalArgumentException("Schema 字段名不能为空");
        }
        Map<String, Object> property = override == null
                ? property(fieldType) : deepCopyMap(override);
        if (fieldLabel != null && !fieldLabel.isBlank()) {
            property.putIfAbsent("title", fieldLabel);
        }
        if (properties.put(fieldName, property) != null) {
            throw new IllegalArgumentException("Schema 字段名重复: " + fieldName);
        }
    }

    /**
     * 按字段原文查找用户指定的属性结构。
     *
     * @param overrides 当前方向的属性覆盖映射
     * @param fieldName 用户填写的原始字段名
     * @return 该字段的覆盖定义，无配置时为空
     */
    private Map<String, Object> override(
            Map<String, Map<String, Object>> overrides, String fieldName) {
        return overrides == null || fieldName == null ? null : overrides.get(fieldName);
    }

    /**
     * 将规则类型映射为 JSON 标量或容器，日期额外标注格式，保留原规则类型标签。
     *
     * @param fieldType 规则平台声明的字段类型
     * @return 包含 JSON 类型和 x-rule-type 的属性对象
     */
    private Map<String, Object> property(String fieldType) {
        String ruleType = fieldType == null || fieldType.isBlank() ? "OBJECT" : fieldType;
        String normalizedType = ruleType.toUpperCase(Locale.ROOT);
        Map<String, Object> property = new LinkedHashMap<>();
        property.put("type", switch (normalizedType) {
            case "INTEGER", "LONG", "SHORT", "BYTE" -> "integer";
            case "NUMBER", "DOUBLE", "FLOAT", "DECIMAL", "BIGDECIMAL" -> "number";
            case "BOOLEAN", "BOOL" -> "boolean";
            case "ARRAY", "LIST", "SET" -> "array";
            case "OBJECT", "MAP" -> "object";
            default -> "string";
        });
        if ("DATE".equals(normalizedType)) {
            property.put("format", "date");
        } else if ("DATETIME".equals(normalizedType) || "LOCALDATETIME".equals(normalizedType)) {
            property.put("format", "date-time");
        }
        property.put("x-rule-type", ruleType);
        return property;
    }

    /**
     * 构造不接受额外顶层字段的对象 Schema。
     *
     * @param properties 按原字段名索引的属性定义
     * @param required 已排序的必填字段名列表
     * @return 带属性目录与必填列表的根结构
     */
    private Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("$schema", JSON_SCHEMA_DRAFT);
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        schema.put("additionalProperties", false);
        return schema;
    }

    /**
     * 判断字段是否应纳入契约，历史空状态按有效处理。
     *
     * @param status 规则字段保存的状态值
     * @return 仅显式状态为零时返回假
     */
    private boolean active(Integer status) {
        return status == null || status != 0;
    }

    /**
     * 递归复制属性中的映射与列表，防止嵌套配置在快照间共享。
     *
     * @param <T> 待复制的属性值类型
     * @param value 需要冻结的属性或其子节点
     * @return 结构副本或无需复制的标量原值
     */
    @SuppressWarnings("unchecked")
    private static <T> T deepCopy(T value) {
        if (value instanceof Map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                copy.put(entry.getKey(), deepCopy(entry.getValue()));
            }
            return (T) copy;
        }
        if (value instanceof List) {
            List<Object> copy = new ArrayList<>();
            for (Object item : (List<?>) value) {
                copy.add(deepCopy(item));
            }
            return (T) copy;
        }
        return value;
    }

    /**
     * 为属性覆盖和快照访问建立互不影响的映射。
     *
     * @param value 原始属性或完整Schema
     * @return 深拷贝后的映射，空输入返回新的空映射
     */
    private static Map<String, Object> deepCopyMap(Map<String, Object> value) {
        return value == null ? new LinkedHashMap<>() : deepCopy(value);
    }

    /** 同时保存输入与输出契约，向外提供独立副本和用于持久化的规范文本。 */
    public static final class SchemaSnapshot {
        private final Map<String, Object> inputSchema;
        private final Map<String, Object> outputSchema;

        /**
         * 在创建快照时复制两侧结构，隔离调用方后续修改。
         *
         * @param inputSchema 已生成的输入契约
         * @param outputSchema 已生成的输出契约
         */
        private SchemaSnapshot(Map<String, Object> inputSchema, Map<String, Object> outputSchema) {
            this.inputSchema = deepCopyMap(inputSchema);
            this.outputSchema = deepCopyMap(outputSchema);
        }

        /**
         * 供预检和比较流程读取输入定义。
         *
         * @return 输入 Schema 的独立副本
         */
        public Map<String, Object> getInputSchema() {
            return deepCopyMap(inputSchema);
        }

        /**
         * 供预检和比较流程读取输出定义。
         *
         * @return 输出 Schema 的独立副本
         */
        public Map<String, Object> getOutputSchema() {
            return deepCopyMap(outputSchema);
        }

        /**
         * 持久化或计算字段契约摘要时序列化输入定义。
         *
         * @return 规范化的输入 JSON 文本
         */
        public String getInputSchemaJson() {
            return CanonicalJson.write(inputSchema);
        }

        /**
         * 持久化或计算字段契约摘要时序列化输出定义。
         *
         * @return 规范化的输出 JSON 文本
         */
        public String getOutputSchemaJson() {
            return CanonicalJson.write(outputSchema);
        }
    }
}
