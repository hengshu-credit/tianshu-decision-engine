package com.hengshucredit.rule.server.billing;

import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 所有时点均为北京时间。周期只影响查询分组，不改变订单归属与价格。
 *
 * @param code 业务编码
 * @param anchor 引用起点
 * @param unit 单位
 * @param step 当前执行步骤
 */
public record BillingReportPeriod(String code, LocalDateTime anchor, ChronoUnit unit, int step) {
    static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final Pattern FREQ = Pattern.compile("([1-9]\\d{0,2})?(H|D|W|M[SE]?|Q[SE]?|Y[SE]?)(?:-(SUN|MON|TUE|WED|THU|FRI|SAT))?");
    private static final List<String> ENDS = List.of("SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT");
    private static final Pattern BILL = Pattern.compile("BD-([0-9A-Za-z-]+)-(\\d{10})-(\\d+)-(\\d+)-(RULE|EXPERIMENT)-(\\d+)-([PM])");
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("uuuuMMddHH")
            .withResolverStyle(ResolverStyle.STRICT);

    /**
     * 解析报表频率和日期范围。调用入口见 {@code fromBillNo}。
     *
     * @param raw 尚未转换的原始值
     * @return 计费报表统计周期
     * @throws IllegalArgumentException 请输入 1 至 999 个周期，如 6h、2D、2W-SUN、3MS、QS、YS
     */
    static BillingReportPeriod parse(String raw) {
        var m = FREQ.matcher(raw == null ? "MS" : raw.trim().toUpperCase(Locale.ROOT));
        if (!m.matches() || m.group(3) != null && !"W".equals(m.group(2)))
            throw new IllegalArgumentException("请输入 1 至 999 个周期，如 6h、2D、2W-SUN、3MS、QS、YS");
        int count = m.group(1) == null ? 1 : Integer.parseInt(m.group(1));
        String prefix = count == 1 ? "" : String.valueOf(count);
        var base = LocalDateTime.of(1970, 1, 1, 0, 0);
        String end = m.group(3) == null ? "SUN" : m.group(3);
        return switch (m.group(2).charAt(0)) {
            case 'H' -> new BillingReportPeriod(prefix + "h", base, ChronoUnit.HOURS, count);
            case 'D' -> new BillingReportPeriod(prefix + "D", base, ChronoUnit.HOURS, count * 24);
            case 'W' -> new BillingReportPeriod(prefix + "W-" + end, base.plusDays(4L + ENDS.indexOf(end)),
                    ChronoUnit.HOURS, count * 168);
            case 'M' -> new BillingReportPeriod(prefix + "MS", base, ChronoUnit.MONTHS, count);
            case 'Q' -> new BillingReportPeriod(prefix + "QS", base, ChronoUnit.MONTHS, count * 3);
            default -> new BillingReportPeriod(prefix + "YS", base, ChronoUnit.MONTHS, count * 12);
        };
    }

    /**
     * 按北京时间确定本周期的起点。调用入口见 {@code bill}。
     *
     * @param hour 小时
     * @return 本周期的起点
     */
    LocalDateTime start(LocalDateTime hour) {
        var boundary = unit == ChronoUnit.MONTHS ? hour.withDayOfMonth(1).toLocalDate().atStartOfDay() : hour;
        return anchor.plus(Math.floorDiv(unit.between(anchor, boundary), step) * step, unit);
    }

    /**
     * 计算给定时间所属的账单周期。
     *
     * @param hour 小时
     * @param authId 鉴权账户主键
     * @param projectId 业务所属项目的主键
     * @param productType 产品类型
     * @param apiId 接口主键
     * @param settlement 结算
     * @return 账单
     */
    Bill bill(LocalDateTime hour, long authId, long projectId, String productType, long apiId, String settlement) {
        LocalDateTime start = start(hour);
        return new Bill(code, TIME.format(start), TIME.format(start.plus(step, unit)), authId, projectId, productType, apiId, settlement);
    }

    /**
     * 封装计费报表统计周期使用的账单。
     *
     * @param freq 汇总频率
     * @param start 起始
     * @param until 截止时间
     * @param authId 鉴权账户主键
     * @param projectId 业务所属项目的主键
     * @param productType 产品类型
     * @param apiId 接口主键
     * @param settlement 结算
     */
    public record Bill(String freq, String start, String until, long authId, long projectId, String productType,
                       long apiId, String settlement) {
        /**
         * 生成与客户计费周期对应的账单编号。
         *
         * @return 与客户计费周期对应的账单编号
         */
        String number() {
            return "BD-" + freq + "-" + HOUR.format(LocalDateTime.parse(start, TIME)) + "-" + authId + "-"
                    + projectId + "-" + productType + "-" + apiId + "-" + ("prepaid".equals(settlement) ? "P" : "M");
        }
    }

    /**
     * 从账单编号恢复所属周期。调用入口见 {@code BillingRecordQuery.orderFilters}。
     *
     * @param value 待处理的原值
     * @return 账单
     */
    public static Bill fromBillNo(String value) {
        var m = BILL.matcher(value == null ? "" : value.trim());
        if (m.matches()) {
            try {
                Bill bill = parse(m.group(1)).bill(LocalDateTime.parse(m.group(2), HOUR), Long.parseLong(m.group(3)),
                        Long.parseLong(m.group(4)), m.group(5), Long.parseLong(m.group(6)),
                        m.group(7).equals("P") ? "prepaid" : "postpaid");
                if (bill.number().equals(m.group())) return bill;
            } catch (DateTimeException | NumberFormatException invalid) {
                throw new IllegalArgumentException("账单编号中的时间或标识无效");
            }
        }
        throw new IllegalArgumentException("账单编号无效，请重新选择汇总行");
    }
}
