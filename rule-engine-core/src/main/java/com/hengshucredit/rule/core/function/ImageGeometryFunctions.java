package com.hengshucredit.rule.core.function;

import nu.pattern.OpenCV;
import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.MatOfByte;
import org.opencv.core.Rect;
import org.opencv.core.Scalar;
import org.opencv.core.Size;
import org.opencv.imgcodecs.Imgcodecs;
import org.opencv.imgproc.Imgproc;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/** 图像坐标和通道算子。模型模板、裁剪策略及概率阈值由调用脚本传入。 */
public final class ImageGeometryFunctions {
    private static final long MAX_PIXELS = 16_000_000L;
    private static final long MAX_TENSOR_PIXELS = 1_048_576L;

    /**
     * 解码 Base64 为 OpenCV 彩色图像，允许包含 data URI 前缀。调用方用完须释放返回矩阵。
     *
     * @param encoded 图片的 Base64 文本
     * @return 解码后的 BGR 图像矩阵
     * @throws IllegalArgumentException 内容缺失、编码错误或无法解码为图片
     */
    public static Mat decodeBase64(String encoded) {
        if (encoded == null || encoded.isBlank()) throw new IllegalArgumentException("图片 Base64 不能为空");
        String value = encoded.trim();
        int comma = value.indexOf(',');
        if (value.startsWith("data:") && comma >= 0) value = value.substring(comma + 1);
        final byte[] bytes;
        try {
            bytes = Base64.getMimeDecoder().decode(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("图片 Base64 格式无效", e);
        }
        OpenCV.loadLocally();
        MatOfByte buffer = new MatOfByte(bytes);
        try {
            Mat image = Imgcodecs.imdecode(buffer, Imgcodecs.IMREAD_COLOR);
            if (image.empty()) {
                image.release();
                throw new IllegalArgumentException("Base64 内容不是有效图片");
            }
            return image;
        } finally {
            buffer.release();
        }
    }

    /**
     * 解码图片取得像素尺寸，读取后释放矩阵。
     *
     * @param image Base64 图片
     * @return 包含 width 和 height 的映射
     */
    public Map<String,Integer> imageDimensions(String image) {
        Mat decoded = decodeBase64(image);
        try {
            return Map.of("width", decoded.cols(), "height", decoded.rows());
        } finally {
            decoded.release();
        }
    }

    /**
     * 根据成对二维坐标估计包含缩放、旋转和平移的相似变换。
     *
     * @param source 至少两个源点，每点为横纵坐标列表
     * @param target 与源点顺序一致的目标点
     * @return 按行排列的 2×3 仿射矩阵六个系数
     * @throws IllegalArgumentException 点数不匹配、坐标无效或变换退化
     */
    public List<Double> pointSimilarityAffine(Object source, Object target) {
        if (!(source instanceof List<?> src) || !(target instanceof List<?> dst)
                || src.size() < 2 || src.size() != dst.size()) throw new IllegalArgumentException("源点和目标点必须成对且至少有两对");
        double sx = 0, sy = 0, tx = 0, ty = 0;
        for (int i = 0; i < src.size(); i++) {
            sx += coord(src.get(i), 0) / src.size();
            sy += coord(src.get(i), 1) / src.size();
            tx += coord(dst.get(i), 0) / dst.size();
            ty += coord(dst.get(i), 1) / dst.size();
        }
        double dot = 0, cross = 0, norm = 0;
        for (int i = 0; i < src.size(); i++) {
            double x = coord(src.get(i), 0) - sx, y = coord(src.get(i), 1) - sy;
            double u = coord(dst.get(i), 0) - tx, v = coord(dst.get(i), 1) - ty;
            dot += x * u + y * v;
            cross += x * v - y * u;
            norm += x * x + y * y;
        }
        double a = dot / norm, b = cross / norm;
        if (!Double.isFinite(a * a + b * b) || !(a * a + b * b > 0)) throw new IllegalArgumentException("对应点退化，无法求相似变换");
        return List.of(a, -b, tx - a * sx + b * sy, b, a, ty - b * sx - a * sy);
    }

    /**
     * 从二维点中读取有限的横坐标或纵坐标。
     *
     * @param point 包含两个数值的坐标列表
     * @param index 零取横坐标，一取纵坐标
     * @return 对应的坐标分量
     */
    private double coord(Object point, int index) {
        if (!(point instanceof List<?> xy) || xy.size() != 2) throw new IllegalArgumentException("坐标必须是二维列表");
        return number(xy.get(index));
    }

    /**
     * 读取变换系数、坐标或归一化参数并排除非有限值。
     *
     * @param value 输入数字
     * @return 有限的双精度数值
     */
    private static double number(Object value) {
        if (!(value instanceof Number n) || !Double.isFinite(n.doubleValue())) throw new IllegalArgumentException("需要有限数值");
        return n.doubleValue();
    }

    /**
     * 校验图像像素坐标或尺寸，拒绝负数、分数和溢出。
     *
     * @param value 输入数值
     * @return 可用 int 表示的非负整数
     */
    private static int integer(Object value) {
        double n = number(value);
        if (n < 0 || n > Integer.MAX_VALUE || n != Math.floor(n)) throw new IllegalArgumentException("图像尺寸或位置应为非负整数");
        return (int)n;
    }

    /**
     * 解析宽高并检查总像素数，防止图像运算超出尺寸限制。
     *
     * @param value 含 width 和 height 的配置
     * @param maxPixels 允许的最大像素数
     * @return 宽高均为正的 OpenCV 尺寸
     */
    private static Size size(Object value, long maxPixels) {
        if (!(value instanceof Map<?,?> map)) throw new IllegalArgumentException("尺寸需要 width、height");
        int width = integer(map.get("width")), height = integer(map.get("height"));
        if (width == 0 || height == 0 || (long)width * height > maxPixels) throw new IllegalArgumentException("图像尺寸超出算子范围");
        return new Size(width, height);
    }

    /**
     * 将六个有限系数按行写入双精度矩阵。
     *
     * @param value 仿射变换系数列表
     * @return 由调用方负责释放的 2×3 矩阵
     */
    private static Mat matrix(Object value) {
        if (!(value instanceof List<?> values) || values.size() != 6) throw new IllegalArgumentException("仿射矩阵必须包含六个有限数值");
        double[] coefficients = values.stream().mapToDouble(ImageGeometryFunctions::number).toArray();
        Mat result = new Mat(2, 3, CvType.CV_64F);
        result.put(0, 0, coefficients);
        return result;
    }

    /**
     * 对全一掩码执行仿射变换，以零填充边界后的平均值估计有效图像覆盖率。
     *
     * @param inputSize 原图像素宽高
     * @param affine 按行排列的六个变换系数
     * @param outputSize 输出像素宽高
     * @return 考虑双线性插值后的有效区域占比
     */
    public double imageAffineCoverage(Object inputSize, Object affine, Object outputSize) {
        Size source = size(inputSize, MAX_PIXELS), target = size(outputSize, MAX_TENSOR_PIXELS);
        OpenCV.loadLocally();
        Mat transform = matrix(affine);
        Mat mask = Mat.ones(source, CvType.CV_32F), result = new Mat();
        try {
            Imgproc.warpAffine(mask, result, transform, target, Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT, Scalar.all(0));
            return Core.mean(result).val[0];
        } finally {
            result.release();
            mask.release();
            transform.release();
        }
    }

    /**
     * 按指定尺寸缩放、裁剪或仿射变换图片，再按通道顺序归一化。
     *
     * @param image Base64 图片
     * @param options 含宽高、RGB 或 BGR 顺序、偏移量和除数的映射，crop 与 affine 互斥
     * @return 按通道、高度、宽度排列的三层列表
     * @throws IllegalArgumentException 配置无效、裁剪越界或归一化除数为零
     */
    public List<Object> imageTensorChw(String image, Object options) {
        Size output = size(options, MAX_TENSOR_PIXELS);
        Map<?,?> config = (Map<?,?>) options;
        Object order = config.get("order");
        if (!"RGB".equals(order) && !"BGR".equals(order)) throw new IllegalArgumentException("通道顺序应为 RGB 或 BGR");
        double offset = number(config.get("offset")), divisor = number(config.get("divisor"));
        if (divisor == 0) throw new IllegalArgumentException("像素归一化除数不能为零");
        if (config.containsKey("crop") && config.containsKey("affine")) throw new IllegalArgumentException("请选择裁剪或仿射变换");
        Mat decoded = decodeBase64(image), result = new Mat();
        try {
            if (config.containsKey("affine")) {
                Mat transform = matrix(config.get("affine"));
                try {
                    int border = Boolean.TRUE.equals(config.get("replicate")) ? Core.BORDER_REPLICATE : Core.BORDER_CONSTANT;
                    Imgproc.warpAffine(decoded, result, transform, output, Imgproc.INTER_LINEAR, border, Scalar.all(0));
                } finally { transform.release(); }
            } else if (config.get("crop") instanceof Map<?,?> box) {
                Size extent = size(box, MAX_PIXELS);
                int x = integer(box.get("x")), y = integer(box.get("y"));
                if (x + extent.width > decoded.cols() || y + extent.height > decoded.rows()) throw new IllegalArgumentException("裁剪框超出原图");
                Mat region = decoded.submat(new Rect(x, y, (int)extent.width, (int)extent.height));
                try { Imgproc.resize(region, result, output); } finally { region.release(); }
            } else {
                if (config.containsKey("crop")) throw new IllegalArgumentException("裁剪框需要 x、y、width、height");
                Imgproc.resize(decoded, result, output);
            }
            return channels(result, "RGB".equals(order), offset, divisor);
        } finally {
            result.release();
            decoded.release();
        }
    }

    /**
     * 将交错像素拆为三通道，每个像素先减偏移量再除以指定除数。
     *
     * @param image 已变换的 BGR 图像
     * @param rgb true 时倒序输出为 RGB
     * @param offset 归一化偏移量
     * @param divisor 归一化除数
     * @return 按通道组织的二维像素列表，无归一化时保留整数
     */
    private List<Object> channels(Mat image, boolean rgb, double offset, double divisor) {
        int width = image.cols(), height = image.rows();
        byte[] pixels = new byte[width * height * 3];
        image.get(0, 0, pixels);
        List<Object> channels = new ArrayList<>(3);
        for (int c = 0; c < 3; c++) {
            int channel = rgb ? 2 - c : c;
            List<Object> rows = new ArrayList<>(height);
            for (int y = 0; y < height; y++) {
                List<Number> row = new ArrayList<>(width);
                for (int x = 0; x < width; x++) {
                    int pixel = Byte.toUnsignedInt(pixels[(y * width + x) * 3 + channel]);
                    if (offset == 0 && divisor == 1) row.add(pixel);
                    else row.add((float)((pixel - offset) / divisor));
                }
                rows.add(row);
            }
            channels.add(rows);
        }
        return channels;
    }
}
