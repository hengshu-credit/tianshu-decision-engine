package com.hengshucredit.rule.server.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.server.ruletest.BatchTraceSummary;

import java.util.List;
import java.util.Map;

/** 将命中统计关联的逻辑日志交给批量测试的汇总器。仅定位匹配节点，不复制或返回原始报文。 */
final class RuleSetLogTrace {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String traceKey;
    private final String itemKey;
    private final String codeFilter;
    final RuleSetTraceActivity activity = new RuleSetTraceActivity();
    private final BatchTraceSummary summary = new BatchTraceSummary(this::matches, activity::reach);

    RuleSetLogTrace(String traceKey, String itemKey, String codeFilter) {
        this.traceKey = traceKey;
        this.itemKey = itemKey;
        this.codeFilter = codeFilter;
    }

    private boolean matches(Map<?, ?> rule, Map<?, ?> item) {
        if ((item == null) != (itemKey == null) || !"RULE_SET".equalsIgnoreCase(String.valueOf(rule.get("modelType")))) return false;
        if (codeFilter != null && !codeFilter.isBlank() && !codeFilter.equals(rule.get("ruleCode"))) return false;
        if (!traceKey.equals(RuleSetTraceSummary.frameKey(rule.get("ruleId"), rule.get("ruleCode")))) return false;
        if (item == null) return rule.get("events") instanceof List<?> events && events.stream().anyMatch(e ->
                e instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("evaluated")) &&
                        ("RULE_SET_SUMMARY".equals(m.get("type")) || "RULE_SET_ITEM".equals(m.get("type"))));
        return Boolean.TRUE.equals(item.get("evaluated")) && itemKey.equals(RuleSetTraceSummary.itemKey(
                (String)item.get("ruleCode"), (String)item.get("ruleName")));
    }

    void add(String trace, String modelType, boolean success, Long durationMs) {
        RuleResult result = new RuleResult();
        result.setSuccess(success);
        result.setExecuteTimeMs(durationMs == null ? -1L : durationMs);
        if (trace != null && !trace.isBlank()) {
            try {
                Object root = JSON.readValue(trace, Object.class);
                if (root instanceof List<?> list) {
                    result.setTraces(list.stream().map(RuleSetLogTrace::normalize).toList());
                } else if (root != null) {
                    result.setTraces(List.of(normalize(root)));
                }
            } catch (JsonProcessingException malformed) {
                // 非空但无效的记录由共用汇总器归入解析失败。
                result.setTraces(List.of(Map.of()));
            }
        }
        summary.accept(result, modelType, null, Map.of());
    }

    /** 早期规则日志没有 traceKind，仍可根据已存帧中的事件还原。 */
    private static Object normalize(Object raw) {
        if (!(raw instanceof Map<?, ?> node) || node.containsKey("traceKind")
                || !(node.containsKey("events") || node.containsKey("modelType"))) return raw;
        var frame = new java.util.LinkedHashMap<Object, Object>(node);
        frame.put("traceKind", "RULE");
        return frame;
    }

    Map<String, Object> snapshot() {
        var data = new java.util.LinkedHashMap<>(summary.snapshot());
        data.put("activity", activity.snapshot());
        return data;
    }
}
