package com.hengshucredit.rule.server.consolelogin;

import cn.hutool.crypto.digest.BCrypt;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.hengshucredit.rule.model.entity.ConsoleAccountToken;
import com.hengshucredit.rule.model.entity.ConsoleSecurityAuditLog;
import com.hengshucredit.rule.model.entity.ConsoleUser;
import com.hengshucredit.rule.server.mapper.ConsoleAccountTokenMapper;
import com.hengshucredit.rule.server.mapper.ConsoleSecurityAuditLogMapper;
import com.hengshucredit.rule.server.mapper.ConsoleRoleMapper;
import com.hengshucredit.rule.server.mapper.ConsoleUserMapper;
import com.hengshucredit.rule.server.mapper.ConsoleUserRoleMapper;
import com.hengshucredit.rule.server.sftp.EngineSftpAccounts;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Locale;
import java.util.regex.Pattern;

/** 管理控制台注册验证、个人资料、找回密码与超管恢复。敏感写入持账户安全锁，消费凭据时重新核对用途、时效和当前授权。 */
@Service
public class ConsoleAccountCredentialService {

    private static final String EMAIL_VERIFY = "EMAIL_VERIFY";
    private static final String REGISTRATION_VERIFY = "REGISTRATION_VERIFY";
    private static final String PASSWORD_RESET = "PASSWORD_RESET";
    static final String ADMIN_RECOVERY = "ADMIN_RECOVERY";
    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    private static final SecureRandom RANDOM = new SecureRandom();

    @Resource
    private ConsoleUserMapper userMapper;
    @Resource
    private EngineSftpAccounts sftpAccounts;
    @Resource
    private ConsoleAccountTokenMapper tokenMapper;
    @Resource
    private ConsoleSecurityAuditLogMapper auditLogMapper;
    @Resource
    private ConsoleRoleMapper roleMapper;
    @Resource
    private ConsoleUserRoleMapper userRoleMapper;
    @Resource
    private ConsoleMailService mailService;
    @Resource
    private RuleEngineConsoleLoginProperties properties;
    @Resource
    private com.hengshucredit.rule.server.security.ConsolePermissionService permissionService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hengshucredit.rule.server.system.SystemSettingsService systemSettings;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher systemEvents;

    /**
     * 解析验证及找回邮件的跳转根地址。
     *
     * @return 优先采用已生效系统设置，否则读取部署的邮件配置
     */
    public String mailBaseUrl() { return systemSettings == null ? properties.getMail().getBaseUrl() : (String) systemSettings.access().get("baseUrl"); }
    /**
     * 查询当前自主注册开关。
     *
     * @return 允许普通用户自行申请账户时为 true
     */
    public boolean registrationEnabled() { return systemSettings == null ? properties.isRegistrationEnabled() : Boolean.TRUE.equals(systemSettings.access().get("registrationEnabled")); }
    /**
     * 查询当前密码找回开关。
     *
     * @return 系统开放邮件找回时为 true
     */
    public boolean passwordRecoveryEnabled() { return systemSettings == null ? properties.isPasswordRecoveryEnabled() : Boolean.TRUE.equals(systemSettings.access().get("passwordRecoveryEnabled")); }
    /**
     * 读取邮件验证链接的配置时限。
     *
     * @return 注册与邮箱验证的有效分钟数
     */
    private int verificationTtlMinutes() { return systemSettings == null ? properties.getMail().getVerificationTtlMinutes() : ((Number) systemSettings.access().get("verificationTtlMinutes")).intValue(); }
    /**
     * 读取密码重置链接时限。
     *
     * @return 当前密码找回有效分钟数
     */
    private int passwordResetTtlMinutes() { return systemSettings == null ? properties.getMail().getPasswordResetTtlMinutes() : ((Number) systemSettings.access().get("passwordResetTtlMinutes")).intValue(); }

    @Resource
    private DatabaseConsoleAccountService databaseAccounts;

    /**
     * 同时核对邮件发送能力和可信链接根地址。
     *
     * @return 配置适合发送验证邮件时为 true
     */
    public boolean mailConfigured() {
        String base = mailBaseUrl();
        if (!mailService.configured() || base == null || base.isBlank()) return false;
        try {
            java.net.URI uri = java.net.URI.create(base.trim());
            return ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null;
        } catch (IllegalArgumentException error) { return false; }
    }

