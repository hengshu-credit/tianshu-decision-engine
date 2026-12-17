package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.serializer.SerializerFeature;

/** 日志序列化失败不能覆盖原执行结果。 */
final class SafeLogJson {
    /** 仅提供静态操作，禁止外部实例化。 */
    private SafeLogJson() { }

    /**
     * 在序列化异常时保留日志失败说明，避免覆盖业务结果。调用入口见 {@code RuleRuntimeCallLogService.toJson}。
     *
     * @param value 转换前的原始值
     * @return 可用于持久化日志的序列化文本
     */
    static String toJsonSafely(Object value) {
        return serialize(value);
    }

    /**
     * 为执行日志生成可保存的输出表示。调用入口见 {@code RuleExecuteService.executeTest}。
     *
     * @param value 待处理的原值
     * @return 可用于持久化日志的序列化文本
     */
    static String output(Object value) {
        return serialize(value, SerializerFeature.DisableCircularReferenceDetect, SerializerFeature.WriteMapNullValue);
    }

    /**
     * 将日志值安全转换成JSON，避免序列化异常中断业务执行。供 {@code output} 使用。
     *
     * @param value 待处理的原值
     * @param features 特征
     * @return 序列化，无可用值时返回 null
     */
    private static String serialize(Object value, SerializerFeature... features) {
        if (value == null) return null;
        try {
            return JSON.toJSONString(value, features);
        } catch (StackOverflowError e) {
            return "{\"error\":\"JSON_SERIALIZE_STACK_OVERFLOW\"}";
        } catch (Exception e) {
            return "{\"error\":\"JSON_SERIALIZE_FAILED\",\"message\":\"" + escapeJson(e.getMessage()) + "\"}";
        }
    }

    /**
     * 转义失败信息中的JSON特殊字符。供 {@code serialize} 使用。
     *
     * @param value 待处理的原值
     * @return 转义JSON
     */
    private static String escapeJson(String value) {
        if (value == null) return "";
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
