package com.hengshucredit.rule.server.artifact;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** 从已有调用方视角比较新旧输入与输出契约。字段名按原文匹配，历史别名不能掩盖改名、类型或约束变化。 */
public class RuleSchemaCompatibilityService {

    /**
     * 分别按输入、输出的兼容规则比较新旧 Schema，汇总所有字段变化。
     *
     * @param previousInput 旧输入结构
     * @param previousOutput 旧输出结构
     * @param currentInput 新输入结构
     * @param currentOutput 新输出结构
     * @return 标注破坏性的有序差异报告
     */
    public CompatibilityReport compare(Map<String, Object> previousInput,
                                       Map<String, Object> previousOutput,
                                       Map<String, Object> currentInput,
                                       Map<String, Object> currentOutput) {
        List<SchemaChange> changes = new ArrayList<>();
        compareInput(properties(previousInput), required(previousInput),
                properties(currentInput), required(currentInput), changes);
        compareOutput(properties(previousOutput), required(previousOutput),
                properties(currentOutput), required(currentOutput), changes);
        return new CompatibilityReport(changes);
    }

    /**
     * 读取数据库保存的四份 JSON 结构后复用对象比较规则。
     *
     * @param previousInputJson 旧输入结构文本
     * @param previousOutputJson 旧输出结构文本
     * @param currentInputJson 新输入结构文本
     * @param currentOutputJson 新输出结构文本
     * @return 本次版本变化的兼容性报告
     */
    public CompatibilityReport compare(String previousInputJson, String previousOutputJson,
                                       String currentInputJson, String currentOutputJson) {
        return compare(CanonicalJson.readMap(previousInputJson), CanonicalJson.readMap(previousOutputJson),
                CanonicalJson.readMap(currentInputJson), CanonicalJson.readMap(currentOutputJson));
    }

    /**
     * 逐项检查输入删除、新增及必填变化，新增必填字段或收紧必填性会破坏现有请求。
     *
     * @param previous 上一版本的字段属性映射
     * @param previousRequired 上一版本必填字段集合
     * @param current 当前版本的字段属性映射
     * @param currentRequired 当前版本必填字段集合
     * @param changes 按检查顺序追加的差异列表
     */
    private void compareInput(Map<String, Object> previous, Set<String> previousRequired,
                              Map<String, Object> current, Set<String> currentRequired,
                              List<SchemaChange> changes) {
        for (String name : sortedUnion(previous.keySet(), current.keySet())) {
            if (!current.containsKey(name)) {
                changes.add(change("INPUT_REMOVED", name, true, "输入字段被删除"));
            } else if (!previous.containsKey(name)) {
                boolean breaking = currentRequired.contains(name);
                changes.add(change(breaking ? "REQUIRED_INPUT_ADDED" : "OPTIONAL_INPUT_ADDED",
                        name, breaking, breaking ? "新增必填输入字段" : "新增可选输入字段"));
            } else {
                compareProperty("INPUT", name, previous.get(name), current.get(name), changes);
                if (!previousRequired.contains(name) && currentRequired.contains(name)) {
                    changes.add(change("INPUT_REQUIRED_TIGHTENED", name, true, "输入字段由可选变为必填"));
                } else if (previousRequired.contains(name) && !currentRequired.contains(name)) {
                    changes.add(change("INPUT_REQUIRED_RELAXED", name, false, "输入字段由必填变为可选"));
                }
            }
        }
    }

    /**
     * 检查输出是否被删除或由必有变为可选，新增输出保留为非破坏性差异。
     *
     * @param previous 上一版本的字段属性映射
     * @param previousRequired 上一版本必填字段集合
     * @param current 当前版本的字段属性映射
     * @param currentRequired 当前版本必填字段集合
     * @param changes 按检查顺序追加的差异列表
     */
    private void compareOutput(Map<String, Object> previous, Set<String> previousRequired,
                               Map<String, Object> current, Set<String> currentRequired,
                               List<SchemaChange> changes) {
        for (String name : sortedUnion(previous.keySet(), current.keySet())) {
            if (!current.containsKey(name)) {
                changes.add(change("OUTPUT_REMOVED", name, true, "输出字段被删除"));
            } else if (!previous.containsKey(name)) {
                changes.add(change("OUTPUT_ADDED", name, false, "新增输出字段"));
            } else {
                compareProperty("OUTPUT", name, previous.get(name), current.get(name), changes);
                if (previousRequired.contains(name) && !currentRequired.contains(name)) {
                    changes.add(change("OUTPUT_REQUIRED_RELAXED", name, true, "必有输出变为可选输出"));
                }
            }
        }
    }

    /**
     * 对同名属性分别记录类型、格式和其他约束变化，任何一类变化都标记为破坏性。
     *
     * @param direction 输入或输出方向
     * @param name 按原文匹配的字段名
     * @param previousProperty 旧属性结构
     * @param currentProperty 新属性结构
     * @param changes 按检查顺序追加的差异列表
     */
    private void compareProperty(String direction, String name, Object previousProperty,
                                 Object currentProperty, List<SchemaChange> changes) {
        Map<String, Object> previous = property(previousProperty);
        Map<String, Object> current = property(currentProperty);
        Object previousType = previous.get("type");
        Object currentType = current.get("type");
        if (!java.util.Objects.equals(previousType, currentType)) {
            changes.add(new SchemaChange(direction + "_TYPE_CHANGED", name, true,
                    "字段类型由 " + previousType + " 变为 " + currentType));
        }
        Object previousFormat = previous.get("format");
        Object currentFormat = current.get("format");
        if (!java.util.Objects.equals(previousFormat, currentFormat)) {
            changes.add(new SchemaChange(direction + "_FORMAT_CHANGED", name, true,
                    "字段格式由 " + previousFormat + " 变为 " + currentFormat));
        }
        Map<String, Object> previousConstraints = constraints(previous);
        Map<String, Object> currentConstraints = constraints(current);
        if (!java.util.Objects.equals(previousConstraints, currentConstraints)) {
            changes.add(new SchemaChange(direction + "_CONSTRAINT_CHANGED", name, true,
                    "字段约束发生变化"));
        }
    }