    /**
     * 判断控制台是否已完成初始管理员设置。
     *
     * @return 无需再执行首次初始化时为 true
     */
    public boolean registrationReady() {
        return !databaseAccounts.initializationRequired();
    }

    /**
     * 判断系统是否进入可通过服务器恢复码找回超管的阶段。
     *
     * @return 初始账户已配置时为 true，不代表已签发恢复码
     */
    public boolean breakGlassConfigured() {
        return registrationReady();
    }

    /**
     * 校验注册开关及用户名、邮箱唯一性，写入待验证的停用账户，发送激活链接并记录安全事件。
     *
     * @param username 控制台登录名
     * @param displayName 页面显示的账户名称
     * @param email 账户绑定的邮箱地址
     * @param password 待设置的新登录密码
     * @param baseUrl 部署配置的可信控制台根地址
     * @param requestIp 本次请求的来源地址
     */
    @Transactional
    public void register(String username, String displayName, String email,
                         String password, String baseUrl, String requestIp) {
        if (!registrationEnabled()) {
            throw new IllegalStateException("控制台注册未启用");
        }
        ensureMailConfigured("注册邮件服务未配置");
        lockAccounts();
        if (!registrationReady()) {
            throw new IllegalStateException("请先通过注册页面完成超级管理员初始化");
        }
        String normalizedUsername = requireUsername(username);
        String normalizedEmail = requireEmail(email);
        requirePassword(password);
        if (userMapper.selectOne(new LambdaQueryWrapper<ConsoleUser>()
                .and(q -> q.eq(ConsoleUser::getUsername, normalizedUsername).or().eq(ConsoleUser::getOperatorName, normalizedUsername).or().eq(ConsoleUser::getMergedUsername, normalizedUsername))
                .last("LIMIT 1")) != null) {
            throw new IllegalArgumentException("用户名或邮箱不可用");
        }
        if (userMapper.selectOne(new LambdaQueryWrapper<ConsoleUser>()
                .eq(ConsoleUser::getEmail, normalizedEmail)
                .last("LIMIT 1")) != null) {
            throw new IllegalArgumentException("用户名或邮箱不可用");
        }
        ConsoleUser user = new ConsoleUser();
        user.setUsername(normalizedUsername);
        user.setOperatorName(normalizedUsername);
        user.setDisplayName(displayName == null || displayName.isBlank()
                ? normalizedUsername : displayName.trim());
        user.setEmail(normalizedEmail);
        user.setPasswordHash(BCrypt.hashpw(password));
        user.setRegistrationStatus("PENDING");
        user.setRegistrationSource("SELF_REGISTER");
        user.setStatus(0);
        user.setPermissionVersion(1L);
        user.setCreateBy(normalizedUsername);
        user.setUpdateBy(normalizedUsername);
        userMapper.insert(user);
        String token = issueToken(user.getId(), REGISTRATION_VERIFY,
                verificationTtlMinutes(), requestIp);
        mailService.sendVerification(normalizedEmail, user.getDisplayName(),
                buildLink(baseUrl, "/register", token));
        appendAudit(user, "REGISTER_REQUEST", requestIp);
    }

    /**
     * 核对链接用途、账户状态和签发时邮箱，原子消费令牌后验证邮箱，注册验证同时激活账户。
     *
     * @param token 邮件链接中的一次性令牌原文
     * @param requestIp 本次请求的来源地址
     */
    @Transactional
    public void verifyEmail(String token, String requestIp) {
        lockAccounts();
        ConsoleAccountToken accountToken = requireToken(token, EMAIL_VERIFY, REGISTRATION_VERIFY);
        ConsoleUser user = requireUser(accountToken.getUserId());
        boolean registration = REGISTRATION_VERIFY.equals(accountToken.getPurpose());
        if (accountToken.getTargetEmail() == null || !accountToken.getTargetEmail().equals(user.getEmail())
                || (registration && !"PENDING".equals(user.getRegistrationStatus()))
                || (!registration && !Integer.valueOf(1).equals(user.getStatus()))) {
            throw new IllegalArgumentException("账户状态或邮箱已变更，请重新申请验证链接");
        }
        consume(accountToken);
        user.setEmailVerifiedAt(LocalDateTime.now());
        if (registration) {
            user.setRegistrationStatus("ACTIVE");
            user.setStatus(1);
        }
        user.setUpdateBy(user.getUsername());
        userMapper.updateById(user);
        appendAudit(user, "EMAIL_VERIFY", requestIp);
    }

