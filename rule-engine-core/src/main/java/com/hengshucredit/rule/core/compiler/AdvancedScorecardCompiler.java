package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.util.LinkedHashSet;

/**
 * 复杂评分卡编译器：支持分组维度 + 结构化条件。
 * 同一维度内的规则互斥（if/else if），维度间得分累加。
 * 通过 {@link VarContext} 将 varCode 解析为正确的 scriptName。
 *
 * <p>VarContext 通过参数传递，不使用 ThreadLocal。
 */
public class AdvancedScorecardCompiler implements RuleCompiler {

    /**
     * 编译无需解析受管引用的复杂评分卡。
     *
     * @param modelJson 含初始分、维度组及输出的模型 JSON
     * @return 评分脚本或编译诊断
     */
    @Override
    public CompileResult compile(String modelJson) {
        return compile(modelJson, null);
    }

    /**
     * 按分组和维度权重编译评分卡，并按配置输出分数等级。
     *
     * @param modelJson 复杂评分卡 JSON
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 含得分及可选等级的脚本或失败原因
     */
    @Override
    public CompileResult compile(String modelJson, VarContext varContext) {
        return doCompile(modelJson, varContext);
    }

    /**
     * 每个维度只采纳首条命中规则，将维度得分乘两级权重后累加到初始分。
     *
     * @param modelJson 复杂评分卡 JSON
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 带输出映射的脚本或失败原因
     */
    private CompileResult doCompile(String modelJson, VarContext varContext) {
        try {
            JSONObject model = JSON.parseObject(modelJson);
            double initialScore = model.getDoubleValue("initialScore");
            JSONObject resultVar = model.getJSONObject("resultVar");
            JSONArray dimensionGroups = model.getJSONArray("dimensionGroups");

            Long resVarId = resultVar != null && resultVar.containsKey("_varId") ? resultVar.getLong("_varId") : null;
            String resRefType = resultVar != null ? resultVar.getString("_refType") : null;
            JSONObject resultOperand = resultVar != null ? resultVar.getJSONObject("operand") : null;
            String varCode = resultVar == null ? null : resultVar.getString("varCode");
            if (resultVar == null || (resultOperand == null && resVarId == null
                    && (varCode == null || varCode.trim().isEmpty()))) {
                throw new IllegalArgumentException("复杂评分卡必须配置结果变量");
            }
            String resCode = resultOperand != null
                    ? OperandCompiler.compile(resultOperand, varContext)
                    : resolveVar(resVarId, resRefType, varCode, varContext);

            StringBuilder script = new StringBuilder();
            script.append(resCode).append(" = ").append(initialScore).append(";\n");
            LinkedHashSet<String> outVars = new LinkedHashSet<>();
            outVars.add(resCode);
            AdvancedScorecardFields fields = new AdvancedScorecardFields(varContext);

            if (dimensionGroups != null) {
                for (int g = 0; g < dimensionGroups.size(); g++) {
                    JSONObject group = dimensionGroups.getJSONObject(g);
                    String groupLabel = group.getString("groupLabel");
                    JSONArray dimensions = group.getJSONArray("dimensions");
                    if (dimensions == null) continue;

                    script.append("\n// ---- ").append(groupLabel != null ? groupLabel : "维度组" + (g + 1)).append(" ----\n");

                    for (int d = 0; d < dimensions.size(); d++) {
                        JSONObject dim = dimensions.getJSONObject(d);
                        String dimLabel = dim.getString("varLabel");
                        JSONArray rules = dim.getJSONArray("rules");
                        JSONObject subScoreOperand = dim.getJSONObject("subScoreOperand");
                        String subScoreCode = null;
                        if (subScoreOperand != null) {
                            String path = "$.dimensionGroups[" + g + "].dimensions[" + d + "].subScoreOperand";
                            try {
                                subScoreCode = fields.register(subScoreOperand, resCode, path);
                            } catch (IllegalArgumentException e) {
                                return AdvancedScorecardFields.error(path, e.getMessage());
                            }
                            outVars.add(subScoreCode);
                        }
                        if (rules == null || rules.isEmpty()) {
                            if (subScoreCode != null) script.append(subScoreCode).append(" = 0;\n");
                            continue;
                        }
                        double groupWeight = readWeight(group, "groupWeight");
                        double dimensionWeight = readWeight(dim, "dimensionWeight");

                        String dimScoreVar = "_dim_" + g + "_" + d;
                        script.append(dimScoreVar).append(" = 0;\n");

                        for (int r = 0; r < rules.size(); r++) {
                            JSONObject rule = rules.getJSONObject(r);
                            double score = rule.getDoubleValue("score");

                            script.append(r == 0 ? "if (" : " else if (");
                            if (rule.containsKey("conditionRoot")) {
                                try {
                                    script.append(compileScoreCondition(rule.getJSONObject("conditionRoot"), varContext));
                                } catch (IllegalArgumentException e) {
                                    String path = "$.dimensionGroups[" + g + "].dimensions[" + d + "].rules[" + r + "].conditionRoot";
                                    return CompileResult.fail("复杂评分卡编译失败: " + e.getMessage(), path);
                                }
                            } else {
                                appendConditions(script, rule.getJSONArray("conditions"), varContext);
                            }
                            script.append(") {\n    ");
                            script.append(dimScoreVar).append(" = ").append(score).append(";\n}");
                        }
                        script.append("\n");

                        if (subScoreCode != null) {
                            script.append("// ").append(dimLabel != null ? dimLabel : "维度" + (d + 1))
                                    .append(" 子分赋值\n");
                            script.append(subScoreCode).append(" = ").append(dimScoreVar).append(";\n");
                        }

                        script.append("// ").append(dimLabel != null ? dimLabel : "维度" + (d + 1))
                              .append(" 得分累加\n");
                        String weight = ScorecardLevelCompiler.weightedLiteral(groupWeight, dimensionWeight);
                        script.append(resCode).append(" = numAdd(").append(resCode)
                                .append(", numMul(").append(dimScoreVar).append(", ").append(weight).append("));\n");
                    }
                }
            }

            String levelVar = ScorecardLevelCompiler.append(script, model, resCode, varContext);
            CompileResult issue = fields.validate(model, levelVar);
            if (issue != null) return issue;
            if (levelVar != null) outVars.add(levelVar);
            RuleScriptResultCollector.prependOutputNullInits(script, outVars);
            RuleScriptResultCollector.appendResultMapReturn(script, outVars);

            return CompileResult.ok(script.toString(), "QLEXPRESS");
        } catch (Exception e) {
            return CompileResult.fail("复杂评分卡编译失败: " + e.getMessage());
        }
    }



