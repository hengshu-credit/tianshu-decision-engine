package com.hengshucredit.rule.core.function;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONPath;
import com.hengshucredit.rule.core.engine.RuntimeContextBridge;

import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 决策引擎通用内置函数：覆盖 JSONPath、对象、数组、字符串和数值加工。
 */
public class DecisionBuiltinFunctions {

    private static final String DEFAULT_DATETIME_PATTERN = "yyyy-MM-dd HH:mm:ss";
    private static final List<String> DATE_PATTERNS = Arrays.asList(
            "yyyy-MM-dd HH:mm:ss",
            "yyyy-MM-dd HH:mm:ss.SSS",
            "yyyy-MM-dd'T'HH:mm:ss",
            "yyyy-MM-dd'T'HH:mm:ss.SSS",
            "yyyy-MM-dd",
            "yyyy/MM/dd HH:mm:ss",
            "yyyy/MM/dd",
            "yyyyMMddHHmmss",
            "yyyyMMdd"
    );

    /**
     * 在脚本中按十进制计算加法。
     *
     * @param left 第一个加数
     * @param right 第二个加数
     * @return 两数的和
     */
    public BigDecimal numAdd(double left, double right) {
        return decimal(left).add(decimal(right));
    }

    /**
     * 在脚本中按十进制计算减法。
     *
     * @param left 被减数
     * @param right 减数
     * @return 左值减右值的差
     */
    public BigDecimal numSub(double left, double right) {
        return decimal(left).subtract(decimal(right));
    }

    /**
     * 在脚本中按十进制计算乘法。
     *
     * @param left 第一个因数
     * @param right 第二个因数
     * @return 两数的积
     */
    public BigDecimal numMul(double left, double right) {
        return decimal(left).multiply(decimal(right));
    }

    /**
     * 按给定位数执行十进制除法，采用 HALF_UP 舍入。
     *
     * @param left 被除数
     * @param right 除数
     * @param scale 小数位数，截为整数且最低为零
     * @return 舍入后的商，除数为零时返回 null
     */
    public BigDecimal numDiv(double left, double right, double scale) {
        if (right == 0d) {
            return null;
        }
        int effectiveScale = Math.max(0, (int) scale);
        return decimal(left).divide(decimal(right), effectiveScale, RoundingMode.HALF_UP);
    }

    /**
     * 使用 HALF_UP 模式调整小数位数。
     *
     * @param value 原数值
     * @param scale 保留位数，截为整数且最低为零
     * @return 舍入后的十进制数
     */
    public BigDecimal numRound(double value, double scale) {
        return decimal(value).setScale(Math.max(0, (int) scale), RoundingMode.HALF_UP);
    }

    /**
     * 提取数值大小，忽略正负号。
     *
     * @param value 原数值
     * @return 以十进制表示的绝对值
     */
    public BigDecimal numAbs(double value) {
        return decimal(value).abs();
    }

    /**
     * 在脚本中声明必须满足的条件，失败时将业务提示交给执行器提取。
     *
     * @param condition 需要成立的判断结果
     * @param message 条件不满足时展示的原因
     * @return 通过检查时为 true
     * @throws ScriptConditionException 条件为 false
     */
    public boolean requireCondition(boolean condition, String message) {
        if (!condition) throw new ScriptConditionException(message);
        return true;
    }

    /**
     * 脚本通过 requireCondition 主动拒绝时携带的异常，执行器将其业务原因单独提取给调用方。
     */
    public static final class ScriptConditionException extends IllegalArgumentException {
        /**
         * 保存脚本主动拒绝时的业务提示，供执行器区分普通运行错误。
         *
         * @param message 脚本传入的拒绝原因
         */
        private ScriptConditionException(String message) { super(message); }
    }

    /**
     * 判断输入是否为可用的有限数值。
     *
     * @param value 待检查的对象
     * @return 属于 Number 且转换为 double 后仍有限时为 true
     */
    public boolean isFiniteNumber(Object value) {
        return value instanceof Number number && Double.isFinite(number.doubleValue());
    }

    /**
     * 计算底数的指定次幂，遵循 Math.pow 的浮点规则。
     *
     * @param value 底数
     * @param exponent 指数
     * @return 乘方结果
     */
    public double numPow(double value, double exponent) {
        return Math.pow(value, exponent);
    }

    /**
     * 在包含两端的区间内检查数值。
     *
     * @param value 待比较数值
     * @param min 下界
     * @param max 上界
     * @return 大于等于下界且小于等于上界时为 true
     */
    public boolean numBetween(double value, double min, double max) {
        return value >= min && value <= max;
    }

    /**
     * 从两个双精度数中选择上限值。
     *
     * @param left 第一个候选数
     * @param right 第二个候选数
     * @return 较大值，含 NaN 时为 NaN
     */
    public double numMax(double left, double right) {
        return Math.max(left, right);
    }

    /**
     * 从两个双精度数中选择下限值。
     *
     * @param left 第一个候选数
     * @param right 第二个候选数
     * @return 较小值，含 NaN 时为 NaN
     */
    public double numMin(double left, double right) {
        return Math.min(left, right);
    }

    /**
     * 按弧度计算正弦。
     *
     * @param value 以弧度表示的角度
     * @return 对应的正弦值
     */
    public double numSin(double value) {
        return Math.sin(value);
    }

    /**
     * 按弧度计算余弦。
     *
     * @param value 以弧度表示的角度
     * @return 对应的余弦值
     */
    public double numCos(double value) {
        return Math.cos(value);
    }

    /**
     * 按弧度计算正切。
     *
     * @param value 以弧度表示的角度
     * @return 对应的正切值
     */
    public double numTan(double value) {
        return Math.tan(value);
    }

    /**
     * 通过正切的倒数计算余切。
     *
     * @param value 以弧度表示的角度
     * @return 余切值，正切为零时为浮点无穷值
     */
    public double numCot(double value) {
        return 1d / Math.tan(value);
    }

    /**
     * 计算自然对数。
     *
     * @param value 真数
     * @return 以 e 为底的对数，零返回负无穷，负数返回 NaN
     */
    public double numLn(double value) {
        return Math.log(value);
    }

    /**
     * 计算常用对数。
     *
     * @param value 真数
     * @return 以十为底的对数，零返回负无穷，负数返回 NaN
     */
    public double numLog10(double value) {
        return Math.log10(value);
    }

    /**
     * 将数值向正无穷方向取整。
     *
     * @param value 待取整数值
     * @return 不小于原值的最小整数，以 double 返回
     */
    public double numCeil(double value) {
        return Math.ceil(value);
    }

    /**
     * 将数值向负无穷方向取整。
     *
     * @param value 待取整数值
     * @return 不大于原值的最大整数，以 double 返回
     */
    public double numFloor(double value) {
        return Math.floor(value);
    }

    /**
     * 以点积除以两向量长度之积，比较两个特征向量的方向。
     *
     * @param leftEmbedding 第一组特征分量
     * @param rightEmbedding 相同维度的第二组特征分量
     * @return 余弦相似度
     * @throws IllegalArgumentException 维度为空或不一致、分量非数字或存在零向量
     */
    public double cosineSimilarity(Object leftEmbedding, Object rightEmbedding) {
        List<Object> left = toElements(leftEmbedding);
        List<Object> right = toElements(rightEmbedding);
        if (left.isEmpty() || left.size() != right.size()) {
            throw new IllegalArgumentException("向量维度必须一致且不能为空");
        }
        double dot = 0d;
        double leftNorm = 0d;
        double rightNorm = 0d;
        for (int i = 0; i < left.size(); i++) {
            BigDecimal leftValue = toBigDecimal(left.get(i));
            BigDecimal rightValue = toBigDecimal(right.get(i));
            if (leftValue == null || rightValue == null) {
                throw new IllegalArgumentException("向量元素必须为数值");
            }
            double leftNumber = leftValue.doubleValue();
            double rightNumber = rightValue.doubleValue();
            dot += leftNumber * rightNumber;
            leftNorm += leftNumber * leftNumber;
            rightNorm += rightNumber * rightNumber;
        }
        if (leftNorm == 0d || rightNorm == 0d) {
            throw new IllegalArgumentException("零向量无法计算余弦相似度");
        }
        return dot / (Math.sqrt(leftNorm) * Math.sqrt(rightNorm));
    }

    /**
     * 计算真人与伪造两类原始分值之差，差值达到阈值即判为真人。
     *
     * @param logits 按真人、伪造顺序排列的两个模型分值
     * @param threshold 真人分值减伪造分值的最小通过阈值
     * @return 原始分值、差值、差值绝对值和互补的判定标记
     * @throws IllegalArgumentException 输入不含两个可解析的数字
     */
    public Map<String, Object> facenoxLiveness(Object logits, double threshold) {
        List<Object> values = toElements(logits);
        if (values.size() != 2) {
            throw new IllegalArgumentException("facenox logits 必须包含 realLogit 和 spoofLogit 两个数值");
        }
        BigDecimal realLogit = toBigDecimal(values.get(0));
        BigDecimal spoofLogit = toBigDecimal(values.get(1));
        if (realLogit == null || spoofLogit == null) {
            throw new IllegalArgumentException("facenox logits 必须为数值");
        }
        double logitDiff = realLogit.subtract(spoofLogit).doubleValue();
        boolean real = logitDiff >= threshold;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("logits", logits);
        result.put("realLogit", realLogit.doubleValue());
        result.put("spoofLogit", spoofLogit.doubleValue());
        result.put("logitDiff", logitDiff);
        result.put("confidence", Math.abs(logitDiff));
        result.put("isReal", real);
        result.put("isSpoof", !real);
        return result;
    }

