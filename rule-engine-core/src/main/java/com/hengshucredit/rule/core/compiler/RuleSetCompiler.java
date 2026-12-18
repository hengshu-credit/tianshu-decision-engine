package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 规则集：多条独立规则按优先级和页面顺序执行，返回命中的规则列表。
 *
 * <p>每条规则复用决策表的条件树编译与决策流的 actionData 动作编译。
 */
public class RuleSetCompiler implements RuleCompiler {

    /**
     * 编译无需绑定项目资源的规则集。
     *
     * @param modelJson 规则集模型 JSON
     * @return 返回命中列表的脚本或失败原因
     */
    @Override
    public CompileResult compile(String modelJson) {
        return compile(modelJson, null);
    }

    /**
     * 解析规则集执行模式，按优先级组装各条判断、动作和可选的命中结果赋值。
     *
     * @param modelJson 规则集模型 JSON
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 生成的脚本或规则集诊断
     */
    @Override
    public CompileResult compile(String modelJson, VarContext varContext) {
        return doCompile(modelJson, varContext);
    }

    /**
     * SERIAL 首次命中后停止判断，PARALLEL 按序评估全部启用项。两种模式均记录汇总并返回命中列表。
     *
     * @param modelJson 包含规则行和执行模式的模型 JSON
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 规则集执行脚本或失败原因
     */
    private CompileResult doCompile(String modelJson, VarContext varContext) {
        try {
            if (modelJson == null || modelJson.trim().isEmpty()) {
                return CompileResult.fail("规则集模型不能为空");
            }
            JSONObject model = JSON.parseObject(modelJson);
            if (model == null) {
                return CompileResult.fail("规则集模型不能为空");
            }
            JSONArray rules = model.getJSONArray("rules");
            if (rules == null) {
                return CompileResult.fail("规则集模型缺少必要字段: rules");
            }

            String executionMode = model.getString("executionMode");
            boolean serial;
            if (executionMode == null || executionMode.trim().isEmpty()
                    || "SERIAL".equalsIgnoreCase(executionMode)) {
                serial = true;
            } else if ("PARALLEL".equalsIgnoreCase(executionMode)) {
                serial = false;
            } else {
                throw new IllegalArgumentException("规则集执行模式不支持: " + executionMode
                        + "，仅支持 SERIAL、PARALLEL");
            }
            List<RuleEntry> entries = normalizeRules(rules);
            String resultTarget = resolveResultTarget(model.getJSONObject("resultVar"), varContext);

            StringBuilder script = new StringBuilder();
            script.append("_ruleSetHits = [];\n");
            script.append("_ruleSetHitCount = 0;\n");
            if (serial) {
                script.append("_ruleSetMatched = false;\n");
            }

            for (int i = 0; i < entries.size(); i++) {
                appendRule(script, entries.get(i), serial, varContext, i);
            }
            script.append("recordRuleSetSummary(_ruleSetHitCount > 0);\n");
            script.append("_ruleSetResult = _ruleSetHits;\n");
            if (resultTarget != null) {
                script.append(resultTarget).append(" = _ruleSetHits;\n");
                script.append("setRuntimeValue(").append(ActionOperandCompiler.quoteString(resultTarget))
                        .append(", ").append(resultTarget).append(");\n");
            }
            script.append("_ruleSetResult\n");

            return CompileResult.ok(script.toString(), "QLEXPRESS");
        } catch (Exception e) {
            return CompileResult.fail("规则集编译失败: " + e.getMessage());
        }
    }

