package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.math.BigDecimal;
import java.util.Locale;

/** 常量值的类型校验、QLExpress 表达式生成与 Java 运行时解析。 */
public final class ConstantValueCodec {

    /**
     * 限制实例化，常量保存、脚本生成与运行时取值共用静态转换方法。
     */
    private ConstantValueCodec() {
    }

    /**
     * 按声明类型校验常量。字符串保留原文，布尔值统一小写，容器校验 JSON 结构。
     *
     * @param varType 声明的变量类型
     * @param rawValue 常量原文
     * @return 供编译和执行复用的文本
     * @throws IllegalArgumentException 常量缺失或内容与类型不符
     */
    public static String normalize(String varType, String rawValue) {
        String type = normalizeType(varType);
        if (rawValue == null) {
            throw invalid(type, "常量值不能为空");
        }
        if (isStringType(type)) {
            return rawValue;
        }

        String value = rawValue.trim();
        if (value.isEmpty()) {
            throw invalid(type, "常量值不能为空白");
        }
        if ("null".equals(value)) {
            return value;
        }
        if (isBooleanType(type)) {
            if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
                throw invalid(type, "布尔常量只能填写 true 或 false");
            }
            return value.toLowerCase(Locale.ROOT);
        }
        if (isNumberType(type)) {
            if ("Infinity".equals(value) || "-Infinity".equals(value)) {
                if (!"DOUBLE".equals(type)) {
                    throw invalid(type, "只有 DOUBLE 常量支持正无穷或负无穷");
                }
                return value;
            }
            try {
                new BigDecimal(value);
                return value;
            } catch (NumberFormatException e) {
                throw invalid(type, "数值格式不正确");
            }
        }
        if (isListType(type)) {
            Object parsed = parseJson(type, value);
            if (!(parsed instanceof JSONArray)) {
                throw invalid(type, "列表常量必须是 JSON 数组");
            }
            return value;
        }
        if (isMapType(type)) {
            Object parsed = parseJson(type, value);
            if (!(parsed instanceof JSONObject)) {
                throw invalid(type, "映射常量必须是 JSON 对象");
            }
            return value;
        }
        return rawValue;
    }

    /**
     * 将常量编码为 QLExpress 表达式，对空映射和双精度无穷值使用专门写法。
     *
     * @param varType 变量声明类型
     * @param rawValue 常量原文
     * @return 可直接写入脚本的表达式
     */
    public static String toQlExpression(String varType, String rawValue) {
        String type = normalizeType(varType);
        String value = normalize(type, rawValue);
        if (!isStringType(type) && "null".equals(value)) {
            return "null";
        }
        if (isStringType(type)) {
            return quoteString(value);
        }
        if ("DOUBLE".equals(type) && "Infinity".equals(value)) {
            return "1.0 / 0.0";
        }
        if ("DOUBLE".equals(type) && "-Infinity".equals(value)) {
            return "-1.0 / 0.0";
        }
        if (isMapType(type) && "{}".equals(value)) {
            return "jsonParse('{}')";
        }
        return value;
    }

    /**
     * 将存储文本还原为运行时使用的 Java 值，整数转换要求没有精度损失。
     *
     * @param varType 变量声明类型
     * @param rawValue 常量原文
     * @return 对应的标量、JSON 容器或 null
     * @throws ArithmeticException 无法按目标整数范围精确转换
     */
    public static Object toRuntimeValue(String varType, String rawValue) {
        String type = normalizeType(varType);
        String value = normalize(type, rawValue);
        if (!isStringType(type) && "null".equals(value)) {
            return null;
        }
        if (isStringType(type)) {
            return value;
        }
        if (isBooleanType(type)) {
            return Boolean.valueOf(value);
        }
        if ("DOUBLE".equals(type) && "Infinity".equals(value)) {
            return Double.POSITIVE_INFINITY;
        }
        if ("DOUBLE".equals(type) && "-Infinity".equals(value)) {
            return Double.NEGATIVE_INFINITY;
        }
        if (isIntegerType(type)) {
            BigDecimal number = new BigDecimal(value);
            if ("LONG".equals(type)) {
                return number.longValueExact();
            }
            return number.intValueExact();
        }
        if (isNumberType(type)) {
            if ("DECIMAL".equals(type) || "BIGDECIMAL".equals(type)) {
                return new BigDecimal(value);
            }
            return Double.valueOf(value);
        }
        if (isListType(type)) {
            return JSON.parseArray(value);
        }
        if (isMapType(type)) {
            return JSON.parseObject(value);
        }
        return value;
    }

    /**
     * 解析列表或映射常量，将解析错误转换为带类型的提示。
     *
     * @param type 常量类型
     * @param value JSON 文本
     * @return 解析后的 JSON 值
     */
    private static Object parseJson(String type, String value) {
        try {
            return JSON.parse(value);
        } catch (RuntimeException e) {
            throw invalid(type, "JSON 格式不正确");
        }
    }

    /**
     * 转义单引号、反斜杠及换行和制表符，保留字符串实际内容。
     *
     * @param value 常量原文
     * @return 单引号包裹的脚本字面量
     */
    private static String quoteString(String value) {
        String escaped = value.replace("\\", "\\\\")
                .replace("'", "\\'")
                .replace("\r", "\\r")
                .replace("\n", "\\n")
                .replace("\t", "\\t");
        return "'" + escaped + "'";
    }

    /**
     * 统一常量类型标记，兼容缺省类型。
     *
     * @param varType 原始类型名
     * @return 大写类型名，空白时为 STRING
     */
    private static String normalizeType(String varType) {
        String type = varType == null ? "STRING" : varType.trim().toUpperCase(Locale.ROOT);
        return type.isEmpty() ? "STRING" : type;
    }

    /**
     * 识别生成表达式时需要按原文加引号的常量。
     *
     * @param type 统一后的类型名
     * @return 字符串、日期或枚举时为 true
     */
    private static boolean isStringType(String type) {
        return "STRING".equals(type) || "DATE".equals(type) || "ENUM".equals(type);
    }

    /**
     * 判断是否应用布尔常量的校验规则。
     *
     * @param type 统一后的类型名
     * @return 为 BOOLEAN 或 BOOL 时为 true
     */
    private static boolean isBooleanType(String type) {
        return "BOOLEAN".equals(type) || "BOOL".equals(type);
    }

    /**
     * 识别需要精确转换为整型的常量。
     *
     * @param type 统一后的类型名
     * @return 声明为整数类型时为 true
     */
    private static boolean isIntegerType(String type) {
        return "BYTE".equals(type) || "SHORT".equals(type) || "INT".equals(type)
                || "INTEGER".equals(type) || "LONG".equals(type);
    }

    /**
     * 识别需要数值校验的常量，包含概率和高精度小数。
     *
     * @param type 统一后的类型名
     * @return 属于支持的数值类型时为 true
     */
    private static boolean isNumberType(String type) {
        return isIntegerType(type) || "FLOAT".equals(type) || "DOUBLE".equals(type)
                || "DECIMAL".equals(type) || "BIGDECIMAL".equals(type)
                || "NUMBER".equals(type) || "PROBABILITY".equals(type);
    }

    /**
     * 判断常量是否应解析为 JSON 数组。
     *
     * @param type 统一后的类型名
     * @return 列表、数组、集合或向量时为 true
     */
    private static boolean isListType(String type) {
        return "LIST".equals(type) || "ARRAY".equals(type) || "SET".equals(type)
                || "COLLECTION".equals(type) || "VECTOR".equals(type);
    }

    /**
     * 判断常量是否应解析为 JSON 对象。
     *
     * @param type 统一后的类型名
     * @return 为 MAP 或 OBJECT 时为 true
     */
    private static boolean isMapType(String type) {
        return "MAP".equals(type) || "OBJECT".equals(type);
    }

    /**
     * 为常量校验失败补充类型信息。
     *
     * @param type 常量类型
     * @param reason 具体失败原因
     * @return 包含类型和原因的参数异常
     */
    private static IllegalArgumentException invalid(String type, String reason) {
        return new IllegalArgumentException("常量类型[" + type + "]：" + reason);
    }
}
