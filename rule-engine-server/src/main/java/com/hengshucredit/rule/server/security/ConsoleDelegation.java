package com.hengshucredit.rule.server.security;

import java.util.LinkedHashSet;
import java.util.Set;

/** 比较管理人与被授权人的真实可用范围。全部项目还包括未来项目和任何一方配置过的例外项目。 */
public final class ConsoleDelegation {
    private ConsoleDelegation() {}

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

    /** 全局角色能在任意项目复用，现有成员和待授予的新权限都必须在管理范围内。 */
    public static void requireRole(ConsoleProjectAccess.Scope actor, Set<String> codes) {
        for (String code : codes) {
            if (!actor.globalCan(code) || ConsoleProjectAccess.isProjectPermission(code) && !actor.allProjectPermission(code)) deny(code);
        }
    }

    private static void deny(String code) {
        throw new ConsoleAccessDeniedException("超出当前账户可管理的权限范围：" + code);
    }
}
