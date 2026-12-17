package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.core.compiler.ContentOperation;
import com.hengshucredit.rule.core.function.BuiltinFunctionInvoker;
import com.hengshucredit.rule.core.util.MissingValueSemantics;

import java.math.BigDecimal;
import java.math.MathContext;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.Set;
import com.hengshucredit.rule.model.entity.RuleModelInputField;

/** 在模型调用等 Java 运行时场景中解析统一 Operand。 */
public final class OperandValueResolver {

    /** 根据操作数提供的函数和实参执行计算。 */
    @FunctionalInterface
    public interface FunctionInvoker {
        /**
         * 执行操作数引用的受管函数。
         *
         * @param functionId 函数主键
         * @param functionCode 函数编码
         * @param args 调用参数，按目标方法声明的顺序传入
         * @return 受管函数的返回值
         */
        Object invoke(Long functionId, String functionCode, List<Object> args);
    }

    /** 仅提供静态操作，禁止外部实例化。 */
    private OperandValueResolver() {
    }

    /**
     * 递归计算结构化操作数。调用入口见 {@code call}。
     *
     * @param operandJson 表达式节点的JSON文本
     * @param values 按字段名或资源键组织的取值
     * @return 表达式求值结果
     */
    public static Object resolve(String operandJson, Map<String, Object> values) {
        return resolve(operandJson, values, java.util.Collections.emptyMap());
    }

    /**
     * 递归计算结构化操作数。调用入口见 {@code call}。
     *
     * @param operandJson 表达式节点的JSON文本
     * @param values 按字段名或资源键组织的取值
     * @param referenceValues 引用取值
     * @return 表达式求值结果
     */
    public static Object resolve(String operandJson, Map<String, Object> values,
                                 Map<String, Object> referenceValues) {
        return resolve(operandJson, values, referenceValues, null);
    }

    /**
     * 递归计算结构化操作数。调用入口见 {@code call}。
     *
     * @param operandJson 表达式节点的JSON文本
     * @param values 按字段名或资源键组织的取值
     * @param referenceValues 引用取值
     * @param functionInvoker 函数调用器
     * @return 表达式求值结果
     */
    public static Object resolve(String operandJson, Map<String, Object> values,
                                 Map<String, Object> referenceValues, FunctionInvoker functionInvoker) {
        if (operandJson == null || operandJson.trim().isEmpty()) return null;
        return resolve(JSON.parseObject(operandJson), values, referenceValues, functionInvoker);
    }

    /**
     * 递归计算结构化操作数。调用入口见 {@code call}。
     *
     * @param operand 结构化表达式节点
     * @param values 按字段名或资源键组织的取值
     * @return 表达式求值结果
     */
    public static Object resolve(JSONObject operand, Map<String, Object> values) {
        return resolve(operand, values, java.util.Collections.emptyMap());
    }

    /**
     * 递归计算结构化操作数。调用入口见 {@code call}。
     *
     * @param operand 结构化表达式节点
     * @param values 按字段名或资源键组织的取值
     * @param referenceValues 引用取值
     * @return 表达式求值结果
     */
    public static Object resolve(JSONObject operand, Map<String, Object> values,
                                 Map<String, Object> referenceValues) {
        return resolve(operand, values, referenceValues, null);
    }

