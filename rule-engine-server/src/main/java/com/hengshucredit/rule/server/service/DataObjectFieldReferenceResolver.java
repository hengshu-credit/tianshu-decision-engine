package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.RuleDataObjectField;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleVariableMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectMapper;
import com.hengshucredit.rule.server.derived.HistoryFieldValues;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 将数据对象字段引用的变量值组装到规则运行时对象路径。 */
@Service
public class DataObjectFieldReferenceResolver {

    @Resource
    private RuleDataObjectFieldMapper dataObjectFieldMapper;

    @Resource
    private RuleVariableMapper ruleVariableMapper;
    @Resource private RuleDataObjectMapper dataObjectMapper;

    /**
     * 从当前项目可用字段建立引用关系。调用入口见 {@code RuleExecuteService.referencePlan}。
     *
     * @param directFields 直接字段
     * @return 引用方案
     */
    public ReferencePlan resolveLive(List<RuleDefinitionInputField> directFields) {
        if (dataObjectFieldMapper == null || ruleVariableMapper == null) {
            return ReferencePlan.empty();
        }
        Map<Long, RuleDataObjectField> fields = new LinkedHashMap<>();
        Map<Long, RuleVariable> variables = new LinkedHashMap<>();
        for (RuleDefinitionInputField direct : safe(directFields)) {
            if (!isDataObjectReference(direct) || direct.getVarId() == null) {
                continue;
            }
            RuleDataObjectField field = dataObjectFieldMapper.selectById(direct.getVarId());
            if (field == null || !field.referencesValue()) {
                continue;
            }
            var owner = dataObjectMapper == null || field.getObjectId() == null ? null : dataObjectMapper.selectById(field.getObjectId());
            if (owner != null && Set.of("API", "DB", "DATABASE").contains(owner.getSourceType() == null ? "" : owner.getSourceType())) continue;
            field.setLazyReference(owner != null && Boolean.TRUE.equals(owner.getLazyLoadReferences()));
            RuleVariable variable = ruleVariableMapper.selectById(field.getRefVariableId());
            if (variable != null) {
                fields.put(field.getId(), field);
                variables.put(variable.getId(), variable);
            }
        }
        return buildPlan(directFields, fields, variables);
    }

    /**
     * 从冻结对象字段和变量建立引用关系，避免改读线上最新配置。调用入口见 {@code RuleExecuteService.referencePlan}。
     *
     * @param directFields 直接字段
     * @param dataObjectFields 数据对象字段
     * @param variables 变量集合
     * @return 引用方案
     */
    public ReferencePlan resolveSnapshot(
            List<RuleDefinitionInputField> directFields,
            List<RuleDataObjectField> dataObjectFields,
            List<RuleVariable> variables) {
        Map<Long, RuleDataObjectField> fieldMap = new LinkedHashMap<>();
        for (RuleDataObjectField field : safe(dataObjectFields)) {
            if (field != null && field.getId() != null) {
                fieldMap.put(field.getId(), field);
            }
        }
        Map<Long, RuleVariable> variableMap = new LinkedHashMap<>();
        for (RuleVariable variable : safe(variables)) {
            if (variable != null && variable.getId() != null) {
                variableMap.put(variable.getId(), variable);
            }
        }
        return buildPlan(directFields, fieldMap, variableMap);
    }

