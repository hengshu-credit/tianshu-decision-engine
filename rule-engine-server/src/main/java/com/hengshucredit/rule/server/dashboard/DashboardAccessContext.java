package com.hengshucredit.rule.server.dashboard;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 记录本次看板查询可访问的项目与模块权限，供数据查询和指标展示共同判断。
 *
 * @param unrestricted 是否不受项目范围限制
 * @param userId 当前登录账户主键
 * @param username 用于展示的账户名
 * @param permissions 当前账户生效的权限集合
 */
public record DashboardAccessContext(boolean unrestricted,
                                     Long userId,
                                     String username,
                                     Set<String> permissions) {

    /**
     * 固定本次看板查询使用的账户身份，复制权限集合并禁止后续修改。
     *
     * @param unrestricted 是否不受项目范围限制
     * @param userId 当前登录账户主键
     * @param username 用于展示的账户名
     * @param permissions 当前账户生效的权限集合
     */
    public DashboardAccessContext {
        permissions = permissions == null
                ? Collections.emptySet()
                : Collections.unmodifiableSet(
                new LinkedHashSet<>(permissions));
    }

    /**
     * 检查一次指标读取是否满足看板访问权限。调用入口见 {@code DashboardApplicationService.analyze}。
     *
     * @param permission 需要核对的权限码
     * @return 一次指标读取是否满足看板访问权限
     */
    public boolean can(String permission) {
        return unrestricted || permissions.contains(permission);
    }
}
