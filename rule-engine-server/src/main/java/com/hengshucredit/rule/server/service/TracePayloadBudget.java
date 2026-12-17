package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.server.service.python.PythonInferenceTrace;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** 限制写入执行日志的追踪体积，保留内存中的完整执行结果。 */
final class TracePayloadBudget {
    /** 仅提供静态操作，禁止外部实例化。 */
    private TracePayloadBudget() {
    }

    /**
     * 为日志生成脱敏且受大小限制的追踪副本。调用入口见 {@code RuleExecuteService.fillExecutionLog}。
     *
     * @param traces 轨迹
     * @param maskPaths 脱敏路径
     * @param maxBytes 最大字节数
     * @return 符合日志存储限制的追踪文本
     */
    static String persist(Object traces, String maskPaths, int maxBytes) {
        String full = TracePayloadSanitizer.mask(SafeLogJson.toJsonSafely(traces), maskPaths);
        if (full == null || maxBytes <= 0 || full.getBytes(StandardCharsets.UTF_8).length <= maxBytes) return full;
        // 先省略可选字段值，再省略新增阶段，最终保留原表达式、命中与模块调用。
        if (full.contains("\"selectedValues\"")) {
            String counts = compact(traces, maskPaths, (owner, name, value) ->
                    !(owner instanceof PythonTraceValueFields.Summary && "selectedValues".equals(name)));
            if (counts != null && counts.getBytes(StandardCharsets.UTF_8).length <= maxBytes) return counts;
        }
        String compact = compact(traces, maskPaths, (owner, name, value) ->
                !("traceSteps".equals(name) && PythonInferenceTrace.isStageList(value)));
        if (compact != null && compact.getBytes(StandardCharsets.UTF_8).length <= maxBytes) return compact;
        return limit(full, maxBytes);
    }

    /**
     * 精简超过存储预算的追踪内容。供 {@code persist} 使用。
     *
     * @param traces 轨迹
     * @param maskPaths 脱敏路径
     * @param filter 筛选条件
     * @return 符合日志存储限制的追踪文本
     */
    private static String compact(Object traces, String maskPaths, com.alibaba.fastjson.serializer.PropertyFilter filter) {
        try {
            return TracePayloadSanitizer.mask(JSON.toJSONString(traces, filter), maskPaths);
        } catch (RuntimeException | StackOverflowError ignored) {
            return null;
        }
    }

    /**
     * 限制持久化后的追踪大小。调用入口见 {@code persist}。
     *
     * @param json JSON原文
     * @param maxBytes 最大字节数
     * @return 符合日志存储限制的追踪文本
     */
    static String limit(String json, int maxBytes) {
        if (json == null || maxBytes <= 0 || json.getBytes(StandardCharsets.UTF_8).length <= maxBytes) {
            return json;
        }
        Map<String, Object> marker = new LinkedHashMap<>();
        marker.put("truncated", true);
        marker.put("originalBytes", json.getBytes(StandardCharsets.UTF_8).length);
        marker.put("maxBytes", maxBytes);
        marker.put("message", "表达式追踪超过持久化大小上限，已截断；请求结果未截断");
        return JSON.toJSONString(marker);
    }
}
