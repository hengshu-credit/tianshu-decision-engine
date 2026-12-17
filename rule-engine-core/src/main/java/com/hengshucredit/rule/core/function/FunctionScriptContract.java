package com.hengshucredit.rule.core.function;

import com.hengshucredit.rule.core.engine.QLExpressEngineFactory;

import java.util.List;
import java.util.regex.Pattern;

/** 共享 SCRIPT 函数声明校验，保证保存、编译和运行使用同一参数协议。 */
public final class FunctionScriptContract {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /**
     * 限制实例化，脚本函数的定义和验证共用声明生成逻辑。
     */
    private FunctionScriptContract() { }

    /**
     * 在生成脚本声明前校验函数名，首字符须为英文字母或下划线。
     *
     * @param value 用户配置的函数编码
     * @return 去除首尾空白的合法标识符
     * @throws IllegalArgumentException 编码缺失或不符合标识符规则
     */
    public static String requireIdentifier(String value) {
        if (value == null || !IDENTIFIER.matcher(value.trim()).matches()) {
            throw new IllegalArgumentException("函数编码不是合法标识符: " + value);
        }
        return value.trim();
    }

    /**
     * 校验脚本、函数编码和参数定义，但不执行用户脚本。
     *
     * @param functionCode 脚本函数编码
     * @param script 待检查的函数体
     * @param paramsJson 按顺序声明形参的 JSON 数组
     */
    public static void validate(String functionCode, String script, String paramsJson) {
        QLExpressEngineFactory.getInstance().parseToSerializableCache(declaration(functionCode, script, paramsJson));
    }

    /**
     * 将校验后的函数名、形参名和脚本正文组装为 QL 函数声明。
     *
     * @param functionCode 函数编码
     * @param script 非空函数体
     * @param paramsJson 有序参数声明 JSON
     * @return 可交给引擎解析的完整函数定义
     */
    public static String declaration(String functionCode, String script, String paramsJson) {
        String code = requireIdentifier(functionCode);
        if (script == null || script.trim().isEmpty()) {
            throw new IllegalArgumentException("SCRIPT 函数实现脚本不能为空");
        }
        List<String> parameters = FunctionParameterContract.names(paramsJson);
        return new StringBuilder("function ")
                .append(code).append('(').append(String.join(", ", parameters)).append(") {\n")
                .append(script.trim()).append("\n}").toString();
    }
}
