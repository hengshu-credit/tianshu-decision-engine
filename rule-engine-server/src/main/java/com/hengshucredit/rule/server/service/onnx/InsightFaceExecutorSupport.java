package com.hengshucredit.rule.server.service.onnx;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 统一检查 InsightFace 单脸批次，并把逐脸解析结果与原始节点汇总到同一响应中。 */
final class InsightFaceExecutorSupport {

    /** 禁止实例化，供各单脸执行器复用静态结果处理方法。 */
    private InsightFaceExecutorSupport() {
    }

    /**
     * 读取首个输出节点的唯一数据行，拒绝空节点或批次不为一的二维输出。
     *
     * @param raw 单张人脸的原始节点输出
     * @return 单张人脸的主预测向量
     */
    static List<?> firstRow(Map<String, Object> raw) {
        if (raw.isEmpty()) throw new IllegalArgumentException("ONNX 模型没有输出节点");
        Object value = raw.values().iterator().next();
        if (!(value instanceof List) || ((List<?>) value).size() != 1
                || !(((List<?>) value).get(0) instanceof List)) {
            throw new IllegalArgumentException("ONNX 单人脸输出必须为批次大小 1 的二维数组");
        }
        return (List<?>) ((List<?>) value).get(0);
    }

    /**
     * 逐节点去除单脸批次维度，并同步追加到整批输出。
     *
     * @param raw 单张人脸的原始节点输出
     * @param aggregated 按节点名累计各人脸输出的映射
     * @return 当前人脸按节点名组织的原始预测值
     */
    static Map<String, Object> itemRaw(Map<String, Object> raw,
                                       Map<String, List<Object>> aggregated) {
        Map<String, Object> itemRaw = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            Object value = entry.getValue();
            if (!(value instanceof List) || ((List<?>) value).size() != 1) {
                throw new IllegalArgumentException("ONNX 单人脸输出批次必须为 1: " + entry.getKey());
            }
            Object row = ((List<?>) value).get(0);
            itemRaw.put(entry.getKey(), row);
            aggregated.computeIfAbsent(entry.getKey(), key -> new ArrayList<>()).add(row);
        }
        return itemRaw;
    }

    /**
     * 组装人脸任务统一的业务字段与原始结果。
     *
     * @param results 按输入顺序排列的逐脸业务结果
     * @param rawOutputs 按节点聚合的原始结果
     * @return 含 results 和 rawOutputs 的输出对象
     */
    static Map<String, Object> output(List<Map<String, Object>> results,
                                      Map<String, List<Object>> rawOutputs) {
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("results", results);
        output.put("rawOutputs", new LinkedHashMap<>(rawOutputs));
        return output;
    }
}
