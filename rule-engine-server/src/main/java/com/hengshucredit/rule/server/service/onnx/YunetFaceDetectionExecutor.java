package com.hengshucredit.rule.server.service.onnx;

import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.Rect;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** 按 YuNet 输出节点名解码各尺度的分类和目标分数、人脸框及五个关键点，剔除边界外和过小的人脸。 */
public class YunetFaceDetectionExecutor {

    private static final int DIVISOR = 32;
    private static final int[] STRIDES = {8, 16, 32};
    private final OnnxInferenceRunner runner;

    /**
     * 默认使用 CPU 执行 YuNet 检测。
     *
     * @param sessionManager 按模型内容与设备配置复用会话的管理器
     */
    public YunetFaceDetectionExecutor(OnnxRuntimeSessionManager sessionManager) {
        this(sessionManager, OnnxRuntimeConfig.cpu());
    }

    /**
     * 按指定设备参数装配 YuNet 推理器。
     *
     * @param sessionManager 按模型内容与设备配置复用会话的管理器
     * @param runtimeConfig 运行设备与CUDA参数
     */
    public YunetFaceDetectionExecutor(OnnxRuntimeSessionManager sessionManager,
                                      OnnxRuntimeConfig runtimeConfig) {
        this.runner = new OnnxInferenceRunner(sessionManager, runtimeConfig);
    }

    /**
     * 读取模型声明的输入形状后预处理图片，按任务配置筛选人脸并还原原图坐标。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param imageBase64 原始图像的Base64编码
     * @param config 检测阈值和候选数量等任务设置
     * @return 包含边界框、五个关键点与置信度的人脸列表
     */
    public List<Map<String, Object>> detect(byte[] modelBytes, String imageBase64, OnnxTaskConfig config) {
        Mat bgr = ImageTensorUtils.decodeBase64(imageBase64);
        try {
            PreparedInput prepared = prepare(bgr, runner.firstInputShape(modelBytes));
            Map<String, Object> outputs = runner.runNative(modelBytes, prepared.tensor);
            return decode(outputs, prepared.imageWidth, prepared.imageHeight,
                    prepared.padWidth, prepared.padHeight,
                    config.getDouble("confidenceThreshold"), config.getDouble("nmsThreshold"),
                    config.getInt("topK"), config.getInt("minFaceSize"), 5,
                    prepared.scaleX, prepared.scaleY);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("YuNet 人脸检测失败: " + e.getMessage(), e);
        } finally {
            bgr.release();
        }
    }

    /**
     * 固定输入形状时按宽高缩放，动态形状时保留原图并向右下补零至步长要求的尺寸。
     *
     * @param bgr 解码后的BGR图片
     * @param inputShape 首个输入节点的形状
     * @return RGB 张量、原图尺寸、输入尺寸与坐标换算倍率
     */
    private static PreparedInput prepare(Mat bgr, long[] inputShape) {
        int imageWidth = bgr.cols();
        int imageHeight = bgr.rows();
        boolean fixedShape = inputShape != null && inputShape.length == 4
                && inputShape[2] > 0 && inputShape[3] > 0;
        int padWidth = fixedShape ? Math.toIntExact(inputShape[3])
                : ((imageWidth - 1) / DIVISOR + 1) * DIVISOR;
        int padHeight = fixedShape ? Math.toIntExact(inputShape[2])
                : ((imageHeight - 1) / DIVISOR + 1) * DIVISOR;
        Mat source = bgr;
        Mat resized = null;
        Mat rgb = new Mat();
        Mat padded = Mat.zeros(padHeight, padWidth, CvType.CV_8UC3);
        if (fixedShape && (imageWidth != padWidth || imageHeight != padHeight)) {
            resized = new Mat();
            Imgproc.resize(bgr, resized, new Size(padWidth, padHeight), 0d, 0d, Imgproc.INTER_LINEAR);
            source = resized;
        }
        Mat roi = padded.submat(new Rect(0, 0, source.cols(), source.rows()));
        try {
            Imgproc.cvtColor(source, rgb, Imgproc.COLOR_BGR2RGB);
            rgb.copyTo(roi);
            float[][][][] tensor = new float[1][3][padHeight][padWidth];
            ImageTensorUtils.copyRgbChw(padded, tensor[0], null, null, 1d);
            double scaleX = fixedShape ? (double) imageWidth / padWidth : 1d;
            double scaleY = fixedShape ? (double) imageHeight / padHeight : 1d;
            return new PreparedInput(tensor, imageWidth, imageHeight, padWidth, padHeight, scaleX, scaleY);
        } finally {
            roi.release();
            padded.release();
            rgb.release();
            if (resized != null) resized.release();
        }
    }

