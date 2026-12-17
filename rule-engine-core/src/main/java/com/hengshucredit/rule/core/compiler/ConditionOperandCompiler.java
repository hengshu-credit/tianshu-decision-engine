package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSONObject;
import com.alibaba.fastjson.JSONArray;

import java.math.BigDecimal;

/** 统一条件叶 Operand 编译逻辑。 */
final class ConditionOperandCompiler {

    /**
     * 限制实例化，结构化条件叶子通过静态方法编译。
     */
    private ConditionOperandCompiler() {
    }

    /**
     * 判断条件是否适用结构化编译，缺少左值的数组判断也需进入校验。
     *
     * @param leaf 条件叶节点
     * @return 存在左操作数或结构化集合时为 true
     */
    static boolean supports(JSONObject leaf) {
        return leaf != null && (leaf.getJSONObject("leftOperand") != null || typedCollection(leaf) != null);
    }

    /**
     * 在无变量上下文时检查结构化条件是否可用。
     *
     * @param leaf 不依赖受管引用解析的条件
     * @return 条件有实际判断内容时为 true
     */
    static boolean hasUsableCondition(JSONObject leaf) {
        return hasUsableCondition(leaf, null);
    }

    /**
     * 检查叶节点是否为有效判断，单目运算无需右值，来源状态要求稳定引用。
     *
     * @param leaf 结构化条件叶节点
     * @param context 按引用类型和 ID 解析脚本名的编译上下文
     * @return 可以生成有约束力的条件时为 true
     */
    static boolean hasUsableCondition(JSONObject leaf, VarContext context) {
        if (!supports(leaf)) return false;
        String operator = leaf.getString("operator");
        JSONObject collection = typedCollection(leaf);
        if (collection != null) validateCollection(collection);
        if (ConditionExpressionBuilder.isRangeOperator(operator)) validateRange(leaf);
        if (SourceStatusOperators.supports(operator)) {
            return SourceStatusExpressionBuilder.hasStableReference(leaf.getJSONObject("leftOperand"));
        }
        JSONObject leftOperand = leaf.getJSONObject("leftOperand");
        String left = leftOperand == null && collection != null ? "" : OperandCompiler.compile(leftOperand, context);
        requireRangeLeft(operator, left);
        requireCollectionLeft(collection, left);
        if (empty(left) || "*".equals(operator)) return false;
        if (isNoValueOperator(operator)) return true;
        return !empty(OperandCompiler.compile(leaf.getJSONObject("rightOperand"), context));
    }

    /**
     * 按来源状态、集合、名单、单目或常规比较生成表达式。需要必填校验的入口先检查条件完整性。
     *
     * @param leaf 包含左右操作数和运算符的条件
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 布尔脚本，通配条件生成 true
     */
    static String compile(JSONObject leaf, VarContext varContext) {
        JSONObject leftOperand = leaf.getJSONObject("leftOperand");
        String operator = leaf.getString("operator");
        JSONObject collection = typedCollection(leaf);
        if (collection != null) validateCollection(collection);
        if (ConditionExpressionBuilder.isRangeOperator(operator)) validateRange(leaf);
        if (SourceStatusOperators.supports(operator)) {
            return SourceStatusExpressionBuilder.build(leftOperand, operator);
        }
        String left = leftOperand == null && collection != null ? "" : OperandCompiler.compile(leftOperand, varContext);
        requireRangeLeft(operator, left);
        requireCollectionLeft(collection, left);
        if (empty(left) || "*".equals(operator)) return "true";
        if (collection != null) {
            String predicate = left + " in " + OperandCompiler.compile(collection, varContext);
            return "not_in".equals(operator) ? "(!isBlank(" + left + ") && !(" + predicate + "))" : predicate;
        }
        if (isNoValueOperator(operator)) {
            return ConditionExpressionBuilder.build(left,
                    leftOperand == null ? null : leftOperand.getString("valueType"),
                    operator, null, false);
        }
        JSONObject rightOperand = leaf.getJSONObject("rightOperand");
        if (("in_list".equals(operator) || "not_in_list".equals(operator))
                && rightOperand != null && "LIST_QUERY".equals(rightOperand.getString("kind"))) {
            String expression = OperandCompiler.compileListQuery(rightOperand, left);
            return "not_in_list".equals(operator)
                    ? "(!isBlank(" + left + ") && !(" + expression + "))" : expression;
        }
        boolean literal = rightOperand != null && "LITERAL".equals(rightOperand.getString("kind"));
        String right = literal ? rightOperand.getString("value") : OperandCompiler.compile(rightOperand, varContext);
        return ConditionExpressionBuilder.build(left,
                leftOperand == null ? null : leftOperand.getString("valueType"),
                operator, right, !literal);
    }

