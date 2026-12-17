package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

/** 将统一 Operand JSON 编译成 QLExpress 表达式。 */
public final class OperandCompiler {

    /**
     * 限制实例化，统一操作数由静态编译入口递归处理。
     */
    private OperandCompiler() {
    }

    /**
     * 递归生成表达式片段。固定版本先生成运行时调用，普通引用按上下文解析，
     * 运算项和函数实参继续使用同一份变量上下文。
     *
     * @param operand 带 kind 的节点。普通 REFERENCE 传 refType、refId 和非空 code，FUNCTION 传 functionId 和 args
     * @param varContext 受管引用的项目映射。兼容路径传 null 时可能直接使用模型中的文本
     * @return 可嵌入条件或动作的 QL 表达式
     * @throws IllegalArgumentException 节点类型、路径、运算项或受管引用不合法
     */
    public static String compile(JSONObject operand, VarContext varContext) {
        if (operand == null) throw new IllegalArgumentException("表达式参数不能为空");
        String kind = operand.getString("kind");
        if (empty(kind)) throw new IllegalArgumentException("表达式节点类型不能为空");
        Long fixedVersionId = OperandVersion.fixedVersionId(operand);
        if (fixedVersionId != null) {
            boolean function = "FUNCTION".equals(kind);
            var call = new com.hengshucredit.rule.core.engine.ResourceVersionCall(function ? "FUNCTION" : operand.getString("refType"),
                    operand.getLong(function ? "functionId" : "refId"), fixedVersionId, operand.getString("relativePath"), null, null, null, operand.getString("versionSource"));
            String identity = ActionOperandCompiler.quoteString(String.valueOf(call.refId())) + ", "
                    + ActionOperandCompiler.quoteString(call.versionToken());
            if (!function) return com.hengshucredit.rule.core.function.ResourceVersionFunctions.VALUE + "("
                    + ActionOperandCompiler.quoteString(call.refType()) + ", " + identity + ", "
                    + ActionOperandCompiler.quoteString(call.relativePath()) + ")";
            StringBuilder expression = new StringBuilder(com.hengshucredit.rule.core.function.ResourceVersionFunctions.FUNCTION)
                    .append('(').append(identity);
            JSONArray args = operand.getJSONArray("args");
            if (args != null) for (int i = 0; i < args.size(); i++) expression.append(", ").append(compile(args.getJSONObject(i), varContext));
            return expression.append(')').toString();
        }
        if ("LITERAL".equals(kind)) {
            return compileLiteral(operand.get("value"), operand.getString("valueType"));
        }
        if ("PATH".equals(kind) || "REFERENCE".equals(kind)) {
            String code = firstText(operand.getString("code"), operand.getString("value"));
            if (empty(code)) throw new IllegalArgumentException("字段路径不能为空");
            if ("REFERENCE".equals(kind)
                    && (operand.getLong("refId") == null || empty(operand.getString("refType")))) {
                throw new IllegalArgumentException("受管字段引用缺少 ID 或引用类型");
            }
            if ("EXTERNAL_API".equalsIgnoreCase(operand.getString("refType"))) {
                String path = code;
                String relativePath = operand.getString("relativePath");
                String apiCode = operand.getString("apiCode");
                if ("PATH".equals(kind) && !empty(apiCode) && code.startsWith(apiCode + ".")) path = code.substring(apiCode.length() + 1);
                else if (!empty(relativePath)) path = relativePath.startsWith(".") || relativePath.startsWith("[") ? code + relativePath : relativePath;
                return "externalApiValue(" + operand.getLong("refId") + ", "
                        + compileLiteral(path, "STRING") + ")";
            }
            if (varContext == null) return code;
            if ("REFERENCE".equals(kind) && "CONSTANT".equalsIgnoreCase(operand.getString("refType"))) {
                return varContext.resolveConstant(operand.getLong("refId"));
            }
            String resolved = varContext.resolveVar(operand.getLong("refId"), operand.getString("refType"), code);
            String relativePath = operand.getString("relativePath");
            if (!empty(relativePath)) {
                if (!relativePath.startsWith(".") && !relativePath.startsWith("[")) {
                    throw new IllegalArgumentException("相对字段路径必须以 . 或 [ 开头");
                }
                return resolved + relativePath;
            }
            return resolved;
        }
        if ("FUNCTION".equals(kind)) {
            JSONArray args = operand.getJSONArray("args");
            int arity = args == null ? 0 : args.size();
            String functionCode = varContext != null
                    ? varContext.resolveFunction(operand.getLong("functionId"), arity)
                    : operand.getString("functionCode");
            if (empty(functionCode)) throw new IllegalArgumentException("方法编码不能为空");
            boolean managed = varContext != null && varContext.usesNativeFunctionId(operand.getLong("functionId"));
            StringBuilder result = new StringBuilder(managed
                    ? com.hengshucredit.rule.core.function.ManagedFunctionInvoker.NAME : functionCode).append('(');
            if (managed) {
                result.append(ActionOperandCompiler.quoteString(String.valueOf(operand.getLong("functionId"))));
                if (arity > 0) result.append(", ");
            }
            if (args != null) {
                for (int i = 0; i < args.size(); i++) {
                    if (i > 0) result.append(", ");
                    result.append(compile(args.getJSONObject(i), varContext));
                }
            }
            return result.append(')').toString();
        }
        if ("OPERATION".equals(kind)) {
            JSONArray terms = operand.getJSONArray("terms");
            if (terms == null || terms.size() < 2) {
                throw new IllegalArgumentException("运算表达式 terms 至少需要 2 项");
            }
            if (terms.stream().anyMatch(term -> term instanceof JSONObject object && ContentOperation.predicate(object.getString("operator"))))
                return ContentOperation.compile(terms, child -> compileRequired(child, varContext));
            StringBuilder result = new StringBuilder("(");
            for (int i = 0; i < terms.size(); i++) {
                JSONObject term = terms.getJSONObject(i);
                if (term == null) throw new IllegalArgumentException("第 " + (i + 1) + " 个运算项不能为空");
                String operator = term.getString("operator");
                if (i == 0) {
                    if (!empty(operator)) throw new IllegalArgumentException("第 1 个运算项不能设置前置运算符");
                } else {
                    if (!supportedOperator(operator)) {
                        throw new IllegalArgumentException("第 " + (i + 1) + " 个运算项缺少或包含不支持的运算符");
                    }
                    result.append(' ').append(operator).append(' ');
                }
                result.append(compileRequired(term.getJSONObject("operand"), varContext));
            }
            return result.append(')').toString();
        }
        if ("ACCESS".equals(kind)) {
            String accessType = operand.getString("accessType");
            String function = "INDEX".equalsIgnoreCase(accessType) ? "arrGet" : "objGet";
            return function + "(" + compileRequired(operand.getJSONObject("target"), varContext)
                    + ", " + compileRequired(operand.getJSONObject("accessor"), varContext) + ")";
        }
        if ("CAST".equals(kind)) {
            String targetType = operand.getString("targetType");
            if (empty(targetType)) throw new IllegalArgumentException("转换目标类型不能为空");
            return castFunction(targetType) + "("
                    + compileRequired(operand.getJSONObject("operand"), varContext) + ")";
        }
        if ("ARRAY".equals(kind)) {
            JSONArray items = operand.getJSONArray("items");
            StringBuilder result = new StringBuilder("[");
            if (items != null) {
                for (int i = 0; i < items.size(); i++) {
                    if (i > 0) result.append(", ");
                    result.append(compileRequired(items, i, varContext));
                }
            }
            return result.append(']').toString();
        }
        if ("LIST_QUERY".equals(kind)) {
            JSONArray listIds = operand.getJSONArray("listIds");
            JSONArray itemTypes = operand.getJSONArray("itemTypes");
            String combinationMode = operand.getString("combinationMode");
            String matchMode = operand.getString("matchMode");
            if (listIds == null || listIds.isEmpty()) throw new IllegalArgumentException("名单查询至少选择一个名单");
            if (empty(combinationMode)) throw new IllegalArgumentException("名单组合模式不能为空");
            if (empty(matchMode)) throw new IllegalArgumentException("名单匹配模式不能为空");
            return "listQuery(" + compileArrayValues(listIds, "NUMBER") + ", "
                    + compileArrayValues(itemTypes, "STRING") + ", "
                    + compileLiteral(combinationMode, "STRING") + ", "
                    + compileLiteral(matchMode, "STRING") + ")";
        }
        throw new IllegalArgumentException("不支持的表达式节点类型: " + kind);
    }