    /**
     * 用分类与目标分数的几何平均值筛选，按得分截取候选并去重，再按边界和最小尺寸过滤。
     *
     * @param outputs 按节点名称索引的原始结果
     * @param imageWidth 原图宽度，单位像素
     * @param imageHeight 原图高度，单位像素
     * @param padWidth 模型实际输入宽度，单位像素
     * @param padHeight 模型实际输入高度，单位像素
     * @param confidenceThreshold 最低综合置信度
     * @param nmsThreshold 抑制重叠框的交并比阈值
     * @param topK 抑制前最多保留的候选数，非正值不截断
     * @param minFaceSize 原图人脸框最小边长，单位像素
     * @param margin 要求与图像边缘保持的最小像素距离
     * @param scaleX 从模型横坐标还原到原图的倍率
     * @param scaleY 从模型纵坐标还原到原图的倍率
     * @return 保留原图坐标的最终检测结果
     */
    static List<Map<String, Object>> decode(Map<String, Object> outputs, int imageWidth, int imageHeight,
                                             int padWidth, int padHeight, double confidenceThreshold,
                                             double nmsThreshold, int topK, int minFaceSize, int margin,
                                             double scaleX, double scaleY) {
        List<Candidate> candidates = new ArrayList<>();
        for (int level = 0; level < STRIDES.length; level++) {
            int stride = STRIDES[level];
            float[][] cls = matrix(outputs, "cls_" + stride);
            float[][] obj = matrix(outputs, "obj_" + stride);
            float[][] bbox = matrix(outputs, "bbox_" + stride);
            float[][] kps = matrix(outputs, "kps_" + stride);
            int cols = padWidth / stride;
            int rows = padHeight / stride;
            int expected = rows * cols;
            if (cls.length != expected || obj.length != expected
                    || bbox.length != expected || kps.length != expected) {
                throw new IllegalArgumentException("YuNet stride " + stride + " 输出尺寸与输入尺寸不匹配");
            }
            for (int row = 0; row < rows; row++) {
                for (int col = 0; col < cols; col++) {
                    int index = row * cols + col;
                    double score = Math.sqrt(clamp(cls[index][0]) * clamp(obj[index][0]));
                    if (score < confidenceThreshold) continue;
                    double centerX = (col + bbox[index][0]) * stride;
                    double centerY = (row + bbox[index][1]) * stride;
                    double width = Math.exp(bbox[index][2]) * stride;
                    double height = Math.exp(bbox[index][3]) * stride;
                    List<List<Double>> landmarks = new ArrayList<>();
                    for (int point = 0; point < 5; point++) {
                        landmarks.add(Arrays.asList(
                                (double) (kps[index][point * 2] + col) * stride * scaleX,
                                (double) (kps[index][point * 2 + 1] + row) * stride * scaleY));
                    }
                    candidates.add(new Candidate((centerX - width / 2d) * scaleX,
                            (centerY - height / 2d) * scaleY,
                            width * scaleX, height * scaleY, score, landmarks));
                }
            }
        }
        candidates.sort(Comparator.comparingDouble(Candidate::getScore).reversed());
        if (topK > 0 && candidates.size() > topK) {
            candidates = new ArrayList<>(candidates.subList(0, topK));
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Candidate candidate : nms(candidates, nmsThreshold)) {
            int x = (int) candidate.x;
            int y = (int) candidate.y;
            int width = (int) candidate.width;
            int height = (int) candidate.height;
            if (x < 0 || y < 0 || x + width > imageWidth || y + height > imageHeight) continue;
            if (Math.min(Math.min(x, imageWidth - x - width),
                    Math.min(y, imageHeight - y - height)) < margin) continue;
            if (width < minFaceSize || height < minFaceSize) continue;
            result.add(new FaceRegion(x, y, width, height, candidate.score, candidate.landmarks).toMap());
        }
        return result;
    }

    /**
     * 合并分类与目标分数前将各分量截到概率区间。
     *
     * @param value 原始置信度分量
     * @return 零到一之间的分数
     */
    private static double clamp(double value) {
        return Math.max(0d, Math.min(1d, value));
    }

