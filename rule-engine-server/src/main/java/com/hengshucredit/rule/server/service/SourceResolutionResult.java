package com.hengshucredit.rule.server.service;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 汇集一次来源解析的字段值及诊断，交给执行线程合并到当前请求。 */
public final class SourceResolutionResult {

    private final int order;
    private final String scriptName;
    private final boolean resolved;
    private final Object value;
    private final Map<String, Map<String, Object>> sourceStates;
    private final List<Map<String, Object>> traceEvents;
    private final RuntimeException failure;

    /**
     * 使用默认配置完成来源解析结果的初始化。
     *
     * @param order 当前执行或排序序号
     * @param scriptName 规则脚本中的字段名
     * @param resolved 是否解析后得到的数据
     * @param value 待处理的原值
     * @param sourceStates 来源状态
     * @param traceEvents 追踪事件
     */
    public SourceResolutionResult(int order, String scriptName, boolean resolved, Object value,
                                  Map<String, Map<String, Object>> sourceStates,
                                  List<Map<String, Object>> traceEvents) {
        this(order, scriptName, resolved, value, sourceStates, traceEvents, null);
    }

    /**
     * 初始化来源解析结果的运行参数。
     *
     * @param order 当前执行或排序序号
     * @param scriptName 规则脚本中的字段名
     * @param resolved 是否解析后得到的数据
     * @param value 待处理的原值
     * @param sourceStates 来源状态
     * @param traceEvents 追踪事件
     * @param failure 捕获的{@code RuntimeException}，用于保留原始失败原因
     */
    public SourceResolutionResult(int order, String scriptName, boolean resolved, Object value,
                                  Map<String, Map<String, Object>> sourceStates,
                                  List<Map<String, Object>> traceEvents, RuntimeException failure) {
        this.order = order;
        this.scriptName = scriptName;
        this.resolved = resolved;
        this.value = copyValue(value);
        this.sourceStates = copyStates(sourceStates);
        this.traceEvents = copyEvents(traceEvents);
        this.failure = failure;
    }

    /**
     * 读取失败。
     *
     * @return 失败原因
     */
    public RuntimeException getFailure() { return failure; }

    /**
     * 读取订单。
     *
     * @return 任务在本轮取值中的顺序
     */
    public int getOrder() {
        return order;
    }

    /**
     * 读取脚本名。
     *
     * @return 规则脚本中的字段名
     */
    public String getScriptName() {
        return scriptName;
    }

    /**
     * 判断是否为已解析。
     *
     * @return 是否为已解析
     */
    public boolean isResolved() {
        return resolved;
    }

    /**
     * 读取值。
     *
     * @return 本次变量解析得到的值
     */
    public Object getValue() {
        return copyValue(value);
    }

    /**
     * 读取来源状态。
     *
     * @return 来源状态
     */
    public Map<String, Map<String, Object>> getSourceStates() {
        return sourceStates;
    }

    /**
     * 读取追踪事件。
     *
     * @return 追踪事件
     */
    public List<Map<String, Object>> getTraceEvents() {
        return traceEvents;
    }

    /**
     * 复制取值产生的来源状态，避免跨线程改写。
     *
     * @param source 供读取或转换的源数据
     * @return 状态映射
     */
    private static Map<String, Map<String, Object>> copyStates(
            Map<String, Map<String, Object>> source) {
        if (source == null || source.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Map<String, Object>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> entry : source.entrySet()) {
            Map<String, Object> state = entry.getValue() == null
                    ? Collections.emptyMap()
                    : Collections.unmodifiableMap(copyMap(entry.getValue()));
            copy.put(entry.getKey(), state);
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * 复制当前任务已经采集的追踪事件。
     *
     * @param source 源数据集合
     * @return 事件列表
     */
    private static List<Map<String, Object>> copyEvents(List<Map<String, Object>> source) {
        if (source == null || source.isEmpty()) {
            return Collections.emptyList();
        }
        List<Map<String, Object>> copy = new ArrayList<>();
        for (Map<String, Object> event : source) {
            copy.add(Collections.unmodifiableMap(copyMap(event)));
        }
        return Collections.unmodifiableList(copy);
    }

    /**
     * 复制键值数据，供本次调用独立修改。供 {@code copyValue} 使用。
     *
     * @param source 供读取或转换的源数据
     * @return 复制后的来源取值数据
     */
    private static Map<String, Object> copyMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (source == null) {
            return copy;
        }
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            copy.put(String.valueOf(entry.getKey()), copyValue(entry.getValue()));
        }
        return copy;
    }

    /**
     * 复制当前字段值。供 {@code copyMap} 使用。
     *
     * @param value 待处理的原值
     * @return 复制当前字段值
     */
    private static Object copyValue(Object value) {
        if (value instanceof Map) {
            return copyMap((Map<?, ?>) value);
        }
        if (value instanceof List) {
            List<Object> copy = new ArrayList<>();
            for (Object item : (List<?>) value) {
                copy.add(copyValue(item));
            }
            return copy;
        }
        if (value != null && value.getClass().isArray()) {
            int length = Array.getLength(value);
            Object[] copy = new Object[length];
            for (int i = 0; i < length; i++) {
                copy[i] = copyValue(Array.get(value, i));
            }
            return copy;
        }
        return value;
    }
}
