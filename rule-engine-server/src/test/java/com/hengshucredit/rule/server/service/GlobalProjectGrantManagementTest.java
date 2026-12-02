package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.hengshucredit.rule.model.dto.ProjectAuthSaveRequest;
import com.hengshucredit.rule.server.auth.CredentialCipher;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.auth.ProjectAuthProperties;
import com.hengshucredit.rule.server.config.MybatisPlusConfig;
import com.hengshucredit.rule.server.mapper.RuleAuthInstitutionMapper;
import com.hengshucredit.rule.server.mapper.RuleAuthProjectGrantMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectAuthMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectAuthTokenMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.sql.TestSchemaTables;
import org.junit.Before;
import org.junit.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.Assert.*;

public class GlobalProjectGrantManagementTest {
    private ProjectAuthService service;
    private JdbcTemplate db;
    private ConsoleProjectAccess.Scope administrator;

    @Before public void setUp() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        db = new JdbcTemplate(source);
        TestSchemaTables.create(db, List.of("rule_auth_project_grant", "rule_project_auth_token"));
        db.update("INSERT INTO rule_project(id,project_code,project_name,status) VALUES (10,'P','P',1),(20,'Q','Q',1),(30,'R','R',0)");
        db.update("INSERT INTO rule_auth_institution(id,institution_name) VALUES (1,'机构甲')");
        var config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(config);
        factory.setGlobalConfig(new GlobalConfig().setBanner(false).setMetaObjectHandler(new MybatisPlusConfig().metaObjectHandler()));
        var sessions = new SqlSessionTemplate(factory.getObject());
        var props = new ProjectAuthProperties();
        props.setActiveKeyId("test");
        props.setMasterKeys(Map.of("test", UUID.randomUUID().toString()));
        service = new ProjectAuthService(new CredentialCipher(props));
        register(config, sessions, "projectMapper", RuleProjectMapper.class);
        register(config, sessions, "authMapper", RuleProjectAuthMapper.class);
        register(config, sessions, "tokenMapper", RuleProjectAuthTokenMapper.class);
        register(config, sessions, "institutions", RuleAuthInstitutionMapper.class);
        register(config, sessions, "projectGrants", RuleAuthProjectGrantMapper.class);
        ReflectionTestUtils.setField(service, "consoleAccess", new ConsoleProjectAccess() {
            @Override public Scope current() { return administrator; }
        });
        administrator = new ConsoleProjectAccess.Scope(1L, Set.of(), Set.of("project-auth:grant"), true, true, Map.of());
    }

    private <T> void register(MybatisConfiguration config, SqlSessionTemplate sessions, String field, Class<T> type) {
        config.addMapper(type);
        ReflectionTestUtils.setField(service, field, sessions.getMapper(type));
    }

    private ProjectAuthSaveRequest form() {
        var form = new ProjectAuthSaveRequest();
        form.setInstitutionId(1L);
        form.setManagementProjectId(10L);
        form.setAuthType("API_KEY");
        form.setSecret("test-credential");
        return form;
    }

    private ProjectAuthSaveRequest grant(String mode, Long... ids) {
        var update = new ProjectAuthSaveRequest();
        update.setProjectAccessMode(mode);
        update.setAccessProjectIds(List.of(ids));
        return update;
    }

    private ProjectAuthContext caller(String header, String value) {
        var request = new MockHttpServletRequest("POST", "/api/rule/sync/execute/R");
        request.addHeader(header, value);
        return service.authenticate(request);
    }

    @Test public void existingBearerAndQueuedJobsRecheckLatestProjectGrants() {
        long id = service.createInstitutionAuth(form()).getId();
        var initial = caller("X-Rule-Api-Key", "test-credential");
        assertTrue(initial.canAccessResourceProject(null));
        assertFalse(initial.canAccessResourceProject(10L)); // Management ownership alone grants nothing.
        var bearer = service.issueToken(initial).getAccessToken();
        var dispatch = ExecutionDispatch.of(caller("Authorization", "Bearer " + bearer), "client", true, null);
        assertNull(service.queuedContext(10L, dispatch));

        service.updateAuth(null, id, grant("SELECTED", 10L, 20L, 10L));
        var selected = caller("Authorization", "Bearer " + bearer);
        assertEquals(Set.of(10L, 20L), selected.getAccessProjectIds());
        assertFalse(selected.isGlobalAccess());
        assertEquals(Long.valueOf(10L), service.queuedContext(10L, dispatch).getExecutionProjectId());
        assertEquals(List.of(10L, 20L), service.listInstitutionAuths().get(0).getAccessProjectIds());

        var metadataOnly = new ProjectAuthSaveRequest();
        metadataOnly.setAuthName("更新名称");
        assertEquals(List.of(10L, 20L), service.updateAuth(null, id, metadataOnly).getAccessProjectIds());

        service.updateAuth(null, id, grant("SELECTED", 20L));
        assertNull(service.queuedContext(10L, dispatch));
        assertNotNull(service.queuedContext(20L, dispatch));
        service.updateAuth(null, id, grant("ALL"));
        db.update("INSERT INTO rule_project(id,project_code,project_name,status) VALUES (40,'NEW','New project',1)");
        assertNotNull(service.queuedContext(40L, dispatch));
        assertNotNull(service.queuedContext(10L, dispatch));
        assertNull(service.queuedContext(30L, dispatch)); // Disabled project.
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM rule_auth_project_grant", Integer.class).intValue());
        service.updateAuth(null, id, grant("GLOBAL_ONLY"));
        assertNull(service.queuedContext(20L, dispatch));
        assertNotNull(service.queuedContext(0L, dispatch));
    }

    @Test public void limitedManagerCannotRevealDowngradeOrReplaceABroaderCredential() {
        long id = service.createInstitutionAuth(form()).getId();
        service.updateAuth(null, id, grant("SELECTED", 10L, 20L));
        administrator = new ConsoleProjectAccess.Scope(3L, Set.of(10L), Set.of("project-auth:grant"), false, true, Map.of());
        assertThrows(ConsoleAccessDeniedException.class, () -> service.getFullAuth(null, id));
        assertThrows(ConsoleAccessDeniedException.class, () -> service.updateAuth(null, id, grant("SELECTED", 10L)));
        assertThrows(ConsoleAccessDeniedException.class, () -> service.setAuthStatus(null, id, 0));
        assertThrows(ConsoleAccessDeniedException.class, () -> service.regenerateAuthSecret(null, id));
        var requested = form();
        requested.setProjectAccessMode("ALL");
        assertThrows(ConsoleAccessDeniedException.class, () -> service.createInstitutionAuth(requested));
        assertEquals(List.of(10L, 20L), service.listInstitutionAuths().get(0).getAccessProjectIds());
    }

    @Test public void malformedAndOrdinaryProjectGrantsAreRejected() {
        long id = service.createInstitutionAuth(form()).getId();
        assertThrows(IllegalArgumentException.class, () -> service.updateAuth(null, id, grant("SELECTED")));
        assertThrows(IllegalArgumentException.class, () -> service.updateAuth(null, id, grant("SELECTED", 30L, 999L)));
        assertThrows(IllegalArgumentException.class, () -> service.updateAuth(null, id, grant("ALL", 10L)));
        var ordinary = form();
        ordinary.setInstitutionId(null);
        ordinary.setManagementProjectId(null);
        ordinary.setSecret("other");
        ordinary.setProjectAccessMode("ALL");
        assertThrows(IllegalArgumentException.class, () -> service.createAuth(10L, ordinary));
        assertEquals("GLOBAL_ONLY", service.getFullAuth(null, id).getProjectAccessMode());
    }

    @Test public void staleCredentialCannotAcquireNewProjectsBetweenAuthenticationQueries() {
        long id = service.createInstitutionAuth(form()).getId();
        service.updateAuth(null, id, grant("SELECTED", 10L));
        var oldCredential = service.findAuthById(id);
        var replacement = grant("SELECTED", 20L);
        replacement.setSecret("rotated-credential");
        assertThrows(ConsoleAccessDeniedException.class, () -> service.updateAuth(null, id, replacement));
        administrator = new ConsoleProjectAccess.Scope(1L, Set.of(), Set.of("project-auth:grant", "institution-auth:rotate"), true, true, Map.of());
        service.updateAuth(null, id, replacement);
        assertFalse(service.mayExecuteInProject(oldCredential, 20L));
        assertNull(caller("X-Rule-Api-Key", "test-credential"));
        assertTrue(caller("X-Rule-Api-Key", "rotated-credential").canAccessResourceProject(20L));

        db.update("DELETE FROM rule_project WHERE id=20");
        var afterDelete = caller("X-Rule-Api-Key", "rotated-credential");
        assertTrue(afterDelete.canAccessResourceProject(0L));
        assertFalse(afterDelete.canAccessResourceProject(20L));
        assertTrue(afterDelete.getAccessProjectIds().isEmpty());
    }
}