    /**
     * 仅为唯一匹配、已验证邮箱且仍有本人改密权限的启用账户发送重置链接，其他情况不透露账户存在性。
     *
     * @param identifier 申请人提交的用户名或邮箱
     * @param baseUrl 部署配置的可信控制台根地址
     * @param requestIp 本次请求的来源地址
     */
    @Transactional
    public void requestPasswordReset(String identifier, String baseUrl,
                                      String requestIp) {
        if (!passwordRecoveryEnabled()) return;
        ensureMailConfigured("密码找回邮件服务未配置");
        lockAccounts();
        String value = identifier == null ? "" : identifier.trim();
        var matches = value.isEmpty() ? java.util.List.<ConsoleUser>of()
                : userMapper.selectList(new LambdaQueryWrapper<ConsoleUser>()
                .and(wrapper -> wrapper.eq(ConsoleUser::getUsername, value)
                        .or().eq(ConsoleUser::getEmail,
                                value.toLowerCase(Locale.ROOT)))
                .eq(ConsoleUser::getStatus, 1)
                .eq(ConsoleUser::getRegistrationStatus, "ACTIVE")
                .last("LIMIT 2"));
        ConsoleUser user = matches.size() == 1 ? matches.get(0) : null;
        if (user == null || user.getEmail() == null
                || user.getEmail().isBlank()
                || user.getEmailVerifiedAt() == null || !canChangePassword(user.getId())) return;
        String token = issueToken(user.getId(), PASSWORD_RESET,
                passwordResetTtlMinutes(), requestIp);
        mailService.sendPasswordReset(user.getEmail(), user.getDisplayName(),
                buildLink(baseUrl, "/password-reset", token));
        appendAudit(user, "PASSWORD_RESET_REQUEST", requestIp);
    }

    /**
     * 使用邮件令牌重置密码，委托完整流程处理，调用方未单独指定 SFTP 密码操作。
     *
     * @param token 邮件链接中的一次性令牌原文
     * @param password 待设置的新登录密码
     * @param requestIp 本次请求的来源地址
     */
    @Transactional
    public void resetPassword(String token, String password, String requestIp) {
        resetPassword(token, password, null, null, requestIp);
    }

    /**
     * 持锁复核邮箱和本人改密权限，消费邮件令牌并更新登录密码、关联 SFTP 设置和会话版本。
     *
     * @param token 邮件链接中的一次性令牌原文
     * @param password 待设置的新登录密码
     * @param sftpPasswordAction 保留、跟随或独立设置 SFTP 密码的明确选择
     * @param sftpPassword 选择独立设置时使用的新 SFTP 密码
     * @param requestIp 本次请求的来源地址
     */
    @Transactional
    public void resetPassword(String token, String password, String sftpPasswordAction, String sftpPassword, String requestIp) {
        if (!passwordRecoveryEnabled()) throw new IllegalStateException("密码找回未启用");
        requirePassword(password);
        lockAccounts();
        ConsoleAccountToken accountToken = requireToken(token, PASSWORD_RESET);
        ConsoleUser user = passwordRecoveryUser(accountToken);
        consume(accountToken);
        sftpAccounts.changePassword(user.getId(), user.getPasswordHash(), sftpPasswordAction, sftpPassword);
        user.setPasswordHash(BCrypt.hashpw(password));
        user.setPermissionVersion(nextVersion(user));
        user.setUpdateBy(user.getUsername());
        userMapper.updateById(user);
        revokeTokens(user.getId());
        appendAudit(user, "PASSWORD_RESET_SUCCESS", requestIp);
    }

    /**
     * 核对当前密码后修改登录密码，沿用没有额外 SFTP 选项的入口。
     *
     * @param userId 控制台账户主键
     * @param currentPassword 修改前用于核验身份的密码
     * @param password 待设置的新登录密码
     * @param requestIp 本次请求的来源地址
     */
    @Transactional
    public void changePassword(Long userId, String currentPassword,
                               String password, String requestIp) {
        changePassword(userId, currentPassword, password, null, null, requestIp);
    }

