package com.hengshucredit.rule.server.consolelogin;

import cn.hutool.crypto.digest.BCrypt;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.ConsolePermission;
import com.hengshucredit.rule.model.entity.ConsoleRole;
import com.hengshucredit.rule.model.entity.ConsoleRolePermission;
import com.hengshucredit.rule.model.entity.ConsoleSecurityAuditLog;
import com.hengshucredit.rule.model.entity.ConsoleUser;
import com.hengshucredit.rule.model.entity.ConsoleUserRole;
import com.hengshucredit.rule.server.mapper.ConsolePermissionMapper;
import com.hengshucredit.rule.server.mapper.ConsoleRoleMapper;
import com.hengshucredit.rule.server.mapper.ConsoleRolePermissionMapper;
import com.hengshucredit.rule.server.mapper.ConsoleSecurityAuditLogMapper;
import com.hengshucredit.rule.server.mapper.ConsoleUserMapper;
import com.hengshucredit.rule.server.mapper.ConsoleUserRoleMapper;
import com.hengshucredit.rule.server.security.ConsolePermissionCodes;
import com.hengshucredit.rule.server.security.ConsolePermissionService;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.mapper.ConsoleUserMapper.SessionRange;
import com.hengshucredit.rule.server.sftp.EngineSftpAccounts;
import com.hengshucredit.rule.server.system.SystemSettingsService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 使用持久化账户初始化唯一超管并验证登录，成功登录时更新权限目录和登录序号，后续请求可按主键重新核验身份。 */
@Service
public class DatabaseConsoleAccountService {

    private static final String SUPER_ADMIN_ROLE_CODE = "SUPER_ADMIN";

    @Resource
    private ConsoleUserMapper userMapper;
    @Resource
    private ConsoleRoleMapper roleMapper;
    @Resource
    private ConsolePermissionMapper permissionMapper;
    @Resource
    private ConsoleUserRoleMapper userRoleMapper;
    @Resource
    private ConsoleRolePermissionMapper rolePermissionMapper;
    @Resource
    private ConsoleSecurityAuditLogMapper auditLogMapper;
    @Resource
    private ConsolePermissionService permissionService;
    @Resource
    private EngineSftpAccounts sftpAccounts;

    /**
     * 判断是否需要引导用户进行首次注册。
     *
     * @return 没有永久初始化标记且用户表为空时为 true
     */
    public boolean initializationRequired() {
        return userMapper.initializedAt() == null && countUsers() == 0;
    }

    /**
     * 在账户安全锁内创建唯一超管和初始授权，并写入永久初始化标记。首次注册独立于普通邮箱注册。
     *
     * @param username 控制台登录名
     * @param displayName 页面显示的账户名称
     * @param password 待设置的新登录密码
     */
    @Transactional
    public void initializeAdministrator(String username, String displayName, String password) {
        String normalizedUsername = ConsoleAccountCredentialService.requireUsername(username);
        ConsoleAccountCredentialService.requirePassword(password);
        if (displayName != null && displayName.trim().length() > 128) throw new IllegalArgumentException("显示名称不能超过128位");
        if (userMapper.lockSecurity() == null) throw new IllegalStateException("账户安全锁未初始化");
        if (!initializationRequired()) throw new com.hengshucredit.rule.model.PlatformException(
                com.hengshucredit.rule.model.PlatformCode.PERMISSION_DENIED, "系统已初始化，请登录或使用管理员恢复");
        ConsoleUser user = createBootstrapUser(normalizedUsername, password);
        if (displayName != null && !displayName.isBlank()) user.setDisplayName(displayName.trim());
        persistBootstrapUser(user);
        if (userMapper.completeInitialization(user.getId()) != 1) throw new IllegalStateException("系统初始化状态已变化");
        appendAudit(user, "INITIALIZE_SUPER_ADMIN");
    }

