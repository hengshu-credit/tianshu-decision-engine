package com.hengshucredit.rule.server.billing;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.hengshucredit.rule.server.billing.BillingSyncScope.Route.*;
import static org.junit.Assert.*;

public class BillingControlTest {
    @Test public void syncAndLogIngestionSeparateCredentialsAndApplySharedStops() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:h2:mem:billingSync;MODE=MySQL")) {
            var jdbc = new JdbcTemplate(new SingleConnectionDataSource(db, true));
            jdbc.execute("""
                    CREATE TABLE rule_billing_policy(kind VARCHAR(24),auth_id BIGINT,
                        project_id BIGINT,product_type VARCHAR(16),product_id BIGINT,scope_level INT,
                        config_json VARCHAR(2048))
                    """);
            jdbc.update("""
                    INSERT INTO rule_billing_policy VALUES
                        ('ACCOUNT',5,7,NULL,NULL,NULL,'{"restricted":true,"grants":[
                            {"projectId":7,"productType":"RULE","apiId":9,"channels":["SYNC"]},
                            {"projectId":7,"productType":"RULE","apiId":10,"channels":["OPEN"]}]}'),
                        ('POLICY',NULL,7,'RULE',11,3,'{"enabled":false}'),
                        ('POLICY',6,7,'RULE',12,0,'{"enabled":true}'),
                        ('POLICY',NULL,7,'EXPERIMENT',9,3,'{"enabled":false}')
                    """);
            var limited = BillingSyncScope.load(jdbc, 5L, 7L);
            assertTrue(limited.restricted());
            assertEquals(SERVER, limited.route(7, 9));
            assertEquals(DENIED, limited.route(7, 10));
            assertEquals(DENIED, limited.route(7, 12));
            var second = BillingSyncScope.load(jdbc, 6L, 7L);
            assertFalse(second.restricted());
            assertEquals(LOCAL, second.route(7, 9));
            assertEquals(DENIED, second.route(7, 11));
            assertEquals(SERVER, second.route(7, 12));
            assertEquals(DENIED, BillingSyncScope.load(jdbc, null, 7L).route(7, 12));
            assertTrue(BillingSyncScope.load(jdbc, 7L, 8L).empty());
        }
    }

    @Test public void billingFieldsMatchDirectionAndTypedIdEvenWhenNamesOrIdsCollide() {
        var request = new BillingProducts.Field(3L,"VARIABLE","主体","subject");
        var response = new BillingProducts.Field(3L,"MODEL","标志","found");
        var fields = new BillingProducts.Fields(List.of(request), List.of(response));
        var plan = JSON.parseObject("""
                {"standard":"api","apiKey":"MODEL:3","first":"people","identity":"VARIABLE:3"}
                """);
        BillingProducts.requireCompatible(fields, plan, List.of());
        assertEquals(Map.of("VARIABLE:3", "real"), BillingProducts.values(fields.fields(),
                Map.of("subject","real","VARIABLE:3","fake"), false));
        assertEquals(Map.of("MODEL:3",false), BillingProducts.values(fields.outputs(),false,true));
        plan.put("apiKey","VARIABLE:3");
        assertThrows(PlatformException.class, () -> BillingProducts.requireCompatible(fields,plan,List.of()));
        assertThrows(PlatformException.class, () -> BillingProducts.requireCompatible(fields, null,
                List.of(JSON.parseObject("{\"people\":0,\"personKey\":\"MODEL:3\"}"))));
    }

    @Test public void institutionPolicyChecksActualGovernanceActionInsteadOfClientSnapshotId() {
        var reviewer = new ConsoleProjectAccess() {
            @Override public Scope current() {
                return new Scope(1L, Set.of(), Set.of("billing:view","billing:approve","billing:edit"), true, true,
                        Map.of(7L,Map.of("billing:edit","DENY")));
            }
        };
        var access = new com.hengshucredit.rule.server.security.ConsoleResourceAccess(reviewer,null,null);
        var policy = JSON.parseObject("{\"kind\":\"POLICY\",\"scope\":2,\"projectId\":0}");
        access.checkModules("BILLING_POLICY", 4L, policy, "approve", 0L);
        assertThrows(ConsoleAccessDeniedException.class, () -> access.checkModules("BILLING_POLICY",4L,policy,"edit",0L));
        assertThrows(ConsoleAccessDeniedException.class, () -> access.checkModules("BILLING_POLICY",0L,policy,"create",0L));
    }

    @Test public void scopedReviewersCannotReadInstitutionRecipientsOrWholeWallet() {
        var permissions = new ConsoleProjectAccess() {
            @Override public Scope current() {
                return new Scope(1L,Set.of(7L),Set.of("account:cross-record-view","billing:view",
                        "billing:send","institution-auth:view","project-auth:view"));
            }
        };
        var access = new BillingAccess(null,permissions) {
            @Override public long owner(long auth) { return auth == 5 ? 7 : 0; }
        };
        access.requireSend(7);
        access.requireRecipients(5);
        assertFalse(access.canViewAccount(8));
        assertThrows(ConsoleAccessDeniedException.class, () -> access.requireRecipients(6));
        assertThrows(ConsoleAccessDeniedException.class, () -> access.requireWallet(6));
    }
}
