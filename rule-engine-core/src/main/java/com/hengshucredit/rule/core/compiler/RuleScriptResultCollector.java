package com.hengshucredit.rule.core.compiler;

import java.util.Collection;
import java.util.LinkedHashSet;

/**
 * 将「多路赋值」场景的脚本包装为统一返回值：QLExpress 默认只返回最后一条表达式的值，
 * 通过前置 null 初始化 + 末尾 JSON 对象字面量（映射为 Map）汇总，使调用方一次拿到全部输出变量。
 */
public final class RuleScriptResultCollector {

    private RuleScriptResultCollector() {
    }

    /**
     * 在脚本最前面插入输出变量的 null 初始化，避免未命中分支时变量未定义而无法构建返回 Map。
     *
     * <p>对于嵌套属性（如 {@code user.address.city}）：
     * 1. 先按层级顺序初始化所有父对象（{@code user = {}，user.address = {}}），
     *    这样子属性在访问时不会触发 QLExpress 的 NULL_FIELD_ACCESS
     * 2. 最后初始化字段本身（{@code user.address.city = null}）
     *
     * @param script   已生成的脚本正文
     * @param varCodes 需要参与返回的变量名（去重、忽略空串）
     */
    public static void prependOutputNullInits(StringBuilder script, Collection<String> varCodes) {
        LinkedHashSet<String> uniq = uniqueNonEmpty(varCodes);
        if (uniq.isEmpty()) {
            return;
        }
        StringBuilder head = new StringBuilder();
        appendMissingParents(head, uniq);
        for (String code : uniq) {
            head.append(code).append(" = null\n");
        }
        script.insert(0, head);
    }

    /** 决策表的输入可能同时是动作目标，只在结果 Map 中预留未命中的空值。 */
    static void appendDecisionTableOutputInit(StringBuilder script, String outputMap, Collection<String> varCodes) {
        appendMissingParents(script, varCodes);
        script.append("Map ").append(outputMap).append(" = {");
        java.util.StringJoiner entries = new java.util.StringJoiner(", ");
        for (String code : varCodes) entries.add(ActionOperandCompiler.quoteString(code) + ": null");
        script.append(entries).append("};\n");
    }

    private static void appendMissingParents(StringBuilder head, Collection<String> codes) {
        // 收集需要初始化的父对象路径（去重、保持插入顺序）。父对象可能已经是输入对象，
        // 只能在为空时创建，不能直接赋值为空对象覆盖调用方数据。
        LinkedHashSet<String> parentInitSet = new LinkedHashSet<>();
        for (String code : codes) {
            if (code.contains(".")) {
                // 提取父路径，如 "user.address.city" → 需要初始化 "user" 和 "user.address"
                String parent = code.substring(0, code.lastIndexOf('.'));
                String[] parts = parent.split("\\.");
                StringBuilder sb = new StringBuilder();
                for (String part : parts) {
                    if (sb.length() > 0) sb.append(".");
                    sb.append(part);
                    parentInitSet.add(sb.toString());
                }
            }
        }
        // 先按层级初始化缺失父对象，并同步回运行时上下文。
        for (String p : parentInitSet) {
            head.append("if (").append(p).append(" == null) {\n")
                    .append("    ").append(p).append(" = jsonParse(\"{}\");\n")
                    .append("    setRuntimeValue(\"").append(escapeJsonKeyForMapLiteral(p))
                    .append("\", ").append(p).append(");\n")
                    .append("}\n");
        }
    }

    /**
     * 将列出的变量以 QLExpress 支持的 JSON 对象字面量形式赋给 _result，并以 _result 作为脚本最终表达式返回值
     *（键名与变量名一致，顺序与 varCodes 首次出现顺序一致）。
     *
     * @param script   脚本正文
     * @param varCodes 输出变量名（顺序保留，去重）
     */
    public static void appendResultMapReturn(StringBuilder script, Collection<String> varCodes) {
        LinkedHashSet<String> uniq = uniqueNonEmpty(varCodes);
        if (uniq.isEmpty()) {
            return;
        }
        script.append("\n");
        appendResultMapAssignment(script, uniq);
        script.append("_result\n");
    }

    public static void appendResultMapAssignment(StringBuilder script, Collection<String> varCodes) {
        appendResultMapAssignment(script, varCodes, null);
    }

    static void appendResultMapAssignment(StringBuilder script, Collection<String> varCodes, String outputMap) {
        LinkedHashSet<String> uniq = uniqueNonEmpty(varCodes);
        script.append("_result = {");
        boolean first = true;
        for (String code : uniq) {
            if (!first) {
                script.append(", ");
            }
            first = false;
            String key = ActionOperandCompiler.quoteString(code);
            script.append(key).append(": ");
            if (outputMap == null) script.append(code);
            else script.append(outputMap).append("[").append(key).append("]");
        }
        script.append("}\n");
    }

    /**
     * 将键名转义后嵌入 JSON 对象字面量的双引号键中，避免反斜杠或引号破坏 QLExpress 语法。
     */
    private static String escapeJsonKeyForMapLiteral(String key) {
        if (key == null) {
            return "";
        }
        return key.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * 从集合中提取非空、去重后的变量名，并保持首次出现顺序。
     */
    private static LinkedHashSet<String> uniqueNonEmpty(Collection<String> varCodes) {
        LinkedHashSet<String> uniq = new LinkedHashSet<>();
        if (varCodes == null) {
            return uniq;
        }
        for (String code : varCodes) {
            if (code != null && !code.trim().isEmpty()) {
                uniq.add(code.trim());
            }
        }
        return uniq;
    }
}