    /**
     * 检查用户名、启用状态、注册及密码，成功后同步权限、记录登录序号和审计事件。
     *
     * @param username 控制台登录名
     * @param rawPassword 用户提交的登录密码原文
     * @return 包含当前角色与权限的认证结果，凭据失效时返回失败结果
     */
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public ConsoleLoginResult authenticate(String username, String rawPassword) {
        if (username == null || username.isBlank() || rawPassword == null) {
            return ConsoleLoginResult.failure();
        }
        String normalizedUsername = username.trim();
        ConsoleUser user = findUser(normalizedUsername);
        if (user == null || user.getMergedIntoUserId() != null || !Integer.valueOf(1).equals(user.getStatus())
                || (user.getRegistrationStatus() != null && !"ACTIVE".equals(user.getRegistrationStatus()))
                || !matchesPassword(rawPassword, user.getPasswordHash())) {
            return ConsoleLoginResult.failure();
        }
        synchronizePermissionCatalogForExistingUsers(
                normalizedUsername);
        SessionRange range = recordSuccessfulLogin(user);
        appendAudit(user, "LOGIN_SUCCESS");
        return successfulResult(user, range);
    }

    /**
     * 按会话中的稳定主键复核账户和授权，跳过归档、停用或尚未激活的身份。
     *
     * @param userId 控制台账户主键
     * @return 当前身份及序号范围，无法登录时返回失败结果
     */
    public ConsoleLoginResult currentUser(Long userId) {
        if (userId == null) return ConsoleLoginResult.failure();
        ConsoleUser user = userMapper.selectById(userId);
        if (user == null || user.getMergedIntoUserId() != null || !Integer.valueOf(1).equals(user.getStatus())
                || (user.getRegistrationStatus() != null && !"ACTIVE".equals(user.getRegistrationStatus()))) {
            return ConsoleLoginResult.failure();
        }
        SessionRange range = userMapper.sessionRange(userId);
        return successfulResult(user, range == null ? SessionRange.LEGACY : range);
    }

    /**
     * 为首次启动判定查询已有账户数量。
     *
     * @return 账户记录总数，空计数按 0 处理
     */
    protected long countUsers() {
        Long count = userMapper.selectCount(null);
        return count == null ? 0L : count;
    }

    /**
     * 以登录用户名查找数据库账户。
     *
     * @param username 控制台登录名
     * @return 匹配的首条账户记录，未找到时为空
     */
    protected ConsoleUser findUser(String username) {
        return userMapper.selectOne(new LambdaQueryWrapper<ConsoleUser>()
                .eq(ConsoleUser::getUsername, username)
                .last("LIMIT 1"));
    }

    /**
     * 初始化时构造超管的账户资料及密码摘要。
     *
     * @param username 控制台登录名
     * @param rawPassword 用户提交的登录密码原文
     * @return 待插入的首个管理员账户
     */
    protected ConsoleUser createBootstrapUser(String username,
                                              String rawPassword) {
        ConsoleUser user = new ConsoleUser();
        user.setUsername(username);
        user.setOperatorName(username);
        user.setDisplayName(username);
        user.setRegistrationStatus("ACTIVE");
        user.setRegistrationSource("ADMIN");
        user.setPasswordHash(BCrypt.hashpw(rawPassword));
        user.setStatus(1);
        user.setPermissionVersion(1L);
        user.setCreateBy(username);
        user.setUpdateBy(username);
        return user;
    }

    /**
     * 同步权限目录，保存首个账户和超管角色关联，并在同一事务内开通跟随控制台密码的内置 SFTP。
     *
     * @param user 当前操作关联的控制台账户
     */
    protected void persistBootstrapUser(ConsoleUser user) {
        PermissionCatalogSync catalog = synchronizePermissionCatalog();
        ConsoleRole role = ensureSuperAdministratorRole(user.getUsername());
        grantAllPermissions(
                role, catalog.activePermissions(), user.getUsername());
        userMapper.insert(user);

        ConsoleUserRole membership = new ConsoleUserRole();
        membership.setUserId(user.getId());
        membership.setRoleId(role.getId());
        membership.setCreateBy(user.getUsername());
        userRoleMapper.insert(membership);
        sftpAccounts.configure(user.getId(), null, false);
    }

    /**
     * 读取指定账户获分配的角色编码。
     *
     * @param userId 控制台账户主键
     * @return 当前账户的角色列表
     */
    protected List<String> resolveRoleCodes(Long userId) {
        return permissionService.roleCodes(userId);
    }

    /**
     * 汇集当前账户在默认及授权项目范围中可使用的权限。
     *
     * @param userId 控制台账户主键
     * @return 可用于前端展示的功能权限集合
     */
    protected Set<String> resolvePermissions(Long userId) {
        return permissionService.scope(userId).availablePermissions();
    }

