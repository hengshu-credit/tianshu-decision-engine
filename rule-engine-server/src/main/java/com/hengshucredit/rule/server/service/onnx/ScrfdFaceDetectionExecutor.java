package com.hengshucredit.rule.server.service.onnx;

import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.Rect;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 解析 SCRFD 三种步长上的九个输出节点，将人脸框与五个关键点还原到原图并保留原始节点。 */
public class ScrfdFaceDetectionExecutor {

    private static final int[] STRIDES = {8, 16, 32};
    private final OnnxInferenceRunner runner;

    /**
     * 使用 CPU 配置创建 SCRFD 检测器。
     *
     * @param sessionManager 按模型内容与设备配置复用会话的管理器
     */
    public ScrfdFaceDetectionExecutor(OnnxRuntimeSessionManager sessionManager) {
        this(sessionManager, OnnxRuntimeConfig.cpu());
    }

    /**
     * 按设备配置复用同一模型的推理会话。
     *
     * @param sessionManager 按模型内容与设备配置复用会话的管理器
     * @param runtimeConfig 运行设备与CUDA参数
     */
    public ScrfdFaceDetectionExecutor(OnnxRuntimeSessionManager sessionManager, OnnxRuntimeConfig runtimeConfig) {
        this.runner = new OnnxInferenceRunner(sessionManager, runtimeConfig);
    }

    /**
     * 按模型输入尺寸缩放和补边，执行检测后按阈值解码候选。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param imageBase64 原始图像的Base64编码
     * @param config 含输入尺寸与检测阈值的任务配置
     * @return 原图中的人脸列表与可序列化的节点输出
     */
    public Map<String, Object> execute(byte[] modelBytes, String imageBase64, OnnxTaskConfig config) {
        Mat image = ImageTensorUtils.decodeBase64(imageBase64);
        try {
            int inputWidth = config.getInt("inputWidth");
            int inputHeight = config.getInt("inputHeight");
            PreparedInput prepared = prepare(image, inputWidth, inputHeight);
            Map<String, Object> nativeOutputs = runner.runNative(modelBytes, prepared.tensor);
            List<FaceRegion> faces = decode(nativeOutputs, inputWidth, inputHeight, prepared.scale,
                    config.getDouble("confidenceThreshold"), config.getDouble("nmsThreshold"));
            Map<String, Object> output = new LinkedHashMap<>();
            List<Map<String, Object>> faceValues = new ArrayList<>();
            for (FaceRegion face : faces) faceValues.add(face.toMap());
            output.put("faces", faceValues);
            output.put("rawOutputs", jsonOutputs(nativeOutputs));
            return output;
        } finally {
            image.release();
        }
    }

    /**
     * 逐尺度核对输出行数，按每个网格两个锚点解码边界距离与关键点偏移，再按置信度和交并比去重。
     *
     * @param outputs 依次包含得分及框与关键点的九个节点
     * @param inputWidth 模型输入宽度，单位像素
     * @param inputHeight 模型输入高度，单位像素
     * @param scale 缩放后图像高度与原图高度的比值
     * @param threshold 最低置信度
     * @param nmsThreshold 抑制候选框的交并比阈值
     * @return 按得分从高到低保留的原图人脸区域
     */
    static List<FaceRegion> decode(Map<String, Object> outputs, int inputWidth, int inputHeight,
                                   double scale, double threshold, double nmsThreshold) {
        if (outputs.size() != 9) {
            throw new IllegalArgumentException("SCRFD 模型必须包含 9 个输出节点，实际为 " + outputs.size());
        }
        List<Object> values = new ArrayList<>(outputs.values());
        List<Candidate> candidates = new ArrayList<>();
        for (int level = 0; level < STRIDES.length; level++) {
            int stride = STRIDES[level];
            float[][] scores = matrix(values.get(level));
            float[][] boxes = matrix(values.get(level + 3));
            float[][] landmarks = matrix(values.get(level + 6));
            int gridWidth = inputWidth / stride;
            int expected = (inputHeight / stride) * gridWidth * 2;
            if (scores.length != expected || boxes.length != expected || landmarks.length != expected) {
                throw new IllegalArgumentException("SCRFD stride " + stride + " 输出尺寸与输入尺寸不匹配");
            }
            for (int index = 0; index < scores.length; index++) {
                double score = scores[index][0];
                if (score < threshold) continue;
                int location = index / 2;
                double centerX = (location % gridWidth) * stride;
                double centerY = (location / gridWidth) * stride;
                double x1 = (centerX - boxes[index][0] * stride) / scale;
                double y1 = (centerY - boxes[index][1] * stride) / scale;
                double x2 = (centerX + boxes[index][2] * stride) / scale;
                double y2 = (centerY + boxes[index][3] * stride) / scale;
                List<List<Double>> points = new ArrayList<>();
                for (int point = 0; point < 5; point++) {
                    points.add(Arrays.asList(
                            (centerX + landmarks[index][point * 2] * stride) / scale,
                            (centerY + landmarks[index][point * 2 + 1] * stride) / scale));
                }
                candidates.add(new Candidate(x1, y1, x2, y2, score, points));
            }
        }
        candidates.sort(Comparator.comparingDouble(Candidate::getScore).reversed());
        List<Candidate> kept = nms(candidates, nmsThreshold);
        List<FaceRegion> faces = new ArrayList<>();
        for (Candidate candidate : kept) {
            faces.add(new FaceRegion(candidate.x1, candidate.y1,
                    candidate.x2 - candidate.x1, candidate.y2 - candidate.y1,
                    candidate.score, candidate.landmarks));
        }
        return faces;
    }

