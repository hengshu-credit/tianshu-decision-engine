package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 复杂交叉表编译器：支持多维行/列交叉 + 区间匹配。
 * 将多维分段的笛卡尔积生成 if/else if 链，每条为所有维度条件的 AND 组合。
 * 通过 {@link VarContext} 将 varCode 解析为正确的 scriptName。
 *
 * <p>VarContext 通过参数传递，不使用 ThreadLocal。
 */
public class AdvancedCrossTableCompiler implements RuleCompiler {

    /**
     * 编译不依赖受管字段解析的复杂交叉表。
     *
     * @param modelJson 行列维度、结果变量及单元格 JSON
     * @return 生成的脚本或失败原因
     */
    @Override
    public CompileResult compile(String modelJson) {
        return compile(modelJson, null);
    }

    /**
     * 将行列各维度的分段组合编译为首次命中即赋值的条件链。
     *
     * @param modelJson 复杂交叉表 JSON
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 含结果映射的脚本或失败原因
     */
    @Override
    public CompileResult compile(String modelJson, VarContext varContext) {
        return doCompile(modelJson, varContext);
    }

    /**
     * 校验行列区间，展开维度组合并跳过未配置单元格。生成的脚本在未命中时返回空值字段。
     *
     * @param modelJson 复杂交叉表 JSON
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 包含 QLExpress 脚本或编译诊断的结果
     */
    private CompileResult doCompile(String modelJson, VarContext varContext) {
        try {
            JSONObject model = JSON.parseObject(modelJson);
            JSONArray rowDims = model.getJSONArray("rowDimensions");
            JSONArray colDims = model.getJSONArray("colDimensions");
            JSONObject resultVar = model.getJSONObject("resultVar");
            JSONArray cells = model.getJSONArray("cells");

            if (resultVar == null) {
                return CompileResult.fail("复杂交叉表缺少结果变量定义");
            }
            Long resVarId = resultVar.containsKey("_varId") ? resultVar.getLong("_varId") : null;
            String resRefType = resultVar.getString("_refType");
            String resCode = resultVar.getString("varCode");
            String resType = resultVar.getString("varType");
            JSONObject resultOperand = resultVar.getJSONObject("operand");
            String resolvedResCode = resultOperand != null
                    ? OperandCompiler.compile(resultOperand, varContext)
                    : resolveVar(resVarId, resRefType, resCode, varContext);

            if (rowDims == null || rowDims.isEmpty()) {
                return CompileResult.fail("复杂交叉表缺少行维度定义");
            }
            if (colDims == null || colDims.isEmpty()) {
                return CompileResult.fail("复杂交叉表缺少列维度定义");
            }
            if (cells == null) {
                return CompileResult.fail("复杂交叉表缺少单元格数据");
            }
            IntervalValidator.validateDimensionRanges(rowDims);
            IntervalValidator.validateDimensionRanges(colDims);

            List<List<SegmentInfo>> rowProduct = cartesianProduct(rowDims);
            List<List<SegmentInfo>> colProduct = cartesianProduct(colDims);

            StringBuilder script = new StringBuilder();
            boolean first = true;

            for (int ri = 0; ri < rowProduct.size(); ri++) {
                List<SegmentInfo> rowSegs = rowProduct.get(ri);
                JSONArray rowCells = cells.getJSONArray(ri);
                if (rowCells == null) continue;

                for (int ci = 0; ci < colProduct.size(); ci++) {
                    List<SegmentInfo> colSegs = colProduct.get(ci);
                    Object cellValue = getCellValue(rowCells, ci);
                    if (isUnconfiguredCell(cellValue)) continue;

                    script.append(first ? "if (" : " else if (");
                    first = false;

                    boolean firstCond = true;
                    for (SegmentInfo seg : rowSegs) {
                        if (!firstCond) script.append(" && ");
                        firstCond = false;
                        appendCondition(script, seg, varContext);
                    }
                    for (SegmentInfo seg : colSegs) {
                        if (!firstCond) script.append(" && ");
                        firstCond = false;
                        appendCondition(script, seg, varContext);
                    }

                    script.append(") {\n    ").append(resolvedResCode).append(" = ");
                    if (cellValue instanceof JSONObject) {
                        appendTypedOperand(script, (JSONObject) cellValue, resType, varContext);
                    } else {
                        appendValue(script, String.valueOf(cellValue), resType);
                    }
                    script.append("\n}");
                }
            }
            if (!first) {
                script.append("\n");
            }
            LinkedHashSet<String> outVars = new LinkedHashSet<>();
            outVars.add(resolvedResCode);
            RuleScriptResultCollector.prependOutputNullInits(script, outVars);
            RuleScriptResultCollector.appendResultMapReturn(script, outVars);

            return CompileResult.ok(script.toString(), "QLEXPRESS");
        } catch (Exception e) {
            return CompileResult.fail("复杂交叉表编译失败: " + e.getMessage());
        }
    }

