package com.hengshucredit.rule.server.security;

import com.alibaba.fastjson.JSON;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.Assert.*;

public class BillingGovernanceIsolationTest {
    private final SingleConnectionDataSource source = new SingleConnectionDataSource(
            "jdbc:h2:mem:billingSecurity" + UUID.randomUUID() + ";MODE=MySQL", "sa", "", true);
    private final JdbcTemplate jdbc = new JdbcTemplate(source);
    private static final String REQUEST = "governance_approval_request";
    private static final String VERSION = "governed_resource_version";

    @After public void close() { source.destroy(); }

    public static boolean valid(String text) { return text != null && JSON.isValid(text); }

    @Before public void setup() {
        jdbc.execute("CREATE ALIAS JSON_VALID FOR 'com.hengshucredit.rule.server.security.BillingGovernanceIsolationTest.valid'");
        jdbc.execute("CREATE ALIAS JSON_EXTRACT FOR 'com.hengshucredit.rule.server.sql.TestSchemaTables.jsonExtract'");
        jdbc.execute("CREATE ALIAS JSON_UNQUOTE FOR 'com.hengshucredit.rule.server.sql.TestSchemaTables.jsonUnquote'");
        jdbc.execute("CREATE TABLE rule_project_auth(id BIGINT PRIMARY KEY,project_id BIGINT)");
        jdbc.update("INSERT INTO rule_project_auth VALUES (20,7),(21,NULL),(22,8)");
        jdbc.execute("CREATE TABLE rule_billing_policy(id BIGINT PRIMARY KEY,project_id BIGINT,scope VARCHAR(10),kind VARCHAR(24),auth_id BIGINT)");
        jdbc.update("""
                INSERT INTO rule_billing_policy VALUES (30,7,'PROJECT','ACCOUNT',20),
                (31,7,'PROJECT','FUND',20),(32,0,'GLOBAL','ACCOUNT',21),(33,0,'GLOBAL','FUND',21),
                (34,7,'PROJECT','PLAN',NULL),(35,7,'PROJECT','ACCOUNT',22)
                """);
        jdbc.execute("CREATE TABLE governed_resource(id BIGINT PRIMARY KEY,resource_type VARCHAR(30),resource_id BIGINT,project_id BIGINT)");
        jdbc.update("INSERT INTO governed_resource SELECT id+100,'BILLING_POLICY',id,project_id FROM rule_billing_policy");
        jdbc.execute("CREATE TABLE governed_resource_version(id BIGINT PRIMARY KEY,governed_resource_id BIGINT,actor_user_id BIGINT,approval_request_id BIGINT)");
        jdbc.update("INSERT INTO governed_resource_version SELECT id+100,id,8,NULL FROM governed_resource");
        jdbc.execute("""
                CREATE TABLE governance_approval_request(id BIGINT PRIMARY KEY,actor_user_id BIGINT,
                    resource_type VARCHAR(32) DEFAULT 'BILLING_POLICY',project_id BIGINT,resource_id BIGINT,
                    action VARCHAR(16),draft_snapshot_json VARCHAR(300),submitted_snapshot_json VARCHAR(300))
                """);
        jdbc.update("""
                INSERT INTO governance_approval_request(id,actor_user_id,project_id,resource_id,action,draft_snapshot_json,submitted_snapshot_json)
                VALUES (1,8,7,0,'CREATE','{"kind":"PLAN"}',NULL),
                       (2,8,7,0,'CREATE','{"kind":"ACCOUNT","authId":20}',NULL),
                       (3,8,7,0,'CREATE','{"kind":"FUND","authId":"20"}',NULL),
                       (4,8,7,30,'UPDATE','{}',NULL),
                       (5,8,0,0,'CREATE','{"kind":"ACCOUNT","authId":21}',NULL),
                       (6,8,7,31,'CREATE','',NULL),
                       (7,8,7,34,'UPDATE',NULL,NULL),
                       (8,8,7,0,'CREATE','{"kind":"ACCOUNT","authId":22}',NULL),
                       (9,8,7,0,'CREATE','{}',NULL),
                       (10,8,7,0,'CREATE','','{"kind":"FUND","authId":20}'),
                       (11,6,7,0,'CREATE','{"kind":"FUND","authId":20}',NULL),
                       (12,8,0,0,'CREATE','{"kind":"FUND","authId":21}',NULL),
                       (13,8,7,0,'CREATE','invalid',NULL),
                       (14,8,7,999,'UPDATE','{"kind":"PLAN"}',NULL),
                       (15,8,7,34,'UPDATE','{"kind":"ACCOUNT","authId":20}',NULL),
                       (16,8,7,0,'CREATE','{"kind":"PLAN"}','{"kind":"FUND","authId":20}'),
                       (17,8,7,30,'UPDATE',NULL,'{"kind":"ACCOUNT","authId":21}'),
                       (18,8,7,0,'CREATE','{"kind":"ACCOUNT","authId":20}','{"kind":"ACCOUNT","authId":21}'),
                       (19,8,7,0,'CREATE','{"kind":"FUND","authId":20}','{"kind":"FUND","authId":21}')
                """);
    }