    /**
     * 过滤禁用项，为脚本记录保留原行号，再按优先级和页面顺序排序。
     *
     * @param rules 设计器保存的原始规则数组
     * @return 进入编译的有序规则项
     */
    private List<RuleEntry> normalizeRules(JSONArray rules) {
        List<RuleEntry> entries = new ArrayList<>();
        for (int i = 0; i < rules.size(); i++) {
            JSONObject rule = rules.getJSONObject(i);
            if (rule == null || isDisabled(rule)) {
                continue;
            }
            RuleEntry entry = new RuleEntry();
            entry.rule = rule;
            entry.order = i + 1;
            entry.priority = rule.containsKey("priority") ? rule.getIntValue("priority") : 1;
            entry.ruleCode = firstNonBlank(rule.getString("ruleCode"), String.format("R%04d", i + 1));
            entry.ruleName = firstNonBlank(rule.getString("ruleName"), entry.ruleCode);
            entries.add(entry);
        }
        Collections.sort(entries, new Comparator<RuleEntry>() {
            /**
             * 高优先级排在前面，优先级相同时保留页面顺序。
             *
             * @param a 待排序的第一条规则
             * @param b 待排序的第二条规则
             * @return 负数表示第一条排在前面，零表示排序位置相同
             */
            @Override
            public int compare(RuleEntry a, RuleEntry b) {
                int priorityCompare = Integer.compare(b.priority, a.priority);
                if (priorityCompare != 0) {
                    return priorityCompare;
                }
                return Integer.compare(a.order, b.order);
            }
        });
        return entries;
    }

    /** 追踪中的 _ruleSetEval 下标对应的配置行下标。与编译共用启用判断、优先级和同优先级顺序。 */
    public List<Integer> executionOrder(JSONArray rules) {
        return normalizeRules(rules).stream().map(entry -> entry.order - 1).toList();
    }

    /**
     * 验证命中列表的输出字段，要求绑定可用的 LIST 变量或数据对象字段。
     *
     * @param resultVar 可选的规则集结果定义
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 列表目标的脚本名，未配置时为 null
     * @throws IllegalArgumentException 输出字段类型或引用无效
     */
    private String resolveResultTarget(JSONObject resultVar, VarContext varContext) {
        if (resultVar == null || resultVar.isEmpty()) {
            return null;
        }
        JSONObject operand = resultVar.getJSONObject("operand");
        String valueType = operand != null ? operand.getString("valueType") : resultVar.getString("varType");
        if (!"LIST".equalsIgnoreCase(valueType)) {
            throw new IllegalArgumentException("规则集命中结果输出字段必须是 LIST 类型");
        }

        Long refId = operand != null && operand.getLong("refId") != null
                ? operand.getLong("refId") : resultVar.getLong("_varId");
        String refType = firstNonBlank(operand != null ? operand.getString("refType") : null,
                resultVar.getString("_refType"));
        if (refId == null || refType == null) {
            throw new IllegalArgumentException("规则集命中结果输出字段缺少稳定字段 ID 或引用类型");
        }
        if (!"VARIABLE".equalsIgnoreCase(refType) && !"DATA_OBJECT".equalsIgnoreCase(refType)) {
            throw new IllegalArgumentException("规则集命中结果输出字段仅支持普通变量或数据对象字段");
        }

        String code;
        if (operand == null) {
            code = resultVar.getString("varCode");
        } else {
            String kind = operand.getString("kind");
            if (!"PATH".equals(kind) && !"REFERENCE".equals(kind)) {
                throw new IllegalArgumentException("规则集命中结果输出字段必须是字段引用");
            }
            code = firstNonBlank(operand.getString("code"), operand.getString("value"));
        }
        if (code == null || code.trim().isEmpty()) {
            throw new IllegalArgumentException("规则集命中结果输出字段路径不能为空");
        }

        String resultTarget = varContext != null ? varContext.getScriptName(refType, refId) : null;
        if (resultTarget == null || resultTarget.trim().isEmpty()) {
            throw new IllegalArgumentException("规则集命中结果输出字段引用不存在或已停用，"
                    + refType.trim().toUpperCase() + ":" + refId);
        }
        return resultTarget;
    }

