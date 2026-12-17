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

/** 管理控制台账户、角色和项目授权。涉及密码、角色分配等敏感操作时单独校验权限。 */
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

    /**
     * 查询控制台账户及其可见的角色信息。
     *
     * @return 控制台账户详情列表
     */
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

    /**
     * 读取账户。
     *
     * @param userId 控制台账户主键
     * @return 控制台账户详情
     */
    public ConsoleUserDetail getUser(Long userId) {
        return toUserDetail(requireUser(userId));
    }

    /**
     * 按操作权限新增或修改账户，敏感授权另行核验。
     *
     * @param request 控制台账户保存请求
     * @param operator 当前操作人标识
     * @return 控制台账户详情
     */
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

    /**
     * 保存账户级权限及项目范围覆盖。
     *
     * @param userId 控制台账户主键
     * @param request 控制台账户权限请求
     * @param operator 当前操作人标识
     * @return 控制台账户详情
     */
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

    /**
     * 切换账户启用状态并更新会话授权依据。
     *
     * @param userId 控制台账户主键
     * @param status 状态值
     * @param operator 当前操作人标识
     */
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

    /**
     * 校验重置权限后更新目标账户密码。
     *
     * @param userId 控制台账户主键
     * @param rawPassword 原始密码
     * @param operator 当前操作人标识
     */
    @Transactional
    public void resetPassword(Long userId, String rawPassword, String operator) {
        resetPassword(userId, rawPassword, null, null, operator);
    }

    /**
     * 校验重置权限后更新目标账户密码。
     *
     * @param userId 控制台账户主键
     * @param rawPassword 原始密码
     * @param sftpPasswordAction SFTP密码动作
     * @param sftpPassword SFTP密码
     * @param operator 当前操作人标识
     * @throws IllegalArgumentException 密码不能少于8位
     */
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

    /**
     * 更新账户用于SFTP登录的口令。供 {@code saveUser} 使用。
     *
     * @param user 控制台账户记录
     * @param action 本次操作类型
     * @param password 本次认证或配置使用的口令
     */
    private void changeSftpPassword(ConsoleUser user, String action, String password) {
        if (action != null || password != null && !password.isEmpty()) requireSftpPermission(user.getId());
        sftpAccounts.changePassword(user.getId(), user.getPasswordHash(), action, password);
    }

    /**
     * 核实是否允许管理该账户的SFTP访问。供 {@code saveUser} 使用。
     *
     * @param allowOwnPasswordChange 允许自己的密码变更
     */
    private void requireSftpPermission(Long allowOwnPasswordChange) {
        var actor = projectAccess.current();
        if (actor == null || actor.userId() == null ||
                !(actor.userId().equals(allowOwnPasswordChange) || actor.globalCan("system:sftp-accounts"))) {
            throw new ConsoleAccessDeniedException("system:sftp-accounts");
        }
    }

    /**
     * 设置账户的SFTP访问能力及登录配置。
     *
     * @param userId 控制台账户主键
     * @param mode 处理模式
     * @param publicKey 公开键
     * @param revoke 是否撤销
     * @param revision 参与本次操作的规则修订
     * @param authMode 鉴权模式
     * @param password 本次认证或配置使用的口令
     * @param operator 当前操作人标识
     * @throws IllegalStateException 账户已变更，请刷新后重试
     * @throws IllegalArgumentException 关闭 SFTP 时不能同时设置读写权限
     */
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

    /**
     * 在修改账户凭据或权限前核对管理范围，保护唯一超管身份并禁止自行扩大授权。
     *
     * @param target 被管理账户主键
     * @param granting 是否涉及角色或权限授予
     */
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

    /**
     * 在授权变更后复核目标实际可使用的范围，避免项目覆盖使其超出管理人的权限。
     *
     * @param target 需要复核的账户主键
     */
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

    /**
     * 修改角色前检查原权限、现有成员和将要赋予的新权限，禁止修改系统超管角色。
     *
     * @param roleId 已有角色主键，新增时为空
     * @param requested 本次准备授予的权限码
     */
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

    /**
     * 单独校验重置他人密码所需的权限。供 {@code saveUser} 使用。
     *
     * @param userId 控制台账户主键
     */
    private void requirePasswordResetPermission(Long userId) {
        if (accessGuard == null) return;
        accessGuard.require("account:password-reset");
        var scope = projectAccess == null ? null : projectAccess.current();
        if (scope != null && java.util.Objects.equals(scope.userId(), userId)) {
            accessGuard.require("account:password-change");
        }
    }

    /**
     * 列出可管理的控制台角色。
     *
     * @return 控制台角色详情列表
     */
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

    /**
     * 保存角色定义及其权限集合。
     *
     * @param request 控制台角色保存请求
     * @param operator 当前操作人标识
     * @return 控制台角色详情
     */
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

    /**
     * 切换角色状态并更新受影响账户的权限版本。
     *
     * @param roleId 角色主键
     * @param status 状态值
     * @param operator 当前操作人标识
     */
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

    /**
     * 查询可分配权限目录。调用入口见 {@code permissionsByCode}。
     *
     * @return 控制台权限列表
     */
    public List<ConsolePermission> listPermissions() {
        var catalog = permissionMapper.selectList(
                new LambdaQueryWrapper<ConsolePermission>()
                        .eq(ConsolePermission::getStatus, 1)
                        .in(ConsolePermission::getPermissionCode, com.hengshucredit.rule.server.security.ConsolePermissionCodes.allCodes())
                        .orderByAsc(ConsolePermission::getSortOrder));
        catalog.forEach(item -> item.setProjectAssignable(com.hengshucredit.rule.server.security.ConsoleProjectAccess.isProjectPermission(item.getPermissionCode())));
        return catalog;
    }

    /**
     * 按主键读取账户，记录不存在时拒绝继续操作。供 {@code saveUser} 使用。
     *
     * @param userId 控制台账户主键
     * @return 控制台账户
     * @throws IllegalArgumentException 账户不存在或已合并至系统超级管理员
     */
    protected ConsoleUser requireUser(Long userId) {
        ConsoleUser user = userMapper.selectById(userId);
        if (user == null || user.getMergedIntoUserId() != null) throw new IllegalArgumentException("账户不存在或已合并至系统超级管理员");
        return user;
    }

    /**
     * 取得系统唯一超级管理员的账户主键。
     *
     * @return 系统唯一超级管理员的账户主键
     */
    protected Long systemAdministratorId() { return userMapper.administratorUserId(); }

    /**
     * 判断目标账户是否仍是启用的管理员。供 {@code changeUserStatus} 使用。
     *
     * @param userId 控制台账户主键
     * @return 目标账户是否仍是启用的管理员
     */
    protected boolean isEnabledAdministrator(Long userId) {
        ConsoleUser user = userMapper.selectById(userId);
        if (user == null || !Integer.valueOf(1).equals(user.getStatus())) {
            return false;
        }
        Set<String> permissions = permissionService.effectivePermissions(userId);
        return permissions.contains(ACCOUNT_MANAGE)
                && permissions.contains(ROLE_MANAGE);
    }

    /**
     * 统计排除当前账户后的可用管理员人数。供 {@code changeUserStatus} 使用。
     *
     * @param userId 控制台账户主键
     * @return 除目标账户外仍可用的管理员数量
     */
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

    /**
     * 保存账户的启用或停用状态。供 {@code changeUserStatus} 使用。
     *
     * @param user 控制台账户记录
     * @param status 状态值
     * @param operator 当前操作人标识
     */
    protected void persistUserStatus(ConsoleUser user, Integer status,
                                     String operator) {
        user.setStatus(status);
        if (status == 0 && "PENDING".equals(user.getRegistrationStatus())) user.setRegistrationStatus("DISABLED");
        user.setPermissionVersion(nextPermissionVersion(user));
        user.setUpdateBy(operator);
        userMapper.updateById(user);
        revokeTokens(user.getId());
    }

    /**
     * 更新账户的密码摘要。供 {@code resetPassword} 使用。
     *
     * @param user 控制台账户记录
     * @param passwordHash 密码哈希
     * @param operator 当前操作人标识
     */
    protected void persistPasswordHash(ConsoleUser user, String passwordHash,
                                       String operator) {
        user.setPasswordHash(passwordHash);
        user.setPermissionVersion(nextPermissionVersion(user));
        user.setUpdateBy(operator);
        userMapper.updateById(user);
        revokeTokens(user.getId());
    }

    /**
     * 写入本次账户管理操作的审计记录。供 {@code saveRole} 使用。
     *
     * @param userId 控制台账户主键
     * @param username 登录账户名
     * @param action 本次操作类型
     * @param details 明细
     */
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

    /**
     * 用选定授权替换账户级权限配置。供 {@code saveUser} 使用。
     *
     * @param userId 控制台账户主键
     * @param roleIds 角色主键集合
     * @param overrides 覆盖配置
     * @param operator 当前操作人标识
     */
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

    /**
     * 用所选权限集合替换角色原有授权。供 {@code saveRole} 使用。
     *
     * @param roleId 角色主键
     * @param permissionCodes 权限编码
     * @param operator 当前操作人标识
     */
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

    /**
     * 将账户和关联授权整理为管理页详情。供 {@code saveUser} 使用。
     *
     * @param user 控制台账户记录
     * @return 控制台账户详情
     */
    private ConsoleUserDetail toUserDetail(ConsoleUser user) {
        var states = userMapper.accountStates(List.of(user.getId()));
        return toUserDetail(user, states.isEmpty() ? null : states.get(0));
    }

    /**
     * 将账户和关联授权整理为管理页详情。供 {@code saveUser} 使用。
     *
     * @param user 控制台账户记录
     * @param state 账户状态
     * @return 控制台账户详情
     */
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

    /**
     * 查询可以分配给目标账户的项目选项。
     *
     * @return 项目选项列表
     */
    public List<com.hengshucredit.rule.server.mapper.ConsoleUserProjectMapper.ProjectOption> projectOptions() {
        var actor = projectAccess == null ? null : projectAccess.current();
        var options = userProjectMapper.grantOptions();
        if (actor == null || actor.allProjects() || actor.userId() != null && actor.userId().equals(systemAdministratorId())) return options;
        return options.stream().filter(option -> actor.allowsProject(option.id())).toList();
    }

    /**
     * 替换账户的项目关联。供 {@code saveUser} 使用。
     *
     * @param userId 控制台账户主键
     * @param projectIds 允许涉及的项目主键集合
     * @param operator 当前操作人标识
     * @throws IllegalArgumentException 授权项目不存在或已删除
     */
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

    /**
     * 将项目访问方式和全局权限设置应用到账户。供 {@code saveUser} 使用。
     *
     * @param user 控制台账户记录
     * @param mode 处理模式
     * @param globalAccessible 是否允许访问全局资源
     * @param globalEditable 是否全局可编辑
     * @throws IllegalArgumentException 项目范围必须为 ALL 或 SELECTED
     */
    private void applyProjectPolicy(ConsoleUser user, String mode, Boolean globalAccessible, Boolean globalEditable) {
        if (mode != null && !Set.of("ALL", "SELECTED").contains(mode)) throw new IllegalArgumentException("项目范围必须为 ALL 或 SELECTED");
        if (mode != null) user.setProjectAccessMode(mode);
        else if (user.getProjectAccessMode() == null) user.setProjectAccessMode("ALL");
        if (globalAccessible != null) user.setGlobalAccessible(globalAccessible);
        else if (user.getGlobalAccessible() == null) user.setGlobalAccessible(true);
        if (globalEditable != null) user.setGlobalEditable(globalEditable);
        else if (user.getGlobalEditable() == null) user.setGlobalEditable(true);
    }

    /**
     * 保存各项目单独指定的权限覆盖。供 {@code saveUser} 使用。
     *
     * @param userId 控制台账户主键
     * @param overrides 覆盖配置
     */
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

    /**
     * 提取当前启用的角色主键。供 {@code toUserDetail} 使用。
     *
     * @param roles 控制台角色集合
     * @return 当前启用的角色主键
     */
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

    /**
     * 组装角色详情及其授权信息。供 {@code saveRole} 使用。
     *
     * @param role 角色
     * @return 控制台角色详情
     */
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

    /**
     * 根据角色集合汇总权限码。供 {@code toRoleDetail} 使用。
     *
     * @param roleIds 角色主键集合
     * @return 各角色授予的权限码
     */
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

    /**
     * 从覆盖配置中提取指定类型的权限码。供 {@code toUserDetail} 使用。
     *
     * @param userId 控制台账户主键
     * @return 按权限码索引的覆盖效果
     */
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

    /**
     * 以权限码为键整理权限定义。供 {@code replaceRolePermissions} 使用。
     *
     * @return 权限码到权限定义的映射
     */
    private Map<String, ConsolePermission> permissionsByCode() {
        Map<String, ConsolePermission> result = new LinkedHashMap<>();
        for (ConsolePermission permission : listPermissions()) {
            result.put(permission.getPermissionCode(), permission);
        }
        return result;
    }

    /**
     * 递增账户权限版本，使旧会话下次复核时失效。供 {@code saveUser} 使用。
     *
     * @param user 控制台账户记录
     * @param operator 当前操作人标识
     */
    private void bumpPermissionVersion(ConsoleUser user, String operator) {
        user.setPermissionVersion(nextPermissionVersion(user));
        user.setUpdateBy(operator);
        userMapper.updateById(user);
    }

    /**
     * 根据现有记录计算下一权限版本。供 {@code persistUserStatus} 使用。
     *
     * @param user 控制台账户记录
     * @return 下一个权限版本
     */
    private long nextPermissionVersion(ConsoleUser user) {
        return user.getPermissionVersion() == null
                ? 1L : user.getPermissionVersion() + 1L;
    }

    /**
     * 在角色授权变化后更新全部受影响账户的权限版本。供 {@code saveRole} 使用。
     *
     * @param roleId 角色主键
     * @param operator 当前操作人标识
     */
    private void bumpRoleMemberPermissionVersions(Long roleId, String operator) {
        List<ConsoleUserRole> memberships = userRoleMapper.selectList(
                new LambdaQueryWrapper<ConsoleUserRole>()
                        .eq(ConsoleUserRole::getRoleId, roleId));
        for (ConsoleUserRole membership : memberships) {
            ConsoleUser user = userMapper.selectById(membership.getUserId());
            if (user != null) bumpPermissionVersion(user, operator);
        }
    }

    /** 防止账户变更导致系统没有可用管理员。供 {@code saveRole} 使用。 */
    private void ensureAtLeastOneAdministrator() {
        for (ConsoleUser user : userMapper.selectList(
                new LambdaQueryWrapper<ConsoleUser>()
                        .eq(ConsoleUser::getStatus, 1))) {
            if (isEnabledAdministrator(user.getId())) return;
        }
        throw new LastAdministratorException();
    }

    /**
     * 按主键查找角色并检查是否存在。供 {@code saveRole} 使用。
     *
     * @param roleId 角色主键
     * @return 控制台角色
     */
    private ConsoleRole requireRole(Long roleId) {
        ConsoleRole role = roleMapper.selectById(roleId);
        if (role == null) throw new IllegalArgumentException("角色不存在");
        return role;
    }

    /**
     * 规范化授权覆盖的允许或拒绝标记。供 {@code replaceUserPermissions} 使用。
     *
     * @param effect 影响
     * @return 规范化的授权或拒绝标识
     */
    private String normalizeEffect(String effect) {
        if (effect == null) throw new IllegalArgumentException("权限覆盖类型不能为空");
        String normalized = effect.toUpperCase(Locale.ROOT);
        if (!"ALLOW".equals(normalized) && !"DENY".equals(normalized)) {
            throw new IllegalArgumentException("权限覆盖类型必须为ALLOW或DENY");
        }
        return normalized;
    }

    /**
     * 确定控制台展示的账户名称。供 {@code saveUser} 使用。
     *
     * @param request 控制台账户保存请求
     * @return 控制台展示的账户名称
     */
    private String displayName(ConsoleUserSaveRequest request) {
        return request.getDisplayName() == null
                || request.getDisplayName().isBlank()
                ? request.getUsername().trim() : request.getDisplayName().trim();
    }

    /**
     * 整理账户邮箱，供保存和唯一性检查使用。供 {@code saveUser} 使用。
     *
     * @param email 邮箱
     * @return 账户邮箱，无可用值时返回 null
     * @throws IllegalArgumentException 请输入有效邮箱
     */
    private String normalizeEmail(String email) {
        if (email == null || email.isBlank()) return null;
        String value = email.trim().toLowerCase(Locale.ROOT);
        if (value.length() > 256 || !value.matches("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")) throw new IllegalArgumentException("请输入有效邮箱");
        return value;
    }

    /**
     * 校验账户或角色的状态值。供 {@code saveRole} 使用。
     *
     * @param status 状态值
     * @throws IllegalArgumentException 状态必须为0或1
     */
    private void validateStatus(Integer status) {
        if (status != null && status != 0 && status != 1) throw new IllegalArgumentException("状态必须为0或1");
    }

    /**
     * 锁定账户安全状态，串行处理可能影响管理员可用性的变更。
     *
     * @throws IllegalStateException 账户安全锁未初始化
     */
    private void lockAccounts() {
        if (userMapper != null && userMapper.lockSecurity() == null) throw new IllegalStateException("账户安全锁未初始化");
    }

    /**
     * 撤销当前账户原有的访问令牌。供 {@code saveUser} 使用。
     *
     * @param userId 控制台账户主键
     */
    private void revokeTokens(Long userId) {
        tokenMapper.update(null, new LambdaUpdateWrapper<ConsoleAccountToken>()
                .eq(ConsoleAccountToken::getUserId, userId).isNull(ConsoleAccountToken::getConsumedAt)
                .set(ConsoleAccountToken::getConsumedAt, java.time.LocalDateTime.now()));
    }

    /** 控制台账户使用的控制台账户详情。 */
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

    /** 控制台账户使用的控制台角色详情。 */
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

    /** 在控制台账户过程中报告上次管理员问题，供调用方识别失败原因。 */
    public static class LastAdministratorException extends IllegalStateException {
        /** 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。 */
        public LastAdministratorException() {
            super("LAST_ADMIN_PROTECTION");
        }
    }
}