    /**
     * 递归计算结构化操作数。调用入口见 {@code call}。
     *
     * @param operand 结构化表达式节点
     * @param values 按字段名或资源键组织的取值
     * @param referenceValues 引用取值
     * @param functionInvoker 函数调用器
     * @return 表达式求值结果
     */
    public static Object resolve(JSONObject operand, Map<String, Object> values,
                                 Map<String, Object> referenceValues, FunctionInvoker functionInvoker) {
        if (operand == null) throw new IllegalArgumentException("表达式参数不能为空");
        String kind = operand.getString("kind");
        if (kind == null || kind.trim().isEmpty()) throw new IllegalArgumentException("表达式节点类型不能为空");
        Long versionId = com.hengshucredit.rule.core.compiler.OperandVersion.fixedVersionId(operand);
        if (versionId != null) {
            List<Object> args = new ArrayList<>();
            boolean function = "FUNCTION".equals(kind);
            JSONArray source = function ? operand.getJSONArray("args") : null;
            if (source != null) for (int index = 0; index < source.size(); index++)
                args.add(resolve(source.getJSONObject(index), values, referenceValues, functionInvoker));
            return com.hengshucredit.rule.core.engine.RuntimeContextBridge.currentContext().resourceVersionValue(
                    new com.hengshucredit.rule.core.engine.ResourceVersionCall(function ? "FUNCTION" : operand.getString("refType"),
                            operand.getLong(function ? "functionId" : "refId"), versionId, operand.getString("relativePath"), args, null, null, operand.getString("versionSource")));
        }
        if ("LITERAL".equals(kind)) return literal(operand.get("value"), operand.getString("valueType"));
        if ("PATH".equals(kind) || "REFERENCE".equals(kind)) {
            if ("REFERENCE".equals(kind)
                    && (operand.getLong("refId") == null || empty(operand.getString("refType")))) {
                throw new IllegalArgumentException("受管字段引用缺少 ID 或引用类型");
            }
            boolean managed = operand.getLong("refId") != null && !empty(operand.getString("refType"));
            if (managed && "CONSTANT".equalsIgnoreCase(operand.getString("refType"))) {
                Long refId = operand.getLong("refId");
                String refKey = refId == null ? null : "CONSTANT:" + refId;
                if (refKey == null || referenceValues == null || !referenceValues.containsKey(refKey)) {
                    throw new IllegalArgumentException("常量引用不存在、已停用或值不合法，ID=" + refId);
                }
                return relativeValue(referenceValues.get(refKey), operand.getString("relativePath"));
            }
            if (managed) {
                String refKey = operand.getString("refType").trim().toUpperCase() + ":" + operand.getLong("refId");
                if (referenceValues != null && referenceValues.containsKey(refKey)) {
                    return relativeValue(referenceValues.get(refKey), operand.getString("relativePath"));
                }
            }
            String path = firstText(operand.getString("value"), operand.getString("code"));
            return readPath(values, path);
        }
        if ("FUNCTION".equals(kind)) return call(operand, values, referenceValues, functionInvoker);
        if ("OPERATION".equals(kind)) return operation(operand, values, referenceValues, functionInvoker);
        if ("ACCESS".equals(kind)) return access(operand, values, referenceValues, functionInvoker);
        if ("CAST".equals(kind)) return cast(operand.getString("targetType"),
                resolveRequired(operand.getJSONObject("operand"), values, referenceValues, functionInvoker));
        if ("ARRAY".equals(kind)) return resolveArray(operand.getJSONArray("items"), values, referenceValues, functionInvoker);
        if ("LIST_QUERY".equals(kind)) {
            throw new IllegalArgumentException("名单查询节点只能由服务端名单执行器解析");
        }
        throw new IllegalArgumentException("不支持的表达式节点类型: " + kind);
    }

    /**
     * 读取相对根对象的字段值。供 {@code resolve} 使用。
     *
     * @param value 待处理的原值
     * @param path 需要定位的路径
     * @return 相对根对象的字段值
     * @throws IllegalArgumentException 相对字段路径必须以 . 或 [ 开头
     */
    private static Object relativeValue(Object value, String path) {
        if (empty(path)) return value;
        if (!path.startsWith(".") && !path.startsWith("[")) {
            throw new IllegalArgumentException("相对字段路径必须以 . 或 [ 开头");
        }
        return value == null ? null : com.alibaba.fastjson.JSONPath.eval(value, "$" + path);
    }

    /**
     * 提取表达式涉及的字段路径。
     *
     * @param operandJson 表达式节点的JSON文本
     * @return 表达式涉及的字段路径集合
     */
    public static Set<String> collectPaths(String operandJson) {
        Set<String> paths = new LinkedHashSet<>();
        if (operandJson == null || operandJson.trim().isEmpty()) return paths;
        collectPaths(JSON.parseObject(operandJson), paths);
        return paths;
    }

