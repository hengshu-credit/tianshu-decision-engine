package com.hengshucredit.rule.server.service.onnx;

import nu.pattern.OpenCV;
import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.Rect;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;

import com.hengshucredit.rule.core.function.ImageGeometryFunctions;
import java.util.List;

/** 负责人脸任务的图像解码、裁剪、缩放及张量排布。调用方负责释放返回的原生图像。 */
public final class ImageTensorUtils {

    static {
        OpenCV.loadLocally();
    }

    /** 仅提供静态图像转换入口，避免创建没有状态的工具实例。 */
    private ImageTensorUtils() {
    }

    /** 创建 OpenCV 对象前调用，利用类初始化确保已加载原生库。 */
    static void ensureLoaded() {
        // 调用本方法会触发类初始化，确保任何 OpenCV 对象创建前原生库已加载。
    }

    /**
     * 解码普通 Base64 或带数据前缀的图片内容。
     *
     * @param encoded 图片编码字符串
     * @return 调用方使用后须释放的 OpenCV 图像
     */
    public static Mat decodeBase64(String encoded) {
        return ImageGeometryFunctions.decodeBase64(encoded);
    }

    /**
     * 按人脸框长边与扩展比例居中裁剪正方形，越出原图的区域用镜像像素补齐。
     *
     * @param image 已解码的原始图像
     * @param face 原图坐标系下的人脸区域
     * @param expansionFactor 相对于人脸框长边的放大倍数
     * @return 独立的正方形图像，使用后须释放
     */
    public static Mat expandedSquareCrop(Mat image, FaceRegion face, double expansionFactor) {
        if (image == null || image.empty()) throw new IllegalArgumentException("图片不能为空");
        if (face == null || face.getWidth() <= 0d || face.getHeight() <= 0d) {
            throw new IllegalArgumentException("人脸 bbox 尺寸无效");
        }
        int cropSize = (int) (Math.max(face.getWidth(), face.getHeight()) * expansionFactor);
        if (cropSize <= 0) throw new IllegalArgumentException("扩展后人脸尺寸无效");
        double centerX = face.getX() + face.getWidth() / 2d;
        double centerY = face.getY() + face.getHeight() / 2d;
        int x = (int) (centerX - cropSize / 2d);
        int y = (int) (centerY - cropSize / 2d);
        int x1 = Math.max(0, x);
        int y1 = Math.max(0, y);
        int x2 = Math.min(image.cols(), x + cropSize);
        int y2 = Math.min(image.rows(), y + cropSize);
        if (x2 <= x1 || y2 <= y1) throw new IllegalArgumentException("人脸 bbox 不在图片范围内");

        Mat region = image.submat(new Rect(x1, y1, x2 - x1, y2 - y1));
        Mat result = new Mat();
        try {
            Core.copyMakeBorder(region, result,
                    Math.max(0, -y), Math.max(0, y + cropSize - image.rows()),
                    Math.max(0, -x), Math.max(0, x + cropSize - image.cols()),
                    Core.BORDER_REFLECT_101);
        } finally {
            region.release();
        }
        if (result.rows() != cropSize || result.cols() != cropSize) {
            result.release();
            throw new IllegalArgumentException("扩展人脸裁剪尺寸不一致");
        }
        return result;
    }

    /**
     * 为 FaceNOX 逐脸扩展 1.5 倍并等比缩放，按 RGB 通道将像素缩放到单位区间。
     *
     * @param bgrImage 按BGR通道排列的原图
     * @param faces 按检测顺序排列的人脸信息列表
     * @return 形状为人脸数 × 3 × 128 × 128 的浮点批次
     */
    public static float[][][][] facenoxBatch(Mat bgrImage, List<FaceRegion> faces) {
        if (faces == null || faces.isEmpty()) throw new IllegalArgumentException("人脸列表不能为空");
        Mat rgbImage = new Mat();
        Imgproc.cvtColor(bgrImage, rgbImage, Imgproc.COLOR_BGR2RGB);
        try {
            float[][][][] batch = new float[faces.size()][3][128][128];
            for (int i = 0; i < faces.size(); i++) {
                Mat crop = expandedSquareCrop(rgbImage, faces.get(i), 1.5d);
                Mat resized = letterbox(crop, 128);
                crop.release();
                try {
                    copyRgbChw(resized, batch[i], null, null, 1d / 255d);
                } finally {
                    resized.release();
                }
            }
            return batch;
        } finally {
            rgbImage.release();
        }
    }

