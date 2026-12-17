package com.hengshucredit.rule.server.service.onnx;

import org.opencv.core.Mat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 逐脸提取 ArcFace 特征，保留原始向量与单位向量，供后续相似度计算使用。 */
public final class ArcFaceRecognitionExecutor {

    private final OnnxInferenceRunner runner;

    /**
     * 为未指定设备的特征提取任务采用 CPU 会话。
     *
     * @param sessionManager 按模型内容与设备配置复用会话的管理器
     */
    public ArcFaceRecognitionExecutor(OnnxRuntimeSessionManager sessionManager) {
        this(sessionManager, OnnxRuntimeConfig.cpu());
    }

    /**
     * 按模型配置创建可复用的单脸特征推理入口。
     *
     * @param sessionManager 按模型内容与设备配置复用会话的管理器
     * @param runtimeConfig 运行设备与CUDA参数
     */
    public ArcFaceRecognitionExecutor(OnnxRuntimeSessionManager sessionManager, OnnxRuntimeConfig runtimeConfig) {
        this.runner = new OnnxInferenceRunner(sessionManager, runtimeConfig);
    }

    /**
     * 依次按五个关键点对齐人脸，推理后将特征与原图中的人脸下标和框对应。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param imageBase64 原始图像的Base64编码
     * @param faces 按检测顺序排列的人脸信息列表
     * @return 每张人脸的特征、归一化向量及原始节点输出
     */
    public Map<String, Object> execute(byte[] modelBytes, String imageBase64,
                                       List<Map<String, Object>> faces) {
        List<FaceRegion> regions = FacenoxAntispoofExecutor.regions(faces);
        Mat image = ImageTensorUtils.decodeBase64(imageBase64);
        Map<String, List<Object>> aggregated = new LinkedHashMap<>();
        List<Map<String, Object>> results = new ArrayList<>();
        try {
            for (int index = 0; index < regions.size(); index++) {
                Map<String, Object> raw = runner.run(modelBytes,
                        InsightFaceImageUtils.arcFaceTensor(image, regions.get(index)));
                List<?> embedding = InsightFaceExecutorSupport.firstRow(raw);
                List<Double> normalized = normalize(embedding);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("faceIndex", index);
                item.put("bbox", regions.get(index).toMap().get("bbox"));
                item.put("embedding", embedding);
                item.put("normalizedEmbedding", normalized);
                item.put("rawOutputs", InsightFaceExecutorSupport.itemRaw(raw, aggregated));
                results.add(item);
            }
            return InsightFaceExecutorSupport.output(results, aggregated);
        } finally {
            image.release();
        }
    }

    /**
     * 将特征各分量除以向量的二范数，拒绝无法归一化的零向量。
     *
     * @param embedding 当前人脸的原始特征向量
     * @return 分量顺序不变的单位向量
     */
    private static List<Double> normalize(List<?> embedding) {
        double norm = 0d;
        for (Object value : embedding) {
            double number = ((Number) value).doubleValue();
            norm += number * number;
        }
        norm = Math.sqrt(norm);
        if (norm == 0d) throw new IllegalArgumentException("ArcFace 特征向量范数不能为 0");
        List<Double> result = new ArrayList<>();
        for (Object value : embedding) result.add(((Number) value).doubleValue() / norm);
        return result;
    }
}