    /**
     * 按步长组成的节点名提取二维浮点数组，允许额外的一维单批次。
     *
     * @param outputs 按节点名称索引的原始结果
     * @param name 所需的分类或几何输出节点名
     * @return 按检测网格排列的节点矩阵
     */
    private static float[][] matrix(Map<String, Object> outputs, String name) {
        Object value = outputs.get(name);
        if (value instanceof float[][]) return (float[][]) value;
        if (value instanceof float[][][]) {
            float[][][] batched = (float[][][]) value;
            if (batched.length == 1) return batched[0];
        }
        throw new IllegalArgumentException("YuNet 缺少或无法解析输出节点 " + name);
    }

    /**
     * 按顺序比较当前候选与已保留框，抑制交并比过高的低分框。
     *
     * @param candidates 按分数降序排列的候选
     * @param threshold 允许保留的最大交并比
     * @return 去重后的候选序列
     */
    private static List<Candidate> nms(List<Candidate> candidates, double threshold) {
        List<Candidate> kept = new ArrayList<>();
        for (Candidate candidate : candidates) {
            boolean suppressed = false;
            for (Candidate selected : kept) {
                if (iou(candidate, selected) > threshold) {
                    suppressed = true;
                    break;
                }
            }
            if (!suppressed) kept.add(candidate);
        }
        return kept;
    }

    /**
     * 将原图位置和宽高转为整数后计算框的重叠比例。
     *
     * @param first 待比较的检测框
     * @param second 已选中的检测框
     * @return 交集面积与并集面积之比
     */
    private static double iou(Candidate first, Candidate second) {
        int firstX = (int) first.x;
        int firstY = (int) first.y;
        int firstWidth = (int) first.width;
        int firstHeight = (int) first.height;
        int secondX = (int) second.x;
        int secondY = (int) second.y;
        int secondWidth = (int) second.width;
        int secondHeight = (int) second.height;
        int overlapWidth = Math.max(0, Math.min(firstX + firstWidth, secondX + secondWidth)
                - Math.max(firstX, secondX));
        int overlapHeight = Math.max(0, Math.min(firstY + firstHeight, secondY + secondHeight)
                - Math.max(firstY, secondY));
        double intersection = (double) overlapWidth * overlapHeight;
        return intersection / ((double) firstWidth * firstHeight + (double) secondWidth * secondHeight - intersection);
    }

    /** 同时保存原始与输入图像尺寸，供解码时按横纵两个倍率恢复检测位置。 */
    private static final class PreparedInput {
        private final float[][][][] tensor;
        private final int imageWidth;
        private final int imageHeight;
        private final int padWidth;
        private final int padHeight;
        private final double scaleX;
        private final double scaleY;

        /**
         * 关联预处理张量、尺寸及逆向缩放参数。
         *
         * @param tensor 输入模型的四维RGB张量
         * @param imageWidth 原图宽度，单位像素
         * @param imageHeight 原图高度，单位像素
         * @param padWidth 模型实际输入宽度，单位像素
         * @param padHeight 模型实际输入高度，单位像素
         * @param scaleX 从模型横坐标还原到原图的倍率
         * @param scaleY 从模型纵坐标还原到原图的倍率
         */
        private PreparedInput(float[][][][] tensor, int imageWidth, int imageHeight,
                              int padWidth, int padHeight, double scaleX, double scaleY) {
            this.tensor = tensor;
            this.imageWidth = imageWidth;
            this.imageHeight = imageHeight;
            this.padWidth = padWidth;
            this.padHeight = padHeight;
            this.scaleX = scaleX;
            this.scaleY = scaleY;
        }
    }

    /** 保存筛选中的原图人脸框，保留浮点坐标直至执行重叠计算与最终边界检查。 */
    private static final class Candidate {
        private final double x;
        private final double y;
        private final double width;
        private final double height;
        private final double score;
        private final List<List<Double>> landmarks;

        /**
         * 将同一网格的边框、得分与关键点绑定为一个检测候选。
         *
         * @param x 左上角横坐标
         * @param y 左上角纵坐标
         * @param width 框宽度，单位像素
         * @param height 框高度，单位像素
         * @param score 分类与目标分数的几何平均值
         * @param landmarks 原图上的五个关键点
         */
        private Candidate(double x, double y, double width, double height, double score,
                          List<List<Double>> landmarks) {
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
            this.score = score;
            this.landmarks = landmarks;
        }

        /**
         * 限制候选数量及去重前按此值排序。
         *
         * @return 该人脸候选的综合得分
         */
        private double getScore() {
            return score;
        }
    }
}
