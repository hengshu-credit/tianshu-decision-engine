package com.hengshucredit.rule.server.security;

import com.hengshucredit.rule.server.sql.TestSchemaTables;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.server.config.JacksonConfig;
import org.junit.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import static org.junit.Assert.*;

public class ConsoleRecordIsolationTest {
    @Test
    public void disablingConsoleLoginDoesNotExposeAccountRecordsAnonymously() {
        var access = new ConsoleProjectAccess();
        var properties = new com.hengshucredit.rule.server.consolelogin.RuleEngineConsoleLoginProperties();
        properties.setEnabled(false);
        ReflectionTestUtils.setField(access, "properties", properties);
        var request = new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/rule/console/operation-logs");
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(new org.springframework.web.context.request.ServletRequestAttributes(request));
        try {
            assertNotNull(access.current());
            assertNull(access.current().userId());
            assertFalse(access.current().globalCan("account:cross-record-view"));
            request.setRequestURI("/api/rule/runtime/executions/example");
            assertNull(access.current());
        } finally { org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes(); }
    }
    @Test
    public void transferHistoryRequiresVisibilityInEveryTargetAndRecognizesImportOrExport() {
        var scope = new ConsoleProjectAccess.Scope(8L, Set.of(9L, 10L), Set.of(), false, false, false,
                Map.of(9L, Map.of("transfer:import", "ALLOW"), 10L, Map.of("transfer:export", "ALLOW")));
        assertTrue(scope.availablePermissions().contains("transfer:view"));
        assertTrue(scope.can("transfer:view", 9L));
        assertFalse(scope.globalCan("transfer:view"));
        assertFalse(scope.allowsNewProjectAction("transfer:view"));

        var db = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        db.execute("CREATE TABLE offline_import_plan (id BIGINT PRIMARY KEY, actor_user_id BIGINT)");
        db.execute("CREATE TABLE offline_import_plan_scope (plan_id BIGINT, target_project_id BIGINT)");
        db.update("INSERT INTO offline_import_plan VALUES (1,8),(2,8),(3,7),(4,8),(5,8)");
        db.update("INSERT INTO offline_import_plan_scope VALUES (1,9),(1,10),(2,9),(2,11),(3,10),(4,0)");
        var visible = handler(scope).applicantPlanTargets(scope);
        assertEquals(List.of(1L), db.queryForList(
                "SELECT p.id FROM offline_import_plan p WHERE p.actor_user_id=? AND (" + visible + ")",
                Long.class, scope.userId()));
    }

