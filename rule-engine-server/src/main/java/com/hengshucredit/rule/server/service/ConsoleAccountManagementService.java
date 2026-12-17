package com.hengshucredit.rule.server.service;

import cn.hutool.crypto.digest.BCrypt;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.dto.ConsoleRoleSaveRequest;
import com.hengshucredit.rule.model.dto.ConsoleUserPermissionRequest;
import com.hengshucredit.rule.model.dto.ConsoleUserSaveRequest;
import com.hengshucredit.rule.model.entity.ConsolePermission;
import com.hengshucredit.rule.model.entity.ConsoleRole;
import com.hengshucredit.rule.model.entity.ConsoleRolePermission;
import com.hengshucredit.rule.model.entity.ConsoleSecurityAuditLog;
import com.hengshucredit.rule.model.entity.ConsoleUser;
import com.hengshucredit.rule.model.entity.ConsoleUserPermissionOverride;
import com.hengshucredit.rule.model.entity.ConsoleUserRole;
import com.hengshucredit.rule.server.mapper.ConsolePermissionMapper;
import com.hengshucredit.rule.server.mapper.ConsoleRoleMapper;
import com.hengshucredit.rule.server.mapper.ConsoleRolePermissionMapper;
import com.hengshucredit.rule.server.mapper.ConsoleSecurityAuditLogMapper;
import com.hengshucredit.rule.server.mapper.ConsoleUserMapper;
import com.hengshucredit.rule.server.mapper.ConsoleUserPermissionOverrideMapper;
import com.hengshucredit.rule.server.mapper.ConsoleUserRoleMapper;
import com.hengshucredit.rule.server.mapper.ConsoleAccountTokenMapper;
import com.hengshucredit.rule.model.entity.ConsoleAccountToken;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.hengshucredit.rule.server.security.ConsolePermissionService;
import com.hengshucredit.rule.server.security.ConsoleAccessGuard;
import com.hengshucredit.rule.server.security.ConsoleDelegation;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.sftp.EngineSftpAccounts;
import com.hengshucredit.rule.server.mapper.ConsoleUserMapper.AccountState;
import jakarta.annotation.Resource;
import lombok.Data;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
public class ConsoleAccountManagementService {

    private static final String ACCOUNT_MANAGE = "account:manage";
    private static final String ROLE_MANAGE = "role:manage";

    @Resource
    private ConsoleUserMapper userMapper;
    @Resource
    private EngineSftpAccounts sftpAccounts;
    @Resource
    private ConsoleRoleMapper roleMapper;
    @Resource
    private ConsolePermissionMapper permissionMapper;
    @Resource
    private ConsoleUserRoleMapper userRoleMapper;
    @Resource
    private ConsoleRolePermissionMapper rolePermissionMapper;
    @Resource
    private ConsoleUserPermissionOverrideMapper overrideMapper;
    @Resource
    private ConsoleSecurityAuditLogMapper auditLogMapper;
    @Resource
    private ConsolePermissionService permissionService;
    @Resource
    private ConsoleAccessGuard accessGuard;
    @Resource
    private ConsoleProjectAccess projectAccess;
    @Resource
    private ConsoleAccountTokenMapper tokenMapper;
    @Resource
    private com.hengshucredit.rule.server.mapper.ConsoleUserProjectMapper userProjectMapper;
    @Resource
    private com.hengshucredit.rule.server.mapper.ConsoleUserProjectPermissionMapper projectPermissionMapper;

    public List<ConsoleUserDetail> listUsers() {
        List<ConsoleUser> users = userMapper.selectList(
                new LambdaQueryWrapper<ConsoleUser>()
                        .isNull(ConsoleUser::getMergedIntoUserId)
                        .orderByAsc(ConsoleUser::getUsername));
        List<ConsoleUserDetail> result = new ArrayList<>(users.size());
        if (users.isEmpty()) return result;
        var states = new LinkedHashMap<Long, AccountState>();
        for (var row : userMapper.accountStates(users.stream().map(ConsoleUser::getId).toList())) {
            states.put(row.userId(), row);
        }
        for (ConsoleUser user : users) {
            result.add(toUserDetail(user, states.get(user.getId())));
        }
        return result;
    }

    public ConsoleUserDetail getUser(Long userId) {
        return toUserDetail(requireUser(userId));
    }