    /**
     * 计算所有维度分段的笛卡尔积
     *
     * @param dimensions 同一轴上按设计顺序排列的维度及分段
     * @return 每项从各维度各取一个分段的有序组合
     * @throws IllegalArgumentException 分段的区间或集合条件无效
     */
    private List<List<SegmentInfo>> cartesianProduct(JSONArray dimensions) {
        List<List<SegmentInfo>> result = new ArrayList<>();
        result.add(new ArrayList<>());

        for (int d = 0; d < dimensions.size(); d++) {
            JSONObject dim = dimensions.getJSONObject(d);
            String varCode = dim.getString("varCode");
            String varType = dim.getString("varType");
            Long varId = dim.containsKey("_varId") ? dim.getLong("_varId") : null;
            String refType = dim.getString("_refType");
            JSONObject dimensionOperand = dim.getJSONObject("operand");
            JSONArray segments = dim.getJSONArray("segments");

            // 空单元格不生成分支，但不能因此把显式未完成的区间当作编译成功。
            for (int s = 0; s < segments.size(); s++) {
                JSONObject segment = segments.getJSONObject(s);
                JSONObject valueOperand = segment.getJSONObject("valueOperand");
                if (ConditionOperandCompiler.isTypedCollection(segment.getString("operator"), valueOperand)) {
                    ConditionOperandCompiler.validateCollection(valueOperand);
                    continue;
                }
                if (!ConditionExpressionBuilder.isRangeOperator(segment.getString("operator"))) continue;
                String rangeType = dimensionOperand != null && dimensionOperand.getString("valueType") != null
                        ? dimensionOperand.getString("valueType") : varType;
                ConditionExpressionBuilder.rangeBounds(rangeType,
                        valueOperand == null ? segment.getString("value") : valueOperand.getString("value"),
                        valueOperand != null && !"LITERAL".equals(valueOperand.getString("kind")));
            }

            List<List<SegmentInfo>> newResult = new ArrayList<>();
            for (List<SegmentInfo> existing : result) {
                for (int s = 0; s < segments.size(); s++) {
                    JSONObject seg = segments.getJSONObject(s);
                    List<SegmentInfo> newList = new ArrayList<>(existing);
                    newList.add(new SegmentInfo(varCode, varType, varId, refType, dimensionOperand,
                            seg.getString("operator"),
                            seg.getString("value"),
                            seg.getString("min"),
                            seg.getString("max"),
                            normalizeRangeBoundary(seg.getString("rangeBoundary")),
                            seg.getJSONObject("valueOperand"),
                            seg.getJSONObject("minOperand"),
                            seg.getJSONObject("maxOperand")));
                    newResult.add(newList);
                }
            }
            result = newResult;
        }
        return result;
    }

    /**
     * 判断生成分支时能否跳过空单元格，保留显式的零和布尔值。
     *
     * @param cell 旧版原值或结构化结果操作数
     * @return 单元格尚未配置时为 true
     */
    public static boolean isUnconfiguredCell(Object cell) {
        if (cell instanceof Map<?, ?> operand && "LITERAL".equals(operand.get("kind"))) {
            Object value = operand.get("value");
            return value == null || "".equals(value);
        }
        return cell == null || cell instanceof String text && text.isBlank();
    }

