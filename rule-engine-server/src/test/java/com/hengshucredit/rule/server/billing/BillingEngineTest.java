package com.hengshucredit.rule.server.billing;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.server.auth.ProjectAuthProperties;
import com.hengshucredit.rule.server.billing.BillingContracts.Match;
import com.hengshucredit.rule.server.billing.BillingContracts.Target;
import com.hengshucredit.rule.server.billing.BillingPricing.Outcome;
import com.hengshucredit.rule.server.billing.BillingUsage.Bucket;
import com.hengshucredit.rule.server.billing.BillingUsage.Person;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class BillingEngineTest {
    private static final Outcome HIT = new Outcome(true, true, true);

    @Test public void previewDistinguishesLegacyRestrictedMissingPriceAndAmbiguousPeople() throws Exception {
        try (var db = java.sql.DriverManager.getConnection("jdbc:h2:mem:billingPreview;MODE=MySQL")) {
            var jdbc = new JdbcTemplate(new SingleConnectionDataSource(db, true));
            jdbc.execute("""
                    CREATE TABLE rule_billing_policy(id BIGINT PRIMARY KEY,kind VARCHAR(24),auth_id BIGINT,
                        project_id BIGINT,product_type VARCHAR(16),product_id BIGINT,scope_level INT,
                        version_no INT,config_json VARCHAR(2048))
                    """);
            var engine = new BillingEngine(jdbc, new BillingContracts(jdbc), new BillingUsage(jdbc, new ProjectAuthProperties()),
                    new BillingLedger(jdbc), null);
            jdbc.update("""
                    INSERT INTO rule_billing_policy VALUES (1,'ACCOUNT',5,7,NULL,NULL,NULL,1,
                        '{"restricted":true,"grants":[{"projectId":7,"productType":"RULE","apiId":9,"channels":["OPEN"]}]}')
                    """);
            var input = JSON.parseObject("""
                    {"authId":5,"projectId":7,"productType":"RULE","apiId":9,"channel":"SYNC",
                     "date":"2026-12-16","person":"sample"}
                    """);
            var denied = engine.preview(input);
            assertEquals("BLOCKED", denied.get("status"));
            assertEquals("接口或调用入口未授权", denied.get("reason"));
            input.put("channel", "OPEN");
            var legacy = engine.preview(input);
            assertEquals("LEGACY", legacy.get("status"));
            assertEquals(false, legacy.get("blocked"));
            assertFalse(legacy.containsKey("fee"));
            jdbc.update("""
                    INSERT INTO rule_billing_policy VALUES (2,'POLICY',5,7,'RULE',9,0,1,
                        '{"enabled":true,"people":10,"personKey":"VARIABLE:1"}')
                    """);
            var noPrice = engine.preview(input);
            assertEquals("BLOCKED", noPrice.get("status"));
            assertEquals("未配置价格", noPrice.get("reason"));
            jdbc.update("""
                    INSERT INTO rule_billing_policy VALUES (3,'PLAN',NULL,7,NULL,NULL,NULL,1,
                        '{"standard":"query","method":"fixed","tiers":[{"price":1}],"first":"people",
                          "identity":"VARIABLE:2","firstPrice":0,"limit":3}'),
                        (4,'POLICY',NULL,7,NULL,NULL,4,1,'{"enabled":true,"planId":3}')
                    """);
            var ambiguous = engine.preview(input);
            assertEquals("BLOCKED", ambiguous.get("status"));
            assertTrue(ambiguous.get("reason").toString().contains("多个不同的人员识别字段"));
        }
    }

    private JSONObject example() {
        return JSON.parseObject("""
                {"date":"2026-12-16","callNo":1,"prepaid":true,
                 "plan":{"method":"tiered","basis":"calls","standard":"hit",
                    "tiers":[{"end":3,"price":"0.30"},{"price":"0.10"}],
                    "first":"calls","limit":2,"firstPrice":0},
                 "policy":{"scope":0,"priceMode":"list"}}
                """);
    }

    private static void equal(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual));
    }

    @Test public void sevenOrdersDistinguishCallAndPaidSequenceAndTheNextCharge() {
        for (String basis : List.of("calls", "paid")) {
            var snapshot = example();
            snapshot.getJSONObject("plan").put("basis", basis);
            int paid = 0;
            BigDecimal total = BigDecimal.ZERO;
            for (int call = 1; call <= 7; call++) {
                snapshot.put("callNo", call);
                var price = BillingPricing.price(snapshot, paid, 0, new Outcome(call != 3, true, true));
                assertEquals(call <= 2 ? "FREE" : call == 3 ? "UNBILLED" : "CHARGED", price.status());
                equal(call <= 3 ? "0" : "paid".equals(basis) && call < 7 ? "0.30" : "0.10", price.fee());
                total = total.add(price.fee());
                if (price.fee().signum() > 0) paid++;
            }
            assertEquals(4, paid);
            equal("paid".equals(basis) ? "1.00" : "0.40", total);
            snapshot.put("callNo", 8);
            equal("0.10", BillingPricing.price(snapshot, paid, 0, HIT).maximum());
        }
    }

    @Test public void reserveHighestReachableTierAndOnlyGuaranteedDiscounts() {
        JSONObject snapshot = example();
        var plan = snapshot.getJSONObject("plan");
        plan.put("basis", "paid");
        plan.put("first", "hits");
        plan.put("tiers", JSON.parseArray("[{'end':1,'price':0.30},{'price':0.60}]"));
        var first = BillingPricing.price(snapshot, 0, 0, HIT);
        equal("0.6", first.maximum());
        equal("0", first.fee());
        equal("0.6", BillingPricing.price(snapshot, 1, 2, HIT).fee());
        plan.put("first", "people");
        plan.put("firstPrice", "0.40");
        snapshot.put("personNo", 2);
        var repeat = BillingPricing.price(snapshot, 0, 0, HIT);
        equal("0.30", repeat.unit());
        equal("0.40", repeat.maximum());
        snapshot.put("personNo", 3);
        equal("0.60", BillingPricing.price(snapshot, 1, 0, HIT).fee());
    }

    @Test public void datedAndContractPricingAreInclusiveAndUseTheCheapestSingleOffer() {
        var snapshot = example();
        var plan = snapshot.getJSONObject("plan");
        var rule = snapshot.getJSONObject("policy");
        plan.put("first", "none");
        plan.put("method", "period");
        plan.put("stages", JSON.parseArray("[{'dates':['2026-12-16','2026-12-17'],'price':'0.200001'}]"));
        rule.put("priceMode", "percent");
        rule.put("percent", 50);
        for (String day : List.of("2026-12-16", "2026-12-17")) {
            snapshot.put("date", day);
            equal("0.100001", BillingPricing.price(snapshot, 0, 0, HIT).unit());
        }
        snapshot.put("date", "2026-12-18");
        equal("0.15", BillingPricing.price(snapshot, 0, 0, HIT).unit());
        rule.put("priceMode", "custom");
        rule.put("contractPrice", "0.14");
        equal("0.14", BillingPricing.price(snapshot, 0, 0, HIT).unit());
        plan.put("timed", true);
        plan.put("timedPrice", "0.12");
        plan.put("discountDates", JSON.parseArray("['2026-12-15','2026-12-18']"));
        plan.put("first", "calls");
        plan.put("firstPrice", "0.11");
        equal("0.11", BillingPricing.price(snapshot, 0, 0, HIT).unit());
        snapshot.put("callNo", 3);
        equal("0.12", BillingPricing.price(snapshot, 0, 0, HIT).unit());
    }

    @Test public void failedQueriesAreBillableOnlyUnderQueryStandardAndApiNeedsActualFlag() {
        var snapshot = example();
        snapshot.put("prepaid", false);
        snapshot.put("callNo", 3);
        var plan = snapshot.getJSONObject("plan");
        plan.put("apiKey", "VARIABLE:11");
        plan.put("hitKey", "MODEL:11");
        Map<String, Object> result = Map.of("VARIABLE:11", "Y", "MODEL:11", false);
        Outcome failure = Outcome.of(plan, false, result);
        Outcome success = Outcome.of(plan, true, result);
        assertFalse(success.hit());
        assertTrue(success.apiCharged());
        assertFalse(failure.apiCharged());
        plan.put("standard", "api");
        assertEquals("DUE", BillingPricing.price(snapshot, 0, 0, success).status());
        equal("0", BillingPricing.price(snapshot, 0, 0, failure).fee());
        equal("0", BillingPricing.price(snapshot, 0, 0, Outcome.of(plan, true, Map.of())).fee());
        plan.put("standard", "query");
        equal("0.30", BillingPricing.price(snapshot, 0, 0, failure).fee());
    }

    @Test public void channelAndAllMatchingLimitsApplyIndependentlyOfPriceAndPayment() {
        var account = JSON.parseObject("""
                {"restricted":true,"grants":[{"projectId":7,"productType":"RULE","apiId":11,"channels":["OPEN"]}]}
                """);
        var target = new Target(5L, 7L, "RULE", 11L, "OPEN");
        assertTrue(target.granted(account));
        assertFalse(new Target(5L, 7L, "RULE", 11L, "SYNC").granted(account));
        assertFalse(new Target(5L, 7L, "EXPERIMENT", 11L, "OPEN").granted(account));
        assertFalse(new Target(5L, 8L, "RULE", 11L, "OPEN").granted(account));
        var rules = new ArrayList<JSONObject>();
        for (int scope = 0; scope <= 4; scope++) {
            rules.add(JSON.parseObject("{'scope':" + scope + ",'enabled':true,'settlement':'inherit'}"));
        }
        rules.get(0).put("settlement", "postpaid");
        rules.get(1).put("planId", 17);
        rules.get(3).put("planId", 18);
        rules.get(4).put("period", JSON.parseArray("['2026-12-16','2026-12-17']"));
        Match match = new Match(account, rules);
        assertSame(rules.get(1), match.winner());
        assertSame(rules.get(0), match.payment());
        var reasons = new ArrayList<String>();
        match.check(target, LocalDate.of(2026, 12, 18), reasons);
        assertEquals(List.of("项目标准不在服务期"), reasons);
        reasons.clear();
        match.check(target, null, reasons);
        assertTrue(reasons.isEmpty());
        var rule = JSON.parseObject("{'people':1,'paid':1,'hard':true}");
        Bucket bucket = new Bucket(1, 0, 1, 0, 1, "v1");
        var warnings = new ArrayList<String>();
        assertFalse(BillingUsage.check(rule, "账户项目", bucket, new Person("A", 1, false), false, true, reasons, warnings));
        assertTrue(BillingUsage.check(rule, "账户项目", bucket, new Person("B", 2, true), true, true, reasons, warnings));
        assertEquals(2, reasons.size());
        rule.put("hard", false);
        rule.put("calls", 0);
        assertFalse(BillingUsage.check(rule, "账户项目", bucket, new Person("B", 2, true), true, false, reasons, warnings));
        assertEquals(3, warnings.size());
        warnings.clear();
        assertFalse(BillingUsage.check(rule, "账户项目", bucket, new Person("B", 2, true), true, true, reasons, warnings));
        assertEquals(2, warnings.size());
        assertFalse(warnings.contains("账户项目调用次数超限"));
    }
}