    /**
     * 提取真正参与约束比较的属性，去掉已单独比较的类型和格式以及展示、注释和迁移别名。
     *
     * @param property 完整字段属性
     * @return 按键排序的约束副本
     */
    private Map<String, Object> constraints(Map<String, Object> property) {
        Map<String, Object> constraints = new java.util.TreeMap<>(property);
        constraints.remove("type");
        constraints.remove("format");
        constraints.remove("title");
        constraints.remove("description");
        constraints.remove("$comment");
        constraints.remove("x-legacy-names");
        constraints.remove("x-legacy-input");
        return constraints;
    }

    /**
     * 取出待比较的属性目录，缺失或结构错误时按无字段处理。
     *
     * @param schema 当前方向的JSON Schema
     * @return 字段名到属性定义的映射
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> properties(Map<String, Object> schema) {
        Object value = schema == null ? null : schema.get("properties");
        return value instanceof Map<?, ?> ? (Map<String, Object>) value : Collections.emptyMap();
    }

    /**
     * 比较前将单个属性值作为对象读取。
     *
     * @param value 字段的属性值
     * @return 原属性映射，非对象返回空映射
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> property(Object value) {
        return value instanceof Map<?, ?> ? (Map<String, Object>) value : Collections.emptyMap();
    }

    /**
     * 从 required 数组提取字符串字段名，供输入和输出方向独立判断。
     *
     * @param schema 当前方向的JSON Schema
     * @return 去重后的必填字段集合
     */
    private Set<String> required(Map<String, Object> schema) {
        Object value = schema == null ? null : schema.get("required");
        if (!(value instanceof List<?> list)) {
            return Collections.emptySet();
        }
        Set<String> required = new HashSet<>();
        for (Object item : list) {
            if (item instanceof String name) {
                required.add(name);
            }
        }
        return required;
    }

    /**
     * 为差异展示统一新旧字段的检查顺序。
     *
     * @param first 上一版本字段名称集合
     * @param second 当前版本字段名称集合
     * @return 按原始名称排序的并集
     */
    private Set<String> sortedUnion(Set<String> first, Set<String> second) {
        Set<String> names = new TreeSet<>(first);
        names.addAll(second);
        return names;
    }

    /**
     * 为增删和必填状态变化构造审核条目。
     *
     * @param changeType 兼容性变更类型码
     * @param fieldName 发生差异的原始字段名
     * @param breaking 是否可能破坏原有调用方
     * @param message 面向发布审核的差异原因
     * @return 包含字段和破坏性说明的差异
     */
    private SchemaChange change(String changeType, String fieldName,
                                boolean breaking, String message) {
        return new SchemaChange(changeType, fieldName, breaking, message);
    }

    /** 保存一次契约比较的不可变结果，供预检识别需要说明原因的发布变化。 */
    public static final class CompatibilityReport {
        private final List<SchemaChange> changes;

        /**
         * 复制本次差异列表，防止后续分析影响已生成的报告。
         *
         * @param changes 按检查顺序追加的差异列表
         */
        private CompatibilityReport(List<SchemaChange> changes) {
            this.changes = List.copyOf(changes);
        }

        /**
         * 在发布审核界面展示逐项变化。
         *
         * @return 按比较顺序保存的只读差异列表
         */
        public List<SchemaChange> getChanges() {
            return changes;
        }

        /**
         * 发布预检据此判断本次升级是否涉及破坏性变更。
         *
         * @return 任一差异被标为破坏性时返回真
         */
        public boolean hasBreakingChanges() {
            return changes.stream().anyMatch(SchemaChange::isBreaking);
        }
    }

    /** 记录单个输入或输出字段的一类兼容性问题，同一字段可有多条差异。 */
    public static final class SchemaChange {
        private final String changeType;
        private final String fieldName;
        private final boolean breaking;
        private final String message;

        /**
         * 固定差异类型和所属字段，同时记录是否影响现有调用方。
         *
         * @param changeType 兼容性变更类型码
         * @param fieldName 发生差异的原始字段名
         * @param breaking 是否可能破坏原有调用方
         * @param message 面向发布审核的差异原因
         */
        private SchemaChange(String changeType, String fieldName, boolean breaking, String message) {
            this.changeType = changeType;
            this.fieldName = fieldName;
            this.breaking = breaking;
            this.message = message;
        }

        /**
         * 供调用方区分输入、输出与具体变化类别。
         *
         * @return 结构变化类型编码
         */
        public String getChangeType() {
            return changeType;
        }

        /**
         * 定位发生变动的接口属性。
         *
         * @return 保留原大小写的字段名
         */
        public String getFieldName() {
            return fieldName;
        }

        /**
         * 汇总报告时判断当前变化是否影响兼容性。
         *
         * @return 是否属于破坏性变更
         */
        public boolean isBreaking() {
            return breaking;
        }

        /**
         * 审批预览时显示当前差异原因。
         *
         * @return 该变化的说明文本
         */
        public String getMessage() {
            return message;
        }
    }
}
