package com.hengshucredit.rule.server.service.onnx;

import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;

import java.util.List;

/** 为 ArcFace、关键点及属性模型生成符合各自训练坐标系的输入张量。 */
final class InsightFaceImageUtils {

    private static final double[][] ARCFACE_DESTINATION = {
            {38.2946d, 51.6963d}, {73.5318d, 51.5014d}, {56.0252d, 71.7366d},
            {41.5493d, 92.3655d}, {70.7299d, 92.2041d}
    };

    /** 限定为静态对齐工具，避免为每张人脸创建工具对象。 */
    private InsightFaceImageUtils() {
    }

    /**
     * 依据五个关键点对齐到标准模板，将 RGB 通道按 127.5 居中和缩放。
     *
     * @param image 已解码的原始图像
     * @param face 原图坐标系下的人脸区域
     * @return 形状为 1 × 3 × 112 × 112 的特征模型输入
     */
    static float[][][][] arcFaceTensor(Mat image, FaceRegion face) {
        List<List<Double>> landmarks = face.getLandmarks();
        if (landmarks.size() != 5) throw new IllegalArgumentException("ArcFace 识别必须提供 5 个关键点");
        Mat transform = similarityTransform(landmarks, ARCFACE_DESTINATION);
        Mat aligned = new Mat();
        Mat rgb = new Mat();
        try {
            Imgproc.warpAffine(image, aligned, transform, new Size(112, 112),
                    Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT);
            Imgproc.cvtColor(aligned, rgb, Imgproc.COLOR_BGR2RGB);
            float[][][][] tensor = new float[1][3][112][112];
            ImageTensorUtils.copyRgbChw(rgb, tensor[0],
                    new double[]{127.5d, 127.5d, 127.5d},
                    new double[]{127.5d, 127.5d, 127.5d}, 1d);
            return tensor;
        } finally {
            rgb.release();
            aligned.release();
            transform.release();
        }
    }

    /**
     * 将人脸框长边放大 1.5 倍并映射到输入中心，同时保留回到原图的逆变换。
     *
     * @param image 已解码的原始图像
     * @param face 原图坐标系下的人脸区域
     * @param size 目标图像边长，单位像素
     * @return 居中张量和坐标还原参数
     */
    static CenteredInput centeredTensor(Mat image, FaceRegion face, int size) {
        double scale = size / (Math.max(face.getWidth(), face.getHeight()) * 1.5d);
        double centerX = face.getX() + face.getWidth() / 2d;
        double centerY = face.getY() + face.getHeight() / 2d;
        Mat transform = new Mat(2, 3, CvType.CV_64F);
        transform.put(0, 0, scale, 0d, size / 2d - centerX * scale,
                0d, scale, size / 2d - centerY * scale);
        Mat inverse = new Mat();
        Imgproc.invertAffineTransform(transform, inverse);
        Mat aligned = new Mat();
        Mat rgb = new Mat();
        try {
            Imgproc.warpAffine(image, aligned, transform, new Size(size, size),
                    Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT);
            Imgproc.cvtColor(aligned, rgb, Imgproc.COLOR_BGR2RGB);
            float[][][][] tensor = new float[1][3][size][size];
            ImageTensorUtils.copyRgbChw(rgb, tensor[0], null, null, 1d);
            double[] inverseValues = new double[6];
            inverse.get(0, 0, inverseValues);
            return new CenteredInput(tensor, inverseValues);
        } finally {
            rgb.release();
            aligned.release();
            inverse.release();
            transform.release();
        }
    }

    /**
     * 根据五对关键点用奇异值分解求解旋转、统一缩放和平移。
     *
     * @param source 原图中的五个关键点
     * @param destination 按相同顺序排列的目标模板点
     * @return 调用方负责释放的 2 × 3 仿射变换矩阵
     */
    private static Mat similarityTransform(List<List<Double>> source, double[][] destination) {
        Mat equations = new Mat(10, 4, CvType.CV_64F);
        Mat targets = new Mat(10, 1, CvType.CV_64F);
        for (int i = 0; i < 5; i++) {
            if (source.get(i).size() < 2) throw new IllegalArgumentException("人脸关键点坐标无效");
            double x = source.get(i).get(0);
            double y = source.get(i).get(1);
            equations.put(i * 2, 0, x, -y, 1d, 0d);
            equations.put(i * 2 + 1, 0, y, x, 0d, 1d);
            targets.put(i * 2, 0, destination[i][0]);
            targets.put(i * 2 + 1, 0, destination[i][1]);
        }
        Mat solution = new Mat();
        try {
            if (!Core.solve(equations, targets, solution, Core.DECOMP_SVD)) {
                throw new IllegalArgumentException("无法根据 5 个关键点完成人脸对齐");
            }
            double[] values = new double[4];
            solution.get(0, 0, values);
            Mat transform = new Mat(2, 3, CvType.CV_64F);
            transform.put(0, 0, values[0], -values[1], values[2],
                    values[1], values[0], values[3]);
            return transform;
        } finally {
            solution.release();
            targets.release();
            equations.release();
        }
    }

    /** 绑定单次图像变换的张量与逆矩阵，避免解码关键点时使用其他人脸的参数。 */
    static final class CenteredInput {
        private final float[][][][] tensor;
        private final double[] inverse;

        /**
         * 保存同一次居中裁剪产生的输入和坐标变换。
         *
         * @param tensor 包含批次维度的RGB张量
         * @param inverse 逆仿射矩阵按行排列的六个系数
         */
        private CenteredInput(float[][][][] tensor, double[] inverse) {
            this.tensor = tensor;
            this.inverse = inverse;
        }

        /**
         * 供推理器读取已居中的单脸输入。
         *
         * @return 内部持有的四维浮点数组
         */
        float[][][][] getTensor() {
            return tensor;
        }

        /**
         * 解码预测坐标时读取从模型输入映射到原图的参数。
         *
         * @return 逆仿射矩阵六个系数的副本
         */
        double[] getInverse() {
            return inverse.clone();
        }
    }
}
