package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.math.BigDecimal;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * 编译期校验可静态确定的数值和日期区间，避免生成具有歧义的 if/else if 链。
 */
final class IntervalValidator {

    /**
     * 限制实例化，交叉表和评分卡复用静态区间校验。
     */
    private IntervalValidator() {
    }

    /**
     * 分维度校验交叉表区间，避免将不同维度的分段互相比较。
     *
     * @param dimensions 一组行维度或列维度
     */
    static void validateDimensionRanges(JSONArray dimensions) {
        if (dimensions == null) return;
        for (int i = 0; i < dimensions.size(); i++) {
            JSONObject dimension = dimensions.getJSONObject(i);
            if (dimension == null) continue;
            validateRangeSegments(dimension.getJSONArray("segments"), "维度 " + (i + 1),
                    dimension.getString("varType"));
        }
    }

    /**
     * 收集可在编译期确定的数字或日期端点，跳过动态边界后检查顺序和重叠。
     *
     * @param segments 单个维度的分段列表
     * @param scope 诊断用的维度位置
     * @param dimensionType 维度声明类型
     */
    static void validateRangeSegments(JSONArray segments, String scope, String dimensionType) {
        if (segments == null) return;
        List<Interval> intervals = new ArrayList<>();
        for (int i = 0; i < segments.size(); i++) {
            JSONObject segment = segments.getJSONObject(i);
            if (segment == null || !"range".equals(segment.getString("operator"))) continue;
            JSONObject minOperand = segment.getJSONObject("minOperand");
            JSONObject maxOperand = segment.getJSONObject("maxOperand");
            String min = staticValue(minOperand, segment.getString("min"));
            String max = staticValue(maxOperand, segment.getString("max"));
            if (min == null || max == null) continue;
            boolean dateInterval = isDateType(dimensionType)
                    || isDateType(minOperand == null ? null : minOperand.getString("valueType"))
                    || isDateType(maxOperand == null ? null : maxOperand.getString("valueType"));
            BigDecimal lower = comparableValue(min, dateInterval);
            BigDecimal upper = comparableValue(max, dateInterval);
            if (lower == null || upper == null) continue;
            intervals.add(new Interval(lower, upper, normalizeBoundary(segment.getString("rangeBoundary")), i + 1));
        }
        validate(intervals, scope);
    }

    /**
     * 校验评分卡固定区间。动态端点按执行时的值判定，显式无穷与缺少端点分开处理。
     *
     * @param thresholds 按设计顺序排列的阈值定义
     * @throws IllegalArgumentException 端点非法、区间为空或存在重叠
     */
    static void validateThresholds(JSONArray thresholds) {
        if (thresholds == null) return;
        List<Interval> intervals = new ArrayList<>();
        for (int i = 0; i < thresholds.size(); i++) {
            JSONObject threshold = thresholds.getJSONObject(i);
            String scope = "第 " + (i + 1) + " 个等级";
            if (threshold == null) throw new IllegalArgumentException(scope + "未配置");
            String op = threshold.getString("operator");
            if ("is_null".equals(op) || "not_null".equals(op)) continue;
            if (op != null && !"range".equals(op)) throw new IllegalArgumentException(scope + "判断方式无效");
            String boundary = threshold.getString("rangeBoundary");
            if (boundary != null && !boundary.equals(normalizeBoundary(boundary))) {
                throw new IllegalArgumentException(scope + "区间开闭设置无效");
            }
            BigDecimal lower = scoreBound(threshold, "min", scope + "下界");
            BigDecimal upper = scoreBound(threshold, "max", scope + "上界");
            if ((lower != null || threshold.getBooleanValue("minInfinite"))
                    && (upper != null || threshold.getBooleanValue("maxInfinite"))) {
                intervals.add(new Interval(lower, upper, normalizeBoundary(boundary), i + 1));
            }
        }
        validate(intervals, "阈值");
    }

    /** 无穷端点没有数值。动态端点由编译器检查数值类型，不能用旧的展示值代替。 */
    private static BigDecimal scoreBound(JSONObject threshold, String side, String label) {
        JSONObject operand = threshold.getJSONObject(side + "Operand");
        if (threshold.getBooleanValue(side + "Infinite")) {
            if (operand != null || threshold.get(side) != null) throw new IllegalArgumentException(label + "不能同时配置无穷和值");
            return null;
        }
        if (operand != null && !"LITERAL".equals(operand.getString("kind"))) return null;
        BigDecimal number = numberValue(staticValue(operand, threshold.getString(side)));
        if (number == null || !Double.isFinite(number.doubleValue())) {
            throw new IllegalArgumentException(label + "必须是有限数字或显式选择无穷");
        }
        return number;
    }

    /**
     * 先排除逆序和空区间，再两两检查交叠。相同端点仅允许双闭区间。
     *
     * @param intervals 同一维度或阈值组内可比较的区间
     * @param scope 诊断使用的位置说明
     * @throws IllegalArgumentException 区间无效或重叠
     */
    private static void validate(List<Interval> intervals, String scope) {
        for (Interval interval : intervals) {
            if (interval.lower == null || interval.upper == null) continue;
            int comparison = interval.lower.compareTo(interval.upper);
            if (comparison > 0 || (comparison == 0 && (!interval.leftClosed || !interval.rightClosed))) {
                throw new IllegalArgumentException(scope + "第 " + interval.index + " 个区间下界必须小于上界");
            }
        }
        for (int i = 0; i < intervals.size(); i++) {
            for (int j = i + 1; j < intervals.size(); j++) {
                if (overlaps(intervals.get(i), intervals.get(j))) {
                    throw new IllegalArgumentException(scope + "第 " + intervals.get(i).index
                            + " 个与第 " + intervals.get(j).index + " 个区间重叠");
                }
            }
        }
    }