    @Transactional
    public ConsoleUserDetail saveUser(ConsoleUserSaveRequest request,
                                      String operator) {
        lockAccounts();
        if (accessGuard != null) accessGuard.require(ACCOUNT_MANAGE);
        if (request == null || request.getUsername() == null
                || request.getUsername().isBlank()) {
            throw new IllegalArgumentException("用户名不能为空");
        }
        boolean existingUser = request.getId() != null;
        boolean granting = request.getRoleIds() != null || request.getPermissionOverrides() != null
                || request.getProjectIds() != null || request.getProjectAccessMode() != null
                || request.getGlobalAccessible() != null || request.getGlobalEditable() != null
                || request.getProjectPermissionOverrides() != null;
        if (granting && accessGuard != null) accessGuard.require("account:role-assign");
        boolean configureSftp = Boolean.TRUE.equals(request.getDisableSftp()) || request.getSftpAuthMode() != null
                || request.getSftpPublicKey() != null && !request.getSftpPublicKey().isBlank();
        boolean resetPassword = existingUser && request.getPassword() != null && !request.getPassword().isBlank();
        if (resetPassword) requirePasswordResetPermission(request.getId());
        if (request.getSftpPasswordAction() != null && (!resetPassword || configureSftp)) {
            throw new IllegalArgumentException("SFTP 密码处理方式仅适用于修改已有账户密码，请单独配置 SFTP 认证方式");
        }
        if (configureSftp) requireSftpPermission(null);
        if (!configureSftp && request.getSftpPasswordAction() == null && request.getSftpPassword() != null
                && !request.getSftpPassword().isEmpty()) {
            throw new IllegalArgumentException("请指定独立 SFTP 密码的用途");
        }
        if (request.getUsername().trim().length() < 3 || request.getUsername().trim().length() > 64) {
            throw new IllegalArgumentException("用户名长度必须为3到64位");
        }
        validateStatus(request.getStatus());
        if (Integer.valueOf(0).equals(request.getStatus()) && request.getId() != null
                && request.getId().equals(systemAdministratorId())) {
            throw new IllegalArgumentException("系统唯一超级管理员不能停用");
        }
        String requestedEmail = normalizeEmail(request.getEmail());
        if (requestedEmail != null && userMapper.selectCount(new LambdaQueryWrapper<ConsoleUser>()
                .eq(ConsoleUser::getEmail, requestedEmail).ne(existingUser, ConsoleUser::getId, request.getId())) > 0) {
            throw new IllegalArgumentException("邮箱已被其他账户使用");
        }
        ConsoleUser user;
        if (request.getId() == null) {
            String username = request.getUsername().trim();
            if (userMapper.selectCount(new LambdaQueryWrapper<ConsoleUser>()
                    .and(q -> q.eq(ConsoleUser::getUsername, username).or().eq(ConsoleUser::getOperatorName, username).or().eq(ConsoleUser::getMergedUsername, username))) > 0) {
                throw new IllegalArgumentException("用户名不可用");
            }
            if (request.getPassword() == null
                    || request.getPassword().length() < 8) {
                throw new IllegalArgumentException("新账户密码不能少于8位");
            }
            user = new ConsoleUser();
            user.setUsername(request.getUsername().trim());
            user.setOperatorName(user.getUsername());
            user.setDisplayName(displayName(request));
            user.setEmail(requestedEmail);
            // 管理员填入邮箱不代表收件人已验证该邮箱。
            user.setEmailVerifiedAt(null);
            user.setRegistrationStatus("ACTIVE");
            user.setRegistrationSource("ADMIN");
            user.setPasswordHash(BCrypt.hashpw(request.getPassword()));
            user.setStatus(request.getStatus() == null ? 1 : request.getStatus());
            user.setPermissionVersion(1L);
            applyProjectPolicy(user, request.getProjectAccessMode(), request.getGlobalAccessible(), request.getGlobalEditable());
            user.setCreateBy(operator);
            user.setUpdateBy(operator);
            userMapper.insert(user);
        } else {
            user = requireUser(request.getId());
            boolean emailChanged = request.getEmail() != null && !java.util.Objects.equals(requestedEmail,user.getEmail());
            boolean statusChanged = request.getStatus() != null && !request.getStatus().equals(user.getStatus());
            if (granting || emailChanged || resetPassword || configureSftp || statusChanged)
                requireAccountTarget(request.getId(), granting);
            applyProjectPolicy(user, request.getProjectAccessMode(), request.getGlobalAccessible(), request.getGlobalEditable());
            String username = request.getUsername().trim();
            if (!username.equals(user.getUsername())) {
                throw new IllegalArgumentException(
                        "用户名创建后不可修改，请编辑显示名称");
            }
            user.setUsername(username);
            user.setDisplayName(displayName(request));
            if (emailChanged) {
                requirePasswordResetPermission(user.getId());
                user.setEmail(requestedEmail);
                user.setEmailVerifiedAt(null);
                revokeTokens(user.getId());
            }
            if (request.getStatus() != null) {
                boolean disabling = request.getStatus() == 0 && !Integer.valueOf(0).equals(user.getStatus());
                user.setStatus(request.getStatus());
                if (disabling) {
                    if ("PENDING".equals(user.getRegistrationStatus())) user.setRegistrationStatus("DISABLED");
                    revokeTokens(user.getId());
                }
            }
            if (resetPassword) {
                if (request.getPassword().length() < 8) {
                    throw new IllegalArgumentException("密码不能少于8位");
                }
                changeSftpPassword(user, request.getSftpPasswordAction(), configureSftp ? null : request.getSftpPassword());
                user.setPasswordHash(BCrypt.hashpw(request.getPassword()));
                revokeTokens(user.getId());
            }
            user.setUpdateBy(operator);
            LambdaUpdateWrapper<ConsoleUser> update = new LambdaUpdateWrapper<ConsoleUser>().eq(ConsoleUser::getId, user.getId());
            if (emailChanged) {
                update.set(ConsoleUser::getEmailVerifiedAt, null);
                if (requestedEmail == null) update.set(ConsoleUser::getEmail, null);
            }
            userMapper.update(user, update);
        }
        if (request.getRoleIds() != null
                || request.getPermissionOverrides() != null) {
            replaceUserPermissions(user.getId(), request.getRoleIds(),
                    request.getPermissionOverrides(), operator);
        }
        if (existingUser) {
            bumpPermissionVersion(user, operator);
        }
        if (configureSftp) {
            EngineSftpAccounts.AuthMode authMode = null;
            if (request.getSftpAuthMode() != null) {
                try { authMode = EngineSftpAccounts.AuthMode.valueOf(request.getSftpAuthMode()); }
                catch (IllegalArgumentException e) { throw new IllegalArgumentException("请选择有效的 SFTP 认证方式"); }
            }
            sftpAccounts.configure(user.getId(), request.getSftpPublicKey(), Boolean.TRUE.equals(request.getDisableSftp()),
                    authMode, request.getSftpPassword());
        }
        replaceProjects(user.getId(), request.getProjectIds(), operator);
        replaceProjectPermissions(user.getId(), request.getProjectPermissionOverrides());
        if (granting) requireGrantedScope(user.getId());
        ensureAtLeastOneAdministrator();
        appendAudit(user.getId(), user.getUsername(),
                request.getId() == null ? "ACCOUNT_CREATE" : "ACCOUNT_UPDATE",
                null);
        return toUserDetail(user);
    }