    /**
     * 在账户安全锁内复查密码摘要和权限版本，写登录时间并按单会话策略推进登录序号。
     *
     * @param user 当前操作关联的控制台账户
     * @return 本次登录更新后的有效序号范围
     */
    protected SessionRange recordSuccessfulLogin(ConsoleUser user) {
        // 账户安全锁一直持有到提交。用 READ_COMMITTED 复核验密期间可能发生的改密、停用和权限变更。
        String currentHash = userMapper.activeLoginHash(user.getId(), user.getPermissionVersion());
        if (!user.getPasswordHash().equals(currentHash)) {
            throw new com.hengshucredit.rule.model.PlatformException(
                com.hengshucredit.rule.model.PlatformCode.CREDENTIAL_INVALID, "账户状态已变更，请重新登录");
        }
        userMapper.recordLoginTime(user.getId(), LocalDateTime.now());
        boolean single = Boolean.TRUE.equals(CanonicalJson.readMap(userMapper.accessSettingsJson())
                .get(SystemSettingsService.SINGLE_SESSION));
        userMapper.advanceLoginSequence(user.getId(), single);
        return userMapper.sessionRange(user.getId());
    }

    /**
     * 组合稳定身份、权限、历史归属名和登录序号生成认证结果。
     *
     * @param user 当前操作关联的控制台账户
     * @param range 该账户的会话序号范围
     * @return 可交给会话层的已认证账户信息
     */
    private ConsoleLoginResult successfulResult(ConsoleUser user,
                                                SessionRange range) {
        return new ConsoleLoginResult(
                true,
                false,
                user.getId(),
                user.getUsername(),
                user.getDisplayName(),
                user.getPermissionVersion(),
                resolveRoleCodes(user.getId()),
                resolvePermissions(user.getId()), user.getOperatorName(), resolveOperatorNames(user), range);
    }

    /**
     * 根据稳定操作名补齐合并前的历史归属，兼容没有独立操作名的登录账户。
     *
     * @param user 当前操作关联的控制台账户
     * @return 可匹配历史业务记录的操作名集合
     */
    protected Set<String> resolveOperatorNames(ConsoleUser user) {
        String actor = user.getOperatorName() == null ? user.getUsername() : user.getOperatorName();
        return userMapper == null ? Set.of(actor) : Set.copyOf(userMapper.operatorNames(actor));
    }