    /**
     * 编排对象字段到来源变量的绑定及延迟取值规则。供 {@code resolveLive} 使用。
     *
     * @param directFields 直接字段
     * @param fields 本次操作涉及的字段集合
     * @param variables 可用变量集合
     * @return 引用方案
     */
    private ReferencePlan buildPlan(
            List<RuleDefinitionInputField> directFields,
            Map<Long, RuleDataObjectField> fields,
            Map<Long, RuleVariable> variables) {
        List<Binding> bindings = new ArrayList<>();
        Set<String> seenTargets = new LinkedHashSet<>();
        for (RuleDefinitionInputField direct : safe(directFields)) {
            if (!isDataObjectReference(direct) || direct.getVarId() == null) {
                continue;
            }
            RuleDataObjectField mappedField = fields.get(direct.getVarId());
            if (mappedField == null || !mappedField.referencesValue()) {
                continue;
            }
            if (Set.of("API", "DB", "DATABASE").contains(mappedField.getObjectSourceType() == null ? "" : mappedField.getObjectSourceType())) continue;
            RuleVariable source = variables.get(mappedField.getRefVariableId());
            String targetPath = pathOf(direct);
            String sourcePath = source == null ? null : firstText(source.getScriptName(), source.getVarCode());
            if (targetPath == null || sourcePath == null
                    || !seenTargets.add(targetPath.toLowerCase(Locale.ROOT))) {
                continue;
            }
            bindings.add(new Binding(targetPath, sourcePath,
                    copyTargetField(direct), sourceField(source), Boolean.TRUE.equals(mappedField.getLazyReference())
                    && !Set.of("OBJECT", "MAP").contains(mappedField.getVarType() == null ? "" : mappedField.getVarType())
                    && !Set.of("OBJECT", "MAP").contains(mappedField.getGenericType() == null ? "" : mappedField.getGenericType())
                    && mappedField.getRefObjectId() == null
                    && fields.values().stream().noneMatch(child -> mappedField.getId().equals(child.getParentFieldId()))));
        }
        Set<String> directSources = new LinkedHashSet<>();
        for (var direct : safe(directFields)) if (!isDataObjectReference(direct) && pathOf(direct) != null) directSources.add(pathOf(direct));
        return bindings.isEmpty() ? ReferencePlan.empty() : new ReferencePlan(bindings, directSources);
    }

    /**
     * 复制被引用目标的字段契约。供 {@code buildPlan} 使用。
     *
     * @param source 规则输入字段契约
     * @return 规则输入字段
     */
    private RuleDefinitionInputField copyTargetField(RuleDefinitionInputField source) {
        RuleDefinitionInputField target = new RuleDefinitionInputField();
        target.setVarId(source.getVarId());
        target.setRefType(source.getRefType());
        target.setFieldName(source.getFieldName());
        target.setFieldLabel(source.getFieldLabel());
        target.setScriptName(source.getScriptName());
        target.setFieldType(source.getFieldType());
        target.setStatus(1);
        return target;
    }

    /**
     * 将来源变量转换成可供入参绑定使用的字段。供 {@code buildPlan} 使用。
     *
     * @param source 变量定义和取值来源配置
     * @return 规则输入字段
     */
    private RuleDefinitionInputField sourceField(RuleVariable source) {
        RuleDefinitionInputField field = new RuleDefinitionInputField();
        field.setVarId(source.getId());
        field.setRefType("CONSTANT".equalsIgnoreCase(source.getVarSource())
                ? "CONSTANT" : "VARIABLE");
        field.setFieldName(source.getVarCode());
        field.setFieldLabel(source.getVarLabel());
        field.setScriptName(firstText(source.getScriptName(), source.getVarCode()));
        field.setFieldType(source.getVarType());
        field.setDefaultValue(source.getDefaultValue());
        field.setExampleValue(source.getExampleValue());
        field.setStatus(1);
        return field;
    }

    /**
     * 判断当前输入字段是否指向数据对象。
     *
     * @param field 规则输入字段契约
     * @return 当前输入字段是否指向数据对象
     */
    private boolean isDataObjectReference(RuleDefinitionInputField field) {
        return field != null && "DATA_OBJECT".equalsIgnoreCase(text(field.getRefType()));
    }

    /**
     * 确定字段在执行对象中的完整路径。供 {@code fieldKey} 使用。
     *
     * @param field 规则输入字段契约
     * @return 字段在执行对象中的完整路径
     */
    private static String pathOf(RuleDefinitionInputField field) {
        return field == null ? null : firstText(field.getScriptName(), field.getFieldName());
    }

    /**
     * 按调用方传入的顺序选择首个有效文本。
     *
     * @param values 同一上下文中的值集合
     * @return 按顺序找到的首个有效文本
     */
    private static String firstText(String... values) {
        for (String value : values) {
            String text = text(value);
            if (text != null) return text;
        }
        return null;
    }

