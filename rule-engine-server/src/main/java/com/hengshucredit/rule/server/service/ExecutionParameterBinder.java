package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.core.util.MissingValueSemantics;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleModelInputField;
import org.springframework.stereotype.Service;

import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 在所有执行入口进入变量解析和 QLExpress 前，按声明字段类型绑定参数。 */
@Service
public class ExecutionParameterBinder {

    /**
     * 按规则入参声明转换调用方字段类型。
     *
     * @param fields 规则输入字段集合
     * @param params 本次调用的业务参数，键为字段原名
     * @return 已按字段声明完成类型转换的参数表
     */
    public Map<String, Object> bindRuleInputs(List<RuleDefinitionInputField> fields,
                                               Map<String, Object> params) {
        return bindRuleInputs(fields, params, VariableResolveOptions.defaults());
    }

    /**
     * 按规则入参声明转换调用方字段类型。
     *
     * @param fields 规则输入字段集合
     * @param params 本次调用的业务参数，键为字段原名
     * @param options 控制本次取值范围、来源和调用缓存的选项
     * @return 已按字段声明完成类型转换的参数表
     */
    public Map<String, Object> bindRuleInputs(List<RuleDefinitionInputField> fields,
                                               Map<String, Object> params,
                                               VariableResolveOptions options) {
        Map<String, Object> result = copyMap(params);
        bindRuleInputsInPlace(fields, result, options);
        materializeUntypedMissingFields(fields, result);
        return result;
    }

    /**
     * 绑定声明类型并保留未传字段与显式空值的区别。
     * Runtime source references remain absent; standalone binding of an untyped field exposes explicit null.
     * <p>调用入口见 {@code RuleExperimentService.execute}。
     *
     * @param fields 规则输入字段集合
     * @param params 本次调用的业务参数，键为字段原名
     * @param options 控制本次取值范围、来源和调用缓存的选项
     * @return 已按字段声明完成类型转换的参数表
     */
    public Map<String, Object> bindRuleInputsPreservingMissing(List<RuleDefinitionInputField> fields,
                                                                Map<String, Object> params,
                                                                VariableResolveOptions options) {
        Map<String, Object> result = copyMap(params);
        List<String> missingUntyped = new ArrayList<>();
        for (RuleDefinitionInputField field : fields == null
                ? Collections.<RuleDefinitionInputField>emptyList() : fields) {
            if (field == null || (field.getRefType() != null && !field.getRefType().isBlank())) continue;
            String path = firstText(field.getScriptName(), field.getFieldName());
            if (path != null && !readPath(result, path).present) missingUntyped.add(path);
        }
        bindRuleInputsInPlace(fields, result, options);
        missingUntyped.forEach(path -> removePath(result, path));
        return result;
    }

    /**
     * 绑定声明类型并保留未传字段与显式空值的区别。调用入口见 {@code RuleExperimentService.execute}。
     *
     * @param fields 规则输入字段集合
     * @param params 本次调用的业务参数，键为字段原名
     * @return 已按字段声明完成类型转换的参数表
     */
    public Map<String, Object> bindRuleInputsPreservingMissing(List<RuleDefinitionInputField> fields,
                                                                Map<String, Object> params) {
        return bindRuleInputsPreservingMissing(fields, params, VariableResolveOptions.defaults());
    }

    /**
     * 子规则沿用当前会话，只绑定声明入参，不能替换父规则已持有的嵌套输出对象。
     *
     * @param fields 规则输入字段集合
     * @param params 本次调用的业务参数，键为字段原名
     * @param options 控制本次取值范围、来源和调用缓存的选项
     */
    public void bindRuleInputsInPlace(List<RuleDefinitionInputField> fields,
                                     Map<String, Object> params,
                                     VariableResolveOptions options) {
        if (params == null) return;
        VariableResolveOptions effectiveOptions = options == null
                ? VariableResolveOptions.defaults() : options;
        for (RuleDefinitionInputField field : fields == null ? Collections.<RuleDefinitionInputField>emptyList() : fields) {
            if (field == null) continue;
            bindRuleField(params, field, effectiveOptions);
        }
    }

    /**
     * 按模型输入定义转换推理参数。调用入口见 {@code RuleModelService.executeConfiguredModel}。
     *
     * @param fields 模型输入字段集合
     * @param params 本次调用的业务参数，键为字段原名
     * @return 已按字段声明完成类型转换的参数表
     */
    public Map<String, Object> bindModelInputs(List<RuleModelInputField> fields,
                                                Map<String, Object> params) {
        Map<String, Object> result = normalizeMap(copyMap(params));
        for (RuleModelInputField field : fields == null ? Collections.<RuleModelInputField>emptyList() : fields) {
            if (field == null) continue;
            bindOne(result, firstText(field.getScriptName(), field.getFieldName()), field.getFieldType());
        }
        return result;
    }

