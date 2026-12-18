package com.hengshucredit.rule.server.security;

import com.hengshucredit.rule.server.common.PlatformResponseAdvice;
import org.junit.Test;
import com.hengshucredit.rule.server.common.GlobalExceptionHandler;
import com.hengshucredit.rule.server.consolelogin.ConsoleAdministratorMerge;
import com.hengshucredit.rule.server.consolelogin.ConsoleAdministratorRecovery;
import com.hengshucredit.rule.server.consolelogin.DatabaseConsoleAccountService;
import com.hengshucredit.rule.server.mapper.ConsoleUserMapper;
import com.hengshucredit.rule.server.sftp.EngineSftpAccounts;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import java.util.concurrent.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.junit.Assert.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

public class ConsoleBootstrapFlowTest {
    @Test public void onlyLatestSessionSurvivesActivationAndLaterLogins() throws Exception {
        try (var f = new ConsoleAccountSecurityTest.Fixture()) {
            f.initialize();
            f.user("alice");
            var mvc = MockMvcBuilders.standaloneSetup(f.controller()).setControllerAdvice(new PlatformResponseAdvice()).build();
            var first = signIn(mvc, "admin", "AdminPass123!");
            var second = signIn(mvc, "admin", "AdminPass123!");
            var alice = signIn(mvc, "alice", "OldPass123!");
            assertEquals(200, mvc.perform(get("/api/auth/console/me").session(first)).andReturn().getResponse().getStatus());

            var settings = new com.hengshucredit.rule.server.system.SystemSettingsService(f.jdbc, null, f.props,
                    new org.springframework.core.env.StandardEnvironment(), null);
            settings.persist(com.hengshucredit.rule.server.governance.ResourceSnapshot.ofJson(
                    "{\"id\":3,\"configVersion\":0,\"singleSessionEnabled\":true}"), "reviewer");
            assertEquals(401, mvc.perform(get("/api/auth/console/me").session(first)).andReturn().getResponse().getStatus());
            assertFalse(f.login.authenticate("admin", "wrong").authenticated());
            assertEquals(200, mvc.perform(get("/api/auth/console/me").session(second)).andReturn().getResponse().getStatus());
            var third = signIn(mvc, "admin", "AdminPass123!");

            settings.persist(com.hengshucredit.rule.server.governance.ResourceSnapshot.ofJson(
                    "{\"id\":3,\"configVersion\":1,\"singleSessionEnabled\":false}"), "reviewer");
            var fourth = signIn(mvc, "admin", "AdminPass123!");
            assertEquals(401, mvc.perform(get("/api/auth/console/profile").session(second)).andReturn().getResponse().getStatus());
            for (var live : List.of(third, fourth, alice)) {
                assertEquals(200, mvc.perform(get("/api/auth/console/me").session(live)).andReturn().getResponse().getStatus());
            }
        }
    }

    @Test public void concurrentSuccessfulLoginsLeaveExactlyOneValidSequence() throws Exception {
        try (var f = new ConsoleAccountSecurityTest.Fixture()) {
            var owner = f.initialize();
            f.jdbc.update("UPDATE rule_system_setting SET config_json=? WHERE id=3", "{\"singleSessionEnabled\":true}");
            var pool = Executors.newFixedThreadPool(2);
            var start = new CountDownLatch(1);
            Callable<Long> signIn = () -> {
                start.await();
                return f.login.authenticate("admin", "AdminPass123!").sessionRange().latestSequence();
            };
            try {
                var a = pool.submit(signIn);
                var b = pool.submit(signIn);
                start.countDown();
                long first = a.get(20, TimeUnit.SECONDS), second = b.get(20, TimeUnit.SECONDS);
                assertNotEquals(first, second);
                var current = f.login.currentUser(owner.userId()).sessionRange();
                assertEquals(Math.max(first, second), current.minimumSequence());
                assertEquals(current.latestSequence(), current.minimumSequence());
            } finally { pool.shutdownNow(); }
        }
    }

    private static org.springframework.mock.web.MockHttpSession signIn(org.springframework.test.web.servlet.MockMvc mvc,
                                                                        String user, String password) throws Exception {
        var result = mvc.perform(post("/api/auth/console/login").contentType("application/json")
                .content(com.hengshucredit.rule.server.artifact.CanonicalJson.write(
                        java.util.Map.of("username", user, "password", password)))).andReturn();
        assertEquals(result.getResponse().getContentAsString(), 200, result.getResponse().getStatus());
        return (org.springframework.mock.web.MockHttpSession) result.getRequest().getSession(false);
    }