    @Transactional
    public ConsoleUserDetail saveUserPermissions(
            Long userId,
            ConsoleUserPermissionRequest request,
            String operator) {
        lockAccounts();
        if (accessGuard != null) accessGuard.require("account:role-assign");
        requireAccountTarget(userId, true);
        ConsoleUser user = requireUser(userId);
        if (request != null) applyProjectPolicy(user, request.getProjectAccessMode(), request.getGlobalAccessible(), request.getGlobalEditable());
        replaceUserPermissions(userId,
                request == null ? null : request.getRoleIds(),
                request == null ? null : request.getPermissionOverrides(),
                operator);
        replaceProjects(userId, request == null ? null : request.getProjectIds(), operator);
        replaceProjectPermissions(userId, request == null ? null : request.getProjectPermissionOverrides());
        bumpPermissionVersion(user, operator);
        requireGrantedScope(userId);
        ensureAtLeastOneAdministrator();
        appendAudit(userId, user.getUsername(),
                "ACCOUNT_PERMISSION_UPDATE", null);
        return toUserDetail(user);
    }

    @Transactional
    public void changeUserStatus(Long userId, Integer status, String operator) {
        lockAccounts();
        if (status == null || (status != 0 && status != 1)) {
            throw new IllegalArgumentException("账户状态必须为0或1");
        }
        ConsoleUser user = requireUser(userId);
        if (status == 0 && userId.equals(systemAdministratorId())) throw new IllegalArgumentException("系统唯一超级管理员不能停用");
        if (status == 0 && isEnabledAdministrator(userId)
                && countOtherEnabledAdministrators(userId) == 0) {
            throw new LastAdministratorException();
        }
        requireAccountTarget(userId, false);
        persistUserStatus(user, status, operator);
        appendAudit(userId, user.getUsername(),
                status == 1 ? "ACCOUNT_ENABLE" : "ACCOUNT_DISABLE", null);
    }

    @Transactional
    public void resetPassword(Long userId, String rawPassword, String operator) {
        resetPassword(userId, rawPassword, null, null, operator);
    }

    @Transactional
    public void resetPassword(Long userId, String rawPassword, String sftpPasswordAction,
                              String sftpPassword, String operator) {
        lockAccounts();
        requireAccountTarget(userId, false);
        requirePasswordResetPermission(userId);
        if (rawPassword == null || rawPassword.length() < 8) {
            throw new IllegalArgumentException("密码不能少于8位");
        }
        ConsoleUser user = requireUser(userId);
        changeSftpPassword(user, sftpPasswordAction, sftpPassword);
        persistPasswordHash(user, BCrypt.hashpw(rawPassword), operator);
        appendAudit(userId, user.getUsername(), "ACCOUNT_PASSWORD_RESET", null);
    }

    private void changeSftpPassword(ConsoleUser user, String action, String password) {
        if (action != null || password != null && !password.isEmpty()) requireSftpPermission(user.getId());
        sftpAccounts.changePassword(user.getId(), user.getPasswordHash(), action, password);
    }

    private void requireSftpPermission(Long allowOwnPasswordChange) {
        var actor = projectAccess.current();
        if (actor == null || actor.userId() == null ||
                !(actor.userId().equals(allowOwnPasswordChange) || actor.globalCan("system:sftp-accounts"))) {
            throw new ConsoleAccessDeniedException("system:sftp-accounts");
        }
    }

    @Transactional
    public void configureSftp(Long userId, EngineSftpAccounts.AccessMode mode, String publicKey, boolean revoke,
                              long revision, EngineSftpAccounts.AuthMode authMode, String password, String operator) {
        requireSftpPermission(null);
        lockAccounts();
        requireAccountTarget(userId, false);
        ConsoleUser user = requireUser(userId);
        if (!java.util.Objects.equals(user.getPermissionVersion(), revision)) throw new IllegalStateException("账户已变更，请刷新后重试");
        if (revoke && mode != null) throw new IllegalArgumentException("关闭 SFTP 时不能同时设置读写权限");
        sftpAccounts.configure(userId, publicKey, revoke, authMode, password);
        if (!revoke) sftpAccounts.setMode(userId, mode);
        bumpPermissionVersion(user, operator);
        appendAudit(userId, user.getUsername(), revoke ? "SFTP_ACCESS_REVOKE" : "SFTP_ACCESS_UPDATE",
                revoke ? null : "{\"mode\":\"" + mode.name() + "\"}");
    }