    /**
     * 编译数组中的指定项，要求每项均提供操作数。
     *
     * @param values 操作数数组
     * @param index 从零开始的下标
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 该项的脚本表达式
     */
    private static String compileRequired(JSONArray values, int index, VarContext varContext) {
        JSONObject operand = values == null ? null : values.getJSONObject(index);
        return compileRequired(operand, varContext);
    }

    /**
     * 编译运算项、访问器或类型转换的必填子表达式。
     *
     * @param operand 必须提供的子操作数
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 子表达式脚本
     * @throws IllegalArgumentException 缺少操作数或结构不合法
     */
    private static String compileRequired(JSONObject operand, VarContext varContext) {
        if (operand == null) throw new IllegalArgumentException("表达式参数不能为空");
        return compile(operand, varContext);
    }

    /**
     * 将名单 ID 或内容类型按统一类型展开为脚本数组。
     *
     * @param values 按调用顺序排列的值
     * @param valueType 数组元素的声明类型
     * @return 带方括号的数组表达式
     */
    private static String compileArrayValues(JSONArray values, String valueType) {
        StringBuilder result = new StringBuilder("[");
        if (values != null) {
            for (int i = 0; i < values.size(); i++) {
                if (i > 0) result.append(", ");
                result.append(compileLiteral(values.get(i), valueType));
            }
        }
        return result.append(']').toString();
    }

