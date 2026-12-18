package com.hengshucredit.rule.server.security;

import com.hengshucredit.rule.server.sql.TestSchemaTables;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.server.mapper.RuleVariableMapper;
import com.hengshucredit.rule.server.mapper.ConsoleUserProjectMapper;
import com.hengshucredit.rule.server.mapper.RuleVariableOptionMapper;
import org.apache.ibatis.logging.nologging.NoLoggingImpl;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.junit.*;
import java.util.*;
import static org.junit.Assert.*;

public class ConsoleProjectIsolationTest {
    private JdbcTemplate jdbc;
    private RuleVariableMapper variables;
    private RuleVariableOptionMapper options;
    private ConsoleDataPermissionHandler policy;
    private ConsoleProjectAccess access;
    private SqlSessionTemplate sessions;
    private ConsoleProjectAccess.Scope scope;

    @Before public void setup() throws Exception {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:project" + UUID.randomUUID().toString().replace("-", "") + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        TestSchemaTables.create(jdbc, List.of("rule_project", "rule_variable", "rule_variable_option", "governed_resource", "governed_resource_version",
                "rule_definition", "rule_definition_ref", "rule_revision", "governance_approval_request", "rule_regression_evidence", "rule_regression_evidence_latest"));
        jdbc.update("INSERT INTO rule_project(id,project_code,project_name) VALUES (1,'A','Project A'),(2,'B','Project B')");
        jdbc.update("INSERT INTO rule_variable(id,project_id,scope,var_code,var_label,var_type,var_source) VALUES (10,0,'GLOBAL','global','Global','STRING','INPUT'),(11,1,'PROJECT','a','A','STRING','INPUT'),(12,2,'PROJECT','b','B','STRING','INPUT')");
        jdbc.update("UPDATE rule_variable SET built_in=0");
        jdbc.update("INSERT INTO rule_variable_option(id,variable_id,option_value,option_label) VALUES (1,11,'a','A'),(2,12,'b','B')");
        access = new ConsoleProjectAccess() { @Override public Scope current() { return scope; } };
        policy = new ConsoleDataPermissionHandler(access);
        var plugins = new MybatisPlusInterceptor();
        plugins.addInnerInterceptor(new ConsoleDataWriteInterceptor(access, policy, jdbc));
        plugins.addInnerInterceptor(new ConsoleDataPermissionInterceptor(policy));
        plugins.addInnerInterceptor(new PaginationInnerInterceptor(com.baomidou.mybatisplus.annotation.DbType.H2));
        var config = new MybatisConfiguration(); config.setMapUnderscoreToCamelCase(true); config.setLogImpl(NoLoggingImpl.class);
        var factory = new MybatisSqlSessionFactoryBean(); factory.setDataSource(dataSource); factory.setConfiguration(config);
        factory.setGlobalConfig(new GlobalConfig().setBanner(false).setMetaObjectHandler(new com.hengshucredit.rule.server.config.MybatisPlusConfig().metaObjectHandler())); factory.setPlugins(plugins);
        var sf = factory.getObject(); config.addMapper(RuleVariableMapper.class); config.addMapper(RuleVariableOptionMapper.class);
        config.addMapper(com.hengshucredit.rule.server.mapper.GovernedResourceMapper.class);
        config.addMapper(com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper.class);
        config.addMapper(com.hengshucredit.rule.server.mapper.RuleRegressionEvidenceMapper.class);
        config.addMapper(ConsoleUserProjectMapper.class);
        sessions = new SqlSessionTemplate(sf); variables = sessions.getMapper(RuleVariableMapper.class); options = sessions.getMapper(RuleVariableOptionMapper.class);
    }
    @After public void cleanup() { if (jdbc != null) jdbc.execute("SHUTDOWN"); }

    @Test public void sftpDirectoryLabelsRespectProjectOverridesAndDoNotGrantBusinessAccess() {
        var projects = sessions.getMapper(ConsoleUserProjectMapper.class);
        String read = "builtin-sftp:download";
        permissions(false, Set.of(1L), false, Set.of(), Map.of(1L, Map.of(read, "ALLOW"), 2L, Map.of(read, "ALLOW")));
        var page = projects.browseOptions(new Page<>(1, 50), null, null, null, 1);
        assertEquals(1, page.getTotal());
        assertEquals(List.of(1L), page.getRecords().stream().map(ConsoleUserProjectMapper.ProjectOption::id).toList());
        assertEquals("Project A", projects.browseOption(1L).projectName());
        assertNull(projects.browseOption(2L));
        assertFalse(scope.can("project:view", 1L));
        assertTrue(visibleIds().isEmpty());
        permissions(true, Set.of(), false, Set.of(read), Map.of(1L, Map.of(read, "DENY")));
        assertNull(projects.browseOption(1L));
        assertEquals("Project B", projects.browseOption(2L).projectName());
    }

    @Test public void storedOriginSeparatesSeededFieldsConstantsAndUnclassifiedLegacyGlobalRows() {
        jdbc.update("UPDATE rule_variable SET built_in=1 WHERE id=10");
        jdbc.update("INSERT INTO rule_variable(id,project_id,scope,var_code,var_label,var_type,var_source,built_in) VALUES "
                + "(13,0,'GLOBAL','legacy','历史未知','STRING','INPUT',NULL),"
                + "(14,0,'GLOBAL','c','常量','STRING','CONSTANT',1)");
        permissions(true, Set.of(), true, Set.of("variable:view"), Map.of());
        assertEquals(Set.of(11L,12L), visibleIds());
        permissions(false, Set.of(), true, Set.of("builtin-variable:view"), Map.of());
        assertEquals(Set.of(10L), visibleIds());
        permissions(false, Set.of(), true, Set.of("builtin-constant:view"), Map.of());
        assertEquals(Set.of(14L), visibleIds());
        permissions(false, Set.of(), true, Set.of("builtin-variable:view","variable:view"), Map.of());
        assertEquals(Set.of(10L,13L), visibleIds());
        var spoofed = com.alibaba.fastjson.JSON.parseObject("{\"builtIn\":false,\"varSource\":\"INPUT\"}");
        assertEquals(List.of("builtin-constant","builtin-variable"),BuiltinPermissionCatalog.rowModules(jdbc,"VARIABLE",14L,spoofed));
        assertEquals(List.of("variable","builtin-variable"),BuiltinPermissionCatalog.rowModules(jdbc,"VARIABLE",13L,spoofed));
    }

    @Test public void regressionReportsRequireBothRuleAndExecutionProjectVisibility() {
        jdbc.update("INSERT INTO rule_definition(id,project_id,scope,rule_code,rule_name,model_type) VALUES (21,1,'PROJECT','RA','RA','SCRIPT'),(22,2,'PROJECT','RB','RB','SCRIPT'),(23,0,'GLOBAL','RG','RG','SCRIPT')");
        for (long id : new long[]{21,22,23}) jdbc.update("INSERT INTO rule_revision(id,definition_id,revision_no,state,model_json,create_by,update_by,actor_user_id) VALUES(?,?,1,'DRAFT','{}','owner','owner',7)", id, id);
        for (long[] row : List.of(new long[]{31,21,1}, new long[]{32,22,2}, new long[]{33,23,2}, new long[]{34,23,0})) {
            jdbc.update("INSERT INTO rule_regression_evidence(id,definition_id,scenario_id,scenario_name,revision_id,project_id,scenario_digest,eligible,state,create_time) VALUES (?,?,?,?,?,?,'digest',1,'RUNNING',CURRENT_TIMESTAMP)", row[0], row[1], row[0], "case" + row[0], row[1], row[2]);
            jdbc.update("INSERT INTO rule_regression_evidence_latest(definition_id,revision_id,scenario_id,evidence_id) VALUES (?,?,?,?)", row[1], row[1], row[0], row[0]);
        }
        permissions(false, Set.of(1L), true, Set.of("rule:view", "rule:edit"), Map.of());
        var reports = sessions.getMapper(com.hengshucredit.rule.server.mapper.RuleRegressionEvidenceMapper.class);
        Assert.assertEquals(Set.of(31L,34L), reports.selectList(null).stream().map(com.hengshucredit.rule.model.entity.RuleRegressionEvidence::getId).collect(java.util.stream.Collectors.toSet()));
        Assert.assertEquals(List.of(34L), reports.latestByCase(23L,23L).stream().map(com.hengshucredit.rule.model.entity.RuleRegressionEvidence::getId).toList());
        var forbidden = new com.hengshucredit.rule.model.entity.RuleRegressionEvidence();
        forbidden.setDefinitionId(23L); forbidden.setProjectId(2L);
        forbidden.setScenarioId(99L); forbidden.setScenarioName("forbidden"); forbidden.setRevisionId(23L);
        forbidden.setScenarioDigest("digest"); forbidden.setEligible(1); forbidden.setState("RUNNING"); forbidden.setCreateTime(java.time.LocalDateTime.now());
        Throwable failure = Assert.assertThrows(RuntimeException.class, () -> reports.insert(forbidden));
        while (failure.getCause() != null) failure = failure.getCause();
        Assert.assertTrue(failure instanceof ConsoleAccessDeniedException);
        Assert.assertEquals(Integer.valueOf(4), jdbc.queryForObject("SELECT COUNT(*) FROM rule_regression_evidence", Integer.class));
    }
    private Set<Long> visibleIds() { return variables.selectList(null).stream().map(RuleVariable::getId).collect(java.util.stream.Collectors.toSet()); }
    private void permissions(boolean all, Set<Long> ids, boolean globalEditable, Set<String> defaults, Map<Long, Map<String, String>> overrides) {
        scope = new ConsoleProjectAccess.Scope(7L, ids, defaults, all, globalEditable, overrides);
    }

    @Test public void defaultsApplyToEveryProjectUnlessOverridden() {
        permissions(true, Set.of(), true, Set.of("variable:view"), Map.of());
        assertEquals(Set.of(10L,11L,12L), visibleIds());
        permissions(true, Set.of(), true, Set.of("variable:view"), Map.of(2L, Map.of("variable:view", "DENY")));
        assertEquals(Set.of(10L,11L), visibleIds());
        assertNull(variables.selectById(12L));
    }
    @Test public void selectedEmptyMeansOnlyGlobalAndNoModuleMeansNoGlobal() {
        permissions(false, Set.of(), true, Set.of("variable:view"), Map.of());
        assertEquals(Set.of(10L), visibleIds());
        permissions(true, Set.of(), true, Set.of(), Map.of());
        assertTrue(visibleIds().isEmpty());
    }

    @Test public void globalVisibilityIsIndependentOfSelectedProjectsAndGlobalEditFlag() {
        jdbc.update("UPDATE rule_variable SET built_in=0 WHERE id=10");
        var grants = Set.of("variable:view", "variable:edit", "account:password-change");
        scope = new ConsoleProjectAccess.Scope(7L, Set.of(1L), grants, false, false, true, Map.of());
        assertEquals(Set.of(11L), visibleIds());
        assertFalse(scope.can("variable:edit", null));
        assertTrue(scope.can("account:password-change"));
        assertThrows(ConsoleAccessDeniedException.class, access::requireGlobalEditable);
        assertThrows(ConsoleAccessDeniedException.class, () -> access.requireScope("GLOBAL", 0L));
        assertEquals(0, variables.deleteById(10L));
        var assigned = variables.selectById(11L);
        assigned.setVarLabel("编辑授权项目");
        assertEquals(1, variables.updateById(assigned));

        scope = new ConsoleProjectAccess.Scope(7L, Set.of(), grants, true, false, true, Map.of());
        assertEquals(Set.of(11L,12L), visibleIds());
        scope = new ConsoleProjectAccess.Scope(7L, Set.of(), grants, false, false, true, Map.of());
        assertTrue(visibleIds().isEmpty());
        assertFalse(scope.availablePermissions().contains("variable:view"));
        scope = new ConsoleProjectAccess.Scope(7L, Set.of(1L), grants, false, true, false, Map.of());
        assertEquals(Set.of(10L,11L), visibleIds());
        assertFalse(scope.can("variable:edit", 0L));
    }

    @Test public void exportChecksModuleDownloadAgainstEachRowsActualSourceAndProject() {
        jdbc.update("UPDATE rule_variable SET built_in=1 WHERE id=10");
        var resources = new ConsoleResourceAccess(access, policy, jdbc);
        var read = Set.of("transfer:export", "variable:view", "builtin-variable:view", "variable:download");
        scope = new ConsoleProjectAccess.Scope(7L, Set.of(1L), read, false, true, false, Map.of());
        resources.requireExport("VARIABLE", 11L);
        assertThrows(ConsoleAccessDeniedException.class, () -> resources.requireExport("VARIABLE", 12L));
        assertThrows(ConsoleAccessDeniedException.class, () -> resources.requireExport("VARIABLE", 10L));
        scope = new ConsoleProjectAccess.Scope(7L, Set.of(1L), Set.of("transfer:export", "variable:view", "builtin-variable:view",
                "builtin-variable:download"), false, true, false, Map.of());
        resources.requireExport("VARIABLE", 10L);
        assertThrows(ConsoleAccessDeniedException.class, () -> resources.requireExport("VARIABLE", 11L));
        scope = new ConsoleProjectAccess.Scope(7L, Set.of(1L), read, false, true, true, Map.of(1L,Map.of("transfer:export","DENY")));
        assertThrows(ConsoleAccessDeniedException.class, () -> resources.requireExport("VARIABLE", 11L));
    }
    @Test public void projectAllowDoesNotGrantGlobalOrOtherProjects() {
        permissions(true, Set.of(), true, Set.of(), Map.of(1L, Map.of("variable:view", "ALLOW")));
        assertEquals(Set.of(11L), visibleIds());
        assertTrue(scope.availablePermissions().contains("variable:view"));
        assertFalse(scope.globalCan("variable:view"));
    }
    @Test public void paginationTotalsAndChildIdsCannotEscapeSelectedProject() {
        permissions(false, Set.of(1L), true, Set.of("variable:view"), Map.of(2L, Map.of("variable:view", "ALLOW")));
        var page = variables.selectPage(new Page<>(1,1), null);
        assertEquals(2L, page.getTotal());
        assertNull(variables.selectById(12L));
        assertEquals(1, options.selectList(null).size());
        assertNull(options.selectById(2L));
    }
    @Test public void projectReadOnlyBlocksDirectWriteAndDelete() {
        permissions(true, Set.of(), true, Set.of("variable:view", "variable:edit"), Map.of(2L, Map.of("variable:edit", "DENY")));
        var b = variables.selectById(12L); b.setVarLabel("forbidden");
        assertThrows(RuntimeException.class, () -> variables.updateById(b));
        assertEquals(0, variables.deleteById(12L));
        assertEquals("B", jdbc.queryForObject("SELECT var_label FROM rule_variable WHERE id=12", String.class));
        var a = variables.selectById(11L); a.setVarLabel("allowed"); assertEquals(1,variables.updateById(a));
    }
    @Test public void systemConstantsStayReadOnlyForFieldAdministratorsAndCannotBeForgedOnInsert() {
        jdbc.update("UPDATE rule_variable SET system_constant=1 WHERE id=10");
        permissions(true, Set.of(), true, Set.of("variable:view", "variable:edit", "builtin-variable:view","builtin-variable:edit","constant:view","constant:edit"), Map.of());
        var system = variables.selectById(10L);
        assertTrue(system.getSystemConstant());
        var boundary = new ConsoleResourceAccess(access, policy, jdbc);
        assertThrows(IllegalArgumentException.class, () -> boundary.draftProject("VARIABLE", 10L, "{\"scope\":\"GLOBAL\",\"systemConstant\":false}"));
        system.setSystemConstant(false); system.setVarCode("renamed"); system.setVarLabel("changed");
        assertThrows(RuntimeException.class, () -> variables.updateById(system));
        assertEquals(0, variables.deleteById(10L));
        assertEquals("global", jdbc.queryForObject("SELECT var_code FROM rule_variable WHERE id=10", String.class));
        var custom = new RuleVariable(); custom.setScope("GLOBAL"); custom.setProjectId(0L);
        custom.setVarCode("USER_CONSTANT"); custom.setVarLabel("User constant"); custom.setVarSource("CONSTANT"); custom.setVarType("NUMBER"); custom.setDefaultValue("1"); custom.setSystemConstant(true);
        assertEquals(1, variables.insert(custom));
        assertFalse(variables.selectById(custom.getId()).getSystemConstant());
        custom.setVarLabel("Edited user constant"); custom.setSystemConstant(false);
        assertEquals(1, variables.updateById(custom));
        assertEquals(1, variables.deleteById(custom.getId()));
    }
    @Test public void globalReadOnlyDoesNotDisableProjectEditing() {
        permissions(true, Set.of(), false, Set.of("variable:view", "variable:edit"), Map.of());
        var global = variables.selectById(10L); global.setVarLabel("forbidden");
        assertThrows(RuntimeException.class, () -> variables.updateById(global));
        var a = variables.selectById(11L); a.setVarLabel("allowed"); assertEquals(1,variables.updateById(a));
        assertEquals("Global", jdbc.queryForObject("SELECT var_label FROM rule_variable WHERE id=10", String.class));
    }
    @Test public void movingGlobalResourceIntoUnauthorizedProjectIsRejected() {
        permissions(false, Set.of(1L), true, Set.of("variable:view", "variable:edit"), Map.of());
        var global = variables.selectById(10L); global.setScope("PROJECT"); global.setProjectId(2L);
        assertThrows(RuntimeException.class, () -> variables.updateById(global));
        assertEquals("GLOBAL", jdbc.queryForObject("SELECT scope FROM rule_variable WHERE id=10", String.class));
    }
    @Test public void jdbcCteStatisticsUseSameScope() {
        permissions(false, Set.of(1L), true, Set.of("variable:view"), Map.of());
        String sql = policy.filterSql("WITH visible AS (SELECT id FROM rule_variable) SELECT COUNT(*) FROM visible");
        assertEquals(Long.valueOf(2), jdbc.queryForObject(sql,Long.class));
    }
    @Test public void httpTargetChecksProjectActionBeforeExecutingTheController() {
        permissions(true, Set.of(), false, Set.of("variable:view", "variable:edit"), Map.of(2L, Map.of("variable:edit", "DENY")));
        var guard = new ConsoleTargetAuthorization(access, new ConsoleResourceAccess(access, policy, jdbc));
        var request = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/rule/variable/12/test");
        request.setAttribute(org.springframework.web.servlet.HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.of("variableId", "12"));
        request.setAttribute(ConsolePermissionInterceptor.AUTHORIZED_PERMISSION, "variable:edit");
        assertThrows(ConsoleAccessDeniedException.class, () -> guard.preHandle(request, new org.springframework.mock.web.MockHttpServletResponse(), null));
        request.setAttribute(org.springframework.web.servlet.HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.of("variableId", "11"));
        assertTrue(guard.preHandle(request, new org.springframework.mock.web.MockHttpServletResponse(), null));
    }
    @Test public void unauthorizedDetailIdIsRejectedEvenWhenModuleMenuIsAllowed() {
        permissions(false, Set.of(1L), true, Set.of("variable:view"), Map.of());
        var guard = new ConsoleTargetAuthorization(access, new ConsoleResourceAccess(access, policy, jdbc));
        var request = new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/rule/variable/12");
        request.setAttribute(org.springframework.web.servlet.HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.of("id", "12"));
        request.setAttribute(ConsolePermissionInterceptor.AUTHORIZED_PERMISSION, "variable:view");
        assertThrows(ConsoleAccessDeniedException.class, () -> guard.preHandle(request, new org.springframework.mock.web.MockHttpServletResponse(), null));
    }
    @Test public void logVisibilityUsesStableProjectIdNotMutableCode() {
        jdbc.execute("CREATE TABLE rule_execution_log(id BIGINT, execution_project_id BIGINT, project_code VARCHAR(64), create_time DATETIME, actor_user_id BIGINT DEFAULT 7)");
        jdbc.update("INSERT INTO rule_execution_log(id,execution_project_id,project_code,create_time) VALUES(1,1,'Old-A',CURRENT_TIMESTAMP),(2,2,'A',CURRENT_TIMESTAMP),(3,NULL,'A',CURRENT_TIMESTAMP),(4,NULL,NULL,CURRENT_TIMESTAMP)");
        permissions(false, Set.of(1L), true, Set.of("log:view"), Map.of());
        assertEquals(List.of(1L,4L), jdbc.queryForList(policy.filterSql("SELECT id FROM rule_execution_log ORDER BY id"),Long.class));
    }
    @Test public void fieldEditorCanValidateProjectMembershipWithoutReadingProjectConfiguration() {
        jdbc.update("INSERT INTO governed_resource(id,resource_type,resource_id,project_id,effective_version_id,effective_version_no,effective_status) VALUES(100,'PROJECT',1,1,101,1,'ACTIVE')");
        jdbc.update("INSERT INTO governed_resource_version(id,governed_resource_id,resource_type,resource_id,version_no,snapshot_json,snapshot_digest,effective_status) VALUES(101,100,'PROJECT',1,1,'{\"description\":\"private project configuration\"}',?,'ACTIVE')", "a".repeat(64));
        permissions(false, Set.of(1L), true, Set.of("variable:view", "variable:edit"), Map.of());
        var resources = sessions.getMapper(com.hengshucredit.rule.server.mapper.GovernedResourceMapper.class);
        var versions = sessions.getMapper(com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper.class);
        var dependencies = new com.hengshucredit.rule.server.governance.GovernanceDependencyService();
        org.springframework.test.util.ReflectionTestUtils.setField(dependencies, "resourceMapper", resources);
        org.springframework.test.util.ReflectionTestUtils.setField(dependencies, "versionMapper", versions);
        org.springframework.test.util.ReflectionTestUtils.setField(dependencies, "consoleProjects", access);
        var report = dependencies.preflight("VARIABLE", 11L, List.of(new com.hengshucredit.rule.server.governance.ResourceDependencyRef(
                "PROJECT", 1L, "PROJECT", "$.projectId", "REFERENCE", true)), List.of());
        assertTrue(report.errors().toString(), report.valid());
        assertNull(versions.selectById(101L));
        assertFalse(com.alibaba.fastjson.JSON.toJSONString(report).contains("private project configuration"));
    }
    @Test public void readOnlyUserCanInitializeLegacyVersionMetadataWithoutEditingContent() {
        permissions(true, Set.of(), false, Set.of("variable:view"), Map.of());
        var adapter = com.hengshucredit.rule.server.governance.GovernedResourceAdapter.class.cast(java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{com.hengshucredit.rule.server.governance.GovernedResourceAdapter.class}, (target, method, args) -> switch (method.getName()) {
                    case "resourceType" -> "VARIABLE";
                    case "loadEffective" -> com.hengshucredit.rule.server.governance.ResourceSnapshot.ofJson("{\"id\":10,\"scope\":\"GLOBAL\",\"projectId\":0}");
                    default -> throw new UnsupportedOperationException(method.getName());
                }));
        var bootstrap = new com.hengshucredit.rule.server.governance.GovernanceResourceBootstrapService();
        org.springframework.test.util.ReflectionTestUtils.setField(bootstrap, "resourceMapper", sessions.getMapper(com.hengshucredit.rule.server.mapper.GovernedResourceMapper.class));
        org.springframework.test.util.ReflectionTestUtils.setField(bootstrap, "versionMapper", sessions.getMapper(com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper.class));
        org.springframework.test.util.ReflectionTestUtils.setField(bootstrap, "adapterRegistry", new com.hengshucredit.rule.server.governance.GovernedResourceAdapterRegistry(List.of(adapter)));
        var result = bootstrap.ensure("VARIABLE", 10L);
        assertNotNull(result.getEffectiveVersionId());
        assertEquals(result.getEffectiveVersionId(), jdbc.queryForObject("SELECT effective_version_id FROM governed_resource WHERE resource_type='VARIABLE' AND resource_id=10", Long.class));
        assertEquals("Global", jdbc.queryForObject("SELECT var_label FROM rule_variable WHERE id=10", String.class));
    }
}