    /**
     * 判断两个区间是否相交，共用端点时要求两侧都包含该点。
     *
     * @param left 第一个区间
     * @param right 第二个区间
     * @return 存在共同取值时为 true
     */
    private static boolean overlaps(Interval left, Interval right) {
        return !before(left, right) && !before(right, left);
    }

    /** 已确定的区间中，空下界表示负无穷，空上界表示正无穷。 */
    private static boolean before(Interval left, Interval right) {
        if (left.upper == null || right.lower == null) return false;
        int order = left.upper.compareTo(right.lower);
        return order < 0 || order == 0 && !(left.rightClosed && right.leftClosed);
    }

    /**
     * 在编译期提取可直接比较的常量边界。
     *
     * @param operand 结构化边界操作数
     * @param legacyValue 缺少操作数时采用的旧版值
     * @return 常量文本，动态表达式返回 null
     */
    private static String staticValue(JSONObject operand, String legacyValue) {
        if (operand == null) return legacyValue;
        return "LITERAL".equals(operand.getString("kind")) ? operand.getString("value") : null;
    }

    /**
     * 将阈值或端点按十进制精确解析。
     *
     * @param value 待解析文本
     * @return 十进制数，空白或格式错误时为 null
     */
    private static BigDecimal numberValue(String value) {
        if (value == null || value.trim().isEmpty()) return null;
        try {
            return new BigDecimal(value.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * 为区间顺序和重叠检查统一端点的比较尺度。
     *
     * @param value 端点文本
     * @param dateInterval 是否按日期时间解析
     * @return 数值或毫秒时间戳，无法解析时为 null
     */
    static BigDecimal comparableValue(String value, boolean dateInterval) {
        return dateInterval ? dateValue(value) : numberValue(value);
    }

    /**
     * 优先识别至少十位的整数时间戳，其余输入按完整日期格式严格解析。
     *
     * @param value 日期或时间戳文本
     * @return 毫秒数，解析失败时为 null
     */
    private static BigDecimal dateValue(String value) {
        if (value == null || value.trim().isEmpty()) return null;
        String trimmed = value.trim();
        if (trimmed.matches("^-?\\d{10,}$")) return numberValue(trimmed);
        String[] datePatterns = {
                "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm:ss.SSS",
                "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd'T'HH:mm:ss.SSS",
                "yyyy-MM-dd", "yyyy/MM/dd HH:mm:ss", "yyyy/MM/dd",
                "yyyyMMddHHmmss", "yyyyMMdd"
        };
        for (String pattern : datePatterns) {
            SimpleDateFormat format = new SimpleDateFormat(pattern);
            format.setLenient(false);
            ParsePosition position = new ParsePosition(0);
            Date parsed = format.parse(trimmed, position);
            if (parsed != null && position.getIndex() == trimmed.length()) {
                return BigDecimal.valueOf(parsed.getTime());
            }
        }
        return null;
    }

    /**
     * 判断是否需要按时间顺序比较分段。
     *
     * @param valueType 维度或端点声明类型
     * @return 属于支持的日期时间类型时为 true
     */
    private static boolean isDateType(String valueType) {
        if (valueType == null) return false;
        String normalized = valueType.trim().toUpperCase();
        return "DATE".equals(normalized) || "DATETIME".equals(normalized)
                || "TIMESTAMP".equals(normalized) || "LOCALDATE".equals(normalized)
                || "LOCALDATETIME".equals(normalized);
    }

    /**
     * 统一开闭区间标记，与脚本生成采用相同的缺省边界。
     *
     * @param rangeBoundary 原始边界标记
     * @return 合法标记，缺失或非法时为左闭右开
     */
    private static String normalizeBoundary(String rangeBoundary) {
        if ("[)".equals(rangeBoundary) || "()".equals(rangeBoundary)
                || "[]".equals(rangeBoundary) || "(]".equals(rangeBoundary)) {
            return rangeBoundary;
        }
        return "[)";
    }

    /**
     * 可在编译期比较的区间，保留端点的开闭属性及原始序号，便于报告越界和重叠位置。
     */
    private static final class Interval {
        private final BigDecimal lower;
        private final BigDecimal upper;
        private final boolean leftClosed;
        private final boolean rightClosed;
        private final int index;

        /**
         * 保存可比较端点及开闭信息，保留原下标供诊断定位。
         *
         * @param lower 下界
         * @param upper 上界
         * @param boundary 两端开闭标记
         * @param index 从一开始的原始区间序号
         */
        private Interval(BigDecimal lower, BigDecimal upper, String boundary, int index) {
            this.lower = lower;
            this.upper = upper;
            this.leftClosed = boundary.startsWith("[");
            this.rightClosed = boundary.endsWith("]");
            this.index = index;
        }
    }
}
