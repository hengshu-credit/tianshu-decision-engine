package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

/**
 * actionData JSON → QLExpress 脚本生成器（后端 Java 版）
 *
 * 支持块类型：assign, if-block, switch-block, func-call, foreach, ternary, in-check, template-str
 * 通过 {@link VarContext} 将 condVar / checkVar / matchVar 等字段中的 varCode 解析为正确的 scriptName。
 */
public class ActionDataCompiler {

    /**
     * 无变量上下文的编译（兼容旧调用）。
     *
     * @param actionData 按执行顺序排列的动作块
     * @return 逐行拼接的脚本，无有效动作时为空串
     */
    public static String compile(JSONArray actionData) {
        return compile(actionData, null);
    }

    /**
     * 带变量上下文的编译，condVar / checkVar / matchVar 等将通过 VarContext 解析为 scriptName。
     * VarContext 通过参数传递，不使用 ThreadLocal。
     *
     * @param actionData 按执行顺序排列的动作块
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 可嵌入规则的动作脚本，无有效动作时为空串
     */
    public static String compile(JSONArray actionData, VarContext varContext) {
        if (actionData == null || actionData.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < actionData.size(); i++) {
            String code = compileBlock(actionData.getJSONObject(i), 0, varContext);
            if (code != null && !code.isEmpty()) {
                if (sb.length() > 0) sb.append("\n");
                sb.append(code);
            }
        }
        return sb.toString();
    }

    /**
     * 根据动作类型选择代码生成逻辑，递归时沿用当前变量上下文。
     *
     * @param block 单个动作定义
     * @param indent 当前缩进层级
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 该动作的脚本片段，类型缺失或不支持时为空串
     */
    private static String compileBlock(JSONObject block, int indent, VarContext varContext) {
        if (block == null) return "";
        String type = block.getString("type");
        if (type == null) return "";
        switch (type) {
            case "assign": return compileAssign(block, indent, varContext);
            case "if-block": return compileIfBlock(block, indent, varContext);
            case "switch-block": return compileSwitchBlock(block, indent, varContext);
            case "func-call": return compileFuncCall(block, indent, varContext);
            case "foreach": return compileForeach(block, indent, varContext);
            case "ternary": return compileTernary(block, indent, varContext);
            case "in-check": return compileInCheck(block, indent, varContext);
            case "template-str": return compileTemplateStr(block, indent, varContext);
            case "rule-call": return compileRuleCall(block, indent, varContext);
            case "api-call": return compileApiCall(block, indent, varContext);
            case "list-write": return compileListWrite(block, indent, varContext);
            default: return "";
        }
    }

    /**
     * 兼容统一操作数和旧版赋值字段，先按配置舍入再同步运行时变量。
     *
     * @param b 赋值目标、表达式和精度设置
     * @param indent 当前缩进层级
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 赋值及同步语句，必要字段缺失时为空串
     */
    private static String compileAssign(JSONObject b, int indent, VarContext varContext) {
        if (b.getJSONObject("targetOperand") != null || b.getJSONObject("valueOperand") != null) {
            JSONObject targetOperand = b.getJSONObject("targetOperand");
            String target = targetOperand == null ? "" : OperandCompiler.compile(targetOperand, varContext);
            String value = OperandCompiler.compile(b.getJSONObject("valueOperand"), varContext);
            if (empty(target) || empty(value)) return "";
            StringBuilder code = new StringBuilder(pad(indent)).append(target).append(" = ").append(value);
            appendRounding(code, b, target, indent);
            return appendRuntimeSync(code.toString(), target, indent);
        }
        String target = b.getString("target");
        String value = b.getString("value");
        if (empty(target) || empty(value)) return "";
        Long varId = fieldVarId(b, "target");
        String refType = fieldRefType(b, "target");
        String resolvedTarget = resolveVar(varId, refType, target, varContext);
        StringBuilder sb = new StringBuilder();
        sb.append(pad(indent)).append(resolvedTarget).append(" = ").append(value);
        appendRounding(sb, b, resolvedTarget, indent);
        return appendRuntimeSync(sb.toString(), resolvedTarget, indent);
    }

