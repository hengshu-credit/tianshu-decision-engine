package com.hengshucredit.rule.server.billing;

import com.hengshucredit.rule.server.billing.BillingReportQuery.Statement;
import com.hengshucredit.rule.server.billing.BillingReportQuery.Totals;
import com.hengshucredit.rule.server.system.MailTheme;
import com.hengshucredit.rule.server.system.SystemBrandAssetService.StatementBrand;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.web.util.HtmlUtils;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;

/**
 * 邮件正文、预览和四张工作表均由同一份已核对的账单数据生成。
 *
 * @param name 配置名称
 * @param preview 预览
 * @param sheets 待生成的账单工作表
 */
record BillingReportStatement(String name, Preview preview, List<Sheet> sheets) {
    /**
     * 封装对账单使用的预览。
     *
     * @param recipient 收件人
     * @param title 展示标题
     * @param text 输入文本
     * @param billing 计费
     */
    record Preview(String recipient, String title, String text, Billing billing) {}
    /**
     * 封装对账单使用的计费。
     *
     * @param currency 币种
     * @param rows 行集合
     * @param summary 汇总
     */
    record Billing(String currency, List<Row> rows, String summary) {}
    /**
     * 封装对账单使用的数据行。
     *
     * @param kind 业务类别
     * @param month 业务归属月份
     * @param product 产品
     * @param requests 请求
     * @param calls 调用
     * @param charged 本次计费信息
     * @param price 价格
     * @param amount 金额
     */
    record Row(String kind, String month, String product, long requests, long calls, long charged,
               String price, String amount) {
        /**
         * 生成明细行对应的单元格。
         *
         * @return 明细行对应的单元格列表
         */
        List<Object> cells() { return List.of(month, product, requests, calls, charged, price, amount); }
    }
    /**
     * 封装对账单使用的工作表。
     *
     * @param name 配置名称
     * @param title 展示标题
     * @param headers 请求或响应的头字段
     * @param rows 记录集合
     */
    record Sheet(String name, String title, List<String> headers, List<List<Object>> rows) {}
    private static final List<String> COLUMNS = List.of("月份", "产品", "请求次数", "调用次数", "计费次数", "计费单价", "账单费用");

    /**
     * 依据同一份汇总结果生成可预览和发送的账单。调用入口见 {@code BillingReportController.send}。
     *
     * @param data 账单
     * @return 计费报表账单
     */
    static BillingReportStatement build(Statement data) {
        return build(data, data.observedAt());
    }

