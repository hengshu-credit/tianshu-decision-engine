package com.hengshucredit.rule.core.function;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.concurrent.ThreadLocalRandom;
import java.util.Arrays;
import com.hengshucredit.rule.core.engine.RuntimeContextBridge;

/** 普通业务抽样使用的随机整数和随机小数函数，不用于安全随机场景。 */
public class RandomBuiltinFunctions {

    private static final BigInteger LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);
    private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);

    /**
     * 生成可随请求检查点重放的随机整数，先按开闭标记将区间收紧到可选整数。
     *
     * @param arguments 无参默认零到一，或传上下界及可选的两个端点包含标记
     * @return 区间内的整数
     * @throws IllegalArgumentException 参数类型、个数或范围无效，或没有可选整数
     */
    public long randomInt(Object... arguments) {
        Object[] args = normalizeArguments("randomInt", arguments);
        long lower = requireLong("randomInt", "下界", args[0]);
        long upper = requireLong("randomInt", "上界", args[1]);
        boolean includeLower = requireBoolean("randomInt", args[2]);
        boolean includeUpper = requireBoolean("randomInt", args[3]);
        if (lower > upper) {
            throw new IllegalArgumentException("randomInt 下界不能大于上界");
        }
        if (!includeLower) {
            if (lower == Long.MAX_VALUE) throw noInteger();
            lower++;
        }
        if (!includeUpper) {
            if (upper == Long.MIN_VALUE) throw noInteger();
            upper--;
        }
        if (lower > upper) throw noInteger();
        String key = Arrays.deepToString(args);
        final long effectiveLower = lower;
        final long effectiveUpper = upper;
        return ((Number) RuntimeContextBridge.randomValue("randomInt", key,
                () -> randomIntValue(effectiveLower, effectiveUpper))).longValue();
    }

    /**
     * 为管理端固定四参数签名提供随机整数入口。
     *
     * @param lower 整数下界
     * @param upper 整数上界
     * @param includeLower 是否包含下界
     * @param includeUpper 是否包含上界
     * @return 满足边界约束的随机整数
     */
    public long randomIntForManagement(double lower, double upper,
                                       boolean includeLower, boolean includeUpper) {
        return randomInt(new Object[]{lower, upper, includeLower, includeUpper});
    }

    /**
     * 在指定区间生成随机小数，开端点收紧到相邻可表示值，非单点结果参与请求重放。
     *
     * @param arguments 无参默认零到一，或传上下界及可选的两个端点包含标记
     * @return 区间内的双精度数
     * @throws IllegalArgumentException 参数或区间无效
     */
    public double randomDecimal(Object... arguments) {
        Object[] args = normalizeArguments("randomDecimal", arguments);
        double lower = requireFiniteDouble("randomDecimal", "下界", args[0]);
        double upper = requireFiniteDouble("randomDecimal", "上界", args[1]);
        boolean includeLower = requireBoolean("randomDecimal", args[2]);
        boolean includeUpper = requireBoolean("randomDecimal", args[3]);
        if (lower > upper) {
            throw new IllegalArgumentException("randomDecimal 下界不能大于上界");
        }
        if (lower == upper) {
            if (includeLower && includeUpper) return lower;
            throw new IllegalArgumentException("randomDecimal 配置形成空区间");
        }
        double effectiveLower = includeLower ? lower : Math.nextUp(lower);
        double effectiveUpper = includeUpper ? upper : Math.nextDown(upper);
        if (Double.compare(effectiveLower, effectiveUpper) > 0) {
            throw new IllegalArgumentException("randomDecimal 配置形成空区间");
        }
        if (Double.compare(effectiveLower, effectiveUpper) == 0) return effectiveLower;

        String key = Arrays.deepToString(args);
        return ((Number) RuntimeContextBridge.randomValue("randomDecimal", key,
                () -> randomDecimalValue(effectiveLower, effectiveUpper))).doubleValue();
    }

    /**
     * 从整数闭区间取样，上界达到 Long.MAX_VALUE 时使用大整数偏移避免溢出。
     *
     * @param lower 最小可选值
     * @param upper 最大可选值
     * @return 本次生成的整数
     */
    private long randomIntValue(long lower, long upper) {
        if (lower == upper) return lower;
        if (upper != Long.MAX_VALUE) return ThreadLocalRandom.current().nextLong(lower, upper + 1L);
        BigInteger origin = BigInteger.valueOf(lower);
        BigInteger range = LONG_MAX.subtract(origin).add(BigInteger.ONE);
        BigInteger offset;
        do { offset = new BigInteger(range.bitLength(), ThreadLocalRandom.current()); }
        while (offset.compareTo(range) >= 0);
        return origin.add(offset).longValue();
    }

    /**
     * 将单位随机数映射到有效区间，跨零时用加权和避免上下界相减溢出。
     *
     * @param lower 最小可选值
     * @param upper 最大可选值
     * @return 限制在端点内的双精度值
     */
    private double randomDecimalValue(double lower, double upper) {
        double unit = ThreadLocalRandom.current().nextDouble();
        double value = lower < 0D && upper > 0D
                ? lower * (1D - unit) + upper * unit
                : lower + (upper - lower) * unit;
        if (Double.isNaN(value) || value < lower) return lower;
        if (Double.isInfinite(value) || value > upper) return upper;
        return value;
    }

    /**
     * 为管理端固定四参数签名提供随机小数入口。
     *
     * @param lower 有限下界
     * @param upper 有限上界
     * @param includeLower 是否包含下界
     * @param includeUpper 是否包含上界
     * @return 满足边界约束的随机小数
     */
    public double randomDecimalForManagement(double lower, double upper,
                                             boolean includeLower, boolean includeUpper) {
        return randomDecimal(new Object[]{lower, upper, includeLower, includeUpper});
    }

    /**
     * 将零、二或四参数调用整理为完整的区间参数，默认包含两端。
     *
     * @param functionName 错误提示使用的函数名
     * @param arguments 脚本原始实参
     * @return 依次为下界、上界和两端包含标记的数组
     */
    private static Object[] normalizeArguments(String functionName, Object[] arguments) {
        int size = arguments == null ? 0 : arguments.length;
        if (size == 0) return new Object[]{0L, 1L, true, true};
        if (size == 2) return new Object[]{arguments[0], arguments[1], true, true};
        if (size == 4) return arguments;
        throw new IllegalArgumentException(functionName + " 参数数量必须为 0、2 或 4");
    }

    /**
     * 精确转换随机整数边界，拒绝小数和超出 long 范围的数值。
     *
     * @param functionName 随机函数名
     * @param label 下界或上界的提示名称
     * @param value 候选边界
     * @return 校验通过的长整数
     */
    private static long requireLong(String functionName, String label, Object value) {
        if (!(value instanceof Number)) {
            throw new IllegalArgumentException(functionName + " " + label + "必须是数字");
        }
        BigDecimal decimal;
        try {
            if (value instanceof BigDecimal) {
                decimal = (BigDecimal) value;
            } else if (value instanceof BigInteger) {
                decimal = new BigDecimal((BigInteger) value);
            } else {
                decimal = new BigDecimal(value.toString());
            }
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(functionName + " " + label + "必须是整数");
        }
        BigInteger integer;
        try {
            integer = decimal.toBigIntegerExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException(functionName + " " + label + "必须是整数");
        }
        if (integer.compareTo(LONG_MIN) < 0 || integer.compareTo(LONG_MAX) > 0) {
            throw new IllegalArgumentException(functionName + " " + label + "超出 Long 范围");
        }
        return integer.longValue();
    }

    /**
     * 校验随机小数边界为有限数值，排除无穷和 NaN。
     *
     * @param functionName 随机函数名
     * @param label 下界或上界的提示名称
     * @param value 候选边界
     * @return 有限的双精度边界值
     */
    private static double requireFiniteDouble(String functionName, String label, Object value) {
        if (!(value instanceof Number)) {
            throw new IllegalArgumentException(functionName + " " + label + "必须是数字");
        }
        double number = ((Number) value).doubleValue();
        if (Double.isNaN(number) || Double.isInfinite(number)) {
            throw new IllegalArgumentException(functionName + " " + label + "必须是有限数字");
        }
        return number;
    }

    /**
     * 校验区间开闭标记必须是布尔值。
     *
     * @param functionName 随机函数名
     * @param value 端点包含标记
     * @return 对应的布尔值
     */
    private static boolean requireBoolean(String functionName, Object value) {
        if (!(value instanceof Boolean)) {
            throw new IllegalArgumentException(functionName + " 开闭参数必须是布尔值");
        }
        return (Boolean) value;
    }

    /**
     * 为调整端点后无可选整数的分支提供相同诊断。
     *
     * @return 描述整数区间为空的参数异常
     */
    private static IllegalArgumentException noInteger() {
        return new IllegalArgumentException("randomInt 区间内不存在可选整数");
    }
}