    /**
     * 按外数接口 ID 调用并可将完整响应写入可写对象或映射。
     *
     * @param block 包含接口 ID 和可选目标的动作
     * @param indent 当前缩进层级
     * @param context 按引用类型和 ID 解析脚本名的编译上下文
     * @return 调用及可选的结果同步语句
     * @throws IllegalArgumentException 接口 ID 或输出类型不合法
     */
    private static String compileApiCall(JSONObject block, int indent, VarContext context) {
        long apiId = com.hengshucredit.rule.core.action.ListWriteConfig.positiveLong(block.get("apiId"), "外数 API ID");
        String call = "externalApiValue(" + apiId + ", \"$\")";
        JSONObject selected = block.getJSONObject("callOperand");
        if (selected != null) {
            if (!"EXTERNAL_API".equals(selected.getString("refType")) || !"REFERENCE".equals(selected.getString("kind"))
                    || !Long.valueOf(apiId).equals(selected.getLong("refId")) || OperandVersion.fixedVersionId(selected)==null)
                throw new IllegalArgumentException("外数动作与指定接口版本不一致");
            call = OperandCompiler.compile(selected,context);
        }
        JSONObject operand = block.getJSONObject("targetOperand");
        if (operand == null) return pad(indent) + call;
        if (!java.util.Set.of("REFERENCE", "PATH").contains(operand.getString("kind"))
                || "CONSTANT".equals(operand.getString("refType")) || "EXTERNAL_API".equals(operand.getString("refType"))) {
            throw new IllegalArgumentException("外数结果请选择可写入的变量或对象");
        }
        String valueType = operand.getString("valueType");
        if (!empty(valueType) && !java.util.Set.of("OBJECT", "MAP").contains(valueType)) throw new IllegalArgumentException("外数完整结果只能赋值给对象或 MAP 类型字段");
        String target = OperandCompiler.compile(operand, context);
        return appendRuntimeSync(pad(indent) + target + " = " + call, target, indent);
    }

    /**
     * 校验名单设置并按条目顺序编译动态值，使内容类型与实际值一一对应。
     *
     * @param block 名单配置及条目操作数
     * @param indent 当前缩进层级
     * @param context 按引用类型和 ID 解析脚本名的编译上下文
     * @return 携带配置和实参列表的 writeRuleList 调用
     */
    private static String compileListWrite(JSONObject block, int indent, VarContext context) {
        JSONObject config = com.hengshucredit.rule.core.action.ListWriteConfig.fromAction(block);
        JSONArray entries = block.getJSONArray("entries");
        StringBuilder values = new StringBuilder();
        for (int i = 0; i < entries.size(); i++) {
            if (i > 0) values.append(", ");
            values.append(OperandCompiler.compile(entries.getJSONObject(i).getJSONObject("valueOperand"), context));
        }
        return pad(indent) + "writeRuleList(" + quoteString(config.toJSONString()) + ", [" + values + "])";
    }

    /**
     * 按设计器顺序生成条件、后续条件和兜底分支，并递归编译各分支动作。
     *
     * @param b 含 branches 的条件块
     * @param indent 当前缩进层级
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 完整的分支语句，无分支时为空串
     */
    private static String compileIfBlock(JSONObject b, int indent, VarContext varContext) {
        JSONArray branches = b.getJSONArray("branches");
        if (branches == null || branches.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < branches.size(); i++) {
            JSONObject br = branches.getJSONObject(i);
            String bt = br.getString("type");
            if ("if".equals(bt)) sb.append(pad(indent)).append("if (").append(buildCond(br, varContext)).append(") {\n");
            else if ("elseif".equals(bt)) sb.append(pad(indent)).append("} else if (").append(buildCond(br, varContext)).append(") {\n");
            else sb.append(pad(indent)).append("} else {\n");
            sb.append(compileActions(br.getJSONArray("actions"), indent + 1, varContext));
        }
        sb.append(pad(indent)).append("}");
        return sb.toString();
    }

    /**
     * 将多值匹配展开为顺序判断，只有默认动作时生成无条件执行块。
     *
     * @param b 匹配字段、候选值及默认动作
     * @param indent 当前缩进层级
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 首个命中后停止匹配的分支脚本
     */
    private static String compileSwitchBlock(JSONObject b, int indent, VarContext varContext) {
        if (b.getJSONObject("matchOperand") != null) {
            return compileOperandSwitchBlock(b, indent, varContext);
        }
        String matchVar = b.getString("matchVar");
        if (empty(matchVar)) return "";
        Long varId = fieldVarId(b, "matchVar");
        String refType = fieldRefType(b, "matchVar");
        String resolvedMatchVar = resolveVar(varId, refType, matchVar, varContext);
        StringBuilder sb = new StringBuilder();
        JSONArray cases = b.getJSONArray("cases");
        boolean hasCase = false;
        if (cases != null) {
            for (int i = 0; i < cases.size(); i++) {
                JSONObject c = cases.getJSONObject(i);
                String val = c.getString("value");
                if (empty(val)) continue;
                if (hasCase) sb.append(" else ");
                else sb.append(pad(indent));
                sb.append("if (").append(resolvedMatchVar).append(" == ").append(wrapSwitchCaseValue(val)).append(") {\n");
                sb.append(compileActions(c.getJSONArray("actions"), indent + 1, varContext));
                sb.append(pad(indent)).append("}");
                hasCase = true;
            }
        }
        JSONArray defaults = b.getJSONArray("defaultActions");
        if (defaults != null && !defaults.isEmpty()) {
            if (hasCase) sb.append(" else {\n");
            else sb.append(pad(indent)).append("if (true) {\n");
            sb.append(compileActions(defaults, indent + 1, varContext));
            sb.append(pad(indent)).append("}");
        }
        return sb.toString();
    }

