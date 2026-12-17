package com.hengshucredit.rule.server.billing;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.DriverManager;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class ProductAccessTest {
    private static JdbcTemplate catalog(java.sql.Connection db) {
        var jdbc = new JdbcTemplate(new SingleConnectionDataSource(db, true));
        jdbc.execute("CREATE TABLE rule_project(id BIGINT PRIMARY KEY,status INT)");
        jdbc.execute("INSERT INTO rule_project VALUES(7,1),(8,1)");
        jdbc.execute("CREATE TABLE rule_auth_institution(id BIGINT PRIMARY KEY,status INT)");
        jdbc.execute("INSERT INTO rule_auth_institution VALUES(9,1)");
        jdbc.execute("CREATE TABLE rule_project_auth(id BIGINT PRIMARY KEY,project_id BIGINT,institution_id BIGINT,project_access_mode VARCHAR(16),status INT)");
        jdbc.execute("INSERT INTO rule_project_auth VALUES(10,NULL,9,'SELECTED',1),(20,7,NULL,'GLOBAL_ONLY',1)");
        jdbc.execute("CREATE TABLE rule_auth_project_grant(auth_id BIGINT,project_id BIGINT)");
        jdbc.execute("INSERT INTO rule_auth_project_grant VALUES(10,7)");
        jdbc.execute("CREATE TABLE rule_billing_policy(kind VARCHAR(16),auth_id BIGINT,scope_level INT,project_id BIGINT,product_type VARCHAR(16),product_id BIGINT,config_json VARCHAR(2048))");
        return jdbc;
    }

    @Test public void revertingToInheritedScopeCannotSkipOriginalProjectPermissions() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:h2:mem:billScope;MODE=MySQL")) {
            var jdbc = catalog(db);
            jdbc.update("INSERT INTO rule_billing_policy(kind,auth_id,project_id,config_json) VALUES('ACCOUNT',10,0,?)",
                    "{\"restricted\":true,\"grants\":[{\"projectId\":7,\"apiId\":12}]}");
            var snapshot = JSON.parseObject("{\"kind\":\"ACCOUNT\",\"authId\":10,\"projectId\":0,\"restricted\":false,\"grants\":[]}");
            for (String action : Set.of("create","edit","submit","approve")) {
                for (String denied : Set.of("project-auth:grant","billing:"+action,"none")) {
                    var auth = new ConsoleProjectAccess() {
                        @Override public Scope current() {
                            return new Scope(2L, Set.of(), Set.of("billing:view","billing:"+action,"institution-auth:view",
                                    "institution-auth:edit","project-auth:grant"), true,true,Map.of(7L,Map.of(denied,"DENY")));
                        }
                    };
                    var access = new ConsoleResourceAccess(auth,null,jdbc);
                    if ("none".equals(denied)) access.checkModules("BILLING_POLICY",1L,snapshot,action,0L);
                    else assertThrows(denied,ConsoleAccessDeniedException.class,
                            () -> access.checkModules("BILLING_POLICY",1L,snapshot,action,0L));
                }
            }
        }
    }

    @Test public void invocationUsesActualOwnerAndChannelAndRejectsRevokedGrants() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:h2:mem:productChecks;MODE=MySQL")) {
            var jdbc = catalog(db);
            jdbc.execute("CREATE TABLE rule_definition(id BIGINT,project_id BIGINT,scope VARCHAR(20))");
            jdbc.execute("CREATE TABLE rule_published(definition_id BIGINT,status INT,open_api_config_json VARCHAR(256))");
            jdbc.execute("CREATE TABLE rule_definition_ref(definition_id BIGINT,project_id BIGINT)");
            jdbc.execute("INSERT INTO rule_definition VALUES(5,0,'GLOBAL'),(6,7,'PROJECT')");
            jdbc.execute("INSERT INTO rule_published VALUES(5,1,NULL),(6,1,'{\"enabled\":true}')");
            jdbc.execute("INSERT INTO rule_definition_ref VALUES(5,7)");
            var project = ProductAccess.credential(jdbc,20);
            var institution = ProductAccess.credential(jdbc,10);
            assertNull(ProductAccess.unavailable(jdbc,project,7,"RULE",5,"SYNC"));
            assertNotNull(ProductAccess.unavailable(jdbc,project,7,"RULE",5,"OPEN"));
            assertNull(ProductAccess.unavailable(jdbc,institution,0,"RULE",5,"SYNC"));
            assertNotNull(ProductAccess.unavailable(jdbc,institution,7,"RULE",5,"SYNC"));
            assertNull(ProductAccess.unavailable(jdbc,institution,7,"RULE",6,"OPEN"));
            assertNotNull(ProductAccess.unavailable(jdbc,institution,7,"RULE",6,"EXPERIMENT"));
            jdbc.update("DELETE FROM rule_definition_ref WHERE definition_id=5");
            assertNotNull(ProductAccess.unavailable(jdbc,project,7,"RULE",5,"SYNC"));
            jdbc.update("UPDATE rule_auth_institution SET status=0");
            assertNotNull(ProductAccess.unavailable(jdbc,ProductAccess.credential(jdbc,10),7,"RULE",6,"OPEN"));
            jdbc.update("UPDATE rule_project_auth SET status=0 WHERE id=20");
            assertNotNull(ProductAccess.unavailable(jdbc,ProductAccess.credential(jdbc,20),7,"RULE",6,"SYNC"));
        }
    }

    @Test public void credentialWithFrozenBalanceCannotBeRemoved() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:h2:mem:retire;MODE=MySQL")) {
            var jdbc = catalog(db);
            jdbc.execute("CREATE TABLE rule_billing_wallet(auth_id BIGINT,balance DECIMAL(12,2),frozen DECIMAL(12,2))");
            jdbc.execute("INSERT INTO rule_billing_wallet VALUES(20,42.50,20)");
            assertThrows(IllegalArgumentException.class, () -> ProductAccess.requireDeletable(jdbc,20));
            assertEquals(Long.valueOf(20),jdbc.queryForObject("SELECT id FROM rule_project_auth WHERE id=20",Long.class));
        }
    }

    @Test public void scopedInstitutionCannotBlockUnrelatedProjectsFromGlobalSync() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:h2:mem:globalSync;MODE=MySQL")) {
            var jdbc = catalog(db);
            jdbc.update("INSERT INTO rule_billing_policy(kind,auth_id,project_id,config_json) VALUES('ACCOUNT',10,0,?)",
                    "{\"restricted\":true,\"grants\":[]}");
            var scope = BillingSyncScope.load(jdbc, -1L, null);
            assertEquals(BillingSyncScope.Route.DENIED,scope.route(0,5));
            assertEquals(BillingSyncScope.Route.DENIED,scope.route(7,5));
            assertEquals(BillingSyncScope.Route.LOCAL,scope.route(8,5));
            assertEquals(BillingSyncScope.Route.LOCAL,BillingSyncScope.load(jdbc,null,8L).route(8,5));
        }
    }
}