    /**
     * 为 MN3 直接裁取单张人脸并缩放到 128 像素，按训练时的 RGB 均值和标准差归一化。
     *
     * @param bgrImage 按BGR通道排列的原图
     * @param face 原图坐标系下的人脸区域
     * @return 形状为 1 × 3 × 128 × 128 的单脸输入
     */
    public static float[][][][] mn3Batch(Mat bgrImage, FaceRegion face) {
        Mat crop = directCrop(bgrImage, face);
        Mat resized = new Mat();
        Mat rgb = new Mat();
        try {
            Imgproc.resize(crop, resized, new Size(128, 128), 0d, 0d, Imgproc.INTER_CUBIC);
            Imgproc.cvtColor(resized, rgb, Imgproc.COLOR_BGR2RGB);
            float[][][][] batch = new float[1][3][128][128];
            copyRgbChw(rgb, batch[0],
                    new double[]{0.5931d, 0.4690d, 0.4229d},
                    new double[]{0.2471d, 0.2214d, 0.2157d}, 1d / 255d);
            return batch;
        } finally {
            rgb.release();
            resized.release();
            crop.release();
        }
    }

    /**
     * 把人脸框截到图像有效范围并复制像素，完全不相交时拒绝裁剪。
     *
     * @param image 已解码的原始图像
     * @param face 原图坐标系下的人脸区域
     * @return 与原图内存独立的裁剪结果，使用后须释放
     */
    public static Mat directCrop(Mat image, FaceRegion face) {
        int x1 = Math.max(0, (int) face.getX());
        int y1 = Math.max(0, (int) face.getY());
        int x2 = Math.min(image.cols(), (int) (face.getX() + face.getWidth()));
        int y2 = Math.min(image.rows(), (int) (face.getY() + face.getHeight()));
        if (x2 <= x1 || y2 <= y1) throw new IllegalArgumentException("人脸 bbox 不在图片范围内");
        Mat view = image.submat(new Rect(x1, y1, x2 - x1, y2 - y1));
        try {
            return view.clone();
        } finally {
            view.release();
        }
    }

    /**
     * 保持宽高比缩放到目标长边，镜像填充短边直到居中铺满正方形。
     *
     * @param image 待缩放的裁剪图
     * @param size 目标正方形边长，单位像素
     * @return 目标尺寸的独立图像，使用后须释放
     */
    private static Mat letterbox(Mat image, int size) {
        double ratio = (double) size / Math.max(image.rows(), image.cols());
        int height = (int) (image.rows() * ratio);
        int width = (int) (image.cols() * ratio);
        Mat resized = new Mat();
        Imgproc.resize(image, resized, new Size(width, height), 0d, 0d,
                ratio > 1d ? Imgproc.INTER_LANCZOS4 : Imgproc.INTER_AREA);
        int top = (size - height) / 2;
        int bottom = size - height - top;
        int left = (size - width) / 2;
        int right = size - width - left;
        Mat result = new Mat();
        Core.copyMakeBorder(resized, result, top, bottom, left, right, Core.BORDER_REFLECT_101);
        resized.release();
        return result;
    }

    /**
     * 先对像素统一缩放，再按可选均值与标准差归一化，写入通道优先的目标数组。
     *
     * @param rgb 三通道RGB图像
     * @param output 按通道和行列预分配的浮点数组
     * @param mean 每通道减去的均值，空时不减
     * @param std 每通道除以的标准差，空时不除
     * @param scale 读取像素时乘以的比例
     */
    public static void copyRgbChw(Mat rgb, float[][][] output, double[] mean, double[] std, double scale) {
        Mat floatImage = new Mat();
        rgb.convertTo(floatImage, CvType.CV_32FC3, scale);
        try {
            float[] pixel = new float[3];
            for (int y = 0; y < rgb.rows(); y++) {
                for (int x = 0; x < rgb.cols(); x++) {
                    floatImage.get(y, x, pixel);
                    for (int c = 0; c < 3; c++) {
                        double value = pixel[c];
                        if (mean != null) value -= mean[c];
                        if (std != null) value /= std[c];
                        output[c][y][x] = (float) value;
                    }
                }
            }
        } finally {
            floatImage.release();
        }
    }
}