    /** 账户安全锁内按稳定 ID 保护系统超管，并核验变更前的权限范围。 */
    private void requireAccountTarget(Long target, boolean granting) {
        var actor = projectAccess == null ? null : projectAccess.current();
        if (actor == null) return;
        Long owner = systemAdministratorId();
        if (target.equals(owner) && (granting || !target.equals(actor.userId())))
            throw new ConsoleAccessDeniedException("禁止代管系统超管的凭据和权限");
        if (target.equals(actor.userId())) {
            if (granting) throw new ConsoleAccessDeniedException("不能调整本人的授权");
            return;
        }
        if (!java.util.Objects.equals(owner, actor.userId()) || owner == null)
            ConsoleDelegation.requireCovered(actor, permissionService.configuredScope(target));
    }

    /** 整份授权生效后在同一事务内复核，覆盖角色继承、移除拒绝项和扩展项目范围。 */
    private void requireGrantedScope(Long target) {
        var actor = projectAccess == null ? null : projectAccess.current();
        if (actor == null || actor.userId() != null && actor.userId().equals(systemAdministratorId())) return;
        var assigned = permissionService.configuredScope(target);
        if (assigned.allProjects() && !actor.allProjects()
                || assigned.globalAccessible() && !actor.globalAccessible()
                || assigned.globalAccessible() && assigned.globalEditable() && !actor.globalEditable()
                || !assigned.projectIds().stream().allMatch(actor::allowsProject)
                || !assigned.projectOverrides().keySet().stream().allMatch(actor::allowsProject))
            throw new ConsoleAccessDeniedException("授权范围超出本人可管理的项目或全局范围");
        ConsoleDelegation.requireCovered(actor, assigned);
    }

    private void requireRoleTarget(Long roleId, List<String> requested) {
        var actor = projectAccess == null ? null : projectAccess.current();
        if (actor == null) return;
        if (roleId != null && "SUPER_ADMIN".equals(requireRole(roleId).getRoleCode()))
            throw new ConsoleAccessDeniedException("不能修改系统超管角色");
        if (actor.userId() != null && actor.userId().equals(systemAdministratorId())) return;
        if (roleId != null) {
            ConsoleDelegation.requireRole(actor, permissionCodesForRoles(List.of(roleId)));
            for (var member : userRoleMapper.selectList(new LambdaQueryWrapper<ConsoleUserRole>()
                    .eq(ConsoleUserRole::getRoleId, roleId))) {
                requireAccountTarget(member.getUserId(), true);
            }
        }
        if (requested != null) ConsoleDelegation.requireRole(actor, new LinkedHashSet<>(requested));
    }

    private void requirePasswordResetPermission(Long userId) {
        if (accessGuard == null) return;
        accessGuard.require("account:password-reset");
        var scope = projectAccess == null ? null : projectAccess.current();
        if (scope != null && java.util.Objects.equals(scope.userId(), userId)) {
            accessGuard.require("account:password-change");
        }
    }

    public List<ConsoleRoleDetail> listRoles() {
        List<ConsoleRole> roles = roleMapper.selectList(
                new LambdaQueryWrapper<ConsoleRole>()
                        .orderByAsc(ConsoleRole::getRoleCode));
        List<ConsoleRoleDetail> result = new ArrayList<>(roles.size());
        for (ConsoleRole role : roles) {
            result.add(toRoleDetail(role));
        }
        return result;
    }

    @Transactional
    public ConsoleRoleDetail saveRole(ConsoleRoleSaveRequest request,
                                      String operator) {
        lockAccounts();
        if (request == null || request.getRoleCode() == null
                || request.getRoleCode().isBlank()
                || request.getRoleName() == null
                || request.getRoleName().isBlank()) {
            throw new IllegalArgumentException("角色编码和名称不能为空");
        }
        ConsoleRole role;
        requireRoleTarget(request.getId(), request.getPermissionCodes());
        validateStatus(request.getStatus());
        if (request.getId() == null) {
            if ("SUPER_ADMIN".equalsIgnoreCase(request.getRoleCode().trim())) throw new IllegalArgumentException("系统角色编码不可用于新建角色");
            ReservedContentCode.requireAllowed(request.getRoleCode());
            role = new ConsoleRole();
            role.setRoleCode(request.getRoleCode().trim());
            role.setRoleName(request.getRoleName().trim());
            role.setDescription(request.getDescription());
            role.setStatus(request.getStatus() == null ? 1 : request.getStatus());
            role.setSystemRole(0);
            role.setCreateBy(operator);
            role.setUpdateBy(operator);
            roleMapper.insert(role);
        } else {
            role = requireRole(request.getId());
            if (!"SUPER_ADMIN".equals(role.getRoleCode()) && "SUPER_ADMIN".equalsIgnoreCase(request.getRoleCode().trim())) {
                throw new IllegalArgumentException("系统角色编码不可用于其他角色");
            }
            if (!Integer.valueOf(1).equals(role.getSystemRole())) ReservedContentCode.requireAllowed(request.getRoleCode());
            if (Integer.valueOf(1).equals(role.getSystemRole()) && !role.getRoleCode().equals(request.getRoleCode().trim())) {
                throw new IllegalArgumentException("系统角色编码不可修改");
            }
            role.setRoleCode(request.getRoleCode().trim());
            role.setRoleName(request.getRoleName().trim());
            role.setDescription(request.getDescription());
            if (request.getStatus() != null) {
                role.setStatus(request.getStatus());
            }
            role.setUpdateBy(operator);
            if ("SUPER_ADMIN".equals(role.getRoleCode()) && Integer.valueOf(0).equals(role.getStatus())) {
                throw new IllegalArgumentException("系统超级管理员角色不能停用");
            }
            roleMapper.updateById(role);
        }
        if (request.getPermissionCodes() != null) {
            replaceRolePermissions(role.getId(),
                    request.getPermissionCodes(), operator);
        }
        bumpRoleMemberPermissionVersions(role.getId(), operator);
        ensureAtLeastOneAdministrator();
        appendAudit(null, operator,
                request.getId() == null ? "ROLE_CREATE" : "ROLE_UPDATE",
                role.getRoleCode());
        return toRoleDetail(role);
    }

