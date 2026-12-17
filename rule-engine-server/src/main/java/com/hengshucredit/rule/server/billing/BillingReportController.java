package com.hengshucredit.rule.server.billing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.server.consolelogin.ConsoleMailService;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.system.SystemBrandAssetService;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/rule/billing/control")
public class BillingReportController {
    // 以同一行原子占用整次发送，避免同一请求改换收件角色后再次投递。
    private static final String GROUP = sha("billing-statement-group".getBytes(StandardCharsets.UTF_8));
    private final BillingReportQuery reports;
    private final ConsoleMailService mail;
    private final SystemBrandAssetService assets;
    private final ObjectMapper mapper;
    private final JdbcTemplate jdbc;

    public BillingReportController(BillingReportQuery reports, ConsoleMailService mail, SystemBrandAssetService assets,
                                   ObjectMapper mapper, JdbcTemplate jdbc) {
        this.reports = reports;
        this.mail = mail;
        this.assets = assets;
        this.mapper = mapper;
        this.jdbc = jdbc;
    }

    @GetMapping("/summary")
    @RequirePermission("billing:view")
    public ApiResponse<BillingReportQuery.Page> summary(@ModelAttribute BillingReportQuery.Filter filter,
                                                       @RequestParam(defaultValue = "1") int pageNum,
                                                       @RequestParam(defaultValue = "10") int pageSize) {
        return ApiResponse.ok(reports.page(filter, pageNum, pageSize));
    }

    public record Request(Long authId, Long projectId, String productType, Long apiId, String settlement,
                          Long planId, Long policyId, String standard, String status, String start, String until,
                          String freq, List<String> recipients, String subject, String requestId, String digest, List<String> cc) {
        BillingReportQuery.Filter filter() {
            return new BillingReportQuery.Filter(authId, projectId, productType, apiId, settlement,
                    planId, policyId, standard, status, start, until, freq, null);
        }
    }

    public record Preview(String name, BillingReportStatement.Preview preview, List<BillingReportStatement.Sheet> sheets,
                          List<String> recipients, String subject, String requestId, String digest, byte[] contentBase64,
                          boolean partial, List<String> cc) {}

    @PostMapping("/statement/preview")
    @RequirePermission("billing:send")
    public ApiResponse<Preview> preview(@RequestBody Request request) {
        var data = reports.statement(request.filter());
        var statement = BillingReportStatement.build(data);
        var recipients = addresses(data.recipients());
        var cc = addresses(data.cc());
        requireSeparate(recipients, cc);
        var id = UUID.randomUUID().toString();
        var brand = assets.statementBrand();
        return ApiResponse.ok(new Preview(statement.name(), statement.preview(), statement.sheets(),
                List.copyOf(recipients.values()), statement.preview().title(), id,
                BillingReportPeriod.TIME.format(data.observedAt()) + "/" + digest(id, data.observedAt(), statement, recipients, cc),
                statement.workbook(brand), data.partial(), List.copyOf(cc.values())));
    }