    /**
     * 只保留模型文件声明的原生输入名。业务脚本路径可以是嵌套对象，
     * 但 PMML/ONNX 执行器必须接收精确的模型字段集合，不能混入容器键。
     *
     * @param fields 模型输入字段集合
     * @param params 本次调用的业务参数，键为字段原名
     * @return 实际声明的模型输入及其绑定值
     */
    public Map<String, Object> projectModelInputs(List<RuleModelInputField> fields,
                                                   Map<String, Object> params) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (RuleModelInputField field : fields == null
                ? Collections.<RuleModelInputField>emptyList() : fields) {
            if (field == null) continue;
            String nativeName = firstOriginalText(
                    field.getFieldName(), field.getScriptName());
            if (nativeName == null) continue;
            PathValue value = readPath(params, nativeName);
            String scriptPath = firstText(field.getScriptName(), field.getFieldName());
            if (!value.present && scriptPath != null && !scriptPath.equals(nativeName)) {
                value = readPath(params, scriptPath);
            }
            result.put(nativeName, value.present
                    ? coerce(nativeName, field.getFieldType(), value.value) : null);
        }
        return result;
    }

    /**
     * 读取指定路径并按字段类型回填转换后的值。供 {@code bindModelInputs} 使用。
     *
     * @param params 本次调用的业务参数，键为字段原名
     * @param path 需要定位的路径
     * @param type 用于选择处理分支的类型
     */
    private void bindOne(Map<String, Object> params, String path, String type) {
        if (path == null) return;
        PathValue pathValue = readPath(params, path);
        if (!pathValue.present) {
            // 模型声明字段即使请求没有传入，也必须形成显式 null，交给模型运行时或配置的默认值处理。
            setPath(params, path, null);
            if (path.indexOf('.') >= 0) params.remove(path);
            return;
        }
        Object value = coerce(path, type, pathValue.value);
        setPath(params, path, value);
        if (path.indexOf('.') >= 0) {
            params.remove(path);
        }
    }

    /**
     * 将单个规则字段的取值写入执行参数。供 {@code bindRuleInputsInPlace} 使用。
     *
     * @param params 本次调用的业务参数，键为字段原名
     * @param field 规则输入字段契约
     * @param options 控制本次取值范围、来源和调用缓存的选项
     */
    private void bindRuleField(Map<String, Object> params, RuleDefinitionInputField field,
                               VariableResolveOptions options) {
        String path = firstText(field.getScriptName(), field.getFieldName());
        if (path == null) return;
        PathValue pathValue = readPath(params, path);
        boolean tracksStatus = options.requiresSourceStatus(field.getRefType(), field.getVarId());
        if (!pathValue.present) {
            if (tracksStatus) options.recordSourceState(field.getRefType(), field.getVarId(), "PRESENCE", "MISSING");
            // 数据对象、模型及模型输出可能由执行计划按需解析；保留 absent，避免提前写 null
            // 让引用计划误判为已读取。普通声明字段则显式暴露 null。
            if (tracksStatus || isDeferredSourceReference(field)) return;
            setPath(params, path, null);
            if (path.indexOf('.') >= 0) params.remove(path);
            return;
        }
        if (tracksStatus) options.recordSourceState(field.getRefType(), field.getVarId(), "PRESENCE", "PRESENT");
        if (tracksStatus) return;
        try {
            Object value = coerce(path, field.getFieldType(), pathValue.value);
            setPath(params, path, value);
            if (path.indexOf('.') >= 0) params.remove(path);
        } catch (IllegalArgumentException e) {
            if (!tracksStatus) throw e;
            options.recordSourceState(field.getRefType(), field.getVarId(), "PRESENCE", "INVALID");
            setPath(params, path, null);
            if (path.indexOf('.') >= 0) params.remove(path);
        }
    }

    /**
     * 为不带资源身份的入参准备缺失值。供 {@code bindRuleInputs} 使用。
     *
     * @param fields 规则输入字段集合
     * @param params 本次调用的业务参数，键为字段原名
     */
    private void materializeUntypedMissingFields(List<RuleDefinitionInputField> fields,
                                                  Map<String, Object> params) {
        for (RuleDefinitionInputField field : fields == null
                ? Collections.<RuleDefinitionInputField>emptyList() : fields) {
            if (field == null || field.getRefType() != null && !field.getRefType().isBlank()) continue;
            String path = firstText(field.getScriptName(), field.getFieldName());
            if (path != null && !readPath(params, path).present) setPath(params, path, null);
        }
    }

    /**
     * 检查字段是否应等到读取时再从引用来源取值。供 {@code bindRuleField} 使用。
     *
     * @param field 规则输入字段契约
     * @return 字段是否应等到读取时再从引用来源取值
     */
    private boolean isDeferredSourceReference(RuleDefinitionInputField field) {
        String refType = field == null || field.getRefType() == null
                ? "" : field.getRefType().trim().toUpperCase(Locale.ROOT);
        return "DATA_OBJECT".equals(refType) || "MODEL".equals(refType)
                || "MODEL_OUTPUT".equals(refType);
    }

    /**
     * 按声明类型转换输入值。供 {@code bindOne} 使用。
     *
     * @param path 需要定位的路径
     * @param type 用于选择处理分支的类型
     * @param value 待处理的原值
     * @return 转换后的字段值
     * @throws IllegalArgumentException 字段[
     */
    private Object coerce(String path, String type, Object value) {
        value = MissingValueSemantics.normalize(value);
        if (value == null || type == null) return value;
        String normalized = type.trim().toUpperCase(Locale.ROOT);
        try {
            switch (normalized) {
                case "INTEGER":
                case "INT":
                    if (value instanceof Integer) return value;
                    return decimal(value).intValueExact();
                case "LONG":
                    if (value instanceof Long) return value;
                    return decimal(value).longValueExact();
                case "DECIMAL":
                    return decimal(value);
                case "NUMBER":
                case "DOUBLE":
                case "FLOAT":
                case "PROBABILITY":
                    if (value instanceof Number && !(value instanceof BigDecimal)) {
                        return ((Number) value).doubleValue();
                    }
                    return decimal(value).doubleValue();
                case "BOOLEAN":
                case "BOOL":
                    return bool(value);
                case "ARRAY":
                case "LIST":
                case "VECTOR":
                    return list(value);
                case "OBJECT":
                case "MAP":
                    return map(value);
                case "STRING":
                case "ENUM":
                    return value instanceof String ? value : String.valueOf(value);
                default:
                    return value;
            }
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("字段[" + path + "]期望类型" + normalized
                    + "，实际值类型" + value.getClass().getSimpleName() + "，值无法转换", e);
        }
    }

    /**
     * 将输入转换为十进制数。供 {@code coerce} 使用。
     *
     * @param value 转换前的原始值
     * @return 小数
     */
    private BigDecimal decimal(Object value) {
        if (value instanceof BigDecimal) return (BigDecimal) value;
        if (value instanceof Number) return new BigDecimal(String.valueOf(value));
        return new BigDecimal(String.valueOf(value).trim());
    }

    /**
     * 将输入转换为布尔值。供 {@code coerce} 使用。
     *
     * @param value 转换前的原始值
     * @return 本次操作是否成功
     */
    private Boolean bool(Object value) {
        if (value instanceof Boolean) return (Boolean) value;
        if (value instanceof Number) {
            int number = ((Number) value).intValue();
            if (number == 1) return true;
            if (number == 0) return false;
        }
        String text = String.valueOf(value).trim().toLowerCase(Locale.ROOT);
        if ("true".equals(text) || "1".equals(text)) return true;
        if ("false".equals(text) || "0".equals(text)) return false;
        throw new IllegalArgumentException("invalid boolean");
    }

    /**
     * 将参数转换为列表。供 {@code coerce} 使用。
     *
     * @param value 待处理的原值
     * @return 转换后的集合值
     */
    private List<Object> list(Object value) {
        if (value instanceof List) return copyList((List<?>) value);
        if (value.getClass().isArray()) {
            List<Object> result = new ArrayList<>();
            for (int i = 0; i < Array.getLength(value); i++) result.add(copyValue(Array.get(value, i)));
            return result;
        }
        if (value instanceof String) {
            return copyList(JSON.parseArray(((String) value).trim()));
        }
        throw new IllegalArgumentException("invalid list");
    }

    /**
     * 将输入整理成键值对。供 {@code coerce} 使用。
     *
     * @param value 待处理的原值
     * @return 转换后的对象属性表
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> map(Object value) {
        if (value instanceof Map) return copyMap((Map<String, Object>) value);
        if (value instanceof String) return copyMap(JSON.parseObject(((String) value).trim()));
        throw new IllegalArgumentException("invalid map");
    }

    /**
     * 按路径从对象、数组或字段映射中读取目标值。供 {@code bindOne} 使用。
     *
     * @param params 本次调用的业务参数，键为字段原名
     * @param path 需要定位的路径
     * @return 目标值及其在输入中是否存在的标记
     */
    private PathValue readPath(Map<String, Object> params, String path) {
        if (params.containsKey(path)) return new PathValue(true, params.get(path));
        Object current = params;
        for (String part : path.split("\\.")) {
            if (!(current instanceof Map) || !((Map<?, ?>) current).containsKey(part)) {
                return new PathValue(false, null);
            }
            current = ((Map<?, ?>) current).get(part);
        }
        return new PathValue(true, current);
    }

    /**
     * 沿字段路径写入绑定后的值。供 {@code bindOne} 使用。
     *
     * @param params 本次调用的业务参数，键为字段原名
     * @param path 需要定位的路径
     * @param value 待写入的字段值
     */
    @SuppressWarnings("unchecked")
    private void setPath(Map<String, Object> params, String path, Object value) {
        String[] parts = path.split("\\.");
        Map<String, Object> current = params;
        for (int i = 0; i < parts.length; i++) {
            if (i == parts.length - 1) {
                current.put(parts[i], value);
            } else {
                Object child = current.get(parts[i]);
                if (!(child instanceof Map)) {
                    child = new LinkedHashMap<String, Object>();
                    current.put(parts[i], child);
                }
                current = (Map<String, Object>) child;
            }
        }
    }

    /**
     * 移除原请求未提供的字段，保留显式空值。供 {@code bindRuleInputsPreservingMissing} 使用。
     *
     * @param params 本次调用的业务参数，键为字段原名
     * @param path 需要定位的路径
     */
    @SuppressWarnings("unchecked")
    private void removePath(Map<String, Object> params, String path) {
        if (params == null || path == null) return;
        String[] parts = path.split("\\.");
        if (parts.length == 1) {
            params.remove(parts[0]);
            return;
        }
        Map<String, Object> current = params;
        for (int i = 0; i < parts.length - 1; i++) {
            Object child = current.get(parts[i]);
            if (!(child instanceof Map<?, ?>)) return;
            current = (Map<String, Object>) child;
        }
        current.remove(parts[parts.length - 1]);
    }

    /**
     * 复制键值数据，供本次调用独立修改。供 {@code map} 使用。
     *
     * @param source 供读取或转换的源数据
     * @return 复制后的参数表
     */
    private Map<String, Object> copyMap(Map<String, Object> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (source != null) {
            for (Map.Entry<String, Object> entry : source.entrySet()) {
                result.put(entry.getKey(), copyValue(entry.getValue()));
            }
        }
        return result;
    }

    /**
     * 整理嵌套映射中的键和值。供 {@code bindModelInputs} 使用。
     *
     * @param source 供读取或转换的源数据
     * @return 嵌套映射中的键和值
     */
    private Map<String, Object> normalizeMap(Map<String, Object> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (source == null) return result;
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            result.put(entry.getKey(), MissingValueSemantics.normalize(entry.getValue()));
        }
        return result;
    }

    /**
     * 复制列表元素。供 {@code list} 使用。
     *
     * @param source 源数据集合
     * @return 按输入类型转换后的元素列表
     */
    private List<Object> copyList(List<?> source) {
        List<Object> result = new ArrayList<>();
        if (source != null) {
            for (Object value : source) result.add(copyValue(value));
        }
        return result;
    }

    /**
     * 复制当前字段值。供 {@code list} 使用。
     *
     * @param value 待处理的原值
     * @return 复制当前字段值
     */
    @SuppressWarnings("unchecked")
    private Object copyValue(Object value) {
        if (value instanceof Map) return copyMap((Map<String, Object>) value);
        if (value instanceof List) return copyList((List<?>) value);
        return value;
    }

    /**
     * 按调用方传入的顺序选择首个有效文本。
     *
     * @param values 同一上下文中的值集合
     * @return 按顺序找到的首个有效文本
     */
    private String firstText(String... values) {
        for (String value : values) {
            if (value != null && !value.trim().isEmpty()) return value.trim();
        }
        return null;
    }

    /**
     * 选择首个非空名称并保留原始拼写。供 {@code projectModelInputs} 使用。
     *
     * @param values 同一上下文中的值集合
     * @return 原始文本，无可用值时返回 null
     */
    private String firstOriginalText(String... values) {
        for (String value : values) {
            if (value != null && !value.trim().isEmpty()) return value;
        }
        return null;
    }

    /** 同时表示字段是否存在及其值，区分路径缺失与显式空值。 */
    private static class PathValue {
        private final boolean present;
        private final Object value;

        /**
         * 构造路径值，供执行参数使用。
         *
         * @param present 是否存在
         * @param value 待处理的原值
         */
        private PathValue(boolean present, Object value) {
            this.present = present;
            this.value = value;
        }
    }
}