    /**
     * 对批量推理结果依次执行活体判定。
     *
     * @param results 各项含 logits 字段的模型输出序列
     * @param threshold 所有样本共用的差值阈值
     * @return 与输入顺序一致的逐项判定
     */
    public List<Map<String, Object>> facenoxLivenessList(Object results, double threshold) {
        List<Map<String, Object>> livenessResults = new ArrayList<>();
        for (Object result : toElements(results)) {
            livenessResults.add(facenoxLiveness(objGet(result, "logits"), threshold));
        }
        return livenessResults;
    }

    /**
     * 按 Math.round 取最近整数，恰好居中时取较大的整数。
     *
     * @param value 待取整数值
     * @return 转为 double 的整数结果
     */
    public double numRoundInteger(double value) {
        return Math.round(value);
    }

    /**
     * 读取 Java 字符串的 UTF-16 长度。
     *
     * @param text 待统计文本
     * @return 代码单元数，null 返回零
     */
    public int strLength(String text) {
        return text == null ? 0 : text.length();
    }

    /**
     * 使用 String.trim 去除两端空白，保留中间内容。
     *
     * @param text 原始文本
     * @return 裁剪结果，null 仍为 null
     */
    public String strTrim(String text) {
        return text == null ? null : text.trim();
    }

    /**
     * 按字面内容区分大小写查找子串。
     *
     * @param text 待检索文本
     * @param keyword 目标子串
     * @return 找到时为 true，任一参数为 null 时为 false
     */
    public boolean strContains(String text, String keyword) {
        return text != null && keyword != null && text.contains(keyword);
    }

    /**
     * 使用正则表达式替换所有匹配片段。
     *
     * @param text 原始文本
     * @param regex Java 正则表达式
     * @param replacement 可含捕获组引用的替换文本
     * @return 替换结果，匹配或替换出错时返回原文
     * @throws IllegalArgumentException 文本和模式均存在但替换值为 null
     */
    public String strReplace(String text, String regex, String replacement) {
        if (text == null || regex == null) {
            return text;
        }
        if (replacement == null) {
            throw new IllegalArgumentException("strReplace replacement 不能为 null");
        }
        try {
            return text.replaceAll(regex, replacement);
        } catch (Exception e) {
            return text;
        }
    }

