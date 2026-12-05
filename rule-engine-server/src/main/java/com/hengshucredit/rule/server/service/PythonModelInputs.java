package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.entity.RuleModelInputField;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Python 原生参数不经 PMML/ONNX 类型转换；缺失、JSON null 与业务假值分别传递。 */
final class PythonModelInputs {
    private static final Object MISSING = new Object();
    private PythonModelInputs() {}

    static Map<String,Object> bind(List<RuleModelInputField> fields, Map<String,Object> values,
                                   Map<String,Object> references, OperandValueResolver.FunctionInvoker functions,
                                   Map<String,Object> supplied) {
        Map<String,Object> result = new LinkedHashMap<>();
        if (supplied != null) result.putAll(supplied);
        for (RuleModelInputField field : fields == null ? List.<RuleModelInputField>of() : fields) {
            if (field == null || Integer.valueOf(0).equals(field.getStatus())) continue;
            String name = field.getFieldName();
            Object value;
            if (hasText(field.getSourceOperand())) {
                value = operand(field.getSourceOperand(), values, references, functions);
            } else if (field.getVarId() != null && hasText(field.getRefType())) {
                value = read(references, field.getRefType().toUpperCase(Locale.ROOT) + ":" + field.getVarId());
            } else {
                value = read(values, hasText(field.getScriptName()) ? field.getScriptName() : name);
                if (value == MISSING && result.containsKey(name)) value = result.get(name);
            }
            if (value == MISSING && hasText(field.getDefaultOperand())) value = operand(field.getDefaultOperand(), values, references, functions);
            if (value == MISSING && hasText(field.getDefaultValue())) {
                try { value = JSON.parse(field.getDefaultValue()); }
                catch (com.alibaba.fastjson.JSONException e) { value = field.getDefaultValue(); }
            }
            if (value == MISSING) result.remove(name);
            else result.put(name, value);
        }
        return result;
    }

    private static Object operand(String json, Map<String,Object> values, Map<String,Object> references,
                                  OperandValueResolver.FunctionInvoker functions) {
        JSONObject operand = JSON.parseObject(json);
        String kind = operand.getString("kind");
        if (("PATH".equals(kind) || "REFERENCE".equals(kind))
                && com.hengshucredit.rule.core.compiler.OperandVersion.fixedVersionId(operand) == null) {
            String refType = operand.getString("refType");
            Long id = operand.getLong("refId");
            if (refType != null && id != null) {
                Object root = read(references, refType.toUpperCase(Locale.ROOT) + ":" + id);
                if (root == MISSING && "CONSTANT".equalsIgnoreCase(refType))
                    throw new IllegalArgumentException("找不到受管常量 " + id);
                String relative = operand.getString("relativePath");
                if (root == MISSING || !hasText(relative)) return root;
                if (!relative.startsWith(".") && !relative.startsWith("[")) throw new IllegalArgumentException("无效的模型字段相对路径");
                return path(root, relative);
            }
            if ("REFERENCE".equals(kind)) throw new IllegalArgumentException("受管字段引用缺少 ID 或引用类型");
            String key = operand.getString("value");
            return read(values, hasText(key) ? key : operand.getString("code"));
        }
        return OperandValueResolver.resolve(operand, values, references, functions);
    }

    static boolean present(Map<String,Object> values, String name) { return read(values, name) != MISSING; }

    private static Object read(Map<String,Object> values, String name) {
        if (values == null || name == null || name.isEmpty()) return MISSING;
        if (values.containsKey(name)) return values.get(name);
        return path(values, name);
    }

    private static Object path(Object node, String path) {
        if (path.startsWith(".")) path = path.substring(1);
        String[] parts = path.replaceAll("\\[([0-9]+)]", ".$1").split("\\.", -1);
        for (String part : parts) {
            if (part.isEmpty()) continue;
            if (node instanceof Map<?,?> map && map.containsKey(part)) node = map.get(part);
            else if (node instanceof List<?> list && part.matches("[0-9]{1,9}") && Integer.parseInt(part) < list.size()) node = list.get(Integer.parseInt(part));
            else return MISSING;
        }
        return node;
    }

    private static boolean hasText(String text) { return text != null && !text.isBlank(); }
}