    /**
     * 按稳定函数 ID 编译受管调用。旧版参数有引用信息时解析变量，否则按字面量处理。
     *
     * @param b 函数身份、实参及可选赋值目标
     * @param indent 当前缩进层级
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 函数调用或附带结果同步的赋值语句
     */
    private static String compileFuncCall(JSONObject b, int indent, VarContext varContext) {
        if (b.containsKey("functionCode") || b.containsKey("functionId")) {
            String functionCode = b.getString("functionCode");
            boolean managedReference = b.get("functionId") != null;
            if (!managedReference && empty(functionCode)) return "";
            JSONArray operands = b.getJSONArray("args");
            String call;
            if (managedReference) {
                JSONObject operand = new JSONObject();
                operand.put("kind", "FUNCTION"); operand.put("functionId", b.get("functionId"));
                operand.put("functionCode", functionCode); operand.put("args", operands);
                JSONObject selected = b.getJSONObject("callOperand");
                if (selected != null) {
                    if (!"FUNCTION".equals(selected.getString("kind"))
                            || !b.getLong("functionId").equals(selected.getLong("functionId"))
                            || OperandVersion.fixedVersionId(selected)==null)
                        throw new IllegalArgumentException("函数动作与指定函数版本不一致");
                    operand.put("versionMode","FIXED");
                    operand.put("versionId",selected.get("versionId"));
                    operand.put("versionSource",selected.get("versionSource"));
                }
                call = OperandCompiler.compile(operand, varContext);
            } else {
                // 旧版未携带资源ID的调用保留原协议；受管调用统一走 OperandCompiler。
                StringBuilder args = new StringBuilder();
                if (operands != null) {
                    for (int i = 0; i < operands.size(); i++) {
                        if (i > 0) args.append(", ");
                        args.append(OperandCompiler.compile(operands.getJSONObject(i), varContext));
                    }
                }
                call = functionCode + "(" + args + ")";
            }
            JSONObject targetOperand = b.getJSONObject("targetOperand");
            String target = targetOperand == null ? "" : OperandCompiler.compile(targetOperand, varContext);
            return empty(target) ? pad(indent) + call : appendRuntimeSync(pad(indent) + target + " = " + call, target, indent);
        }
        String funcName = b.getString("funcName");
        if (empty(funcName)) return "";
        JSONArray args = b.getJSONArray("args");
        JSONArray argRefs = b.getJSONArray("_argRefs");
        StringBuilder ab = new StringBuilder();
        if (args != null) {
            for (int i = 0; i < args.size(); i++) {
                if (i > 0) ab.append(", ");
                String arg = args.getString(i);
                JSONObject ref = argRefs != null && i < argRefs.size() ? argRefs.getJSONObject(i) : null;
                if (ref != null) {
                    Long argVarId = fieldVarId(ref, "arg");
                    String argRefType = fieldRefType(ref, "arg");
                    ab.append(resolveVar(argVarId, argRefType, arg, varContext));
                } else {
                    ab.append(ActionOperandCompiler.compileLiteral(arg));
                }
            }
        }
        String call = funcName + "(" + ab + ")";
        String target = b.getString("target");
        Long targetVarId = fieldVarId(b, "target");
        String targetRefType = fieldRefType(b, "target");
        if (empty(target)) {
            return pad(indent) + call;
        }
        String resolvedTarget = resolveVar(targetVarId, targetRefType, target, varContext);
        return appendRuntimeSync(pad(indent) + resolvedTarget + " = " + call, resolvedTarget, indent);
    }