    /**
     * 用 BCrypt 校验登录密码，缺少摘要或摘要不可用时拒绝。
     *
     * @param rawPassword 用户提交的登录密码原文
     * @param passwordHash 账户记录中的密码摘要
     * @return 密码与已保存摘要匹配时为 true
     */
    private boolean matchesPassword(String rawPassword, String passwordHash) {
        if (passwordHash == null || passwordHash.isBlank()) return false;
        try {
            return BCrypt.checkpw(rawPassword, passwordHash);
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * 对齐程序声明的功能权限与数据库目录，区分本次补齐和已有权限。
     *
     * @return 当前有效权限以及本次新增的目录项
     */
    private PermissionCatalogSync synchronizePermissionCatalog() {
        Set<String> createdCodes = new LinkedHashSet<>();
        for (ConsolePermissionCodes.PermissionDefinition definition
                : ConsolePermissionCodes.catalog()) {
            ConsolePermission permission = permissionMapper.selectOne(
                    new LambdaQueryWrapper<ConsolePermission>()
                            .eq(ConsolePermission::getPermissionCode,
                                    definition.code())
                            .last("LIMIT 1"));
            if (permission == null) {
                permission = new ConsolePermission();
                permission.setPermissionCode(definition.code());
                permission.setPermissionName(definition.name());
                permission.setPermissionGroup(definition.group());
                permission.setPermissionType(definition.type());
                permission.setMenuPath(definition.menuPath());
                permission.setSortOrder(definition.sortOrder());
                permission.setStatus(1);
                permissionMapper.insert(permission);
                createdCodes.add(definition.code());
            }
        }
        List<ConsolePermission> activePermissions = permissionMapper.selectList(
                new LambdaQueryWrapper<ConsolePermission>()
                        .eq(ConsolePermission::getStatus, 1)
                        .in(ConsolePermission::getPermissionCode, ConsolePermissionCodes.allCodes()));
        List<ConsolePermission> createdPermissions = activePermissions.stream()
                .filter(permission -> createdCodes.contains(
                        permission.getPermissionCode()))
                .toList();
        return new PermissionCatalogSync(
                activePermissions, createdPermissions);
    }

    /**
     * 登录成功后同步存量安装的权限目录，只将这次新建的权限自动授给超管，保留先前显式撤销的授权。
     *
     * @param operator 执行操作的账户标识
     */
    protected void synchronizePermissionCatalogForExistingUsers(
            String operator) {
        if (userMapper != null && userMapper.lockSecurity() == null) throw new IllegalStateException("账户安全锁未初始化");
        PermissionCatalogSync catalog =
                synchronizePermissionCatalog();
        ConsoleRole role = roleMapper.selectOne(
                new LambdaQueryWrapper<ConsoleRole>()
                        .eq(ConsoleRole::getRoleCode,
                                SUPER_ADMIN_ROLE_CODE)
                        .last("LIMIT 1"));
        if (role != null && !catalog.createdPermissions().isEmpty()) {
            grantAllPermissions(
                    role, catalog.createdPermissions(), operator);
        }
    }

    /**
     * 权限目录同步结果，首次安装可使用全量权限，日常升级只补授新增项。
     *
     * @param activePermissions 当前有效权限目录
     * @param createdPermissions 本次首次插入的权限记录
     */
    private record PermissionCatalogSync(
            List<ConsolePermission> activePermissions,
            List<ConsolePermission> createdPermissions) {
    }

    /**
     * 获取内置超管角色，不存在时由初始化流程建立。
     *
     * @param operator 执行操作的账户标识
     * @return 可用于绑定首个账户的超管角色
     */
    private ConsoleRole ensureSuperAdministratorRole(String operator) {
        ConsoleRole role = roleMapper.selectOne(
                new LambdaQueryWrapper<ConsoleRole>()
                        .eq(ConsoleRole::getRoleCode, SUPER_ADMIN_ROLE_CODE)
                        .last("LIMIT 1"));
        if (role != null) return role;
        role = new ConsoleRole();
        role.setRoleCode(SUPER_ADMIN_ROLE_CODE);
        role.setRoleName("超级管理员");
        role.setDescription("系统引导创建，拥有全部控制台功能权限");
        role.setStatus(1);
        role.setSystemRole(1);
        role.setCreateBy(operator);
        role.setUpdateBy(operator);
        roleMapper.insert(role);
        return role;
    }

    /**
     * 逐项补齐角色缺少的权限关联，避免重复插入。
     *
     * @param role 要补充授权的超管角色
     * @param permissions 本次应补授的权限记录
     * @param operator 执行操作的账户标识
     */
    private void grantAllPermissions(ConsoleRole role,
                                     List<ConsolePermission> permissions,
                                     String operator) {
        List<ConsoleRolePermission> existing = rolePermissionMapper.selectList(
                new LambdaQueryWrapper<ConsoleRolePermission>()
                        .eq(ConsoleRolePermission::getRoleId, role.getId()));
        Set<Long> grantedIds = existing.stream()
                .map(ConsoleRolePermission::getPermissionId)
                .collect(java.util.stream.Collectors.toSet());
        for (ConsolePermission permission : permissions) {
            if (grantedIds.contains(permission.getId())) continue;
            ConsoleRolePermission grant = new ConsoleRolePermission();
            grant.setRoleId(role.getId());
            grant.setPermissionId(permission.getId());
            grant.setCreateBy(operator);
            rolePermissionMapper.insert(grant);
        }
    }

    /**
     * 在审计组件可用时记录账户初始化或登录成功事件。
     *
     * @param user 当前操作关联的控制台账户
     * @param action 本次安全事件编码
     */
    private void appendAudit(ConsoleUser user, String action) {
        if (auditLogMapper == null) return;
        ConsoleSecurityAuditLog log = new ConsoleSecurityAuditLog();
        log.setUserId(user.getId());
        log.setUsername(user.getUsername());
        log.setAction(action);
        log.setTargetType("CONSOLE_USER");
        log.setTargetId(String.valueOf(user.getId()));
        auditLogMapper.insert(log);
    }

    /**
     * 账户认证和会话复核共用的结果，包含稳定主键、实际权限及登录序号区间。
     *
     * @param authenticated 是否已通过认证
     * @param bootstrapped 是否由初始化流程创建
     * @param userId 控制台账户主键
     * @param username 控制台登录名
     * @param displayName 页面显示的账户名称
     * @param permissionVersion 账户权限版本，供校验旧会话
     * @param roleCodes 本次生效的角色编码列表
     * @param permissions 账户可使用的功能权限集合
     * @param operatorName 稳定的业务归属名称
     * @param operatorNames 兼容历史合并账户的全部归属名称
     * @param sessionRange 数据库当前认可的登录序号范围
     */
    public record ConsoleLoginResult(boolean authenticated,
                                     boolean bootstrapped,
                                     Long userId,
                                     String username,
                                     String displayName,
                                     Long permissionVersion,
                                     List<String> roleCodes,
                                     Set<String> permissions,
                                     String operatorName,
                                     Set<String> operatorNames, SessionRange sessionRange) {
        /**
         * 兼容只提供单一操作人名称的认证结果，使用历史会话序号范围。
         *
         * @param authenticated 是否已通过认证
         * @param bootstrapped 是否由初始化流程创建
         * @param userId 控制台账户主键
         * @param username 控制台登录名
         * @param displayName 页面显示的账户名称
         * @param permissionVersion 账户权限版本，供校验旧会话
         * @param roleCodes 本次生效的角色编码列表
         * @param permissions 账户可使用的功能权限集合
         * @param operatorName 稳定的业务归属名称
         */
        public ConsoleLoginResult(boolean authenticated, boolean bootstrapped, Long userId, String username,
                                  String displayName, Long permissionVersion, List<String> roleCodes, Set<String> permissions, String operatorName) {
            this(authenticated, bootstrapped, userId, username, displayName, permissionVersion, roleCodes, permissions, operatorName, null, SessionRange.LEGACY);
        }
        /**
         * 兼容旧调用，默认以登录名作为业务归属名称。
         *
         * @param authenticated 是否已通过认证
         * @param bootstrapped 是否由初始化流程创建
         * @param userId 控制台账户主键
         * @param username 控制台登录名
         * @param displayName 页面显示的账户名称
         * @param permissionVersion 账户权限版本，供校验旧会话
         * @param roleCodes 本次生效的角色编码列表
         * @param permissions 账户可使用的功能权限集合
         */
        public ConsoleLoginResult(boolean authenticated, boolean bootstrapped, Long userId, String username,
                                  String displayName, Long permissionVersion, List<String> roleCodes, Set<String> permissions) {
            this(authenticated, bootstrapped, userId, username, displayName, permissionVersion, roleCodes, permissions, username);
        }
        /**
         * 补齐空缺的业务归属名并复制角色与权限集合，隔离调用方后续修改。
         *
         * @param authenticated 是否已通过认证
         * @param bootstrapped 是否由初始化流程创建
         * @param userId 控制台账户主键
         * @param username 控制台登录名
         * @param displayName 页面显示的账户名称
         * @param permissionVersion 账户权限版本，供校验旧会话
         * @param roleCodes 本次生效的角色编码列表
         * @param permissions 账户可使用的功能权限集合
         * @param operatorName 稳定的业务归属名称
         * @param operatorNames 兼容历史合并账户的全部归属名称
         * @param sessionRange 数据库当前认可的登录序号范围
         */
        public ConsoleLoginResult {
            if (operatorName == null || operatorName.isBlank()) operatorName = username;
            operatorNames = operatorNames == null || operatorNames.isEmpty()
                    ? operatorName == null ? Set.of() : Set.of(operatorName) : Set.copyOf(operatorNames);
            roleCodes = roleCodes == null
                    ? Collections.emptyList() : List.copyOf(roleCodes);
            permissions = permissions == null
                    ? Collections.emptySet() : Set.copyOf(permissions);
        }

        /**
         * 创建不包含账户、角色或权限的登录失败结果。
         *
         * @return 未认证的空身份
         */
        public static ConsoleLoginResult failure() {
            return new ConsoleLoginResult(
                    false, false, null, null, null, null,
                    Collections.emptyList(), Collections.emptySet());
        }
    }
}