    private ConsoleDataPermissionHandler policy(boolean all, String... permissions) {
        var scope = new ConsoleProjectAccess.Scope(8L, Set.of(7L), Set.of(permissions), all, true, Map.of());
        return new ConsoleDataPermissionHandler(new ConsoleProjectAccess() {
            @Override public Scope current() { return scope; }
        });
    }

    private List<Long> rows(ConsoleDataPermissionHandler policy, String table) {
        return jdbc.queryForList(policy.filterSql("SELECT t.id FROM " + table + " t ORDER BY t.id"), Long.class);
    }

    @Test public void viewerCannotReadRecipientOrFundingDataThroughGovernance() {
        var view = policy(false, "billing:view");
        assertEquals(List.of(1L,7L), rows(view, REQUEST));
        assertEquals(List.of(134L), rows(view, "governed_resource"));
        assertEquals(List.of(234L), rows(view, VERSION));
        assertEquals(List.of(34L), rows(view, "rule_billing_policy"));
        assertEquals(Long.valueOf(0), jdbc.queryForObject(view.filterSql(
                "SELECT COUNT(*) FROM governance_approval_request WHERE id=2"), Long.class));
        var project = policy(false, "billing:view", "project-auth:view", "institution-auth:view");
        assertEquals(List.of(1L,2L,4L,7L), rows(project, REQUEST));
        assertEquals(List.of(230L,234L), rows(project, VERSION));
        var global = policy(true, "billing:view", "institution-auth:view");
        assertEquals(List.of(1L,5L,7L), rows(global, REQUEST));
        assertEquals(List.of(232L,234L), rows(global, VERSION));
    }

    @Test public void fundingRequiresProjectRightsAndSeparateRecordVisibility() {
        var applicant = policy(false, "billing:view","billing:fund","billing:create");
        assertEquals(List.of(1L,3L,6L,7L,10L), rows(applicant, REQUEST));
        assertEquals(List.of(231L,234L), rows(applicant, VERSION));
        var reader = policy(false, "billing:view","account:cross-record-view","billing:approve");
        assertEquals(List.of(1L,3L,6L,7L,10L,11L), rows(reader, REQUEST));
        var reviewer = policy(true, "billing:view","account:cross-record-view","billing:approve","billing:fund");
        assertEquals(List.of(1L,3L,6L,7L,10L,11L,12L), rows(reviewer, REQUEST));
        assertEquals(List.of(231L,233L,234L), rows(reviewer, VERSION));
        ConsoleDataPermissionHandler.withTransferActions(() -> {
            ConsoleDataPermissionHandler.authorizeDraftAction("billing", "create");
            assertTrue(applicant.forMutation(() -> rows(applicant, REQUEST)).contains(3L));
            ConsoleDataPermissionHandler.authorizeDraftAction("billing", "approve");
            assertFalse(reader.forMutation(() -> rows(reader, REQUEST)).contains(11L));
            assertTrue(reviewer.forMutation(() -> rows(reviewer, REQUEST)).contains(11L));
            assertTrue(reviewer.forMutation(() -> rows(reviewer, "governed_resource")).contains(131L));
            return null;
        });
    }
}
