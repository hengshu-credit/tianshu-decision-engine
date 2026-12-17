package com.hengshucredit.rule.server.billing;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.server.auth.ProjectAuthProperties;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.Assume;
import org.junit.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.Assert.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 显式提供 BILL_TEST_PASS 后在回环地址的独立 MySQL 测试库核对并发，禁止指向业务库。 */
public class BillingEngineIntegrationTest {
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager transactions;
    private ProjectAuthProperties keys;
    private BillingRejections rejections;

    @Test(timeout = 60000)
    public void twoReplicasReserveOnceAndKeepTheAcceptedPrice() throws Exception {
        String password = System.getenv("BILL_TEST_PASS");
        Assume.assumeTrue(password != null && !password.isBlank());
        String url = "jdbc:mysql://127.0.0.1:" + Integer.getInteger("billing.test.port", 43317) + "/";
        String options = "?serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&useSSL=false&socketTimeout=15000";
        String name = "billing_engine_test_" + UUID.randomUUID().toString().replace("-", "");
        var admin = new JdbcTemplate(new DriverManagerDataSource(url + "information_schema" + options, "root", password));
        var config = new HikariConfig();
        config.setJdbcUrl(url + name + options);
        config.setUsername("root");
        config.setPassword(password);
        config.setMaximumPoolSize(2);
        config.setConnectionTimeout(1500);
        var meters = new SimpleMeterRegistry();
        admin.execute("CREATE DATABASE " + name + " CHARACTER SET utf8mb4");
        try (var source = new HikariDataSource(config);
             var audit = new BillingRejections(source, meters)) {
            rejections = audit;
            jdbc = new JdbcTemplate(source);
            transactions = new DataSourceTransactionManager(source);
            String schema = new ClassPathResource("sql/schema.sql").getContentAsString(StandardCharsets.UTF_8);
            for (String table : List.of("policy", "order", "wallet", "entry", "alert", "subject", "usage", "rejection")) {
                int start = schema.indexOf("CREATE TABLE IF NOT EXISTS `rule_billing_" + table + "`");
                jdbc.execute(schema.substring(start, schema.indexOf(';', start)));
            }
            jdbc.execute("CREATE TABLE rule_project_auth (id BIGINT PRIMARY KEY,project_id BIGINT,auth_code VARCHAR(32),auth_name VARCHAR(64))");
            jdbc.update("INSERT INTO rule_project_auth VALUES (5,7,'A05','甲'),(6,7,'A06','乙'),(7,7,'A07','丙'),(8,NULL,'A08','机构')");
            keys = new ProjectAuthProperties();
            keys.getMasterKeys().put("test", UUID.randomUUID().toString());
            keys.validateMasterKeys();
            exercise();
            cancellationAndRecords();
            independentPools();
            publishedFieldsAndAudit(source, meters);
        } finally {
            meters.close();
            admin.execute("DROP DATABASE " + name);
        }
    }