    /**
     * 从第一次正则匹配中提取指定捕获组。
     *
     * @param text 待检索文本
     * @param regex Java 正则表达式
     * @param groupIndex 组下标，零表示整个匹配，负数按零处理
     * @return 捕获文本，未匹配、组越界或模式非法时为 null
     */
    public String strRegexExtract(String text, String regex, double groupIndex) {
        if (text == null || regex == null) {
            return null;
        }
        try {
            Matcher matcher = Pattern.compile(regex).matcher(text);
            int index = Math.max(0, (int) groupIndex);
            if (matcher.find() && index <= matcher.groupCount()) {
                return matcher.group(index);
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    /**
     * 按字面分隔符拆分文本，保留连续分隔符及末尾产生的空项。
     *
     * @param text 原始文本，null 返回空列表
     * @param delimiter 分隔符，空串表示不拆分
     * @return 按原顺序排列的文本片段
     * @throws IllegalArgumentException 文本存在但分隔符为 null
     */
    public List<String> strSplit(String text, String delimiter) {
        List<String> result = new ArrayList<>();
        if (text == null) {
            return result;
        }
        if (delimiter == null) {
            throw new IllegalArgumentException("strSplit delimiter 不能为 null");
        }
        if (delimiter.isEmpty()) {
            result.add(text);
            return result;
        }
        String[] parts = text.split(Pattern.quote(delimiter), -1);
        for (String part : parts) {
            result.add(part);
        }
        return result;
    }

    /**
     * 用指定分隔符拼接元素，空引用保留其位置但不写入文本。
     *
     * @param values 待拼接的序列或标量
     * @param delimiter 元素间分隔符
     * @return 拼接文本，空序列返回空串
     * @throws IllegalArgumentException 分隔符为 null
     */
    public String strJoin(Object values, String delimiter) {
        if (delimiter == null) {
            throw new IllegalArgumentException("strJoin delimiter 不能为 null");
        }
        String sep = delimiter;
        StringBuilder sb = new StringBuilder();
        List<Object> list = toElements(values);
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append(sep);
            }
            Object value = list.get(i);
            if (value != null) {
                sb.append(value);
            }
        }
        return sb.toString();
    }

    /**
     * 将两端位置限制在文本范围内，反向指定时交换起止位置。
     *
     * @param text 原始文本
     * @param start 起始下标，从零开始
     * @param end 结束下标，不含该位置
     * @return 截取的子串，原文为 null 时返回 null
     */
    public String strSubstring(String text, double start, double end) {
        if (text == null) return null;
        int from = clampIndex((int) start, text.length());
        int to = clampIndex((int) end, text.length());
        return text.substring(Math.min(from, to), Math.max(from, to));
    }

    /**
     * 从指定位置截取到末尾，越界位置收敛到最近端点。
     *
     * @param text 原始文本
     * @param start 从零开始的起始下标
     * @return 后半段文本，原文为 null 时返回 null
     */
    public String strSubstringFrom(String text, double start) {
        if (text == null) return null;
        return text.substring(clampIndex((int) start, text.length()));
    }

    /**
     * 从开头截取到指定位置之前，越界位置收敛到最近端点。
     *
     * @param text 原始文本
     * @param end 不包含的结束下标
     * @return 前半段文本，原文为 null 时返回 null
     */
    public String strSubstringTo(String text, double end) {
        if (text == null) return null;
        return text.substring(0, clampIndex((int) end, text.length()));
    }

    /**
     * 按 Locale.ROOT 转换为小写，避免受运行环境地区设置影响。
     *
     * @param text 原始文本
     * @return 小写文本，null 保持不变
     */
    public String strLower(String text) {
        return text == null ? null : text.toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * 按 Locale.ROOT 转换为大写，避免受运行环境地区设置影响。
     *
     * @param text 原始文本
     * @return 大写文本，null 保持不变
     */
    public String strUpper(String text) {
        return text == null ? null : text.toUpperCase(java.util.Locale.ROOT);
    }

    /**
     * 读取指定位置的单个 UTF-16 代码单元。
     *
     * @param text 原始文本
     * @param index 从零开始的下标，取整数部分
     * @return 单字符文本，越界或输入为 null 时为 null
     */
    public String strCharAt(String text, double index) {
        if (text == null) return null;
        int value = (int) index;
        return value >= 0 && value < text.length() ? String.valueOf(text.charAt(value)) : null;
    }

    /**
     * 从头查找目标子串的首次出现位置。
     *
     * @param text 原始文本
     * @param target 待查子串
     * @return 从零开始的下标，未找到或输入缺失时为 -1
     */
    public long strIndexOf(String text, String target) {
        return text == null || target == null ? -1L : text.indexOf(target);
    }

    /**
     * 从尾部查找目标子串的最后出现位置。
     *
     * @param text 原始文本
     * @param target 待查子串
     * @return 从零开始的下标，未找到或输入缺失时为 -1
     */
    public long strLastIndexOf(String text, String target) {
        return text == null || target == null ? -1L : text.lastIndexOf(target);
    }

    /**
     * 逐字替换所有相同子串，正则特殊字符按普通文本处理。
     *
     * @param text 原始文本
     * @param target 待替换的字面子串
     * @param replacement 替换文本
     * @return 替换结果，原文或目标为 null 时返回原文
     * @throws IllegalArgumentException 原文和目标存在但替换文本为 null
     */
    public String strReplaceLiteral(String text, String target, String replacement) {
        if (text == null || target == null) return text;
        if (replacement == null) {
            throw new IllegalArgumentException("strReplaceLiteral replacement 不能为 null");
        }
        return text.replace(target, replacement);
    }

    /**
     * 读取数组、容器或文本的大小，JSON 文本先尝试解析。
     *
     * @param values 原始值
     * @return 元素数或文本长度，null 返回零，其他标量返回一
     */
    public long arrSize(Object values) {
        return sizeOf(values);
    }

    /**
     * 按位置读取序列元素，负数从末尾倒数。
     *
     * @param values 可转换为序列的值
     * @param index 取整数部分，零表示首项，-1 表示末项
     * @return 指定位置的元素，越界时为 null
     */
    public Object arrGet(Object values, double index) {
        List<Object> list = toElements(values);
        int idx = (int) index;
        if (idx < 0) {
            idx = list.size() + idx;
        }
        return idx >= 0 && idx < list.size() ? list.get(idx) : null;
    }

    /**
     * 从转换后的序列读取第一项。
     *
     * @param values 原始容器或标量
     * @return 首个元素，空序列返回 null
     */
    public Object arrFirst(Object values) {
        return arrGet(values, 0);
    }

    /**
     * 从转换后的序列读取最后一项。
     *
     * @param values 原始容器或标量
     * @return 末尾元素，空序列返回 null
     */
    public Object arrLast(Object values) {
        return arrGet(values, -1);
    }

    /**
     * 按内置相等规则去重，数值相同的数字和数字文本保留首次出现项。
     *
     * @param values 待去重序列
     * @return 保留首次出现顺序的新列表
     */
    public List<Object> arrDistinct(Object values) {
        List<Object> result = new ArrayList<>();
        for (Object item : toElements(values)) {
            boolean exists = false;
            for (Object kept : result) {
                if (valueEquals(kept, item)) {
                    exists = true;
                    break;
                }
            }
            if (!exists) {
                result.add(item);
            }
        }
        return result;
    }

    /**
     * 在副本中排序，可同时转为数值的元素按数值比较，否则按文本比较。
     *
     * @param values 待排序序列
     * @param direction DESC 为降序，其他值为升序
     * @return 排序后的新列表
     */
    public List<Object> arrSort(Object values, String direction) {
        List<Object> result = new ArrayList<>(toElements(values));
        final boolean desc = direction != null && "DESC".equalsIgnoreCase(direction.trim());
        result.sort(new Comparator<Object>() {
            /**
             * 按本次选择的升降方向比较两个数组元素。
             *
             * @param left 第一项
             * @param right 第二项
             * @return 负数表示第一项应排在前面
             */
            @Override
            public int compare(Object left, Object right) {
                int compared = compareValue(left, right);
                return desc ? -compared : compared;
            }
        });
        return result;
    }

    /**
     * 按内置相等规则逐项检查序列成员。
     *
     * @param values 待检查序列
     * @param target 待查找的值
     * @return 存在相等元素时为 true
     */
    public boolean arrContains(Object values, Object target) {
        for (Object item : toElements(values)) {
            if (valueEquals(item, target)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 使用与排序相同的比较规则选择较大元素。
     *
     * @param values 候选元素序列
     * @return 选中的原始元素，空序列返回 null
     */
    public Object arrMax(Object values) {
        return arrayExtreme(values, true);
    }

    /**
     * 使用与排序相同的比较规则选择较小元素。
     *
     * @param values 候选元素序列
     * @return 选中的原始元素，空序列返回 null
     */
    public Object arrMin(Object values) {
        return arrayExtreme(values, false);
    }

    /**
     * 复制序列后在末尾追加一个元素。
     *
     * @param values 原始序列
     * @param value 要追加的值
     * @return 包含新元素的列表
     */
    public List<Object> arrAdd(Object values, Object value) {
        List<Object> result = new ArrayList<>(toElements(values));
        result.add(value);
        return result;
    }

    /**
     * 过滤所有与给定值相等的元素，保留其余顺序。
     *
     * @param values 原始序列
     * @param value 按内置相等规则匹配的值
     * @return 过滤后的新列表
     */
    public List<Object> arrRemove(Object values, Object value) {
        List<Object> result = new ArrayList<>();
        for (Object item : toElements(values)) {
            if (!valueEquals(item, value)) result.add(item);
        }
        return result;
    }

    /**
     * 提取对象字段作为排序键，在序列副本上执行排序。
     *
     * @param values 待排序的对象序列
     * @param path 相对于每项的字段路径
     * @param direction DESC 为降序，其他值为升序
     * @return 按路径取值排序后的新列表
     */
    public List<Object> arrSortBy(Object values, final String path, String direction) {
        List<Object> result = new ArrayList<>(toElements(values));
        final boolean desc = direction != null && "DESC".equalsIgnoreCase(direction.trim());
        result.sort(new Comparator<Object>() {
            /**
             * 按指定方向比较两个元素路径对应的值。
             *
             * @param left 第一个对象
             * @param right 第二个对象
             * @return 负数表示第一个对象应排在前面
             */
            @Override
            public int compare(Object left, Object right) {
                int compared = compareValue(readByPath(left, path), readByPath(right, path));
                return desc ? -compared : compared;
            }
        });
        return result;
    }

    /**
     * 依次读取每项的同一路径，未取到值的位置保留 null。
     *
     * @param values 对象序列
     * @param path 相对于每项的字段路径
     * @return 与输入顺序一致的取值列表
     */
    public List<Object> arrPluck(Object values, String path) {
        List<Object> result = new ArrayList<>();
        for (Object item : toElements(values)) result.add(readByPath(item, path));
        return result;
    }

    /**
     * 判断按序列规则展开后是否没有元素。
     *
     * @param values 可转换为序列的值
     * @return 空引用或展开结果为空时为 true
     */
    public boolean arrIsEmpty(Object values) {
        return toElements(values).isEmpty();
    }

    /**
     * 尝试将 JSON 文本解析为脚本可访问的对象。
     *
     * @param text 原始 JSON 文本
     * @return 解析结果，输入空白或解析失败时为 null
     */
    public Object jsonParse(String text) {
        if (text == null || text.trim().isEmpty()) {
            return null;
        }
        try {
            return JSON.parse(text);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 从 JSON 文本或对象按路径提取数据。
     *
     * @param json JSON 文本或已解析对象
     * @param path 完整 JSONPath 或相对路径，空白表示根值
     * @return 路径对应的值，未命中或解析失败时为 null
     */
    public Object jsonGet(Object json, String path) {
        return readByPath(json, path);
    }

    /**
     * 将 JSON 路径取值展开为列表，映射取值集合，标量作为单项。
     *
     * @param json JSON 文本或对象
     * @param path 目标字段路径
     * @return 展开后的列表，路径缺失时为空
     */
    public List<Object> jsonList(Object json, String path) {
        return toElements(readByPath(json, path));
    }

    /**
     * 判断 JSON 路径是否存在，非空输入的空白路径表示根节点。
     *
     * @param json JSON 文本或对象
     * @param path 待检查路径
     * @return 路径存在时为 true，查询异常时回退到非空值判断
     */
    public boolean jsonExists(Object json, String path) {
        if (json == null) {
            return false;
        }
        if (path == null || path.trim().isEmpty()) {
            return true;
        }
        try {
            Object source = parseJsonTextIfNeeded(json);
            return JSONPath.contains(source, normalizeJsonPath(path));
        } catch (Exception e) {
            return readByPath(json, path) != null;
        }
    }

    /**
     * 统计 JSON 路径取值按序列规则展开后的项数。
     *
     * @param json JSON 文本或对象
     * @param path 目标字段路径
     * @return 元素总数，未命中时为零
     */
    public long jsonCount(Object json, String path) {
        return toElements(readByPath(json, path)).size();
    }

    /**
     * 对路径取值中的数字和可解析的数字文本求和。
     *
     * @param json JSON 文本或对象
     * @param path 目标字段路径
     * @return 十进制总和，无有效数值时为零
     */
    public BigDecimal jsonSum(Object json, String path) {
        BigDecimal total = BigDecimal.ZERO;
        for (Object item : toElements(readByPath(json, path))) {
            BigDecimal number = toBigDecimal(item);
            if (number != null) {
                total = total.add(number);
            }
        }
        return total;
    }

    /**
     * 仅对路径取值中的有效数值求算术平均，保留十位小数。
     *
     * @param json JSON 文本或对象
     * @param path 目标字段路径
     * @return 按 HALF_UP 舍入的均值，无有效数值时为 null
     */
    public BigDecimal jsonAvg(Object json, String path) {
        BigDecimal total = BigDecimal.ZERO;
        int count = 0;
        for (Object item : toElements(readByPath(json, path))) {
            BigDecimal number = toBigDecimal(item);
            if (number != null) {
                total = total.add(number);
                count++;
            }
        }
        return count == 0 ? null : total.divide(BigDecimal.valueOf(count), 10, RoundingMode.HALF_UP);
    }

    /**
     * 跳过无法转换为数字的元素，查找路径取值中的最小值。
     *
     * @param json JSON 文本或对象
     * @param path 目标字段路径
     * @return 最小十进制数，无有效数值时为 null
     */
    public BigDecimal jsonMin(Object json, String path) {
        BigDecimal best = null;
        for (Object item : toElements(readByPath(json, path))) {
            BigDecimal number = toBigDecimal(item);
            if (number != null && (best == null || number.compareTo(best) < 0)) {
                best = number;
            }
        }
        return best;
    }

    /**
     * 跳过无法转换为数字的元素，查找路径取值中的最大值。
     *
     * @param json JSON 文本或对象
     * @param path 目标字段路径
     * @return 最大十进制数，无有效数值时为 null
     */
    public BigDecimal jsonMax(Object json, String path) {
        BigDecimal best = null;
        for (Object item : toElements(readByPath(json, path))) {
            BigDecimal number = toBigDecimal(item);
            if (number != null && (best == null || number.compareTo(best) > 0)) {
                best = number;
            }
        }
        return best;
    }

    /**
     * 按对象路径访问字段或数组元素。
     *
     * @param object 对象或 JSON 文本
     * @param path 可省略根标记的字段路径
     * @return 字段值，读取失败时为 null
     */
    public Object objGet(Object object, String path) {
        return readByPath(object, path);
    }

    /**
     * 读取对象字段，未找到和显式空值均使用备用值。
     *
     * @param object 对象或 JSON 文本
     * @param path 目标字段路径
     * @param fallback 读取得到 null 时的替代值
     * @return 非空字段值或备用值
     */
    public Object objGetOrDefault(Object object, String path, Object fallback) {
        Object value = readByPath(object, path);
        return value == null ? fallback : value;
    }

    /**
     * 复用 JSON 路径检查规则判断对象中是否存在字段。
     *
     * @param object 待检查对象
     * @param path 目标字段路径
     * @return 存在该路径时为 true
     */
    public boolean objHas(Object object, String path) {
        return jsonExists(object, path);
    }

    /**
     * 读取对象大小，识别 JSON 文本中的映射和列表。
     *
     * @param object 对象或文本
     * @return 映射条目数、序列长度或文本长度，null 为零，其他标量为一
     */
    public long objSize(Object object) {
        return sizeOf(parseJsonTextIfNeeded(object));
    }

    /**
     * 按映射迭代顺序提取所有键。
     *
     * @param object 映射或 JSON 对象文本
     * @return 键列表，非映射输入返回空列表
     */
    public List<Object> objKeys(Object object) {
        Object value = parseJsonTextIfNeeded(object);
        List<Object> keys = new ArrayList<>();
        if (value instanceof Map) {
            keys.addAll(((Map<?, ?>) value).keySet());
        }
        return keys;
    }

    /**
     * 按映射迭代顺序提取所有值，保留重复项。
     *
     * @param object 映射或 JSON 对象文本
     * @return 值列表，非映射输入返回空列表
     */
    public List<Object> objValues(Object object) {
        Object value = parseJsonTextIfNeeded(object);
        List<Object> values = new ArrayList<>();
        if (value instanceof Map) {
            values.addAll(((Map<?, ?>) value).values());
        }
        return values;
    }

    /**
     * 将脚本值序列化为 JSON 文本。
     *
     * @param value 需转换的对象、集合或标量
     * @return JSON 字符串
     */
    public String toJson(Object value) {
        return JSON.toJSONString(value);
    }

    /**
     * 在映射副本上新增或覆盖一个直接键。
     *
     * @param source 映射或 JSON 对象文本，null 按空映射处理
     * @param key 原样写入的键
     * @param value 关联值
     * @return 包含更新的新映射
     */
    public Map<String, Object> mapPut(Object source, String key, Object value) {
        Map<String, Object> result = toMapValue(source);
        result.put(key, value);
        return result;
    }

    /**
     * 从映射副本删除指定直接键。
     *
     * @param source 映射或 JSON 对象文本
     * @param key 待移除的键
     * @return 移除该键后的新映射
     */
    public Map<String, Object> mapRemove(Object source, String key) {
        Map<String, Object> result = toMapValue(source);
        result.remove(key);
        return result;
    }

    /**
     * 检查映射中的直接键，键包含点号时仍按完整名称匹配。
     *
     * @param source 映射或 JSON 对象文本
     * @param key 待检查的键
     * @return 存在该键时为 true，值允许为 null
     */
    public boolean mapHasKey(Object source, String key) {
        return toMapValue(source).containsKey(key);
    }

    /**
     * 按直接键读取映射，不展开路径。
     *
     * @param source 映射或 JSON 对象文本
     * @param key 完整键名
     * @return 对应的值，未找到时为 null
     */
    public Object mapGet(Object source, String key) {
        return toMapValue(source).get(key);
    }

    /**
     * 统计转换为字符串键映射后的条目数。
     *
     * @param source 映射或 JSON 对象文本
     * @return 条目总数，null 为零
     */
    public long mapSize(Object source) {
        return toMapValue(source).size();
    }

    /**
     * 提取统一转成字符串的映射键。
     *
     * @param source 映射或 JSON 对象文本
     * @return 按迭代顺序排列的键列表
     */
    public List<Object> mapKeys(Object source) {
        return new ArrayList<Object>(toMapValue(source).keySet());
    }

    /**
     * 提取字符串键映射中的值。
     *
     * @param source 映射或 JSON 对象文本
     * @return 按迭代顺序排列的值列表
     */
    public List<Object> mapValues(Object source) {
        return new ArrayList<>(toMapValue(source).values());
    }

    /**
     * 为脚本新建保留插入顺序的映射。
     *
     * @return 可写的空 LinkedHashMap
     */
    public Map<String, Object> newMap() {
        return new LinkedHashMap<>();
    }

    /**
     * 为脚本创建可追加元素的列表。
     *
     * @return 可写的空 ArrayList
     */
    public List<Object> newList() {
        return new ArrayList<>();
    }

    /**
     * 按输入的容器类别创建空实例，数组保留分量类型。
     *
     * @param source 作为类型参考的原容器
     * @return 空映射、集合、列表或数组，非容器返回 null
     */
    public Object newLike(Object source) {
        if (source instanceof Map) return new LinkedHashMap<>();
        if (source instanceof Set) return new LinkedHashSet<>();
        if (source instanceof Collection) return new ArrayList<>();
        if (source != null && source.getClass().isArray()) {
            return Array.newInstance(source.getClass().getComponentType(), 0);
        }
        return null;
    }

    /**
     * 将非空脚本值转换为文本。
     *
     * @param value 待转换值
     * @return 字符串表示，null 保持为空引用
     */
    public String toStringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 将数值或数字文本显式转换为十进制数。
     *
     * @param value 待转换的数字或文本
     * @return 转换后的 BigDecimal
     * @throws IllegalArgumentException 输入无法转换为数值
     */
    public BigDecimal toNumberValue(Object value) {
        BigDecimal result = toBigDecimal(value);
        if (result == null) throw new IllegalArgumentException("无法转换为数值: " + value);
        return result;
    }

    /**
     * 转换布尔值、数字或真假文本，数字非零为真。
     *
     * @param value 布尔值、数值或不区分大小写的 true、false 文本
     * @return 转换后的布尔值
     * @throws IllegalArgumentException 输入无法识别为布尔值
     */
    public Boolean toBooleanValue(Object value) {
        if (value instanceof Boolean) return (Boolean) value;
        if (value instanceof Number) return BigDecimal.ZERO.compareTo(toNumberValue(value)) != 0;
        String text = value == null ? "" : String.valueOf(value).trim();
        if ("true".equalsIgnoreCase(text)) return Boolean.TRUE;
        if ("false".equalsIgnoreCase(text)) return Boolean.FALSE;
        throw new IllegalArgumentException("无法转换为布尔值: " + value);
    }

    /**
     * 将集合、数组或映射值展开为列表，普通标量作为单项。
     *
     * @param value 原始值，JSON 文本先解析
     * @return 新的可写列表，null 对应空列表
     */
    public List<Object> toListValue(Object value) {
        return new ArrayList<>(toElements(value));
    }

    /**
     * 将映射复制到有序的新映射中，键统一转为字符串。
     *
     * @param value 映射或 JSON 对象文本
     * @return 新映射，null 对应空映射
     * @throws IllegalArgumentException 非空输入无法解析为映射
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> toMapValue(Object value) {
        Object parsed = parseJsonTextIfNeeded(value);
        if (parsed == null) return new LinkedHashMap<>();
        if (!(parsed instanceof Map)) throw new IllegalArgumentException("无法转换为 Map: " + value);
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) parsed).entrySet()) {
            result.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return result;
    }

    /**
     * 读取系统默认时区的当前日期。
     *
     * @return ISO 本地日期文本，例如 2026-12-17
     */
    public String currentDate() {
        return RuntimeContextBridge.businessTime().toLocalDate().format(DateTimeFormatter.ISO_LOCAL_DATE);
    }

    /**
     * 读取系统默认时区的当前日期和时间。
     *
     * @return 格式为 yyyy-MM-dd HH:mm:ss 的本地时间
     */
    public String currentDateTime() {
        return RuntimeContextBridge.businessTime().format(DateTimeFormatter.ofPattern(DEFAULT_DATETIME_PATTERN));
    }

    /**
     * 解析日期后按目标格式输出。
     *
     * @param date 日期对象、毫秒时间戳或可识别的日期文本
     * @param pattern 输出格式，空白或无效时使用默认格式
     * @return 格式化结果，无法解析时为 null
     */
    public String dateFormat(Object date, String pattern) {
        LocalDateTime value = toDateTime(date, null);
        if (value == null) {
            return null;
        }
        return formatDateTime(value, pattern);
    }

    /**
     * 将日期文本从指定输入格式转换到输出格式。
     *
     * @param text 待转换的日期文本
     * @param fromPattern 输入日期格式，空白时依次尝试内置格式
     * @param toPattern 输出日期格式
     * @return 转换后的文本，无法解析时为 null
     */
    public String dateConvert(String text, String fromPattern, String toPattern) {
        LocalDateTime value = toDateTime(text, fromPattern);
        if (value == null) {
            return null;
        }
        return formatDateTime(value, toPattern);
    }

    /**
     * 按指定日历单位偏移时间，季度按三个月换算。
     *
     * @param date 起始日期时间
     * @param amount 偏移数量，取整数部分
     * @param unit 日期单位，M 表示月，MI 表示分钟，未识别时按天处理
     * @return 精确到秒的日期时间文本，解析失败时为 null
     */
    public String dateAdd(Object date, double amount, String unit) {
        LocalDateTime value = toDateTime(date, null);
        if (value == null) {
            return null;
        }
        return formatDateTime(plusDateTime(value, amount, unit), DEFAULT_DATETIME_PATTERN);
    }

    /**
     * 按指定单位扣减日期时间。
     *
     * @param date 起始日期时间
     * @param amount 扣减数量，取整数部分
     * @param unit 日期单位，未识别时按天处理
     * @return 精确到秒的日期时间文本，解析失败时为 null
     */
    public String dateSub(Object date, double amount, String unit) {
        return dateAdd(date, -amount, unit);
    }

    /**
     * 按年、月、日、时、分、秒的顺序逐项增加时间，各项使用整数部分。
     *
     * @param date 起始日期时间
     * @param years 增加年数
     * @param months 增加月数
     * @param days 增加天数
     * @param hours 增加小时数
     * @param minutes 增加分钟数
     * @param seconds 增加秒数
     * @return 调整后的本地时间文本，解析失败时为 null
     */
    public String dateAddParts(Object date, double years, double months, double days,
                               double hours, double minutes, double seconds) {
        LocalDateTime value = toDateTime(date, null);
        if (value == null) return null;
        value = value.plusYears((long) years).plusMonths((long) months).plusDays((long) days)
                .plusHours((long) hours).plusMinutes((long) minutes).plusSeconds((long) seconds);
        return formatDateTime(value, DEFAULT_DATETIME_PATTERN);
    }

    /**
     * 按年、月、日、时、分、秒的顺序逐项扣减时间，各项使用整数部分。
     *
     * @param date 起始日期时间
     * @param years 扣减年数
     * @param months 扣减月数
     * @param days 扣减天数
     * @param hours 扣减小时数
     * @param minutes 扣减分钟数
     * @param seconds 扣减秒数
     * @return 调整后的本地时间文本，解析失败时为 null
     */
    public String dateSubParts(Object date, double years, double months, double days,
                               double hours, double minutes, double seconds) {
        return dateAddParts(date, -years, -months, -days, -hours, -minutes, -seconds);
    }

    /**
     * 从指定日期时间加上若干年。
     *
     * @param date 起始日期、时间文本或毫秒时间戳
     * @param amount 增加的年数，截去小数部分
     * @return 精确到秒的日期时间文本，解析失败时为 null
     */
    public String dateAddYears(Object date, double amount) { return dateAdd(date, amount, "YEAR"); }
    /**
     * 从指定日期时间加上若干月。
     *
     * @param date 起始日期、时间文本或毫秒时间戳
     * @param amount 增加的月数，截去小数部分
     * @return 精确到秒的日期时间文本，解析失败时为 null
     */
    public String dateAddMonths(Object date, double amount) { return dateAdd(date, amount, "MONTH"); }
    /**
     * 从指定日期时间加上若干日。
     *
     * @param date 起始日期、时间文本或毫秒时间戳
     * @param amount 增加的日数，截去小数部分
     * @return 精确到秒的日期时间文本，解析失败时为 null
     */
    public String dateAddDays(Object date, double amount) { return dateAdd(date, amount, "DAY"); }
    /**
     * 从指定日期时间加上若干小时。
     *
     * @param date 起始日期、时间文本或毫秒时间戳
     * @param amount 增加的小时数，截去小数部分
     * @return 精确到秒的日期时间文本，解析失败时为 null
     */
    public String dateAddHours(Object date, double amount) { return dateAdd(date, amount, "HOUR"); }
    /**
     * 从指定日期时间加上若干分钟。
     *
     * @param date 起始日期、时间文本或毫秒时间戳
     * @param amount 增加的分钟数，截去小数部分
     * @return 精确到秒的日期时间文本，解析失败时为 null
     */
    public String dateAddMinutes(Object date, double amount) { return dateAdd(date, amount, "MINUTE"); }
    /**
     * 从指定日期时间加上若干秒。
     *
     * @param date 起始日期、时间文本或毫秒时间戳
     * @param amount 增加的秒数，截去小数部分
     * @return 精确到秒的日期时间文本，解析失败时为 null
     */
    public String dateAddSeconds(Object date, double amount) { return dateAdd(date, amount, "SECOND"); }
    /**
     * 从指定日期时间减去若干年。
     *
     * @param date 起始日期、时间文本或毫秒时间戳
     * @param amount 减去的年数，截去小数部分
     * @return 精确到秒的日期时间文本，解析失败时为 null
     */
    public String dateSubYears(Object date, double amount) { return dateSub(date, amount, "YEAR"); }
    /**
     * 从指定日期时间减去若干月。
     *
     * @param date 起始日期、时间文本或毫秒时间戳
     * @param amount 减去的月数，截去小数部分
     * @return 精确到秒的日期时间文本，解析失败时为 null
     */
    public String dateSubMonths(Object date, double amount) { return dateSub(date, amount, "MONTH"); }
    /**
     * 从指定日期时间减去若干日。
     *
     * @param date 起始日期、时间文本或毫秒时间戳
     * @param amount 减去的日数，截去小数部分
     * @return 精确到秒的日期时间文本，解析失败时为 null
     */
    public String dateSubDays(Object date, double amount) { return dateSub(date, amount, "DAY"); }
    /**
     * 从指定日期时间减去若干小时。
     *
     * @param date 起始日期、时间文本或毫秒时间戳
     * @param amount 减去的小时数，截去小数部分
     * @return 精确到秒的日期时间文本，解析失败时为 null
     */
    public String dateSubHours(Object date, double amount) { return dateSub(date, amount, "HOUR"); }
    /**
     * 从指定日期时间减去若干分钟。
     *
     * @param date 起始日期、时间文本或毫秒时间戳
     * @param amount 减去的分钟数，截去小数部分
     * @return 精确到秒的日期时间文本，解析失败时为 null
     */
    public String dateSubMinutes(Object date, double amount) { return dateSub(date, amount, "MINUTE"); }
    /**
     * 从指定日期时间减去若干秒。
     *
     * @param date 起始日期、时间文本或毫秒时间戳
     * @param amount 减去的秒数，截去小数部分
     * @return 精确到秒的日期时间文本，解析失败时为 null
     */
    public String dateSubSeconds(Object date, double amount) { return dateSub(date, amount, "SECOND"); }

    /**
     * 计算从起点到终点的完整时间单位数，季度以完整月数除以三取整。
     *
     * @param start 起始日期时间
     * @param end 结束日期时间
     * @param unit 目标单位，未识别时按天处理
     * @return 有符号差值，任一端无法解析时为零
     */
    public long dateDiff(Object start, Object end, String unit) {
        LocalDateTime left = toDateTime(start, null);
        LocalDateTime right = toDateTime(end, null);
        if (left == null || right == null) {
            return 0L;
        }
        String normalized = normalizeDateUnit(unit);
        if ("QUARTER".equals(normalized)) {
            return ChronoUnit.MONTHS.between(left, right) / 3L;
        }
        if ("MILLISECOND".equals(normalized)) {
            return ChronoUnit.MILLIS.between(left, right);
        }
        return chronoUnit(normalized).between(left, right);
    }

    /**
     * 提取本地日期时间的年份。
     *
     * @param date 日期、时间文本或毫秒时间戳
     * @return 对应分量，解析失败时为零
     */
    public long dateYear(Object date) { return datePart(date, "YEAR"); }
    /**
     * 提取本地日期时间的月份（1 至 12）。
     *
     * @param date 日期、时间文本或毫秒时间戳
     * @return 对应分量，解析失败时为零
     */
    public long dateMonth(Object date) { return datePart(date, "MONTH"); }
    /**
     * 提取本地日期时间的星期序号（周一至周日依次为 1 至 7）。
     *
     * @param date 日期、时间文本或毫秒时间戳
     * @return 对应分量，解析失败时为零
     */
    public long dateWeekday(Object date) { return datePart(date, "WEEKDAY"); }
    /**
     * 提取本地日期时间的月内日期（1 至 31）。
     *
     * @param date 日期、时间文本或毫秒时间戳
     * @return 对应分量，解析失败时为零
     */
    public long dateDay(Object date) { return datePart(date, "DAY"); }
    /**
     * 提取本地日期时间的小时（0 至 23）。
     *
     * @param date 日期、时间文本或毫秒时间戳
     * @return 对应分量，解析失败时为零
     */
    public long dateHour(Object date) { return datePart(date, "HOUR"); }
    /**
     * 提取本地日期时间的分钟（0 至 59）。
     *
     * @param date 日期、时间文本或毫秒时间戳
     * @return 对应分量，解析失败时为零
     */
    public long dateMinute(Object date) { return datePart(date, "MINUTE"); }
    /**
     * 提取本地日期时间的秒（0 至 59）。
     *
     * @param date 日期、时间文本或毫秒时间戳
     * @return 对应分量，解析失败时为零
     */
    public long dateSecond(Object date) { return datePart(date, "SECOND"); }
    /**
     * 计算两个本地时间之间相隔的完整毫秒数。
     *
     * @param start 起始时间
     * @param end 结束时间
     * @return 以毫秒为单位的有符号差值，解析失败时为零
     */
    public long dateDiffMillis(Object start, Object end) { return dateDiff(start, end, "MILLISECOND"); }
    /**
     * 计算两个本地时间之间相隔的完整秒数。
     *
     * @param start 起始时间
     * @param end 结束时间
     * @return 以秒为单位的有符号差值，解析失败时为零
     */
    public long dateDiffSeconds(Object start, Object end) { return dateDiff(start, end, "SECOND"); }
    /**
     * 计算两个本地时间之间相隔的完整分钟数。
     *
     * @param start 起始时间
     * @param end 结束时间
     * @return 以分钟为单位的有符号差值，解析失败时为零
     */
    public long dateDiffMinutes(Object start, Object end) { return dateDiff(start, end, "MINUTE"); }
    /**
     * 计算两个本地时间之间相隔的完整小时数。
     *
     * @param start 起始时间
     * @param end 结束时间
     * @return 以小时为单位的有符号差值，解析失败时为零
     */
    public long dateDiffHours(Object start, Object end) { return dateDiff(start, end, "HOUR"); }
    /**
     * 计算两个本地时间之间相隔的完整天数。
     *
     * @param start 起始时间
     * @param end 结束时间
     * @return 以天为单位的有符号差值，解析失败时为零
     */
    public long dateDiffDays(Object start, Object end) { return dateDiff(start, end, "DAY"); }
    /**
     * 计算两个本地时间之间相隔的完整周数。
     *
     * @param start 起始时间
     * @param end 结束时间
     * @return 以周为单位的有符号差值，解析失败时为零
     */
    public long dateDiffWeeks(Object start, Object end) { return dateDiff(start, end, "WEEK"); }

    /**
     * 枚举给定日期所在自然月的全部日期。
     *
     * @param date 用于确定年月的日期
     * @return 从月初到月末的 ISO 日期列表，解析失败时为空
     */
    public List<String> dateDaysInMonths(Object date) {
        LocalDate value = toLocalDate(date);
        if (value == null) return Collections.emptyList();
        List<String> result = new ArrayList<>();
        LocalDate current = value.withDayOfMonth(1);
        for (int i = 0; i < value.lengthOfMonth(); i++) {
            result.add(current.plusDays(i).format(DateTimeFormatter.ISO_LOCAL_DATE));
        }
        return result;
    }

    /**
     * 枚举同一个自然年中除指定月份以外的日期。
     *
     * @param date 用于确定年份和排除月份的日期
     * @return 按升序排列的 ISO 日期列表，解析失败时为空
     */
    public List<String> dateDaysOutsideMonths(Object date) {
        LocalDate value = toLocalDate(date);
        if (value == null) return Collections.emptyList();
        List<String> result = new ArrayList<>();
        LocalDate current = LocalDate.of(value.getYear(), 1, 1);
        int days = current.lengthOfYear();
        for (int i = 0; i < days; i++) {
            LocalDate candidate = current.plusDays(i);
            if (candidate.getMonthValue() != value.getMonthValue()) {
                result.add(candidate.format(DateTimeFormatter.ISO_LOCAL_DATE));
            }
        }
        return result;
    }

    /**
     * 枚举闭区间内属于指定月份的日期，起止颠倒时自动交换。
     *
     * @param start 起始日期
     * @param end 结束日期
     * @param months 逗号分隔的 1 至 12 月份编号
     * @return 按时间升序保留的 ISO 日期列表
     */
    public List<String> dateDaysInSpecifiedMonths(Object start, Object end, String months) {
        return dateDaysByMonths(start, end, months, true);
    }

    /**
     * 枚举闭区间中不属于指定月份的日期，起止颠倒时自动交换。
     *
     * @param start 起始日期
     * @param end 结束日期
     * @param months 逗号分隔的待排除月份编号
     * @return 排除指定月份后的 ISO 日期列表
     */
    public List<String> dateDaysOutsideSpecifiedMonths(Object start, Object end, String months) {
        return dateDaysByMonths(start, end, months, false);
    }

    /**
     * 按系统默认时区将本地时间转换为 Unix 毫秒时间戳。
     *
     * @param date 日期对象、时间文本或毫秒时间戳
     * @return 自纪元起的毫秒数，解析失败时为零
     */
    public long dateToMillis(Object date) {
        LocalDateTime value = toDateTime(date, null);
        if (value == null) {
            return 0L;
        }
        return Date.from(value.atZone(ZoneId.systemDefault()).toInstant()).getTime();
    }

    /**
     * 按系统默认时区把毫秒时间戳转换成本地日期文本。
     *
     * @param timestamp 自纪元起的毫秒数，取整数部分
     * @param pattern 输出格式，空白或无效时使用默认格式
     * @return 格式化后的本地时间
     */
    public String millisToDate(double timestamp, String pattern) {
        LocalDateTime value = LocalDateTime.ofInstant(new Date((long) timestamp).toInstant(), ZoneId.systemDefault());
        return formatDateTime(value, pattern);
    }

    /**
     * 从身份证号码中提取并解析出生日期段。
     *
     * @param idCard 15 位或 18 位号码文本
     * @return ISO 出生日期，号码格式或日期不合法时为 null
     */
    public String idCardBirthDate(String idCard) {
        LocalDate birthDate = idCardBirthLocalDate(idCard);
        return birthDate == null ? null : birthDate.format(DateTimeFormatter.ISO_LOCAL_DATE);
    }

    /**
     * 根据号码中的出生日期计算年龄，可选择仅按年份差计算。
     *
     * @param idCard 15 位或 18 位号码文本
     * @param currentDate 年龄基准日期，传 null 使用当天
     * @param calcMode YEAR 按年份差，其他值按是否已过生日计算
     * @return 年龄，日期无效或出生日期晚于基准日时为 -1
     */
    public long idCardAge(String idCard, Object currentDate, String calcMode) {
        LocalDate birthDate = idCardBirthLocalDate(idCard);
        LocalDate effectiveDate = currentDate == null ? RuntimeContextBridge.businessTime().toLocalDate() : toLocalDate(currentDate);
        if (birthDate == null || effectiveDate == null || birthDate.isAfter(effectiveDate)) {
            return -1L;
        }
        int years = effectiveDate.getYear() - birthDate.getYear();
        if (calcMode != null && "YEAR".equalsIgnoreCase(calcMode.trim())) {
            return years;
        }
        return effectiveDate.isBefore(birthDate.plusYears(years)) ? years - 1L : years;
    }

    /**
     * 按赔率的自然对数进行线性评分。
     *
     * @param odds 正数赔率
     * @param a 截距
     * @param b 对数赔率的缩放系数
     * @param direction DESC、DOWN、REVERSE、降序或下降采用负号
     * @return 保留两位小数的分数，赔率非正时为 null
     */
    public BigDecimal scoreByOdds(double odds, double a, double b, String direction) {
        if (odds <= 0d) {
            return null;
        }
        double sign = scoreDirectionSign(direction);
        return decimal(a).add(decimal(sign * b * Math.log(odds))).setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * 先计算概率的对数几率，再按给定方向换算分数。
     *
     * @param probability 零与一之间的概率，不含端点
     * @param a 截距
     * @param b 对数几率的缩放系数
     * @param direction LOW_GOOD、DESC 或越小越好采用正号，其他值采用负号
     * @return 两位小数的得分，概率越界时为 null
     */
    public BigDecimal scoreByProbability(double probability, double a, double b, String direction) {
        if (probability <= 0d || probability >= 1d) {
            return null;
        }
        double logOdds = Math.log(probability / (1d - probability));
        return decimal(a).add(decimal(probabilityDirectionSign(direction) * b * logOdds))
                .setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * 以基准赔率和基准分为起点，按赔率翻倍次数换算分数。
     *
     * @param odds 当前赔率
     * @param baseScore 基准分
     * @param baseOdds 基准赔率
     * @param pdo 赔率翻倍对应的分差
     * @param direction 分差方向，DESC 等降序标记采用负号
     * @return 两位小数的得分，赔率非正或分差为零时为 null
     */
    public BigDecimal scoreByOddsPdo(double odds, double baseScore, double baseOdds, double pdo, String direction) {
        if (odds <= 0d || baseOdds <= 0d || pdo == 0d) {
            return null;
        }
        double b = pdo / Math.log(2d);
        double sign = scoreDirectionSign(direction);
        return decimal(baseScore).add(decimal(sign * b * Math.log(odds / baseOdds))).setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * 兼容旧版五参数评分，先将坏账率换算为好坏比，再按翻倍次数计分。
     *
     * @param badRate 当前坏账率，10% 传 0.1
     * @param baseScore 基准分
     * @param baseOdds 基准好坏比
     * @param pdo 好坏比翻倍对应的分差
     * @param direction 分差方向，DESC 等降序标记采用负号
     * @return 两位小数的得分，坏账率越界或基准参数非法时为 null
     */
    public BigDecimal scoreByBadRatePdo(double badRate, double baseScore, double baseOdds, double pdo, String direction) {
        if (badRate <= 0d || badRate >= 1d) {
            return null;
        }
        double odds = (1d - badRate) / badRate;
        return scoreByOddsPdo(odds, baseScore, baseOdds, pdo, direction);
    }

    /**
     * 以好坏比的对数差计算倍率变化步数，再按指定方向和每步分差计分。
     *
     * @param currentBadRate 当前坏账率，取值严格在零和一之间
     * @param baseScore 基准分
     * @param baseOdds 基准好坏比，与基础坏账率二选一
     * @param badRate 基础坏账率，与基准好坏比二选一
     * @param rate 每步变化的倍率，须大于一
     * @param pdo 每步对应的正数分差
     * @param direction 分差方向，DESC 等降序标记采用负号
     * @return 按 HALF_UP 保留两位小数的得分
     * @throws IllegalArgumentException 基准未唯一指定或参数超出范围
     */
    public BigDecimal scoreByBadRatePdo(double currentBadRate, double baseScore, Number baseOdds, Number badRate,
                                        double rate, double pdo, String direction) {
        if ((baseOdds == null) == (badRate == null)) {
            throw new IllegalArgumentException("基础好坏比 base_odds 和基础坏账率 bad_rate 必须只填一项");
        }
        if (!Double.isFinite(rate) || rate <= 1d || !Double.isFinite(pdo) || pdo <= 0d || !Double.isFinite(baseScore)) {
            throw new IllegalArgumentException("rate 必须大于 1，pdo 必须大于 0，评分参数须为有限数值");
        }
        if (baseOdds != null && (!Double.isFinite(baseOdds.doubleValue()) || baseOdds.doubleValue() <= 0d)) {
            throw new IllegalArgumentException("基础好坏比 base_odds 必须为正数");
        }
        double baseLogOdds = baseOdds == null ? logGoodBadOdds(badRate.doubleValue()) : Math.log(baseOdds.doubleValue());
        double steps = (logGoodBadOdds(currentBadRate) - baseLogOdds) / Math.log(rate);
        return decimal(baseScore).add(decimal(scoreDirectionSign(direction) * steps).multiply(decimal(pdo)))
                .setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * 以两项对数之差计算好坏比的自然对数，避免直接相除。
     *
     * @param probability 零与一之间的坏账率
     * @return 好样本比例与坏样本比例之比的自然对数
     * @throws IllegalArgumentException 坏账率不在开区间内
     */
    private static double logGoodBadOdds(double probability) {
        if (!(probability > 0d && probability < 1d)) {
            throw new IllegalArgumentException("坏账率须大于 0 且小于 1，例如 10% 填 0.1");
        }
        return Math.log1p(-probability) - Math.log(probability);
    }

    /**
     * 统一读取 JSON 文本和对象的路径，空白路径取解析后的根值。
     *
     * @param source JSON 原文或对象
     * @param path 绝对或相对字段路径
     * @return 命中的值，路径或输入无效时为 null
     */
    private static Object readByPath(Object source, String path) {
        if (source == null) {
            return null;
        }
        if (path == null || path.trim().isEmpty()) {
            return parseJsonTextIfNeeded(source);
        }
        String normalizedPath = normalizeJsonPath(path);
        try {
            if (source instanceof CharSequence) {
                String text = source.toString().trim();
                if (!looksLikeJson(text)) {
                    return null;
                }
                return JSONPath.extract(text, normalizedPath);
            }
            return JSONPath.eval(source, normalizedPath);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 对看起来像对象或数组的字符串尝试 JSON 解析，保留其他输入。
     *
     * @param value 原始值
     * @return 解析出的容器或原值
     */
    private static Object parseJsonTextIfNeeded(Object value) {
        if (value instanceof CharSequence) {
            String text = value.toString().trim();
            if (looksLikeJson(text)) {
                try {
                    return JSON.parse(text);
                } catch (Exception ignored) {
                    return value;
                }
            }
        }
        return value;
    }

    /**
     * 为相对字段名或数组下标补充 JSONPath 根标记。
     *
     * @param path 输入路径
     * @return 完整路径，空白输入返回空串
     */
    private static String normalizeJsonPath(String path) {
        String text = path == null ? "" : path.trim();
        if (text.isEmpty() || text.startsWith("$")) {
            return text;
        }
        if (text.startsWith("[")) {
            return "$" + text;
        }
        return "$." + text;
    }

    /**
     * 在尝试解析前检查首字符是否为对象或数组的起始符号。
     *
     * @param text 已去除两端空白的文本
     * @return 可能是 JSON 容器时为 true
     */
    private static boolean looksLikeJson(String text) {
        return text != null && !text.isEmpty()
                && (text.charAt(0) == '{' || text.charAt(0) == '[');
    }

    /**
     * 统计容器条目数或文本长度，优先解析 JSON 容器文本。
     *
     * @param value 被统计的值
     * @return 元素数或字符数，空引用为零，其他标量为一
     */
    private static long sizeOf(Object value) {
        if (value == null) {
            return 0;
        }
        Object effective = parseJsonTextIfNeeded(value);
        if (effective instanceof Map) {
            return ((Map<?, ?>) effective).size();
        }
        if (effective instanceof Collection) {
            return ((Collection<?>) effective).size();
        }
        if (effective.getClass().isArray()) {
            return Array.getLength(effective);
        }
        if (effective instanceof CharSequence) {
            return effective.toString().length();
        }
        return 1;
    }

    /**
     * 将子串边界收敛到允许的下标范围。
     *
     * @param value 候选下标
     * @param length 原文长度
     * @return 从零到文本长度之间的下标，含端点
     */
    private static int clampIndex(int value, int length) {
        if (value < 0) return 0;
        return Math.min(value, length);
    }

    /**
     * 依次比较序列中的候选项，保留符合极值方向的原始对象。
     *
     * @param values 输入序列
     * @param max true 选择较大项，false 选择较小项
     * @return 最终选中的原始值，空序列为 null
     */
    private static Object arrayExtreme(Object values, boolean max) {
        Object selected = null;
        for (Object item : toElements(values)) {
            if (selected == null || (max ? compareValue(item, selected) > 0 : compareValue(item, selected) < 0)) {
                selected = item;
            }
        }
        return selected;
    }

    /**
     * 从本地日期时间中读取指定日历分量。
     *
     * @param date 待解析的日期时间
     * @param part 年月日、星期或时分秒字段标记
     * @return 对应整数值，解析失败时为零
     */
    private static long datePart(Object date, String part) {
        LocalDateTime value = toDateTime(date, null);
        if (value == null) return 0L;
        if ("YEAR".equals(part)) return value.getYear();
        if ("MONTH".equals(part)) return value.getMonthValue();
        if ("WEEKDAY".equals(part)) return value.getDayOfWeek().getValue();
        if ("DAY".equals(part)) return value.getDayOfMonth();
        if ("HOUR".equals(part)) return value.getHour();
        if ("MINUTE".equals(part)) return value.getMinute();
        return value.getSecond();
    }

    /**
     * 在含两端的日期范围逐日筛选月份，忽略无效月份编号。
     *
     * @param start 区间起点
     * @param end 区间终点，早于起点时交换
     * @param months 逗号分隔的月份编号
     * @param included true 保留指定月份，false 排除指定月份
     * @return 按升序排列的 ISO 日期列表
     */
    private static List<String> dateDaysByMonths(Object start, Object end, String months, boolean included) {
        LocalDate from = toLocalDate(start);
        LocalDate to = toLocalDate(end);
        List<String> result = new ArrayList<>();
        if (from == null || to == null) return result;
        if (from.isAfter(to)) {
            LocalDate swap = from;
            from = to;
            to = swap;
        }
        Set<Integer> selected = new LinkedHashSet<>();
        if (months != null) {
            for (String item : months.split(",")) {
                try {
                    int month = Integer.parseInt(item.trim());
                    if (month >= 1 && month <= 12) selected.add(month);
                } catch (NumberFormatException ignored) {
                    // 忽略无效月份，其余有效月份仍继续计算。
                }
            }
        }
        for (LocalDate cursor = from; !cursor.isAfter(to); cursor = cursor.plusDays(1)) {
            if (selected.contains(cursor.getMonthValue()) == included) {
                result.add(cursor.format(DateTimeFormatter.ISO_LOCAL_DATE));
            }
        }
        return result;
    }

    /**
     * 统一转换为单层序列，映射展开其值，数组和集合按顺序复制，普通标量单独成项。
     *
     * @param value 原始值，JSON 容器文本先解析
     * @return 新的元素列表，null 对应空列表
     */
    private static List<Object> toElements(Object value) {
        Object effective = parseJsonTextIfNeeded(value);
        List<Object> result = new ArrayList<>();
        if (effective == null) {
            return result;
        }
        if (effective instanceof Collection) {
            result.addAll((Collection<?>) effective);
            return result;
        }
        if (effective instanceof Map) {
            result.addAll(((Map<?, ?>) effective).values());
            return result;
        }
        if (effective.getClass().isArray()) {
            int len = Array.getLength(effective);
            for (int i = 0; i < len; i++) {
                result.add(Array.get(effective, i));
            }
            return result;
        }
        result.add(effective);
        return result;
    }

    /**
     * 为数字计算和评分公式构造十进制操作数。
     *
     * @param value 有限双精度数值
     * @return 按 double 文本表示转换的 BigDecimal
     */
    private static BigDecimal decimal(double value) {
        return BigDecimal.valueOf(value);
    }

    /**
     * 将数字或数字文本转换成可聚合和比较的十进制值。
     *
     * @param value 原始元素，其他 Number 经 double 转换
     * @return 转换后的值，不可识别的文本或类型返回 null
     */
    private static BigDecimal toBigDecimal(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal) {
            return (BigDecimal) value;
        }
        if (value instanceof Number) {
            return BigDecimal.valueOf(((Number) value).doubleValue());
        }
        if (value instanceof CharSequence) {
            try {
                return new BigDecimal(value.toString().trim());
            } catch (Exception ignored) {
                return null;
            }
        }
        return null;
    }

    /**
     * 为查找和去重比较元素，优先比较可解析的数值，再比较对象或文本表示。
     *
     * @param left 第一个元素
     * @param right 第二个元素
     * @return 符合任一适用相等规则时为 true
     */
    private static boolean valueEquals(Object left, Object right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        BigDecimal leftNumber = toBigDecimal(left);
        BigDecimal rightNumber = toBigDecimal(right);
        if (leftNumber != null && rightNumber != null) {
            return leftNumber.compareTo(rightNumber) == 0;
        }
        return left.equals(right) || String.valueOf(left).equals(String.valueOf(right));
    }

    /**
     * 统一排序和极值比较。空引用排在升序末尾，可解析数字按数值比较，其他值按文本比较。
     *
     * @param left 左侧元素
     * @param right 右侧元素
     * @return 负数、零、正数分别表示小于、等于、大于
     */
    private static int compareValue(Object left, Object right) {
        if (left == right) {
            return 0;
        }
        if (left == null) {
            return 1;
        }
        if (right == null) {
            return -1;
        }
        BigDecimal leftNumber = toBigDecimal(left);
        BigDecimal rightNumber = toBigDecimal(right);
        if (leftNumber != null && rightNumber != null) {
            return leftNumber.compareTo(rightNumber);
        }
        return String.valueOf(left).compareTo(String.valueOf(right));
    }

    /**
     * 对本地时间增加指定单位的整数偏移，单独处理季度和毫秒。
     *
     * @param value 起始时间
     * @param amount 偏移量，取整数部分
     * @param unit 日历单位
     * @return 偏移后的本地时间
     */
    private static LocalDateTime plusDateTime(LocalDateTime value, double amount, String unit) {
        long delta = (long) amount;
        String normalized = normalizeDateUnit(unit);
        if ("QUARTER".equals(normalized)) {
            return value.plusMonths(delta * 3L);
        }
        if ("MILLISECOND".equals(normalized)) {
            return value.plus(delta, ChronoUnit.MILLIS);
        }
        return value.plus(delta, chronoUnit(normalized));
    }

    /**
     * 将常用日历单位映射为 Java 时间单位，季度与毫秒由调用方单独处理。
     *
     * @param unit 日期单位文本
     * @return 对应的 ChronoUnit，缺省按天
     */
    private static ChronoUnit chronoUnit(String unit) {
        switch (normalizeDateUnit(unit)) {
            case "YEAR": return ChronoUnit.YEARS;
            case "MONTH": return ChronoUnit.MONTHS;
            case "WEEK": return ChronoUnit.WEEKS;
            case "DAY": return ChronoUnit.DAYS;
            case "HOUR": return ChronoUnit.HOURS;
            case "MINUTE": return ChronoUnit.MINUTES;
            case "SECOND": return ChronoUnit.SECONDS;
            default: return ChronoUnit.DAYS;
        }
    }

    /**
     * 归并中英文时间单位和缩写，其中 M 表示月，MI 或 N 表示分钟。
     *
     * @param unit 原始单位文本
     * @return 标准英文单位名，未识别时为 DAY
     */
    private static String normalizeDateUnit(String unit) {
        String text = unit == null ? "" : unit.trim().toUpperCase();
        if ("YEAR".equals(text) || "YEARS".equals(text) || "Y".equals(text) || "年".equals(text)) return "YEAR";
        if ("QUARTER".equals(text) || "QUARTERS".equals(text) || "Q".equals(text) || "季".equals(text) || "季度".equals(text)) return "QUARTER";
        if ("MONTH".equals(text) || "MONTHS".equals(text) || "M".equals(text) || "月".equals(text)) return "MONTH";
        if ("WEEK".equals(text) || "WEEKS".equals(text) || "W".equals(text) || "周".equals(text) || "星期".equals(text)) return "WEEK";
        if ("DAY".equals(text) || "DAYS".equals(text) || "D".equals(text) || "日".equals(text) || "天".equals(text)) return "DAY";
        if ("HOUR".equals(text) || "HOURS".equals(text) || "H".equals(text) || "小时".equals(text)) return "HOUR";
        if ("MINUTE".equals(text) || "MINUTES".equals(text) || "MI".equals(text) || "N".equals(text) || "分钟".equals(text)) return "MINUTE";
        if ("SECOND".equals(text) || "SECONDS".equals(text) || "S".equals(text) || "秒".equals(text)) return "SECOND";
        if ("MILLISECOND".equals(text) || "MILLISECONDS".equals(text) || "MILLIS".equals(text) || "MS".equals(text) || "毫秒".equals(text)) return "MILLISECOND";
        return "DAY";
    }

    /**
     * 格式化本地日期时间，缺省或无效的输出格式回退到秒级时间文本。
     *
     * @param value 待输出的本地时间
     * @param pattern DateTimeFormatter 格式串
     * @return 格式化的日期时间
     */
    private static String formatDateTime(LocalDateTime value, String pattern) {
        String effectivePattern = pattern == null || pattern.trim().isEmpty() ? DEFAULT_DATETIME_PATTERN : pattern.trim();
        try {
            return value.format(java.time.format.DateTimeFormatter.ofPattern(effectivePattern));
        } catch (Exception e) {
            return value.format(java.time.format.DateTimeFormatter.ofPattern(DEFAULT_DATETIME_PATTERN));
        }
    }

    /**
     * 统一日期输入。数字与至少十位的整数文本按毫秒处理，其余文本按指定或内置格式解析。
     *
     * @param value 日期对象、毫秒时间戳或文本
     * @param pattern 文本解析模式，空白时尝试内置模式
     * @return 本地日期时间，无法解析时为 null
     */
    private static LocalDateTime toDateTime(Object value, String pattern) {
        if (value == null) {
            return null;
        }
        if (value instanceof LocalDateTime) {
            return (LocalDateTime) value;
        }
        if (value instanceof Date) {
            return LocalDateTime.ofInstant(((Date) value).toInstant(), ZoneId.systemDefault());
        }
        if (value instanceof Number) {
            return LocalDateTime.ofInstant(new Date(((Number) value).longValue()).toInstant(), ZoneId.systemDefault());
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return null;
        }
        if (text.matches("^-?\\d{10,}$")) {
            try {
                return LocalDateTime.ofInstant(new Date(Long.parseLong(text)).toInstant(), ZoneId.systemDefault());
            } catch (Exception ignored) {
                return null;
            }
        }
        if (pattern != null && !pattern.trim().isEmpty()) {
            return parseDateTime(text, pattern.trim());
        }
        for (String candidate : DATE_PATTERNS) {
            LocalDateTime parsed = parseDateTime(text, candidate);
            if (parsed != null) {
                return parsed;
            }
        }
        return null;
    }

    /**
     * 从支持的日期输入中只提取日历日期。
     *
     * @param value 日期、时间文本或毫秒数
     * @return 本地日期，解析失败时为 null
     */
    private static LocalDate toLocalDate(Object value) {
        if (value instanceof LocalDate) {
            return (LocalDate) value;
        }
        LocalDateTime dateTime = toDateTime(value, null);
        return dateTime == null ? null : dateTime.toLocalDate();
    }

    /**
     * 按号码格式截取出生日期，15 位号码补用 两位年份前缀 19。
     *
     * @param idCard 身份证号码文本
     * @return 有效出生日期，格式或日期非法时为 null
     */
    private static LocalDate idCardBirthLocalDate(String idCard) {
        if (idCard == null) {
            return null;
        }
        String text = idCard.trim();
        String birthText;
        if (text.matches("[0-9]{17}[0-9Xx]")) {
            birthText = text.substring(6, 14);
        } else if (text.matches("[0-9]{15}")) {
            birthText = "19" + text.substring(6, 12);
        } else {
            return null;
        }
        try {
            return LocalDate.parse(birthText, DateTimeFormatter.BASIC_ISO_DATE);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * 按指定模式严格解析完整文本，拒绝多余尾部内容和自动滚动日期。
     *
     * @param text 完整日期文本
     * @param pattern SimpleDateFormat 模式
     * @return 系统默认时区的本地时间，未完整匹配时为 null
     */
    private static LocalDateTime parseDateTime(String text, String pattern) {
        SimpleDateFormat format = new SimpleDateFormat(pattern);
        format.setLenient(false);
        ParsePosition position = new ParsePosition(0);
        Date date = format.parse(text, position);
        if (date == null || position.getIndex() != text.length()) {
            return null;
        }
        return LocalDateTime.ofInstant(date.toInstant(), ZoneId.systemDefault());
    }

    /**
     * 将好坏比评分的方向配置换算成分差符号。
     *
     * @param direction 评分方向
     * @return DESC、DOWN、REVERSE、降序或下降返回 -1，其他返回 1
     */
    private static double scoreDirectionSign(String direction) {
        String text = direction == null ? "" : direction.trim().toUpperCase();
        return ("DESC".equals(text) || "DOWN".equals(text) || "REVERSE".equals(text) || "降序".equals(text) || "下降".equals(text)) ? -1d : 1d;
    }

    /**
     * 将概率评分的方向配置换算成对数几率项的符号。
     *
     * @param direction 概率方向
     * @return LOW_GOOD、DESC 或越小越好时返回 1，其他返回 -1
     */
    private static double probabilityDirectionSign(String direction) {
        String text = direction == null ? "" : direction.trim().toUpperCase();
        return ("LOW_GOOD".equals(text) || "DESC".equals(text) || "越小越好".equals(text)) ? 1d : -1d;
    }

}
