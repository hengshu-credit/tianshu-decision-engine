package com.hengshucredit.rule.server.billing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.server.billing.BillingReportController.Request;
import com.hengshucredit.rule.server.consolelogin.ConsoleMailService;
import com.hengshucredit.rule.server.system.EngineMailFont;
import com.hengshucredit.rule.server.system.MailTheme;
import com.hengshucredit.rule.server.system.SystemBrandAssetService;
import com.hengshucredit.rule.server.system.SystemBrandAssetService.StatementBrand;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.Assume;
import org.junit.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.Assert.*;

/** 仅连接本机；使用随机创建的独立测试库，并在用例结束时清理。 */
public class BillingReportIntegrationTest {
    @Test(timeout = 60000)
    public void rollsUpLateOrdersAndDeliversOnlyReconciledApprovedStatements() throws Exception {
        Assume.assumeTrue(Boolean.getBoolean("billingReport.integration"));
        int port = Integer.parseInt(System.getenv("MYSQL_PORT"));
        String url = "jdbc:mysql://127.0.0.1:" + port + "/";
        String args = "?serverTimezone=Asia/Shanghai&connectTimeout=5000&socketTimeout=15000&allowPublicKeyRetrieval=true";
        String db = "billing_report_test_" + UUID.randomUUID().toString().replace("-", "");
        String username = System.getenv("MYSQL_USERNAME"), password = System.getenv("MYSQL_PASSWORD");
        var admin = new JdbcTemplate(new DriverManagerDataSource(url + args, username, password));
        var main = new HikariConfig();
        main.setJdbcUrl(url + db + args);
        main.setUsername(username);
        main.setPassword(password);
        main.setMaximumPoolSize(2);
        var settings = new BillingReportProperties(2000, 3, 1, 2, 50, 2, 30000);
        var metrics = new SimpleMeterRegistry();
        admin.execute("CREATE DATABASE " + db + " CHARACTER SET utf8mb4");
        try (var primary = new HikariDataSource(main);
             var worker = new BillingReportWorker(primary, settings, metrics)) {
            var source = new DriverManagerDataSource(url + db + args, username, password);
            var jdbc = new JdbcTemplate(source);
            assertEquals(db, jdbc.queryForObject("SELECT DATABASE()", String.class));
            setup(jdbc);
            var named = new NamedParameterJdbcTemplate(jdbc) {
                int subjectQueries;
                final Set<String> observedIndexes = new java.util.HashSet<>();

                @Override public void query(String sql, Map<String, ?> args, org.springframework.jdbc.core.RowCallbackHandler callback) {
                    if (sql.contains("COUNT(DISTINCT k.key_hash) AS people")) subjectQueries++;
                    super.query(sql, args, callback);
                }

                @Override public <T> List<T> queryForList(String sql, Map<String, ?> args, Class<T> type) {
                    if (sql.startsWith("SELECT 1 FROM rule_billing_order")) {
                        var index = args.containsKey("auth_id") ? "idx_order_report_auth" : "idx_order_report_project";
                        if (observedIndexes.add(index)) {
                            var plan = super.queryForList("EXPLAIN " + sql, args).get(0);
                            assertEquals(index, plan.get("key"));
                            assertTrue(plan.toString(), Set.of("ref", "range").contains(plan.get("type")));
                            // 键分布极不均匀时优化器按平均基数估算，核对每个执行节点的实际读取数。
                            String executed = super.queryForObject("EXPLAIN ANALYZE " + sql, args, String.class);
                            var actual = java.util.regex.Pattern.compile("actual time=[^\\n]*?rows=(\\d+)").matcher(executed);
                            assertTrue(executed, actual.find());
                            do {
                                assertTrue(executed, Integer.parseInt(actual.group(1)) < 20);
                            } while (actual.find());
                        }
                    }
                    return super.queryForList(sql, args, type);
                }
            };
            var permit = new java.util.concurrent.atomic.AtomicBoolean(true);
            var query = new BillingReportQuery(named, new BillingAccess(jdbc, null) {
                @Override public void requireRead(long id) { assertEquals(3, id); }
                @Override public void requireSend(long id) { assertEquals(3, id); }
                @Override public void requireRecipients(long id) {
                    assertEquals(7, id);
                    if (!permit.get()) throw new SecurityException("未获收件配置查看权限");
                }
                @Override public boolean allowed(long id, long project) { return id == 7 && project == 3; }
                @Override public Set<Long> readableProjects() { return Set.of(3L); }
            });
            var filter = request(null, null, null).filter();
            order(jdbc, 3, "first", "2026-11-01 03:20:00", "0.350001", "a", "CHARGED", 1);
            order(jdbc, 3, "free", "2026-11-01 04:35:00", "0.00", "b", "FREE", 2);
            order(jdbc, 3, "next", "2026-11-02 03:10:00", "0.1", "a", "CHARGED", 2);
            order(jdbc, 3, "late", "2026-11-01 03:41:00", "0.00", "a", "PENDING", 1);
            order(jdbc, 4, "hidden", "2026-11-01 03:00:00", "999", "c", "CHARGED", 1);
            // 让已处理历史显著大于待处理队列，防止优化器为只有几行的小表选择整索引扫描。
            jdbc.update("""
                    INSERT INTO rule_billing_order(trace_id,request_no,auth_id,project_id,product_type,product_id,channel,
                      plan_id,plan_version,policy_id,status,settlement,occur_time,reason,price_json,report_pending)
                    WITH RECURSIVE history(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM history WHERE n<1000)
                    SELECT CONCAT('old-',n),'old',7,3,'RULE',5,'SYNC',8,1,9,'FREE','prepaid',
                      '2025-01-01 00:00:00','history','{}',0 FROM history
                    """);
            // 另一账户在同一账期有大量待处理订单，探测客户账期不能扫描其他账户积压。
            jdbc.update("""
                    INSERT INTO rule_billing_order(trace_id,request_no,auth_id,project_id,product_type,product_id,channel,
                      plan_id,plan_version,policy_id,status,settlement,occur_time,reason,price_json)
                    WITH RECURSIVE backlog(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM backlog WHERE n<1000)
                    SELECT CONCAT('pending-',n),'waiting',8,4,'RULE',5,'SYNC',8,1,9,'PENDING','prepaid',
                      '2026-11-01 03:00:00','pending','{}' FROM backlog
                    """);
            jdbc.execute("ANALYZE TABLE rule_billing_order");
            for (String status : BillingReportWorker.SETTLED) {
                assertIndexed(named, BillingReportWorker.CLAIM, Map.of("batch", 500, "status", status));
            }
            assertIndexed(named, BillingReportWorker.BACKLOG, Map.of("cap", 5000, "settled", BillingReportWorker.SETTLED));
            assertTrue(query.page(filter, 1, 10).pending());
            try (var connection = primary.getConnection()) {
                assertTrue(connection.isValid(1));
                worker.poll(System.currentTimeMillis());
                assertEquals(1, metrics.get("rule.engine.billing.report.pauses").counter().count(), 0);
                assertEquals(1, metrics.get("rule.engine.billing.report.primary.busy").gauge().value(), 0);
                assertEquals(Long.valueOf(0), jdbc.queryForObject("SELECT COUNT(*) FROM rule_billing_hour", Long.class));
            }
            jdbc.execute("""
                    CREATE TRIGGER fail_checkpoint BEFORE UPDATE ON rule_billing_order
                    FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='checkpoint failure'
                    """);
            assertThrows(org.springframework.dao.DataAccessException.class, worker::consume);
            long now = System.currentTimeMillis();
            worker.poll(now);
            assertEquals(1, metrics.get("rule.engine.billing.report.failures").counter().count(), 0);
            assertEquals(1, metrics.get("rule.engine.billing.report.failure.streak").gauge().value(), 0);
            assertEquals(2, metrics.get("rule.engine.billing.report.backlog.capped").gauge().value(), 0);
            assertEquals(0, metrics.get("rule.engine.billing.report.primary.busy").gauge().value(), 0);
            assertEquals(Long.valueOf(0), jdbc.queryForObject("SELECT COUNT(*) FROM rule_billing_hour", Long.class));
            assertEquals(Long.valueOf(0), jdbc.queryForObject("SELECT COUNT(*) FROM rule_billing_hour_key", Long.class));
            jdbc.execute("DROP TRIGGER fail_checkpoint");
            worker.poll(now + 1000);
            assertEquals(0, metrics.get("rule.engine.billing.report.processed").counter().count(), 0);
            // 模拟另一副本已领取最早的一单，跳过行锁后再次消费，不得丢弃低序号。
            try (var other = source.getConnection()) {
                other.setAutoCommit(false);
                try (var lock = other.prepareStatement("SELECT id FROM rule_billing_order WHERE trace_id='first' FOR UPDATE");
                     var locked = lock.executeQuery()) {
                    assertTrue(locked.next());
                    assertEquals(3, worker.consume());
                } finally {
                    other.rollback();
                }
            }
            worker.poll(System.currentTimeMillis() + 60000);
            assertEquals(1, metrics.get("rule.engine.billing.report.processed").counter().count(), 0);
            assertEquals(0, metrics.get("rule.engine.billing.report.backlog.capped").gauge().value(), 0);
            assertEquals(0, metrics.get("rule.engine.billing.report.failure.streak").gauge().value(), 0);
            assertTrue(metrics.get("rule.engine.billing.report.last.success.seconds").gauge().value() > 0);
            assertEquals(0, worker.consume());
            assertThrows(IllegalArgumentException.class, () -> query.statement(filter));
            jdbc.update("UPDATE rule_billing_order SET status='CHARGED', amount=0.2 WHERE trace_id='late'");
            assertEquals(1, worker.consume());
            assertEquals(0, worker.consume());
            assertEquals(4, query.page(new BillingReportQuery.Filter(null,null,null,null,null,null,null,
                    null,null,null,null,"MS",null), 1, 1).calls());
            assertEquals(Set.of("idx_order_report_auth", "idx_order_report_project"), named.observedIndexes);
            var page = query.page(filter, 1, 10);
            assertFalse(page.pending());
            assertEquals(1, page.total());
            assertEquals(new BigDecimal("0.650001"), page.amount());
            assertEquals(4, page.calls());
            assertEquals(3, page.paid());
            assertEquals(2, page.records().get(0).lines().size());
            assertEquals(Long.valueOf(2), page.records().get(0).people());
            assertEquals("2 人", page.records().get(0).peopleLabel());
            List<String> sent = new ArrayList<>();
            List<List<String>> copied = new ArrayList<>();
            var mail = new ConsoleMailService() {
                @Override public void sendStatement(StatementBrand brand, List<String> to, List<String> cc,
                        String title, String recipient, String intro, String plain, String html, String name, byte[] attachment) {
                    assertEquals(List.of("a@example.test", "c@example.test"), to);
                    assertTrue(attachment.length > 2000);
                    copied.add(cc);
                }
                @Override public void sendStatement(StatementBrand brand, String email, String title, String recipient,
                        String intro, String plain, String html, String name, byte[] attachment) {
                    assertTrue(html.contains("规则&lt;A&gt;"));
                    if (intro.startsWith("您好！") && intro.contains("1970-01-01")) {
                        assertTrue(plain.contains("10.650001"));
                        assertTrue(intro.contains("并非最终费用"));
                    } else assertTrue(plain.contains("0.650001"));
                    assertTrue(attachment.length > 2000);
                    sent.add(email);
                }
            };
            var brand = new SystemBrandAssetService(null, null) {
                @Override public StatementBrand statementBrand() {
                    return new StatementBrand("天枢", "测试", new byte[]{1}, EngineMailFont.engineDefault(), MailTheme.DEFAULT);
                }
            };
            var controller = new BillingReportController(query, mail, brand, new ObjectMapper(), jdbc);
            var preview = controller.preview(request(null, null, null)).getData();
            assertTrue(preview.cc().isEmpty());
            assertFalse(preview.partial());
            var selected = new Request(7L, 3L, "RULE", 5L, "prepaid", 8L, 9L, "query", null,
                    "2026-11-01 00:00:00", "2026-12-01 00:00:00", "MS", null, null, null, null, null);
            assertFalse("筛选覆盖全部订单时允许发送", query.statement(selected.filter()).partial());
            for (var part : List.of(
                    new Request(7L, 3L, "RULE", 5L, "prepaid", null, null, null, "CHARGED",
                            "2026-11-01 00:00:00", "2026-12-01 00:00:00", "MS", null, null, null, null, null),
                    new Request(7L, 3L, "RULE", 5L, "prepaid", null, null, null, null,
                            "2026-11-02 00:00:00", "2026-12-01 00:00:00", "MS", null, null, null, null, null))) {
                var partial = controller.preview(part).getData();
                assertTrue(partial.partial());
                var partialSend = new Request(7L, 3L, "RULE", 5L, "prepaid", null, null, null, part.status(),
                        part.start(), part.until(), "MS", partial.recipients(), null, partial.requestId(), partial.digest(), null);
                assertThrows(IllegalArgumentException.class, () -> controller.send(partialSend));
                assertTrue(sent.isEmpty());
            }
            assertEquals(2, preview.preview().billing().rows().get(0).requests());
            assertEquals("0.1–0.350001", preview.preview().billing().rows().get(2).price());
            try (var book = new XSSFWorkbook(new ByteArrayInputStream(preview.contentBase64()))) {
                assertEquals(4, book.getNumberOfSheets());
                assertEquals(0.650001, book.getSheet("月度账单").getRow(2).getCell(8).getNumericCellValue(), 0.00000001);
                assertEquals(3, book.getSheet("日账单明细").getLastRowNum());
                assertEquals(3, book.getSheet("方案明细").getLastRowNum());
            }
            assertThrows(IllegalArgumentException.class, () -> controller.send(request(preview.requestId(), preview.digest(),
                    List.of("a@example.test", "other@example.test"))));
            assertTrue(sent.isEmpty());
            var approved = request(preview.requestId(), preview.digest(), preview.recipients());
            permit.set(false);
            assertThrows(SecurityException.class, () -> controller.preview(approved));
            assertThrows(SecurityException.class, () -> controller.send(approved));
            assertTrue(sent.isEmpty());
            permit.set(true);
            controller.send(approved);
            controller.send(approved);
            assertEquals(List.of("a@example.test", "b@example.test"), sent);
            order(jdbc, 3, "change", "2026-11-01 04:00:00", "10", "c", "CHARGED", 1);
            assertEquals(1, worker.consume());
            assertThrows(IllegalArgumentException.class, () -> controller.send(approved));
            assertEquals(2, sent.size());
            var open = new Request(7L, 3L, "RULE", 5L, "prepaid", null, null, null, null,
                    "1970-01-01 00:00:00", "2969-01-01 00:00:00", "999YS", null, null, null, null, null);
            var draft = controller.preview(open).getData();
            assertFalse(draft.partial());
            String cutoff = "截至 " + draft.digest().substring(0, 19);
            assertTrue(draft.preview().text().contains(cutoff));
            assertTrue(draft.preview().text().contains("并非最终费用"));
            try (var book = new XSSFWorkbook(new ByteArrayInputStream(draft.contentBase64()))) {
                for (var sheet : book) {
                    var title = sheet.getRow(0).getCell(0).getStringCellValue();
                    assertTrue(title.contains(cutoff));
                    assertTrue(title.contains("并非最终费用"));
                }
            }
            controller.send(new Request(7L, 3L, "RULE", 5L, "prepaid", null, null, null, null,
                    open.start(), open.until(), "999YS", List.of("a@example.test"), null, draft.requestId(), draft.digest(), List.of()));
            assertEquals(3, sent.size());
            for (int i = 0; i < 4; i++)
                order(jdbc, 3, "burst-" + i, "2026-11-03 04:20:00", "1", "c", "CHARGED", 1);
            worker.poll(System.currentTimeMillis());
            assertEquals(1, metrics.get("rule.engine.billing.report.backlog.capped").gauge().value(), 0);
            assertEquals(4, metrics.get("rule.engine.billing.report.processed").counter().count(), 0);
            assertTrue(query.page(filter, 1, 10).pending());
            worker.poll(System.currentTimeMillis());
            assertFalse(query.page(filter, 1, 10).pending());
            assertEquals(5, metrics.get("rule.engine.billing.report.processed").counter().count(), 0);
            // 与其他副本竞争同一小时汇总行时，必须按配置超时回滚，释放锁后再接续。
            order(jdbc, 3, "lock-timeout", "2026-11-03 04:20:00", "1", "c", "CHARGED", 1);
            try (var other = source.getConnection()) {
                other.setAutoCommit(false);
                try (var lock = other.prepareStatement("SELECT id FROM rule_billing_hour WHERE hour_start='2026-11-03 04:00:00' FOR UPDATE");
                     var locked = lock.executeQuery()) {
                    assertTrue(locked.next());
                    long start = System.nanoTime();
                    assertThrows(org.springframework.dao.DataAccessException.class, worker::consume);
                    long duration = (System.nanoTime() - start) / 1_000_000;
                    assertTrue("小时行锁应在 2 秒左右超时，实测 " + duration + " 毫秒", duration >= 1000 && duration < 8000);
                } finally {
                    other.rollback();
                }
            }
            assertTrue(query.page(filter, 1, 10).pending());
            assertEquals(1, worker.consume());
            assertEquals(0, worker.consume());
            assertEquals(new BigDecimal("15.650001"), query.page(filter, 1, 10).amount());
            order(jdbc, 3, "unknown", "2026-11-03 04:30:00", "1", null, "CHARGED", 1);
            order(jdbc, 3, "no-id", "2026-10-01 00:00:00", "1", null, "CHARGED", 1);
            order(jdbc, 3, "new-key", "2026-12-01 00:00:00", "1", "new-hash", "CHARGED", 1);
            assertEquals(3, worker.consume());
            int before = named.subjectQueries;
            var byMonth = query.page(new BillingReportQuery.Filter(7L,3L,"RULE",5L,"prepaid",null,null,
                    null,null,null,null,"MS",null), 1, 10);
            assertEquals("整页人数仅做一次分组查询", before + 1, named.subjectQueries);
            assertEquals(3, byMonth.records().size());
            assertEquals("1 人", byMonth.records().get(0).peopleLabel());
            assertEquals("仅已识别 3 人", byMonth.records().get(1).peopleLabel());
            assertNull(byMonth.records().get(2).people());
            assertEquals("未统计", byMonth.records().get(2).peopleLabel());
            var noId = new Request(7L, 3L, "RULE", 5L, "prepaid", null, null, null, null,
                    "2026-10-01 00:00:00", "2026-11-01 00:00:00", "MS", null, null, null, null, null);
            assertTrue(controller.preview(noId).getData().preview().billing().summary().contains("查询人数未统计"));
            assertTrue(controller.preview(approved).getData().preview().billing().summary().contains("仅已识别 3 人"));
            var crossKey = controller.preview(open).getData();
            assertTrue(crossKey.preview().billing().summary().contains("跨密钥无法准确去重"));
            assertNull(query.page(open.filter(), 1, 10).records().get(0).people());
            var beforeCc = controller.preview(request(null, null, null)).getData();
            jdbc.update("""
                    UPDATE rule_billing_policy SET config_json=JSON_SET(config_json,'$.cc',JSON_ARRAY(
                      '抄送 <c@example.test>', 'C@example.test', 'd@example.test')) WHERE auth_id=7
                    """);
            // 仅修改抄送名单也必须使原预览摘要失效。
            assertThrows(IllegalArgumentException.class, () -> controller.send(request(beforeCc.requestId(), beforeCc.digest(),
                    beforeCc.recipients())));
            var withCc = controller.preview(request(null, null, null)).getData();
            assertEquals(List.of("a@example.test", "b@example.test"), withCc.recipients());
            assertEquals(List.of("c@example.test", "d@example.test"), withCc.cc());
            var to = List.of("a@example.test", "C@example.test");
            var cc = List.of("b@example.test", "d@example.test", "B@example.test");
            assertThrows(IllegalArgumentException.class, () -> controller.send(group(withCc, List.of(), cc)));
            assertThrows(IllegalArgumentException.class, () -> controller.send(group(withCc, to, List.of("A@example.test"))));
            assertThrows(IllegalArgumentException.class, () -> controller.send(group(withCc, to, List.of("other@example.test"))));
            assertTrue(copied.isEmpty());
            var receipt = controller.send(group(withCc, to, cc)).getData();
            assertEquals(Map.of("sent", 4, "cc", 2), receipt);
            assertEquals(receipt, controller.send(group(withCc, to, cc)).getData());
            assertThrows(IllegalArgumentException.class, () -> controller.send(group(withCc, cc, to)));
            assertThrows(IllegalArgumentException.class, () -> controller.send(group(withCc, to, List.of())));
            assertEquals(List.of(List.of("b@example.test", "d@example.test")), copied);
            assertEquals(3, sent.size());
        } finally {
            metrics.close();
            admin.execute("DROP DATABASE " + db);
        }
    }