    private void exercise() throws Exception {
        BillingEngine first = engine();
        BillingEngine second = engine();
        assertFalse(first.active());
        first.admit("legacy", 5L, 7, "RULE", 9, "SYNC", Map.of());
        first.admitResolved("legacy-resolved", 5L, 7, "RULE", 9, "SYNC",
                () -> { throw new AssertionError("未纳管产品不能读取发布快照"); }, Map.of(), null);
        var legacy = first.preview(JSON.parseObject("{'authId':5,'projectId':7,'apiId':9,'productType':'RULE'}"));
        assertEquals("LEGACY", legacy.get("status"));
        assertEquals(false, legacy.get("blocked"));
        assertEquals("沿用原有计费项", legacy.get("reason"));
        assertFalse(legacy.containsKey("fee"));
        expect("0", "SELECT COUNT(*) FROM rule_billing_order");
        config(1, "PLAN", null, null, null, """
                {"method":"fixed","standard":"hit","hitKey":"VARIABLE:2","tiers":[{"price":0.3}]}
                """);
        config(2, "POLICY", 5L, 0, 9L, """
                {"enabled":true,"settlement":"inherit","hard":true,"people":1,"personKey":"VARIABLE:1","paid":1}
                """);
        config(3, "POLICY", null, 4, null, """
                {"enabled":true,"planId":1,"settlement":"prepaid"}
                """);
        config(4, "ACCOUNT", 5L, null, null, """
                {"restricted":true,"stop":true,"warn":0.05,
                 "grants":[{"projectId":7,"productType":"RULE","apiId":9,"channels":["SYNC"]}]}
                """);
        assertTrue(first.active());
        assertTrue(first.controlled(7, "RULE", 10));
        assertThrows(PlatformException.class, () -> first.checkAccess(5L, 7, "RULE", 9, "OPEN"));
        var input = JSON.parseObject("{'authId':5,'projectId':7,'apiId':9,'productType':'RULE','person':'subject-5'}");
        assertEquals(true, first.preview(input).get("blocked"));
        expect("0", "SELECT COUNT(*) FROM rule_billing_usage");
        expect("0", "SELECT COUNT(*) FROM rule_billing_wallet");
        var credit = JSON.parseObject("{'authId':5,'projectId':7,'sum':0.2,'ref':'R1'}");
        first.credit(10, credit);
        second.credit(10, credit);
        assertThrows(PlatformException.class, () -> second.credit(12, credit));
        first.credit(11, JSON.parseObject("{'authId':5,'planId':1,'projectId':7,'sum':0.1,'ref':'R2'}"));
        assertEquals(false, first.preview(input).get("blocked"));
        String accepted = compete(first, second, "fee", 5, 5, PlatformCode.MONTHLY_QUOTA_EXCEEDED);
        expect("1", "SELECT COUNT(*) FROM rule_billing_rejection");
        expect("0.3", "SELECT SUM(frozen) FROM rule_billing_wallet");
        expect("1", "SELECT COUNT(*) FROM rule_billing_alert WHERE kind='BALANCE'");
        expect("1", "SELECT COUNT(*) FROM rule_billing_order");
        first.admit(accepted, 5L, 7, "RULE", 9, "SYNC", Map.of("VARIABLE:1", "subject-5"));
        first.settle(accepted, true, Map.of("VARIABLE:2", false));
        second.settle(accepted, true, Map.of("VARIABLE:2", true));
        expect("0", "SELECT SUM(frozen) FROM rule_billing_wallet");
        expect("0.3", "SELECT SUM(balance) FROM rule_billing_wallet");
        assertThrows(PlatformException.class, () -> first.admit("new", 5L, 7, "RULE", 9,
                "SYNC", Map.of("VARIABLE:1", "Bob")));
        first.admit("second", 5L, 7, "RULE", 9, "SYNC", Map.of("VARIABLE:1", "subject-5"));
        jdbc.update("UPDATE rule_billing_policy SET version_no=2,config_json=JSON_SET(config_json,'$.tiers[0].price',1) WHERE id=1");
        second.settle("second", true, Map.of("VARIABLE:2", "Y"));
        first.settle("second", true, Map.of("VARIABLE:2", "Y"));
        expect("0.3", "SELECT amount FROM rule_billing_order WHERE trace_id='second' AND status='CHARGED' AND plan_version=1");
        expect("0", "SELECT SUM(balance) FROM rule_billing_wallet");
        expect("0", "SELECT SUM(frozen) FROM rule_billing_wallet");
        expect("2", "SELECT COUNT(*) FROM rule_billing_alert WHERE kind='BALANCE'");
        expect("1", "SELECT COUNT(*) FROM rule_billing_alert WHERE trace_id='second'");
        expect("1", "SELECT paid FROM rule_billing_usage WHERE pool_key='P/2'");
        expect("1", "SELECT people FROM rule_billing_usage WHERE pool_key='P/2'");
        expect("0", "SELECT SUM(pending) FROM rule_billing_usage");
        expect("0", "SELECT SUM(delta) FROM rule_billing_entry");
        expect("0", "SELECT SUM(frozen_delta) FROM rule_billing_entry");
        expect("0", "SELECT COUNT(*) FROM rule_billing_order WHERE price_json LIKE '%subject-5%'");
        sharedQuotasAndWallet(first, second);
    }