    /**
     * 从多层嵌套的 cells 数组中取值
     *
     * @param rowCells 当前行的单元格数组
     * @param colIndex 从零开始的列下标
     * @return 单元格值或内层数组首项，读取失败时为 null
     */
    private Object getCellValue(JSONArray rowCells, int colIndex) {
        try {
            Object val = rowCells.get(colIndex);
            if (val instanceof JSONArray) {
                return ((JSONArray) val).get(0);
            }
            return val;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 将单个分段条件追加到脚本
     *
     * @param sb 接收生成代码的脚本缓冲区
     * @param seg 维度与分段信息，日期区间按毫秒比较
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     */
    private void appendCondition(StringBuilder sb, SegmentInfo seg, VarContext varContext) {
        String scriptName = seg.dimensionOperand != null
                ? OperandCompiler.compile(seg.dimensionOperand, varContext)
                : resolveVar(seg.varId, seg.refType, seg.varCode, varContext);
        String op = seg.operator;

        if ("range".equals(op)) {
            boolean dateType = isDateType(seg.varType);
            if (dateType) sb.append("dateToMillis(");
            sb.append(scriptName);
            if (dateType) sb.append(")");
            sb.append(seg.rangeBoundary.startsWith("[") ? " >= " : " > ");
            appendRangeValue(sb, seg.minOperand, seg.min, seg.varType, varContext, dateType);
            sb.append(" && ");
            if (dateType) sb.append("dateToMillis(");
            sb.append(scriptName);
            if (dateType) sb.append(")");
            sb.append(seg.rangeBoundary.endsWith("]") ? " <= " : " < ");
            appendRangeValue(sb, seg.maxOperand, seg.max, seg.varType, varContext, dateType);
        } else {
            JSONObject leaf = new JSONObject();
            leaf.put("leftOperand", dimensionOperand(seg));
            leaf.put("operator", op);
            leaf.put("rightOperand", segmentOperand(seg.valueOperand, seg.value, seg.varType));
            sb.append(ConditionOperandCompiler.compile(leaf, varContext));
        }
    }

    /**
     * 复用维度操作数，旧定义则按是否携带资源身份构造引用或路径。
     *
     * @param seg 当前分段的维度信息
     * @return 供条件编译器使用的左操作数
     */
    private JSONObject dimensionOperand(SegmentInfo seg) {
        if (seg.dimensionOperand != null) return seg.dimensionOperand;
        JSONObject operand = new JSONObject();
        operand.put("kind", seg.varId != null || (seg.refType != null && !seg.refType.trim().isEmpty())
                ? "REFERENCE" : "PATH");
        operand.put("code", seg.varCode);
        operand.put("value", seg.varCode);
        operand.put("valueType", seg.varType);
        if (seg.varId != null) operand.put("refId", seg.varId);
        if (seg.refType != null) operand.put("refType", seg.refType);
        return operand;
    }

    /**
     * 将旧版分段值适配为带类型的常量，优先使用已有操作数。
     *
     * @param operand 结构化右操作数
     * @param value 旧版比较值
     * @param valueType 维度字段类型
     * @return 右操作数，无值时为 null
     */
    private JSONObject segmentOperand(JSONObject operand, String value, String valueType) {
        if (operand != null) return operand;
        if (value == null) return null;
        JSONObject literal = new JSONObject();
        literal.put("kind", "LITERAL");
        literal.put("value", value);
        literal.put("valueType", valueType);
        return literal;
    }

    /**
     * 追加区间端点，日期比较时将端点换算为毫秒。
     *
     * @param sb 接收生成代码的脚本缓冲区
     * @param operand 端点操作数
     * @param legacyValue 旧版端点文本
     * @param legacyType 维度字段类型
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @param dateType 是否使用日期比较
     */
    private void appendRangeValue(StringBuilder sb, JSONObject operand, String legacyValue,
                                  String legacyType, VarContext varContext, boolean dateType) {
        if (dateType) sb.append("dateToMillis(");
        appendSegmentValue(sb, operand, legacyValue, legacyType, varContext);
        if (dateType) sb.append(")");
    }

    /**
     * 输出分段值，兼容旧版文本和结构化操作数。
     *
     * @param sb 接收生成代码的脚本缓冲区
     * @param operand 优先使用的结构化值
     * @param legacyValue 旧版值文本
     * @param legacyType 维度字段类型
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     */
    private void appendSegmentValue(StringBuilder sb, JSONObject operand, String legacyValue,
                                    String legacyType, VarContext varContext) {
        if (operand != null) {
            appendTypedOperand(sb, operand, legacyType, varContext);
        } else {
            appendValue(sb, legacyValue, legacyType);
        }
    }

    /**
     * 常量按目标类型编译，其他操作数使用自身的解析逻辑。
     *
     * @param sb 接收生成代码的脚本缓冲区
     * @param operand 分段值或结果单元格
     * @param expectedType 维度或输出字段要求的类型
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     */
    private void appendTypedOperand(StringBuilder sb, JSONObject operand, String expectedType,
                                    VarContext varContext) {
        if ("LITERAL".equals(operand.getString("kind"))) {
            sb.append(OperandCompiler.compileLiteral(operand.get("value"), expectedType));
        } else {
            sb.append(OperandCompiler.compile(operand, varContext));
        }
    }

    /**
     * 解析未单独声明引用类型的交叉表字段。
     *
     * @param varId 变量主键
     * @param varCode 原始编码
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 脚本中的字段名
     */
    private String resolveVar(Long varId, String varCode, VarContext varContext) {
        return resolveVar(varId, null, varCode, varContext);
    }

    /**
     * 解析行列维度或结果字段，缺少上下文时拒绝受管引用。
     *
     * @param varId 字段或资源主键
     * @param refType 引用类型
     * @param varCode 原始编码或局部标识符
     * @param varContext 本次编译的变量上下文
     * @return 解析后的脚本名或局部标识符
     */
    private String resolveVar(Long varId, String refType, String varCode, VarContext varContext) {
        boolean managedReference = varId != null || (refType != null && !refType.trim().isEmpty());
        if (managedReference && varContext == null) {
            throw new IllegalArgumentException("受管字段引用缺少变量上下文");
        }
        if (varContext != null) return varContext.resolveVar(varId, refType, varCode);
        return varCode != null ? varCode : "";
    }

    /**
     * 编译旧版单元格文本，字符串与枚举值使用双引号。
     *
     * @param sb 接收生成代码的脚本缓冲区
     * @param value 原始单元格值
     * @param type 目标字段类型
     */
    private static void appendValue(StringBuilder sb, String value, String type) {
        if ("STRING".equals(type) || "ENUM".equals(type)) {
            sb.append("\"").append(value.replace("\"", "\\\"")).append("\"");
        } else {
            sb.append(value);
        }
    }

    /**
     * 校正区间开闭标记，兼容未指定边界的旧模型。
     *
     * @param rangeBoundary 设计器保存的边界符号
     * @return 合法的边界组合，缺失或无效时默认左闭右开
     */
    private static String normalizeRangeBoundary(String rangeBoundary) {
        if ("[)".equals(rangeBoundary) || "()".equals(rangeBoundary)
                || "[]".equals(rangeBoundary) || "(]".equals(rangeBoundary)) {
            return rangeBoundary;
        }
        return "[)";
    }

    /**
     * 识别区间比较前需要转换到毫秒的时间字段。
     *
     * @param varType 维度类型
     * @return 属于支持的日期或时间类型时为 true
     */
    private static boolean isDateType(String varType) {
        if (varType == null) return false;
        String type = varType.trim().toUpperCase();
        return "DATE".equals(type) || "DATETIME".equals(type) || "TIMESTAMP".equals(type)
                || "LOCALDATE".equals(type) || "LOCALDATETIME".equals(type);
    }

    /** 维度分段信息 */
    private static class SegmentInfo {
        final String varCode;
        final String varType;
        final Long varId;
        final String refType;
        final JSONObject dimensionOperand;
        final String operator;
        final String value;
        final String min;
        final String max;
        final String rangeBoundary;
        final JSONObject valueOperand;
        final JSONObject minOperand;
        final JSONObject maxOperand;

        /**
         * 在展开维度组合时保存分段条件，供随后按单元格生成判断。
         *
         * @param varCode 维度编码
         * @param varType 维度值类型
         * @param varId 维度字段主键
         * @param refType 维度引用类型
         * @param dimensionOperand 结构化维度操作数
         * @param operator 分段比较运算符
         * @param value 旧版比较常量
         * @param min 旧版下界
         * @param max 旧版上界
         * @param rangeBoundary 区间端点开闭约定
         * @param valueOperand 结构化比较值
         * @param minOperand 结构化下界
         * @param maxOperand 结构化上界
         */
        SegmentInfo(String varCode, String varType, Long varId, String refType, JSONObject dimensionOperand,
                    String operator, String value, String min, String max, String rangeBoundary,
                    JSONObject valueOperand, JSONObject minOperand, JSONObject maxOperand) {
            this.varCode = varCode;
            this.varType = varType;
            this.varId = varId;
            this.refType = refType;
            this.dimensionOperand = dimensionOperand;
            this.operator = operator;
            this.value = value;
            this.min = min;
            this.max = max;
            this.rangeBoundary = rangeBoundary;
            this.valueOperand = valueOperand;
            this.minOperand = minOperand;
            this.maxOperand = maxOperand;
        }
    }
}
