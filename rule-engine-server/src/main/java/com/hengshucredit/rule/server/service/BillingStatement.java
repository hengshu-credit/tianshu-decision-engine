package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.RuleBillingConfig;
import com.hengshucredit.rule.model.entity.RuleBillingSummary;
import org.springframework.web.util.HtmlUtils;
import com.hengshucredit.rule.server.system.MailTheme;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 表示一份账单的汇总与明细，供账单生成和发送流程消费。 */
final class BillingStatement {
    final String project, projectCode, company;
    final LocalDate begin, end;
    final Map<Long, RuleBillingConfig> products;
    final Map<String, CurrencyBill> currencies = new TreeMap<>();

    /**
     * 初始化计费账单的运行参数。
     *
     * @param project 当前项目记录
     * @param projectCode 项目编码
     * @param company 公司
     * @param begin 查询或统计的时间起点
     * @param end 查询或统计的时间终点
     * @param products 产品
     * @param rows 计费汇总集合
     */
    BillingStatement(String project, String projectCode, String company, LocalDate begin, LocalDate end,
                     Map<Long, RuleBillingConfig> products, List<RuleBillingSummary> rows) {
        this.project = required(project, "项目名称");
        this.projectCode = required(projectCode, "项目编码");
        this.company = required(company, "公司抬头");
        this.begin = begin;
        this.end = end;
        this.products = products;
        for (var row : rows) {
            required(products.get(row.getBillingConfigId()).getBillingName(), "计费名称");
            currencies.computeIfAbsent(required(row.getCurrency(), "币种"), key -> new CurrencyBill()).add(row);
        }
    }