    /**
     * 进入区间编译前按左值类型验证右侧两个常量端点。
     *
     * @param leaf 区间比较叶节点
     * @throws IllegalArgumentException 未指定比较字段或边界非法
     */
    private static void validateRange(JSONObject leaf) {
        JSONObject left = leaf.getJSONObject("leftOperand");
        JSONObject right = leaf.getJSONObject("rightOperand");
        if (left == null) throw new IllegalArgumentException("区间条件必须选择比较字段");
        ConditionExpressionBuilder.rangeBounds(left.getString("valueType"), right == null ? null : right.getString("value"),
                right != null && !"LITERAL".equals(right.getString("kind")));
    }

    /**
     * 防止区间条件因左值编译为空而成为默认命中。
     *
     * @param operator 条件运算符
     * @param left 已编译的左值
     * @throws IllegalArgumentException 区间条件没有可用左值
     */
    private static void requireRangeLeft(String operator, String left) {
        if (ConditionExpressionBuilder.isRangeOperator(operator) && empty(left)) {
            throw new IllegalArgumentException("区间条件必须选择比较字段");
        }
    }

    /**
     * 取出逐项提供操作数的集合右值。
     *
     * @param leaf 待检查的条件
     * @return 数组操作数，其他条件返回 null
     */
    static JSONObject typedCollection(JSONObject leaf) {
        String operator = leaf.getString("operator");
        JSONObject right = leaf.getJSONObject("rightOperand");
        return isTypedCollection(operator, right) ? right : null;
    }

    /**
     * 区分结构化成员判断和旧版逗号分隔的输入。
     *
     * @param operator 条件运算符
     * @param right 右侧操作数
     * @return 使用 in 或 not_in 且右侧为 ARRAY 时为 true
     */
    static boolean isTypedCollection(String operator, JSONObject right) {
        return ("in".equals(operator) || "not_in".equals(operator)) && right != null && "ARRAY".equals(right.getString("kind"));
    }

    /**
     * 校验集合非空及各项内容，数字常量与显式转数字的文本均须可解析。
     *
     * @param collection 包含 items 的数组操作数
     * @throws IllegalArgumentException 集合为空、项目缺失或数字无效
     */
    static void validateCollection(JSONObject collection) {
        JSONArray items = collection.getJSONArray("items");
        if (items == null || items.isEmpty()) throw new IllegalArgumentException("集合至少需要填写一项");
        for (int index = 0; index < items.size(); index++) {
            JSONObject item = items.getJSONObject(index);
            if (item == null) throw new IllegalArgumentException("集合第 " + (index + 1) + " 项内容不能为空");
            JSONObject source = item.getJSONObject("operand");
            String literalType = item.getString("valueType");
            if ("LITERAL".equals(item.getString("kind")) && literalType != null
                    && OperandCompiler.isNumberType(literalType.trim().toUpperCase(java.util.Locale.ROOT))) {
                requireCollectionNumber(item.getString("value"), index);
            }
            // 新逐项数字使用现有 CAST(String -> NUMBER)，在QL解析前保留十进制精度。
            if ("CAST".equals(item.getString("kind")) && "NUMBER".equals(item.getString("targetType"))
                    && source != null && "LITERAL".equals(source.getString("kind")) && "STRING".equals(source.getString("valueType"))) {
                requireCollectionNumber(source.getString("value"), index);
            }
        }
    }

    /**
     * 编译前按十进制验证集合数字，提示位置从一开始计数。
     *
     * @param value 数字文本
     * @param index 从零开始的集合下标
     * @throws IllegalArgumentException 无法解析为 BigDecimal
     */
    private static void requireCollectionNumber(String value, int index) {
        try { new BigDecimal(value == null ? "" : value.trim()); }
        catch (NumberFormatException error) { throw new IllegalArgumentException("集合第 " + (index + 1) + " 项必须填写有效数字"); }
    }

    /**
     * 防止逐项配置的集合判断因缺失比较字段而默认命中。
     *
     * @param collection 识别出的数组操作数，其他条件为 null
     * @param left 已编译的左值
     * @throws IllegalArgumentException 指定了集合但缺少比较字段
     */
    private static void requireCollectionLeft(JSONObject collection, String left) {
        if (collection != null && empty(left)) throw new IllegalArgumentException("集合判断必须选择比较字段");
    }

    /**
     * 判断条件完整性检查中能否省略右侧值。
     *
     * @param operator 条件运算符
     * @return 属于空值、布尔或来源状态判断时为 true
     */
    static boolean isNoValueOperator(String operator) {
        return "is_null".equals(operator) || "not_null".equals(operator)
                || "is_empty".equals(operator) || "not_empty".equals(operator)
                || "is_true".equals(operator) || "is_false".equals(operator)
                || SourceStatusOperators.supports(operator);
    }

    /**
     * 识别缺省的条件操作数。
     *
     * @param value 操作数编译结果
     * @return 为 null 或仅含空白时为 true
     */
    private static boolean empty(String value) {
        return value == null || value.trim().isEmpty();
    }
}