    /**
     * 依据同一份汇总结果生成可预览和发送的账单。调用入口见 {@code BillingReportController.send}。
     *
     * @param data 账单
     * @param observedAt 观测到的时间
     * @return 计费报表账单
     */
    static BillingReportStatement build(Statement data, LocalDateTime observedAt) {
        var b = data.summary();
        boolean open = observedAt.isBefore(LocalDateTime.parse(b.until(), BillingReportPeriod.TIME));
        String note = open ? "账期尚未结束。截至 " + BillingReportPeriod.TIME.format(observedAt)
                + "（北京时间），本次统计仅包含已汇总记录，所列金额并非最终费用。" : "";
        String subtitle = open ? "\n" + note : "";
        var months = new TreeMap<YearMonth, Totals>(Comparator.reverseOrder());
        var total = new Totals();
        List<List<Object>> daily = new ArrayList<>(), monthly = new ArrayList<>(), plans = new ArrayList<>();
        data.days().forEach((date, d) -> {
            if (d.requests <= 0 || d.requests > d.calls || d.hits > d.calls || d.paid > d.calls
                    || d.amount.signum() < 0 || (d.paid == 0) != (d.amount.signum() == 0)
                    || d.paid > 0 && (d.lowest == null || d.highest == null || d.lowest.signum() <= 0
                    || d.lowest.multiply(BigDecimal.valueOf(d.paid)).compareTo(d.amount) > 0
                    || d.highest.multiply(BigDecimal.valueOf(d.paid)).compareTo(d.amount) < 0))
                throw new IllegalArgumentException("账单请求数、调用量或成交价异常，请复核小时汇总");
            total.add(d);
            months.computeIfAbsent(YearMonth.from(date), k -> new Totals()).add(d);
            daily.add(List.of(date.toString(), b.projectName(), b.apiName(), d.requests, d.calls, d.paid,
                    price(d), d.amount, "CNY", d.hits));
        });
        verify(total, b);
        var byPlan = new Totals();
        for (var l : b.lines()) {
            if (l.planCode().isBlank() || l.planName().isBlank() || l.planVersion() < 1)
                throw new IllegalArgumentException("计价方案版本资料不完整，无法发送");
            String standard = switch (l.standard()) {
                case "query" -> "查询";
                case "hit" -> "查得";
                case "api" -> "按接口计费条件";
                default -> throw new IllegalArgumentException("订单快照缺少计费标准");
            };
            byPlan.add(l.calls(), l.hits(), l.paid(), l.total(), null, null);
            plans.add(List.of(l.planCode(), l.planName(), "V" + l.planVersion(), standard, l.calls(), l.hits(),
                    l.paid(), l.total(), "CNY"));
        }
        verify(byPlan, b);
        var rows = new ArrayList<Row>();
        rows.add(line("total", "本期合计", "—", total));
        months.forEach((month, m) -> {
            rows.add(line("month", month.toString(), "月度合计", m));
            rows.add(line("product", month.toString(), b.apiName(), m));
        });
        String span = b.start() + " 至 " + b.until();
        String payment = b.prepaid() ? "预充值已扣" : "后付费应收";
        String title = ("MS".equals(b.freq()) ? b.start().substring(0, 7) : span) + " 数据服务账单" + (open ? "（暂计）" : "");
        String text = "您好！随信附上" + b.projectName() + "项目的" + b.apiName() + "服务账单，账期为 " + span
                + "（北京时间，不含结束时刻），共 1 项产品，结算币种为 CNY。" + note + "请核对下列费用，逐日明细见附件。";
        String summary = "本期查得 " + total.hits + " 次，查询人数" + b.peopleLabel() + "，" + payment + " ¥" + money(total.amount) + "。";
        var preview = new Preview(b.authName() + "团队", title, text, new Billing("CNY", List.copyOf(rows), summary));
        for (Row r : rows) {
            boolean all = "total".equals(r.kind);
            monthly.add(List.of("CNY", all ? span : r.month, b.projectName(), all ? r.month : r.product,
                    r.requests, r.calls, r.charged, r.price, new BigDecimal(r.amount),
                    "product".equals(r.kind) ? b.apiCode() : payment));
        }
        String product = "RULE".equals(b.productType()) ? "规则" : "实验";
        var sheets = List.of(
                new Sheet("计费产品清单", b.authCode() + " " + b.authName() + " · " + title + subtitle,
                        List.of("序号", "项目名称", "项目编码", "计费名称", "计费编码", product + "名称", product + "编码", "计费单价", "币种", "结算方式"),
                        List.of(List.of(1, b.projectName(), b.projectCode(), b.apiName(), b.apiCode(), b.apiName(),
                                b.apiCode(), price(total), "CNY", payment))),
                new Sheet("月度账单", span + "（北京时间，结束时刻不含）" + subtitle,
                        List.of("币种", "统计日期", "项目名称", "计费名称", "请求次数", "调用次数", "计费次数", "计费单价", "账单费用", "备注"), monthly),
                new Sheet("日账单明细", b.billNo() + subtitle,
                        List.of("统计日期", "项目名称", "计费名称", "请求次数", "调用次数", "计费次数", "计费价格", "账单费用", "币种", "查得次数"), daily),
                new Sheet("方案明细", b.billNo() + subtitle,
                        List.of("方案编码", "方案名称", "版本", "计费标准", "调用次数", "查得次数", "计费次数", "账单费用", "币种"), plans));
        return new BillingReportStatement("数据服务账单_" + b.billNo() + ".xlsx", preview, sheets);
    }

    /**
     * 比对账单明细和总计，防止发送金额不一致。供 {@code build} 使用。
     *
     * @param t 总计
     * @param bill 账单
     * @throws IllegalArgumentException 账单金额或次数与明细不符，请重新查询
     */
    private static void verify(Totals t, BillingReportQuery.Summary bill) {
        if (t.calls == 0 || t.calls != bill.calls() || t.hits != bill.hits() || t.paid != bill.paid()
                || t.amount.compareTo(bill.total()) != 0)
            throw new IllegalArgumentException("账单金额或次数与明细不符，请重新查询");
    }

    /**
     * 格式化账单中的金额。供 {@code line} 使用。
     *
     * @param n 数量
     * @return 金额
     */
    private static String money(BigDecimal n) {
        return n.setScale(Math.max(2, n.stripTrailingZeros().scale())).toPlainString();
    }
    /**
     * 格式化合同单价。供 {@code line} 使用。
     *
     * @param t 总计
     * @return 价格
     */
    private static String price(Totals t) {
        if (t.paid == 0) return "—";
        String low = t.lowest.stripTrailingZeros().toPlainString();
        return t.lowest.compareTo(t.highest) == 0 ? low : low + "–" + t.highest.stripTrailingZeros().toPlainString();
    }
    /**
     * 生成账单的单行明细。供 {@code build} 使用。
     *
     * @param kind 业务类别
     * @param month 业务归属月份
     * @param product 产品
     * @param t 总计
     * @return 数据行
     */
    private static Row line(String kind, String month, String product, Totals t) {
        return new Row(kind, month, product, t.requests, t.calls, t.paid, "product".equals(kind) ? price(t) : "—", money(t.amount));
    }