    private void sharedQuotasAndWallet(BillingEngine first, BillingEngine second) throws Exception {
        // 本项目已受理两笔，只再允许一个账户取得项目最后一次调用机会。
        jdbc.update("""
                UPDATE rule_billing_policy SET config_json=
                    '{"enabled":true,"planId":1,"settlement":"postpaid","calls":3}' WHERE id=3
                """);
        String third = compete(first, second, "call", 6, 7, PlatformCode.MONTHLY_QUOTA_EXCEEDED);
        first.settle(third, true, Map.of("VARIABLE:2", true));
        expect("1", "SELECT COUNT(*) FROM rule_billing_order WHERE status='DUE'");
        expect("3", "SELECT calls FROM rule_billing_usage WHERE pool_key='P/3'");
        expect("0", "SELECT COUNT(*) FROM rule_billing_wallet WHERE auth_id IN (6,7)");
        jdbc.update("""
                UPDATE rule_billing_policy SET config_json=
                    '{"enabled":true,"planId":1,"settlement":"postpaid","people":1,"personKey":"VARIABLE:1"}' WHERE id=3
                """);
        String fourth = compete(first, second, "person", 6, 7, PlatformCode.MONTHLY_QUOTA_EXCEEDED);
        second.settle(fourth, true, Map.of("VARIABLE:2", true));
        expect("1", "SELECT people FROM rule_billing_usage WHERE pool_key='P/3'");
        jdbc.update("""
                UPDATE rule_billing_policy SET config_json=
                    '{"enabled":true,"planId":1,"settlement":"prepaid"}' WHERE id=3
                """);
        first.credit(13, JSON.parseObject("{'authId':8,'sum':1,'ref':'R3'}"));
        String fifth = compete(first, second, "balance", 8, 8, PlatformCode.PRODUCT_UNAUTHORIZED);
        expect("1", "SELECT frozen FROM rule_billing_wallet WHERE auth_id=8 AND plan_id=0");
        second.settle(fifth, true, Map.of("VARIABLE:2", "1"));
        expect("0", "SELECT balance FROM rule_billing_wallet WHERE auth_id=8 AND plan_id=0");
        first.credit(14, JSON.parseObject("{'authId':8,'sum':0.1,'ref':'R4'}"));
        config(5, "ACCOUNT", 8L, null, null, """
                {"restricted":false,"stop":false,"warn":0.05}
                """);
        // 同单并发受理，随后实扣同时触发欠费与越线，不应产生重复分录或预警。
        var threads = Executors.newFixedThreadPool(2);
        try {
            var start = new CountDownLatch(1);
            var a = threads.submit(task(first, 8, "debt", start, null));
            var b = threads.submit(task(second, 8, "debt", start, null));
            start.countDown();
            assertEquals("debt", a.get());
            assertEquals("debt", b.get());
        } finally {
            threads.shutdownNow();
        }
        first.settle("debt", true, Map.of("VARIABLE:2", true));
        expect("-0.9", "SELECT balance FROM rule_billing_wallet WHERE auth_id=8 AND plan_id=0");
        expect("1", "SELECT COUNT(*) FROM rule_billing_alert WHERE trace_id='debt'");
        expect("2", "SELECT COUNT(*) FROM rule_billing_entry WHERE trace_id='debt'");
        expect("0", "SELECT SUM(pending) FROM rule_billing_usage");
    }

    private String compete(BillingEngine first, BillingEngine second, String prefix, long a, long b,
                           PlatformCode failure) throws Exception {
        var threads = Executors.newFixedThreadPool(2);
        try {
            var start = new CountDownLatch(1);
            var one = threads.submit(task(first, a, prefix + "1", start, failure));
            var two = threads.submit(task(second, b, prefix + "2", start, failure));
            start.countDown();
            String firstTrace = one.get();
            String secondTrace = two.get();
            assertTrue(firstTrace == null ^ secondTrace == null);
            return firstTrace == null ? secondTrace : firstTrace;
        } finally {
            threads.shutdownNow();
        }
    }

