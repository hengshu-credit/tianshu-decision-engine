package com.hengshucredit.rule.core.engine;

import com.alibaba.qlexpress4.Express4Runner;
import com.alibaba.qlexpress4.runtime.Nothing;
import com.alibaba.qlexpress4.runtime.Value;
import com.alibaba.qlexpress4.runtime.operator.CustomBinaryOperator;
import com.hengshucredit.rule.core.util.MissingValueSemantics;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;

/**
 * 为 QLExpress 的大小、相等和成员比较补充缺失值语义，并统一跨数值类型的比较方式。
 */
final class MissingValueOperators {

    /**
     * 限制实例化，统一向运行器安装缺失值运算规则。
     */
    private MissingValueOperators() {
    }

    /**
     * 替换排序、相等和集合成员运算，使脚本沿用平台的缺失值语义。
     *
     * @param runner 待注册运算符的 QLExpress 运行器
     */
    static void register(Express4Runner runner) {
        runner.replaceDefaultOperator(">", ordered(Comparison.GREATER));
        runner.replaceDefaultOperator(">=", ordered(Comparison.GREATER_EQUAL));
        runner.replaceDefaultOperator("<", ordered(Comparison.LESS));
        runner.replaceDefaultOperator("<=", ordered(Comparison.LESS_EQUAL));
        runner.replaceDefaultOperator("==", equality(false));
        runner.replaceDefaultOperator("!=", equality(true));
        runner.replaceDefaultOperator("<>", equality(true));
        runner.replaceDefaultOperator("in", membership(false));
        runner.replaceDefaultOperator("not_in", membership(true));
    }

    /**
     * 创建大小比较，任一侧缺失时直接判为未命中。
     *
     * @param comparison 比较方向及是否包含相等情形
     * @return 具有缺失值保护的二元运算符
     */
    private static CustomBinaryOperator ordered(Comparison comparison) {
        return (left, right) -> {
            Object l = value(left);
            Object r = value(right);
            if (MissingValueSemantics.isMissing(l) || MissingValueSemantics.isMissing(r)) {
                return false;
            }
            int result = compare(l, r);
            return switch (comparison) {
                case GREATER -> result > 0;
                case GREATER_EQUAL -> result >= 0;
                case LESS -> result < 0;
                case LESS_EQUAL -> result <= 0;
            };
        };
    }

    /**
     * 构造等值判断，统一处理空引用和引擎空值，数字按数值比较。
     *
     * @param negate 是否反转相等结果
     * @return 相等或不等运算符
     */
    private static CustomBinaryOperator equality(boolean negate) {
        return (left, right) -> {
            Object l = value(left);
            Object r = value(right);
            boolean equal;
            if (nullLike(l) || nullLike(r)) {
                equal = nullLike(l) && nullLike(r);
            } else {
                equal = valueEquals(l, r);
            }
            return negate ? !equal : equal;
        };
    }

    /**
     * 创建集合或数组成员判断，任一侧缺失时正反判断均不命中。
     *
     * @param negate 是否生成非成员判断
     * @return 用于 in 或 not_in 的二元运算符
     */
    private static CustomBinaryOperator membership(boolean negate) {
        return (left, right) -> {
            Object l = value(left);
            Object r = value(right);
            if (MissingValueSemantics.isMissing(l) || MissingValueSemantics.isMissing(r)) return false;
            boolean matched = false;
            if (r instanceof Collection<?> collection) {
                for (Object item : collection) {
                    if (valueEquals(l, item)) {
                        matched = true;
                        break;
                    }
                }
            } else if (r != null && r.getClass().isArray()) {
                int length = java.lang.reflect.Array.getLength(r);
                for (int i = 0; i < length; i++) {
                    if (valueEquals(l, java.lang.reflect.Array.get(r, i))) {
                        matched = true;
                        break;
                    }
                }
            }
            return negate ? (matched ? false : true) : matched;
        };
    }

    /**
     * 取出引擎操作数并规范化标量，将 Nothing 视为空值。
     *
     * @param value 引擎封装的值
     * @return 参与比较的实际值
     */
    private static Object value(Value value) {
        Object result = value == null ? null : value.get();
        if (result instanceof Nothing) return null;
        return MissingValueSemantics.normalizeScalar(result);
    }

    /**
     * 识别等值判断中的空引用和引擎空标记。
     *
     * @param value 操作数实际值
     * @return null 或 Nothing 时为 true
     */
    private static boolean nullLike(Object value) {
        return value == null || value instanceof Nothing;
    }

    /**
     * 以十进制比较数值，其他对象沿用对象相等语义。
     *
     * @param left 左值
     * @param right 右值
     * @return 两侧相等时为 true
     */
    private static boolean valueEquals(Object left, Object right) {
        if (left == right) return true;
        if (left == null || right == null) return false;
        BigDecimal l = number(left);
        BigDecimal r = number(right);
        if (l != null && r != null) return l.compareTo(r) == 0;
        return Objects.equals(left, right);
    }

    /**
     * 优先按数值比较，其次按文本或同类型对象自然顺序比较。
     *
     * @param left 左值
     * @param right 右值
     * @return 负数、零、正数分别表示小于、等于、大于
     * @throws IllegalArgumentException 两侧没有可用的比较方式
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static int compare(Object left, Object right) {
        BigDecimal l = number(left);
        BigDecimal r = number(right);
        if (l != null && r != null) return l.compareTo(r);
        if (left instanceof CharSequence && right instanceof CharSequence) {
            return left.toString().compareTo(right.toString());
        }
        if (left instanceof Comparable comparable && left.getClass().isInstance(right)) {
            return comparable.compareTo(right);
        }
        throw new IllegalArgumentException("值不支持比较: " + left + " 与 " + right);
    }

    /**
     * 提取数字的十进制表示，不将字符串自动转换为数字。
     *
     * @param value 待比较的值
     * @return 可比较的 BigDecimal，非数字或无法转换时为 null
     */
    private static BigDecimal number(Object value) {
        if (!(value instanceof Number)) return null;
        if (value instanceof BigDecimal decimal) return decimal;
        try {
            return new BigDecimal(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * 标识大小比较的方向和是否允许相等，由共享的缺失值检查逻辑选择实际判断。
     */
    private enum Comparison {
        GREATER, GREATER_EQUAL, LESS, LESS_EQUAL
    }
}