    private void assertIndexed(NamedParameterJdbcTemplate jdbc, String sql, Map<String, ?> params) {
        var plan = jdbc.queryForList("EXPLAIN " + sql, params);
        var order = plan.stream().filter(row -> "rule_billing_order".equals(row.get("table"))).findFirst().orElseThrow();
        assertEquals("idx_order_report", order.get("key"));
        assertTrue(order.toString(), Set.of("ref", "range").contains(order.get("type")));
        assertFalse(String.valueOf(order.get("Extra")).contains("filesort"));
    }

    private Request request(String id, String digest, List<String> recipients) {
        return new Request(7L, 3L, "RULE", 5L, "prepaid", null, null, null, null,
                "2026-11-01 00:00:00", "2026-12-01 00:00:00", "MS", recipients, null, id, digest, null);
    }

    private Request group(BillingReportController.Preview preview, List<String> to, List<String> cc) {
        return new Request(7L, 3L, "RULE", 5L, "prepaid", null, null, null, null,
                "2026-11-01 00:00:00", "2026-12-01 00:00:00", "MS", to, null, preview.requestId(), preview.digest(), cc);
    }

    private void order(JdbcTemplate jdbc, int project, String trace, String time, String amount,
                       String subject, String status, int version) {
        jdbc.update("""
                INSERT INTO rule_billing_order(trace_id,request_no,auth_id,project_id,product_type,product_id,channel,
                  plan_id,plan_version,policy_id,status,settlement,amount,subject_hash,hit,occur_time,reason,price_json)
                VALUES (?,'same-request',7,?,'RULE',5,'SYNC',8,?,9,?,'prepaid',?,?,1,?,'test',
                  '{"plan":{"code":"P","name":"方案","standard":"query"}}')
                """, trace, project, version, status, new BigDecimal(amount), subject, time);
    }