    /**
     * 取得输入的文本表示。供 {@code fieldKey} 使用。
     *
     * @param value 待检查或整理的文本，可为空
     * @return 输入的文本表示
     */
    private static String text(String value) {
        return value == null || value.trim().isEmpty() ? null : value.trim();
    }

    /**
     * 为空列表提供可遍历的默认值。供 {@code buildPlan} 使用。
     *
     * @param <T> 调用方约定的返回值类型
     * @param values 输入值集合
     * @return 可安全遍历的字段列表
     */
    private static <T> List<T> safe(List<T> values) {
        return values == null ? Collections.emptyList() : values;
    }

    /** 记录来源和目标之间的关联，执行时据此组织取值。 */
    private static final class Binding {
        private final String targetPath;
        private final String sourcePath;
        private final RuleDefinitionInputField targetField;
        private final RuleDefinitionInputField sourceField;
        private final boolean lazy;

        /**
         * 构造绑定，供数据对象字段引用使用。
         *
         * @param targetPath 目标路径
         * @param sourcePath 来源路径
         * @param targetField 目标字段
         * @param sourceField 来源字段
         * @param lazy 是否延迟
         */
        private Binding(String targetPath, String sourcePath,
                        RuleDefinitionInputField targetField,
                        RuleDefinitionInputField sourceField, boolean lazy) {
            this.targetPath = targetPath;
            this.sourcePath = sourcePath;
            this.targetField = targetField;
            this.sourceField = sourceField;
            this.lazy = lazy;
        }
    }

    /** 描述数据对象字段与来源变量的对应关系，以及需要延迟到实际访问时才读取的路径。 */
    public static final class ReferencePlan {
        private static final ReferencePlan EMPTY =
                new ReferencePlan(Collections.emptyList(), Set.of());

        private final List<Binding> bindings;
        private final Set<String> directSources;

        /**
         * 构造引用方案，供数据对象字段引用使用。
         *
         * @param bindings 绑定集合
         * @param directSources 直接来源
         */
        private ReferencePlan(List<Binding> bindings, Set<String> directSources) {
            this.bindings = Collections.unmodifiableList(new ArrayList<>(bindings));
            this.directSources = Set.copyOf(directSources);
        }

        /**
         * 从直接依赖集合排除由对象引用计划接管的字段。
         *
         * @param names 名称集合
         * @return 不含绑定名称集合
         */
        public Set<String> withoutBindingNames(Set<String> names) {
            Set<String> result = new LinkedHashSet<>(names);
            for (Binding binding : bindings) {
                result.remove(binding.targetPath);
                if (!directSources.contains(binding.sourcePath)) result.remove(binding.sourcePath);
            }
            return result;
        }

        /**
         * 列出需要写入的对象字段路径。
         *
         * @return 目标路径集合
         */
        public Set<String> targetPaths() {
            Set<String> paths = new LinkedHashSet<>(); bindings.forEach(binding -> paths.add(binding.targetPath)); return paths;
        }

        /**
         * 列出读取时才需要取值的对象路径。
         *
         * @return 读取时才需要取值的对象路径集合
         */
        public Set<String> lazyPaths() {
            Set<String> paths = new LinkedHashSet<>(); bindings.stream().filter(binding -> binding.lazy).forEach(binding -> paths.add(binding.targetPath)); return paths;
        }

        /**
         * 收集允许延迟读取的来源状态键。
         *
         * @return 允许延迟读取的来源状态键集合
         */
        public Set<String> deferredStatusKeys() {
            Set<String> keys = new LinkedHashSet<>();
            for (Binding binding : bindings) if (binding.lazy) {
                keys.add(fieldKey(binding.targetField));
                if (!directSources.contains(binding.sourcePath)) keys.add(fieldKey(binding.sourceField));
            }
            return keys;
        }

        /**
         * 按本轮实际需要的变量筛选状态键。
         *
         * @param selected 当前选中项
         * @param original 修改前的原始数据
         * @return 来源状态键集合
         */
        public Set<String> sourceStatusKeys(Set<String> selected, Set<String> original) {
            Set<String> keys = new LinkedHashSet<>(original); keys.removeAll(deferredStatusKeys());
            for (Binding binding : bindings) if (selected.contains(binding.sourcePath)
                    && (original.contains(fieldKey(binding.targetField)) || original.contains(fieldKey(binding.sourceField)))) keys.add(fieldKey(binding.sourceField));
            return keys;
        }

