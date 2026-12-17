package com.hengshucredit.rule.server.billing;

import com.alibaba.fastjson.JSON;
import com.fasterxml.jackson.annotation.JsonFormat;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashSet;
import java.util.TreeMap;

import static com.hengshucredit.rule.server.billing.BillingReportPeriod.TIME;

/** 页面与邮件共用按稳定标识过滤的小时数据。订单表只探测待处理队列，不回扫历史订单。 */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 15)
public class BillingReportQuery {
    private static final int MAX_HOURS = 50000;
    private final NamedParameterJdbcTemplate jdbc;
    private final BillingAccess access;

    /**
     * 初始化计费报表查询所需的协作组件。
     *
     * @param jdbc 数据库访问模板
     * @param access 访问
     */
    public BillingReportQuery(NamedParameterJdbcTemplate jdbc, BillingAccess access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    /**
     * 封装计费报表查询使用的筛选条件。
     *
     * @param authId 鉴权账户主键
     * @param projectId 业务所属项目的主键
     * @param productType 产品类型
     * @param apiId 接口主键
     * @param settlement 结算
     * @param planId 方案主键
     * @param policyId 策略主键
     * @param standard 计费标准
     * @param status 状态值
     * @param beginTime 开始时间
     * @param endTime 时间范围终点
     * @param freq 汇总频率
     * @param keyword 用于模糊筛选的关键字
     */
    public record Filter(Long authId, Long projectId, String productType, Long apiId, String settlement,
                         Long planId, Long policyId, String standard, String status, String beginTime,
                         String endTime, String freq, String keyword) {}
    /**
     * 封装计费报表查询使用的行。
     *
     * @param planId 方案主键
     * @param planVersion 方案版本
     * @param planCode 方案编码
     * @param planName 方案名称
     * @param standard 计费标准
     * @param calls 调用
     * @param hits 命中
     * @param paid 已计费调用的信息
     * @param total 总计
     */
    public record Line(@JsonFormat(shape = JsonFormat.Shape.STRING) long planId, int planVersion, String planCode,
                       String planName, String standard, long calls, long hits, long paid,
                       @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal total) {}
    /**
     * 封装计费报表查询使用的汇总结果。
     *
     * @param id 目标记录的标识
     * @param billNo 账单无
     * @param start 起始
     * @param until 截止时间
     * @param freq 汇总频率
     * @param authId 鉴权账户主键
     * @param authCode 鉴权账户编码
     * @param authName 鉴权名称
     * @param projectId 业务所属项目的主键
     * @param projectCode 项目编码
     * @param projectName 项目名称
     * @param productType 产品类型
     * @param apiId 接口主键
     * @param apiCode 接口编码
     * @param apiName 接口名称
     * @param settlement 结算
     * @param prepaid 是否预付费
     * @param calls 调用
     * @param hits 命中
     * @param paid 已计费调用的信息
     * @param people 涉及的主体数量
     * @param peopleLabel 人数栏目的展示名称
     * @param total 总计
     * @param lines 行集合
     */
    public record Summary(String id, String billNo, String start, String until, String freq,
                          @JsonFormat(shape = JsonFormat.Shape.STRING) long authId, String authCode, String authName,
                          @JsonFormat(shape = JsonFormat.Shape.STRING) long projectId, String projectCode,
                          String projectName, String productType, @JsonFormat(shape = JsonFormat.Shape.STRING) long apiId,
                          String apiCode, String apiName,
                          String settlement, boolean prepaid, long calls, long hits, long paid, Long people, String peopleLabel,
                          @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal total, List<Line> lines) {}
    /**
     * 封装计费报表查询使用的分页结果。
     *
     * @param records 汇总集合
     * @param total 总计
     * @param calls 调用
     * @param hits 命中
     * @param paid 已计费调用的信息
     * @param amount 金额
     * @param pending 是否待处理
     */
    public record Page(List<Summary> records, int total, long calls, long hits, long paid,
                       @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal amount, boolean pending) {}
    /**
     * 封装计费报表查询使用的账单。
     *
     * @param summary 汇总
     * @param days 保留天数
     * @param recipients 收件人
     * @param cc 账单邮件的抄送地址
     * @param partial 是否仅包含部分数据
     * @param observedAt 观测到的时间
     */
    record Statement(Summary summary, Map<LocalDate, Totals> days, List<String> recipients, List<String> cc, boolean partial,
                     LocalDateTime observedAt) {}
    /**
     * 封装计费报表查询使用的小时。
     *
     * @param id 目标记录主键
     * @param time 时间
     * @param bill 账单
     * @param authCode 鉴权账户编码
     * @param authName 鉴权名称
     * @param projectCode 项目编码
     * @param projectName 项目名称
     * @param apiCode 接口编码
     * @param apiName 接口名称
     * @param line 当前处理的文本行
     * @param policyId 策略主键
     * @param status 状态值
     * @param lowest 区间内最低值
     * @param highest 区间内最高值
     * @param identifiedCalls 已识别的调用
     * @param subjectKeyId 主题密钥标识
     */
    private record Hour(long id, LocalDateTime time, BillingReportPeriod.Bill bill, String authCode, String authName,
                        String projectCode, String projectName, String apiCode, String apiName, Line line,
                        long policyId, String status, BigDecimal lowest, BigDecimal highest,
                        long identifiedCalls, String subjectKeyId) {
        /**
         * 判断当前小时汇总行是否满足筛选条件。
         *
         * @param f 筛选条件
         * @return 当前小时汇总行是否满足筛选条件
         */
        boolean matches(Filter f) {
            return (f.planId == null || f.planId == line.planId) && (f.policyId == null || f.policyId == policyId)
                    && (blank(f.standard) || f.standard.equals(line.standard)) && (blank(f.status) || f.status.equals(status));
        }
    }
    /**
     * 汇集本次操作的输出，供调用方在同一业务流程中使用。
     *
     * @param groups 分组配置集合
     * @param pending 是否待处理
     */
    private record Result(List<List<Hour>> groups, boolean pending) {}

    /** 计费报表查询使用的汇总数据。 */
    static final class Totals {
        long requests, calls, hits, paid;
        BigDecimal amount = BigDecimal.ZERO, lowest, highest;

        /**
         * 合并符合条件的统计值。
         *
         * @param other 另一方
         */
        void add(Totals other) {
            requests += other.requests;
            add(other.calls, other.hits, other.paid, other.amount, other.lowest, other.highest);
        }

        /**
         * 合并符合条件的统计值。
         *
         * @param count 条目数
         * @param found 已找到的匹配项
         * @param charged 本次计费信息
         * @param sum 合计
         * @param min 最小
         * @param max 最大
         */
        void add(long count, long found, long charged, BigDecimal sum, BigDecimal min, BigDecimal max) {
            calls += count;
            hits += found;
            paid += charged;
            amount = amount.add(sum);
            if (min != null) lowest = lowest == null ? min : min.min(lowest);
            if (max != null) highest = highest == null ? max : max.max(highest);
        }
    }

    /**
     * 分页读取客户计费汇总。调用入口见 {@code BillingReportController.summary}。
     *
     * @param filter 筛选条件
     * @param pageNum 查询页码
     * @param pageSize 每页返回的记录数
     * @return 分页结果
     */
    public Page page(Filter filter, int pageNum, int pageSize) {
        if (pageNum < 1 || pageSize < 1 || pageSize > 200) throw new IllegalArgumentException("每页应为 1 至 200 条");
        Result result = load(filter);
        Totals total = new Totals();
        for (var rows : result.groups) for (var row : rows) {
            var line = row.line;
            total.add(line.calls, line.hits, line.paid, line.total, row.lowest, row.highest);
        }
        var page = result.groups.stream().skip((long) (pageNum - 1) * pageSize).limit(pageSize).toList();
        List<Summary> records = summarize(page, filter);
        return new Page(records, result.groups.size(), total.calls, total.hits, total.paid, total.amount, result.pending);
    }

    /**
     * 按账单口径查询生成邮件所需的数据。调用入口见 {@code BillingReportController.send}。
     *
     * @param filter 筛选条件
     * @return 账单
     */
    public Statement statement(Filter filter) {
        if (filter.authId == null || filter.projectId == null || filter.apiId == null || blank(filter.productType)
                || blank(filter.settlement) || blank(filter.beginTime) || blank(filter.endTime) || blank(filter.freq))
            throw new IllegalArgumentException("请选择完整的客户、产品、账期及结算方式");
        access.requireSend(filter.projectId);
        access.requireRecipients(filter.authId);
        if (!access.allowed(filter.authId, filter.projectId))
            throw new IllegalArgumentException("鉴权账户已无该项目的授权，请核实后重新预览");
        // 先核对整张账单，防止通过局部方案、结算状态或裁剪时间范围避开完整性校验。
        Result result = load(new Filter(filter.authId, filter.projectId, filter.productType, filter.apiId,
                filter.settlement, null, null, null, null, filter.beginTime, filter.endTime, filter.freq, null));
        if (result.pending) throw new IllegalArgumentException("该账期尚有待结或待汇总订单，请完成后重新预览");
        if (result.groups.size() != 1) throw new IllegalArgumentException("请选择一条当前可见的客户账单");
        var all = result.groups.get(0);
        var rows = all.stream().filter(hour -> hour.matches(filter)).toList();
        if (rows.isEmpty()) throw new IllegalArgumentException("当前筛选下没有可预览的账单记录");
        var period = all.get(0).bill;
        boolean partial = rows.size() != all.size() || !period.start().equals(filter.beginTime) || !period.until().equals(filter.endTime);
        Summary summary = summarize(List.of(rows), filter).get(0);
        if (!summary.start.equals(filter.beginTime) || !summary.until.equals(filter.endTime)
                || blank(summary.apiCode) || blank(summary.apiName) || blank(summary.authName) || blank(summary.authCode)
                || blank(summary.projectCode) || blank(summary.projectName))
            throw new IllegalArgumentException("账期或账单资料不完整，请重新查询");
        Map<LocalDate, Totals> days = new TreeMap<>(Comparator.reverseOrder());
        for (var row : rows) {
            var line = row.line;
            days.computeIfAbsent(row.time.toLocalDate(), d -> new Totals())
                    .add(line.calls, line.hits, line.paid, line.total, row.lowest, row.highest);
        }
        jdbc.query("""
                SELECT DATE(h.hour_start) AS day_key,COUNT(DISTINCT k.key_hash) AS requests
                FROM rule_billing_hour h JOIN rule_billing_hour_key k ON k.hour_id=h.id AND k.kind='R'
                WHERE h.id IN (:ids) GROUP BY day_key
                """, Map.of("ids", ids(rows)), rs -> {
                    days.get(rs.getDate("day_key").toLocalDate()).requests = rs.getLong("requests");
                });
        var accounts = jdbc.queryForList("""
                SELECT config_json FROM rule_billing_policy WHERE kind='ACCOUNT' AND auth_id=:auth
                """, Map.of("auth", filter.authId), String.class);
        if (accounts.size() > 1) throw new IllegalArgumentException("鉴权账户的已审批收件配置不唯一");
        var account = accounts.isEmpty() ? new com.alibaba.fastjson.JSONObject() : JSON.parseObject(accounts.get(0));
        var recipients = account.getJSONArray("recipients");
        var cc = account.getJSONArray("cc");
        var observedAt = jdbc.queryForObject("SELECT UTC_TIMESTAMP() + INTERVAL 8 HOUR", Map.of(), LocalDateTime.class);
        return new Statement(summary, days, recipients == null ? List.of() : recipients.toJavaList(String.class),
                cc == null ? List.of() : cc.toJavaList(String.class), partial, observedAt);
    }

    // 已经过项目和账户权限过滤的本页小时 ID 按所属账单分组。一次索引查询完成整页跨小时去重。
    /**
     * 汇总已筛选的小时记录。供 {@code page} 使用。
     *
     * @param groups 分组配置集合
     * @param filter 筛选条件
     * @return 汇总列表
     */
    private List<Summary> summarize(List<List<Hour>> groups, Filter filter) {
        var selected = new ArrayList<long[]>();
        for (int i = 0; i < groups.size(); i++) {
            for (Hour row : groups.get(i)) if (row.identifiedCalls > 0) selected.add(new long[]{i, row.id});
        }
        long[] counts = new long[groups.size()];
        if (!selected.isEmpty()) {
            jdbc.query("""
                    SELECT page_rows.bill_index,COUNT(DISTINCT k.key_hash) AS people
                    FROM JSON_TABLE(:selected,'$[*]' COLUMNS (
                        bill_index INT PATH '$[0]', hour_id BIGINT PATH '$[1]'
                    )) AS page_rows
                    STRAIGHT_JOIN rule_billing_hour_key k FORCE INDEX (PRIMARY)
                      ON k.hour_id=page_rows.hour_id AND k.kind='S'
                    GROUP BY page_rows.bill_index
                    """, Map.of("selected", JSON.toJSONString(selected)), rs -> {
                        counts[rs.getInt("bill_index")] = rs.getLong("people");
                    });
        }
        var summaries = new ArrayList<Summary>(groups.size());
        for (int i = 0; i < groups.size(); i++) summaries.add(summarize(groups.get(i), filter, counts[i]));
        return summaries;
    }

    /**
     * 汇总已筛选的小时记录。供 {@code page} 使用。
     *
     * @param rows 小时集合
     * @param filter 筛选条件
     * @param count 条目数
     * @return 汇总结果
     */
    private Summary summarize(List<Hour> rows, Filter filter, long count) {
        Hour first = rows.get(0);
        BillingReportPeriod.Bill bill = first.bill;
        var keys = new HashSet<String>();
        long identified = 0;
        Map<String, Line> lines = new LinkedHashMap<>();
        Totals total = new Totals();
        for (var hour : rows) {
            Line l = hour.line;
            identified += hour.identifiedCalls;
            if (hour.identifiedCalls > 0) keys.add(hour.subjectKeyId);
            total.add(l.calls, l.hits, l.paid, l.total, hour.lowest, hour.highest);
            lines.merge(l.planId + "-" + l.planVersion, l, (a, b) -> new Line(a.planId, a.planVersion,
                    a.planCode, a.planName, a.standard, a.calls + b.calls, a.hits + b.hits, a.paid + b.paid,
                    a.total.add(b.total)));
        }
        String start = !blank(filter.beginTime) && filter.beginTime.compareTo(bill.start()) > 0 ? filter.beginTime : bill.start();
        String until = !blank(filter.endTime) && filter.endTime.compareTo(bill.until()) < 0 ? filter.endTime : bill.until();
        Long people = count > 0 && keys.size() == 1 && !keys.contains(null) ? count : null;
        String label;
        if (identified == 0) label = "未统计";
        else if (keys.size() > 1) label = "未统计（跨密钥无法准确去重）";
        else if (people == null) label = "未统计（识别信息不完整）";
        else label = (identified < total.calls ? "仅已识别 " : "") + people + " 人";
        return new Summary(bill.number(), bill.number(), start, until, bill.freq(), bill.authId(), first.authCode,
                first.authName, bill.projectId(), first.projectCode, first.projectName, bill.productType(), bill.apiId(),
                first.apiCode, first.apiName, bill.settlement(), "prepaid".equals(bill.settlement()),
                total.calls, total.hits, total.paid, people, label, total.amount, List.copyOf(lines.values()));
    }

    /**
     * 取得参与筛选的业务对象主键。供 {@code statement} 使用。
     *
     * @param rows 小时集合
     * @return 参与筛选的业务对象主键列表
     */
    private static List<Long> ids(List<Hour> rows) { return rows.stream().map(Hour::id).toList(); }

    /**
     * 加载报表关联的基础信息。供 {@code page} 使用。
     *
     * @param f 筛选条件
     * @return 处理结果
     */
    private Result load(Filter f) {
        var period = BillingReportPeriod.parse(f.freq);
        if (f.projectId != null) access.requireRead(f.projectId);
        var projects = access.readableProjects();
        if (projects != null && projects.isEmpty()) return new Result(List.of(), false);
        var params = new HashMap<String, Object>();
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        if (projects != null) {
            where.append(" AND h.project_id IN (:projects)");
            params.put("projects", projects);
        }
        match(where, params, "project_id", f.projectId);
        match(where, params, "auth_id", f.authId);
        match(where, params, "product_type", f.productType);
        match(where, params, "product_id", f.apiId);
        match(where, params, "settlement", f.settlement);
        match(where, params, "plan_id", f.planId);
        match(where, params, "policy_id", f.policyId);
        if (!blank(f.beginTime)) {
            where.append(" AND h.hour_start>=:begin");
            params.put("begin", time(f.beginTime));
        }
        if (!blank(f.endTime)) {
            where.append(" AND h.hour_start<:end");
            params.put("end", time(f.endTime));
        }
        if (!blank(f.beginTime) && !blank(f.endTime) && f.beginTime.compareTo(f.endTime) >= 0)
            throw new IllegalArgumentException("账期结束时间须晚于开始时间");
        String index = f.authId != null ? "idx_order_report_auth"
                : f.projectId != null || projects != null ? "idx_order_report_project" : "idx_order_report";
        String queue = "SELECT 1 FROM rule_billing_order h FORCE INDEX (" + index + ")"
                + where.toString().replace("h.hour_start", "h.occur_time") + " AND h.report_pending=1 LIMIT 1";
        boolean pending = !jdbc.queryForList(queue, params, Integer.class).isEmpty();
        match(where, params, "standard", f.standard);
        match(where, params, "status", f.status);
        String sql = """
                SELECT h.*,a.auth_code,a.auth_name,u.key_id AS subject_key_id,
                       IF(h.project_id=0,'GLOBAL',p.project_code) AS project_code,
                       IF(h.project_id=0,'全局',p.project_name) AS project_name,
                       COALESCE(r.rule_code,e.experiment_code) AS api_code,
                       COALESCE(r.rule_name,e.experiment_name) AS api_name
                FROM rule_billing_hour h
                LEFT JOIN rule_project_auth a ON a.id=h.auth_id
                LEFT JOIN rule_project p ON p.id=h.project_id
                LEFT JOIN rule_definition r ON h.product_type='RULE' AND r.id=h.product_id
                LEFT JOIN rule_experiment e ON h.product_type='EXPERIMENT' AND e.id=h.product_id
                LEFT JOIN rule_billing_usage u ON h.identified_calls>0
                    AND u.pool_key=CONCAT('A/',h.auth_id,'/',h.project_id,'/',h.product_type,'/',h.product_id)
                    AND u.month_start=DATE_FORMAT(h.hour_start,'%Y-%m-01')
                """ + where + " ORDER BY h.hour_start DESC,h.id DESC LIMIT " + (MAX_HOURS + 1);
        List<Hour> hours = jdbc.query(sql, params, (rs, n) -> {
            var time = rs.getObject("hour_start", LocalDateTime.class);
            var bill = period.bill(time, rs.getLong("auth_id"), rs.getLong("project_id"),
                    rs.getString("product_type"), rs.getLong("product_id"), rs.getString("settlement"));
            var line = new Line(rs.getLong("plan_id"), rs.getInt("plan_version"), rs.getString("plan_code"),
                    rs.getString("plan_name"), rs.getString("standard"), rs.getLong("calls"),
                    rs.getLong("hits"), rs.getLong("paid"), rs.getBigDecimal("amount"));
            return new Hour(rs.getLong("id"), time, bill, rs.getString("auth_code"), rs.getString("auth_name"),
                    rs.getString("project_code"), rs.getString("project_name"), rs.getString("api_code"),
                    rs.getString("api_name"), line, rs.getLong("policy_id"), rs.getString("status"),
                    rs.getBigDecimal("lowest"), rs.getBigDecimal("highest"), rs.getLong("identified_calls"),
                    rs.getString("subject_key_id"));
        });
        if (hours.size() > MAX_HOURS) throw new IllegalArgumentException("小时汇总超过 5 万行，请缩小账期或选择项目和客户");
        Map<BillingReportPeriod.Bill, List<Hour>> groups = new TreeMap<>(Comparator
                .comparing(BillingReportPeriod.Bill::start).reversed().thenComparingLong(BillingReportPeriod.Bill::authId)
                .thenComparing(BillingReportPeriod.Bill::number));
        for (var hour : hours) groups.computeIfAbsent(hour.bill, k -> new ArrayList<>()).add(hour);
        // 关键字定位整张账单，不能悄悄剔除同账单内其他方案的费用。
        if (!blank(f.keyword)) {
            String keyword = f.keyword.trim().toLowerCase(Locale.ROOT);
            groups.values().removeIf(rows -> rows.stream().noneMatch(row ->
                    String.join(" ", row.bill.number(), row.authCode, row.authName, row.projectCode, row.projectName,
                            row.apiCode, row.apiName, row.line.planCode, row.line.planName).toLowerCase(Locale.ROOT).contains(keyword)));
        }
        return new Result(List.copyOf(groups.values()), pending);
    }

    /**
     * 判断查询文本是否为空。
     *
     * @param text 输入文本
     * @return 查询文本是否为空
     */
    private static boolean blank(String text) { return text == null || text.isBlank(); }

    /**
     * 将业务时间转换为报表时间。供 {@code load} 使用。
     *
     * @param value 待处理的原值
     * @return 将业务时间转换为报表时间
     * @throws IllegalArgumentException 汇总起止时间须为整点，格式 yyyy-MM-dd HH:00:00
     */
    private static LocalDateTime time(String value) {
        try {
            var time = LocalDateTime.parse(value, TIME);
            if (time.getMinute() == 0 && time.getSecond() == 0) return time;
        } catch (DateTimeParseException ignored) {
            // 统一提示日期格式与小时边界。
        }
        throw new IllegalArgumentException("汇总起止时间须为整点，格式 yyyy-MM-dd HH:00:00");
    }

    /**
     * 核对字段是否满足筛选条件。供 {@code load} 使用。
     *
     * @param sql 接收追加内容的可变文本缓冲区
     * @param params 本次调用的业务参数，键为字段原名
     * @param column 字段列名
     * @param value 待处理的原值
     */
    private static void match(StringBuilder sql, Map<String, Object> params, String column, Object value) {
        if (value == null || value instanceof String text && blank(text)) return;
        sql.append(" AND h.").append(column).append("=:").append(column);
        params.put(column, value);
    }
}