    /**
     * 在账户安全锁内验证本人权限和旧密码，按选项更新 SFTP 凭据、登录密码并使旧会话失效。
     *
     * @param userId 控制台账户主键
     * @param currentPassword 当前登录密码
     * @param password 待设置的新登录密码
     * @param sftpPasswordAction 保留、跟随或独立设置 SFTP 密码的明确选择
     * @param sftpPassword 选择独立设置时使用的新 SFTP 密码
     * @param requestIp 本次请求的来源地址
     */
    @Transactional
    public void changePassword(Long userId, String currentPassword, String password, String sftpPasswordAction,
                               String sftpPassword, String requestIp) {
        requirePassword(password);
        lockAccounts();
        ConsoleUser user = requireUser(userId);
        requirePasswordChangePermission(userId);
        if (!Integer.valueOf(1).equals(user.getStatus())
                || !BCrypt.checkpw(currentPassword == null ? "" : currentPassword,
                user.getPasswordHash())) {
            throw new IllegalArgumentException("当前密码错误");
        }
        sftpAccounts.changePassword(userId, user.getPasswordHash(), sftpPasswordAction, sftpPassword);
        user.setPasswordHash(BCrypt.hashpw(password));
        user.setPermissionVersion(nextVersion(user));
        user.setUpdateBy(user.getUsername());
        userMapper.updateById(user);
        revokeTokens(userId);
        appendAudit(user, "PASSWORD_CHANGE", requestIp);
    }

    /**
     * 检查本人改密与邮件找回共用的独立授权。
     *
     * @param userId 控制台账户主键
     * @return 持有 account:password-change 时为 true
     */
    private boolean canChangePassword(Long userId) {
        return permissionService.hasPermission(userId, "account:password-change");
    }

    /**
     * 在改密操作前强制检查本人权限，未获授权时抛出访问拒绝异常。
     *
     * @param userId 控制台账户主键
     */
    private void requirePasswordChangePermission(Long userId) {
        if (!canChangePassword(userId)) {
            throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("当前账户无修改本人密码权限，请联系管理员");
        }
    }

    /**
     * 使用服务器恢复码找回原超管账户，未指定额外的 SFTP 密码操作。
     *
     * @param username 恢复后使用的新登录名
     * @param recoveryKey 服务器签发的一次性超管恢复码
     * @param password 待设置的新登录密码
     * @param requestIp 本次请求的来源地址
     */
    @Transactional
    public void emergencyReset(String username, String recoveryKey,
                               String password, String requestIp) {
        emergencyReset(username, recoveryKey, password, null, null, requestIp);
    }

    /**
     * 核验恢复码与唯一超管后原地更新用户名和密码，保留业务归属，撤销未用令牌并记录恢复事件。
     *
     * @param username 恢复后使用的新登录名
     * @param recoveryKey 服务器签发的一次性超管恢复码
     * @param password 待设置的新登录密码
     * @param sftpPasswordAction 保留、跟随或独立设置 SFTP 密码的明确选择
     * @param sftpPassword 选择独立设置时使用的新 SFTP 密码
     * @param requestIp 本次请求的来源地址
     */
    @Transactional
    public void emergencyReset(String username, String recoveryKey, String password, String sftpPasswordAction,
                               String sftpPassword, String requestIp) {
        requirePassword(password);
        String newUsername = requireUsername(username);
        lockAccounts();
        ConsoleAccountToken token = requireToken(recoveryKey, ADMIN_RECOVERY);
        ConsoleUser user = administratorRecoveryUser(token);
        if (userMapper.selectCount(new LambdaQueryWrapper<ConsoleUser>()
                .and(q -> q.eq(ConsoleUser::getUsername, newUsername).or().eq(ConsoleUser::getOperatorName, newUsername).or().eq(ConsoleUser::getMergedUsername, newUsername))
                .ne(ConsoleUser::getId, user.getId())
                .and(q -> q.isNull(ConsoleUser::getMergedIntoUserId).or().ne(ConsoleUser::getMergedIntoUserId, user.getId()))) > 0) {
            throw new IllegalArgumentException("新用户名已被其他账户使用");
        }
        consume(token);
        if (user.getOperatorName() == null) user.setOperatorName(user.getUsername());
        if (user.getUsername().equals(user.getDisplayName())) user.setDisplayName(newUsername);
        user.setUsername(newUsername);
        sftpAccounts.changePassword(user.getId(), user.getPasswordHash(), sftpPasswordAction, sftpPassword);
        user.setPasswordHash(BCrypt.hashpw(password));
        user.setStatus(1);
        user.setRegistrationStatus("ACTIVE");
        user.setPermissionVersion(nextVersion(user));
        user.setUpdateBy(user.getUsername());
        userMapper.updateById(user);
        revokeTokens(user.getId());
        for (var role : roleMapper.selectList(new LambdaQueryWrapper<com.hengshucredit.rule.model.entity.ConsoleRole>().eq(com.hengshucredit.rule.model.entity.ConsoleRole::getRoleCode, "SUPER_ADMIN"))) {
            if (!Integer.valueOf(1).equals(role.getStatus())) { role.setStatus(1); roleMapper.updateById(role); }
        }
        appendAudit(user, "SUPER_ADMIN_ACCOUNT_RECOVERED", requestIp);
        if (systemEvents != null) systemEvents.publishEvent(new com.hengshucredit.rule.server.system.SystemNotification("超级管理员恢复成功", "超级管理员账户已通过服务器恢复码完成恢复，请核对是否为授权操作。"));
    }

