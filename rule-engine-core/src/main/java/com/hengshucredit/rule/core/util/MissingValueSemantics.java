package com.hengshucredit.rule.core.util;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 统一运行时缺失值语义。
 *
 * <p>字符串内容始终保持原样。空字符串和空白字符串只在判断语义中被识别为缺失，
 * 不会在参数归一化时改写成 null。
 * Java 浮点 NaN 视为真正缺失值归一为 null；无穷值保留其数值方向并收敛到对应类型的最大有限值。
 * JSON/HTTP 中的字符串 "Infinity"、"-Infinity" 和 "NaN" 不做字符串转换。</p>
 */
public final class MissingValueSemantics {

    /**
     * 限制实例化，比较运算与输入处理共用缺失值约定。
     */
    private MissingValueSemantics() {
    }

    /**
     * 仅处理单个标量，供比较运算使用，保留原有文本和可变容器。
     *
     * @param value 操作数原值
     * @return 浮点 NaN 转为 null，无穷值按符号收敛到对应类型的有限边界，其余原样返回
     */
    public static Object normalizeScalar(Object value) {
        if (value == null) return null;
        if (value instanceof CharSequence) return value;
        if (value instanceof Double number) {
            if (number.isNaN()) return null;
            if (number == Double.POSITIVE_INFINITY) return Double.MAX_VALUE;
            if (number == Double.NEGATIVE_INFINITY) return -Double.MAX_VALUE;
            return number;
        }
        if (value instanceof Float number) {
            if (number.isNaN()) return null;
            if (number == Float.POSITIVE_INFINITY) return Float.MAX_VALUE;
            if (number == Float.NEGATIVE_INFINITY) return -Float.MAX_VALUE;
            return number;
        }
        return value;
    }

    /**
     * 递归整理输入容器并处理标量缺失值。空容器转为 null，文本内容原样保留。
     *
     * @param value 待处理的输入值
     * @return 映射副本、列表、标量或 null
     */
    public static Object normalize(Object value) {
        Object scalar = normalizeScalar(value);
        if (scalar != value) return scalar;
        if (value == null || value instanceof CharSequence) return value;
        if (value instanceof Map<?, ?> source) {
            Map<String, Object> normalized = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : source.entrySet()) {
                normalized.put(String.valueOf(entry.getKey()), normalize(entry.getValue()));
            }
            return normalized.isEmpty() ? null : normalized;
        }
        if (value instanceof Collection<?> source) {
            if (source.isEmpty()) return null;
            List<Object> normalized = new ArrayList<>(source.size());
            for (Object item : source) normalized.add(normalize(item));
            return normalized;
        }
        if (value.getClass().isArray()) {
            int length = Array.getLength(value);
            if (length == 0) return null;
            List<Object> normalized = new ArrayList<>(length);
            for (int i = 0; i < length; i++) normalized.add(normalize(Array.get(value, i)));
            return normalized;
        }
        return value;
    }

    /**
     * 判断值在比较时是否视为缺失，保留原输入对象。
     *
     * @param value 待判断的值
     * @return 空引用、浮点 NaN、空白文本或空容器时为 true
     */
    public static boolean isMissing(Object value) {
        if (value == null) return true;
        if (value instanceof Double number && number.isNaN()) return true;
        if (value instanceof Float number && number.isNaN()) return true;
        if (value instanceof CharSequence) return value.toString().trim().isEmpty();
        if (value instanceof Collection<?> collection) return collection.isEmpty();
        if (value instanceof Map<?, ?> map) return map.isEmpty();
        return value.getClass().isArray() && Array.getLength(value) == 0;
    }
}
