package com.hengshucredit.rule.server.security;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.ConsolePermission;
import com.hengshucredit.rule.model.entity.ConsoleRole;
import com.hengshucredit.rule.model.entity.ConsoleRolePermission;
import com.hengshucredit.rule.model.entity.ConsoleUserPermissionOverride;
import com.hengshucredit.rule.model.entity.ConsoleUserRole;
import com.hengshucredit.rule.server.mapper.ConsolePermissionMapper;
import com.hengshucredit.rule.server.mapper.ConsoleRoleMapper;
import com.hengshucredit.rule.server.mapper.ConsoleRolePermissionMapper;
import com.hengshucredit.rule.server.mapper.ConsoleUserPermissionOverrideMapper;
import com.hengshucredit.rule.server.mapper.ConsoleUserRoleMapper;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 通过启用的角色与个人授权计算默认权限，再结合项目清单、全局范围和逐项目覆盖生成控制台权限上下文。 */
@Service
public class ConsolePermissionService {

    @Resource
    private ConsoleUserRoleMapper userRoleMapper;
    @Resource
    private ConsoleRoleMapper roleMapper;
    @Resource
    private ConsoleRolePermissionMapper rolePermissionMapper;
    @Resource
    private ConsolePermissionMapper permissionMapper;
    @Resource
    private ConsoleUserPermissionOverrideMapper overrideMapper;
    @Resource private com.hengshucredit.rule.server.mapper.ConsoleUserMapper userMapper;
    @Resource private com.hengshucredit.rule.server.mapper.ConsoleUserProjectMapper userProjectMapper;
    @Resource private com.hengshucredit.rule.server.mapper.ConsoleUserProjectPermissionMapper projectPermissionMapper;

