package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.util.LinkedHashSet;

/**
 * 交叉表编译器：将行列条件交叉矩阵编译为 QLExpress 脚本。
 * 支持左侧条件列 + 顶部条件行，交叉单元格为命中动作。
 * 通过 {@link VarContext} 将 varCode 解析为正确的 scriptName。
 *
 * <p>VarContext 通过参数传递，不使用 ThreadLocal。
 */
public class CrossTableCompiler implements RuleCompiler {

    /**
     * 编译无需解析受管引用的交叉表。
     *
     * @param modelJson 交叉表模型 JSON
     * @return 生成的脚本或失败原因
     */
    @Override
    public CompileResult compile(String modelJson) {
        return compile(modelJson, null);
    }

    /**
     * 根据模型结构选择二维矩阵或行列定义编译流程。
     *
     * @param modelJson 交叉表模型 JSON
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 带输出映射的脚本或失败原因
     */
    @Override
    public CompileResult compile(String modelJson, VarContext varContext) {
        return doCompile(modelJson, varContext);
    }

    /**
     * 识别简单双轴矩阵，否则逐项合并行列条件、生成赋值，并在没有单元格命中时执行默认动作。
     *
     * @param modelJson 含单元格或默认动作的模型 JSON
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 编译结果，异常转换为交叉表诊断
     */
    private CompileResult doCompile(String modelJson, VarContext varContext) {
        try {
            JSONObject model = JSON.parseObject(modelJson);
            if (model.getJSONObject("rowVar") != null && model.getJSONObject("colVar") != null) {
                return compileSimpleMatrix(model, varContext);
            }
            JSONArray rowDefs = model.getJSONArray("rowDefs");
            JSONArray colDefs = model.getJSONArray("colDefs");
            JSONArray cells = model.getJSONArray("cells");
            JSONObject defaultAction = model.getJSONObject("defaultAction");

            if ((cells == null || cells.isEmpty()) && defaultAction == null) {
                return CompileResult.fail("交叉表模型缺少必要字段: cells 或 defaultAction");
            }

            LinkedHashSet<String> outputVarCodes = new LinkedHashSet<>();

            StringBuilder script = new StringBuilder();
            script.append("// 交叉表编译脚本\n");

            // 初始化输出变量（默认 null）
            if (!outputVarCodes.isEmpty()) {
                RuleScriptResultCollector.prependOutputNullInits(script, outputVarCodes);
            }

            // 行列维度定义
            if (rowDefs != null) {
                for (int i = 0; i < rowDefs.size(); i++) {
                    JSONObject rd = rowDefs.getJSONObject(i);
                    Long varId = rd.containsKey("_varId") ? rd.getLong("_varId") : null;
                    String refType = rd.getString("_refType");
                    String varCode = rd.getString("varCode");
                    String varType = rd.getString("varType");
                    if (varType == null) varType = "STRING";

                    script.append("// 行条件: ").append(varCode).append("\n");
                    // 输出变量初始化（交叉表命中时赋值），通过 VarContext 解析为正确的 scriptName
                    String outVar = rd.getString("resultVar");
                    if (outVar != null && !outVar.isEmpty()) {
                        String resolved = resolveVar(varId, refType, outVar, varContext);
                        outputVarCodes.add(resolved);
                        script.append(resolved).append(" = null;\n");
                    }

                    JSONArray conditions = rd.getJSONArray("conditions");
                    if (conditions != null && !conditions.isEmpty()) {
                        script.append(compileRowCondition(varId, refType, varCode, varType, conditions, varContext));
                    }
                }
            }

            if (colDefs != null) {
                for (int i = 0; i < colDefs.size(); i++) {
                    JSONObject cd = colDefs.getJSONObject(i);
                    Long varId = cd.containsKey("_varId") ? cd.getLong("_varId") : null;
                    String refType = cd.getString("_refType");
                    String varCode = cd.getString("varCode");
                    String varType = cd.getString("varType");
                    if (varType == null) varType = "STRING";

                    script.append("// 列条件: ").append(varCode).append("\n");
                    JSONArray conditions = cd.getJSONArray("conditions");
                    if (conditions != null && !conditions.isEmpty()) {
                        script.append(compileRowCondition(varId, refType, varCode, varType, conditions, varContext));
                    }
                }
            }

            if (defaultAction != null) {
                script.append("_crossTableMatched = false;\n");
            }

            // 交叉单元格
            if (cells != null && !cells.isEmpty()) {
                for (int i = 0; i < cells.size(); i++) {
                    JSONObject cell = cells.getJSONObject(i);
                    int row = cell.getIntValue("row");
                    int col = cell.getIntValue("col");
                    JSONObject action = cell.getJSONObject("action");

                    script.append("// [").append(row).append(", ").append(col).append("]\n");
                    script.append("if (");
                    boolean hasRow = row < (rowDefs != null ? rowDefs.size() : 0);
                    boolean hasCol = col < (colDefs != null ? colDefs.size() : 0);

                    if (hasRow) {
                        JSONObject rd = rowDefs.getJSONObject(row);
                        script.append(compileCellVarPredicate(rd, true, varContext));
                    }
                    if (hasRow && hasCol) {
                        script.append(" && ");
                    }
                    if (hasCol) {
                        JSONObject cd = colDefs.getJSONObject(col);
                        script.append(compileCellVarPredicate(cd, false, varContext));
                    }
                    if (!hasRow && !hasCol) {
                        script.append("true");
                    }
                    script.append(") {\n");
                    script.append("    _crossTableMatched = true;\n");
                    if (action != null) {
                        script.append("    ");
                        String varCode = action.getString("varCode");
                        String value = action.getString("value");
                        if (varCode != null && value != null) {
                            String varType = action.getString("varType");
                            if (varType == null) varType = "STRING";
                            Long varId = action.containsKey("_varId") ? action.getLong("_varId") : null;
                            String refType = action.getString("_refType");
                            String resolved = resolveVar(varId, refType, varCode, varContext);
                            if ("STRING".equals(varType) || "ENUM".equals(varType)) {
                                script.append(resolved).append(" = \"")
                                      .append(value.replace("\\", "\\\\").replace("\"", "\\\"")).append("\";\n");
                            } else {
                                script.append(resolved).append(" = ").append(value).append(";\n");
                            }
                            outputVarCodes.add(resolved);
                        }
                    }
                    script.append("}\n");
                }
            }

            // 默认动作
            if (defaultAction != null) {
                script.append("// 默认动作\n");
                String varCode = defaultAction.getString("varCode");
                String value = defaultAction.getString("value");
                if (varCode != null && value != null) {
                    script.append("if (!_crossTableMatched) {\n");
                    String varType = defaultAction.getString("varType");
                    if (varType == null) varType = "STRING";
                    Long varId = defaultAction.containsKey("_varId") ? defaultAction.getLong("_varId") : null;
                    String refType = defaultAction.getString("_refType");
                    String resolved = resolveVar(varId, refType, varCode, varContext);
                    if ("STRING".equals(varType) || "ENUM".equals(varType)) {
                        script.append("    ").append(resolved).append(" = \"")
                              .append(value.replace("\\", "\\\\").replace("\"", "\\\"")).append("\";\n");
                    } else {
                        script.append("    ").append(resolved).append(" = ").append(value).append(";\n");
                    }
                    script.append("}\n");
                    outputVarCodes.add(resolved);
                }
            }

            if (!outputVarCodes.isEmpty()) {
                RuleScriptResultCollector.prependOutputNullInits(script, outputVarCodes);
                RuleScriptResultCollector.appendResultMapReturn(script, outputVarCodes);
            }

            return CompileResult.ok(script.toString(), "QLEXPRESS");
        } catch (Exception e) {
            return CompileResult.fail("交叉表编译失败: " + e.getMessage());
        }
    }

