package com.hengshucredit.rule.server.security;

import com.hengshucredit.rule.model.dto.ConsoleUserPermissionRequest;
import com.hengshucredit.rule.server.consolelogin.ConsoleAdministratorMerge;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

public class ConsolePermissionUpgradeTest {
    @Test public void backgroundTransferUsesOnlyActionsCheckedForCurrentResource() {
        var scope = new ConsoleProjectAccess.Scope(7L, java.util.Set.of(51L), java.util.Set.of("database:view","database:create"));
        var access = new ConsoleProjectAccess() {
            @Override public Scope current() { return scope; }
        };
        var resources = new ConsoleResourceAccess(access,null,null);
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            assertThrows(IllegalStateException.class, () -> ConsoleDataPermissionHandler.withTransferActions(() -> {
                resources.checkModules("DATABASE",null,null,"create",51L);
                assertEquals("database:create",ConsoleDataPermissionHandler.actionPermission("database"));
                ConsoleDataPermissionHandler.beginTransferResource();
                assertEquals("database:edit",ConsoleDataPermissionHandler.actionPermission("database"));
                resources.checkModules("DATABASE",null,null,"create",51L);
                throw new IllegalStateException("模拟迁移回滚");
            }));
            assertEquals("database:edit",ConsoleDataPermissionHandler.actionPermission("database"));
        }).join();
    }

    @Test public void resetRebuildsOnlyAdministratorGrantsAndKeepsLaterAssignments() throws Exception {
        try (var f = new ConsoleAccountSecurityTest.Fixture();
             var connection = f.jdbc.getDataSource().getConnection()) {
            var owner = f.initialize();
            var member = f.user("member");
            var jdbc = f.jdbc;
            jdbc.update("INSERT INTO rule_project(id,project_code,project_name) VALUES(51,'A','项目A')");
            jdbc.update("INSERT INTO console_role(role_code,role_name) VALUES('MEMBER','成员')");
            jdbc.update("INSERT INTO console_permission(permission_code,permission_name,permission_group,permission_type) VALUES('old:action','旧操作','旧目录','ACTION')");
            jdbc.update("INSERT INTO console_role_permission(role_id,permission_id) SELECT r.id,p.id FROM console_role r,console_permission p WHERE r.role_code='MEMBER' AND p.permission_code='old:action'");
            jdbc.update("INSERT INTO console_user_role(user_id,role_id) SELECT ?,id FROM console_role WHERE role_code='MEMBER'", member.getId());
            jdbc.update("INSERT INTO console_user_permission_override(user_id,permission_id,effect) SELECT ?,id,'ALLOW' FROM console_permission WHERE permission_code='rule:view'", member.getId());
            jdbc.update("INSERT INTO console_user_project_permission(user_id,project_id,permission_id,effect) SELECT ?,51,id,'ALLOW' FROM console_permission WHERE permission_code='rule:edit'", member.getId());
            jdbc.update("INSERT INTO console_user_project(user_id,project_id) VALUES(?,51)", member.getId());
            ConsoleAdministratorMerge.upgradeAuthorization(connection);

            var admin = f.permissions.scope(owner.userId());
            assertTrue(admin.allProjects() && admin.globalAccessible() && admin.globalEditable());
            assertEquals(ConsolePermissionCodes.allCodes(), admin.availablePermissions());
            assertEquals(Integer.valueOf(0), jdbc.queryForObject("SELECT COUNT(*) FROM console_permission WHERE permission_code='old:action'", Integer.class));
            var detail = f.accounts.getUser(member.getId());
            assertEquals("SELECTED", detail.getProjectAccessMode());
            assertFalse(detail.getGlobalAccessible());
            assertTrue(detail.getRoleIds().isEmpty() && detail.getEffectivePermissions().isEmpty());
            assertTrue(detail.getProjectIds().isEmpty() && detail.getProjectPermissionOverrides().isEmpty());
            assertTrue(detail.getPermissionVersion() > member.getPermissionVersion());
            assertEquals(Integer.valueOf(0), jdbc.queryForObject("SELECT COUNT(*) FROM console_role_permission rp JOIN console_role r ON r.id=rp.role_id WHERE r.role_code='MEMBER'", Integer.class));

            var update = new ConsoleUserPermissionRequest();
            update.setProjectIds(List.of(51L));
            update.setGlobalAccessible(false);
            update.setPermissionOverrides(Map.of("rule:view", "ALLOW"));
            update.setProjectPermissionOverrides(Map.of(51L, Map.of("rule:edit", "ALLOW")));
            var changed = f.accounts.saveUserPermissions(member.getId(), update, "admin");
            ConsoleAdministratorMerge.upgradeAuthorization(connection);
            assertEquals(changed, f.accounts.getUser(member.getId()));
            var scope = f.permissions.scope(member.getId());
            assertTrue(scope.can("rule:view", 51L) && scope.can("rule:edit", 51L));
            assertFalse(scope.can("rule:view", 0L));
        }
    }

    @Test public void interruptedResetRollsBackDirectoryAndMemberships() throws Exception {
        try (var f = new ConsoleAccountSecurityTest.Fixture();
             var connection = f.jdbc.getDataSource().getConnection()) {
            var owner = f.initialize();
            var member = f.user("member");
            f.allowPasswordChange(member);
            var before = f.accounts.getUser(member.getId());
            f.jdbc.execute("ALTER TABLE console_security_lock ADD CONSTRAINT reject_mark CHECK(permission_catalog_version=0)");
            assertThrows(SQLException.class, () -> ConsoleAdministratorMerge.upgradeAuthorization(connection));
            assertEquals(before, f.accounts.getUser(member.getId()));
            assertEquals(ConsolePermissionCodes.allCodes(), f.permissions.scope(owner.userId()).availablePermissions());
            assertEquals(Integer.valueOf(0), f.jdbc.queryForObject("SELECT permission_catalog_version FROM console_security_lock WHERE id=1", Integer.class));
        }
    }
}
