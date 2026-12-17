package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 同一根执行（含子规则）的有序名单意图；冻结动作时的字段值、有效期起点和来源。 */
final class PendingListActions {
    VariableResolveOptions.ExperimentGroup experiment;
    private final Map<String, JSONObject> tasks = new LinkedHashMap<>();

    /**
     * 将待写入的名单动作加入当前集合。调用入口见 {@code restore}。
     *
     * @param task 需要调度或处理的任务
     */
    synchronized void add(JSONObject task) {
        tasks.putIfAbsent(task.getString("taskId"), task);
    }

    /**
     * 取得待写入的名单动作的当前快照。
     *
     * @return 快照列表
     */
    synchronized List<JSONObject> snapshot() {
        return new ArrayList<>(tasks.values());
    }

    /**
     * 检查当前内容是否为空。
     *
     * @return 当前内容是否为空
     */
    synchronized boolean isEmpty() { return tasks.isEmpty(); }

    /**
     * 从检查点还原待写入的名单动作。
     *
     * @param saved 已保存的记录
     */
    synchronized void restore(JSONArray saved) {
        if (saved != null) for (int i = 0; i < saved.size(); i++) add(saved.getJSONObject(i));
    }

    /** 清空本次调用积累的名单变更。 */
    synchronized void clear() { tasks.clear(); }
}
