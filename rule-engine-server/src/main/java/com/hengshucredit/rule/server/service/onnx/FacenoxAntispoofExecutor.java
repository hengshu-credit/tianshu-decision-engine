package com.hengshucredit.rule.server.service.onnx;

import org.opencv.core.Mat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 一次批量执行 FaceNOX 活体检测，按输入顺序拆分人脸得分和原始输出。 */
public final class FacenoxAntispoofExecutor {

    private final OnnxInferenceRunner runner;

    /**
     * 使用默认 CPU 配置创建批量活体检测器。
     *
     * @param sessionManager 按模型内容与设备配置复用会话的管理器
     */
    public FacenoxAntispoofExecutor(OnnxRuntimeSessionManager sessionManager) {
        this(sessionManager, OnnxRuntimeConfig.cpu());
    }

    /**
     * 将批量活体检测绑定到模型指定的运行设备。
     *
     * @param sessionManager 按模型内容与设备配置复用会话的管理器
     * @param runtimeConfig 运行设备与CUDA参数
     */
    public FacenoxAntispoofExecutor(OnnxRuntimeSessionManager sessionManager, OnnxRuntimeConfig runtimeConfig) {
        this.runner = new OnnxInferenceRunner(sessionManager, runtimeConfig);
    }

    /**
     * 将全部人脸裁剪成同一批次，推理后保留首节点的原始 logits。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param imageBase64 原始图像的Base64编码
     * @param faces 按检测顺序排列的人脸信息列表
     * @return 逐脸结果及完整批次的原始节点信息
     */
    public Map<String, Object> execute(byte[] modelBytes, String imageBase64, List<Map<String, Object>> faces) {
        List<FaceRegion> regions = regions(faces);
        Mat image = ImageTensorUtils.decodeBase64(imageBase64);
        try {
            Map<String, Object> rawOutputs = runner.run(modelBytes, ImageTensorUtils.facenoxBatch(image, regions));
            List<Map<String, Object>> results = perFaceResults(regions, rawOutputs, "logits");
            Map<String, Object> output = new LinkedHashMap<>();
            output.put("results", results);
            output.put("rawOutputs", rawOutputs);
            return output;
        } finally {
            image.release();
        }
    }

    /**
     * 在人脸任务开始前检查列表非空并逐项解析边界框。
     *
     * @param faces 按检测顺序排列的人脸信息列表
     * @return 与输入顺序一致的人脸区域列表
     */
    static List<FaceRegion> regions(List<Map<String, Object>> faces) {
        if (faces == null || faces.isEmpty()) throw new IllegalArgumentException("人脸列表不能为空");
        List<FaceRegion> result = new ArrayList<>();
        for (Map<String, Object> face : faces) result.add(FaceRegion.from(face));
        return result;
    }

    /**
     * 对照人脸数量校验首节点批次，将所有节点的同一行归入同一人脸。
     *
     * @param regions 本次推理的人脸区域
     * @param rawOutputs 按节点名组织的批次输出
     * @param semanticName 主节点值写入的业务字段名
     * @return 带原始下标和人脸框的逐脸输出
     */
    static List<Map<String, Object>> perFaceResults(List<FaceRegion> regions,
                                                     Map<String, Object> rawOutputs, String semanticName) {
        List<Map<String, Object>> results = new ArrayList<>();
        String primaryNode = rawOutputs.keySet().iterator().next();
        List<?> primaryRows = asList(rawOutputs.get(primaryNode), primaryNode);
        if (primaryRows.size() != regions.size()) {
            throw new IllegalArgumentException("ONNX 输出批次与人脸数量不一致");
        }
        for (int i = 0; i < regions.size(); i++) {
            Map<String, Object> itemRaw = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : rawOutputs.entrySet()) {
                List<?> rows = asList(entry.getValue(), entry.getKey());
                itemRaw.put(entry.getKey(), rows.get(i));
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("faceIndex", i);
            item.put("bbox", regions.get(i).toMap().get("bbox"));
            item.put(semanticName, primaryRows.get(i));
            item.put("rawOutputs", itemRaw);
            results.add(item);
        }
        return results;
    }

    /**
     * 按批次读取前检查输出节点是否为数组结构。
     *
     * @param value 待检查的节点值
     * @param nodeName 用于错误定位的节点名
     * @return 可按人脸下标访问的节点行列表
     */
    static List<?> asList(Object value, String nodeName) {
        if (!(value instanceof List)) throw new IllegalArgumentException("ONNX 节点 " + nodeName + " 输出不是数组");
        return (List<?>) value;
    }
}