    /**
     * 用行列标题同时相等的判断生成互斥分支，跳过没有操作数和值的空单元格。
     *
     * @param model 含行列变量、标题和结果字段的矩阵
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 返回结果字段映射的脚本或缺项提示
     */
    private CompileResult compileSimpleMatrix(JSONObject model, VarContext varContext) {
        JSONObject rowVar = model.getJSONObject("rowVar");
        JSONObject colVar = model.getJSONObject("colVar");
        JSONObject resultVar = model.getJSONObject("resultVar");
        JSONArray rowHeaders = model.getJSONArray("rowHeaders");
        JSONArray colHeaders = model.getJSONArray("colHeaders");
        JSONArray cells = model.getJSONArray("cells");
        JSONArray rowHeaderOperands = model.getJSONArray("rowHeaderOperands");
        JSONArray colHeaderOperands = model.getJSONArray("colHeaderOperands");
        JSONArray cellOperands = model.getJSONArray("cellOperands");
        if (rowVar == null || colVar == null || resultVar == null
                || rowHeaders == null || colHeaders == null || cells == null) {
            return CompileResult.fail("交叉表模型缺少必要字段: rowVar/colVar/resultVar/rowHeaders/colHeaders/cells");
        }

        String rowScript = rowVar.getJSONObject("operand") != null
                ? OperandCompiler.compile(rowVar.getJSONObject("operand"), varContext)
                : resolveVar(
                rowVar.containsKey("_varId") ? rowVar.getLong("_varId") : null,
                rowVar.getString("_refType"),
                rowVar.getString("varCode"),
                varContext);
        String colScript = colVar.getJSONObject("operand") != null
                ? OperandCompiler.compile(colVar.getJSONObject("operand"), varContext)
                : resolveVar(
                colVar.containsKey("_varId") ? colVar.getLong("_varId") : null,
                colVar.getString("_refType"),
                colVar.getString("varCode"),
                varContext);
        String resultScript = resultVar.getJSONObject("operand") != null
                ? OperandCompiler.compile(resultVar.getJSONObject("operand"), varContext)
                : resolveVar(
                resultVar.containsKey("_varId") ? resultVar.getLong("_varId") : null,
                resultVar.getString("_refType"),
                resultVar.getString("varCode"),
                varContext);

        StringBuilder script = new StringBuilder();
        boolean first = true;
        for (int r = 0; r < rowHeaders.size(); r++) {
            JSONArray rowCells = cells.getJSONArray(r);
            JSONArray rowOperandCells = cellOperands != null && r < cellOperands.size() ? cellOperands.getJSONArray(r) : null;
            if (rowCells == null) {
                continue;
            }
            for (int c = 0; c < colHeaders.size(); c++) {
                String cellValue = c < rowCells.size() ? rowCells.getString(c) : null;
                JSONObject cellOperand = rowOperandCells != null && c < rowOperandCells.size() ? rowOperandCells.getJSONObject(c) : null;
                if (cellOperand == null && (cellValue == null || cellValue.trim().isEmpty())) {
                    continue;
                }
                script.append(first ? "if (" : " else if (");
                first = false;
                script.append(rowScript).append(" == ");
                JSONObject rowOperand = rowHeaderOperands != null && r < rowHeaderOperands.size() ? rowHeaderOperands.getJSONObject(r) : null;
                appendOperandOrValue(script, rowOperand, rowHeaders.getString(r), rowVar.getString("varType"), varContext);
                script.append(" && ").append(colScript).append(" == ");
                JSONObject colOperand = colHeaderOperands != null && c < colHeaderOperands.size() ? colHeaderOperands.getJSONObject(c) : null;
                appendOperandOrValue(script, colOperand, colHeaders.getString(c), colVar.getString("varType"), varContext);
                script.append(") {\n    ").append(resultScript).append(" = ");
                appendOperandOrValue(script, cellOperand, cellValue, resultVar.getString("varType"), varContext);
                script.append(";\n}");
            }
        }
        if (!first) {
            script.append("\n");
        }
        LinkedHashSet<String> outVars = new LinkedHashSet<>();
        outVars.add(resultScript);
        RuleScriptResultCollector.prependOutputNullInits(script, outVars);
        RuleScriptResultCollector.appendResultMapReturn(script, outVars);
        return CompileResult.ok(script.toString(), "QLEXPRESS");
    }