    /**
     * 检查生成账单所需的必填项。
     *
     * @param value 待处理的原值
     * @param field 当前处理的字段
     * @return 通过必填检查的字段值
     * @throws IllegalArgumentException 账单缺少
     */
    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("账单缺少" + field + "，请补齐后发送");
        return value;
    }

    /** 计费账单使用的汇总数据。 */
    static final class Totals {
        Long requests = 0L;
        long calls, charged;
        BigDecimal amount = BigDecimal.ZERO;
        private BigDecimal lowest, highest;
        private boolean missingPrice;

        /**
         * 将一条明细计入当前账单的汇总。
         *
         * @param row 当前数据行
         * @throws IllegalArgumentException 计费汇总缺少次数或金额，请刷新对应日期后发送
         */
        void add(RuleBillingSummary row) {
            if (row.getTotalCount() == null || row.getChargedCount() == null || row.getTotalAmount() == null)
                throw new IllegalArgumentException("计费汇总缺少次数或金额，请刷新对应日期后发送");
            if (row.getRequestCount() == null) requests = null;
            else if (requests != null) requests += row.getRequestCount();
            calls += row.getTotalCount();
            charged += row.getChargedCount();
            amount = amount.add(row.getTotalAmount());
            BigDecimal min = row.getMinUnitPrice() == null ? row.getBilledUnitPrice() : row.getMinUnitPrice();
            BigDecimal max = row.getMaxUnitPrice() == null ? row.getBilledUnitPrice() : row.getMaxUnitPrice();
            if (min == null || max == null) {
                missingPrice = true;
            } else {
                lowest = lowest == null ? min : lowest.min(min);
                highest = highest == null ? max : highest.max(max);
            }
        }

        /**
         * 读取账单中的请求数量。
         *
         * @return 账单中的请求数量
         */
        Object requestsValue() { return requests == null ? "未记录" : requests; }
        /**
         * 读取本项计费单价。
         *
         * @return 本项计费单价
         */
        Object priceValue() {
            if (missingPrice) return "历史单价未记录";
            return lowest.compareTo(highest) == 0 ? lowest : number(lowest) + "–" + number(highest);
        }
    }

    /** 计费账单使用的币种账单。 */
    static final class CurrencyBill {
        final Section period = new Section();
        final Map<YearMonth, Section> months = new TreeMap<>(Comparator.reverseOrder());
        final Map<LocalDate, Section> days = new TreeMap<>(Comparator.reverseOrder());

        /**
         * 将一条明细计入当前账单的汇总。
         *
         * @param row 当前数据行
         */
        void add(RuleBillingSummary row) {
            period.add(row);
            months.computeIfAbsent(YearMonth.from(row.getSummaryDate()), key -> new Section()).add(row);
            days.computeIfAbsent(row.getSummaryDate(), key -> new Section()).add(row);
        }
    }

    /** 计费账单使用的分段。 */
    static final class Section {
        final Totals total = new Totals();
        final Map<Long, Totals> byProduct = new TreeMap<>();

        /**
         * 将一条明细计入当前账单的汇总。
         *
         * @param row 当前数据行
         */
        void add(RuleBillingSummary row) {
            total.add(row);
            byProduct.computeIfAbsent(row.getBillingConfigId(), key -> new Totals()).add(row);
        }
    }

    /**
     * 生成展示给收件人的账单标题。
     *
     * @return 展示给收件人的账单标题
     */
    String title() {
        return (YearMonth.from(begin).equals(YearMonth.from(end)) ? YearMonth.from(begin).toString() : begin + " 至 " + end) + " 数据服务账单";
    }

    /**
     * 生成邮件正文的账单说明。调用入口见 {@code plain}。
     *
     * @return 邮件正文的账单说明
     */
    String introduction() {
        return "您好！随信附上" + project + "从 " + begin + " 到 " + end + " 已汇总的数据服务账单，"
                + "共 " + currencies.values().stream().flatMap(s -> s.period.byProduct.keySet().stream()).distinct().count()
                + " 项产品，结算币种为 " + String.join("、", currencies.keySet()) + "。请核对下列费用，逐日明细见附件。";
    }

    /**
     * 将输入解析为数值。调用入口见 {@code plain}。
     *
     * @param value 转换前的原始值
     * @return 账单使用的数值文本
     */
    static String number(Object value) {
        return value instanceof BigDecimal decimal ? decimal.stripTrailingZeros().toPlainString() : String.valueOf(value);
    }

    /**
     * 按金额口径格式化数值。调用入口见 {@code plain}。
     *
     * @param currency 币种
     * @param value 精确小数
     * @return 格式化后的金额文本
     */
    static String money(String currency, BigDecimal value) {
        return currency + " " + amountText(value);
    }

    /**
     * 组合币种和账单金额的展示文本。供 {@code money} 使用。
     *
     * @param value 精确小数
     * @return 金额文本
     */
    private static String amountText(BigDecimal value) {
        return value.setScale(Math.max(2, value.stripTrailingZeros().scale())).toPlainString();
    }

    /**
     * 生成账单的纯文本内容。
     *
     * @return 账单的纯文本内容
     */
    String plain() {
        StringBuilder out = new StringBuilder("尊敬的").append(project).append("团队：\n").append(introduction()).append('\n');
        currencies.forEach((unit, bill) -> {
            out.append('\n').append(unit).append(" 账单\n本期合计　").append(money(unit, bill.period.total.amount)).append('\n');
            bill.months.forEach((month, section) -> {
                out.append("  ").append(month).append(" 月度合计　").append(money(unit, section.total.amount)).append('\n');
                section.byProduct.forEach((id, line) -> out.append("    ").append(products.get(id).getBillingName())
                        .append("　").append(money(unit, line.amount)).append("（调用 ").append(line.calls)
                        .append(" 次，计费 ").append(line.charged).append(" 次，单价 ").append(number(line.priceValue())).append("）\n"));
            });
        });
        return out.toString();
    }

    /**
     * 生成邮件正文中的账单表格。
     *
     * @param theme 主题
     * @return 邮件正文中的账单表格
     */
    String tablesHtml(MailTheme theme) {
        StringBuilder out = new StringBuilder();
        currencies.forEach((unit, bill) -> {
            out.append("<h3 style='margin:16px 0 6px;font-size:12px'>").append(HtmlUtils.htmlEscape(unit, "UTF-8")).append(" 账单</h3>")
                    .append("<div class='bill-scroll' role='region' aria-label='账单明细' tabindex='0' ")
                    .append("style='width:100%;max-width:100%;overflow-x:auto'>")
                    .append("<table cellspacing='0' cellpadding='5' style='width:max-content;min-width:100%;")
                    .append("border-collapse:collapse;font-size:12px;line-height:1.5;white-space:nowrap;color:")
                    .append(theme.text()).append("'><thead style='background:").append(theme.accent())
                    .append(";color:").append(theme.onAccent()).append("'><tr>");
            for (String label : List.of("月份", "产品", "请求次数", "调用次数", "计费次数", "计费单价", "账单费用"))
                out.append("<th scope='col' style='white-space:nowrap'>").append(label).append("</th>");
            out.append("</tr></thead><tbody>");
            appendRow(out, "本期合计", "—", bill.period.total, theme.total(), theme.border(), false);
            bill.months.forEach((month, section) -> {
                appendRow(out, month.toString(), "月度合计", section.total, theme.month(), theme.border(), false);
                section.byProduct.forEach((id, line) -> appendRow(out, month.toString(), products.get(id).getBillingName(),
                        line, theme.surface(), theme.border(), true));
            });
            out.append("</tbody></table></div>");
        });
        out.append("<p style='color:").append(theme.muted()).append("'>请求次数按各产品的日汇总累加。</p>");
        if (currencies.values().stream().anyMatch(section -> section.period.total.requests == null))
            out.append("<p style='color:").append(theme.muted()).append("'>部分明细缺少请求标识，对应请求次数标为“未记录”。</p>");
        return out.toString();
    }

    /**
     * 追加一行账单明细。供 {@code tablesHtml} 使用。
     *
     * @param out 接收追加内容的可变文本缓冲区
     * @param month 业务归属月份
     * @param product 产品
     * @param totals 总计
     * @param background 后台
     * @param border 边框
     * @param detail 是否详情
     */
    private static void appendRow(StringBuilder out, String month, String product, Totals totals, String background,
                                  String border, boolean detail) {
        String cell = "white-space:nowrap;border-bottom:1px solid " + border;
        out.append("<tr style='background:").append(background).append(detail ? "'>" : ";font-weight:bold'>")
                .append("<th scope='row' style='text-align:left;font-weight:inherit;").append(cell).append("'>")
                .append(HtmlUtils.htmlEscape(month, "UTF-8")).append("</th><td style='text-align:left;").append(cell)
                .append("'>").append(HtmlUtils.htmlEscape(product, "UTF-8")).append("</td>");
        for (Object value : List.of(totals.requestsValue(), totals.calls, totals.charged,
                detail ? totals.priceValue() : "—", amountText(totals.amount))) {
            out.append("<td style='text-align:right;").append(cell).append("'>")
                    .append(HtmlUtils.htmlEscape(number(value), "UTF-8")).append("</td>");
        }
        out.append("</tr>");
    }
}
