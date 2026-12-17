package com.hengshucredit.rule.server.billing;

import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.Set;

/** 外部订单没有控制台操作人，读取记录必须同时具备跨账户与目标项目权限。 */
@Service
public class BillingAccess {
    private final JdbcTemplate jdbc;
    private final ConsoleProjectAccess access;

    public BillingAccess(JdbcTemplate jdbc, ConsoleProjectAccess access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    public boolean can(String permission, long project) {
        var current = access.current();
        return current == null || current.can(permission, project);
    }

    public void requireRead(long project) {
        access.requirePermission("account:cross-record-view", 0L);
        access.requirePermission("billing:view", project);
    }

    public void requireSend(long project) {
        requireRead(project);
        access.requirePermission("billing:send", project);
    }

    public Set<Long> readableProjects() {
        var current = access.current();
        if (current == null) return null;
        access.requirePermission("account:cross-record-view", 0L);
        if (current.globalCan("billing:view") && current.allProjectPermission("billing:view")) return null;
        Set<Long> result = new LinkedHashSet<>();
        if (current.globalCan("billing:view")) result.add(0L);
        for (Long id : jdbc.queryForList("SELECT id FROM rule_project", Long.class)) {
            if (current.can("billing:view", id)) result.add(id);
        }
        return result;
    }

    /** 机构账户可跨项目配置授权和收件人。局部项目权限不足以查看或覆盖整个账户。 */
    public boolean canViewAccount(long owner) {
        var current = access.current();
        if (current == null) return true;
        return can("billing:view", owner)
                && can(owner == 0 ? "institution-auth:view" : "project-auth:view", owner)
                && (owner != 0 || current.allProjectPermission("billing:view"));
    }

    public void requireRecipients(long authId) {
        if (access.current() != null && !canViewAccount(owner(authId)))
            throw new ConsoleAccessDeniedException("没有查看该鉴权账户收件配置的权限");
    }

    public void requireWallet(long authId) {
        if (access.current() == null) return;
        access.requirePermission("account:cross-record-view", 0L);
        long project = owner(authId);
        if (project == 0) access.requireUnrestrictedPermissions("billing:view");
        else requireRead(project);
    }

    public long owner(long authId) {
        var rows = jdbc.queryForList("SELECT COALESCE(project_id,0) FROM rule_project_auth WHERE id=?", Long.class, authId);
        if (rows.isEmpty()) throw new ConsoleAccessDeniedException("鉴权账户不可用");
        return rows.get(0);
    }

    public void requireAccount(long authId, boolean funding) {
        long owner = owner(authId);
        String permission = funding ? "billing:fund" : owner == 0 ? "institution-auth:edit" : "project-auth:edit";
        access.requirePermission(permission, owner);
        if (owner == 0) access.requireUnrestrictedPermissions(funding ? "billing:fund" : "billing:view");
    }

    public boolean allowed(long authId, long project) {
        return !jdbc.queryForList("""
            SELECT id FROM rule_project_auth a WHERE a.id=? AND (a.project_id=? OR
             (a.institution_id IS NOT NULL AND (?=0 OR a.project_access_mode='ALL' OR
              (a.project_access_mode='SELECTED' AND EXISTS
               (SELECT 1 FROM rule_auth_project_grant g WHERE g.auth_id=a.id AND g.project_id=?)))))
            """, Long.class, authId, project, project, project).isEmpty();
    }
}