    /**
     * 为强制转换选择对应的内置函数，未列明的目标按字符串处理。
     *
     * @param targetType 转换目标类型
     * @return 脚本中的转换函数名
     */
    private static String castFunction(String targetType) {
        String type = targetType.trim().toUpperCase();
        if (isNumberType(type)) return "toNumberValue";
        if ("BOOLEAN".equals(type) || "BOOL".equals(type)) return "toBooleanValue";
        if ("LIST".equals(type) || "ARRAY".equals(type) || "SET".equals(type)) return "toListValue";
        if ("MAP".equals(type) || "OBJECT".equals(type)) return "toMapValue";
        return "toStringValue";
    }

    /**
     * 把匹配值与名单配置组装成 listMatch 调用。
     *
     * @param operand LIST_QUERY 节点，包含名单主键、组合方式和匹配方式
     * @param queryExpression 已由编译器生成的待匹配值表达式，不应直接拼入用户输入
     * @return 包含匹配值的名单判断表达式
     */
    static String compileListQuery(JSONObject operand, String queryExpression) {
        if (operand == null || !"LIST_QUERY".equals(operand.getString("kind"))) {
            throw new IllegalArgumentException("名单查询配置无效");
        }
        JSONArray listIds = operand.getJSONArray("listIds");
        JSONArray itemTypes = operand.getJSONArray("itemTypes");
        String combinationMode = operand.getString("combinationMode");
        String matchMode = operand.getString("matchMode");
        if (listIds == null || listIds.isEmpty()) throw new IllegalArgumentException("名单查询至少选择一个名单");
        if (empty(queryExpression)) throw new IllegalArgumentException("名单查询值不能为空");
        if (empty(combinationMode)) throw new IllegalArgumentException("名单组合模式不能为空");
        if (empty(matchMode)) throw new IllegalArgumentException("名单匹配模式不能为空");
        return "listMatch([" + queryExpression + "], " + compileArrayValues(listIds, "NUMBER") + ", "
                + compileLiteral(combinationMode, "STRING") + ", " + compileLiteral(matchMode, "STRING") + ", "
                + compileArrayValues(itemTypes, "STRING") + ")";
    }

    /**
     * 按声明类型生成字面量。数字和集合使用已有文本，调用前应校验类型与格式。
     *
     * @param value 业务值或已经编码的结构化文本
     * @param valueType 声明类型，省略时按字符串转义
     * @return 可拼入脚本的字面量文本
     */
    public static String compileLiteral(Object value, String valueType) {
        String text = value == null ? "" : String.valueOf(value);
        String type = valueType == null ? "STRING" : valueType.trim().toUpperCase();
        if (isNumberType(type)) return text.trim();
        if ("BOOLEAN".equals(type) || "BOOL".equals(type)) {
            return Boolean.TRUE.equals(value) || "true".equals(text) ? "true" : "false";
        }
        if ("LIST".equals(type) || "ARRAY".equals(type) || "SET".equals(type)
                || "MAP".equals(type) || "OBJECT".equals(type)) {
            return text.trim();
        }
        return ActionOperandCompiler.quoteString(text);
    }

    /**
     * 判断操作数是否按数值字面量处理，包含概率和高精度小数。
     *
     * @param type 已大写的类型名
     * @return 支持数值处理时为 true
     */
    static boolean isNumberType(String type) {
        return "BYTE".equals(type) || "SHORT".equals(type) || "INT".equals(type)
                || "INTEGER".equals(type) || "LONG".equals(type) || "FLOAT".equals(type)
                || "DOUBLE".equals(type) || "DECIMAL".equals(type) || "BIGDECIMAL".equals(type)
                || "NUMBER".equals(type) || "PROBABILITY".equals(type);
    }

    /**
     * 检查普通运算表达式的中缀符号，限制为算术、比较和逻辑运算。
     *
     * @param operator 运算项携带的符号
     * @return 符号受支持时为 true
     */
    private static boolean supportedOperator(String operator) {
        return "+".equals(operator) || "-".equals(operator) || "*".equals(operator)
                || "/".equals(operator) || "%".equals(operator)
                || "==".equals(operator) || "!=".equals(operator)
                || ">".equals(operator) || ">=".equals(operator)
                || "<".equals(operator) || "<=".equals(operator)
                || "&&".equals(operator) || "||".equals(operator);
    }

    /**
     * 为字段路径选择文本，优先取 code 再取兼容的 value。
     *
     * @param first 首选字段编码
     * @param second 备用路径文本
     * @return 首个可用值，均缺失时为空串
     */
    private static String firstText(String first, String second) {
        if (!empty(first)) return first;
        return second == null ? "" : second;
    }

    /**
     * 在编译前判断操作数属性是否为空。
     *
     * @param value 待检查的文本
     * @return 为 null 或仅含空白时为 true
     */
    private static boolean empty(String value) {
        return value == null || value.trim().isEmpty();
    }
}