    /**
     * 生成纯文本邮件正文。
     *
     * @return 纯文本邮件正文
     */
    String plain() {
        var out = new StringBuilder("尊敬的").append(preview.recipient).append("：\n").append(preview.text)
                .append("\nCNY 账单\n").append(String.join("\t", COLUMNS));
        for (var row : preview.billing.rows) out.append('\n').append(String.join("\t", row.cells().stream().map(Object::toString).toList()));
        return out.append("\n请求次数按各产品的日汇总累加。\n").append(preview.billing.summary).toString();
    }

    /**
     * 生成带表格的邮件正文。
     *
     * @param theme 主题
     * @return 带表格的邮件正文
     */
    String html(MailTheme theme) {
        var out = new StringBuilder("<h3>CNY 账单</h3><div class='bill-scroll' style='overflow-x:auto'>")
                .append("<table cellspacing='0' cellpadding='5' style='min-width:100%;font-size:12px;white-space:nowrap;color:")
                .append(theme.text()).append("'><thead style='background:").append(theme.accent()).append(";color:")
                .append(theme.onAccent()).append("'><tr>");
        for (var label : COLUMNS) out.append("<th scope='col'>").append(label).append("</th>");
        out.append("</tr></thead><tbody>");
        for (var row : preview.billing.rows) {
            String background = switch (row.kind) {
                case "total" -> theme.total();
                case "month" -> theme.month();
                default -> theme.surface();
            };
            out.append("<tr style='background:").append(background).append("'>");
            for (Object cell : row.cells()) out.append("<td>").append(HtmlUtils.htmlEscape(cell.toString(), "UTF-8")).append("</td>");
            out.append("</tr>");
        }
        return out.append("</tbody></table></div><p>请求次数按各产品的日汇总累加。</p><p>")
                .append(HtmlUtils.htmlEscape(preview.billing.summary, "UTF-8")).append("</p>").toString();
    }

    /**
     * 将账单内容写入工作簿。
     *
     * @param brand 品牌
     * @return 工作簿的字节数组
     * @throws IllegalStateException 账单附件生成失败
     */
    byte[] workbook(StatementBrand brand) {
        try (var book = new XSSFWorkbook(); var bytes = new ByteArrayOutputStream()) {
            var header = book.createCellStyle();
            header.setFillForegroundColor(new XSSFColor(Color.decode(brand.theme().accent()), null));
            header.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            var font = book.createFont();
            font.setFontName(brand.font().family());
            font.setColor(new XSSFColor(Color.decode(brand.theme().onAccent()), null));
            font.setBold(true);
            header.setFont(font);
            var amount = book.createCellStyle();
            amount.setDataFormat(book.createDataFormat().getFormat("#,##0.00####"));
            var heading = book.createCellStyle();
            heading.setWrapText(true);
            for (var input : sheets) {
                var sheet = book.createSheet(input.name);
                sheet.setDisplayGridlines(false);
                sheet.createFreezePane(0, 2);
                var title = sheet.createRow(0);
                title.setHeightInPoints(input.title.contains("\n") ? 58 : 32);
                var cellTitle = title.createCell(0);
                cellTitle.setCellStyle(heading);
                cellTitle.setCellValue(input.title);
                sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, input.headers.size() - 1));
                var labels = sheet.createRow(1);
                for (int i = 0; i < input.headers.size(); i++) {
                    var cell = labels.createCell(i);
                    cell.setCellStyle(header);
                    cell.setCellValue(input.headers.get(i));
                    sheet.setColumnWidth(i, 16 * 256);
                }
                for (var values : input.rows) {
                    var row = sheet.createRow(sheet.getLastRowNum() + 1);
                    for (int i = 0; i < values.size(); i++) {
                        var cell = row.createCell(i);
                        var value = values.get(i);
                        // 超出 Excel 有效精度的金额必须保留原值。所有客户输入均显式写作文本。
                        if (value instanceof BigDecimal n && n.precision() > 15) cell.setCellValue(n.toPlainString());
                        else if (value instanceof Number n) {
                            cell.setCellValue(n.doubleValue());
                            if (value instanceof BigDecimal) cell.setCellStyle(amount);
                        } else cell.setCellValue(value.toString());
                        int width = value.toString().codePoints().map(c -> c > 127 ? 2 : 1).sum() + 4;
                        sheet.setColumnWidth(i, Math.max(sheet.getColumnWidth(i), Math.min(255, width) * 256));
                    }
                }
            }
            book.write(bytes);
            return bytes.toByteArray();
        } catch (IOException failure) {
            throw new IllegalStateException("账单附件生成失败", failure);
        }
    }
}