    /**
     * 核对恢复码绑定的账户仍为系统登记的超管。
     *
     * @param token 已验证用途和时效的服务器恢复码记录
     * @return 可恢复的超管主账户，身份变更时拒绝
     */
    private ConsoleUser administratorRecoveryUser(ConsoleAccountToken token) {
        ConsoleUser user = requireUser(token.getUserId());
        if (!user.getId().equals(userMapper.administratorUserId()) || !isSuperAdministrator(user.getId())) {
            throw new IllegalArgumentException("应急恢复信息无效");
        }
        return user;
    }

    /**
     * 复查邮件找回令牌对应账户的状态、邮箱及当前本人改密权限。
     *
     * @param token 待消费的密码找回令牌记录
     * @return 仍可使用此链接的账户
     */
    private ConsoleUser passwordRecoveryUser(ConsoleAccountToken token) {
        ConsoleUser user = requireUser(token.getUserId());
        if (!Integer.valueOf(1).equals(user.getStatus()) || token.getTargetEmail() == null
                || !token.getTargetEmail().equals(user.getEmail()) || user.getEmailVerifiedAt() == null) {
            throw new IllegalArgumentException("账户状态或邮箱已变更，请重新申请重置链接");
        }
        requirePasswordChangePermission(user.getId());
        return user;
    }

    /**
     * 只公开恢复流程需要的 SFTP 认证方式，避免提前返回账户资料。
     *
     * @param sftpAuthMode 账户当前采用的 SFTP 登录方式
     */
    public record RecoveryOptions(EngineSftpAccounts.AuthMode sftpAuthMode) {}

    /**
     * 在不消费凭据的情况下检查恢复资格，邮件令牌和超管恢复码只能提交一种。
     *
     * @param token 邮件链接中的一次性令牌原文
     * @param recoveryKey 服务器签发的一次性超管恢复码
     * @return 供重置页面选择密码联动方式的配置
     */
    @Transactional(readOnly = true)
    public RecoveryOptions recoveryOptions(String token, String recoveryKey) {
        if ((token == null) == (recoveryKey == null)) throw new IllegalArgumentException("链接无效或已过期");
        ConsoleUser user;
        if (token != null) {
            if (!passwordRecoveryEnabled()) throw new IllegalStateException("密码找回未启用");
            user = passwordRecoveryUser(requireToken(token, PASSWORD_RESET));
        } else {
            user = administratorRecoveryUser(requireToken(recoveryKey, ADMIN_RECOVERY));
        }
        return new RecoveryOptions(sftpAccounts.authMode(user.getId()));
    }

    /**
     * 读取本人资料和当前 SFTP 认证方式。
     *
     * @param userId 控制台账户主键
     * @return 不含登录秘密的个人资料
     */
    public Profile profile(Long userId) {
        ConsoleUser user = requireUser(userId);
        return new Profile(user.getId(), user.getUsername(), user.getDisplayName(),
                user.getEmail(), user.getEmailVerifiedAt(),
                user.getRegistrationStatus(), sftpAccounts.authMode(userId));
    }