    private ConsoleProjectAccess.Scope scope(boolean cross) {
        return new ConsoleProjectAccess.Scope(8L, Set.of(9L), cross
                ? Set.of("log:view", "variable:view", "approval:view", "account:audit", "account:cross-record-view")
                : Set.of("log:view", "variable:view", "approval:view", "account:audit"), false, true,
                Map.of(9L, Map.of("account:cross-record-view", "ALLOW")));
    }
    private ConsoleDataPermissionHandler handler(ConsoleProjectAccess.Scope scope) {
        return new ConsoleDataPermissionHandler(new ConsoleProjectAccess() {
            @Override public Scope current() { return scope; }
        });
    }
    @Test
    public void listsCountsAndDirectIdsApplyAccountAndProjectRestrictionsTogether() {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:records" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE rule_execution_log (id BIGINT, actor_user_id BIGINT, execution_project_id BIGINT, project_code VARCHAR(32))");
        jdbc.execute("INSERT INTO rule_execution_log VALUES (1,8,9,'P9'),(2,7,9,'P9'),(3,8,10,'P10'),(4,NULL,9,'P9')");
        var own = handler(scope(false));
        assertEquals(List.of(1L), jdbc.queryForList(own.filterSql("SELECT id FROM rule_execution_log ORDER BY id"), Long.class));
        assertEquals(Long.valueOf(1), jdbc.queryForObject(own.filterSql("SELECT COUNT(*) FROM rule_execution_log"), Long.class));
        assertTrue(jdbc.queryForList(own.filterSql("SELECT id FROM rule_execution_log WHERE id=2"), Long.class).isEmpty());
        assertEquals(List.of(1L, 2L, 4L), jdbc.queryForList(handler(scope(true)).filterSql("SELECT id FROM rule_execution_log ORDER BY id"), Long.class));
        assertFalse(scope(false).can("account:cross-record-view", 9L));
    }
    @Test
    public void approvalsAndOperationHistoryDoNotBecomeSharedThroughModulePermissions() throws Exception {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:approvals" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE governance_approval_request (id BIGINT PRIMARY KEY, actor_user_id BIGINT, resource_type VARCHAR(32), project_id BIGINT,resource_id BIGINT,action VARCHAR(16),draft_snapshot_json VARCHAR(300))");
        jdbc.execute("INSERT INTO governance_approval_request VALUES (1,8,'VARIABLE',9,10,'UPDATE','{}'),(2,7,'VARIABLE',9,10,'UPDATE','{}')");
        jdbc.execute("CREATE TABLE console_operation_log (id BIGINT,user_id BIGINT,module VARCHAR(32),target_type VARCHAR(32),target_id VARCHAR(32))");
        jdbc.execute("INSERT INTO console_operation_log VALUES (1,8,'account','ACCOUNT','8'),(2,7,'account','ACCOUNT','7')");
        createResourceTables(jdbc);
        jdbc.update("INSERT INTO rule_project(id,project_code,project_name) VALUES (9,'p9','项目9')");
        jdbc.update("INSERT INTO rule_variable(id,project_id,scope,var_code,var_label,var_type,var_source,built_in) VALUES(10,9,'PROJECT','amount','金额','NUMBER','INPUT',0)");
        jdbc.execute("CREATE ALIAS JSON_EXTRACT FOR 'com.hengshucredit.rule.server.security.ConsoleRecordIsolationTest.jsonPath'");
        jdbc.execute("CREATE ALIAS JSON_UNQUOTE FOR 'com.hengshucredit.rule.server.security.ConsoleRecordIsolationTest.unquote'");
        var own = handler(scope(false));
        assertEquals(List.of(1L), jdbc.queryForList(own.filterSql("SELECT id FROM governance_approval_request"), Long.class));
        assertEquals(List.of(1L), jdbc.queryForList(own.filterSql("SELECT id FROM console_operation_log"), Long.class));
    }

    @Test
    public void ledgerPageAuditIntersectsActorProjectAndPrivateArticleScope() throws Exception {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:ledgerVisits" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        createResourceTables(jdbc);
        jdbc.execute("CREATE TABLE console_operation_log (id BIGINT,user_id BIGINT,module VARCHAR(32),action VARCHAR(32),target_type VARCHAR(32),target_id VARCHAR(32),page_path VARCHAR(100))");
        jdbc.execute("CREATE TABLE rule_ledger_article (id BIGINT,deleted INT,scope VARCHAR(16),project_id BIGINT,owner_user_id BIGINT,draft_scope VARCHAR(16),draft_project_id BIGINT)");
        jdbc.execute("INSERT INTO rule_ledger_article VALUES (11,0,'PRIVATE',NULL,8,NULL,NULL),(12,0,'PRIVATE',NULL,7,NULL,NULL)");
        jdbc.execute("INSERT INTO console_operation_log VALUES (1,8,'ledger','PAGE_VIEW','LEDGER_PAGE',NULL,'/ledger'),"
                + "(2,7,'ledger','PAGE_VIEW','LEDGER_PAGE',NULL,'/ledger'),(3,8,'ledger','PAGE_VIEW','LEDGER_PROJECT','10','/ledger?projectId=10'),"
                + "(4,7,'ledger','PAGE_VIEW','LEDGER_PROJECT','9','/ledger?projectId=9'),(5,8,'ledger','PAGE_VIEW','LEDGER_ARTICLE','11','/ledger/articles/11'),"
                + "(6,7,'ledger','PAGE_VIEW','LEDGER_ARTICLE','12','/ledger/articles/12')");
        String query = "SELECT id FROM console_operation_log ORDER BY id";
        var own = handler(new ConsoleProjectAccess.Scope(8L, Set.of(9L), Set.of("account:audit", "ledger:view")));
        assertEquals(List.of(1L, 5L), jdbc.queryForList(own.filterSql(query), Long.class));
        var cross = handler(new ConsoleProjectAccess.Scope(8L, Set.of(9L), Set.of("account:audit", "ledger:view", "account:cross-record-view")));
        assertEquals(List.of(1L, 4L, 5L), jdbc.queryForList(cross.filterSql(query), Long.class));
        assertTrue(jdbc.queryForList(handler(scope(true)).filterSql(query), Long.class).isEmpty());
    }

    public static String jsonPath(String json, String path) {
        return com.alibaba.fastjson.JSON.parseObject(json).getString(path.substring(2));
    }
    public static String unquote(String text) { return text; }

    private static void createResourceTables(JdbcTemplate jdbc) throws Exception {
        @SuppressWarnings("unchecked") var tables = (Map<String, String>) ReflectionTestUtils.getField(ConsoleDataPermissionHandler.class, "RESOURCE_TABLES");
        var referencedTables = new java.util.HashSet<>(tables.values());
        referencedTables.addAll(List.of("rule_revision", "governed_resource", "rule_definition_version"));
        TestSchemaTables.create(jdbc, referencedTables);
    }
    @Test
    public void identityCannotBeInjectedByJsonAndSurvivesBackgroundPersistence() throws Exception {
        var builder = new Jackson2ObjectMapperBuilder();
        new JacksonConfig().localDateTimeCustomizer().customize(builder);
        var mapper = builder.build();
        RuleExecutionLog log = mapper.readValue("{\"actorUserId\":999,\"ruleCode\":\"test\"}", RuleExecutionLog.class);
        assertNull(log.getActorUserId());
        assertNull(mapper.readValue("{\"systemConstant\":true}", RuleVariable.class).getSystemConstant());
        assertNull(mapper.readValue("{\"builtIn\":true}", RuleVariable.class).getBuiltIn());
        var ownership = new ConsoleRecordOwnership();
        var current = new java.util.concurrent.atomic.AtomicReference<>(scope(false));
        ReflectionTestUtils.setField(ownership, "access", new ConsoleProjectAccess() {
            @Override public Scope current() { return current.get(); }
        });
        ownership.capture(log);
        assertEquals(Long.valueOf(8), log.getActorUserId());
        current.set(null);
        ownership.capture(log);
        assertEquals(Long.valueOf(8), log.getActorUserId());
        assertTrue(mapper.writeValueAsString(log).contains("\"actorUserId\":8"));
    }
}
