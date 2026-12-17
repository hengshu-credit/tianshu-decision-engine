package com.hengshucredit.rule.server.governance;

import java.util.Locale;
import java.util.Map;

/** 治理快照的宽容取值；业务字段校验仍由资源适配器负责。 */
final class SnapshotValues {
    /**
     * 限制实例化，资源快照使用统一字段读取方法。
     */
    private SnapshotValues() { }

    /**
     * 兼容快照中的数值主键和数字文本。
     *
     * @param value 待检查的字段值
     * @return 长整数，无法解析时为 null
     */
    static Long longValue(Object value) {
        if (value instanceof Number number) return number.longValue();
        if (value == null || String.valueOf(value).isBlank()) return null;
        try {
            return Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    /**
     * 解析快照中的状态等整数字段。
     *
     * @param value 待检查的字段值
     * @return 整数，无法解析时为 null
     */
    static Integer integerValue(Object value) {
        if (value instanceof Number number) return number.intValue();
        if (value == null || String.valueOf(value).isBlank()) return null;
        try {
            return Integer.valueOf(String.valueOf(value));
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    /**
     * 提取业务配置的文本表示并保留空引用。
     *
     * @param value 待检查的字段值
     * @return 字符串或 null
     */
    static String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 判断快照属性是否实际填写。
     *
     * @param value 待检查的字段值
     * @return 文本去除两端空白后非空时为 true
     */
    static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /**
     * 统一枚举配置的大小写，空白时使用默认值。
     *
     * @param value 待检查的字段值
     * @param fallback 未提供值时使用的默认值
     * @return 大写配置值或给定默认值
     */
    static String upper(Object value, String fallback) {
        String text = stringValue(value);
        return hasText(text) ? text.trim().toUpperCase(Locale.ROOT) : fallback;
    }

    /**
     * 读取可缺省的长整型属性。
     *
     * @param value 待检查的字段值
     * @param fallback 未提供值时使用的默认值
     * @return 成功解析的值，失败时为后备值
     */
    static long defaultLong(Object value, long fallback) {
        Long parsed = longValue(value);
        return parsed == null ? fallback : parsed;
    }

    /**
     * 读取可缺省的整数状态或选项。
     *
     * @param value 待检查的字段值
     * @param fallback 未提供值时使用的默认值
     * @return 成功解析的值，失败时为后备值
     */
    static int defaultInteger(Object value, int fallback) {
        Integer parsed = integerValue(value);
        return parsed == null ? fallback : parsed;
    }

    /**
     * 只将成功解析的长整型主键写入目标配置。
     *
     * @param target 接收字段的快照映射
     * @param key 配置字段名
     * @param value 待检查的字段值
     */
    static void putLong(Map<String, Object> target, String key, Object value) {
        Long parsed = longValue(value);
        if (parsed != null) target.put(key, parsed);
    }
}
