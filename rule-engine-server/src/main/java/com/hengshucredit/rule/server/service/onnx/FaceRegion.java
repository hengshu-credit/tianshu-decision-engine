package com.hengshucredit.rule.server.service.onnx;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 在检测、裁剪和后续识别任务之间传递原图坐标中的人脸框、置信度及关键点。 */
public final class FaceRegion {

    private final double x;
    private final double y;
    private final double width;
    private final double height;
    private final double confidence;
    private final List<List<Double>> landmarks;

    /**
     * 根据原图像素位置构造人脸区域，未传关键点时使用空列表。
     *
     * @param x 左上角横坐标
     * @param y 左上角纵坐标
     * @param width 人脸框宽度，单位像素
     * @param height 人脸框高度，单位像素
     * @param confidence 检测置信度
     * @param landmarks 依照模型约定排列的关键点坐标
     */
    public FaceRegion(double x, double y, double width, double height, double confidence,
                      List<List<Double>> landmarks) {
        this.x = x;
        this.y = y;
        this.width = width;
        this.height = height;
        this.confidence = confidence;
        this.landmarks = landmarks == null ? new ArrayList<>() : new ArrayList<>(landmarks);
    }

    /**
     * 定位裁剪框的左边界。
     *
     * @return 原图左上角横坐标，单位像素
     */
    public double getX() { return x; }
    /**
     * 定位裁剪框的上边界。
     *
     * @return 原图左上角纵坐标，单位像素
     */
    public double getY() { return y; }
    /**
     * 供裁剪和对齐计算水平范围。
     *
     * @return 人脸框宽度，单位像素
     */
    public double getWidth() { return width; }
    /**
     * 供裁剪和对齐计算垂直范围。
     *
     * @return 人脸框高度，单位像素
     */
    public double getHeight() { return height; }
    /**
     * 按检测得分排序或过滤候选时使用。
     *
     * @return 当前人脸的检测置信度
     */
    public double getConfidence() { return confidence; }
    /**
     * 为后续人脸对齐提供坐标，复制外层列表并保留各点的坐标引用。
     *
     * @return 按检测器顺序排列的关键点
     */
    public List<List<Double>> getLandmarks() { return new ArrayList<>(landmarks); }

    /**
     * 将检测结果转换为下一人脸任务可直接读取的字段。
     *
     * @return 包含 bbox、landmarks 和 confidence 的对象
     */
    public Map<String, Object> toMap() {
        Map<String, Object> bbox = new LinkedHashMap<>();
        bbox.put("x", x);
        bbox.put("y", y);
        bbox.put("width", width);
        bbox.put("height", height);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("bbox", bbox);
        result.put("landmarks", getLandmarks());
        result.put("confidence", confidence);
        return result;
    }

    /**
     * 从输入对象还原人脸区域，未提供 confidence 时兼容读取 score。
     *
     * @param value 必须包含bbox对象的单个人脸数据
     * @return 包含边界框和可选关键点的人脸区域
     */
    public static FaceRegion from(Object value) {
        if (!(value instanceof Map)) throw new IllegalArgumentException("人脸信息必须为对象");
        Map<?, ?> face = (Map<?, ?>) value;
        Object bboxValue = face.get("bbox");
        if (!(bboxValue instanceof Map)) throw new IllegalArgumentException("人脸信息缺少 bbox 对象");
        Map<?, ?> bbox = (Map<?, ?>) bboxValue;
        return new FaceRegion(number(bbox.get("x")), number(bbox.get("y")),
                number(bbox.get("width")), number(bbox.get("height")),
                number(face.containsKey("confidence") ? face.get("confidence") : face.get("score")),
                landmarks(face.get("landmarks")));
    }

    /**
     * 解析坐标或置信度，无法转成数字时拒绝该条人脸数据。
     *
     * @param value 数字或数字文本
     * @return 双精度数值，缺失时取零
     */
    private static double number(Object value) {
        if (value == null) return 0d;
        if (value instanceof Number) return ((Number) value).doubleValue();
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("人脸坐标必须为数值: " + value, e);
        }
    }

    /**
     * 依次读取每个可迭代的坐标组，忽略无法作为点读取的条目。
     *
     * @param value 人脸对象中的landmarks字段
     * @return 关键点坐标列表，未提供时为空列表
     */
    private static List<List<Double>> landmarks(Object value) {
        List<List<Double>> result = new ArrayList<>();
        if (!(value instanceof Iterable)) return result;
        for (Object pointValue : (Iterable<?>) value) {
            if (!(pointValue instanceof Iterable)) continue;
            List<Double> point = new ArrayList<>();
            for (Object coordinate : (Iterable<?>) pointValue) point.add(number(coordinate));
            result.add(point);
        }
        return result;
    }
}