    @Transactional
    public void changeRoleStatus(Long roleId, Integer status, String operator) {
        lockAccounts();
        if (status == null || (status != 0 && status != 1)) {
            throw new IllegalArgumentException("角色状态必须为0或1");
        }
        requireRoleTarget(roleId, null);
        ConsoleRole role = requireRole(roleId);
        if (status == 0 && "SUPER_ADMIN".equals(role.getRoleCode())) throw new IllegalArgumentException("系统超级管理员角色不能停用");
        role.setStatus(status);
        role.setUpdateBy(operator);
        roleMapper.updateById(role);
        bumpRoleMemberPermissionVersions(roleId, operator);
        ensureAtLeastOneAdministrator();
        appendAudit(null, operator,
                status == 1 ? "ROLE_ENABLE" : "ROLE_DISABLE",
                role.getRoleCode());
    }

    public List<ConsolePermission> listPermissions() {
        var catalog = permissionMapper.selectList(
                new LambdaQueryWrapper<ConsolePermission>()
                        .eq(ConsolePermission::getStatus, 1)
                        .in(ConsolePermission::getPermissionCode, com.hengshucredit.rule.server.security.ConsolePermissionCodes.allCodes())
                        .orderByAsc(ConsolePermission::getSortOrder));
        catalog.forEach(item -> item.setProjectAssignable(com.hengshucredit.rule.server.security.ConsoleProjectAccess.isProjectPermission(item.getPermissionCode())));
        return catalog;
    }

    protected ConsoleUser requireUser(Long userId) {
        ConsoleUser user = userMapper.selectById(userId);
        if (user == null || user.getMergedIntoUserId() != null) throw new IllegalArgumentException("账户不存在或已合并至系统超级管理员");
        return user;
    }

    protected Long systemAdministratorId() { return userMapper.administratorUserId(); }

    protected boolean isEnabledAdministrator(Long userId) {
        ConsoleUser user = userMapper.selectById(userId);
        if (user == null || !Integer.valueOf(1).equals(user.getStatus())) {
            return false;
        }
        Set<String> permissions = permissionService.effectivePermissions(userId);
        return permissions.contains(ACCOUNT_MANAGE)
                && permissions.contains(ROLE_MANAGE);
    }

    protected long countOtherEnabledAdministrators(Long userId) {
        long count = 0L;
        for (ConsoleUser user : userMapper.selectList(
                new LambdaQueryWrapper<ConsoleUser>()
                        .eq(ConsoleUser::getStatus, 1)
                        .ne(ConsoleUser::getId, userId))) {
            if (isEnabledAdministrator(user.getId())) {
                count++;
            }
        }
        return count;
    }

    protected void persistUserStatus(ConsoleUser user, Integer status,
                                     String operator) {
        user.setStatus(status);
        if (status == 0 && "PENDING".equals(user.getRegistrationStatus())) user.setRegistrationStatus("DISABLED");
        user.setPermissionVersion(nextPermissionVersion(user));
        user.setUpdateBy(operator);
        userMapper.updateById(user);
        revokeTokens(user.getId());
    }

    protected void persistPasswordHash(ConsoleUser user, String passwordHash,
                                       String operator) {
        user.setPasswordHash(passwordHash);
        user.setPermissionVersion(nextPermissionVersion(user));
        user.setUpdateBy(operator);
        userMapper.updateById(user);
        revokeTokens(user.getId());
    }

    protected void appendAudit(Long userId, String username, String action,
                               String details) {
        if (auditLogMapper == null) return;
        ConsoleSecurityAuditLog log = new ConsoleSecurityAuditLog();
        log.setUserId(userId);
        log.setUsername(username);
        log.setAction(action);
        log.setTargetType(action.startsWith("ROLE") ? "CONSOLE_ROLE" : "CONSOLE_USER");
        log.setDetailsJson(details);
        auditLogMapper.insert(log);
    }

    private void replaceUserPermissions(Long userId,
                                        List<Long> roleIds,
                                        Map<String, String> overrides,
                                        String operator) {
        if (roleIds != null) {
            Long ownerId = systemAdministratorId();
            boolean superAdministratorSelected = false;
            for (Long roleId : new LinkedHashSet<>(roleIds)) {
                if ("SUPER_ADMIN".equals(requireRole(roleId).getRoleCode())) superAdministratorSelected = true;
            }
            if (superAdministratorSelected && !userId.equals(ownerId)) {
                throw new IllegalArgumentException("系统只允许一个超级管理员，请使用现有超管或账号恢复流程");
            }
            if (userId.equals(ownerId) && !superAdministratorSelected) {
                throw new IllegalArgumentException("不能移除系统唯一超级管理员的身份");
            }
            userRoleMapper.delete(new LambdaQueryWrapper<ConsoleUserRole>()
                    .eq(ConsoleUserRole::getUserId, userId));
            for (Long roleId : new LinkedHashSet<>(roleIds)) {
                ConsoleRole role = requireRole(roleId);
                if (!Integer.valueOf(1).equals(role.getStatus())) {
                    throw new IllegalArgumentException("不能分配已停用角色");
                }
                ConsoleUserRole membership = new ConsoleUserRole();
                membership.setUserId(userId);
                membership.setRoleId(roleId);
                membership.setCreateBy(operator);
                userRoleMapper.insert(membership);
            }
        }
        if (overrides != null) {
            overrideMapper.delete(
                    new LambdaQueryWrapper<ConsoleUserPermissionOverride>()
                            .eq(ConsoleUserPermissionOverride::getUserId, userId));
            Map<String, ConsolePermission> permissions = permissionsByCode();
            for (Map.Entry<String, String> entry : overrides.entrySet()) {
                String effect = normalizeEffect(entry.getValue());
                ConsolePermission permission = permissions.get(entry.getKey());
                if (permission == null) {
                    throw new IllegalArgumentException(
                            "权限不存在: " + entry.getKey());
                }
                ConsoleUserPermissionOverride row =
                        new ConsoleUserPermissionOverride();
                row.setUserId(userId);
                row.setPermissionId(permission.getId());
                row.setEffect(effect);
                row.setCreateBy(operator);
                row.setUpdateBy(operator);
                overrideMapper.insert(row);
            }
        }
    }