    @PostMapping("/statement/send")
    @RequirePermission("billing:send")
    public ApiResponse<Map<String, Integer>> send(@RequestBody Request request) {
        var data = reports.statement(request.filter());
        if (data.partial()) throw new IllegalArgumentException("当前筛选只覆盖部分订单或账期，请选择完整账单后再发送");
        // 保留预览时点，避免发送时重新取时导致正文变动。费用、次数或收件范围变化仍须重新预览。
        if (request.digest == null || request.digest.length() != 84 || request.digest.charAt(19) != '/')
            throw new IllegalArgumentException("请重新预览确认账单");
        LocalDateTime observedAt;
        try {
            observedAt = LocalDateTime.parse(request.digest.substring(0, 19), BillingReportPeriod.TIME);
        } catch (DateTimeParseException invalid) {
            throw new IllegalArgumentException("账单统计时点无效，请重新预览");
        }
        if (observedAt.isAfter(data.observedAt())) throw new IllegalArgumentException("账单统计时点无效，请重新预览");
        var statement = BillingReportStatement.build(data, observedAt);
        String digest = request.digest.substring(20);
        var defaultTo = addresses(data.recipients());
        var defaultCc = addresses(data.cc());
        requireSeparate(defaultTo, defaultCc);
        var approved = new LinkedHashMap<>(defaultTo);
        approved.putAll(defaultCc);
        var recipients = addresses(request.recipients());
        var cc = addresses(request.cc());
        requireSeparate(recipients, cc);
        if (recipients.isEmpty()) throw new IllegalArgumentException("请至少选择一名账单收件人");
        if (!approved.keySet().containsAll(recipients.keySet()) || !approved.keySet().containsAll(cc.keySet()))
            throw new IllegalArgumentException("收件和抄送邮箱均须来自该客户已审批的邮箱名单");
        if (request.requestId == null || !request.requestId.matches("[a-f0-9-]{36}")
                || !digest(request.requestId, observedAt, statement, defaultTo, defaultCc).equals(digest))
            throw new IllegalArgumentException("账单或收件配置有变化，请重新预览后确认");
        var preview = statement.preview();
        String subject = request.subject == null || request.subject.isBlank() ? preview.title() : request.subject;
        if (subject.length() > 160 || subject.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("账单主题不能超过 160 字或包含控制字符");
        var brand = assets.statementBrand();
        byte[] file = statement.workbook(brand);
        String deliveryDigest = hash(List.of(digest, subject, recipients.keySet().stream().sorted().toList(),
                cc.keySet().stream().sorted().toList()));
        var result = Map.of("sent", recipients.size() + cc.size(), "cc", cc.size());
        String billNo = data.summary().billNo();
        if (!claim(request.requestId, GROUP, billNo, deliveryDigest)) return ApiResponse.ok(result);
        // 不在数据库事务内发邮件。无抄送的普通账单继续逐地址投递，避免披露其他客户邮箱。
        int sent = 0;
        try {
            if (!cc.isEmpty()) {
                mail.sendStatement(brand, recipients.keySet().stream().map(approved::get).toList(),
                        cc.keySet().stream().map(approved::get).toList(), subject, preview.recipient(), preview.text(),
                        statement.plain(), statement.html(brand.theme()), statement.name(), file);
            } else {
                for (String key : recipients.keySet()) {
                    String recipientHash = sha(key.getBytes(StandardCharsets.UTF_8));
                    if (claim(request.requestId, recipientHash, billNo, deliveryDigest)) {
                        try {
                            mail.sendStatement(brand, approved.get(key), subject, preview.recipient(), preview.text(),
                                    statement.plain(), statement.html(brand.theme()), statement.name(), file);
                        } catch (RuntimeException failure) {
                            update(request.requestId, recipientHash, "FAILED");
                            throw failure;
                        }
                        update(request.requestId, recipientHash, "SENT");
                    }
                    sent++;
                }
            }
        } catch (RuntimeException failure) {
            update(request.requestId, GROUP, "FAILED");
            throw new IllegalStateException(cc.isEmpty()
                    ? "已发送 " + sent + " 个地址，其余未确认，请核实后仅重发未送达地址"
                    : "收件及抄送投递结果未确认，请先核实后再重发", failure);
        }
        update(request.requestId, GROUP, "SENT");
        return ApiResponse.ok(result);
    }

    private boolean claim(String requestId, String recipientHash, String billNo, String digest) {
        try {
            jdbc.update("""
                    INSERT INTO rule_billing_delivery(request_id,recipient_hash,bill_no,digest,status)
                    VALUES (?,?,?,?,'SENDING')
                    """, requestId, recipientHash, billNo, digest);
            return true;
        } catch (DuplicateKeyException duplicate) {
            var row = jdbc.queryForMap("""
                    SELECT status,digest FROM rule_billing_delivery WHERE request_id=? AND recipient_hash=?
                    """, requestId, recipientHash);
            if (!digest.equals(row.get("digest"))) throw new IllegalArgumentException("邮件主题或收件、抄送名单已变更，请重新预览");
            if (!"SENT".equals(row.get("status"))) throw new IllegalStateException("已有发送记录，请先核实投递结果再重新预览");
            return false;
        }
    }

    private static void requireSeparate(Map<String, String> recipients, Map<String, String> cc) {
        if (!Collections.disjoint(recipients.keySet(), cc.keySet()))
            throw new IllegalArgumentException("同一邮箱不能同时作为收件人和抄送人");
    }

    private void update(String requestId, String recipientHash, String status) {
        jdbc.update("UPDATE rule_billing_delivery SET status=? WHERE request_id=? AND recipient_hash=?",
                status, requestId, recipientHash);
    }

    static Map<String, String> addresses(List<String> values) {
        Map<String, String> result = new LinkedHashMap<>();
        if (values == null) return result;
        for (String value : values) {
            try {
                if (value == null || value.isBlank() || value.chars().anyMatch(Character::isISOControl))
                    throw new AddressException();
                var address = new InternetAddress(value.strip(), true).getAddress();
                if (!ConsoleMailService.validBillRecipient(address)) throw new AddressException();
                result.putIfAbsent(address.toLowerCase(Locale.ROOT), address);
            } catch (AddressException invalid) {
                throw new IllegalArgumentException("请检查账单收件邮箱格式");
            }
        }
        return result;
    }

    private String digest(String id, LocalDateTime observedAt, BillingReportStatement data,
                          Map<String, String> recipients, Map<String, String> cc) {
        return hash(List.of(id, BillingReportPeriod.TIME.format(observedAt), data, recipients, cc));
    }

    private String hash(List<?> values) {
        try {
            return sha(mapper.writeValueAsBytes(values));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("账单预览摘要生成失败", error);
        }
    }

    private static String sha(byte[] input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