    /** 空根组保留旧评分卡的无条件档位语义，非空树和嵌套空组按公共规则严格校验。 */
    private static String compileScoreCondition(JSONObject root, VarContext context) {
        if (root != null && "group".equals(root.getString("type"))
                && root.get("children") instanceof JSONArray children && children.isEmpty()
                && ("AND".equals(root.getString("op")) || "OR".equals(root.getString("op")))) {
            return "true";
        }
        return ConditionCompiler.compileRequired(root, context);
    }

    /**
     * 将结构化条件数组拼接为 QLExpress 表达式
     *
     * @param sb 接收生成代码的脚本缓冲区
     * @param conditions 同一评分项的条件，以逻辑与连接，空列表表示直接命中
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     */
    private void appendConditions(StringBuilder sb, JSONArray conditions, VarContext varContext) {
        if (conditions == null || conditions.isEmpty()) {
            sb.append("true");
            return;
        }
        for (int i = 0; i < conditions.size(); i++) {
            if (i > 0) sb.append(" && ");
            JSONObject cond = conditions.getJSONObject(i);
            if (ConditionOperandCompiler.supports(cond)) {
                sb.append(ConditionOperandCompiler.compile(cond, varContext));
                continue;
            }
            Long varId = cond.containsKey("_varId") ? cond.getLong("_varId") : null;
            String refType = cond.getString("_refType");
            String varCode = cond.getString("varCode");
            String operator = cond.getString("operator");
            String value = cond.getString("value");

            String scriptName = resolveVar(varId, refType, varCode, varContext);
            sb.append(ConditionExpressionBuilder.build(scriptName, cond.getString("varType"), operator, value, false));
        }
    }

    /**
     * 解析未显式指定引用类型的评分字段。
     *
     * @param varId 变量主键
     * @param varCode 字段原始编码
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 脚本字段名
     */
    private String resolveVar(Long varId, String varCode, VarContext varContext) {
        return resolveVar(varId, null, varCode, varContext);
    }

    /**
     * 从维度组或维度读取非负有限权重。
     *
     * @param holder 含 weight 的配置对象
     * @param label 出错时标识权重层级的名称
     * @return 配置权重，未设置时为 1
     * @throws IllegalArgumentException 权重为负或非有限数
     */
    private static double readWeight(JSONObject holder, String label) {
        if (holder == null || !holder.containsKey("weight")) return 1.0d;
        double value = holder.getDoubleValue("weight");
        if (Double.isNaN(value) || Double.isInfinite(value) || value < 0) {
            throw new IllegalArgumentException(label + "必须是大于或等于 0 的有限数字");
        }
        return value;
    }

    /**
     * 解析评分结果或条件字段，受管引用必须提供编译上下文。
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

}
