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
    /** 仅提供静态操作，禁止外部实例化。 */
    private PythonModelInputs() {}

    /** 引擎数值字段可能以 9.0 传递。只对规则绑定的整型入参作精确转换，单模型原生 JSON 仍按契约验证。 */
    static void normalizeBoundIntegers(List<RuleModelInputField> fields, Map<String,Object> bound) {
        if (fields == null) return;
        for (var field : fields) {
            if (field == null || Integer.valueOf(0).equals(field.getStatus()) || !"INTEGER".equals(field.getFieldType())) continue;
            var name = field.getFieldName();
            if (bound.get(name) instanceof Number number) {
                try {
                    bound.put(name,new java.math.BigDecimal(number.toString()).toBigIntegerExact());
                } catch (ArithmeticException | NumberFormatException invalid) {
                    throw new IllegalArgumentException("Python 整数输入不能包含小数或非有限值：" + name);
                }
            }
        }
    }

    /**
     * 按契约组织Python推理输入，保留字段是否传入的区别。调用入口见 {@code RuleModelService.scorePython}。
     *
     * @param fields 模型输入字段集合
     * @param values 按字段名或资源键组织的取值
     * @param references 本次解析的引用集合
     * @param functions 当前范围内的函数定义
     * @param supplied 调用方显式提供的值
     * @return 按Python模型输入契约绑定的参数
     */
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

    /**
     * 读取模型字段绑定的输入表达式。供 {@code bind} 使用。
     *
     * @param json JSON原文
     * @param values 按字段名或资源键组织的取值
     * @param references 本次解析的引用集合
     * @param functions 当前范围内的函数定义
     * @return 模型字段绑定的输入表达式
     */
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

    /**
     * 检查输入中是否显式给出了该字段。调用入口见 {@code VariableSourceResolver.buildModelParams}。
     *
     * @param values 按字段名或资源键组织的取值
     * @param name 配置名称
     * @return 输入中是否显式给出了该字段
     */
    static boolean present(Map<String,Object> values, String name) { return read(values, name) != MISSING; }

    /**
     * 按路径读取推理输入。供 {@code bind} 使用。
     *
     * @param values 按字段名或资源键组织的取值
     * @param name 配置名称
     * @return 推理输入
     */
    private static Object read(Map<String,Object> values, String name) {
        if (values == null || name == null || name.isEmpty()) return MISSING;
        if (values.containsKey(name)) return values.get(name);
        return path(values, name);
    }

    /**
     * 将字段名转换为访问路径。供 {@code read} 使用。
     *
     * @param node 当前处理的节点
     * @param path 需要定位的路径
     * @return 路径
     */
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

    /**
     * 判断文本是否包含非空白字符。
     *
     * @param text 输入文本
     * @return 文本非空且含有非空白字符时返回true
     */
    private static boolean hasText(String text) { return text != null && !text.isBlank(); }
}