    private void replaceRolePermissions(Long roleId,
                                        List<String> permissionCodes,
                                        String operator) {
        rolePermissionMapper.delete(
                new LambdaQueryWrapper<ConsoleRolePermission>()
                        .eq(ConsoleRolePermission::getRoleId, roleId));
        Map<String, ConsolePermission> permissions = permissionsByCode();
        for (String code : new LinkedHashSet<>(permissionCodes)) {
            ConsolePermission permission = permissions.get(code);
            if (permission == null) {
                throw new IllegalArgumentException("权限不存在: " + code);
            }
            ConsoleRolePermission grant = new ConsoleRolePermission();
            grant.setRoleId(roleId);
            grant.setPermissionId(permission.getId());
            grant.setCreateBy(operator);
            rolePermissionMapper.insert(grant);
        }
    }

    private ConsoleUserDetail toUserDetail(ConsoleUser user) {
        var states = userMapper.accountStates(List.of(user.getId()));
        return toUserDetail(user, states.isEmpty() ? null : states.get(0));
    }

    private ConsoleUserDetail toUserDetail(ConsoleUser user, AccountState state) {
        List<ConsoleUserRole> memberships = userRoleMapper.selectList(
                new LambdaQueryWrapper<ConsoleUserRole>()
                        .eq(ConsoleUserRole::getUserId, user.getId()));
        List<Long> roleIds = memberships.stream()
                .map(ConsoleUserRole::getRoleId).distinct().toList();
        List<ConsoleRole> roles = roleIds.isEmpty()
                ? Collections.emptyList() : roleMapper.selectByIds(roleIds);
        Set<String> inherited = permissionCodesForRoles(
                enabledRoleIds(roles));
        Map<String, String> overrides = overrideCodes(user.getId());
        ConsoleUserDetail detail = new ConsoleUserDetail();
        detail.setId(user.getId());
        detail.setSftpAuthMode(state == null ? null : state.sftpAuthMode());
        detail.setUsername(user.getUsername());
        detail.setDisplayName(user.getDisplayName());
        detail.setEmail(user.getEmail());
        detail.setEmailVerifiedAt(user.getEmailVerifiedAt());
        detail.setRegistrationStatus(user.getRegistrationStatus());
        detail.setStatus(user.getStatus());
        detail.setPermissionVersion(user.getPermissionVersion());
        detail.setProjectAccessMode("SELECTED".equals(user.getProjectAccessMode()) ? "SELECTED" : "ALL");
        detail.setGlobalAccessible(!Boolean.FALSE.equals(user.getGlobalAccessible()));
        detail.setGlobalEditable(!Boolean.FALSE.equals(user.getGlobalEditable()));
        detail.setProjectPermissionOverrides(permissionService.projectOverrides(user.getId()));
        var legacyLogin = user.getLastLoginTime();
        var latestLogin = state == null ? null : state.lastLoginTime();
        detail.setLastLoginTime(latestLogin != null && (legacyLogin == null || latestLogin.isAfter(legacyLogin))
                ? latestLogin : legacyLogin);
        detail.setRoleIds(roleIds);
        detail.setRoleCodes(roles.stream().map(ConsoleRole::getRoleCode).toList());
        detail.setInheritedPermissions(inherited);
        detail.setPermissionOverrides(overrides);
        detail.setProjectIds(userProjectMapper == null ? List.of() : userProjectMapper.selectList(
                new LambdaQueryWrapper<com.hengshucredit.rule.model.entity.ConsoleUserProject>()
                        .eq(com.hengshucredit.rule.model.entity.ConsoleUserProject::getUserId, user.getId()))
                .stream().map(com.hengshucredit.rule.model.entity.ConsoleUserProject::getProjectId).toList());
        detail.setEffectivePermissions(new com.hengshucredit.rule.server.security.ConsoleProjectAccess.Scope(user.getId(),
                Set.copyOf(detail.getProjectIds()), permissionService.merge(inherited, overrides),
                "ALL".equals(detail.getProjectAccessMode()), detail.getGlobalAccessible(), detail.getGlobalEditable(), detail.getProjectPermissionOverrides()).availablePermissions());
        return detail;
    }

    public List<com.hengshucredit.rule.server.mapper.ConsoleUserProjectMapper.ProjectOption> projectOptions() {
        var actor = projectAccess == null ? null : projectAccess.current();
        var options = userProjectMapper.grantOptions();
        if (actor == null || actor.allProjects() || actor.userId() != null && actor.userId().equals(systemAdministratorId())) return options;
        return options.stream().filter(option -> actor.allowsProject(option.id())).toList();
    }