    private void setup(JdbcTemplate jdbc) throws Exception {
        String schema = new ClassPathResource("sql/schema.sql").getContentAsString(StandardCharsets.UTF_8);
        for (String table : List.of("rule_billing_policy", "rule_billing_order", "rule_billing_hour",
                "rule_billing_hour_key", "rule_billing_delivery", "rule_billing_usage")) {
            int start = schema.indexOf("CREATE TABLE IF NOT EXISTS `" + table + "`");
            assertTrue(table, start >= 0);
            jdbc.execute(schema.substring(start, schema.indexOf(';', start) + 1));
        }
        jdbc.execute("CREATE TABLE rule_project AS SELECT 3 AS id,'P' AS project_code,'项目' AS project_name");
        jdbc.execute("CREATE TABLE rule_definition AS SELECT 5 AS id,'R' AS rule_code,'规则<A>' AS rule_name");
        jdbc.execute("CREATE TABLE rule_experiment AS SELECT 5 AS id,'E' AS experiment_code,'实验' AS experiment_name");
        jdbc.execute("CREATE TABLE rule_project_auth AS SELECT 7 AS id,'A' AS auth_code,'客户' AS auth_name");
        jdbc.update("""
                INSERT INTO rule_billing_usage(pool_key,month_start,key_id) VALUES
                  ('A/7/3/RULE/5','2026-11-01','v1'),('A/7/3/RULE/5','2026-12-01','v2')
                """);
        jdbc.update("""
                INSERT INTO rule_billing_policy(kind,scope,project_id,auth_id,code,name,config_json,version_no)
                VALUES ('ACCOUNT','PROJECT',3,7,'A','客户',
                  '{"recipients":["财务 <a@example.test>","b@example.test","A@example.test"]}',1)
                """);
    }
}