    /**
     * 保存显示名称。变更邮箱时核对唯一性、撤销旧令牌并重新发送验证邮件。
     *
     * @param userId 控制台账户主键
     * @param displayName 页面显示的账户名称
     * @param email 账户绑定的邮箱地址
     * @param baseUrl 部署配置的可信控制台根地址
     * @param requestIp 本次请求的来源地址
     * @return 更新后的个人资料
     */
    @Transactional
    public Profile updateProfile(Long userId, String displayName, String email,
                                 String baseUrl, String requestIp) {
        lockAccounts();
        ConsoleUser user = requireUser(userId);
        if (!Integer.valueOf(1).equals(user.getStatus())) throw new IllegalArgumentException("账户已停用");
        if (displayName == null || displayName.isBlank()) {
            throw new IllegalArgumentException("显示名称不能为空");
        }
        user.setDisplayName(displayName.trim());
        String normalizedEmail = email == null || email.isBlank()
                ? null : requireEmail(email);
        boolean emailChanged = normalizedEmail != null
                && !normalizedEmail.equalsIgnoreCase(user.getEmail());
        if (emailChanged) {
            ConsoleUser existing = userMapper.selectOne(new LambdaQueryWrapper<ConsoleUser>()
                    .eq(ConsoleUser::getEmail, normalizedEmail)
                    .ne(ConsoleUser::getId, userId)
                    .last("LIMIT 1"));
            if (existing != null) throw new IllegalArgumentException("邮箱已被其他账户使用");
            ensureMailConfigured("注册邮件服务未配置");
            user.setEmail(normalizedEmail);
            user.setEmailVerifiedAt(null);
        }
        user.setUpdateBy(user.getUsername());
        LambdaUpdateWrapper<ConsoleUser> update = new LambdaUpdateWrapper<ConsoleUser>()
                .eq(ConsoleUser::getId, userId).set(ConsoleUser::getDisplayName, user.getDisplayName())
                .set(ConsoleUser::getUpdateBy, user.getUsername());
        if (emailChanged) {
            update.set(ConsoleUser::getEmail, normalizedEmail).set(ConsoleUser::getEmailVerifiedAt, null);
            revokeTokens(userId);
        }
        userMapper.update(null, update);
        appendAudit(user, "PROFILE_UPDATE", requestIp);
        if (emailChanged) {
            String token = issueToken(user.getId(), EMAIL_VERIFY,
                    verificationTtlMinutes(), requestIp);
            mailService.sendVerification(normalizedEmail, user.getDisplayName(),
                    buildLink(baseUrl, "/register", token));
        }
        return profile(userId);
    }

    /**
     * 先使同用途的旧令牌失效，再生成随机串，仅保存其摘要、目标邮箱和到期时间。
     *
     * @param userId 控制台账户主键
     * @param purpose 验证、注册或重置密码的用途
     * @param ttlMinutes 期望有效分钟数，至少五分钟
     * @param requestIp 本次请求的来源地址
     * @return 交给邮件链接使用的令牌原文
     */
    private String issueToken(Long userId, String purpose, int ttlMinutes,
                              String requestIp) {
        tokenMapper.update(null, new LambdaUpdateWrapper<ConsoleAccountToken>()
                .eq(ConsoleAccountToken::getUserId, userId)
                .eq(ConsoleAccountToken::getPurpose, purpose)
                .isNull(ConsoleAccountToken::getConsumedAt)
                .set(ConsoleAccountToken::getConsumedAt, LocalDateTime.now()));
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        ConsoleAccountToken row = new ConsoleAccountToken();
        row.setUserId(userId);
        row.setPurpose(purpose);
        row.setTokenHash(sha256(token));
        row.setTargetEmail(requireUser(userId).getEmail());
        row.setExpiresAt(LocalDateTime.now().plusMinutes(Math.max(5, ttlMinutes)));
        row.setRequestIp(requestIp);
        tokenMapper.insert(row);
        return token;
    }

