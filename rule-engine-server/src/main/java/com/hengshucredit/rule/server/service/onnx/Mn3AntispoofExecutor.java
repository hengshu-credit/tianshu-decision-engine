package com.hengshucredit.rule.server.service.onnx;

import org.opencv.core.Mat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 对每张人脸单独运行 MN3 活体检测，将首节点解释为概率并保留所有原始节点。 */
public final class Mn3AntispoofExecutor {

    private final OnnxInferenceRunner runner;

    /**
     * 使用 CPU 创建默认的单脸活体检测执行器。
     *
     * @param sessionManager 按模型内容与设备配置复用会话的管理器
     */
    public Mn3AntispoofExecutor(OnnxRuntimeSessionManager sessionManager) {
        this(sessionManager, OnnxRuntimeConfig.cpu());
    }

    /**
     * 按模型配置复用对应运行设备的推理会话。
     *
     * @param sessionManager 按模型内容与设备配置复用会话的管理器
     * @param runtimeConfig 运行设备与CUDA参数
     */
    public Mn3AntispoofExecutor(OnnxRuntimeSessionManager sessionManager, OnnxRuntimeConfig runtimeConfig) {
        this.runner = new OnnxInferenceRunner(sessionManager, runtimeConfig);
    }

    /**
     * 逐脸裁剪、标准化并推理，核对每个节点的批次大小为一，再按输入顺序聚合。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param imageBase64 原始图像的Base64编码
     * @param faces 按检测顺序排列的人脸信息列表
     * @return 每张人脸的概率、边界框及原始节点输出
     */
    public Map<String, Object> execute(byte[] modelBytes, String imageBase64, List<Map<String, Object>> faces) {
        List<FaceRegion> regions = FacenoxAntispoofExecutor.regions(faces);
        Mat image = ImageTensorUtils.decodeBase64(imageBase64);
        Map<String, List<Object>> aggregated = new LinkedHashMap<>();
        List<Map<String, Object>> results = new ArrayList<>();
        try {
            for (int i = 0; i < regions.size(); i++) {
                Map<String, Object> raw = runner.run(modelBytes, ImageTensorUtils.mn3Batch(image, regions.get(i)));
                Map<String, Object> itemRaw = new LinkedHashMap<>();
                Object probabilities = null;
                for (Map.Entry<String, Object> entry : raw.entrySet()) {
                    List<?> batch = FacenoxAntispoofExecutor.asList(entry.getValue(), entry.getKey());
                    if (batch.size() != 1) throw new IllegalArgumentException("MN3 单脸输出批次必须为 1");
                    Object row = batch.get(0);
                    aggregated.computeIfAbsent(entry.getKey(), key -> new ArrayList<>()).add(row);
                    itemRaw.put(entry.getKey(), row);
                    if (probabilities == null) probabilities = row;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("faceIndex", i);
                item.put("bbox", regions.get(i).toMap().get("bbox"));
                item.put("probabilities", probabilities);
                item.put("rawOutputs", itemRaw);
                results.add(item);
            }
            Map<String, Object> rawOutputs = new LinkedHashMap<>();
            rawOutputs.putAll(aggregated);
            Map<String, Object> output = new LinkedHashMap<>();
            output.put("results", results);
            output.put("rawOutputs", rawOutputs);
            return output;
        } finally {
            image.release();
        }
    }
}
