package com.hengshucredit.rule.server.service.onnx;

import org.opencv.core.Mat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 将单脸关键点预测映射回原图坐标，支持二维 106 点和三维 68 点模型。 */
public final class LandmarkExecutor {

    private final OnnxInferenceRunner runner;
    private final boolean threeDimensional;

    /**
     * 使用 CPU 创建指定维数的关键点执行器。
     *
     * @param sessionManager 按模型内容与设备配置复用会话的管理器
     * @param threeDimensional 为真时处理三维68点，否则处理二维106点
     */
    public LandmarkExecutor(OnnxRuntimeSessionManager sessionManager, boolean threeDimensional) {
        this(sessionManager, threeDimensional, OnnxRuntimeConfig.cpu());
    }

    /**
     * 按输出维数选择解码方式，并按模型设备配置创建推理器。
     *
     * @param sessionManager 按模型内容与设备配置复用会话的管理器
     * @param threeDimensional 为真时处理三维68点，否则处理二维106点
     * @param runtimeConfig 运行设备与CUDA参数
     */
    public LandmarkExecutor(OnnxRuntimeSessionManager sessionManager, boolean threeDimensional,
                            OnnxRuntimeConfig runtimeConfig) {
        this.runner = new OnnxInferenceRunner(sessionManager, runtimeConfig);
        this.threeDimensional = threeDimensional;
    }

    /**
     * 将每张人脸居中到 192 像素后预测关键点，按各自的逆变换还原坐标。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param imageBase64 原始图像的Base64编码
     * @param faces 按检测顺序排列的人脸信息列表
     * @return 逐脸关键点、边界框及原始节点输出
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
                        InsightFaceImageUtils.centeredTensor(image, regions.get(index), 192);
                Map<String, Object> raw = runner.run(modelBytes, input.getTensor());
                List<List<Double>> landmarks = decode(InsightFaceExecutorSupport.firstRow(raw),
                        input.getInverse(), threeDimensional ? 3 : 2,
                        threeDimensional ? 68 : 106, 192);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("faceIndex", index);
                item.put("bbox", regions.get(index).toMap().get("bbox"));
                item.put("landmarks", landmarks);
                item.put("rawOutputs", InsightFaceExecutorSupport.itemRaw(raw, aggregated));
                results.add(item);
            }
            return InsightFaceExecutorSupport.output(results, aggregated);
        } finally {
            image.release();
        }
    }

    /**
     * 按坐标维度从向量尾部选取目标点，将平面坐标逆变换至原图，深度只按比例换算。
     *
     * @param values 单脸模型输出的平铺向量
     * @param inverse 居中裁剪对应的逆变换系数
     * @param dimension 每个点的坐标分量数
     * @param count 保留的关键点数量
     * @param inputSize 模型输入边长，单位像素
     * @return 按模型顺序排列的原图坐标列表
     */
    static List<List<Double>> decode(List<?> values, double[] inverse, int dimension,
                                      int count, int inputSize) {
        if (values.size() % dimension != 0 || values.size() / dimension < count) {
            throw new IllegalArgumentException("关键点模型输出尺寸无效: " + values.size());
        }
        int total = values.size() / dimension;
        int start = total - count;
        double inverseScale = Math.sqrt(inverse[0] * inverse[0] + inverse[1] * inverse[1]);
        List<List<Double>> result = new ArrayList<>();
        for (int point = start; point < total; point++) {
            double x = (number(values.get(point * dimension)) + 1d) * (inputSize / 2d);
            double y = (number(values.get(point * dimension + 1)) + 1d) * (inputSize / 2d);
            double imageX = inverse[0] * x + inverse[1] * y + inverse[2];
            double imageY = inverse[3] * x + inverse[4] * y + inverse[5];
            List<Double> decoded = new ArrayList<>();
            decoded.add(imageX);
            decoded.add(imageY);
            if (dimension == 3) {
                decoded.add(number(values.get(point * dimension + 2)) * (inputSize / 2d) * inverseScale);
            }
            result.add(decoded);
        }
        return result;
    }

    /**
     * 还原坐标前检查模型输出是否为数字。
     *
     * @param value 输出向量中的单个元素
     * @return 待换算的双精度坐标分量
     */
    private static double number(Object value) {
        if (!(value instanceof Number)) throw new IllegalArgumentException("关键点输出必须为数值");
        return ((Number) value).doubleValue();
    }
}