    /**
     * 对集合操作数或旧版集合表达式生成遍历，并递归编译循环体。
     *
     * @param b 循环变量、集合和嵌套动作
     * @param indent 当前缩进层级
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 循环脚本，变量或集合缺失时为空串
     */
    private static String compileForeach(JSONObject b, int indent, VarContext varContext) {
        if (b.getJSONObject("listOperand") != null) {
            String itemVar = b.getString("itemVar");
            String list = OperandCompiler.compile(b.getJSONObject("listOperand"), varContext);
            if (empty(itemVar) || empty(list)) return "";
            StringBuilder code = new StringBuilder(pad(indent)).append("for (").append(itemVar).append(" : ").append(list).append(") {\n");
            code.append(compileActions(b.getJSONArray("actions"), indent + 1, varContext));
            return code.append(pad(indent)).append("}").toString();
        }
        String itemVar = b.getString("itemVar");
        String listExpr = b.getString("listExpr");
        if (empty(itemVar) || empty(listExpr)) return "";
        Long varId = b.containsKey("_varId") ? b.getLong("_varId") : null;
        String refType = b.getString("_refType");
        StringBuilder sb = new StringBuilder();
        sb.append(pad(indent)).append("for (").append(resolveVar(varId, refType, itemVar, varContext)).append(" : ").append(listExpr).append(") {\n");
        sb.append(compileActions(b.getJSONArray("actions"), indent + 1, varContext));
        sb.append(pad(indent)).append("}");
        return sb.toString();
    }

    /**
     * 编译条件赋值，区间和集合条件沿用公共校验逻辑。
     *
     * @param b 条件、两种取值和赋值目标
     * @param indent 当前缩进层级
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 三元表达式赋值及运行时同步语句
     */
    private static String compileTernary(JSONObject b, int indent, VarContext varContext) {
        boolean structuredCondition = b.containsKey("leftOperand") || b.containsKey("rightOperand") || b.containsKey("operator");
        String conditionOperator = b.getString(structuredCondition ? "operator" : "condOp");
        String checkedCondition = null;
        if (ConditionExpressionBuilder.isRangeOperator(conditionOperator) || ConditionOperandCompiler.typedCollection(b) != null) {
            checkedCondition = structuredCondition
                    ? buildOperandCondition(b.getJSONObject("leftOperand"), conditionOperator, b.getJSONObject("rightOperand"), varContext)
                    : ConditionExpressionBuilder.build(resolveVar(fieldVarId(b, "condVar"), fieldRefType(b, "condVar"), b.getString("condVar"), varContext),
                            b.getString("condVarType"), conditionOperator, b.getString("condValue"), false);
        }
        if (b.getJSONObject("targetOperand") != null) {
            String target = OperandCompiler.compile(b.getJSONObject("targetOperand"), varContext);
            String condition = checkedCondition != null ? checkedCondition : buildOperandCondition(b.getJSONObject("leftOperand"), b.getString("operator"), b.getJSONObject("rightOperand"), varContext);
            String trueValue = OperandCompiler.compile(b.getJSONObject("trueOperand"), varContext);
            String falseValue = OperandCompiler.compile(b.getJSONObject("falseOperand"), varContext);
            if (empty(target) || empty(trueValue) || empty(falseValue)) return "";
            return appendRuntimeSync(pad(indent) + target + " = " + condition + " ? " + trueValue + " : " + falseValue, target, indent);
        }
        String target = b.getString("target");
        String condVar = b.getString("condVar");
        if (empty(target) || empty(condVar)) return "";
        Long targetVarId = fieldVarId(b, "target");
        String targetRefType = fieldRefType(b, "target");
        Long condVarId = fieldVarId(b, "condVar");
        String condRefType = fieldRefType(b, "condVar");
        String op = b.getString("condOp");
        if (empty(op)) op = "==";
        String cond = checkedCondition != null ? checkedCondition : ConditionExpressionBuilder.build(resolveVar(condVarId, condRefType, condVar, varContext),
                b.getString("condVarType"), op, b.getString("condValue"), false);
        String tv = b.getString("trueValue");
        String fv = b.getString("falseValue");
        String resolvedTarget = resolveVar(targetVarId, targetRefType, target, varContext);
        return appendRuntimeSync(pad(indent) + resolvedTarget + " = " + cond + " ? " + (empty(tv) ? "\"\"" : tv) + " : " + (empty(fv) ? "\"\"" : fv), resolvedTarget, indent);
    }