        /**
         * 查找读取某项来源状态所依赖的变量。
         *
         * @param key 查找或写入时使用的键
         * @param values 按字段名或资源键组织的取值
         * @return 本次状态判断需要取得的变量名
         */
        public Set<String> sourcesForStatus(String key, Map<String, Object> values) {
            Set<String> names = new LinkedHashSet<>();
            for (Binding binding : bindings) if (binding.lazy && (fieldKey(binding.sourceField).equals(key)
                    || fieldKey(binding.targetField).equals(key) && !HistoryFieldValues.present(values, binding.targetPath))) names.add(binding.sourcePath);
            return names;
        }

        /**
         * 将来源变量的状态同步到目标对象字段。
         *
         * @param values 按字段名或资源键组织的取值
         * @param options 控制本次取值范围、来源和调用缓存的选项
         */
        public void copyTargetStates(Map<String, Object> values, VariableResolveOptions options) {
            for (Binding binding : bindings) {
                if (!HistoryFieldValues.present(values, binding.targetPath)) continue;
                var state = options.getSourceStates().get(fieldKey(binding.sourceField));
                if (state != null) state.forEach((dimension, value) -> options.recordSourceState("DATA_OBJECT", binding.targetField.getVarId(), dimension, value));
                options.recordSourceState("DATA_OBJECT", binding.targetField.getVarId(), "PRESENCE", "PRESENT");
            }
        }

        /**
         * 找出当前路径还需要从上游补齐的值。
         *
         * @param path 需要定位的路径
         * @param values 按字段名或资源键组织的取值
         * @param includeLazy 是否包含延迟
         * @return 当前尚缺的来源字段名
         */
        public Set<String> missingSources(String path, Map<String, Object> values, boolean includeLazy) {
            Set<String> sources = new LinkedHashSet<>();
            for (Binding binding : bindings) {
                boolean matches = path == null || binding.targetPath.equals(path) || binding.targetPath.startsWith(path + ".") || path.startsWith(binding.targetPath + ".");
                if (matches && (includeLazy || !binding.lazy || binding.targetPath.equals(path)) && !HistoryFieldValues.present(values, binding.targetPath)) sources.add(binding.sourcePath);
            }
            return sources;
        }

        /**
         * 构造数据对象字段引用的空结果。
         *
         * @return 引用方案
         */
        public static ReferencePlan empty() {
            return EMPTY;
        }

        /**
         * 合并输入、引用目标和来源字段，同一字段只参与一次参数绑定。
         *
         * @param inputFields 输入字段定义
         * @return 规则输入字段列表
         */
        public List<RuleDefinitionInputField> mergeBindingFields(
                List<RuleDefinitionInputField> inputFields) {
            Map<String, RuleDefinitionInputField> merged = new LinkedHashMap<>();
            for (RuleDefinitionInputField field : safe(inputFields)) {
                merged.putIfAbsent(fieldKey(field), field);
            }
            for (Binding binding : bindings) {
                merged.putIfAbsent(fieldKey(binding.targetField), binding.targetField);
                merged.putIfAbsent(fieldKey(binding.sourceField), binding.sourceField);
            }
            return new ArrayList<>(merged.values());
        }

        /**
         * 返回组装对象字段必需的上游变量名。
         *
         * @return 组装对象字段必需的上游变量名集合
         */
        public Set<String> requiredSourceNames() {
            Set<String> names = new LinkedHashSet<>();
            for (Binding binding : bindings) {
                names.add(binding.sourcePath);
            }
            return names;
        }

        /**
         * 记录请求中显式提供的路径，避免自动取值覆盖用户输入。
         *
         * @param input 供本次处理读取的输入字段
         * @return 请求中显式提供的路径集合
         */
        public Set<String> captureExplicitTargets(Map<String, Object> input) {
            Set<String> paths = new LinkedHashSet<>();
            for (Binding binding : bindings) {
                if (HistoryFieldValues.present(input, binding.targetPath)) {
                    paths.add(binding.targetPath);
                }
            }
            return paths;
        }

