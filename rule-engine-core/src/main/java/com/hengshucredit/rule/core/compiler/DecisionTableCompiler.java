package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.ArrayList;
import java.util.List;

/**
 * 决策表：将 JSON 模型编译为 QLExpress 脚本。
 * 条件支持每条规则上的 {@code conditionRoot} 树（与/或嵌套）或旧版「条件列 + 行条件数组」。
 * 动作支持每条规则内自带变量定义（varCode/varType/value），或旧版「全局 actions 列 + 行上仅 value」。
 *
 * <p>通过 {@link VarContext} 将模型 JSON 中的 varCode 解析为正确的 scriptName，
 * 解决变量管理中 varCode 与 scriptName 大小写不一致导致的运行时找不到变量问题。
 *
 * <p>VarContext 通过参数传递，不使用 ThreadLocal。
 */
public class DecisionTableCompiler implements RuleCompiler {

    @Override
    public CompileResult compile(String modelJson) {
        return compile(modelJson, null);
    }

    @Override
    public CompileResult compile(String modelJson, VarContext varContext) {
        return doCompile(modelJson, varContext);
    }

    private CompileResult doCompile(String modelJson, VarContext varContext) {
        try {
            JSONObject model = JSON.parseObject(modelJson);
            String hitPolicy = model.getString("hitPolicy");
            if (hitPolicy == null) hitPolicy = "FIRST";
            hitPolicy = hitPolicy.trim().toUpperCase(Locale.ROOT);
            if (!"FIRST".equals(hitPolicy) && !"ALL".equals(hitPolicy)
                    && !"UNIQUE".equals(hitPolicy)) {
                return CompileResult.fail("决策表命中策略不支持: " + hitPolicy
                        + "，仅支持 FIRST、ALL、UNIQUE");
            }
            JSONArray legacyColumnDefs = model.getJSONArray("conditions");
            if (legacyColumnDefs == null) legacyColumnDefs = new JSONArray();
            JSONArray globalActionDefs = model.getJSONArray("actions");
            if (globalActionDefs == null) globalActionDefs = new JSONArray();
            JSONArray rules = model.getJSONArray("rules");

            if (rules == null) {
                return CompileResult.fail("决策表模型缺少必要字段: rules");
            }

            LinkedHashSet<String> outputVarCodes = collectOutputVarCodes(rules, globalActionDefs, varContext);

            StringBuilder businessNames = new StringBuilder(model.toJSONString());
            if (varContext != null) businessNames.append(varContext.getReservedScriptExpressions());
            String outputMap = unusedPrefix("_tableOutputs", businessNames);
            StringBuilder script = new StringBuilder();
            if (!outputVarCodes.isEmpty()) {
                RuleScriptResultCollector.appendDecisionTableOutputInit(script, outputMap, outputVarCodes);
            }
            boolean isFirst = "FIRST".equals(hitPolicy);
            boolean isUnique = "UNIQUE".equals(hitPolicy);
            List<String> uniquePredicates = new ArrayList<>();
            List<String> uniqueActions = new ArrayList<>();
            String uniquePrefix = unusedPrefix("_unique", businessNames);
            if (isUnique) {
                for (int i = 0; i < rules.size(); i++) {
                    JSONObject rule = rules.getJSONObject(i);
                    JSONArray conditions = rule.getJSONArray("conditions");
                    uniquePredicates.add(buildRulePredicate(rule,
                            conditions == null ? new JSONArray() : conditions, legacyColumnDefs, varContext));
                    JSONArray actions = rule.getJSONArray("actions");
                    StringBuilder assignments = new StringBuilder();
                    appendRuleAssignments(assignments, actions == null ? new JSONArray() : actions, globalActionDefs, varContext, outputMap);
                    uniqueActions.add(assignments.toString());
                }
                script.append(uniquePrefix).append("HitCount = 0;\n").append(uniquePrefix).append("MatchedRow = -1;\n");
                script.append(uniquePrefix).append("MatchedRows = \"\";\n");
                // 先确认唯一命中，再执行动作；条件只计算一次，避免冲突时已产生函数调用等副作用。
                for (int i = 0; i < rules.size(); i++) {
                    script.append("if (").append(uniquePredicates.get(i)).append(") {\n    ")
                            .append(uniquePrefix).append("HitCount = ").append(uniquePrefix).append("HitCount + 1;\n    ")
                            .append(uniquePrefix).append("MatchedRow = ").append(i).append(";\n    if (")
                            .append(uniquePrefix).append("HitCount <= 20) {\n        ")
                            .append(uniquePrefix).append("MatchedRows = ").append(uniquePrefix).append("MatchedRows + \"")
                            .append(i + 1).append(",\";\n    }\n}\n");
                }
                script.append("if (").append(uniquePrefix).append("HitCount > 1) {\n")
                        .append("    UNIQUE_HIT_POLICY_MATCHED_MULTIPLE_RULES(").append(uniquePrefix).append("MatchedRows);\n}\n");
            }

            for (int i = 0; i < rules.size(); i++) {
                JSONObject rule = rules.getJSONObject(i);
                JSONArray ruleConditions = rule.getJSONArray("conditions");
                JSONArray ruleActions = rule.getJSONArray("actions");

                if (ruleConditions == null) ruleConditions = new JSONArray();
                if (ruleActions == null) ruleActions = new JSONArray();

                if (i == 0 || !(isFirst || isUnique)) {
                    script.append("if (");
                } else {
                    script.append(" else if (");
                }

                script.append(isUnique ? uniquePrefix + "MatchedRow == " + i
                        : buildRulePredicate(rule, ruleConditions, legacyColumnDefs, varContext));
                script.append(") {\n");

                if (isUnique) script.append(uniqueActions.get(i));
                else appendRuleAssignments(script, ruleActions, globalActionDefs, varContext, outputMap);

                script.append("}");
                if (!isFirst) script.append("\n");
            }
            script.append("\n");
            if (!outputVarCodes.isEmpty()) {
                RuleScriptResultCollector.appendResultMapAssignment(script, outputVarCodes, outputMap);
                script.append("_result\n");
            }

            return CompileResult.ok(script.toString(), "QLEXPRESS");
        } catch (Exception e) {
            return CompileResult.fail("决策表编译失败: " + e.getMessage());
        }
    }