    /**
     * 将集合成员判断编译为条件赋值，兼容旧版缺省的布尔结果。
     *
     * @param b 待检查值、候选集合及命中和未命中结果
     * @param indent 当前缩进层级
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 成员判断赋值及同步语句
     */
    private static String compileInCheck(JSONObject b, int indent, VarContext varContext) {
        if (b.getJSONObject("targetOperand") != null) {
            String target = OperandCompiler.compile(b.getJSONObject("targetOperand"), varContext);
            String check = OperandCompiler.compile(b.getJSONObject("checkOperand"), varContext);
            String trueValue = OperandCompiler.compile(b.getJSONObject("trueOperand"), varContext);
            String falseValue = OperandCompiler.compile(b.getJSONObject("falseOperand"), varContext);
            if (empty(target) || empty(check) || empty(trueValue) || empty(falseValue)) return "";
            StringBuilder values = new StringBuilder();
            JSONArray operands = b.getJSONArray("inOperands");
            if (operands != null) {
                for (int i = 0; i < operands.size(); i++) {
                    String value = OperandCompiler.compile(operands.getJSONObject(i), varContext);
                    if (empty(value)) continue;
                    if (values.length() > 0) values.append(", ");
                    values.append(value);
                }
            }
            return appendRuntimeSync(pad(indent) + target + " = " + check + " in [" + values + "] ? " + trueValue + " : " + falseValue, target, indent);
        }
        String target = b.getString("target");
        String checkVar = b.getString("checkVar");
        if (empty(target) || empty(checkVar)) return "";
        Long targetVarId = fieldVarId(b, "target");
        String targetRefType = fieldRefType(b, "target");
        Long checkVarId = fieldVarId(b, "checkVar");
        String checkRefType = fieldRefType(b, "checkVar");
        JSONArray vals = b.getJSONArray("inValues");
        StringBuilder vb = new StringBuilder();
        if (vals != null) {
            for (int i = 0; i < vals.size(); i++) {
                String v = vals.getString(i);
                if (v != null && !v.trim().isEmpty()) {
                    if (vb.length() > 0) vb.append(", ");
                    vb.append(wrapValue(v));
                }
            }
        }
        String tv = b.getString("trueValue");
        String fv = b.getString("falseValue");
        String resolvedTarget = resolveVar(targetVarId, targetRefType, target, varContext);
        return appendRuntimeSync(pad(indent) + resolvedTarget + " = " + resolveVar(checkVarId, checkRefType, checkVar, varContext) + " in [" + vb + "] ? " + (empty(tv) ? "true" : tv) + " : " + (empty(fv) ? "false" : fv), resolvedTarget, indent);
    }