    @Test public void loginActivityPreservesLegacyTimeAndNeverMovesBackward() throws Exception {
        try (var f = new ConsoleAccountSecurityTest.Fixture()) {
            f.login.initializeAdministrator("owner", "管理员", "InitialOwner123!");
            Long id = f.jdbc.queryForObject("SELECT id FROM console_user WHERE username='owner'", Long.class);
            var legacy = java.time.LocalDateTime.of(2020, 1, 1, 0, 0);
            f.jdbc.update("UPDATE console_user SET last_login_time=? WHERE id=?", legacy, id);
            assertEquals(legacy, f.accounts.listUsers().get(0).getLastLoginTime());

            assertFalse(f.login.authenticate("owner", "wrong").authenticated());
            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM console_user_login_activity", Integer.class).intValue());
            assertTrue(f.login.authenticate("owner", "InitialOwner123!").authenticated());
            var successful = f.accounts.getUser(id).getLastLoginTime();
            assertTrue(successful.isAfter(legacy));
            f.sessions.getMapper(ConsoleUserMapper.class).recordLoginTime(id, legacy);
            assertEquals(successful, f.accounts.listUsers().get(0).getLastLoginTime());
            assertEquals(legacy, f.jdbc.queryForObject("SELECT last_login_time FROM console_user WHERE id=?", java.time.LocalDateTime.class, id));
            assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM console_security_audit_log WHERE user_id=? AND action='LOGIN_SUCCESS'", Integer.class, id).intValue());
        }
    }

    @Test public void firstAdministratorRegistersWithoutMailOrEnvironmentCredentials() throws Exception {
        try (var f = new ConsoleAccountSecurityTest.Fixture()) {
            f.props.setRegistrationEnabled(false);
            var mvc = MockMvcBuilders.standaloneSetup(f.controller()).setControllerAdvice(new PlatformResponseAdvice()).build();
            var response = mvc.perform(post("/api/auth/console/initialize").contentType("application/json")
                    .content("{\"username\":\"owner\",\"displayName\":\"系统管理员\",\"password\":\"InitialOwner123!\"}"))
                    .andReturn().getResponse();
            assertEquals(response.getContentAsString(), 200, response.getStatus());
            Long id = f.sessions.getMapper(ConsoleUserMapper.class).administratorUserId();
            assertDefaultSftp(f, id);
            var login = f.login.authenticate("owner", "InitialOwner123!");
            assertTrue(login.authenticated());
            assertTrue(login.roleCodes().contains("SUPER_ADMIN"));
            assertTrue(login.permissions().contains("account:manage"));
            assertTrue(login.permissions().containsAll(List.of("builtin-sftp:download", "builtin-sftp:upload")));
            assertFalse(f.login.initializationRequired());
            assertFalse(f.login.authenticate("admin", "AdminPass123!").authenticated());
        }
    }

    private static void assertDefaultSftp(ConsoleAccountSecurityTest.Fixture f, long id) {
        var sftp = new EngineSftpAccounts(f.jdbc);
        assertEquals(EngineSftpAccounts.AuthMode.CONSOLE_PASSWORD, sftp.authMode(id));
        var account = f.jdbc.queryForMap("SELECT * FROM engine_sftp_account WHERE account_id=?", id);
        assertEquals("READ_WRITE", account.get("access_mode"));
        assertFalse(((String) account.get("auth_revision")).isBlank());
        assertNull(account.get("password_hash"));
        assertNull(account.get("key_fingerprint"));
    }

