package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.util.LinkedHashSet;

/**
 * 评分卡编译器：将特征分段打分模型编译为 QLExpress 脚本。
 * 支持初始分数 + 评分项命中加分 + 权重配置 + 等级阈值判定。
 * 通过 {@link VarContext} 将条件中的 varCode 解析为正确的 scriptName。
 *
 * <p>VarContext 通过参数传递，不使用 ThreadLocal。
 */
public class ScorecardCompiler implements RuleCompiler {

    /**
     * 编译无需受管引用解析的简单评分卡。
     *
     * @param modelJson 评分卡模型 JSON
     * @return 评分脚本或编译诊断
     */
    @Override
    public CompileResult compile(String modelJson) {
        return compile(modelJson, null);
    }

    /**
     * 解析评分字段、每项加权条件和可选等级配置。
     *
     * @param modelJson 评分卡模型 JSON
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 返回总分和可选等级的脚本或错误
     */
    @Override
    public CompileResult compile(String modelJson, VarContext varContext) {
        return doCompile(modelJson, varContext);
    }

    /**
     * 从初始分开始，逐项累加命中分值与权重的乘积，并生成等级判定和输出映射。
     *
     * @param modelJson 含初始分、评分项和结果字段的模型 JSON
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 可执行评分脚本或失败原因
     */
    private CompileResult doCompile(String modelJson, VarContext varContext) {
        try {
            JSONObject model = JSON.parseObject(modelJson);
            double initialScore = model.getDoubleValue("initialScore");
            JSONObject resultVar = model.getJSONObject("resultVar");
            JSONArray scoreItems = model.getJSONArray("scoreItems");

            Long resVarId = resultVar != null && resultVar.containsKey("_varId") ? resultVar.getLong("_varId") : null;
            String resRefType = resultVar != null ? resultVar.getString("_refType") : null;
            String varCode = resultVar != null ? resultVar.getString("varCode") : "totalScore";
            JSONObject resultOperand = resultVar != null ? resultVar.getJSONObject("operand") : null;
            String resolvedResultVar = resultOperand != null
                    ? OperandCompiler.compile(resultOperand, varContext)
                    : resolveVar(resVarId, resRefType, varCode, varContext);

            if (resolvedResultVar == null || resolvedResultVar.isBlank() || "null".equals(resolvedResultVar))
                return CompileResult.fail("请在评分赋值字段选择输出变量或路径", "$.resultVar");
            StringBuilder script = new StringBuilder();
            script.append(resolvedResultVar).append(" = ").append(initialScore).append(";\n");

            if (scoreItems != null) {
                for (int i = 0; i < scoreItems.size(); i++) {
                    JSONObject item = scoreItems.getJSONObject(i);
                    double score = item.getDoubleValue("score");
                    double weight = item.containsKey("weight") ? item.getDoubleValue("weight") : 1.0;

                    script.append("// 评分项 #").append(i + 1).append("\n");

                    String condition = buildCondition(item, varContext);
                    if (condition != null && !condition.isEmpty()) {
                        script.append("if (").append(condition).append(") {\n");
                        String contribution = ScorecardLevelCompiler.weightedLiteral(score, weight);
                        script.append("    ").append(resolvedResultVar).append(" = ")
                                .append(ScorecardLevelCompiler.accumulate(resolvedResultVar, contribution)).append(";\n");
                        script.append("}\n");
                    }
                }
            }

            String levelVar = ScorecardLevelCompiler.append(script, model, resolvedResultVar, varContext);
            LinkedHashSet<String> outVars = new LinkedHashSet<>();
            outVars.add(resolvedResultVar);
            if (levelVar != null) outVars.add(levelVar);
            RuleScriptResultCollector.prependOutputNullInits(script, outVars);
            RuleScriptResultCollector.appendResultMapReturn(script, outVars);

            return CompileResult.ok(script.toString(), "QLEXPRESS");
        } catch (Exception e) {
            return CompileResult.fail("评分卡编译失败: " + e.getMessage());
        }
    }

    /**
     * 解析未指定引用类型的旧版评分字段。
     *
     * @param varId 变量主键
     * @param varCode 原始编码
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 脚本字段名
     */
    private String resolveVar(Long varId, String varCode, VarContext varContext) {
        return resolveVar(varId, null, varCode, varContext);
    }

    /**
     * 解析评分条件或输出字段，缺少上下文时拒绝受管引用。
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
     * 优先编译统一操作数，其次解析旧版条件字段，最后保留原始条件脚本。
     *
     * @param item 单个评分项
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 加分条件，未配置时为空串
     */
    private String buildCondition(JSONObject item, VarContext varContext) {
        if (item.getJSONObject("leftOperand") != null) {
            JSONObject condition = new JSONObject();
            condition.put("leftOperand", item.getJSONObject("leftOperand"));
            condition.put("operator", item.getString("condOperator"));
            condition.put("rightOperand", item.getJSONObject("rightOperand"));
            return ConditionOperandCompiler.compile(condition, varContext);
        }
        String condVar = item.getString("condVar");
        String condOp = item.getString("condOperator");
        String condValue = item.getString("condValue");
        if (ConditionExpressionBuilder.isRangeOperator(condOp) || (condVar != null && !condVar.trim().isEmpty() && condValue != null)) {
            if (condOp == null || condOp.trim().isEmpty()) condOp = "==";
            Long varId = item.containsKey("_varId") ? item.getLong("_varId") : null;
            String refType = item.getString("_refType");
            String scriptName = resolveVar(varId, refType, condVar, varContext);
            return ConditionExpressionBuilder.build(scriptName, item.getString("condVarType"), condOp, condValue, false);
        }
        String rawCondition = item.getString("condition");
        return rawCondition != null ? rawCondition : "";
    }

    /**
     * 按评分条件字段类型格式化右侧常量。
     *
     * @param varType 比较字段类型
     * @param value 常量原文
     * @return 可用于比较的脚本字面量
     */
    private static String formatRhs(String varType, String value) {
        return ConditionExpressionBuilder.formatConstant(varType, value);
    }


}