    /**
     * 按原顺序拼接静态文本与插值表达式，转义后赋给目标。
     *
     * @param b 模板片段与赋值目标
     * @param indent 当前缩进层级
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 模板字符串赋值和同步语句
     */
    private static String compileTemplateStr(JSONObject b, int indent, VarContext varContext) {
        if (b.getJSONObject("targetOperand") != null) {
            String target = OperandCompiler.compile(b.getJSONObject("targetOperand"), varContext);
            JSONArray parts = b.getJSONArray("parts");
            if (empty(target) || parts == null || parts.isEmpty()) return "";
            StringBuilder content = new StringBuilder();
            for (int i = 0; i < parts.size(); i++) {
                JSONObject part = parts.getJSONObject(i);
                JSONObject operand = part.getJSONObject("operand");
                if ("expr".equals(part.getString("type"))) content.append("${").append(OperandCompiler.compile(operand, varContext)).append("}");
                else if (operand != null && operand.get("value") != null) content.append(operand.getString("value"));
            }
            return appendRuntimeSync(pad(indent) + target + " = " + quoteString(content.toString()), target, indent);
        }
        String target = b.getString("target");
        JSONArray parts = b.getJSONArray("parts");
        if (empty(target) || parts == null || parts.isEmpty()) return "";
        Long targetVarId = fieldVarId(b, "target");
        String targetRefType = fieldRefType(b, "target");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            JSONObject p = parts.getJSONObject(i);
            if ("expr".equals(p.getString("type"))) sb.append("${").append(p.getString("content")).append("}");
            else sb.append(p.getString("content"));
        }
        String resolvedTarget = resolveVar(targetVarId, targetRefType, target, varContext);
        return appendRuntimeSync(pad(indent) + resolvedTarget + " = \"" + sb.toString().replace("\\", "\\\\").replace("\"", "\\\"") + "\"", resolvedTarget, indent);
    }

    /**
     * 按规则 ID 和版本策略生成子规则调用。禁用输出映射时忽略遗留的目标和字段配置。
     *
     * @param b 含规则 ID、版本绑定和可选输出映射的动作
     * @param indent 当前缩进层级
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 子规则调用及可选的输出赋值脚本
     * @throws IllegalArgumentException 规则 ID 缺失或版本策略与绑定不一致
     */
    private static String compileRuleCall(JSONObject b, int indent, VarContext varContext) {
        Long ruleId = b.getLong("ruleId");
        if (ruleId == null) {
            throw new IllegalArgumentException("规则调用缺少 ruleId");
        }
        String outputField = b.getString("outputField");
        boolean outputMappingEnabled = b.containsKey("enableOutputMapping")
                ? Boolean.TRUE.equals(b.getBoolean("enableOutputMapping"))
                : !empty(outputField) || b.getJSONObject("targetOperand") != null || !empty(b.getString("target"));
        if (!outputMappingEnabled) {
            outputField = null;
        }
        String mode = b.getString("versionMode");
        if (mode != null && !"LATEST".equals(mode) && !"FIXED".equals(mode)) throw new IllegalArgumentException("未知规则版本策略");
        boolean fixed = "FIXED".equals(mode);
        Long bindingId = b.getLong("versionBindingId");
        if (fixed && (bindingId == null || bindingId <= 0)) throw new IllegalArgumentException("指定版本缺少稳定绑定 ID");
        if (!fixed && bindingId != null) throw new IllegalArgumentException("最新版引用不能携带指定版本绑定");
        String call = fixed ? (empty(outputField)
                ? "executeRuleVersionById(" + quoteString(String.valueOf(ruleId)) + ", " + quoteString(String.valueOf(bindingId)) + ")"
                : "executeRuleVersionFieldById(" + quoteString(String.valueOf(ruleId)) + ", " + quoteString(String.valueOf(bindingId)) + ", " + quoteString(outputField) + ")") : empty(outputField)
                ? "executeRuleById(" + quoteString(String.valueOf(ruleId)) + ")"
                : "executeRuleFieldById(" + quoteString(String.valueOf(ruleId)) + ", " + quoteString(outputField) + ")";
        String target = outputMappingEnabled && b.getJSONObject("targetOperand") != null
                ? OperandCompiler.compile(b.getJSONObject("targetOperand"), varContext)
                : (outputMappingEnabled ? b.getString("target") : null);
        if (empty(target)) {
            return pad(indent) + call;
        }
        Long targetVarId = fieldVarId(b, "target");
        String targetRefType = fieldRefType(b, "target");
        String resolvedTarget = resolveVar(targetVarId, targetRefType, target, varContext);
        return appendRuntimeSync(pad(indent) + resolvedTarget + " = " + call, resolvedTarget, indent);
    }

    /**
     * 递归生成分支或循环体，跳过无内容的动作。
     *
     * @param actions 嵌套动作数组
     * @param indent 子动作缩进层级
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 每个有效动作以换行结束的脚本
     */
    private static String compileActions(JSONArray actions, int indent, VarContext varContext) {
        if (actions == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < actions.size(); i++) {
            String code = compileBlock(actions.getJSONObject(i), indent, varContext);
            if (code != null && !code.isEmpty()) {
                sb.append(code).append("\n");
            }
        }
        return sb.toString();
    }

    /**
     * 生成分支判断，优先解析结构化左右操作数，旧字段默认使用等值比较。
     *
     * @param branch 单个条件分支
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 可放入 if 的布尔表达式
     */
    private static String buildCond(JSONObject branch, VarContext varContext) {
        if (branch.getJSONObject("leftOperand") != null) {
            return buildOperandCondition(branch.getJSONObject("leftOperand"), branch.getString("operator"), branch.getJSONObject("rightOperand"), varContext);
        }
        Long varId = fieldVarId(branch, "condVar");
        String refType = fieldRefType(branch, "condVar");
        String v = branch.getString("condVar");
        if (ConditionExpressionBuilder.isRangeOperator(branch.getString("condOp"))) {
            return ConditionExpressionBuilder.build(resolveVar(varId, refType, v, varContext), branch.getString("condVarType"),
                    branch.getString("condOp"), branch.getString("condValue"), false);
        }
        if (empty(v)) return "true";
        String op = branch.getString("condOp");
        if (empty(op)) op = "==";
        return ConditionExpressionBuilder.build(resolveVar(varId, refType, v, varContext),
                branch.getString("condVarType"), op, branch.getString("condValue"), false);
    }

    /**
     * 优先读取字段专属 ID，旧版动作回退到块级 _varId。
     *
     * @param block 动作或参数引用对象
     * @param field 目标、条件、匹配等字段角色
     * @return 引用资源 ID，未提供时为 null
     */
    private static Long fieldVarId(JSONObject block, String field) {
        String key = fieldIdKey(field);
        if (key != null && block.containsKey(key)) {
            return block.getLong(key);
        }
        return block.containsKey("_varId") ? block.getLong("_varId") : null;
    }

    /**
     * 读取字段专属引用类型，缺省时兼容块级 _refType。
     *
     * @param block 动作或参数引用对象
     * @param field 需解析的字段角色
     * @return 用于区分同 ID 不同资源的引用类型
     */
    private static String fieldRefType(JSONObject block, String field) {
        String key = fieldRefTypeKey(field);
        String refType = key == null ? null : block.getString(key);
        return empty(refType) ? block.getString("_refType") : refType;
    }

    /**
     * 根据动作字段角色查找存储引用 ID 的属性。
     *
     * @param field 动作字段角色
     * @return 字段专属的 ID 键，未知角色返回 null
     */
    private static String fieldIdKey(String field) {
        if ("target".equals(field)) return "_targetVarId";
        if ("condVar".equals(field)) return "_condVarId";
        if ("matchVar".equals(field)) return "_matchVarId";
        if ("checkVar".equals(field)) return "_checkVarId";
        if ("arg".equals(field)) return "_varId";
        return null;
    }

    /**
     * 根据动作字段角色查找存储引用类型的属性。
     *
     * @param field 动作字段角色
     * @return 字段专属的类型键，未知角色返回 null
     */
    private static String fieldRefTypeKey(String field) {
        if ("target".equals(field)) return "_targetRefType";
        if ("condVar".equals(field)) return "_condVarRefType";
        if ("matchVar".equals(field)) return "_matchVarRefType";
        if ("checkVar".equals(field)) return "_checkVarRefType";
        if ("arg".equals(field)) return "_refType";
        return null;
    }

    /**
     * 通过 VarContext 解析脚本变量名。
     * 受管引用必须通过 ID + ref_type 精确解析；无身份字段的局部标识符保持原样。
     *
     * @param varId 引用资源主键
     * @param varCode 原始编码或局部标识符
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 解析出的脚本变量名
     */
    private static String resolveVar(Long varId, String varCode, VarContext varContext) {
        return resolveVar(varId, null, varCode, varContext);
    }

    /**
     * 校验受管引用是否具备解析上下文，再按类型和 ID 定位目标。
     *
     * @param varId 字段或资源主键
     * @param refType 引用类型
     * @param varCode 原始编码或局部标识符
     * @param varContext 本次编译的变量上下文
     * @return 解析后的脚本名或局部标识符
     * @throws IllegalArgumentException 受管引用缺少上下文或无法解析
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
     * 兼容旧版集合候选项，保留数字、标识符和表达式，对普通文本转义加引号。
     *
     * @param val 设计器保存的候选值
     * @return 可写入集合的脚本片段
     */
    private static String wrapValue(String val) {
        if (val == null || val.isEmpty()) return "\"\"";
        String s = val.trim();
        if ("true".equals(s) || "false".equals(s) || "null".equals(s)) return s;
        try { Double.parseDouble(s); return s; } catch (NumberFormatException ignored) {}
        if (s.matches("[a-zA-Z_]\\w*(\\.\\w+)*")) return s;
        if (s.startsWith("\"") || s.startsWith("'")) return s;
        if (s.matches(".*[+\\-*/()><=!&|,\\[\\]{}].*")) return s;
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /**
     * 使用动作编译器统一的字符串转义规则。
     *
     * @param value 未经转义的原文
     * @return 带双引号的字符串字面量
     */
    private static String quoteString(String value) {
        return ActionOperandCompiler.quoteString(value);
    }

    /**
     * 在嵌套字段赋值前补齐空父对象，赋值后直接读取目标同步运行时，避免再次求值。
     *
     * @param code 已生成的赋值语句
     * @param resolvedTarget 解析后的目标字段路径
     * @param indent 当前缩进层级
     * @return 含容器初始化和运行时写入的完整脚本
     */
    private static String appendRuntimeSync(String code, String resolvedTarget, int indent) {
        if (empty(code) || empty(resolvedTarget)) {
            return code;
        }
        StringBuilder containers = new StringBuilder();
        if (resolvedTarget.matches("[\\p{L}_$][\\p{L}\\p{N}_$]*(\\.[\\p{L}_$][\\p{L}\\p{N}_$]*)+")) {
            for (int dot = resolvedTarget.indexOf('.'); dot >= 0; dot = resolvedTarget.indexOf('.', dot + 1)) {
                String parent = resolvedTarget.substring(0, dot);
                containers.append(pad(indent)).append("if (").append(parent).append(" == null) {\n")
                        .append(pad(indent + 1)).append(parent).append(" = jsonParse(\"{}\");\n")
                        .append(pad(indent + 1)).append("setRuntimeValue(").append(quoteString(parent))
                        .append(", ").append(parent).append(");\n")
                        .append(pad(indent)).append("}\n");
            }
        }
        return containers + code + "\n" + pad(indent) + "setRuntimeValue("
                + quoteString(resolvedTarget) + ", " + resolvedTarget + ")";
    }

    /**
     * 仅在开启舍入且小数位数非负时追加 roundScale，默认采用 HALF_UP。
     *
     * @param code 接收舍入语句的赋值脚本
     * @param block 包含精度和模式的动作配置
     * @param target 已完成赋值的目标脚本名
     * @param indent 当前缩进层级
     */
    private static void appendRounding(StringBuilder code, JSONObject block, String target, int indent) {
        if (!Boolean.TRUE.equals(block.getBoolean("enableRounding"))) return;
        Integer decimalPlaces = block.getInteger("decimalPlaces");
        if (decimalPlaces == null || decimalPlaces < 0) return;
        String roundingMode = block.getString("roundingMode");
        if (empty(roundingMode)) roundingMode = "HALF_UP";
        code.append("\n").append(pad(indent)).append(target).append(" = roundScale(")
                .append(target).append(", ").append(decimalPlaces).append(", ")
                .append(quoteString(roundingMode)).append(")");
    }

    /**
     * 将分支中的左右操作数组装为统一条件叶子，复用模型间的比较规则。
     *
     * @param leftOperand 左侧操作数
     * @param operator 比较运算符
     * @param rightOperand 右侧操作数
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 条件表达式脚本
     */
    private static String buildOperandCondition(JSONObject leftOperand, String operator,
                                                 JSONObject rightOperand, VarContext varContext) {
        JSONObject leaf = new JSONObject();
        leaf.put("leftOperand", leftOperand);
        leaf.put("operator", operator);
        leaf.put("rightOperand", rightOperand);
        return ConditionOperandCompiler.compile(leaf, varContext);
    }

    /**
     * 依次比较结构化匹配值与候选操作数，递归编译首个命中分支及可选默认动作。
     *
     * @param block 含 matchOperand 和 cases 的动作
     * @param indent 当前缩进层级
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 多分支判断脚本
     */
    private static String compileOperandSwitchBlock(JSONObject block, int indent, VarContext varContext) {
        String match = OperandCompiler.compile(block.getJSONObject("matchOperand"), varContext);
        if (empty(match)) return "";
        StringBuilder code = new StringBuilder();
        boolean hasCase = false;
        JSONArray cases = block.getJSONArray("cases");
        if (cases != null) {
            for (int i = 0; i < cases.size(); i++) {
                JSONObject item = cases.getJSONObject(i);
                String value = OperandCompiler.compile(item.getJSONObject("valueOperand"), varContext);
                if (empty(value)) continue;
                code.append(hasCase ? " else " : pad(indent)).append("if (").append(match).append(" == ").append(value).append(") {\n");
                code.append(compileActions(item.getJSONArray("actions"), indent + 1, varContext));
                code.append(pad(indent)).append("}");
                hasCase = true;
            }
        }
        JSONArray defaults = block.getJSONArray("defaultActions");
        if (defaults != null && !defaults.isEmpty()) {
            code.append(hasCase ? " else {\n" : pad(indent) + "if (true) {\n");
            code.append(compileActions(defaults, indent + 1, varContext));
            code.append(pad(indent)).append("}");
        }
        return code.toString();
    }

    /**
     * 检查可选动作字段是否缺失。
     *
     * @param s 字段文本
     * @return 为 null 或仅有空白时为 true
     */
    private static boolean empty(String s) { return s == null || s.trim().isEmpty(); }

    /**
     * 编译旧版匹配常量，保留数字、布尔、null 和已加引号的值。
     *
     * @param val 候选项原文
     * @return 用于等值比较的字面量
     */
    private static String wrapSwitchCaseValue(String val) {
        if (val == null || val.isEmpty()) return "\"\"";
        String s = val.trim();
        if ("true".equals(s) || "false".equals(s) || "null".equals(s)) return s;
        try { Double.parseDouble(s); return s; } catch (NumberFormatException ignored) {}
        if (s.startsWith("\"") || s.startsWith("'")) return s;
        return quoteString(s);
    }

    /**
     * 为嵌套动作生成统一行首缩进。
     *
     * @param indent 当前缩进层级
     * @return 每层四个空格的缩进串
     */
    private static String pad(int indent) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < indent; i++) sb.append("    ");
        return sb.toString();
    }
}