        /**
         * 将上游值写入引用目标，跳过已在原请求显式提供的字段。
         *
         * @param values 按字段名或资源键组织的取值
         * @param explicitTargets 显式目标
         */
        public void apply(Map<String, Object> values, Set<String> explicitTargets) {
            apply(values, explicitTargets, requiredSourceNames());
        }

        /**
         * 将上游值写入引用目标，跳过已在原请求显式提供的字段。
         *
         * @param values 按字段名或资源键组织的取值
         * @param explicitTargets 显式目标
         * @param resolvedNames 已解析名称
         */
        public void apply(Map<String, Object> values, Set<String> explicitTargets, Set<String> resolvedNames) {
            Set<String> explicit = explicitTargets == null
                    ? Collections.emptySet() : explicitTargets;
            for (Binding binding : bindings) {
                if (explicit.contains(binding.targetPath) || HistoryFieldValues.present(values, binding.targetPath)
                        || !resolvedNames.contains(binding.sourcePath)) {
                    continue;
                }
                PathValue source = readPath(values, binding.sourcePath);
                if (source.present) {
                    setPath(values, binding.targetPath, source.value);
                }
            }
        }

        /**
         * 生成合并字段清单时的去重键。
         *
         * @param field 规则输入字段契约
         * @return 字段标识
         */
        private static String fieldKey(RuleDefinitionInputField field) {
            if (field != null && field.getVarId() != null && text(field.getRefType()) != null) {
                return field.getRefType().trim().toUpperCase(Locale.ROOT)
                        + ":" + field.getVarId();
            }
            String path = pathOf(field);
            return "PATH:" + (path == null ? "" : path.toLowerCase(Locale.ROOT));
        }

        /**
         * 按路径从对象、数组或字段映射中读取目标值。
         *
         * @param values 按字段名或资源键组织的取值
         * @param path 需要定位的路径
         * @return 路径取值
         */
        private static PathValue readPath(Map<String, Object> values, String path) {
            if (values == null || path == null) return PathValue.missing();
            if (values.containsKey(path)) {
                return new PathValue(true, values.get(path));
            }
            Object current = values;
            for (String part : path.split("\\.")) {
                if (!(current instanceof Map)
                        || !((Map<?, ?>) current).containsKey(part)) {
                    return PathValue.missing();
                }
                current = ((Map<?, ?>) current).get(part);
            }
            return new PathValue(true, current);
        }

        /**
         * 沿嵌套对象路径写入字段值。
         *
         * @param values 按字段名或资源键组织的取值
         * @param path 需要定位的路径
         * @param value 待写入的字段值
         * @throws IllegalArgumentException 数据对象引用无法写入路径[
         */
        @SuppressWarnings("unchecked")
        private static void setPath(Map<String, Object> values, String path, Object value) {
            String[] parts = path.split("\\.");
            Map<String, Object> current = values;
            for (int i = 0; i < parts.length; i++) {
                if (i == parts.length - 1) {
                    current.put(parts[i], value);
                    return;
                }
                Object child = current.get(parts[i]);
                if (child == null) {
                    child = new LinkedHashMap<String, Object>();
                    current.put(parts[i], child);
                } else if (!(child instanceof Map)) {
                    throw new IllegalArgumentException("数据对象引用无法写入路径[" + path
                            + "]：中间节点[" + parts[i] + "]不是对象");
                }
                current = (Map<String, Object>) child;
            }
        }
    }

    /** 同时表示字段是否存在及其值，区分路径缺失与显式空值。 */
    private static final class PathValue {
        private final boolean present;
        private final Object value;

        /**
         * 构造路径值，供数据对象字段引用使用。
         *
         * @param present 是否存在
         * @param value 待处理的原值
         */
        private PathValue(boolean present, Object value) {
            this.present = present;
            this.value = value;
        }

        /**
         * 判断某个路径是否需要补值。
         *
         * @return 路径取值
         */
        private static PathValue missing() {
            return new PathValue(false, null);
        }
    }
}
