package com.hengshucredit.rule.server.derived;

import com.alibaba.fastjson.JSONObject;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.function.Function;

/**
 * 进件截止时间限定已发生的记录，统计起止点则可以按业务时间字段计算。
 *
 * @param entryCutoff 本次请求的进件截止时刻
 * @param from 窗口下界，包含该时刻，空表示不设下界
 * @param before 统计窗口上界，不含该时刻
 * @param fieldKey 可选的历史业务时间字段键
 * @param nullPolicy 缺失时间时的处理策略
 */
record HistoryWindow(LocalDateTime entryCutoff, LocalDateTime from, LocalDateTime before, String fieldKey, String nullPolicy) {
    /**
     * 选择进件时间或当前请求中的业务时间为统计基准，按空值策略决定是否纳入记录。
     *
     * @param config 衍生表达式或历史统计的配置对象
     * @param entry 当前请求开始时间
     * @param input 求取当前请求操作数值的回调
     * @return 同时包含进件截止和统计时间轴的窗口
     */
    static HistoryWindow resolve(JSONObject config, LocalDateTime entry, Function<JSONObject, Object> input) {
        String unit = config.getString("windowUnit");
        if ("ALL".equals(unit)) return new HistoryWindow(entry, null, entry, null, null);
        JSONObject field = DerivedVariableConfig.windowField(config);
        String policy = config.getString("nullTimePolicy");
        LocalDateTime anchor = entry;
        if (field != null) {
            Object value = input.apply(field);
            if (empty(value) && "INCLUDE".equals(policy)) return new HistoryWindow(entry, null, entry, null, policy);
            anchor = empty(value) && "ENTRY".equals(policy) ? entry : time(value);
        }
        LocalDateTime start = anchor == null ? null : DerivedVariableService.historyStart(anchor, config.getLongValue("window"), unit);
        return new HistoryWindow(entry, start, anchor, field == null ? null : DerivedVariableConfig.fieldKey(field), policy);
    }

    /**
     * 用左闭右开区间核对历史业务时间，进件时间的筛选已由查询完成。
     *
     * @param row 待匹配的历史进件
     * @return 该进件是否满足当前窗口条件
     */
    boolean matches(HistoryQuery.Row row) {
        if (fieldKey == null) return true; // 进件时间窗口已由查询施加。
        if (before == null) return false;
        Object value = row.fields().get(fieldKey);
        LocalDateTime at;
        if (empty(value)) {
            if ("INCLUDE".equals(nullPolicy)) return true;
            at = "ENTRY".equals(nullPolicy) ? row.occurredAt() : null;
        } else {
            at = time(value);
        }
        return at != null && !at.isBefore(from) && at.isBefore(before);
    }

    /**
     * 应用时间缺失策略前识别空白输入。
     *
     * @param value 待判断的时间值
     * @return 值为空或空白文本时为真
     */
    private static boolean empty(Object value) {
        return value == null || value instanceof String text && text.isBlank();
    }

    /**
     * 解析本地日期时间、日期和整数毫秒时间戳，含偏移量的输入按系统时区转换。
     *
     * @param value 当前或历史记录中的时间字段
     * @return 本地时间，无法解析时为空
     */
    private static LocalDateTime time(Object value) {
        if (value instanceof LocalDateTime dateTime) return dateTime;
        if (value instanceof LocalDate date) return date.atStartOfDay();
        if (value instanceof java.util.Date date) return LocalDateTime.ofInstant(Instant.ofEpochMilli(date.getTime()), ZoneId.systemDefault());
        if (value instanceof Number number) {
            try {
                long millis = new java.math.BigDecimal(number.toString()).longValueExact();
                return LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault());
            } catch (ArithmeticException | NumberFormatException invalid) { return null; }
        }
        if (!(value instanceof CharSequence)) return null;
        String text = value.toString().trim().replace(' ', 'T');
        try {
            if (text.length() == 10) return LocalDate.parse(text).atStartOfDay();
            var parsed = DateTimeFormatter.ISO_DATE_TIME.parseBest(text, OffsetDateTime::from, LocalDateTime::from);
            return parsed instanceof OffsetDateTime offset ? LocalDateTime.ofInstant(offset.toInstant(), ZoneId.systemDefault()) : (LocalDateTime) parsed;
        } catch (DateTimeParseException invalid) { return null; }
    }
}