    /**
     * 保持比例缩放后放在左上角并补零，转 RGB 后逐通道减 127.5 再除以 128。
     *
     * @param image 已解码的原始图像
     * @param inputWidth 模型输入宽度，单位像素
     * @param inputHeight 模型输入高度，单位像素
     * @return 单图张量与还原坐标所需的缩放比
     */
    private static PreparedInput prepare(Mat image, int inputWidth, int inputHeight) {
        double imageRatio = (double) image.rows() / image.cols();
        double modelRatio = (double) inputHeight / inputWidth;
        int resizedWidth;
        int resizedHeight;
        if (imageRatio > modelRatio) {
            resizedHeight = inputHeight;
            resizedWidth = (int) (resizedHeight / imageRatio);
        } else {
            resizedWidth = inputWidth;
            resizedHeight = (int) (resizedWidth * imageRatio);
        }
        double scale = (double) resizedHeight / image.rows();
        Mat resized = new Mat();
        Mat padded = Mat.zeros(inputHeight, inputWidth, CvType.CV_8UC3);
        Mat roi = padded.submat(new Rect(0, 0, resizedWidth, resizedHeight));
        Mat rgb = new Mat();
        try {
            Imgproc.resize(image, resized, new Size(resizedWidth, resizedHeight));
            resized.copyTo(roi);
            Imgproc.cvtColor(padded, rgb, Imgproc.COLOR_BGR2RGB);
            float[][][][] tensor = new float[1][3][inputHeight][inputWidth];
            ImageTensorUtils.copyRgbChw(rgb, tensor[0],
                    new double[]{127.5d, 127.5d, 127.5d},
                    new double[]{128d, 128d, 128d}, 1d);
            return new PreparedInput(tensor, scale);
        } finally {
            rgb.release();
            roi.release();
            padded.release();
            resized.release();
        }
    }

    /**
     * 按得分顺序保留与所有已选框交并比均未超限的候选。
     *
     * @param values 按得分降序排列的人脸候选
     * @param threshold 允许保留的最大交并比
     * @return 去除重叠框后的候选列表
     */
    private static List<Candidate> nms(List<Candidate> values, double threshold) {
        List<Candidate> kept = new ArrayList<>();
        for (Candidate value : values) {
            boolean suppressed = false;
            for (Candidate selected : kept) {
                if (iou(value, selected) > threshold) {
                    suppressed = true;
                    break;
                }
            }
            if (!suppressed) kept.add(value);
        }
        return kept;
    }

    /**
     * 按含首尾像素的角点坐标计算两个框的面积重合程度。
     *
     * @param first 当前候选
     * @param second 已保留的候选
     * @return 交集面积占并集面积的比例
     */
    private static double iou(Candidate first, Candidate second) {
        double width = Math.max(0d, Math.min(first.x2, second.x2) - Math.max(first.x1, second.x1) + 1d);
        double height = Math.max(0d, Math.min(first.y2, second.y2) - Math.max(first.y1, second.y1) + 1d);
        double intersection = width * height;
        double firstArea = (first.x2 - first.x1 + 1d) * (first.y2 - first.y1 + 1d);
        double secondArea = (second.x2 - second.x1 + 1d) * (second.y2 - second.y1 + 1d);
        return intersection / (firstArea + secondArea - intersection);
    }

    /**
     * 将二维浮点输出或单批三维输出统一为矩阵。
     *
     * @param value 待解析节点的原生值
     * @return 按锚点排列的浮点矩阵
     */
    private static float[][] matrix(Object value) {
        if (value instanceof float[][]) return (float[][]) value;
        if (value instanceof float[][][]) {
            float[][][] batched = (float[][][]) value;
            if (batched.length == 1) return batched[0];
        }
        throw new IllegalArgumentException("SCRFD 输出节点必须为二维浮点数组");
    }

    /**
     * 将检测器原始输出转换为可供调用者查看的列表结构。
     *
     * @param nativeOutputs 运行时返回的原始节点值
     * @return 按模型节点原名组织的输出
     */
    private static Map<String, Object> jsonOutputs(Map<String, Object> nativeOutputs) {
        Map<String, Object> values = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : nativeOutputs.entrySet()) {
            values.put(entry.getKey(), OnnxValueConverter.toJava(entry.getValue()));
        }
        return values;
    }

    /** 保存模型实际输入与缩放比例，解码时复用同一比例避免坐标偏移。 */
    private static final class PreparedInput {
        private final float[][][][] tensor;
        private final double scale;

        /**
         * 将单图预处理结果和原图换算依据关联。
         *
         * @param tensor 已归一化的四维RGB张量
         * @param scale 缩放后图像高度与原图高度的比值
         */
        private PreparedInput(float[][][][] tensor, double scale) {
            this.tensor = tensor;
            this.scale = scale;
        }
    }

    /** 表示解码后尚未去重的人脸，框使用原图中的两个对角点表示。 */
    private static final class Candidate {
        private final double x1;
        private final double y1;
        private final double x2;
        private final double y2;
        private final double score;
        private final List<List<Double>> landmarks;

        /**
         * 保留缩放还原后的角点、得分与五点坐标供去重。
         *
         * @param x1 左边界横坐标
         * @param y1 上边界纵坐标
         * @param x2 右边界横坐标
         * @param y2 下边界纵坐标
         * @param score 人脸置信度
         * @param landmarks 还原到原图的五个关键点
         */
        private Candidate(double x1, double y1, double x2, double y2, double score,
                          List<List<Double>> landmarks) {
            this.x1 = x1;
            this.y1 = y1;
            this.x2 = x2;
            this.y2 = y2;
            this.score = score;
            this.landmarks = landmarks;
        }

        /**
         * 抑制重叠框前按候选置信度排序。
         *
         * @return 当前候选的原始得分
         */
        private double getScore() {
            return score;
        }
    }
}