    /**
     * 汇总所有规则中会出现的输出变量（用于结果 Map 与初始化）。
     * 输出变量名通过 {@link VarContext} 解析为 scriptName（与条件解析一致），
     * 保证结果 Map 的键名与 QLExpress 上下文中实际使用的变量名一致。
     */
    static LinkedHashSet<String> collectOutputVarCodes(JSONArray rules, JSONArray globalActionDefs, VarContext varContext) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (int i = 0; i < rules.size(); i++) {
            JSONObject rule = rules.getJSONObject(i);
            JSONArray ruleActions = rule.getJSONArray("actions");
            if (ruleActions == null) continue;
            for (int k = 0; k < ruleActions.size(); k++) {
                JSONObject act = ruleActions.getJSONObject(k);
                if (act == null) continue;
                if (act.getJSONObject("targetOperand") != null) {
                    String target = OperandCompiler.compile(act.getJSONObject("targetOperand"), varContext);
                    if (target != null && !target.trim().isEmpty()) set.add(target);
                    continue;
                }
                String vc = null;
                Long varId = act.containsKey("_varId") ? act.getLong("_varId") : null;
                String refType = act.getString("_refType");
                if (act.containsKey("varCode")) {
                    vc = act.getString("varCode");
                } else if (globalActionDefs != null && k < globalActionDefs.size()) {
                    JSONObject def = globalActionDefs.getJSONObject(k);
                    if (def != null) {
                        vc = def.getString("varCode");
                        if (varId == null && def.containsKey("_varId")) {
                            varId = def.getLong("_varId");
                        }
                        if (refType == null) {
                            refType = def.getString("_refType");
                        }
                    }
                }
                if (vc != null && !vc.trim().isEmpty()) {
                    String resolved = resolveVar(varId, refType, vc, varContext);
                    set.add(resolved);
                }
            }
        }
        return set;
    }

    /**
     * 同上，无 VarContext 的兼容重载。
     */
    static LinkedHashSet<String> collectOutputVarCodes(JSONArray rules, JSONArray globalActionDefs) {
        return collectOutputVarCodes(rules, globalActionDefs, null);
    }

    /** 兼容历史局部路径和通过稳定 ID 解析得到的实际脚本名。 */
    private static String unusedPrefix(String prefix, StringBuilder businessNames) {
        while (businessNames.indexOf(prefix) >= 0) prefix += "_";
        return prefix;
    }

    /** 将所选行的受管目标解析到实际路径，按动作顺序赋值。 */
    private static void appendRuleAssignments(StringBuilder script, JSONArray ruleActions, JSONArray globalActionDefs,
                                              VarContext varContext, String outputMap) {
        for (int k = 0; k < ruleActions.size(); k++) {
            JSONObject act = ruleActions.getJSONObject(k);
            JSONObject actDef = k < globalActionDefs.size() ? globalActionDefs.getJSONObject(k) : null;

            if (act != null && (act.getJSONObject("targetOperand") != null || act.getJSONObject("valueOperand") != null)) {
                String target = OperandCompiler.compile(act.getJSONObject("targetOperand"), varContext);
                String valueExpression = OperandCompiler.compile(act.getJSONObject("valueOperand"), varContext);
                if (!target.trim().isEmpty() && !valueExpression.trim().isEmpty()) {
                    appendActionTarget(script, target, outputMap);
                    script.append(valueExpression).append(";\n");
                }
                continue;
            }

            String varCode;
            String varType;
            String value;
            Long varId = null;
            String refType = null;

            if (act != null && act.containsKey("varCode")) {
                varCode = act.getString("varCode");
                varType = act.getString("varType");
                if (varType == null) varType = "STRING";
                value = act.getString("value");
                varId = act.containsKey("_varId") ? act.getLong("_varId") : null;
                refType = act.getString("_refType");
            } else {
                varCode = actDef != null ? actDef.getString("varCode") : "out" + k;
                varType = actDef != null ? actDef.getString("varType") : "NUMBER";
                value = act != null ? act.getString("value") : null;
                varId = actDef != null && actDef.containsKey("_varId") ? actDef.getLong("_varId") : null;
                refType = actDef != null ? actDef.getString("_refType") : null;
            }

            if (varCode == null || varCode.trim().isEmpty()) {
                continue;
            }
            if (value == null) {
                continue;
            }

            String resolvedVar = resolveVar(varId, refType, varCode.trim(), varContext);
            appendActionTarget(script, resolvedVar, outputMap);
            if ("STRING".equals(varType) || "ENUM".equals(varType)) {
                script.append("\"").append(value.replace("\\", "\\\\").replace("\"", "\\\"")).append("\"");
            } else {
                script.append(value);
            }
            script.append(";\n");
        }
    }

    private static void appendActionTarget(StringBuilder script, String target, String outputMap) {
        // 右侧仅求值一次。后续行读取已更新字段，返回 Map 仅记录真正执行的动作。
        script.append("    ").append(outputMap).append("[").append(ActionOperandCompiler.quoteString(target))
              .append("] = ").append(target).append(" = ");
    }

    /**
     * 生成单条规则的条件布尔表达式：优先 {@code conditionRoot}，否则旧版列对齐的 AND。
     */
    static String buildRulePredicate(JSONObject rule, JSONArray legacyRuleConditions, JSONArray legacyColumnDefs, VarContext varContext) {
        JSONObject root = rule.getJSONObject("conditionRoot");
        if (root != null && !root.isEmpty()) {
            // compileConditionNode 同时处理 group 和 leaf 类型
            return compileConditionNode(root, varContext);
        }
        return compileLegacyFlatAnd(legacyRuleConditions, legacyColumnDefs, varContext);
    }

    /**
     * 递归编译条件树节点（组或叶）。
     */
    static String compileConditionNode(JSONObject node, VarContext varContext) {
        if (node == null || node.isEmpty()) {
            return "true";
        }
        String type = node.getString("type");
        if ("group".equals(type)) {
            String op = node.getString("op");
            if (op == null) op = "AND";
            JSONArray children = node.getJSONArray("children");
            if (children == null || children.isEmpty()) {
                return "true";
            }
            StringBuilder sb = new StringBuilder();
            sb.append("(");
            for (int i = 0; i < children.size(); i++) {
                if (i > 0) {
                    sb.append("AND".equals(op) ? " && " : " || ");
                }
                JSONObject ch = children.getJSONObject(i);
                sb.append(compileConditionNode(ch, varContext));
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
     * 编译叶条件：比较左侧变量与常量或其它变量。
     */
    static String compileLeaf(JSONObject leaf, VarContext varContext) {
        if (ConditionOperandCompiler.supports(leaf)) {
            return ConditionOperandCompiler.compile(leaf, varContext);
        }
        Long varId = leaf.containsKey("_varId") ? leaf.getLong("_varId") : null;
        String refType = leaf.getString("_refType");
        String varCode = leaf.getString("varCode");
        if (ConditionExpressionBuilder.isRangeOperator(leaf.getString("operator"))) {
            return ConditionExpressionBuilder.build(resolveVar(varId, refType, varCode, varContext), leaf.getString("varType"),
                    leaf.getString("operator"), leaf.getString("value"), "VAR".equalsIgnoreCase(leaf.getString("valueKind")));
        }
        if (varCode == null || varCode.trim().isEmpty()) {
            return "true";
        }
        String operator = leaf.getString("operator");
        if (operator == null) operator = "==";
        if ("*".equals(operator)) {
            return "true";
        }

        String valueKind = leaf.getString("valueKind");
        if (valueKind == null) valueKind = "CONST";

        if ("VAR".equalsIgnoreCase(valueKind)) {
            String right = leaf.getString("value");
            if (right == null || right.trim().isEmpty()) {
                return "false";
            }
            Long rightVarId = leaf.containsKey("_rightVarId") ? leaf.getLong("_rightVarId") : null;
            String rightRefType = leaf.getString("_rightRefType");
            String rightResolved = resolveVar(rightVarId, rightRefType, right.trim(), varContext);
            return ConditionExpressionBuilder.build(resolveVar(varId, refType, varCode, varContext),
                    leaf.getString("varType"), operator, rightResolved, true);
        }

        String value = leaf.getString("value");
        return ConditionExpressionBuilder.build(resolveVar(varId, refType, varCode, varContext),
                leaf.getString("varType"), operator, value, false);
    }

    /**
     * 通过 VarContext 解析变量引用名。
     * 受管引用必须通过 ID + ref_type 精确解析；无身份字段的局部标识符保持原样。
     */
    private static String resolveVar(Long varId, String varCode, VarContext varContext) {
        return resolveVar(varId, null, varCode, varContext);
    }

    private static String resolveVar(Long varId, String refType, String varCode, VarContext varContext) {
        boolean managedReference = varId != null || (refType != null && !refType.trim().isEmpty());
        if (managedReference && varContext == null) {
            throw new IllegalArgumentException("受管字段引用缺少变量上下文");
        }
        if (varContext != null) return varContext.resolveVar(varId, refType, varCode);
        return varCode != null ? varCode : "";
    }

    /**
     * 按类型格式化常量右侧（引号与转义）。
     */
    static String formatConstantRhs(String varType, String value) {
        return ConditionExpressionBuilder.formatConstant(varType, value);
    }

    /**
     * 旧版：多列条件，全部 AND。
     * 通过 VarContext 将 varCode 解析为正确的 scriptName。
     */
    static String compileLegacyFlatAnd(JSONArray ruleConditions, JSONArray conditions, VarContext varContext) {
        if (ruleConditions == null || ruleConditions.isEmpty()) {
            return "true";
        }
        StringBuilder script = new StringBuilder();
        for (int j = 0; j < ruleConditions.size(); j++) {
            if (j > 0) script.append(" && ");
            JSONObject cond = ruleConditions.getJSONObject(j);
            JSONObject condDef = j < conditions.size() ? conditions.getJSONObject(j) : null;
            JSONObject source = condDef != null ? condDef : cond;
            Long varId = source != null && source.containsKey("_varId") ? source.getLong("_varId") : null;
            String refType = source != null ? source.getString("_refType") : null;
            String varCode = source != null ? source.getString("varCode") : "var" + j;
            if (varCode == null || varCode.trim().isEmpty()) {
                varCode = "var" + j;
            }
            String operator = cond.getString("operator");
            if (operator == null || operator.trim().isEmpty()) {
                operator = "==";
            }
            String value = cond.getString("value");

            if (value == null && !ConditionExpressionBuilder.isRangeOperator(operator)) {
                script.append("false");
                continue;
            }

            String varType = source != null ? source.getString("varType") : "STRING";
            if (varType == null || varType.trim().isEmpty()) {
                varType = "STRING";
            }
            String resolvedVar = resolveVar(varId, refType, varCode, varContext);
            script.append(ConditionExpressionBuilder.build(resolvedVar, varType, operator, value, false));
        }
        return script.toString();
    }
}
