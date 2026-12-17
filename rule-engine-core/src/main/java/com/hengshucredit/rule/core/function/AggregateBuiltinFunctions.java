package com.hengshucredit.rule.core.function;

import com.alibaba.fastjson.JSONArray;

import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 内置聚合函数实现：对单层序列做 sum / count / max / min / avg。
 * <p>不展开嵌套集合；非容器标量仅当为 {@link Number} 时视为单元素序列。</p>
 */
public class AggregateBuiltinFunctions {

    /**
     * 对序列中的有效数字求和；跳过 null 与非数字元素。
     *
     * @param data 集合、数组、{@link JSONArray}、{@link Iterable}，或单个 {@link Number}
     * @return 无有效数字时返回 {@link BigDecimal#ZERO}
     */
    public BigDecimal sum(Object data) {
        BigDecimal acc = BigDecimal.ZERO;
        for (Object o : normalizeToElements(data)) {
            BigDecimal n = toBigDecimal(o);
            if (n != null) {
                acc = acc.add(n);
            }
        }
        return acc;
    }

    /**
     * 返回序列元素个数（含 null、非数字）；与数值无关。
     *
     * @param data 同 {@link #sum(Object)}
     * @return 元素个数，null 或无法识别的容器类型为 0；单个 {@link Number} 视为 1
     */
    public long count(Object data) {
        return normalizeToElements(data).size();
    }

    /**
     * 取序列中有效数字的最大值。
     *
     * @param data 同 {@link #sum(Object)}
     * @return 无有效数字时返回 null
     */
    public BigDecimal max(Object data) {
        BigDecimal best = null;
        for (Object o : normalizeToElements(data)) {
            BigDecimal n = toBigDecimal(o);
            if (n == null) {
                continue;
            }
            if (best == null || n.compareTo(best) > 0) {
                best = n;
            }
        }
        return best;
    }

    /**
     * QLExpress 可变参数入口：兼容 max(sequence) 与 max(a, b, ...)。
     *
     * @param values 一个序列或多个独立实参
     * @return 最大有效数字，没有数字时为 null
     */
    public BigDecimal maxValues(Object... values) {
        if (values == null || values.length == 0) return null;
        return values.length == 1 ? max(values[0]) : max((Object) values);
    }

    /**
     * 取序列中有效数字的最小值。
     *
     * @param data 同 {@link #sum(Object)}
     * @return 无有效数字时返回 null
     */
    public BigDecimal min(Object data) {
        BigDecimal best = null;
        for (Object o : normalizeToElements(data)) {
            BigDecimal n = toBigDecimal(o);
            if (n == null) {
                continue;
            }
            if (best == null || n.compareTo(best) < 0) {
                best = n;
            }
        }
        return best;
    }

    /**
     * QLExpress 可变参数入口：兼容 min(sequence) 与 min(a, b, ...)。
     *
     * @param values 一个序列或多个独立实参
     * @return 最小有效数字，没有数字时为 null
     */
    public BigDecimal minValues(Object... values) {
        if (values == null || values.length == 0) return null;
        return values.length == 1 ? min(values[0]) : min((Object) values);
    }

    /**
     * 有效数字的算术平均值（sum / 有效数字个数）。
     *
     * @param data 同 {@link #sum(Object)}
     * @return 无有效数字时返回 null
     */
    public BigDecimal avg(Object data) {
        BigDecimal s = BigDecimal.ZERO;
        int c = 0;
        for (Object o : normalizeToElements(data)) {
            BigDecimal n = toBigDecimal(o);
            if (n != null) {
                s = s.add(n);
                c++;
            }
        }
        if (c == 0) {
            return null;
        }
        return s.divide(BigDecimal.valueOf(c), 10, RoundingMode.HALF_UP);
    }

    /**
     * 判断值是否为 null。
     *
     * @param value 待检查对象
     * @return 仅空引用返回 true
     */
    public boolean isNull(Object value) {
        return value == null;
    }

    /**
     * 判断值是否非 null。
     *
     * @param value 待检查对象
     * @return 存在对象引用时为 true，空容器也算存在
     */
    public boolean isNotNull(Object value) {
        return value != null;
    }

    /**
     * 判断值是否为空：null、空字符串、仅空白字符串、空集合、空数组均视为空。
     *
     * @param value 待检查的文本、容器或标量
     * @return 空引用、空白文本或空容器（包括映射）返回 true
     */
    public boolean isBlank(Object value) {
        if (value == null) {
            return true;
        }
        if (value instanceof CharSequence) {
            return value.toString().trim().isEmpty();
        }
        if (value instanceof Collection) {
            return ((Collection<?>) value).isEmpty();
        }
        if (value instanceof Map) {
            return ((Map<?, ?>) value).isEmpty();
        }
        if (value.getClass().isArray()) {
            return Array.getLength(value) == 0;
        }
        return false;
    }

