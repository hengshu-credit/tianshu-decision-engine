package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.StringJoiner;

/** 两类评分卡共用的可选等级赋值，未配置目标或区间时不产生隐式输出。 */
public final class ScorecardLevelCompiler {
    /**
     * 限制实例化，两类评分卡共用等级判定与赋值逻辑。
     */
    private ScorecardLevelCompiler() { }

    /**
     * 优先读取模型级等级字段，仅当新属性不存在时从第一条旧阈值恢复目标。
     *
     * @param model 完整评分卡模型
     * @return 等级字段定义，未配置或已清空时为 null
     */
    public static JSONObject getTarget(JSONObject model) {
        // 显式清空新字段后不能恢复旧区间中的赋值目标。
        if (model.containsKey("levelVar")) return model.getJSONObject("levelVar");
        JSONArray thresholds = model.getJSONArray("thresholds");
        if (thresholds == null || thresholds.isEmpty()) return null;
        JSONObject first = thresholds.getJSONObject(0);
        if (first == null || blank(first.getString("resultVar"))) return null;
        JSONObject target = new JSONObject();
        target.put("varCode", first.getString("resultVar"));
        target.put("_varId", first.get("_varId"));
        target.put("_refType", first.get("_refType"));
        return target;
    }

    /**
     * 判断评分卡是否同时提供了阈值和等级赋值目标。
     *
     * @param model 完整评分卡模型
     * @return 需要生成等级脚本时为 true
     */
    public static boolean isEnabled(JSONObject model) {
        JSONArray thresholds = model.getJSONArray("thresholds");
        JSONObject target = getTarget(model);
        return thresholds != null && !thresholds.isEmpty() && target != null
                && (target.getJSONObject("operand") != null || target.get("_varId") != null || !blank(target.getString("varCode")));
    }

    /**
     * 按配置顺序追加等级匹配分支，未命中时等级为“未知”。等级字段必须可写且与总分字段分开。
     *
     * @param script 接收生成代码的脚本缓冲区
     * @param model 含等级阈值及可选输出字段的评分卡模型
     * @param scoreVar 已计算总分的脚本字段名
     * @param context 按引用类型和 ID 解析脚本名的编译上下文
     * @return 等级字段脚本名，未启用时为 null
     * @throws IllegalArgumentException 阈值不合法或等级字段不满足写入条件
     */
    public static String append(StringBuilder script, JSONObject model, String scoreVar, VarContext context) {
        if (!isEnabled(model)) return null;
        JSONArray thresholds = model.getJSONArray("thresholds");
        IntervalValidator.validateThresholds(thresholds);
        JSONObject target = getTarget(model);
        JSONObject operand = target.getJSONObject("operand");
        String levelVar;
        if (operand != null) {
            String kind = operand.getString("kind");
            if ((!"REFERENCE".equals(kind) && !"PATH".equals(kind))
                    || "CONSTANT".equalsIgnoreCase(operand.getString("refType"))
                    || "FIXED".equalsIgnoreCase(operand.getString("versionMode"))) {
                throw new IllegalArgumentException("等级赋值字段必须是可写字段或路径");
            }
            levelVar = OperandCompiler.compile(operand, context);
        } else {
            Long id = target.getLong("_varId");
            String type = target.getString("_refType");
            if (context == null && (id != null || !blank(type))) {
                throw new IllegalArgumentException("受管字段引用缺少变量上下文");
            }
            levelVar = context == null ? target.getString("varCode") : context.resolveVar(id, type, target.getString("varCode"));
        }
        if (scoreVar.equals(levelVar)) throw new IllegalArgumentException("评分赋值字段与等级赋值字段不能相同");
        script.append("\n// ---- 等级判定 ----\n").append(levelVar).append(" = \"未知\";\n");
        StringBuilder reserved = new StringBuilder(model.toJSONString());
        if (context != null) reserved.append(context.getReservedScriptExpressions());
        String prefix = "_scoreBound";
        while (reserved.indexOf(prefix) >= 0) prefix += "_";
        for (int i = 0; i < thresholds.size(); i++) {
            JSONObject threshold = thresholds.getJSONObject(i);
            script.append(i == 0 ? "if (" : " else if (")
                    .append(condition(threshold, scoreVar, context, prefix + i, i + 1))
                    .append(") {\n    ").append(levelVar).append(" = ");
            JSONObject value = threshold.getJSONObject("resultOperand");
            script.append(value != null ? OperandCompiler.compile(value, context)
                    : OperandCompiler.compileLiteral(threshold.getString("result"), "STRING"));
            script.append("\n}");
        }
        script.append("\n");
        return levelVar;
    }