    private void replaceProjects(Long userId, List<Long> projectIds, String operator) {
        if (projectIds == null) return;
        Set<Long> unique = new LinkedHashSet<>(projectIds);
        for (Long projectId : unique) {
            if (projectId == null || projectId <= 0 || userProjectMapper.grantTargetExists(projectId) != 1) {
                throw new IllegalArgumentException("授权项目不存在或已删除");
            }
        }
        userProjectMapper.delete(new LambdaQueryWrapper<com.hengshucredit.rule.model.entity.ConsoleUserProject>()
                .eq(com.hengshucredit.rule.model.entity.ConsoleUserProject::getUserId, userId));
        for (Long projectId : unique) {
            var grant = new com.hengshucredit.rule.model.entity.ConsoleUserProject();
            grant.setUserId(userId); grant.setProjectId(projectId); grant.setCreateBy(operator);
            userProjectMapper.insert(grant);
        }
    }

    private void applyProjectPolicy(ConsoleUser user, String mode, Boolean globalAccessible, Boolean globalEditable) {
        if (mode != null && !Set.of("ALL", "SELECTED").contains(mode)) throw new IllegalArgumentException("项目范围必须为 ALL 或 SELECTED");
        if (mode != null) user.setProjectAccessMode(mode);
        else if (user.getProjectAccessMode() == null) user.setProjectAccessMode("ALL");
        if (globalAccessible != null) user.setGlobalAccessible(globalAccessible);
        else if (user.getGlobalAccessible() == null) user.setGlobalAccessible(true);
        if (globalEditable != null) user.setGlobalEditable(globalEditable);
        else if (user.getGlobalEditable() == null) user.setGlobalEditable(true);
    }

    private void replaceProjectPermissions(Long userId, Map<Long, Map<String, String>> overrides) {
        if (overrides == null) return;
        Map<String, ConsolePermission> catalogue = permissionsByCode();
        var rows = new ArrayList<com.hengshucredit.rule.model.entity.ConsoleUserProjectPermission>();
        for (var project : overrides.entrySet()) {
            if (project.getKey() == null || project.getKey() <= 0 || userProjectMapper.grantTargetExists(project.getKey()) != 1) throw new IllegalArgumentException("配置权限的项目不存在");
            if (project.getValue() == null) throw new IllegalArgumentException("项目权限配置不能为空");
            for (var override : project.getValue().entrySet()) {
                ConsolePermission permission = catalogue.get(override.getKey());
                if (permission == null || !com.hengshucredit.rule.server.security.ConsoleProjectAccess.isProjectPermission(override.getKey())) {
                    throw new IllegalArgumentException("该权限不支持按项目配置: " + override.getKey());
                }
                var row = new com.hengshucredit.rule.model.entity.ConsoleUserProjectPermission();
                row.setUserId(userId); row.setProjectId(project.getKey()); row.setPermissionId(permission.getId()); row.setEffect(normalizeEffect(override.getValue()));
                rows.add(row);
            }
        }
        projectPermissionMapper.delete(new LambdaQueryWrapper<com.hengshucredit.rule.model.entity.ConsoleUserProjectPermission>()
                .eq(com.hengshucredit.rule.model.entity.ConsoleUserProjectPermission::getUserId, userId));
        rows.forEach(projectPermissionMapper::insert);
    }

    protected List<Long> enabledRoleIds(List<ConsoleRole> roles) {
        if (roles == null || roles.isEmpty()) {
            return Collections.emptyList();
        }
        return roles.stream()
                .filter(role -> Integer.valueOf(1)
                        .equals(role.getStatus()))
                .map(ConsoleRole::getId)
                .distinct()
                .toList();
    }

    private ConsoleRoleDetail toRoleDetail(ConsoleRole role) {
        ConsoleRoleDetail detail = new ConsoleRoleDetail();
        detail.setId(role.getId());
        detail.setRoleCode(role.getRoleCode());
        detail.setRoleName(role.getRoleName());
        detail.setDescription(role.getDescription());
        detail.setStatus(role.getStatus());
        detail.setSystemRole(role.getSystemRole());
        detail.setPermissionCodes(new ArrayList<>(
                permissionCodesForRoles(List.of(role.getId()))));
        Long memberCount = userRoleMapper.selectCount(
                new LambdaQueryWrapper<ConsoleUserRole>()
                        .eq(ConsoleUserRole::getRoleId, role.getId()));
        detail.setMemberCount(memberCount == null ? 0L : memberCount);
        return detail;
    }

    private Set<String> permissionCodesForRoles(List<Long> roleIds) {
        if (roleIds == null || roleIds.isEmpty()) return Collections.emptySet();
        List<ConsoleRolePermission> grants = rolePermissionMapper.selectList(
                new LambdaQueryWrapper<ConsoleRolePermission>()
                        .in(ConsoleRolePermission::getRoleId, roleIds));
        if (grants.isEmpty()) return Collections.emptySet();
        List<Long> permissionIds = grants.stream()
                .map(ConsoleRolePermission::getPermissionId)
                .distinct().toList();
        LinkedHashSet<String> codes = new LinkedHashSet<>();
        for (ConsolePermission permission
                : permissionMapper.selectByIds(permissionIds)) {
            if (Integer.valueOf(1).equals(permission.getStatus())
                    && com.hengshucredit.rule.server.security.ConsolePermissionCodes.allCodes().contains(permission.getPermissionCode())) {
                codes.add(permission.getPermissionCode());
            }
        }
        return codes;
    }