    /**
     * 按受管引用的稳定 ID 构建 Java 运行时值，避免字段改名后继续读取 Operand 中的旧 code。
     *
     * @param referencePaths 引用路径
     * @param values 按字段名或资源键组织的取值
     * @param trustedValues 可信取值
     * @return 资源身份到输入值的映射
     */
    public static Map<String, Object> buildReferenceValues(Map<String, String> referencePaths,
                                                            Map<String, Object> values,
                                                            Map<String, Object> trustedValues) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (trustedValues != null) result.putAll(trustedValues);
        if (referencePaths == null) return result;
        for (Map.Entry<String, String> entry : referencePaths.entrySet()) {
            String refKey = entry.getKey();
            if (empty(refKey) || refKey.toUpperCase().startsWith("CONSTANT:")) continue;
            result.put(refKey, readPath(values, entry.getValue()));
        }
        return result;
    }

    /**
     * 收集需要按主键解析的引用。调用入口见 {@code RuleExpressionTestService.context}。
     *
     * @param operandJson 表达式节点的JSON文本
     * @return 引用列表
     */
    static List<JSONObject> collectReferences(String operandJson) {
        List<JSONObject> references = new ArrayList<>();
        if (operandJson == null || operandJson.trim().isEmpty()) return references;
        collectReferences(JSON.parseObject(operandJson), references);
        return references;
    }

    /**
     * 在模型推理前计算绑定到各输入字段的表达式。调用入口见 {@code VariableSourceResolver.buildModelParams}。
     *
     * @param fields 模型输入字段集合
     * @param values 按字段名或资源键组织的取值
     * @return 按模型声明绑定后的输入
     */
    public static Map<String, Object> bindModelInputs(List<RuleModelInputField> fields, Map<String, Object> values) {
        return bindModelInputs(fields, values, java.util.Collections.emptyMap());
    }

    /**
     * 在模型推理前计算绑定到各输入字段的表达式。调用入口见 {@code VariableSourceResolver.buildModelParams}。
     *
     * @param fields 模型输入字段集合
     * @param values 按字段名或资源键组织的取值
     * @param referenceValues 引用取值
     * @return 按模型声明绑定后的输入
     */
    public static Map<String, Object> bindModelInputs(List<RuleModelInputField> fields, Map<String, Object> values,
                                                       Map<String, Object> referenceValues) {
        return bindModelInputs(fields, values, referenceValues, null);
    }

    /**
     * 在模型推理前计算绑定到各输入字段的表达式。调用入口见 {@code VariableSourceResolver.buildModelParams}。
     *
     * @param fields 模型输入字段集合
     * @param values 按字段名或资源键组织的取值
     * @param referenceValues 引用取值
     * @param functionInvoker 函数调用器
     * @return 按模型声明绑定后的输入
     */
    public static Map<String, Object> bindModelInputs(List<RuleModelInputField> fields, Map<String, Object> values,
                                                       Map<String, Object> referenceValues, FunctionInvoker functionInvoker) {
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        if (values != null) result.putAll(values);
        if (fields == null) return result;
        for (RuleModelInputField field : fields) {
            String fieldName = firstText(field.getFieldName(), field.getScriptName());
            if (fieldName == null) continue;
            Object value = resolve(field.getSourceOperand(), values, referenceValues, functionInvoker);
            value = MissingValueSemantics.normalize(value);
            boolean sourceIsConstant = isConstantReference(field.getSourceOperand());
            String managedRefKey = managedRefKey(field);
            boolean managedReferencePresent = managedRefKey != null && referenceValues != null
                    && referenceValues.containsKey(managedRefKey);
            if (managedReferencePresent && empty(field.getSourceOperand())) {
                value = referenceValues.get(managedRefKey);
            }
            boolean defaultIsConstant = false;
            if (value == null && !sourceIsConstant && !managedReferencePresent && empty(field.getSourceOperand())) {
                value = readPath(values, firstText(field.getScriptName(), field.getFieldName()));
            }
            if (value == null && !sourceIsConstant && !managedReferencePresent) {
                value = resolve(field.getDefaultOperand(), values, referenceValues, functionInvoker);
                defaultIsConstant = isConstantReference(field.getDefaultOperand());
            }
            if (value == null && !sourceIsConstant && !managedReferencePresent && !defaultIsConstant
                    && field.getDefaultValue() != null && !field.getDefaultValue().trim().isEmpty()) {
                value = MissingValueSemantics.normalize(parseJsonOrRaw(field.getDefaultValue()));
            }
            result.put(fieldName, MissingValueSemantics.normalize(value));
        }
        return result;
    }

    /**
     * 根据资源类型与主键构造取值键。供 {@code bindModelInputs} 使用。
     *
     * @param field 模型输入字段描述
     * @return 受管引用键，无可用值时返回 null
     */
    private static String managedRefKey(RuleModelInputField field) {
        if (field == null || field.getVarId() == null || empty(field.getRefType())) return null;
        return field.getRefType().trim().toUpperCase() + ":" + field.getVarId();
    }

    /**
     * 将计算结果写入目标字段。调用入口见 {@code VariableSourceResolver.writeModelOutputs}。
     *
     * @param operandJson 表达式节点的JSON文本
     * @param values 按字段名或资源键组织的取值
     * @param value 待处理的原值
     */
    public static void write(String operandJson, Map<String, Object> values, Object value) {
        write(operandJson, values, value, null);
    }

    /**
     * 将计算结果写入目标字段。调用入口见 {@code VariableSourceResolver.writeModelOutputs}。
     *
     * @param operandJson 表达式节点的JSON文本
     * @param values 按字段名或资源键组织的取值
     * @param value 待处理的原值
     * @param referencePaths 引用路径
     */
    public static void write(String operandJson, Map<String, Object> values, Object value,
                              Map<String, String> referencePaths) {
        if (operandJson == null || operandJson.trim().isEmpty() || values == null) return;
        JSONObject operand = JSON.parseObject(operandJson);
        String kind = operand.getString("kind");
        if (!"PATH".equals(kind) && !"REFERENCE".equals(kind)) return;
        String path = firstText(operand.getString("value"), operand.getString("code"));
        if (referencePaths != null && operand.getLong("refId") != null && !empty(operand.getString("refType"))) {
            path = referencePaths.get(operand.getString("refType") + ":" + operand.getLong("refId"));
            if (empty(path)) throw new IllegalArgumentException("模型输出目标不在执行快照中");
            if (!empty(operand.getString("relativePath"))) path += operand.getString("relativePath");
        }
        if (path == null || path.trim().isEmpty()) return;
        String[] parts = path.split("\\.");
        Map<String, Object> current = values;
        for (int i = 0; i < parts.length - 1; i++) {
            Object nested = current.get(parts[i]);
            Map<String, Object> next = nested instanceof Map<?, ?> rawNested
                    ? stringKeyedMap(rawNested) : new LinkedHashMap<>();
            current.put(parts[i], next);
            current = next;
        }
        current.put(parts[parts.length - 1], value);
    }

    /**
     * 提取表达式涉及的字段路径。
     *
     * @param operand 结构化表达式节点
     * @param paths 用于收集路径的集合，调用时原地追加
     */
    private static void collectPaths(JSONObject operand, Set<String> paths) {
        if (operand == null) return;
        String kind = operand.getString("kind");
        if ("PATH".equals(kind) || "REFERENCE".equals(kind)) {
            String path = firstText(operand.getString("value"), operand.getString("code"));
            if (path != null && !path.trim().isEmpty()) paths.add(path);
            return;
        }
        for (JSONObject child : children(operand)) collectPaths(child, paths);
    }

    /**
     * 收集需要按主键解析的引用。供 {@code RuleExpressionTestService.context} 使用。
     *
     * @param operand 结构化表达式节点
     * @param references 本次解析的引用集合
     */
    private static void collectReferences(JSONObject operand, List<JSONObject> references) {
        if (operand == null) return;
        String kind = operand.getString("kind");
        if ("PATH".equals(kind) || "REFERENCE".equals(kind)) {
            references.add(operand);
            return;
        }
        for (JSONObject child : children(operand)) collectReferences(child, references);
    }

    /**
     * 按函数参数顺序执行调用。供 {@code resolve} 使用。
     *
     * @param operand 结构化表达式节点
     * @param values 按字段名或资源键组织的取值
     * @param referenceValues 引用取值
     * @param functionInvoker 函数调用器
     * @return 受管函数的返回值
     */
    private static Object call(JSONObject operand, Map<String, Object> values,
                               Map<String, Object> referenceValues, FunctionInvoker functionInvoker) {
        String code = operand.getString("functionCode");
        JSONArray args = operand.getJSONArray("args");
        List<Object> resolved = new ArrayList<>();
        if (args != null) {
            for (int i = 0; i < args.size(); i++) {
                resolved.add(resolve(args.getJSONObject(i), values, referenceValues, functionInvoker));
            }
        }
        Long functionId = operand.getLong("functionId");
        if (functionId != null && functionInvoker != null) {
            return functionInvoker.invoke(functionId, code, resolved);
        }
        return BuiltinFunctionInvoker.invoke(code, resolved);
    }

    /**
     * 求解复合表达式的运算结果。供 {@code resolve} 使用。
     *
     * @param operand 结构化表达式节点
     * @param values 按字段名或资源键组织的取值
     * @param referenceValues 引用取值
     * @param functionInvoker 函数调用器
     * @return 计算后的业务值
     */
    private static Object operation(JSONObject operand, Map<String, Object> values,
                                    Map<String, Object> referenceValues, FunctionInvoker functionInvoker) {
        JSONArray terms = operand.getJSONArray("terms");
        if (terms == null || terms.size() < 2) {
            throw new IllegalArgumentException("运算表达式 terms 至少需要 2 项");
        }
        List<Object> valueStack = new ArrayList<>();
        List<String> operatorStack = new ArrayList<>();
        for (int i = 0; i < terms.size(); i++) {
            JSONObject term = terms.getJSONObject(i);
            if (term == null) throw new IllegalArgumentException("第 " + (i + 1) + " 个运算项不能为空");
            String operator = term.getString("operator");
            if (i > 0 && com.hengshucredit.rule.core.compiler.ContentOperation.unary(operator)) {
                valueStack.add(com.hengshucredit.rule.core.compiler.ContentOperation.evaluate(operator, valueStack.remove(valueStack.size() - 1), null));
                continue;
            }
            if (i == 0) {
                if (!empty(operator)) throw new IllegalArgumentException("第 1 个运算项不能设置前置运算符");
            } else {
                if (precedence(operator) < 0) throw new IllegalArgumentException("不支持的运算符: " + operator);
                while (!operatorStack.isEmpty()
                        && precedence(operatorStack.get(operatorStack.size() - 1)) >= precedence(operator)) {
                    applyTop(valueStack, operatorStack);
                }
                operatorStack.add(operator);
            }
            valueStack.add(resolveRequired(term.getJSONObject("operand"), values, referenceValues, functionInvoker));
        }
        while (!operatorStack.isEmpty()) applyTop(valueStack, operatorStack);
        return valueStack.get(0);
    }

    /**
     * 确定运算符在表达式中的优先级。供 {@code operation} 使用。
     *
     * @param operator 比较或计算使用的运算符
     * @return 运算符在表达式中的优先级
     */
    private static int precedence(String operator) {
        if (com.hengshucredit.rule.core.compiler.ContentOperation.predicate(operator)) return com.hengshucredit.rule.core.compiler.ContentOperation.precedence(operator);
        if ("*".equals(operator) || "/".equals(operator) || "%".equals(operator)) return 6;
        if ("+".equals(operator) || "-".equals(operator)) return 5;
        if (">".equals(operator) || ">=".equals(operator) || "<".equals(operator) || "<=".equals(operator)) return 4;
        if ("==".equals(operator) || "!=".equals(operator)) return 3;
        if ("&&".equals(operator)) return 2;
        if ("||".equals(operator)) return 1;
        return -1;
    }

    /**
     * 计算运算栈顶部的操作。供 {@code operation} 使用。
     *
     * @param values 用于收集输入值的集合，调用时原地追加
     * @param operators 运算符
     */
    private static void applyTop(List<Object> values, List<String> operators) {
        String operator = operators.remove(operators.size() - 1);
        Object right = values.remove(values.size() - 1);
        Object left = values.remove(values.size() - 1);
        if (com.hengshucredit.rule.core.compiler.ContentOperation.predicate(operator)) values.add(com.hengshucredit.rule.core.compiler.ContentOperation.evaluate(operator, left, right));
        else if ("&&".equals(operator)) values.add(booleanValue(left) && booleanValue(right));
        else if ("||".equals(operator)) values.add(booleanValue(left) || booleanValue(right));
        else if (isComparison(operator)) values.add(compare(left, right, operator));
        else values.add(arithmetic(left, right, operator));
    }

    /**
     * 将数值运算符应用于左右操作数。供 {@code applyTop} 使用。
     *
     * @param left 左侧待比较值
     * @param right 右侧待比较值
     * @param operator 比较或计算使用的运算符
     * @return 计算后的业务值
     */
    private static Object arithmetic(Object left, Object right, String operator) {
        if ("+".equals(operator) && (!(left instanceof Number) || !(right instanceof Number))) {
            return String.valueOf(left == null ? "" : left) + String.valueOf(right == null ? "" : right);
        }
        BigDecimal a = number(left);
        BigDecimal b = number(right);
        if ("+".equals(operator)) return a.add(b);
        if ("-".equals(operator)) return a.subtract(b);
        if ("*".equals(operator)) return a.multiply(b);
        if ("/".equals(operator)) {
            if (BigDecimal.ZERO.compareTo(b) == 0) throw new IllegalArgumentException("除数不能为零");
            return a.divide(b, MathContext.DECIMAL128).stripTrailingZeros();
        }
        if ("%".equals(operator)) {
            if (BigDecimal.ZERO.compareTo(b) == 0) throw new IllegalArgumentException("除数不能为零");
            return a.remainder(b);
        }
        throw new IllegalArgumentException("不支持的运算符: " + operator);
    }

    /**
     * 判断操作符是否用于比较。供 {@code applyTop} 使用。
     *
     * @param operator 比较或计算使用的运算符
     * @return 操作符是否用于比较
     */
    private static boolean isComparison(String operator) {
        return "==".equals(operator) || "!=".equals(operator) || ">".equals(operator)
                || ">=".equals(operator) || "<".equals(operator) || "<=".equals(operator);
    }

    /**
     * 对两个操作数执行指定比较。供 {@code applyTop} 使用。
     *
     * @param left 左侧待比较值
     * @param right 右侧待比较值
     * @param operator 比较或计算使用的运算符
     * @return 本次操作是否成功
     */
    private static boolean compare(Object left, Object right, String operator) {
        int compared;
        if (left instanceof Number && right instanceof Number) compared = number(left).compareTo(number(right));
        else if (left == null || right == null) compared = left == right ? 0 : (left == null ? -1 : 1);
        else compared = String.valueOf(left).compareTo(String.valueOf(right));
        if ("==".equals(operator)) return compared == 0;
        if ("!=".equals(operator)) return compared != 0;
        if (">".equals(operator)) return compared > 0;
        if (">=".equals(operator)) return compared >= 0;
        if ("<".equals(operator)) return compared < 0;
        return compared <= 0;
    }

    /**
     * 读取指定的对象属性或数组元素。供 {@code resolve} 使用。
     *
     * @param operand 结构化表达式节点
     * @param values 按字段名或资源键组织的取值
     * @param referenceValues 引用取值
     * @param functionInvoker 函数调用器
     * @return 指定的对象属性或数组元素
     */
    private static Object access(JSONObject operand, Map<String, Object> values,
                                 Map<String, Object> referenceValues, FunctionInvoker functionInvoker) {
        Object target = resolveRequired(operand.getJSONObject("target"), values, referenceValues, functionInvoker);
        Object accessor = resolveRequired(operand.getJSONObject("accessor"), values, referenceValues, functionInvoker);
        String functionCode = "INDEX".equalsIgnoreCase(operand.getString("accessType")) ? "arrGet" : "objGet";
        return BuiltinFunctionInvoker.invoke(functionCode, Arrays.asList(target, accessor));
    }

    /**
     * 按目标类型转换值。供 {@code resolve} 使用。
     *
     * @param targetType 目标类型
     * @param value 待处理的原值
     * @return 转换后的目标值
     */
    private static Object cast(String targetType, Object value) {
        if (empty(targetType)) throw new IllegalArgumentException("转换目标类型不能为空");
        String type = targetType.trim().toUpperCase();
        if ("STRING".equals(type)) return value == null ? null : String.valueOf(value);
        if (isDecimal(type) || "INTEGER".equals(type) || "INT".equals(type) || "LONG".equals(type)) return number(value);
        if ("BOOLEAN".equals(type) || "BOOL".equals(type)) return booleanValue(value);
        if ("LIST".equals(type) || "ARRAY".equals(type) || "SET".equals(type)) return listValue(value);
        if ("MAP".equals(type) || "OBJECT".equals(type)) return mapValue(value);
        throw new IllegalArgumentException("不支持的转换目标类型: " + targetType);
    }

    /**
     * 逐项计算数组表达式。供 {@code resolve} 使用。
     *
     * @param items 条目集合
     * @param values 按字段名或资源键组织的取值
     * @param referenceValues 引用取值
     * @param functionInvoker 函数调用器
     * @return 数组列表
     */
    private static List<Object> resolveArray(JSONArray items, Map<String, Object> values,
                                             Map<String, Object> referenceValues, FunctionInvoker functionInvoker) {
        List<Object> result = new ArrayList<>();
        if (items == null) return result;
        for (int i = 0; i < items.size(); i++) {
            result.add(resolveRequired(items.getJSONObject(i), values, referenceValues, functionInvoker));
        }
        return result;
    }

    /**
     * 解析必填操作数并检查缺失值。供 {@code access} 使用。
     *
     * @param operand 结构化表达式节点
     * @param values 按字段名或资源键组织的取值
     * @param referenceValues 引用取值
     * @param functionInvoker 函数调用器
     * @return 表达式求值结果
     * @throws IllegalArgumentException 表达式参数不能为空
     */
    private static Object resolveRequired(JSONObject operand, Map<String, Object> values,
                                          Map<String, Object> referenceValues, FunctionInvoker functionInvoker) {
        if (operand == null) throw new IllegalArgumentException("表达式参数不能为空");
        return resolve(operand, values, referenceValues, functionInvoker);
    }

    /**
     * 读取带类型声明的固定值。供 {@code resolve} 使用。
     *
     * @param value 待处理的原值
     * @param valueType 值类型
     * @return 带类型声明的固定值，无可用值时返回 null
     */
    private static Object literal(Object value, String valueType) {
        String type = valueType == null ? "STRING" : valueType.trim().toUpperCase();
        if ("NULL".equals(type)) return null;
        String text = value == null ? "" : String.valueOf(value);
        if ("BOOLEAN".equals(type) || "BOOL".equals(type)) return Boolean.valueOf(text);
        if ("INTEGER".equals(type) || "INT".equals(type) || "LONG".equals(type) || isDecimal(type)) return new BigDecimal(text);
        if ("LIST".equals(type) || "ARRAY".equals(type)) return JSON.parseArray(text);
        if ("MAP".equals(type) || "OBJECT".equals(type)) return JSON.parseObject(text);
        return text;
    }

    /**
     * 检查数值是否需要按小数计算。供 {@code cast} 使用。
     *
     * @param type 用于选择处理分支的类型，分支判断包括{@code NUMBER}、{@code DOUBLE}、{@code FLOAT}、{@code DECIMAL}、{@code BIGDECIMAL}、{@code PROBABILITY}
     * @return 数值是否需要按小数计算
     */
    private static boolean isDecimal(String type) {
        return "NUMBER".equals(type) || "DOUBLE".equals(type) || "FLOAT".equals(type)
                || "DECIMAL".equals(type) || "BIGDECIMAL".equals(type) || "PROBABILITY".equals(type);
    }

    /**
     * 将输入解析为数值。供 {@code cast} 使用。
     *
     * @param value 转换前的原始值
     * @return 本次操作数值的数值
     */
    private static BigDecimal number(Object value) {
        if (value == null || String.valueOf(value).trim().isEmpty()) {
            throw new IllegalArgumentException("数值不能为空");
        }
        try {
            return value instanceof BigDecimal ? (BigDecimal) value : new BigDecimal(String.valueOf(value));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("无法转换为数值: " + value, e);
        }
    }

    /**
     * 转换布尔值。供 {@code cast} 使用。
     *
     * @param value 待处理的原值
     * @return 本次操作是否成功
     * @throws IllegalArgumentException 无法转换为布尔值
     */
    private static boolean booleanValue(Object value) {
        if (value instanceof Boolean) return (Boolean) value;
        if (value instanceof Number) return BigDecimal.ZERO.compareTo(number(value)) != 0;
        String text = value == null ? "" : String.valueOf(value).trim();
        if ("true".equalsIgnoreCase(text)) return true;
        if ("false".equalsIgnoreCase(text)) return false;
        throw new IllegalArgumentException("无法转换为布尔值: " + value);
    }

    /**
     * 转换集合类型的输入值。供 {@code cast} 使用。
     *
     * @param value 待处理的原值
     * @return 值列表
     */
    private static List<Object> listValue(Object value) {
        if (value == null) return new ArrayList<>();
        if (value instanceof Collection) return new ArrayList<>((Collection<?>) value);
        if (value.getClass().isArray()) {
            List<Object> result = new ArrayList<>();
            for (int i = 0; i < Array.getLength(value); i++) result.add(Array.get(value, i));
            return result;
        }
        if (value instanceof String) return new ArrayList<Object>(JSON.parseArray((String) value));
        return new ArrayList<>(Collections.singletonList(value));
    }

    /**
     * 转换对象类型的输入值。供 {@code cast} 使用。
     *
     * @param value 待处理的原值
     * @return 字段名到业务值的映射
     * @throws IllegalArgumentException 无法转换为 Map
     */
    private static Map<String, Object> mapValue(Object value) {
        if (value == null) return new LinkedHashMap<>();
        if (value instanceof Map<?, ?> raw) return stringKeyedMap(raw);
        if (value instanceof String) return JSON.parseObject((String) value);
        throw new IllegalArgumentException("无法转换为 Map: " + value);
    }

    /**
     * 把对象整理为以字符串为键的映射。供 {@code write} 使用。
     *
     * @param raw 尚未转换的原始值
     * @return 字段名到业务值的映射
     */
    private static Map<String, Object> stringKeyedMap(Map<?, ?> raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        raw.forEach((key, value) -> {
            if (key != null) result.put(String.valueOf(key), value);
        });
        return result;
    }

    /**
     * 列出当前操作数下需要继续遍历的子节点。供 {@code collectPaths} 使用。
     *
     * @param operand 结构化表达式节点
     * @return 子节点列表
     */
    private static List<JSONObject> children(JSONObject operand) {
        if (operand == null) return Collections.emptyList();
        List<JSONObject> children = new ArrayList<>();
        String kind = operand.getString("kind");
        if ("FUNCTION".equals(kind)) addChildren(children, operand.getJSONArray("args"));
        else if ("OPERATION".equals(kind)) {
            JSONArray terms = operand.getJSONArray("terms");
            if (terms != null) {
                for (int i = 0; i < terms.size(); i++) {
                    JSONObject term = terms.getJSONObject(i);
                    if (term != null && !ContentOperation.unary(term.getString("operator"))) {
                        children.add(term.getJSONObject("operand"));
                    }
                }
            }
        }
        else if ("ARRAY".equals(kind)) addChildren(children, operand.getJSONArray("items"));
        else if ("ACCESS".equals(kind)) {
            children.add(operand.getJSONObject("target"));
            children.add(operand.getJSONObject("accessor"));
        } else if ("CAST".equals(kind)) children.add(operand.getJSONObject("operand"));
        return children;
    }

    /**
     * 收集当前节点下一级的操作数。供 {@code children} 使用。
     *
     * @param target 用于收集JSON对象的集合，调用时原地追加
     * @param values 输入值集合
     */
    private static void addChildren(List<JSONObject> target, JSONArray values) {
        if (values == null) return;
        for (int i = 0; i < values.size(); i++) target.add(values.getJSONObject(i));
    }

    /**
     * 按路径从对象、数组或字段映射中读取目标值。供 {@code resolve} 使用。
     *
     * @param values 按字段名或资源键组织的取值
     * @param path 需要定位的路径
     * @return 路径指向的业务值
     */
    private static Object readPath(Map<String, Object> values, String path) {
        if (values == null || path == null || path.trim().isEmpty()) return null;
        if (values.containsKey(path)) return values.get(path);
        Object current = values;
        for (String part : path.split("\\.")) {
            if (!(current instanceof Map) || !((Map<?, ?>) current).containsKey(part)) return null;
            current = ((Map<?, ?>) current).get(part);
        }
        return current;
    }

    /**
     * 解析JSON值，无法解析时沿用原始内容。供 {@code bindModelInputs} 使用。
     *
     * @param value 转换前的原始值
     * @return JSON值
     */
    private static Object parseJsonOrRaw(String value) {
        try {
            return JSON.parse(value);
        } catch (Exception ignored) {
            return value;
        }
    }

    /**
     * 判断操作数是否指向系统或业务常量。供 {@code bindModelInputs} 使用。
     *
     * @param operandJson 表达式节点的JSON文本
     * @return 操作数是否指向系统或业务常量
     */
    private static boolean isConstantReference(String operandJson) {
        if (operandJson == null || operandJson.trim().isEmpty()) return false;
        try {
            JSONObject operand = JSON.parseObject(operandJson);
            return "REFERENCE".equals(operand.getString("kind"))
                    && "CONSTANT".equalsIgnoreCase(operand.getString("refType"));
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /**
     * 按调用方传入的顺序选择首个有效文本。
     *
     * @param first 优先使用的值
     * @param second 第二个值
     * @return 按顺序找到的首个有效文本
     */
    private static String firstText(String first, String second) {
        if (first != null && !first.trim().isEmpty()) return first;
        return second;
    }

    /**
     * 构造操作数值的空结果。供 {@code cast} 使用。
     *
     * @param value 待检查的文本，可为 null
     * @return 本次操作是否成功
     */
    private static boolean empty(String value) {
        return value == null || value.trim().isEmpty();
    }
}
