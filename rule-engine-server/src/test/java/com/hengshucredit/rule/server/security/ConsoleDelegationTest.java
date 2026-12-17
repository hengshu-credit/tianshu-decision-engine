package com.hengshucredit.rule.server.security;

import com.hengshucredit.rule.model.dto.ConsoleRoleSaveRequest;
import com.hengshucredit.rule.model.dto.ConsoleUserPermissionRequest;
import com.hengshucredit.rule.model.dto.ConsoleUserSaveRequest;
import com.hengshucredit.rule.model.entity.ConsoleUser;
import com.hengshucredit.rule.server.mapper.ConsoleUserMapper;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

/** 用真实的账户表和权限合并验证受托管理员的操作上限及事务回滚。 */
public class ConsoleDelegationTest {
    private static void act(ConsoleAccountSecurityTest.Fixture f, ConsoleUser operator, String... codes) {
        var scope = new ConsoleProjectAccess() {
            @Override public Scope current() {
                return new Scope(operator.getId(), Set.of(7L), Set.of(codes), false, false, false, Map.of());
            }
        };
        var guard = new ConsoleAccessGuard(f.props, f.permissions);
        ReflectionTestUtils.setField(guard, "projectAccess", scope);
        ReflectionTestUtils.setField(f.accounts, "projectAccess", scope);
        ReflectionTestUtils.setField(f.accounts, "accessGuard", guard);
    }

    @Test public void changingRecoveryMailboxRequiresIndependentAuthorityAndLosesVerification() throws Exception {
        try (var f = new ConsoleAccountSecurityTest.Fixture()) {
            f.initialize();
            var actor = f.user("manager");
            var user = f.user("reader");
            var change = new ConsoleUserSaveRequest();
            change.setId(user.getId());
            change.setUsername(user.getUsername());
            change.setEmail("changed@example.test");
            act(f,actor,"account:manage");
            assertThrows(ConsoleAccessDeniedException.class, () -> f.accounts.saveUser(change,"manager"));
            assertEquals(user.getEmail(), f.accounts.getUser(user.getId()).getEmail());
            act(f,actor,"account:manage","account:password-reset");
            f.accounts.saveUser(change,"manager");
            var stored = f.sessions.getMapper(ConsoleUserMapper.class).selectById(user.getId());
            assertEquals(change.getEmail(),stored.getEmail());
            assertNull(stored.getEmailVerifiedAt());
        }
    }

    @Test public void ownerIsProtectedAndAdminCannotGrantToSelfOrBeyondScope() throws Exception {
        try (var f = new ConsoleAccountSecurityTest.Fixture()) {
            var owner = f.initialize();
            var actor = f.user("manager");
            var user = f.user("reader");
            f.jdbc.update("INSERT INTO rule_project(id,project_code,project_name) VALUES(7,'P','甲'),(8,'Q','乙')");
            act(f,actor,"account:manage","account:role-assign","account:password-reset","rule:view");
            assertThrows(ConsoleAccessDeniedException.class, () -> f.accounts.resetPassword(owner.userId(),"SampleReset987!","manager"));
            var grant = new ConsoleUserPermissionRequest();
            grant.setPermissionOverrides(Map.of("rule:view","ALLOW"));
            grant.setProjectAccessMode("SELECTED");
            grant.setGlobalAccessible(false);
            grant.setGlobalEditable(false);
            grant.setProjectIds(List.of(7L));
            assertThrows(ConsoleAccessDeniedException.class, () -> f.accounts.saveUserPermissions(owner.userId(),grant,"manager"));
            assertThrows(ConsoleAccessDeniedException.class, () -> f.accounts.saveUserPermissions(actor.getId(),grant,"manager"));
            f.accounts.saveUserPermissions(user.getId(),grant,"manager");
            assertTrue(f.permissions.scope(user.getId()).can("rule:view",7L));
            grant.setProjectIds(List.of(8L));
            assertThrows(ConsoleAccessDeniedException.class, () -> f.accounts.saveUserPermissions(user.getId(),grant,"manager"));
            grant.setProjectIds(List.of(7L));
            grant.setProjectPermissionOverrides(Map.of(7L,Map.of("billing:fund","ALLOW")));
            assertThrows(ConsoleAccessDeniedException.class, () -> f.accounts.saveUserPermissions(user.getId(),grant,"manager"));
            grant.setProjectPermissionOverrides(Map.of());
            grant.setPermissionOverrides(Map.of("role:manage","ALLOW"));
            assertThrows(ConsoleAccessDeniedException.class, () -> f.accounts.saveUserPermissions(user.getId(),grant,"manager"));
            assertEquals(Set.of(7L),f.permissions.scope(user.getId()).projectIds());
            assertEquals(Set.of("rule:view"),f.permissions.scope(user.getId()).availablePermissions());
        }
    }

    @Test public void roleEditorCannotChangeOwnRoleOrGrantRightsOutsideAuthority() throws Exception {
        try (var f = new ConsoleAccountSecurityTest.Fixture()) {
            f.initialize();
            var actor = f.user("manager");
            var role = new ConsoleRoleSaveRequest();
            role.setRoleCode("READER");
            role.setRoleName("查阅");
            role.setPermissionCodes(List.of("rule:view"));
            role.setId(f.accounts.saveRole(role,"admin").getId());
            var grant = new ConsoleUserPermissionRequest();
            grant.setRoleIds(List.of(role.getId()));
            f.accounts.saveUserPermissions(actor.getId(),grant,"admin");
            act(f,actor,"role:manage","rule:view");
            assertThrows(ConsoleAccessDeniedException.class, () -> f.accounts.changeRoleStatus(role.getId(),0,"manager"));
            role.setPermissionCodes(List.of("billing:approve"));
            assertThrows(ConsoleAccessDeniedException.class, () -> f.accounts.saveRole(role,"manager"));
            role.setId(null);
            role.setRoleCode("OTHER");
            assertThrows(ConsoleAccessDeniedException.class, () -> f.accounts.saveRole(role,"manager"));
            assertTrue(f.permissions.effectivePermissions(actor.getId()).contains("rule:view"));
        }
    }
}