    @Test public void sftpFailureRollsBackAdministratorAndAllowsRetry() throws Exception {
        try (var f = new ConsoleAccountSecurityTest.Fixture()) {
            f.jdbc.execute("ALTER TABLE engine_sftp_account ADD CONSTRAINT reject_default CHECK(auth_mode<>'CONSOLE_PASSWORD')");
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                    () -> f.login.initializeAdministrator("owner", "管理员", "InitialOwner123!"));
            assertTrue(f.login.initializationRequired());
            assertEquals(Integer.valueOf(0), f.jdbc.queryForObject("SELECT COUNT(*) FROM console_user_role", Integer.class));
            f.jdbc.execute("ALTER TABLE engine_sftp_account DROP CONSTRAINT reject_default");
            assertDefaultSftp(f, f.initialize().userId());
        }
    }

    @Test public void upgradeProvisionsOnlyTheMissingBootstrapAccountOnce() throws Exception {
        try (var f = new ConsoleAccountSecurityTest.Fixture(); var connection = f.jdbc.getDataSource().getConnection()) {
            f.login.initializeAdministrator("owner", "管理员", "InitialOwner123!");
            var owner = f.sessions.getMapper(ConsoleUserMapper.class).administratorUserId();
            var ordinary = f.user("admin");
            // 模拟旧版已完成授权升级、首次注册却未开通 SFTP 的数据库。
            f.jdbc.update("UPDATE console_security_lock SET permission_catalog_version=1 WHERE id=1");
            f.jdbc.update("DELETE FROM engine_sftp_account WHERE account_id=?", owner);
            f.jdbc.execute("ALTER TABLE console_security_lock ADD CONSTRAINT reject_upgrade CHECK(permission_catalog_version=1)");
            assertThrows(java.sql.SQLException.class, () -> ConsoleAdministratorMerge.upgradeAuthorization(connection));
            var sftp = new EngineSftpAccounts(f.jdbc);
            assertNull(sftp.authMode(owner));
            f.jdbc.execute("ALTER TABLE console_security_lock DROP CONSTRAINT reject_upgrade");
            ConsoleAdministratorMerge.upgradeAuthorization(connection);
            assertDefaultSftp(f, owner);
            assertNull(sftp.authMode(ordinary.getId()));
            var before = f.jdbc.queryForMap("SELECT * FROM engine_sftp_account WHERE account_id=?", owner);
            ConsoleAdministratorMerge.upgradeAuthorization(connection);
            assertEquals(before, f.jdbc.queryForMap("SELECT * FROM engine_sftp_account WHERE account_id=?", owner));
            sftp.configure(owner, null, true);
            ConsoleAdministratorMerge.upgradeAuthorization(connection);
            assertTrue(f.login.authenticate("owner", "InitialOwner123!").authenticated());
            assertNull(sftp.authMode(owner));
        }
    }

    @Test public void upgradeSkipsAnAccountWithoutEvidenceOfFirstRegistration() throws Exception {
        try (var f = new ConsoleAccountSecurityTest.Fixture(); var connection = f.jdbc.getDataSource().getConnection()) {
            long id = f.initialize().userId();
            f.jdbc.update("DELETE FROM engine_sftp_account WHERE account_id=?", id);
            f.jdbc.update("DELETE FROM console_security_audit_log WHERE action='INITIALIZE_SUPER_ADMIN'");
            ConsoleAdministratorMerge.upgradeAuthorization(connection);
            assertNull(new EngineSftpAccounts(f.jdbc).authMode(id));
        }
    }

    @Test public void upgradePreservesSuspensionAndIndependentCredentials() throws Exception {
        try (var f = new ConsoleAccountSecurityTest.Fixture(); var connection = f.jdbc.getDataSource().getConnection()) {
            long id = f.initialize().userId();
            var sftp = new EngineSftpAccounts(f.jdbc);
            sftp.configure(id, null, false, EngineSftpAccounts.AuthMode.INDEPENDENT_PASSWORD, "Independent123!");
            sftp.setMode(id, EngineSftpAccounts.AccessMode.SUSPENDED);
            var before = f.jdbc.queryForMap("SELECT * FROM engine_sftp_account WHERE account_id=?", id);
            ConsoleAdministratorMerge.upgradeAuthorization(connection);
            assertEquals(before, f.jdbc.queryForMap("SELECT * FROM engine_sftp_account WHERE account_id=?", id));
        }
    }

    @Test public void upgradeRespectsBothLegacySftpRevocationPaths() throws Exception {
        for (boolean viaAccount : List.of(false, true)) {
            try (var f = new ConsoleAccountSecurityTest.Fixture(); var connection = f.jdbc.getDataSource().getConnection()) {
                var owner = f.initialize();
                f.jdbc.update("UPDATE console_security_lock SET permission_catalog_version=1 WHERE id=1");
                var scope = f.permissions.scope(owner.userId());
                ReflectionTestUtils.setField(f.accounts, "projectAccess", new ConsoleProjectAccess() {
                    @Override public Scope current() { return scope; }
                });
                if (viaAccount) {
                    var request = new com.hengshucredit.rule.model.dto.ConsoleUserSaveRequest();
                    request.setId(owner.userId());
                    request.setUsername(owner.username());
                    request.setDisableSftp(true);
                    f.accounts.saveUser(request, owner.username());
                } else {
                    f.accounts.configureSftp(owner.userId(), null, null, true, owner.permissionVersion(), null, null, owner.username());
                }
                ConsoleAdministratorMerge.upgradeAuthorization(connection);
                assertNull(new EngineSftpAccounts(f.jdbc).authMode(owner.userId()));
            }
        }
    }

    @Test public void persistentInitializationCannotBeRepeatedAfterRestartOrUserDeletion() throws Exception {
        try (var f = new ConsoleAccountSecurityTest.Fixture()) {
            var owner = f.initialize();
            var restarted = new DatabaseConsoleAccountService();
            for (var field : DatabaseConsoleAccountService.class.getDeclaredFields()) {
                if (field.getType().getPackageName().endsWith(".mapper")) ReflectionTestUtils.setField(restarted, field.getName(), f.sessions.getMapper(field.getType()));
            }
            ReflectionTestUtils.setField(restarted, "permissionService", f.permissions);
            assertFalse(restarted.initializationRequired());
            assertEquals(owner.userId(), restarted.authenticate("admin", "AdminPass123!").userId());
            assertThrows(com.hengshucredit.rule.model.PlatformException.class,
                    () -> f.login.initializeAdministrator("other", "Other", "AnotherPass123!"));
            f.jdbc.update("DELETE FROM console_user_role WHERE user_id=?", owner.userId());
            assertEquals(1, f.jdbc.update("DELETE FROM console_user"));
            assertFalse("deleting accounts must not reopen anonymous bootstrap", restarted.initializationRequired());
        }
    }

    @Test public void concurrentFirstRegistrationsCreateExactlyOneAdministrator() throws Exception {
        try (var f = new ConsoleAccountSecurityTest.Fixture()) {
            var pool = Executors.newFixedThreadPool(2);
            var start = new CountDownLatch(1);
            try {
                var futures = new java.util.ArrayList<Future<Boolean>>();
                for (String name : List.of("ownerA", "ownerB")) futures.add(pool.submit(() -> {
                    start.await();
                    try { f.login.initializeAdministrator(name, name, "InitialOwner123!"); return true; }
                    catch (com.hengshucredit.rule.model.PlatformException expected) { return false; }
                }));
                start.countDown();
                int successes = 0;
                for (var result : futures) if (result.get(20, TimeUnit.SECONDS)) successes++;
                assertEquals(1, successes);
                assertEquals(Integer.valueOf(1), f.jdbc.queryForObject("SELECT COUNT(*) FROM console_user", Integer.class));
                assertEquals(Integer.valueOf(1), f.jdbc.queryForObject("SELECT COUNT(*) FROM console_user_role", Integer.class));
                assertDefaultSftp(f, f.sessions.getMapper(ConsoleUserMapper.class).administratorUserId());
            } finally { pool.shutdownNow(); }
        }
    }

    @Test public void recoveryChangesBothCredentialsOnceAndKeepsUserIdRolesAndBusinessContent() throws Exception {
        try (var f = new ConsoleAccountSecurityTest.Fixture()) {
            var owner = f.initialize();
            var user = f.sessions.getMapper(ConsoleUserMapper.class).selectById(owner.userId());
            var oldSession = f.session(user);
            f.jdbc.update("INSERT INTO rule_project (project_code,project_name,access_token,create_by) VALUES ('KEPT','保留项目','kept-token','admin')");
            var content = f.jdbc.queryForList("SELECT * FROM rule_project");
            var roles = f.jdbc.queryForList("SELECT * FROM console_user_role");
            String code = f.recoveryCode();
            assertFalse(f.jdbc.queryForObject("SELECT token_hash FROM console_account_token WHERE purpose='ADMIN_RECOVERY'", String.class).contains(code));
            f.credential.emergencyReset("recovered_owner", code, "RecoveredPass123!", "127.0.0.1");
            var recovered = f.login.authenticate("recovered_owner", "RecoveredPass123!");
            assertTrue(recovered.authenticated());
            assertEquals(owner.userId(), recovered.userId());
            assertEquals(owner.permissions(), recovered.permissions());
            assertEquals(roles, f.jdbc.queryForList("SELECT * FROM console_user_role"));
            assertEquals(content, f.jdbc.queryForList("SELECT * FROM rule_project"));
            assertFalse(f.login.authenticate("admin", "AdminPass123!").authenticated());
            assertThrows(IllegalArgumentException.class, () -> f.credential.emergencyReset("hijacker", code, "AnotherPass123!", "127.0.0.1"));
            var mvc = MockMvcBuilders.standaloneSetup(f.controller()).setControllerAdvice(new PlatformResponseAdvice(), new GlobalExceptionHandler()).build();
            assertEquals(401, mvc.perform(get("/api/auth/console/profile").session(oldSession)).andReturn().getResponse().getStatus());
        }
    }

    @Test public void expiredReissuedAndConflictingRecoveryRequestsDoNotOverwriteAccounts() throws Exception {
        try (var f = new ConsoleAccountSecurityTest.Fixture()) {
            f.initialize(); f.user("occupied");
            String old = f.recoveryCode(), current = f.recoveryCode();
            assertThrows(IllegalArgumentException.class, () -> f.credential.emergencyReset("owner2", old, "RecoveredPass123!", "127.0.0.1"));
            assertThrows(IllegalArgumentException.class, () -> f.credential.emergencyReset("occupied", current, "RecoveredPass123!", "127.0.0.1"));
            assertTrue(f.login.authenticate("admin", "AdminPass123!").authenticated());
            assertTrue(f.login.authenticate("occupied", "OldPass123!").authenticated());
            // 冲突失败不会消费恢复码；改用未占用名称仍可继续恢复。
            f.credential.emergencyReset("owner2", current, "RecoveredPass123!", "127.0.0.1");
            String expired = f.recoveryCode();
            f.jdbc.update("UPDATE console_account_token SET expires_at=TIMESTAMP '2000-01-01 00:00:00' WHERE purpose='ADMIN_RECOVERY'");
            assertThrows(IllegalArgumentException.class, () -> f.credential.emergencyReset("owner3", expired, "RecoveredPass123!", "127.0.0.1"));
        }
    }

    @Test public void recoveryCannotCreateAnAdministratorBeforeInitialization() throws Exception {
        try (var f = new ConsoleAccountSecurityTest.Fixture(); var connection = f.jdbc.getDataSource().getConnection()) {
            assertThrows(IllegalStateException.class, () -> ConsoleAdministratorRecovery.issue(connection));
            assertTrue(f.login.initializationRequired());
        }
    }

    @Test public void renamedAdministratorKeepsExistingDraftAndTransferOwnershipIdentity() throws Exception {
        try (var f = new ConsoleAccountSecurityTest.Fixture()) {
            f.initialize();
            f.credential.emergencyReset("new_owner", f.recoveryCode(), "RecoveredPass123!", "127.0.0.1");
            var mvc = MockMvcBuilders.standaloneSetup(f.controller()).setControllerAdvice(new PlatformResponseAdvice(), new GlobalExceptionHandler()).build();
            var logged = mvc.perform(post("/api/auth/console/login").contentType("application/json")
                    .content("{\"username\":\"new_owner\",\"password\":\"RecoveredPass123!\"}")).andReturn();
            assertEquals(200, logged.getResponse().getStatus());
            var resolver = new com.hengshucredit.rule.server.service.ConsoleOperatorResolver();
            ReflectionTestUtils.setField(resolver, "consoleLoginProperties", f.props);
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                    new org.springframework.web.context.request.ServletRequestAttributes(logged.getRequest()));
            try { assertEquals("admin", resolver.resolve()); }
            finally { org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes(); }
            var reusedName = new com.hengshucredit.rule.model.dto.ConsoleUserSaveRequest();
            reusedName.setUsername("admin"); reusedName.setPassword("OtherOwner123!");
            assertThrows(IllegalArgumentException.class, () -> f.accounts.saveUser(reusedName, "new_owner"));
            assertThrows(IllegalArgumentException.class, () -> f.credential.register("admin", "Other", "other@example.test", "OtherOwner123!", "https://console.example.test", "127.0.0.1"));
        }
    }
}