    private Map<String, String> overrideCodes(Long userId) {
        List<ConsoleUserPermissionOverride> rows = overrideMapper.selectList(
                new LambdaQueryWrapper<ConsoleUserPermissionOverride>()
                        .eq(ConsoleUserPermissionOverride::getUserId, userId));
        if (rows.isEmpty()) return Collections.emptyMap();
        Map<Long, String> codes = new LinkedHashMap<>();
        for (ConsolePermission permission : permissionMapper.selectByIds(
                rows.stream().map(ConsoleUserPermissionOverride::getPermissionId)
                        .distinct().toList())) {
            if (com.hengshucredit.rule.server.security.ConsolePermissionCodes.allCodes().contains(permission.getPermissionCode()))
                codes.put(permission.getId(), permission.getPermissionCode());
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (ConsoleUserPermissionOverride row : rows) {
            String code = codes.get(row.getPermissionId());
            if (code != null) result.put(code, row.getEffect());
        }
        return result;
    }

    private Map<String, ConsolePermission> permissionsByCode() {
        Map<String, ConsolePermission> result = new LinkedHashMap<>();
        for (ConsolePermission permission : listPermissions()) {
            result.put(permission.getPermissionCode(), permission);
        }
        return result;
    }

    private void bumpPermissionVersion(ConsoleUser user, String operator) {
        user.setPermissionVersion(nextPermissionVersion(user));
        user.setUpdateBy(operator);
        userMapper.updateById(user);
    }

    private long nextPermissionVersion(ConsoleUser user) {
        return user.getPermissionVersion() == null
                ? 1L : user.getPermissionVersion() + 1L;
    }

    private void bumpRoleMemberPermissionVersions(Long roleId, String operator) {
        List<ConsoleUserRole> memberships = userRoleMapper.selectList(
                new LambdaQueryWrapper<ConsoleUserRole>()
                        .eq(ConsoleUserRole::getRoleId, roleId));
        for (ConsoleUserRole membership : memberships) {
            ConsoleUser user = userMapper.selectById(membership.getUserId());
            if (user != null) bumpPermissionVersion(user, operator);
        }
    }

    private void ensureAtLeastOneAdministrator() {
        for (ConsoleUser user : userMapper.selectList(
                new LambdaQueryWrapper<ConsoleUser>()
                        .eq(ConsoleUser::getStatus, 1))) {
            if (isEnabledAdministrator(user.getId())) return;
        }
        throw new LastAdministratorException();
    }

    private ConsoleRole requireRole(Long roleId) {
        ConsoleRole role = roleMapper.selectById(roleId);
        if (role == null) throw new IllegalArgumentException("角色不存在");
        return role;
    }

    private String normalizeEffect(String effect) {
        if (effect == null) throw new IllegalArgumentException("权限覆盖类型不能为空");
        String normalized = effect.toUpperCase(Locale.ROOT);
        if (!"ALLOW".equals(normalized) && !"DENY".equals(normalized)) {
            throw new IllegalArgumentException("权限覆盖类型必须为ALLOW或DENY");
        }
        return normalized;
    }

    private String displayName(ConsoleUserSaveRequest request) {
        return request.getDisplayName() == null
                || request.getDisplayName().isBlank()
                ? request.getUsername().trim() : request.getDisplayName().trim();
    }

    private String normalizeEmail(String email) {
        if (email == null || email.isBlank()) return null;
        String value = email.trim().toLowerCase(Locale.ROOT);
        if (value.length() > 256 || !value.matches("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")) throw new IllegalArgumentException("请输入有效邮箱");
        return value;
    }

    private void validateStatus(Integer status) {
        if (status != null && status != 0 && status != 1) throw new IllegalArgumentException("状态必须为0或1");
    }

    private void lockAccounts() {
        if (userMapper != null && userMapper.lockSecurity() == null) throw new IllegalStateException("账户安全锁未初始化");
    }

    private void revokeTokens(Long userId) {
        tokenMapper.update(null, new LambdaUpdateWrapper<ConsoleAccountToken>()
                .eq(ConsoleAccountToken::getUserId, userId).isNull(ConsoleAccountToken::getConsumedAt)
                .set(ConsoleAccountToken::getConsumedAt, java.time.LocalDateTime.now()));
    }

    @Data
    public static class ConsoleUserDetail {
        private String sftpAuthMode;
        private List<Long> projectIds;
        private String projectAccessMode;
        private Boolean globalAccessible;
        private Boolean globalEditable;
        private Map<Long, Map<String, String>> projectPermissionOverrides;
        private Long id;
        private String username;
        private String displayName;
        private String email;
        private java.time.LocalDateTime emailVerifiedAt;
        private String registrationStatus;
        private Integer status;
        private Long permissionVersion;
        private java.time.LocalDateTime lastLoginTime;
        private List<Long> roleIds;
        private List<String> roleCodes;
        private Set<String> inheritedPermissions;
        private Map<String, String> permissionOverrides;
        private Set<String> effectivePermissions;
    }

    @Data
    public static class ConsoleRoleDetail {
        private Long id;
        private String roleCode;
        private String roleName;
        private String description;
        private Integer status;
        private Integer systemRole;
        private List<String> permissionCodes;
        private Long memberCount;
    }

    public static class LastAdministratorException extends IllegalStateException {
        public LastAdministratorException() {
            super("LAST_ADMIN_PROTECTION");
        }
    }
}