    /**
     * 生成矩阵标题或单元格表达式，优先使用结构化操作数。
     *
     * @param script 接收生成代码的脚本缓冲区
     * @param operand 标题或单元格操作数
     * @param value 旧版文本
     * @param valueType 旧版值的声明类型
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     */
    private void appendOperandOrValue(StringBuilder script, JSONObject operand, String value,
                                      String valueType, VarContext varContext) {
        if (operand != null) script.append(OperandCompiler.compile(operand, varContext));
        else appendValue(script, value, valueType);
    }

    /**
     * 将行或列的条件段按逻辑与串成说明，方便检查生成脚本。
     *
     * @param varId 维度字段主键
     * @param refType 字段引用类型
     * @param varCode 维度编码
     * @param varType 维度值类型
     * @param conditions 按顺序相与的比较项
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 写入生成脚本的说明性注释，实际判断由单元格谓词生成
     */
    private static String compileRowCondition(Long varId, String refType, String varCode, String varType, JSONArray conditions, VarContext varContext) {
        if (conditions == null || conditions.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("//   ").append(varCode).append(" 条件段: ");
        for (int i = 0; i < conditions.size(); i++) {
            if (i > 0) sb.append(" && ");
            JSONObject c = conditions.getJSONObject(i);
            String op = c.getString("operator");
            String val = c.getString("value");
            if (op == null) op = "==";
            sb.append(resolveVar(varId, refType, varCode, varContext)).append(" ").append(op).append(" ");
            if ("STRING".equals(varType) || "ENUM".equals(varType)) {
                sb.append("\"").append(val.replace("\"", "\\\"")).append("\"");
            } else {
                sb.append(val);
            }
        }
        sb.append("\n");
        return sb.toString();
    }

    /**
     * 编译单元格内的变量条件（从 row/col 定义中提取单条件，或从 conditionRoot 中解析）。
     *
     * @param def 行或列定义
     * @param isRow 是否来自行定义，当前两者共用编译逻辑
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 该维度的判断表达式，未配置时为 true
     */
    private static String compileCellVarPredicate(JSONObject def, boolean isRow, VarContext varContext) {
        if (def == null) return "true";

        Long varId = def.containsKey("_varId") ? def.getLong("_varId") : null;
        String refType = def.getString("_refType");
        String varCode = def.getString("varCode");
        String varType = def.getString("varType");
        if (varType == null) varType = "STRING";

        // 优先用 conditionRoot（结构化条件树）
        JSONObject root = def.getJSONObject("conditionRoot");
        if (root != null && !root.isEmpty() && "group".equals(root.getString("type"))) {
            return compileConditionNode(root, varContext);
        }

        // 回退到 conditions 数组
        JSONArray conditions = def.getJSONArray("conditions");
        if (conditions == null || conditions.isEmpty()) {
            return "true";
        }

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < conditions.size(); i++) {
            if (i > 0) sb.append(" && ");
            JSONObject c = conditions.getJSONObject(i);
            String op = c.getString("operator");
            String val = c.getString("value");
            if (op == null) op = "==";
            if (val == null) {
                sb.append("false");
                continue;
            }
            String scriptName = resolveVar(varId, refType, varCode, varContext);
            sb.append(scriptName).append(" ").append(op).append(" ");
            if ("STRING".equals(varType) || "ENUM".equals(varType)) {
                sb.append("\"").append(val.replace("\\", "\\\\").replace("\"", "\\\"")).append("\"");
            } else {
                sb.append(val);
            }
        }
        return sb.toString();
    }