    /**
     * 判断值是否非空。
     *
     * @param value 待检查对象
     * @return 不满足 isBlank 的空值条件时为 true
     */
    public boolean isNotBlank(Object value) {
        return !isBlank(value);
    }

    /**
     * 对文本查找子串，对映射查找键，对序列逐项比较。
     *
     * @param target 被检查的文本、映射或序列
     * @param value 候选值
     * @return 存在匹配且两个入参均非 null 时为 true
     */
    public boolean containsValue(Object target, Object value) {
        if (target == null || value == null) {
            return false;
        }
        if (target instanceof CharSequence) {
            return target.toString().contains(String.valueOf(value));
        }
        if (target instanceof Map) {
            return ((Map<?, ?>) target).containsKey(value);
        }
        for (Object item : normalizeToElements(target)) {
            if (valueEquals(item, value)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 逐项检查候选值，首次命中即结束。
     *
     * @param target 待检查的文本、映射或序列
     * @param values 候选值集合或数组
     * @return 至少包含一项时为 true
     */
    public boolean containsAnyValue(Object target, Object values) {
        for (Object value : normalizeToElements(values)) {
            if (containsValue(target, value)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 验证全部候选值都被包含，空候选集按未命中处理。
     *
     * @param target 待检查的文本、映射或序列
     * @param values 候选值集合或数组
     * @return 候选非空且全部命中时为 true
     */
    public boolean containsAllValues(Object target, Object values) {
        List<Object> valueList = normalizeToElements(values);
        if (valueList.isEmpty()) {
            return false;
        }
        for (Object value : valueList) {
            if (!containsValue(target, value)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 对非空对象的文本表示检查前缀。
     *
     * @param target 被检查的值
     * @param prefix 预期前缀
     * @return 前缀匹配时为 true，任一值为 null 时为 false
     */
    public boolean startsWithValue(Object target, Object prefix) {
        return target != null && prefix != null && String.valueOf(target).startsWith(String.valueOf(prefix));
    }

    /**
     * 对非空对象的文本表示检查后缀。
     *
     * @param target 被检查的值
     * @param suffix 预期后缀
     * @return 后缀匹配时为 true，任一值为 null 时为 false
     */
    public boolean endsWithValue(Object target, Object suffix) {
        return target != null && suffix != null && String.valueOf(target).endsWith(String.valueOf(suffix));
    }

    /**
     * 检查映射中是否定义指定键，允许对应值为空。
     *
     * @param target 待检查的映射
     * @param key 原始键对象
     * @return 目标是映射且包含该键时为 true
     */
    public boolean hasKey(Object target, Object key) {
        return target instanceof Map && ((Map<?, ?>) target).containsKey(key);
    }

    /**
     * 遍历映射的值并按内置相等规则判断。
     *
     * @param target 待检查的映射
     * @param value 候选值
     * @return 任一映射值匹配时为 true
     */
    public boolean hasMapValue(Object target, Object value) {
        if (!(target instanceof Map)) return false;
        for (Object candidate : ((Map<?, ?>) target).values()) {
            if (valueEquals(candidate, value)) return true;
        }
        return false;
    }

    /**
     * 在目标文本中搜索任意匹配片段，正则语法错误时按未命中处理。
     *
     * @param target 待匹配的值
     * @param regex 正则表达式
     * @return 找到匹配片段时为 true
     */
    public boolean regexMatchValue(Object target, Object regex) {
        if (target == null || regex == null) return false;
        try {
            return Pattern.compile(String.valueOf(regex)).matcher(String.valueOf(target)).find();
        } catch (PatternSyntaxException e) {
            return false;
        }
    }

    /**
     * 对序列中的非空元素逐一进行子串搜索。
     *
     * @param target 待检查的序列
     * @param value 关键字
     * @return 任一元素文本包含关键字时为 true
     */
    public boolean containsElementValue(Object target, Object value) {
        if (value == null) return false;
        String keyword = String.valueOf(value);
        for (Object element : normalizeToElements(target)) {
            if (element != null && String.valueOf(element).contains(keyword)) return true;
        }
        return false;
    }

    /**
     * 检查序列中元素的文本前缀，跳过空引用。
     *
     * @param target 待检查的序列
     * @param value 目标前缀
     * @return 至少一个元素前缀匹配时为 true
     */
    public boolean elementStartsWithValue(Object target, Object value) {
        if (value == null) return false;
        String prefix = String.valueOf(value);
        for (Object element : normalizeToElements(target)) {
            if (element != null && String.valueOf(element).startsWith(prefix)) return true;
        }
        return false;
    }

    /**
     * 检查序列中元素的文本后缀，跳过空引用。
     *
     * @param target 待检查的序列
     * @param value 目标后缀
     * @return 至少一个元素后缀匹配时为 true
     */
    public boolean elementEndsWithValue(Object target, Object value) {
        if (value == null) return false;
        String suffix = String.valueOf(value);
        for (Object element : normalizeToElements(target)) {
            if (element != null && String.valueOf(element).endsWith(suffix)) return true;
        }
        return false;
    }

    /**
     * 为大小比较提供文本长度或容器元素数。
     *
     * @param value 文本、映射、集合或数组
     * @return 长度或条目数，空引用和不支持的类型返回零
     */
    public long sizeOfValue(Object value) {
        if (value == null) return 0L;
        if (value instanceof CharSequence) return ((CharSequence) value).length();
        if (value instanceof Map) return ((Map<?, ?>) value).size();
        if (value instanceof Collection) return ((Collection<?>) value).size();
        if (value.getClass().isArray()) return Array.getLength(value);
        return 0L;
    }

    /**
     * 空值兜底：value 为 null 时返回 fallback。
     *
     * @param value 优先使用的原值
     * @param fallback 原值为 null 时的备用值
     * @return 原值或备用值，空串和空容器保留
     */
    public Object nvl(Object value, Object fallback) {
        return value == null ? fallback : value;
    }

    /**
     * 按指定小数位和进位规则做数值舍入。
     *
     * @param value 待舍入的数字
     * @param decimalPlaces 保留位数，负数或非数字按零处理
     * @param roundingMode 舍入模式名，未识别时使用 HALF_UP
     * @return 舍入后的十进制数，原值非数字时为 null
     */
    public BigDecimal roundScale(Object value, Object decimalPlaces, Object roundingMode) {
        BigDecimal number = toBigDecimal(value);
        if (number == null) {
            return null;
        }
        BigDecimal places = toBigDecimal(decimalPlaces);
        int scale = places == null ? 0 : places.intValue();
        if (scale < 0) {
            scale = 0;
        }
        RoundingMode mode = parseRoundingMode(roundingMode);
        return number.setScale(scale, mode);
    }

    /**
     * 将入参规范为元素列表：null 为空；{@link Map} 不按值展开（视为无法识别，返回空）。
     *
     * @param data 单层可迭代对象、数组或数字
     * @return 按遍历顺序复制的列表，数字按单元素处理
     */
    private static List<Object> normalizeToElements(Object data) {
        if (data == null) {
            return Collections.emptyList();
        }
        if (data instanceof JSONArray) {
            JSONArray arr = (JSONArray) data;
            List<Object> out = new ArrayList<>(arr.size());
            for (int i = 0; i < arr.size(); i++) {
                out.add(arr.get(i));
            }
            return out;
        }
        if (data instanceof Collection) {
            return new ArrayList<>((Collection<?>) data);
        }
        if (data instanceof Iterable && !(data instanceof Map)) {
            List<Object> out = new ArrayList<>();
            for (Object o : (Iterable<?>) data) {
                out.add(o);
            }
            return out;
        }
        if (data.getClass().isArray()) {
            int len = Array.getLength(data);
            List<Object> out = new ArrayList<>(len);
            for (int i = 0; i < len; i++) {
                out.add(Array.get(data, i));
            }
            return out;
        }
        if (data instanceof Number) {
            return Collections.singletonList(data);
        }
        return Collections.emptyList();
    }

    /**
     * 将元素转为 {@link BigDecimal}；非数字返回 null。
     *
     * @param o 待聚合的元素
     * @return 按数字类型转换的十进制值，数字文本不参与转换
     */
    private static BigDecimal toBigDecimal(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof BigDecimal) {
            return (BigDecimal) o;
        }
        if (o instanceof BigInteger) {
            return new BigDecimal((BigInteger) o);
        }
        if (o instanceof Number) {
            Number n = (Number) o;
            if (o instanceof Byte || o instanceof Short || o instanceof Integer || o instanceof Long) {
                return BigDecimal.valueOf(n.longValue());
            }
            return BigDecimal.valueOf(n.doubleValue());
        }
        return null;
    }

    /**
     * 数字按数值比较，其他非空对象还允许按文本表示匹配。
     *
     * @param left 序列或映射中的值
     * @param right 待匹配值
     * @return 符合内置包含判断的相等规则时为 true
     */
    private static boolean valueEquals(Object left, Object right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        BigDecimal l = toBigDecimal(left);
        BigDecimal r = toBigDecimal(right);
        if (l != null && r != null) {
            return l.compareTo(r) == 0;
        }
        return left.equals(right) || String.valueOf(left).equals(String.valueOf(right));
    }

    /**
     * 将脚本指定的舍入模式映射为 Java 枚举。
     *
     * @param roundingMode 区分大小写的模式名
     * @return 对应模式，缺失或无效时为 HALF_UP
     */
    private static RoundingMode parseRoundingMode(Object roundingMode) {
        if (roundingMode == null) {
            return RoundingMode.HALF_UP;
        }
        try {
            return RoundingMode.valueOf(String.valueOf(roundingMode));
        } catch (IllegalArgumentException e) {
            return RoundingMode.HALF_UP;
        }
    }
}