    /** 为空和不为空默认检查总分，也可以检查选择的数值内容。旧区间默认左闭右开。 */
    private static String condition(JSONObject row, String score, VarContext context, String temp, int index) {
        String operator = row.getString("operator");
        if ("is_null".equals(operator) || "not_null".equals(operator)) {
            JSONObject operand = row.getJSONObject("nullOperand");
            String subject = operand == null ? score : numericExpression(operand, context, index);
            return "(" + subject + ")" + ("is_null".equals(operator) ? " == null" : " != null");
        }
        String boundary = row.getString("rangeBoundary");
        if (boundary == null) boundary = "[)";
        StringJoiner parts = new StringJoiner(" && ");
        parts.add(score + " != null");
        for (String side : new String[]{"min", "max"}) {
            if (row.getBooleanValue(side + "Infinite")) continue;
            boolean lower = "min".equals(side);
            String comparison = lower ? (boundary.startsWith("[") ? " >= " : " > ")
                    : (boundary.endsWith("]") ? " <= " : " < ");
            JSONObject operand = row.getJSONObject(side + "Operand");
            String expression = operand == null ? decimalLiteral(row.getString(side))
                    : numericExpression(operand, context, index);
            // 对动态端点只求值一次，短路时不会调用后续档位的表达式。空值不能当作无穷。
            if (operand != null && !"LITERAL".equals(operand.getString("kind"))) {
                String local = temp + "_" + side;
                parts.add("(" + local + " = " + expression + ") != null");
                expression = local;
            }
            parts.add(score + comparison + expression);
        }
        return parts.toString();
    }

    private static String numericExpression(JSONObject operand, VarContext context, int index) {
        String type = operand.getString("CAST".equals(operand.getString("kind")) ? "targetType" : "valueType");
        if (type == null || !OperandCompiler.isNumberType(type.trim().toUpperCase(Locale.ROOT))) {
            throw new IllegalArgumentException("第 " + index + " 个等级条件只能选择数值类型的内容");
        }
        if ("LITERAL".equals(operand.getString("kind"))) return decimalLiteral(operand.getString("value"));
        return OperandCompiler.compile(operand, context);
    }

    /** 在十进制下合并权重，带小数的贡献也按十进制累计，避免边界误分档。 */
    static String weightedLiteral(double left, double right) {
        BigDecimal product = BigDecimal.valueOf(left).multiply(BigDecimal.valueOf(right)).stripTrailingZeros();
        if (!Double.isFinite(product.doubleValue())) throw new IllegalArgumentException("加权分值超出数值范围");
        if (product.scale() <= 0) return product.toPlainString() + ".0";
        return product.toPlainString();
    }

    static String accumulate(String score, String contribution) {
        return contribution.endsWith(".0") ? score + " + " + contribution
                : "numAdd(" + score + ", " + contribution + ")";
    }

    private static String decimalLiteral(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("等级条件缺少数值");
        BigDecimal number = new BigDecimal(value.trim());
        if (!Double.isFinite(number.doubleValue())) throw new IllegalArgumentException("等级条件必须是有限数值");
        return "toNumberValue(" + ActionOperandCompiler.quoteString(number.toString()) + ")";
    }

    /**
     * 检查旧版目标字段是否留空。
     *
     * @param value 字段编码
     * @return 为 null 或仅含空白时为 true
     */
    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }
}