    private Callable<String> task(BillingEngine engine, long auth, String trace,
                                  CountDownLatch start, PlatformCode failure) {
        return () -> {
            start.await();
            try {
                engine.admit(trace, auth, 7, "RULE", 9, "SYNC", Map.of("VARIABLE:1", "subject-" + auth));
                return trace;
            } catch (PlatformException rejected) {
                assertEquals(failure, rejected.platformStatus());
                return null;
            }
        };
    }

    private void expect(String value, String sql) {
        assertEquals(sql, 0, new BigDecimal(value).compareTo(jdbc.queryForObject(sql, BigDecimal.class)));
    }

    private void cancellationAndRecords() throws Exception {
        var engine = engine();
        jdbc.update("UPDATE rule_billing_policy SET config_json=JSON_SET(config_json,'$.standard','query') WHERE id=1");
        jdbc.update("UPDATE rule_billing_policy SET config_json=JSON_SET(config_json,'$.paid',2) WHERE id=2");
        engine.credit(15, JSON.parseObject("{'authId':5,'projectId':7,'sum':1,'ref':'R5'}"));
        engine.admit("cancelled", 5L, 7, "RULE", 9, "SYNC", Map.of("VARIABLE:1", "subject-5"), "new");
        expect("1", "SELECT frozen FROM rule_billing_wallet WHERE auth_id=5 AND plan_id=0");
        engine.cancelBeforeStart("cancelled");
        engine.cancelBeforeStart("cancelled");
        engine.settle("cancelled", false, Map.of());
        expect("1", "SELECT COUNT(*) FROM rule_billing_order WHERE status='CANCELLED' AND amount=0 AND report_pending=0");
        expect("0", "SELECT SUM(frozen) FROM rule_billing_wallet");
        expect("1", "SELECT balance FROM rule_billing_wallet WHERE auth_id=5 AND plan_id=0");
        expect("0", "SELECT SUM(pending) FROM rule_billing_usage");
        engine.admit("reissued", 5L, 7, "RULE", 9, "SYNC", Map.of("VARIABLE:1", "subject-5"), "new");
        engine.settle("reissued", false, Map.of());
        engine.cancelBeforeStart("reissued");
        expect("1", "SELECT amount FROM rule_billing_order WHERE trace_id='reissued' AND status='CHARGED'");
        jdbc.execute("CREATE TABLE rule_project (id BIGINT PRIMARY KEY,project_code VARCHAR(32),project_name VARCHAR(64))");
        jdbc.execute("CREATE TABLE rule_definition (id BIGINT PRIMARY KEY,rule_code VARCHAR(32),rule_name VARCHAR(64))");
        jdbc.execute("CREATE TABLE rule_experiment (id BIGINT PRIMARY KEY,experiment_code VARCHAR(32),experiment_name VARCHAR(64)) "
                + "DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci");
        jdbc.execute("ALTER TABLE rule_billing_rejection CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        jdbc.update("INSERT INTO rule_project VALUES (7,'P7','贷前')");
        jdbc.update("INSERT INTO rule_definition VALUES (9,'RULE9','评分')");
        jdbc.update("INSERT INTO rule_experiment VALUES (9,'EXP9','同号实验')");
        jdbc.update("UPDATE rule_billing_order SET report_pending=0 WHERE status<>'PENDING'");
        var access = new BillingAccess(jdbc, null) {
            @Override public Set<Long> readableProjects() { return Set.of(7L); }
            @Override public void requireRead(long project) {
                if (project != 7) throw new ConsoleAccessDeniedException("测试范围");
            }
            @Override public void requireWallet(long auth) { requireRead(owner(auth)); }
        };
        var records = transactional(new BillingRecordQuery(new NamedParameterJdbcTemplate(jdbc), access), BillingRecordQuery.class);
        var controller = new BillingRecordController(records);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        String base = "/api/rule/billing/control/";
        var response = mvc.perform(get(base + "orders").param("authId", "5").param("requestNo", "new")
                .param("pageSize", "1")).andExpect(status().isOk()).andReturn().getResponse();
        var data = JSON.parseObject(response.getContentAsString(StandardCharsets.UTF_8)).getJSONObject("data");
        assertEquals(3, data.getIntValue("total"));
        assertEquals(1, data.getIntValue("calls"));
        assertEquals(1, data.getIntValue("paid"));
        assertEquals("1.000000", data.getString("amount"));
        assertEquals(1, data.getJSONArray("records").size());
        var row = data.getJSONArray("records").getJSONObject(0);
        assertEquals("RULE9", row.getString("apiCode"));
        assertEquals("9", row.getString("apiId"));
        assertEquals("reissued", row.getString("traceId"));
        assertEquals("query", row.getString("standard"));
        assertFalse(row.containsKey("priceJson"));
        assertFalse(row.containsKey("subjectHash"));
        var date = jdbc.queryForObject("SELECT occur_time FROM rule_billing_order WHERE trace_id='reissued'", LocalDateTime.class);
        String bill = BillingReportPeriod.parse("MS").bill(date, 5, 7, "RULE", 9, "prepaid").number();
        var query = new BillingRecordQuery.Filter(5L, 7L, "RULE", 9L, "prepaid", 1L, 3L,
                "query", null, null, null, "评分", bill, null);
        var charged = controller.orders(query, 1, 10).getData();
        assertEquals(1, charged.total());
        assertEquals("reissued", charged.records().get(0).get("traceId"));
        var rejected = controller.orders(new BillingRecordQuery.Filter(5L, 7L, "RULE", 9L, null,
                null, null, null, "BLOCKED", null, null, null, null, "new"), 1, 10).getData();
        assertEquals(1, rejected.total());
        assertEquals(Long.valueOf(0), rejected.calls());
        assertEquals("BLOCKED", rejected.records().get(0).get("status"));
        var all = new BillingRecordQuery.Filter(null,null,null,null,null,null,null,null,null,null,null,null,null,null);
        var wallets = controller.wallets(all, 1, 50).getData();
        assertEquals(2, wallets.total());
        assertTrue(wallets.records().stream().allMatch(w -> "5".equals(w.get("authId")) && "0.000000".equals(w.get("available"))));
        var entries = controller.entries(all, 1, 50).getData();
        assertFalse(entries.records().isEmpty());
        assertTrue(entries.records().stream().allMatch(e -> "5".equals(e.get("authId"))));
        assertEquals(0, entries.netAmount().compareTo(BigDecimal.ZERO));
        var alerts = controller.alerts(all, 1, 50).getData();
        assertEquals(4, alerts.total());
        assertTrue(alerts.records().stream().allMatch(a -> "5".equals(a.get("authId"))));
        var restricted = new BillingRecordQuery.Filter(8L,7L,null,null,null,null,null,null,null,null,null,null,null,null);
        assertThrows(ConsoleAccessDeniedException.class, () -> controller.entries(restricted, 1, 10));
        assertThrows(ConsoleAccessDeniedException.class, () -> controller.wallets(restricted, 1, 10));
        assertThrows(ConsoleAccessDeniedException.class, () -> controller.alerts(restricted, 1, 10));
        assertThrows(IllegalArgumentException.class, () -> controller.orders(all, 1, 201));
    }

    private void config(long id, String kind, Long auth, Integer scope, Long product, String config) {
        jdbc.update("""
                INSERT INTO rule_billing_policy(id,kind,scope,project_id,auth_id,product_type,product_id,
                    scope_level,code,name,config_json,version_no)
                VALUES (?,?,'PROJECT',7,?,?,?,?,?,?,?,1)
                """, id, kind, auth, product == null ? null : "RULE", product, scope, "C" + id, "N" + id, config);
    }

    private void independentPools() throws Exception {
        var first = engine();
        var second = engine();
        var threads = Executors.newFixedThreadPool(2);
        try {
            for (int project : List.of(17, 18)) {
                jdbc.update("INSERT INTO rule_project_auth VALUES (?,?,?,?)", project, project, "A" + project, "项目" + project);
                jdbc.update("""
                        INSERT INTO rule_billing_policy(id,kind,scope,project_id,scope_level,code,name,config_json,version_no)
                        VALUES (?,'PLAN','PROJECT',?,NULL,?,?,
                            '{"standard":"query","method":"fixed","tiers":[{"price":0.1}],"first":"people",
                             "identity":"VARIABLE:1","limit":1,"firstPrice":0}',1)
                        """, project, project, "PLAN" + project, "方案" + project);
                jdbc.update("""
                        INSERT INTO rule_billing_policy(id,kind,scope,project_id,scope_level,code,name,config_json,version_no)
                        VALUES (?,'POLICY','PROJECT',?,4,?,?,JSON_OBJECT('planId',?,'enabled',CAST('true' AS JSON),
                          'settlement','prepaid','people',3,'personKey','VARIABLE:1'),1)
                        """, project + 20, project, "POLICY" + project, "策略" + project, project);
            }
            var start = new CountDownLatch(1);
            var one = threads.submit(independent(first, 17, start));
            var two = threads.submit(independent(second, 18, start));
            start.countDown();
            one.get();
            two.get();
        } finally {
            threads.shutdownNow();
        }
        expect("4", "SELECT COUNT(*) FROM rule_billing_order WHERE auth_id IN (17,18) AND status='FREE'");
        expect("0.4", "SELECT SUM(amount) FROM rule_billing_order WHERE auth_id IN (17,18)");
        expect("0", "SELECT SUM(frozen) FROM rule_billing_wallet WHERE auth_id IN (17,18)");
        expect("0.4", "SELECT SUM(balance) FROM rule_billing_wallet WHERE auth_id IN (17,18)");
        expect("6", "SELECT SUM(people) FROM rule_billing_usage WHERE pool_key IN ('P/37','P/38')");
        var usage = new BillingUsage(jdbc, keys);
        String pool = "A/17/17/RULE/9";
        var month = jdbc.queryForObject("SELECT month_start FROM rule_billing_usage WHERE pool_key=?",
                java.time.LocalDate.class, pool);
        var current = usage.subject(pool, month, usage.read(pool, month, false), "VARIABLE:1", 0, false);
        var next = usage.subject(pool, month.plusMonths(1), usage.read(pool, month.plusMonths(1), false), "VARIABLE:1", 0, false);
        assertFalse(current.fresh());
        assertTrue(next.fresh());
        assertEquals(current.hash(), next.hash());
        assertEquals(current.hash(), jdbc.queryForObject("SELECT subject_hash FROM rule_billing_order WHERE trace_id='order-17-0'", String.class));
        assertNotEquals(current.hash(), jdbc.queryForObject("SELECT subject_hash FROM rule_billing_order WHERE trace_id='order-18-0'", String.class));
    }

    private Callable<Void> independent(BillingEngine engine, long project, CountDownLatch start) {
        return () -> {
            start.await();
            for (int i = 0; i < 4; i++) {
                var credit = JSON.parseObject("{'authId':" + project + ",'projectId':" + project
                        + ",'sum':0.1,'ref':'deposit-" + project + "-" + i + "'}");
                engine.credit(project * 10 + i, credit);
                String trace = "order-" + project + "-" + i;
                engine.admit(trace, project, project, "RULE", 9, "SYNC", Map.of("VARIABLE:1", i % 3));
                engine.settle(trace, true, Map.of());
            }
            return null;
        };
    }

    private BillingEngine engine() {
        return transactional(new BillingEngine(jdbc, new BillingContracts(jdbc), new BillingUsage(jdbc, keys),
                new BillingLedger(jdbc), rejections), BillingEngine.class);
    }

    private void publishedFieldsAndAudit(HikariDataSource primary, SimpleMeterRegistry meters) throws Exception {
        var engine = engine();
        jdbc.update("""
                UPDATE rule_billing_policy SET config_json=
                  '{"enabled":true,"planId":17,"settlement":"postpaid","personKey":"VARIABLE:42"}' WHERE id=37
                """);
        jdbc.update("""
                UPDATE rule_billing_policy SET config_json=
                  '{"method":"fixed","standard":"query","tiers":[{"price":"0.10"}]}' WHERE id=17
                """);
        engine.admitResolved("without-fields", 17L, 17, "RULE", 9, "SYNC",
                () -> { throw new AssertionError("查询计费没有使用字段，无需加载发布快照"); }, Map.of(), null);
        engine.settle("without-fields", false, Map.of());
        expect("0.1", "SELECT amount FROM rule_billing_order WHERE trace_id='without-fields'");
        jdbc.update("UPDATE rule_billing_policy SET config_json=JSON_SET(config_json,'$.standard','hit',"
                + "'$.hitKey','VARIABLE:3') WHERE id=17");
        var reads = new AtomicInteger();
        Supplier<BillingProducts.Fields> fields = () -> {
            reads.incrementAndGet();
            return new BillingProducts.Fields(List.of(new BillingProducts.Field(1L, "VARIABLE", "客户号", "customerNo"),
                    new BillingProducts.Field(2L, "VARIABLE", "手机号", "phone")),
                    List.of(new BillingProducts.Field(4L, "VARIABLE", "计费标识", "charged")));
        };
        // 主池仅两个连接。测试持有一个，受理事务持有另一个，拦截记录仍须独立提交。
        try (var occupied = primary.getConnection()) {
            assertFalse(occupied.isClosed());
            var missing = assertThrows(PlatformException.class, () -> engine.admitResolved(
                    "incompatible", 17L, 17, "RULE", 9, "SYNC", fields, Map.of(), "no-marker"));
            assertEquals(PlatformCode.PRODUCT_UNAUTHORIZED, missing.platformStatus());
            assertTrue(missing.getDetail().contains("缺少查得标记字段"));
            assertEquals(missing.getDetail(), jdbc.queryForObject("""
                    SELECT reason FROM rule_billing_rejection WHERE trace_id='incompatible' AND request_no='no-marker'
                    """, String.class));
        }
        assertEquals(1, reads.get());
        expect("0", "SELECT COUNT(*) FROM rule_billing_order WHERE trace_id='incompatible'");
        jdbc.update("""
                UPDATE rule_billing_policy SET config_json=
                  '{"method":"fixed","standard":"api","apiKey":"VARIABLE:4","tiers":[{"price":"0.10"}],
                    "first":"people","identity":"VARIABLE:1","limit":1,"firstPrice":0}' WHERE id=17
                """);
        jdbc.update("""
                UPDATE rule_billing_policy SET config_json=
                  '{"enabled":true,"planId":17,"settlement":"postpaid","people":10,"personKey":"VARIABLE:2"}' WHERE id=37
                """);
        var preview = engine.preview(JSON.parseObject("""
                {"authId":17,"projectId":17,"apiId":9,"productType":"RULE","person":"0"}
                """));
        assertEquals(true, preview.get("blocked"));
        assertTrue(preview.get("reason").toString().contains("多个不同的人员识别字段"));
        var invalid = assertThrows(PlatformException.class, () -> engine.admitResolved("spoofed", 17L, 17,
                "RULE", 9, "SYNC", fields, Map.of("VARIABLE:1", 0, "phone", "25"), null));
        assertEquals(PlatformCode.REQUIRED_FIELD_MISSING, invalid.platformStatus());
        assertEquals(2, reads.get());
        engine.admitResolved("published", 17L, 17, "RULE", 9, "SYNC", fields,
                Map.of("customerNo", 0, "phone", "25", "VARIABLE:1", 999), "business-request");
        assertEquals(3, reads.get());
        engine.settle("published", true, Map.of("VARIABLE:4", true));
        expect("1", "SELECT COUNT(*) FROM rule_billing_order WHERE trace_id='published' AND status='FREE'");
        expect("6", "SELECT calls FROM rule_billing_usage WHERE pool_key='P/37'");
        var failures = meters.get("rule.engine.billing.rejection.failures").counter();
        assertEquals(0, failures.count(), 0);
        // 审计连接不可用时，客户端仍须收到真实业务原因，同时运维能观测到审计失败。
        rejections.close();
        var denied = assertThrows(PlatformException.class, () -> engine.admitResolved("audit-failure", 17L, 17,
                "RULE", 9, "SYNC", fields, Map.of(), null));
        assertEquals(PlatformCode.REQUIRED_FIELD_MISSING, denied.platformStatus());
        assertEquals("缺少有效的人员识别字段", denied.getDetail());
        assertEquals(1, failures.count(), 0);
    }

    private <T> T transactional(T value, Class<T> type) {
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(transactions);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var proxy = new ProxyFactory(value);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(interceptor);
        return type.cast(proxy.getProxy());
    }
}