    /**
     * 递归拼接嵌套条件组并保留括号，缺少组关系时按逻辑与处理。
     *
     * @param node 条件组或叶节点
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 布尔表达式，空节点为 true
     */
    private static String compileConditionNode(JSONObject node, VarContext varContext) {
        if (node == null || node.isEmpty()) return "true";
        String type = node.getString("type");
        if ("group".equals(type)) {
            String op = node.getString("op");
            if (op == null) op = "AND";
            JSONArray children = node.getJSONArray("children");
            if (children == null || children.isEmpty()) return "true";
            StringBuilder sb = new StringBuilder("(");
            for (int i = 0; i < children.size(); i++) {
                if (i > 0) sb.append("AND".equals(op) ? " && " : " || ");
                sb.append(compileConditionNode(children.getJSONObject(i), varContext));
            }
            sb.append(")");
            return sb.toString();
        }
        if ("leaf".equals(type)) {
            return compileLeaf(node, varContext);
        }
        return "true";
    }

    /**
     * 优先使用统一条件操作数，兼容旧字段、范围校验及通配分支。
     *
     * @param leaf 交叉表条件叶节点
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 判断脚本，通配时为 true
     */
    private static String compileLeaf(JSONObject leaf, VarContext varContext) {
        if (ConditionOperandCompiler.supports(leaf)) return ConditionOperandCompiler.compile(leaf, varContext);
        Long varId = leaf.containsKey("_varId") ? leaf.getLong("_varId") : null;
        String refType = leaf.getString("_refType");
        String varCode = leaf.getString("varCode");
        if (ConditionExpressionBuilder.isRangeOperator(leaf.getString("operator"))) {
            return ConditionExpressionBuilder.build(resolveVar(varId, refType, varCode, varContext), leaf.getString("varType"),
                    leaf.getString("operator"), leaf.getString("value"), "VAR".equalsIgnoreCase(leaf.getString("valueKind")));
        }
        if (varCode == null || varCode.trim().isEmpty()) return "true";
        String op = leaf.getString("operator");
        if (op == null) op = "==";
        if ("*".equals(op)) return "true";
        String value = leaf.getString("value");
        if (value == null) return "false";
        String varType = leaf.getString("varType");
        if (varType == null) varType = "STRING";
        String scriptName = resolveVar(varId, refType, varCode, varContext);
        String rhs;
        if ("STRING".equals(varType) || "ENUM".equals(varType) || "DATE".equals(varType)) {
            rhs = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        } else {
            rhs = value;
        }
        return scriptName + " " + op + " " + rhs;
    }

