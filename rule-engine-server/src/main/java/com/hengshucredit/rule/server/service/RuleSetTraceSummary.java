package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.server.artifact.Sha256Digests;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * 只保留统计需要的帧与条目，原始请求、响应和条件值留在追踪中。
 *
 * @param status 提取成功或缺失截断等状态
 * @param json 规则集统计帧的JSON数组
 */
record RuleSetTraceSummary(String status, String json) {
    /**
     * 遍历根追踪及其子帧，只提取规则集事件，分别保留无追踪、截断和格式损坏状态。
     *
     * @param trace 原始执行追踪JSON
     * @return 当前日志的统计摘要
     */
    static RuleSetTraceSummary fromTrace(String trace) {
        if (trace == null || trace.isBlank()) return empty("NO_TRACE");
        try {
            Object root = JSON.parse(trace);
            if (root instanceof JSONObject object && object.getBooleanValue("truncated")) return empty("TRUNCATED");
            if (!(root instanceof JSONObject) && !(root instanceof JSONArray)) return empty("INVALID");
            ArrayDeque<Object> pending = new ArrayDeque<>();
            pending.add(root);
            List<JSONObject> frames = new ArrayList<>();
            while (!pending.isEmpty()) {
                Object node = pending.removeLast();
                if (node instanceof JSONArray array) {
                    for (int i = array.size() - 1; i >= 0; i--) if (array.get(i) != null) pending.add(array.get(i));
                    continue;
                }
                if (!(node instanceof JSONObject frame)) continue;
                if ("RULE_SET".equalsIgnoreCase(frame.getString("modelType"))) addFrame(frame, frames);
                JSONArray children = frame.getJSONArray("children");
                if (children != null) pending.add(children);
            }
            return new RuleSetTraceSummary("READY", JSON.toJSONString(frames));
        } catch (RuntimeException malformed) {
            return empty("INVALID");
        }
    }

    /**
     * 为实际执行过的规则集提取身份、耗时与逐项命中信息，写入精简帧集合。
     *
     * @param frame 当前规则追踪帧
     * @param frames 接收统计投影的结果列表
     */
    private static void addFrame(JSONObject frame, List<JSONObject> frames) {
        JSONArray events = frame.getJSONArray("events");
        if (events == null) return;
        boolean observed = false, anyHit = false;
        Boolean summaryHit = null;
        List<JSONObject> items = new ArrayList<>();
        for (Object value : events) {
            if (!(value instanceof JSONObject event) || !event.getBooleanValue("evaluated")) continue;
            if ("RULE_SET_SUMMARY".equals(event.getString("type"))) {
                observed = true;
                summaryHit = event.getBooleanValue("hit");
            } else if ("RULE_SET_ITEM".equals(event.getString("type"))) {
                observed = true;
                boolean hit = event.getBooleanValue("hit");
                anyHit |= hit;
                String code = event.getString("ruleCode"), name = event.getString("ruleName");
                JSONObject item = new JSONObject(true);
                item.put("key", itemKey(code, name));
                item.put("ruleCode", code); item.put("ruleName", name); item.put("hit", hit ? 1 : 0);
                items.add(item);
            }
        }
        if (!observed) return;
        Long id = frame.getLong("ruleId");
        String code = frame.getString("ruleCode");
        JSONObject summary = new JSONObject(true);
        summary.put("key", frameKey(id, code));
        summary.put("ruleId", id); summary.put("ruleCode", code); summary.put("ruleName", frame.getString("ruleName"));
        summary.put("hit", (summaryHit == null ? anyHit : summaryHit) ? 1 : 0);
        summary.put("failed", "FAILED".equalsIgnoreCase(frame.getString("status")) ? 1 : 0);
        summary.put("cost", Math.max(frame.getLongValue("durationMs"), 0L));
        summary.put("items", items);
        frames.add(summary);
    }

    /** 只用于匹配已落库的统计分组，旧记录无 ID 时不能据此反查当前规则。 */
    static String frameKey(Object id, Object code) {
        return id == null ? "CODE:" + Sha256Digests.text(String.valueOf(code)) : "ID:" + id;
    }

    static String itemKey(String code, String name) {
        return Sha256Digests.text(code != null && !code.isBlank() ? "CODE:" + code : "NAME:" + name);
    }

    /**
     * 无法提取有效事件时保留状态，避免把缺失追踪误报为零命中。
     *
     * @param status 未取得数据的原因状态
     * @return 带空帧列表的统计摘要
     */
    private static RuleSetTraceSummary empty(String status) { return new RuleSetTraceSummary(status, "[]"); }
}
