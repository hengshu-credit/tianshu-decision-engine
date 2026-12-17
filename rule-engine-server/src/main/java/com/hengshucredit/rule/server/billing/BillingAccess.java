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

    /**
     * 初始化计费访问所需的协作组件。
     *
     * @param jdbc 在指定数据源上执行SQL的模板
     * @param access 访问
     */
    public BillingAccess(JdbcTemplate jdbc, ConsoleProjectAccess access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    /**
     * 判断当前身份在指定项目下是否有对应权限。调用入口见 {@code canViewAccount}。
     *
     * @param permission 需要核对的权限码
     * @param project 当前项目记录
     * @return 当前身份在指定项目下是否有对应权限
     */
    public boolean can(String permission, long project) {
        var current = access.current();
        return current == null || current.can(permission, project);
    }

    /**
     * 核对跨账户记录权限及目标项目的账单查看权限。调用入口见 {@code requireSend}。
     *
     * @param project 当前项目记录
     */
    public void requireRead(long project) {
        access.requirePermission("account:cross-record-view", 0L);
        access.requirePermission("billing:view", project);
    }

    /**
     * 在读取权限之外检查账单发送权限。调用入口见 {@code BillingReportQuery.statement}。
     *
     * @param project 当前项目记录
     */
    public void requireSend(long project) {
        requireRead(project);
        access.requirePermission("billing:send", project);
    }

    /**
     * 列出当前身份允许查看报表的项目主键。调用入口见 {@code BillingReportQuery.load}。
     *
     * @return 当前身份允许查看报表的项目主键集合，无可用值时返回 null
     */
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

    /**
     * 机构账户可跨项目配置授权和收件人。局部项目权限不足以查看或覆盖整个账户。
     *
     * @param owner 资源归属方
     * @return 是否允许视图账户
     */
    public boolean canViewAccount(long owner) {
        var current = access.current();
        if (current == null) return true;
        return can("billing:view", owner)
                && can(owner == 0 ? "institution-auth:view" : "project-auth:view", owner)
                && (owner != 0 || current.allProjectPermission("billing:view"));
    }

    /**
     * 校验是否有权查看指定鉴权账户的收件配置。调用入口见 {@code BillingControlController.preview}。
     *
     * @param authId 鉴权账户主键
     * @throws ConsoleAccessDeniedException 没有查看该鉴权账户收件配置的权限
     */
    public void requireRecipients(long authId) {
        if (access.current() != null && !canViewAccount(owner(authId)))
            throw new ConsoleAccessDeniedException("没有查看该鉴权账户收件配置的权限");
    }

    /**
     * 核对钱包归属和账户的资金查看范围。调用入口见 {@code BillingControlController.preview}。
     *
     * @param authId 鉴权账户主键
     */
    public void requireWallet(long authId) {
        if (access.current() == null) return;
        access.requirePermission("account:cross-record-view", 0L);
        long project = owner(authId);
        if (project == 0) access.requireUnrestrictedPermissions("billing:view");
        else requireRead(project);
    }

    /**
     * 按鉴权账户主键取得其归属项目。调用入口见 {@code requireWallet}。
     *
     * @param authId 鉴权账户主键
     * @return 鉴权账户归属的项目主键
     * @throws ConsoleAccessDeniedException 鉴权账户不可用
     */
    public long owner(long authId) {
        var rows = jdbc.queryForList("SELECT COALESCE(project_id,0) FROM rule_project_auth WHERE id=?", Long.class, authId);
        if (rows.isEmpty()) throw new ConsoleAccessDeniedException("鉴权账户不可用");
        return rows.get(0);
    }

    /**
     * 校验当前用户能否访问目标鉴权账户。
     *
     * @param authId 鉴权账户主键
     * @param funding 是否资金
     */
    public void requireAccount(long authId, boolean funding) {
        long owner = owner(authId);
        String permission = funding ? "billing:fund" : owner == 0 ? "institution-auth:edit" : "project-auth:edit";
        access.requirePermission(permission, owner);
        if (owner == 0) access.requireUnrestrictedPermissions(funding ? "billing:fund" : "billing:view");
    }

    /**
     * 判断当前操作是否在授权范围内。调用入口见 {@code BillingControlController.preview}。
     *
     * @param authId 鉴权账户主键
     * @param project 当前项目记录
     * @return 当前操作是否在授权范围内
     */
    public boolean allowed(long authId, long project) {
        var caller = ProductAccess.credential(jdbc,authId);
        return caller != null && caller.allows(project);
    }
}
