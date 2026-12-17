package com.hengshucredit.rule.server.security;

import java.util.LinkedHashSet;
import java.util.Set;

/** 校验管理人能否覆盖拟授予的权限，全部项目模式还须考虑未来项目和已配置的项目例外。 */
public final class ConsoleDelegation {
    /** 权限覆盖关系由静态方法检查，无需持有账户状态。 */
    private ConsoleDelegation() {}

    /**
     * 检查目标的实际权限是否全部落在管理人可用范围内。全部项目模式还要核对未来项目和双方例外项目。
     *
     * @param actor 发起授权操作的管理人实际权限
     * @param target 待管理或拟授予的账户权限
     */
    public static void requireCovered(ConsoleProjectAccess.Scope actor, ConsoleProjectAccess.Scope target) {
        var ids = new LinkedHashSet<>(target.projectIds());
        ids.addAll(target.projectOverrides().keySet());
        if (target.allProjects()) ids.addAll(actor.projectOverrides().keySet());
        for (String code : target.availablePermissions()) {
            if (target.globalCan(code) && !actor.globalCan(code)) deny(code);
            if (!ConsoleProjectAccess.isProjectPermission(code)) continue;
            if (target.allProjects() && target.allowsNewProjectAction(code) && !actor.allowsNewProjectAction(code)) deny(code);
            for (Long id : ids) if (target.can(code, id) && !actor.can(code, id)) deny(code);
        }
    }

    /**
     * 检查管理人能否在全局和所有项目授予角色内的每一项权限。角色可跨项目复用，单个项目的覆盖不足以授予角色。
     *
     * @param actor 管理人当前可用权限
     * @param codes 角色原有或拟设置的权限码
     */
    public static void requireRole(ConsoleProjectAccess.Scope actor, Set<String> codes) {
        for (String code : codes) {
            if (!actor.globalCan(code) || ConsoleProjectAccess.isProjectPermission(code) && !actor.allProjectPermission(code)) deny(code);
        }
    }

    /**
     * 拒绝超出委派范围的权限变更，并标明导致拒绝的权限码。
     *
     * @param code 无法由当前管理人授予的权限码
     */
    private static void deny(String code) {
        throw new ConsoleAccessDeniedException("超出当前账户可管理的权限范围：" + code);
    }
}