    /**
     * 合并启用角色和账户层覆盖，得到不含逐项目例外的授权基线。
     *
     * @param userId 目标控制台账户主键
     * @return 当前账户的默认权限集合
     */
    public Set<String> effectivePermissions(Long userId) {
        if (userId == null) return Collections.emptySet();
        Set<String> rolePermissions = rolePermissionCodes(userId);
        List<PermissionOverride> overrides = userOverrides(userId);
        return merge(rolePermissions, overrides).stream().filter(ConsolePermissionCodes.allCodes()::contains)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * 检查某权限是否至少在一个可访问范围内成立，业务操作仍须核对目标项目。
     *
     * @param userId 目标控制台账户主键
     * @param permissionCode 要判断的功能权限编码
     * @return 存在可用权限时为 true
     */
    public boolean hasPermission(Long userId, String permissionCode) {
        return permissionCode != null
                && scope(userId).can(permissionCode);
    }

    /**
     * 读取有效账户、默认权限及项目覆盖，停用或归档账户不获得正常业务范围。
     *
     * @param userId 目标控制台账户主键
     * @return 供请求内授权判断使用的账户范围
     */
    public ConsoleProjectAccess.Scope scope(Long userId) {
        return scope(userId, false);
    }

    /**
     * 读取账户原有的授权配置。管理人检查委派范围时，即使目标暂时停用也需要核对其恢复后的权限。
     *
     * @param userId 目标账户主键
     * @return 账户已配置的全局和项目权限
     */
    public ConsoleProjectAccess.Scope configuredScope(Long userId) {
        return scope(userId, true);
    }

    /**
     * 合并角色、账户默认权限和项目例外，计算选中身份的访问范围。
     *
     * @param userId 目标账户主键
     * @param includeDisabled 是否为委派检查读取已停用账户的配置
     * @return 当前用途下可采用的权限范围
     */
    private ConsoleProjectAccess.Scope scope(Long userId, boolean includeDisabled) {
        Set<String> defaults = effectivePermissions(userId);
        if (userMapper == null) return new ConsoleProjectAccess.Scope(userId, Set.of(), defaults, true, true, Map.of());
        var user = userId == null ? null : userMapper.selectById(userId);
        if (user == null || user.getMergedIntoUserId() != null || (!includeDisabled && !Integer.valueOf(1).equals(user.getStatus()))) return new ConsoleProjectAccess.Scope(userId, Set.of(), Set.of());
        Set<Long> projectIds = userProjectMapper.selectList(new LambdaQueryWrapper<com.hengshucredit.rule.model.entity.ConsoleUserProject>()
                .eq(com.hengshucredit.rule.model.entity.ConsoleUserProject::getUserId, userId)).stream()
                .map(com.hengshucredit.rule.model.entity.ConsoleUserProject::getProjectId).collect(java.util.stream.Collectors.toSet());
        return new ConsoleProjectAccess.Scope(userId, projectIds, defaults, !"SELECTED".equals(user.getProjectAccessMode()),
                !Boolean.FALSE.equals(user.getGlobalAccessible()), !Boolean.FALSE.equals(user.getGlobalEditable()), projectOverrides(userId));
    }

    /**
     * 将个人项目权限按项目和编码分组，忽略不可分配到项目的能力。
     *
     * @param userId 目标控制台账户主键
     * @return 以项目主键和权限编码索引的覆盖决定
     */
    public Map<Long, Map<String, String>> projectOverrides(Long userId) {
        Map<Long, Map<String, String>> result = new java.util.LinkedHashMap<>();
        if (projectPermissionMapper == null) return result;
        for (var row : projectPermissionMapper.overrides(userId)) {
            result.computeIfAbsent(row.projectId(), ignored -> new java.util.LinkedHashMap<>()).put(row.permissionCode(), row.effect());
        }
        return result;
    }

    /**
     * 将按编码组织的账户例外转换为覆盖记录，再应用统一合并规则。
     *
     * @param rolePermissions 当前启用角色授予的权限编码集合
     * @param overrides 权限编码到允许或拒绝的映射
     * @return 应用个人覆盖后生效的权限集合
     */
    public Set<String> merge(Set<String> rolePermissions, Map<String, String> overrides) {
        List<PermissionOverride> items = new ArrayList<>();
        if (overrides != null) {
            for (Map.Entry<String, String> entry : overrides.entrySet()) {
                items.add(new PermissionOverride(entry.getKey(), entry.getValue()));
            }
        }
        return merge(rolePermissions, items);
    }

    /**
     * 逐项应用账户允许和拒绝记录，同一编码出现冲突时拒绝优先。
     *
     * @param rolePermissions 当前启用角色授予的权限编码集合
     * @param overrides 个人权限覆盖列表
     * @return 合并后的只读权限集合
     */
    public Set<String> merge(Set<String> rolePermissions,
                             List<PermissionOverride> overrides) {
        LinkedHashSet<String> effective = new LinkedHashSet<>();
        if (rolePermissions != null) {
            effective.addAll(rolePermissions);
        }
        LinkedHashSet<String> denied = new LinkedHashSet<>();
        if (overrides != null) {
            for (PermissionOverride override : overrides) {
                if (override == null || override.permissionCode() == null
                        || override.effect() == null) {
                    continue;
                }
                String effect = override.effect().toUpperCase(Locale.ROOT);
                if ("DENY".equals(effect)) {
                    denied.add(override.permissionCode());
                    effective.remove(override.permissionCode());
                } else if ("ALLOW".equals(effect)
                        && !denied.contains(override.permissionCode())) {
                    effective.add(override.permissionCode());
                }
            }
        }
        effective.removeAll(denied);
        return Collections.unmodifiableSet(effective);
    }

    /**
     * 汇集用户当前处于启用状态的角色。
     *
     * @param userId 目标控制台账户主键
     * @return 可用于会话和页面的角色编码列表
     */
    public List<String> roleCodes(Long userId) {
        List<ConsoleRole> roles = enabledRoles(userId);
        List<String> codes = new ArrayList<>(roles.size());
        for (ConsoleRole role : roles) {
            codes.add(role.getRoleCode());
        }
        return Collections.unmodifiableList(codes);
    }

    /**
     * 通过启用角色及其授权关系读取有效的权限目录项。
     *
     * @param userId 目标控制台账户主键
     * @return 按编码去重的角色默认授权集合
     */
    private Set<String> rolePermissionCodes(Long userId) {
        List<ConsoleRole> roles = enabledRoles(userId);
        if (roles.isEmpty()) return Collections.emptySet();
        List<Long> roleIds = roles.stream().map(ConsoleRole::getId).toList();
        List<ConsoleRolePermission> grants = rolePermissionMapper.selectList(
                new LambdaQueryWrapper<ConsoleRolePermission>()
                        .in(ConsoleRolePermission::getRoleId, roleIds));
        if (grants.isEmpty()) return Collections.emptySet();
        List<Long> permissionIds = grants.stream()
                .map(ConsoleRolePermission::getPermissionId)
                .distinct()
                .toList();
        List<ConsolePermission> permissions = permissionMapper.selectByIds(permissionIds);
        LinkedHashSet<String> codes = new LinkedHashSet<>();
        for (ConsolePermission permission : permissions) {
            if (Integer.valueOf(1).equals(permission.getStatus())) {
                codes.add(permission.getPermissionCode());
            }
        }
        return codes;
    }

    /**
     * 按账户角色关系定位角色并剔除停用项。
     *
     * @param userId 目标控制台账户主键
     * @return 仍生效的角色记录，无分配时为空列表
     */
    private List<ConsoleRole> enabledRoles(Long userId) {
        List<ConsoleUserRole> memberships = userRoleMapper.selectList(
                new LambdaQueryWrapper<ConsoleUserRole>()
                        .eq(ConsoleUserRole::getUserId, userId));
        if (memberships.isEmpty()) return Collections.emptyList();
        List<Long> roleIds = memberships.stream()
                .map(ConsoleUserRole::getRoleId)
                .distinct()
                .toList();
        List<ConsoleRole> roles = roleMapper.selectByIds(roleIds);
        return roles.stream()
                .filter(role -> Integer.valueOf(1).equals(role.getStatus()))
                .toList();
    }

    /**
     * 从账户覆盖表关联权限目录，把主键还原为业务权限编码。
     *
     * @param userId 目标控制台账户主键
     * @return 可用于计算授权基线的覆盖记录
     */
    private List<PermissionOverride> userOverrides(Long userId) {
        List<ConsoleUserPermissionOverride> rows = overrideMapper.selectList(
                new LambdaQueryWrapper<ConsoleUserPermissionOverride>()
                        .eq(ConsoleUserPermissionOverride::getUserId, userId));
        if (rows.isEmpty()) return Collections.emptyList();
        List<Long> permissionIds = rows.stream()
                .map(ConsoleUserPermissionOverride::getPermissionId)
                .distinct()
                .toList();
        Map<Long, String> codes = new HashMap<>();
        for (ConsolePermission permission : permissionMapper.selectByIds(permissionIds)) {
            if (Integer.valueOf(1).equals(permission.getStatus())) {
                codes.put(permission.getId(), permission.getPermissionCode());
            }
        }
        List<PermissionOverride> result = new ArrayList<>();
        for (ConsoleUserPermissionOverride row : rows) {
            String code = codes.get(row.getPermissionId());
            if (code != null) {
                result.add(new PermissionOverride(code, row.getEffect()));
            }
        }
        return result;
    }

    /**
     * 单个账户对一项功能权限的显式覆盖。
     *
     * @param permissionCode 目标权限编码
     * @param effect ALLOW 表示授予，DENY 表示拒绝
     */
    public record PermissionOverride(String permissionCode, String effect) {
    }
}
