package com.hengshucredit.rule.server.billing;

import com.hengshucredit.rule.server.consolelogin.ConsoleMailService;
import com.hengshucredit.rule.server.consolelogin.RuleEngineConsoleLoginProperties;
import com.hengshucredit.rule.server.system.EngineMailFont;
import com.hengshucredit.rule.server.system.MailTheme;
import com.hengshucredit.rule.server.system.SystemBrandAssetService.StatementBrand;
import jakarta.mail.Message;
import jakarta.mail.internet.MimeMessage;
import org.junit.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public class BillingReportTest {
    @Test public void sendsOneMimeMessageToMultipleRecipientsAndCopiesWithSeparateHeaders() throws Exception {
        var captured = new ArrayList<MimeMessage>();
        var transport = new JavaMailSenderImpl() {
            @Override protected void doSend(MimeMessage[] messages, Object[] originals) {
                captured.addAll(List.of(messages));
            }
        };
        var properties = new RuleEngineConsoleLoginProperties();
        properties.getMail().setFrom("sender@example.test");
        var mail = new ConsoleMailService();
        ReflectionTestUtils.setField(mail, "mailSender", transport);
        ReflectionTestUtils.setField(mail, "properties", properties);
        var brand = new StatementBrand("天枢", "通知", new byte[]{1}, EngineMailFont.engineDefault(), MailTheme.DEFAULT);
        var to = List.of("one@example.test", "two@example.test");
        var cc = List.of("three@example.test", "four@example.test");
        mail.sendStatement(brand, to, cc, "账单", "团队", "本期账单", "费用", "<table></table>", "账单.xlsx", new byte[]{2});
        assertEquals(1, captured.size());
        var message = captured.get(0);
        assertEquals(to, Arrays.stream(message.getRecipients(Message.RecipientType.TO)).map(Object::toString).toList());
        assertEquals(cc, Arrays.stream(message.getRecipients(Message.RecipientType.CC)).map(Object::toString).toList());
        assertNull(message.getRecipients(Message.RecipientType.BCC));
        assertThrows(IllegalArgumentException.class, () -> mail.sendStatement(brand, to, List.of("ONE@example.test"),
                "账单", "团队", "本期账单", "费用", "<table></table>", "账单.xlsx", new byte[]{2}));
        assertThrows(IllegalArgumentException.class, () -> mail.sendStatement(brand, to, List.of(),
                "账单", "团队", "本期账单", "费用", "<table></table>", "账单.xlsx", new byte[]{2}));
        mail.sendStatement(brand, to.get(0), "单独发送", "团队", "本期账单", "费用", "<table></table>", "账单.xlsx", new byte[]{2});
        assertEquals(2, captured.size());
        assertNull(captured.get(1).getRecipients(Message.RecipientType.CC));
        assertEquals(1, captured.get(1).getAllRecipients().length);
    }

    @Test public void disabledWorkerDoesNotCreateAnyDatabasePool() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.setEnvironment(new MockEnvironment().withProperty("rule-engine.billing.report.enabled", "false"));
            context.register(BillingReportWorker.class);
            context.refresh();
            assertTrue(context.getBeansOfType(BillingReportWorker.class).isEmpty());
        }
    }

    @Test public void bindsReportLimitsAndCapsRetryDelayWithoutOverflow() {
        var env = new MockEnvironment().withProperty("rule-engine.billing.report.batch-size", "250")
                .withProperty("rule-engine.billing.report.poll-ms", "1000")
                .withProperty("rule-engine.billing.report.max-retry-ms", "20000");
        var options = Binder.get(env).bind("rule-engine.billing.report", BillingReportProperties.class).get();
        assertEquals(250, options.batchSize());
        assertEquals(10, options.maxBatches());
        assertEquals(10, options.timeoutSeconds());
        assertEquals(80, options.pauseActivePercent());
        assertEquals(5000, options.backlogWarning());
        assertEquals(2000, options.retryDelay(1));
        assertEquals(4000, options.retryDelay(2));
        assertEquals(20000, options.retryDelay(Integer.MAX_VALUE));
        assertThrows(IllegalArgumentException.class, () -> new BillingReportProperties(0, 10, 1, 1, 80, 10, 5000));
        assertThrows(IllegalArgumentException.class, () -> new BillingReportProperties(500, 1001, 1, 1, 80, 10, 5000));
        assertThrows(IllegalArgumentException.class, () -> new BillingReportProperties(500, 10, 21, 1, 80, 10, 5000));
        assertThrows(IllegalArgumentException.class, () -> new BillingReportProperties(500, 10, 1, 0, 80, 10, 5000));
        assertThrows(IllegalArgumentException.class, () -> new BillingReportProperties(500, 10, 1, 1, 101, 10, 5000));
        assertThrows(IllegalArgumentException.class, () -> new BillingReportProperties(500, 10, 1, 1, 80, 0, 5000));
        assertThrows(IllegalArgumentException.class, () -> new BillingReportProperties(500, 10, 1, 1, 80, 10, 499));
    }

    @Test public void matchesShanghaiCalendarAnchorsIncludingCustomWeekEndsAndAliases() {
        var time = LocalDateTime.of(2026, 12, 16, 16, 0);
        assertEquals("2026-12-16T12:00", BillingReportPeriod.parse("6h").start(time).toString());
        assertEquals("2026-12-15T00:00", BillingReportPeriod.parse("2D").start(time).toString());
        assertEquals("2026-12-07T00:00", BillingReportPeriod.parse("2W-SUN").start(time).toString());
        assertEquals("2026-12-12T00:00", BillingReportPeriod.parse("2w-fri").start(time).toString());
        for (String code : List.of("3MS", "3ME", "Q", "QS", "QE")) {
            var bill = BillingReportPeriod.parse(code).bill(time, 5, 10, "EXPERIMENT", 9, "postpaid");
            assertEquals("2026-10-01 00:00:00", bill.start());
            assertEquals("2027-01-01 00:00:00", bill.until());
            assertEquals(bill, BillingReportPeriod.fromBillNo(bill.number()));
        }
        assertEquals("1970-01-01T00:00", BillingReportPeriod.parse("999Y").start(time).toString());
        assertEquals("1969-11-01T00:00", BillingReportPeriod.parse("2MS")
                .start(LocalDateTime.of(1969, 12, 31, 23, 0)).toString());
        for (String code : List.of("0W", "1000D", "D-SUN", "W-XYZ", "2m-Thu", "1.2Y", ""))
            assertThrows(IllegalArgumentException.class, () -> BillingReportPeriod.parse(code));
    }

    @Test public void billNumbersBindProjectAccountProductTypeAndSettlementAndRejectForgedPeriods() {
        var time = LocalDateTime.of(2026, 12, 16, 16, 0);
        var b = BillingReportPeriod.parse("2W").bill(time, 1234, 0, "RULE", 12, "prepaid");
        assertEquals("BD-2W-SUN-2026120700-1234-0-RULE-12-P", b.number());
        assertEquals(b, BillingReportPeriod.fromBillNo(b.number()));
        assertNotEquals(b.number(), BillingReportPeriod.parse("2W").bill(time, 1234, 0, "EXPERIMENT", 12, "prepaid").number());
        assertThrows(IllegalArgumentException.class, () -> BillingReportPeriod.fromBillNo(b.number().replace("0700", "0800")));
        assertThrows(IllegalArgumentException.class, () -> BillingReportPeriod.fromBillNo(b.number().replace("0700", "3200")));
        assertThrows(IllegalArgumentException.class, () -> BillingReportPeriod.fromBillNo("BD-2W-SUN-2026120700-1-2-RULE-12-X"));
    }

    @Test public void recipientsDeduplicateAddressAndForbidMultipleAddressesAndHeaderInjection() {
        var addresses = BillingReportController.addresses(List.of("财务 <a@example.com>", "A@example.com", "b@example.com"));
        assertEquals(List.of("a@example.com", "b@example.com"), List.copyOf(addresses.values()));
        for (String value : List.of("bad", "", "a@example.test,b@example.test", "a@example.test\r\nBcc:x@example.test"))
            assertThrows(IllegalArgumentException.class, () -> BillingReportController.addresses(List.of(value)));
    }
}
