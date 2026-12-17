package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.ArrayList;
import java.util.List;

/**
 * 将决策表的条件、动作和命中策略转换为 QLExpress 脚本。新设计使用 conditionRoot
 * 和结构化操作数，旧表仍可按列读取条件和动作。受管字段用类型与 ID 解析脚本名。
 * <p>输出集合由各行的赋值目标决定。未命中的目标保留空值，不能从同名输入复制初始值。
 */
public class DecisionTableCompiler implements RuleCompiler {

    /**
     * 编译无需受管字段解析的决策表，默认按首条命中处理。
     *
     * @param modelJson 含规则行的决策表 JSON
     * @return 生成的脚本或编译诊断
     */
    @Override
    public CompileResult compile(String modelJson) {
        return compile(modelJson, null);
    }

    /**
     * 编译整张表。按行顺序生成判断及动作，所有行共用本次编译的引用上下文。
     *
     * @param modelJson 含 rules 数组的设计文本，hitPolicy 缺省为 FIRST
     * @param varContext 当前项目的字段、常量和函数映射
     * @return 成功时脚本返回本表的已声明输出，模型或引用无效时返回编译诊断
     */
    @Override
    public CompileResult compile(String modelJson, VarContext varContext) {
        return doCompile(modelJson, varContext);
    }

    /**
     * 先汇总所有可能的输出名，再生成执行分支。FIRST 使用互斥分支，
     * ALL 逐行判断，前一行的写入可影响下一行。UNIQUE 先统计匹配行，再执行唯一命中行的动作，
     * 避免冲突时已经执行部分动作。
     *
     * @param modelJson 包含命中策略、列定义和规则行的 JSON
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 按指定命中策略生成的脚本或失败原因
     */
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
     *
     * @param rules 决策表的规则行
     * @param globalActionDefs 按下标对齐的旧版动作列定义
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 按首次赋值目标出现顺序去重的脚本名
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
     * 兼容历史局部路径和通过稳定 ID 解析得到的实际脚本名。
     *
     * @param prefix 临时变量的候选前缀
     * @param businessNames 模型原文与已解析的保留表达式
     * @return 追加下划线直至不再与业务名称冲突的前缀
     */
    private static String unusedPrefix(String prefix, StringBuilder businessNames) {
        while (businessNames.indexOf(prefix) >= 0) prefix += "_";
        return prefix;
    }

    /**
     * 按声明顺序生成当前行的赋值语句。
     *
     * @param script 接收代码的缓冲区
     * @param ruleActions 当前行动作，优先使用成对的 targetOperand 和 valueOperand
     * @param globalActionDefs 旧版表格按列存放的动作定义，与行动作按下标对齐
     * @param varContext 用于解析赋值目标和右侧取值的同一套元数据
     * @param outputMap 生成脚本中汇总输出的临时变量名
     */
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

    /**
     * 生成链式赋值的左侧，同一次求值同时更新业务字段和本表实际命中输出。
     *
     * @param script 接收生成代码的脚本缓冲区
     * @param target 已解析的目标路径
     * @param outputMap 本表内部结果映射名
     */
    private static void appendActionTarget(StringBuilder script, String target, String outputMap) {
        // 右侧仅求值一次。后续行读取已更新字段，返回 Map 仅记录真正执行的动作。
        script.append("    ").append(outputMap).append("[").append(ActionOperandCompiler.quoteString(target))
              .append("] = ").append(target).append(" = ");
    }

    /**
     * 生成单条规则的条件布尔表达式：优先 {@code conditionRoot}，否则旧版列对齐的 AND。
     *
     * @param rule 当前规则行
     * @param legacyRuleConditions 旧版条件单元格数组
     * @param legacyColumnDefs 与单元格对齐的列定义
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 决定该行是否执行的判断脚本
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
     * 递归组合 group 和 leaf 条件。组按括号保留优先级，缺省连接方式为 AND。
     * 空节点、空组和未知类型会生成 true，新增节点类型时应同时完善校验与编译分支。
     *
     * @param node 当前条件组或叶子
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 保留组内优先级的布尔表达式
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
     *
     * @param leaf 包含结构化操作数或旧版字段的叶子
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 解析左右引用后的比较表达式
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
     * 解析旧版列和行中保存的变量。关联字段必须同时具有主键、类型和项目上下文。
     * 只有未携带资源身份的局部路径可以按原名使用。
     *
     * @param varId 条件或动作的资源主键
     * @param refType 资源类型，决定应查哪类引用
     * @param varCode 原配置中的编码，不能替代已失效的资源身份
     * @param varContext 所属项目的编译上下文
     * @return 脚本可使用的字段名、常量表达式或局部路径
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
     * 按列对齐历史条件并用 AND 连接。受管资源从列定义或单元格读取 _varId 和 _refType，
     * 只有未绑定资源的局部路径才可直接使用原编码。
     *
     * @param ruleConditions 规则行中的旧版条件单元格
     * @param conditions 按下标对齐的条件列定义
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 相与后的判断，无条件时为 true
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
