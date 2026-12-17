package com.hengshucredit.rule.core.compiler;

import java.util.Collection;
import java.util.LinkedHashSet;

/**
 * 将「多路赋值」场景的脚本包装为统一返回值：QLExpress 默认只返回最后一条表达式的值，
 * 通过前置 null 初始化 + 末尾 JSON 对象字面量（映射为 Map）汇总，使调用方一次拿到全部输出变量。
 */
public final class RuleScriptResultCollector {

    /**
     * 限制实例化，脚本输出准备与组装由静态方法完成。
     */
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

    /**
     * 决策表的输入可能同时是动作目标，只在结果 Map 中预留未命中的空值。
     *
     * @param script 接收生成代码的脚本缓冲区
     * @param outputMap 暂存本表命中结果的映射变量名
     * @param varCodes 需要在映射中预留的全部输出名
     */
    static void appendDecisionTableOutputInit(StringBuilder script, String outputMap, Collection<String> varCodes) {
        appendMissingParents(script, varCodes);
        script.append("Map ").append(outputMap).append(" = {");
        java.util.StringJoiner entries = new java.util.StringJoiner(", ");
        for (String code : varCodes) entries.add(ActionOperandCompiler.quoteString(code) + ": null");
        script.append(entries).append("};\n");
    }

    /**
     * 按父路径层级补齐缺少的容器并同步运行时，避免覆盖已有输入中的同级字段。
     *
     * @param head 接收初始化代码的脚本头部
     * @param codes 可能包含点分路径的输出名集合
     */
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

    /**
     * 把当前字段值赋给 _result，调用方可继续追加显式返回或其他控制语句。
     *
     * @param script 接收生成代码的脚本缓冲区
     * @param varCodes 待返回的字段名
     */
    public static void appendResultMapAssignment(StringBuilder script, Collection<String> varCodes) {
        appendResultMapAssignment(script, varCodes, null);
    }

    /**
     * 按首次出现顺序生成结果映射，决策表从独立映射中读取实际命中值。
     *
     * @param script 接收生成代码的脚本缓冲区
     * @param varCodes 待返回的字段名
     * @param outputMap 临时输出映射名，传 null 时直接取字段当前值
     */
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
     *
     * @param key 待写入的字段路径
     * @return 未加外围引号的转义文本，null 按空串处理
     */
    private static String escapeJsonKeyForMapLiteral(String key) {
        if (key == null) {
            return "";
        }
        return key.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * 从集合中提取非空、去重后的变量名，并保持首次出现顺序。
     *
     * @param varCodes 可能含空白和重复项的字段名集合
     * @return 去除首尾空白后的有序唯一字段名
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