    /**
     * 为单项生成一次条件求值、追踪记录及命中动作，串行模式额外检查此前是否已命中。
     *
     * @param script 接收生成代码的脚本缓冲区
     * @param entry 已排序的规则项
     * @param serial 是否在首条命中后停止
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @param maxPreviousHits 此前最多可能命中的条数，也用于区分临时变量
     */
    private void appendRule(StringBuilder script, RuleEntry entry, boolean serial, VarContext varContext, int maxPreviousHits) {
        JSONArray ruleConditions = entry.rule.getJSONArray("conditions");
        if (ruleConditions == null) {
            ruleConditions = new JSONArray();
        }
        String predicate = DecisionTableCompiler.buildRulePredicate(entry.rule, ruleConditions, new JSONArray(), varContext);
        String evaluationVar = "_ruleSetEval" + maxPreviousHits;
        if (serial) {
            script.append("if (!_ruleSetMatched) {\n");
        }
        script.append("    ").append(evaluationVar).append(" = (").append(predicate).append(");\n");
        script.append("    recordRuleSetItem(")
                .append(ActionOperandCompiler.quoteString(entry.ruleCode)).append(", ")
                .append(ActionOperandCompiler.quoteString(entry.ruleName)).append(", ")
                .append(evaluationVar).append(");\n");
        script.append("    if (").append(evaluationVar).append(") {\n");

        appendActionData(script, entry.rule.getJSONArray("actionData"), varContext);
        script.append("        _ruleSetHit = {\"ruleCode\": \"").append(escape(entry.ruleCode))
                .append("\", \"ruleName\": \"").append(escape(entry.ruleName))
                .append("\", \"priority\": ").append(entry.priority)
                .append(", \"order\": ").append(entry.order).append("};\n");
        if (serial) {
            script.append("        _ruleSetHits = [_ruleSetHit];\n");
            script.append("        _ruleSetHitCount = 1;\n");
            script.append("        _ruleSetMatched = true;\n");
        } else {
            appendHitListAssignment(script, maxPreviousHits);
        }
        script.append("    }\n");
        if (serial) {
            script.append("}\n");
        }
    }

    /**
     * 根据已有命中数生成保留原顺序并追加当前命中项的列表赋值。
     *
     * @param script 接收生成代码的脚本缓冲区
     * @param maxPreviousHits 当前规则前的启用项数
     */
    private void appendHitListAssignment(StringBuilder script, int maxPreviousHits) {
        script.append("    if (_ruleSetHitCount == 0) {\n");
        script.append("        _ruleSetHits = [_ruleSetHit];\n");
        for (int i = 1; i <= maxPreviousHits; i++) {
            script.append("    } else if (_ruleSetHitCount == ").append(i).append(") {\n");
            script.append("        _ruleSetHits = [");
            for (int j = 0; j < i; j++) {
                if (j > 0) {
                    script.append(", ");
                }
                script.append("_ruleSetHits[").append(j).append("]");
            }
            script.append(", _ruleSetHit];\n");
        }
        script.append("    }\n");
        script.append("    _ruleSetHitCount = _ruleSetHitCount + 1;\n");
    }

    /**
     * 将结构化动作编译为规则命中分支中的缩进脚本，跳过空行。
     *
     * @param script 接收生成代码的脚本缓冲区
     * @param actionData 本项命中后执行的动作数组
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     */
    private void appendActionData(StringBuilder script, JSONArray actionData, VarContext varContext) {
        String actionScript = ActionDataCompiler.compile(actionData, varContext);
        if (actionScript == null || actionScript.trim().isEmpty()) {
            return;
        }
        String[] lines = actionScript.split("\\r?\\n");
        for (String line : lines) {
            if (line == null || line.trim().isEmpty()) {
                continue;
            }
            script.append("    ").append(line).append("\n");
        }
    }

    /**
     * 兼容布尔开关和旧版数值状态两种禁用标记。
     *
     * @param rule 原始规则项
     * @return enabled 为 false 或显式 status 为零时为 true
     */
    private boolean isDisabled(JSONObject rule) {
        if (rule.containsKey("enabled") && Boolean.FALSE.equals(rule.getBoolean("enabled"))) {
            return true;
        }
        return rule.containsKey("status") && rule.getIntValue("status") == 0;
    }

    /**
     * 为规则记录选取显示名称或编码，缺失时使用后备值。
     *
     * @param first 首选文本
     * @param second 备用文本
     * @return 去除首尾空白的首选值或备用值
     */
    private String firstNonBlank(String first, String second) {
        if (first != null && !first.trim().isEmpty()) {
            return first.trim();
        }
        return second;
    }

    /**
     * 转义命中记录中的规则名称或编码。
     *
     * @param value 原始显示文本
     * @return 可嵌入双引号的文本，null 按空串处理
     */
    private String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * 进入规则集编译的启用项，保留展示名称、规则编码、优先级和原始行号，供排序及命中追踪使用。
     */
    private static class RuleEntry {
        private JSONObject rule;
        private String ruleCode;
        private String ruleName;
        private int priority;
        private int order;
    }
}