    /**
     * 按摘要、允许用途、有效期和未消费状态查询一次性令牌。
     *
     * @param token 邮件链接中的一次性令牌原文
     * @param purposes 当前操作允许使用的令牌用途
     * @return 符合条件的令牌记录，未命中时统一报告链接失效
     */
    private ConsoleAccountToken requireToken(String token, String... purposes) {
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException("链接无效或已过期");
        }
        ConsoleAccountToken row = tokenMapper.selectOne(
                new LambdaQueryWrapper<ConsoleAccountToken>()
                        .eq(ConsoleAccountToken::getTokenHash, sha256(token))
                        .in(ConsoleAccountToken::getPurpose, java.util.List.of(purposes))
                        .isNull(ConsoleAccountToken::getConsumedAt)
                        .gt(ConsoleAccountToken::getExpiresAt, LocalDateTime.now())
                        .last("LIMIT 1"));
        if (row == null) throw new IllegalArgumentException("链接无效或已过期");
        return row;
    }

    /**
     * 用未消费条件原子写入消费时间，更新行数异常时拒绝继续。
     *
     * @param token 已核验的待消费令牌记录
     */
    private void consume(ConsoleAccountToken token) {
        int changed = tokenMapper.update(null, new LambdaUpdateWrapper<ConsoleAccountToken>()
                .eq(ConsoleAccountToken::getId, token.getId())
                .isNull(ConsoleAccountToken::getConsumedAt)
                .gt(ConsoleAccountToken::getExpiresAt, LocalDateTime.now())
                .set(ConsoleAccountToken::getConsumedAt, LocalDateTime.now()));
        if (changed != 1) throw new IllegalArgumentException("链接无效或已过期");
    }

    /**
     * 将指定账户的全部未消费令牌标为已用，使原链接失效。
     *
     * @param userId 控制台账户主键
     */
    private void revokeTokens(Long userId) {
        tokenMapper.update(null, new LambdaUpdateWrapper<ConsoleAccountToken>()
                .eq(ConsoleAccountToken::getUserId, userId).isNull(ConsoleAccountToken::getConsumedAt)
                .set(ConsoleAccountToken::getConsumedAt, LocalDateTime.now()));
    }

    /**
     * 在允许自主注册且邮件可用时，为符合条件的待激活账户重新签发注册链接。
     *
     * @param identifier 申请人提交的用户名或邮箱
     * @param baseUrl 部署配置的可信控制台根地址
     * @param requestIp 本次请求的来源地址
     */
    @Transactional
    public void resendRegistration(String identifier, String baseUrl, String requestIp) {
        if (!registrationEnabled()) throw new IllegalStateException("控制台注册未启用");
        ensureMailConfigured("注册邮件服务未配置");
        lockAccounts();
        String value = identifier == null ? "" : identifier.trim();
        if (value.isEmpty()) return;
        var users = userMapper.selectList(new LambdaQueryWrapper<ConsoleUser>()
                .and(w -> w.eq(ConsoleUser::getUsername, value).or().eq(ConsoleUser::getEmail, value.toLowerCase(Locale.ROOT)))
                .eq(ConsoleUser::getRegistrationStatus, "PENDING").eq(ConsoleUser::getStatus, 0).last("LIMIT 2"));
        if (users.size() != 1) return;
        ConsoleUser user = users.get(0);
        String token = issueToken(user.getId(), REGISTRATION_VERIFY, verificationTtlMinutes(), requestIp);
        mailService.sendVerification(user.getEmail(), user.getDisplayName(), buildLink(baseUrl, "/register", token));
    }

    /**
     * 校验本人账户和邮箱状态后重发验证邮件，替换同用途旧链接。
     *
     * @param userId 控制台账户主键
     * @param baseUrl 部署配置的可信控制台根地址
     * @param requestIp 本次请求的来源地址
     */
    @Transactional
    public void resendEmailVerification(Long userId, String baseUrl, String requestIp) {
        ensureMailConfigured("注册邮件服务未配置");
        lockAccounts();
        ConsoleUser user = requireUser(userId);
        if (!Integer.valueOf(1).equals(user.getStatus()) || user.getEmail() == null || user.getEmailVerifiedAt() != null) {
            throw new IllegalArgumentException("当前账户没有待验证邮箱");
        }
        String token = issueToken(userId, EMAIL_VERIFY, verificationTtlMinutes(), requestIp);
        mailService.sendVerification(user.getEmail(), user.getDisplayName(), buildLink(baseUrl, "/register", token));
    }

    /** 在当前事务内锁定账户安全控制行，缺少初始化记录时终止写入。 */
    private void lockAccounts() {
        if (userMapper.lockSecurity() == null) throw new IllegalStateException("账户安全锁未初始化");
    }

    /**
     * 按稳定账户主键读取用户。
     *
     * @param userId 控制台账户主键
     * @return 对应的账户记录，不存在时报告参数错误
     */
    private ConsoleUser requireUser(Long userId) {
        ConsoleUser user = userMapper.selectById(userId);
        if (user == null) throw new IllegalArgumentException("账户不存在");
        return user;
    }

    /**
     * 去除登录名首尾空白并检查允许长度。
     *
     * @param username 控制台登录名
     * @return 符合要求的登录名，长度须为 3 到 64 个字符
     */
    static String requireUsername(String username) {
        String value = username == null ? "" : username.trim();
        if (value.length() < 3 || value.length() > 64) {
            throw new IllegalArgumentException("用户名长度必须为3到64位");
        }
        return value;
    }

    /**
     * 校验邮箱格式与长度，供唯一性比较和发送使用。
     *
     * @param email 账户绑定的邮箱地址
     * @return 去除首尾空白并转换为小写的邮箱地址
     */
    private String requireEmail(String email) {
        String value = email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
        if (!EMAIL_PATTERN.matcher(value).matches() || value.length() > 256) {
            throw new IllegalArgumentException("请输入有效邮箱");
        }
        return value;
    }

    /**
     * 在写入前检查密码长度是否在 8 到 256 个字符之间，不符合时拒绝操作。
     *
     * @param password 待设置的新登录密码
     */
    static void requirePassword(String password) {
        if (password == null || password.length() < 8) {
            throw new IllegalArgumentException("密码不能少于8位");
        }
        if (password.length() > 256) {
            throw new IllegalArgumentException("密码不能超过256位");
        }
    }

    /**
     * 检查当前邮件发送服务是否可用，未就绪时按操作场景报告错误。
     *
     * @param message 该业务流程缺少邮件配置时的提示
     */
    private void ensureMailConfigured(String message) {
        if (!mailService.configured()) throw new IllegalStateException(message);
    }

    /**
     * 通过账户角色关系核对超管身份。
     *
     * @param userId 控制台账户主键
     * @return 角色清单中包含超管角色时为 true
     */
    private boolean isSuperAdministrator(Long userId) {
        return userRoleMapper.selectList(new LambdaQueryWrapper<com.hengshucredit.rule.model.entity.ConsoleUserRole>()
                        .eq(com.hengshucredit.rule.model.entity.ConsoleUserRole::getUserId, userId))
                .stream()
                .map(com.hengshucredit.rule.model.entity.ConsoleUserRole::getRoleId)
                .map(roleMapper::selectById)
                .anyMatch(role -> role != null && "SUPER_ADMIN".equals(role.getRoleCode()));
    }

    /**
     * 拼接验证或找回链接，要求提供可信的根地址。
     *
     * @param baseUrl 部署配置的可信控制台根地址
     * @param path 控制台内验证或密码重置页面的路径
     * @param token 邮件链接中的一次性令牌原文
     * @return 携带一次性令牌的跳转地址
     */
    private String buildLink(String baseUrl, String path, String token) {
        String base = baseUrl == null ? "" : baseUrl.trim();
        if (base.isEmpty()) throw new IllegalStateException("邮件链接地址未配置");
        return base.replaceAll("/+$", "") + "/#" + path + "?token=" + token;
    }

    /**
     * 在安全信息变化后计算新的权限版本。
     *
     * @param user 当前操作关联的控制台账户
     * @return 原版本加一，旧记录没有版本时从 1 开始
     */
    private long nextVersion(ConsoleUser user) {
        return user.getPermissionVersion() == null
                ? 1L : user.getPermissionVersion() + 1L;
    }

    /**
     * 为令牌落库和核验生成一致的定位摘要。
     *
     * @param value 一次性令牌原文
     * @return UTF-8 原文的十六进制 SHA-256 摘要
     */
    private String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte item : digest) result.append(String.format("%02x", item));
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256不可用", impossible);
        }
    }

    /**
     * 写入账户安全事件和请求来源，未配置审计映射器时跳过。
     *
     * @param user 当前操作关联的控制台账户
     * @param action 本次安全操作编码
     * @param requestIp 本次请求的来源地址
     */
    private void appendAudit(ConsoleUser user, String action, String requestIp) {
        if (auditLogMapper == null) return;
        ConsoleSecurityAuditLog log = new ConsoleSecurityAuditLog();
        log.setUserId(user.getId());
        log.setUsername(user.getUsername());
        log.setAction(action);
        log.setTargetType("CONSOLE_USER");
        log.setTargetId(String.valueOf(user.getId()));
        log.setClientIp(requestIp);
        auditLogMapper.insert(log);
    }

    /**
     * 已登录账户的可展示资料，用于个人设置和改密页面。
     *
     * @param userId 控制台账户主键
     * @param username 登录用户名
     * @param displayName 账户显示名称
     * @param email 当前邮箱
     * @param emailVerifiedAt 最近验证邮箱的时间
     * @param registrationStatus 注册激活状态
     * @param sftpAuthMode 当前 SFTP 登录方式
     */
    public record Profile(Long userId, String username, String displayName,
                          String email, LocalDateTime emailVerifiedAt,
                          String registrationStatus, EngineSftpAccounts.AuthMode sftpAuthMode) {
    }
}