    /**
     * 通过 VarContext 解析脚本变量名。
     *
     * @param varId 变量主键
     * @param varCode 原始变量编码
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 对应脚本名
     */
    private static String resolveVar(Long varId, String varCode, VarContext varContext) {
        return resolveVar(varId, null, varCode, varContext);
    }

    /**
     * 按引用身份解析矩阵字段，受管引用缺少上下文时拒绝编译。
     *
     * @param varId 字段或资源主键
     * @param refType 引用类型
     * @param varCode 原始编码或局部标识符
     * @param varContext 本次编译的变量上下文
     * @return 解析后的脚本名或局部标识符
     */
    private static String resolveVar(Long varId, String refType, String varCode, VarContext varContext) {
        boolean managedReference = varId != null || (refType != null && !refType.trim().isEmpty());
        if (managedReference && varContext == null) {
            throw new IllegalArgumentException("受管字段引用缺少变量上下文");
        }
        if (varContext != null) return varContext.resolveVar(varId, refType, varCode);
        return varCode != null ? varCode : "";
    }

    /**
     * 按字段声明输出旧版矩阵值，文本与日期加引号，布尔值按真假转换。
     *
     * @param sb 接收生成代码的脚本缓冲区
     * @param value 原始值
     * @param type 字段声明类型
     */
    private static void appendValue(StringBuilder sb, String value, String type) {
        if ("STRING".equals(type) || "ENUM".equals(type) || "DATE".equals(type) || type == null || type.trim().isEmpty()) {
            sb.append("\"").append((value == null ? "" : value).replace("\\", "\\\\").replace("\"", "\\\"")).append("\"");
        } else if ("BOOLEAN".equals(type)) {
            sb.append(Boolean.parseBoolean(value) ? "true" : "false");
        } else {
            sb.append(value);
        }
    }
}
