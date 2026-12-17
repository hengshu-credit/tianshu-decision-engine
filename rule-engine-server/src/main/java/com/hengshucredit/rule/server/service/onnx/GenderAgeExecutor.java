package com.hengshucredit.rule.server.service.onnx;

import org.opencv.core.Mat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 对每个人脸区域独立预测性别类别和年龄，同时保留模型的三维原始预测。 */
public final class GenderAgeExecutor {

    private final OnnxInferenceRunner runner;

    /**
     * 未指定设备时用 CPU 完成人脸属性推理。
     *
     * @param sessionManager 按模型内容与设备配置复用会话的管理器
     */
    public GenderAgeExecutor(OnnxRuntimeSessionManager sessionManager) {
        this(sessionManager, OnnxRuntimeConfig.cpu());
    }

    /**
     * 按指定设备配置接入共用的单脸推理器。
     *
     * @param sessionManager 按模型内容与设备配置复用会话的管理器
     * @param runtimeConfig 运行设备与CUDA参数
     */
    public GenderAgeExecutor(OnnxRuntimeSessionManager sessionManager, OnnxRuntimeConfig runtimeConfig) {
        this.runner = new OnnxInferenceRunner(sessionManager, runtimeConfig);
    }

    /**
     * 居中裁剪到 96 像素，比较前两项选择类别，将第三项乘以 100 并四舍五入得到年龄。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param imageBase64 原始图像的Base64编码
     * @param faces 按检测顺序排列的人脸信息列表
     * @return 按输入顺序组织的性别类别、年龄、预测值与原始节点
     */
    public Map<String, Object> execute(byte[] modelBytes, String imageBase64,
                                       List<Map<String, Object>> faces) {
        List<FaceRegion> regions = FacenoxAntispoofExecutor.regions(faces);
        Mat image = ImageTensorUtils.decodeBase64(imageBase64);
        Map<String, List<Object>> aggregated = new LinkedHashMap<>();
        List<Map<String, Object>> results = new ArrayList<>();
        try {
            for (int index = 0; index < regions.size(); index++) {
                InsightFaceImageUtils.CenteredInput input =
                        InsightFaceImageUtils.centeredTensor(image, regions.get(index), 96);
                Map<String, Object> raw = runner.run(modelBytes, input.getTensor());
                List<?> prediction = InsightFaceExecutorSupport.firstRow(raw);
                if (prediction.size() != 3) throw new IllegalArgumentException("性别年龄模型输出必须为 3 维");
                int gender = number(prediction.get(0)) > number(prediction.get(1)) ? 0 : 1;
                long age = Math.round(number(prediction.get(2)) * 100d);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("faceIndex", index);
                item.put("bbox", regions.get(index).toMap().get("bbox"));
                item.put("gender", gender);
                item.put("age", age);
                item.put("prediction", prediction);
                item.put("rawOutputs", InsightFaceExecutorSupport.itemRaw(raw, aggregated));
                results.add(item);
            }
            return InsightFaceExecutorSupport.output(results, aggregated);
        } finally {
            image.release();
        }
    }

    /**
     * 读取性别得分或年龄分量，拒绝非数字输出。
     *
     * @param value 三维预测中的一个分量
     * @return 用于比较或换算的双精度数值
     */
    private static double number(Object value) {
        if (!(value instanceof Number)) throw new IllegalArgumentException("性别年龄输出必须为数值");
        return ((Number) value).doubleValue();
    }
}
