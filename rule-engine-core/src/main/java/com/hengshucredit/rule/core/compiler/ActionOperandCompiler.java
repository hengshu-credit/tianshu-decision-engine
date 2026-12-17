package com.hengshucredit.rule.core.compiler;

/**
 * 动作值操作数编译器。
 * 未携带显式引用元数据的函数参数属于字面量，禁止仅因内容形似标识符而当作变量。
 */
final class ActionOperandCompiler {

    /**
     * 限制实例化，动作字面量统一通过静态入口编码。
     */
    private ActionOperandCompiler() {
    }

    /**
     * 编译未显式引用变量的实参，形似变量名的文本仍按字符串处理。
     *
     * @param value 设计器中的原始实参
     * @return 数字、布尔、null 或带引号的字符串
     */
    static String compileLiteral(String value) {
        String text = value == null ? "" : value.trim();
        if ("true".equals(text) || "false".equals(text) || "null".equals(text) || isNumber(text)) {
            return text;
        }
        if (isQuoted(text)) {
            return text;
        }
        return quoteString(text);
    }

    /**
     * 转义反斜杠和双引号后生成双引号字面量。
     *
     * @param value 原始文本，null 按空串处理
     * @return 可嵌入脚本的字符串常量
     */
    static String quoteString(String value) {
        return "\"" + (value == null ? "" : value)
                .replace("\\", "\\\\")
                .replace("\"", "\\\"") + "\"";
    }

    /**
     * 判断实参是否能直接写为十进制数。
     *
     * @param value 待解析的文本
     * @return BigDecimal 可以解析时为 true
     */
    private static boolean isNumber(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        try {
            new java.math.BigDecimal(value);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * 识别调用方已提供的成对引号，避免再次包裹。
     *
     * @param value 实参文本
     * @return 两端同为单引号或双引号时为 true
     */
    private static boolean isQuoted(String value) {
        if (value == null || value.length() < 2) {
            return false;
        }
        return (value.startsWith("\"") && value.endsWith("\""))
                || (value.startsWith("'") && value.endsWith("'"));
    }
}
