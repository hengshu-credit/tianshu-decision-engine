package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSONObject;

/** 将来源状态操作符编译为严格按 refType + refId 查询 sidecar 的函数调用。 */
final class SourceStatusExpressionBuilder {

    /**
     * 限制实例化，来源状态条件由统一入口生成。
     */
    private SourceStatusExpressionBuilder() {
    }

    /**
     * 确认来源状态查询具有稳定身份，避免仅凭可变编码定位。
     *
     * @param operand 条件左操作数
     * @return 同时提供 refId 和非空 refType 时为 true
     */
    static boolean hasStableReference(JSONObject operand) {
        return operand != null && operand.get("refId") != null && !empty(operand.getString("refType"));
    }

    /**
     * 将状态谓词编译为指定资源的维度判断，固定版本额外携带版本标识。
     *
     * @param operand 带稳定身份和可选版本的字段引用
     * @param operator 来源状态运算符
     * @return 查询本次请求来源状态的脚本调用
     * @throws IllegalArgumentException 运算符、资源身份或版本无效
     */
    static String build(JSONObject operand, String operator) {
        SourceStatusOperators.Expectation expectation = SourceStatusOperators.expectation(operator);
        if (expectation == null) {
            throw new IllegalArgumentException("不支持的来源状态操作符: " + operator);
        }
        if (!hasStableReference(operand)) {
            throw new IllegalArgumentException("来源状态判断必须使用带 refType 和 refId 的受管字段引用");
        }
        Long versionId = OperandVersion.fixedVersionId(operand);
        if (versionId != null) return com.hengshucredit.rule.core.function.ResourceVersionFunctions.STATUS + "(" + quote(operand.getString("refType")) + ", "
                + quote(String.valueOf(operand.get("refId"))) + ", " + quote(new com.hengshucredit.rule.core.engine.ResourceVersionCall(
                        operand.getString("refType"), operand.getLong("refId"), versionId, "", null, null, null, operand.getString("versionSource")).versionToken()) + ", "
                + quote(expectation.dimension) + ", " + quote(expectation.expected) + ")";
        return "sourceStatus(" + quote(operand.getString("refType")) + ", "
                + quote(String.valueOf(operand.get("refId"))) + ", "
                + quote(expectation.dimension) + ", " + quote(expectation.expected) + ")";
    }

    /**
     * 将状态参数编码为脚本字符串。
     *
     * @param value 资源标识或状态文本
     * @return 已转义并加双引号的字面量
     */
    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /**
     * 检测引用类型是否缺失。
     *
     * @param value 类型标识
     * @return 为 null 或仅含空白时为 true
     */
    private static boolean empty(String value) {
        return value == null || value.trim().isEmpty();
    }
}
