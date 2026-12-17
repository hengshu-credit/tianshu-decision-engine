package com.hengshucredit.rule.server.consolelogin;

import com.hengshucredit.rule.model.ApiResponse;

import lombok.Data;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.util.HashMap;
import java.util.Map;

/** 管理控制台初始化、注册、登录、个人资料与恢复流程。身份以持久化账户为准，不接受环境文件中的控制台登录凭据。 */
@RestController
@RequestMapping("/api/auth")
public class ConsoleAuthController {

    @Resource
    private RuleEngineConsoleLoginProperties consoleLoginProperties;

    @Autowired(required = false)
    private DatabaseConsoleAccountService databaseAccountService;

    @Autowired(required = false)
    private ConsoleAccountCredentialService credentialService;
    @Resource
    private ConsoleAuthRateLimiter rateLimiter;
    @Autowired(required = false)
    private com.hengshucredit.rule.server.security.ConsolePermissionService permissionService;

    /**
     * 读取控制台认证和首次初始化状态，关闭登录时仍可查询。
     *
     * @return 前端展示登录、注册和恢复入口所需的配置
     */
    @GetMapping("/console/config")
    public ApiResponse<Map<String, Object>> config() {
        Map<String, Object> body = new HashMap<>(5);
        body.put("loginEnabled", consoleLoginProperties.isEnabled());
        boolean initializationRequired = consoleLoginProperties.isEnabled() && databaseAccountService != null
                && databaseAccountService.initializationRequired();
        body.put("initializationRequired", initializationRequired);
        body.put("registrationEnabled", (credentialService == null ? consoleLoginProperties.isRegistrationEnabled() : credentialService.registrationEnabled())
                && credentialService != null && credentialService.mailConfigured() && credentialService.registrationReady());
        body.put("passwordRecoveryEnabled", (credentialService == null ? consoleLoginProperties.isPasswordRecoveryEnabled() : credentialService.passwordRecoveryEnabled())
                && credentialService != null && credentialService.mailConfigured());
        body.put("breakGlassRecoveryEnabled", consoleLoginProperties.isEnabled()
                && credentialService != null && credentialService.breakGlassConfigured());
        body.put("passwordMinLength", 8);
        return ApiResponse.ok(body);
    }

    /**
     * 仅在登录功能启用且账户服务就绪时初始化首个超管，后续注册走普通账户流程。
     *
     * @param body 初始超管的用户名、显示名和密码
     * @param request 当前控制台请求，用于检查会话或记录访问来源
     * @return 初始化成功的空响应或拒绝原因
     */
    @PostMapping("/console/initialize")
    public ApiResponse<Void> initialize(@RequestBody RegistrationRequest body, HttpServletRequest request) {
        if (!consoleLoginProperties.isEnabled()) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PERMISSION_DENIED, "控制台登录未启用");
        if (databaseAccountService == null) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.SERVICE_UNAVAILABLE, "账户服务未就绪");
        if (body == null) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.REQUIRED_FIELD_MISSING, "初始化信息不能为空");
        throttle("initialize", body.getUsername(), request);
        databaseAccountService.initializeAdministrator(body.getUsername(), body.getDisplayName(), body.getPassword());
        return ApiResponse.ok();
    }

    /**
     * 对注册申请限频并发送账户激活邮件。
     *
     * @param body 用户名、显示名、邮箱和登录密码
     * @param request 当前控制台请求，用于检查会话或记录访问来源
     * @return 申请受理的空响应
     */
    @PostMapping("/console/register")
    public ApiResponse<Void> register(@RequestBody RegistrationRequest body,
                            HttpServletRequest request) {
        requireCredentialService();
        if (body == null) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.REQUIRED_FIELD_MISSING, "注册信息不能为空");
        throttle("register", body.getEmail(), request);
        credentialService.register(body.getUsername(), body.getDisplayName(),
                body.getEmail(), body.getPassword(), baseUrl(request),
                request.getRemoteAddr());
        return ApiResponse.ok();
    }

    /**
     * 校验邮件中的一次性链接，完成注册激活或邮箱验证。
     *
     * @param body 邮件提供的一次性令牌
     * @param request 当前控制台请求，用于检查会话或记录访问来源
     * @return 验证成功的空响应
     */
    @PostMapping("/console/register/verify")
    public ApiResponse<Void> verifyRegistration(@RequestBody TokenRequest body,
                                      HttpServletRequest request) {
        requireCredentialService();
        credentialService.verifyEmail(body == null ? null : body.getToken(),
                request.getRemoteAddr());
        return ApiResponse.ok();
    }

    /**
     * 按账户标识和来源地址限制找回邮件申请频率。
     *
     * @param body 用户名或邮箱
     * @param request 当前控制台请求，用于检查会话或记录访问来源
     * @return 受理结果，响应中不透露账户是否存在
     */
    @PostMapping("/console/password-recovery/request")
    public ApiResponse<Void> requestPasswordRecovery(@RequestBody IdentifierRequest body,
                                           HttpServletRequest request) {
        requireCredentialService();
        throttle("password-mail", body == null ? null : body.getIdentifier(), request);
        credentialService.requestPasswordReset(
                body == null ? null : body.getIdentifier(), baseUrl(request),
                request.getRemoteAddr());
        return ApiResponse.ok();
    }

    /**
     * 在重置前检查令牌或恢复码并查询 SFTP 密码选项。
     *
     * @param body 邮件令牌或一次性超管恢复码
     * @param request 当前控制台请求，用于检查会话或记录访问来源
     * @return 恢复页可以展示的认证方式
     */
    @PostMapping("/console/password-recovery/options")
    public ApiResponse<ConsoleAccountCredentialService.RecoveryOptions> passwordRecoveryOptions(
            @RequestBody RecoveryOptionsRequest body, HttpServletRequest request) {
        requireCredentialService();
        throttle("recovery-options", null, request);
        return ApiResponse.ok(credentialService.recoveryOptions(body.token(), body.recoveryKey()));
    }

    /**
     * 消费有效找回令牌并按当前授权设置密码。
     *
     * @param body 令牌、新密码及可选 SFTP 密码设置
     * @param request 当前控制台请求，用于检查会话或记录访问来源
     * @return 密码重置完成的空响应
     */
    @PostMapping("/console/password-recovery/confirm")
    public ApiResponse<Void> confirmPasswordRecovery(@RequestBody PasswordResetRequest body,
                                           HttpServletRequest request) {
        requireCredentialService();
        credentialService.resetPassword(body == null ? null : body.getToken(),
                body == null ? null : body.getPassword(),
                body == null ? null : body.getSftpPasswordAction(),
                body == null ? null : body.getSftpPassword(),
                request.getRemoteAddr());
        return ApiResponse.ok();
    }

    /**
     * 由服务器签发的恢复码重置唯一超管的登录资料，操作前按来源及用户名限频。
     *
     * @param body 恢复码、新登录名、密码及 SFTP 密码选择
     * @param request 当前控制台请求，用于检查会话或记录访问来源
     * @return 恢复成功的空响应
     */
    @PostMapping("/console/emergency-password-reset")
    public ApiResponse<Void> emergencyPasswordReset(@RequestBody EmergencyResetRequest body,
                                          HttpServletRequest request) {
        requireCredentialService();
        throttle("emergency", body == null ? null : body.getUsername(), request);
        credentialService.emergencyReset(
                body == null ? null : body.getUsername(),
                body == null ? null : body.getRecoveryKey(),
                body == null ? null : body.getPassword(),
                body == null ? null : body.getSftpPasswordAction(),
                body == null ? null : body.getSftpPassword(),
                request.getRemoteAddr());
        return ApiResponse.ok();
    }

    /**
     * 兼容旧版控制台查询，读取当前认证开关及会话中的登录信息。
     *
     * @param request 当前控制台请求，用于检查会话或记录访问来源
     * @return 登录功能与现有会话的状态摘要
     */
    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> status(HttpServletRequest request) {
        boolean loginEnabled = consoleLoginProperties.isEnabled();
        HttpSession session = request.getSession(false);
        Object username = session == null
                ? null
                : session.getAttribute(consoleLoginProperties.getSessionUsernameAttribute());
        Map<String, Object> body = new HashMap<>(3);
        body.put("loginEnabled", loginEnabled);
        boolean authenticated = !loginEnabled || (databaseAccountService == null ? username != null : isLoggedIn(request));
        body.put("authenticated", authenticated);
        body.put("username", !authenticated || username == null ? null : username.toString());
        return ApiResponse.ok(body);
    }

    /**
     * 校验数据库账户并为成功登录的用户建立新会话，保存稳定账户主键及权限版本。
     *
     * @param body 提交的控制台用户名和密码
     * @param request 当前控制台请求，用于检查会话或记录访问来源
     * @return 当前身份和权限信息，凭据或流程无效时返回失败状态
     */
    @PostMapping("/console/login")
    public ApiResponse<Map<String, Object>> login(@RequestBody LoginRequest body,
                                        HttpServletRequest request) {
        if (!consoleLoginProperties.isEnabled()) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PERMISSION_DENIED, "控制台用户名密码登录未启用");
        }
        if (databaseAccountService == null) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.SERVICE_UNAVAILABLE, "登录认证组件未就绪");
        }
        if (body == null || body.getUsername() == null || body.getPassword() == null) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.REQUIRED_FIELD_MISSING, "用户名或密码不能为空");
        }
        String username = body.getUsername().trim();
        if (username.isEmpty()) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.REQUIRED_FIELD_MISSING, "用户名不能为空");
        }
        throttle("login", username, request);
        var loginResult = databaseAccountService.authenticate(username, body.getPassword());
        if (!loginResult.authenticated()) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.CREDENTIAL_INVALID, "用户名或密码错误");
        }
        HttpSession old = request.getSession(false);
        if (old != null) {
            old.invalidate();
        }
        HttpSession session = request.getSession(true);
        session.setAttribute(consoleLoginProperties.getSessionUsernameAttribute(), loginResult.username());
        session.setAttribute(consoleLoginProperties.getSessionOperatorNameAttribute(), loginResult.operatorName());
        session.setAttribute(consoleLoginProperties.getSessionUserIdAttribute(), loginResult.userId());
        session.setAttribute(consoleLoginProperties.getSessionPermissionVersionAttribute(), loginResult.permissionVersion());
        session.setAttribute(ConsoleSessionAuthInterceptor.SESSION_SEQUENCE, loginResult.sessionRange().latestSequence());
        return ApiResponse.ok(loginResultData(loginResult, session));
    }

    /**
     * 销毁当前会话，未登录时不新建会话。
     *
     * @param request 当前控制台请求，用于检查会话或记录访问来源
     * @return 退出成功的空响应
     */
    @PostMapping("/console/logout")
    public ApiResponse<Void> logout(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        return ApiResponse.ok();
    }

    /**
     * 复核登录状态后按当前账户主键加载个人资料。
     *
     * @param request 当前控制台请求，用于检查会话或记录访问来源
     * @return 当前用户资料，未登录时返回会话失效
     */
    @GetMapping("/console/profile")
    public ApiResponse<ConsoleAccountCredentialService.Profile> profile(
            HttpServletRequest request) {
        if (!isLoggedIn(request)) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.LOGIN_REQUIRED, null);
        requireCredentialService();
        return ApiResponse.ok(credentialService.profile(currentUserId(request)));
    }

    /**
     * 确认当前身份后修改本人资料，邮箱变化时发出新验证链接。
     *
     * @param body 显示名和待更新的邮箱
     * @param request 当前控制台请求，用于检查会话或记录访问来源
     * @return 更新后的个人资料
     */
    @PutMapping("/console/profile")
    public ApiResponse<ConsoleAccountCredentialService.Profile> updateProfile(
            @RequestBody ProfileRequest body, HttpServletRequest request) {
        if (!isLoggedIn(request)) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.LOGIN_REQUIRED, null);
        requireCredentialService();
        return ApiResponse.ok(credentialService.updateProfile(
                currentUserId(request), body == null ? null : body.getDisplayName(),
                body == null ? null : body.getEmail(), consoleLoginProperties.getMail().getBaseUrl(),
                request.getRemoteAddr()));
    }

    /**
     * 按当前账户校验本人改密资格和原密码，更新登录凭据并处理关联系统密码。
     *
     * @param body 原密码、新密码和 SFTP 密码选择
     * @param request 当前控制台请求，用于检查会话或记录访问来源
     * @return 改密成功的空响应
     */
    @PostMapping("/console/password/change")
    public ApiResponse<Void> changePassword(@RequestBody PasswordChangeRequest body,
                                  HttpServletRequest request) {
        if (!isLoggedIn(request)) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.LOGIN_REQUIRED, null);
        throttle("password-change", String.valueOf(currentUserId(request)), request);
        requireCredentialService();
        credentialService.changePassword(currentUserId(request),
                body == null ? null : body.getCurrentPassword(),
                body == null ? null : body.getPassword(),
                body == null ? null : body.getSftpPasswordAction(),
                body == null ? null : body.getSftpPassword(),
                request.getRemoteAddr());
        HttpSession session = request.getSession(false);
        if (session != null) session.invalidate();
        return ApiResponse.ok();
    }

    /**
     * 复核当前会话的数据库身份、权限版本和登录序号。
     *
     * @param request 当前控制台请求，用于检查会话或记录访问来源
     * @return 已登录时返回用户及权限，关闭登录时数据为空，失效时返回 401
     */
    @GetMapping("/console/me")
    public ApiResponse<Map<String, Object>> me(HttpServletRequest request) {
        if (!consoleLoginProperties.isEnabled()) {
            return ApiResponse.ok(null);
        }
        HttpSession session = request.getSession(false);
        if (session == null) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.LOGIN_REQUIRED, null);
        }
        Object u = session.getAttribute(consoleLoginProperties.getSessionUsernameAttribute());
        if (u == null) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.LOGIN_REQUIRED, null);
        }
        Object userIdValue = session.getAttribute(
                consoleLoginProperties.getSessionUserIdAttribute());
        if (databaseAccountService != null && userIdValue instanceof Number number) {
            DatabaseConsoleAccountService.ConsoleLoginResult current =
                    databaseAccountService.currentUser(number.longValue());
            if (!current.authenticated()) {
                ConsoleSessionAuthInterceptor.clearIdentity(session, consoleLoginProperties);
                return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.ACCOUNT_DISABLED, null);
            }
            String error = ConsoleSessionAuthInterceptor.sessionError(session, consoleLoginProperties, current);
            if (error != null) {
                ConsoleSessionAuthInterceptor.clearIdentity(session, consoleLoginProperties);
                return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.LOGIN_REQUIRED, error);
            }
            return ApiResponse.ok(loginResultData(current, session));
        }
        Map<String, Object> data = new HashMap<>(2);
        data.put("username", u.toString());
        data.put("loginTime", java.time.Instant.ofEpochMilli(session.getCreationTime()).toString());
        return ApiResponse.ok(data);
    }

    /**
     * 以当前会话创建时刻作为登录时间，整理账户角色和权限信息。
     *
     * @param result 数据库复核后的身份信息
     * @param session 当前登录使用的会话
     * @return 供登录响应和当前用户查询共用的数据
     */
    private Map<String, Object> loginResultData(
            DatabaseConsoleAccountService.ConsoleLoginResult result, HttpSession session) {
        Map<String, Object> data = new HashMap<>(8);
        // 登录成功后总是新建会话；读取会话创建时间，不随页面刷新或账户资料修改变化。
        data.put("loginTime", java.time.Instant.ofEpochMilli(session.getCreationTime()).toString());
        data.put("userId", result.userId());
        data.put("username", result.username());
        data.put("operatorName", result.operatorName());
        data.put("operatorNames", result.operatorNames());
        data.put("displayName", result.displayName());
        data.put("permissionVersion", result.permissionVersion());
        data.put("roleCodes", result.roleCodes());
        data.put("permissions", result.permissions());
        if (permissionService != null) {
            var scope = permissionService.scope(result.userId());
            data.put("defaultPermissions", scope.permissions());
            data.put("projectAccessMode", scope.allProjects() ? "ALL" : "SELECTED");
            data.put("projectIds", scope.projectIds());
            data.put("globalAccessible", scope.globalAccessible());
            data.put("globalEditable", scope.globalEditable());
            data.put("projectPermissionOverrides", scope.projectOverrides());
        }
        data.put("bootstrapped", result.bootstrapped());
        return data;
    }

    /** 检查账户凭据组件是否已就绪，缺失时阻止注册与敏感资料变更。 */
    private void requireCredentialService() {
        if (credentialService == null) {
            throw new IllegalStateException("账户凭证服务未就绪");
        }
    }

    /**
     * 限频后按注册标识重新申请激活邮件。
     *
     * @param body 待激活账户的用户名或邮箱
     * @param request 当前控制台请求，用于检查会话或记录访问来源
     * @return 已受理的空响应
     */
    @PostMapping("/console/register/resend")
    public ApiResponse<Void> resendRegistration(@RequestBody IdentifierRequest body, HttpServletRequest request) {
        requireCredentialService();
        throttle("register-mail", body == null ? null : body.getIdentifier(), request);
        credentialService.resendRegistration(body == null ? null : body.getIdentifier(), baseUrl(request), request.getRemoteAddr());
        return ApiResponse.ok();
    }

    /**
     * 为当前已登录账户重新发送邮箱验证链接。
     *
     * @param request 当前控制台请求，用于检查会话或记录访问来源
     * @return 发送流程受理结果
     */
    @PostMapping("/console/profile/email-verification")
    public ApiResponse<Void> resendEmailVerification(HttpServletRequest request) {
        if (!isLoggedIn(request)) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.LOGIN_REQUIRED, null);
        requireCredentialService();
        throttle("verify-mail", String.valueOf(currentUserId(request)), request);
        credentialService.resendEmailVerification(currentUserId(request), baseUrl(request), request.getRemoteAddr());
        return ApiResponse.ok();
    }

    /**
     * 按动作及身份标识、来源地址执行账户接口限频。
     *
     * @param action 需要独立计数的操作
     * @param identifier 用户名、账户主键或邮箱等操作目标
     * @param request 当前控制台请求，用于检查会话或记录访问来源
     */
    private void throttle(String action, String identifier, HttpServletRequest request) {
        if (rateLimiter != null) rateLimiter.check(action, identifier, request.getRemoteAddr());
    }

    /**
     * 结合登录开关、会话属性及当前数据库账户复核身份。
     *
     * @param request 当前控制台请求，用于检查会话或记录访问来源
     * @return 会话存在且仍与当前权限版本和登录序号匹配时为 true
     */
    private boolean isLoggedIn(HttpServletRequest request) {
        if (!consoleLoginProperties.isEnabled()) return false;
        HttpSession session = request.getSession(false);
        if (session == null) return false;
        Object id = session.getAttribute(consoleLoginProperties.getSessionUserIdAttribute());
        if (!(id instanceof Number number) || databaseAccountService == null) return false;
        var current = databaseAccountService.currentUser(number.longValue());
        if (ConsoleSessionAuthInterceptor.sessionError(session, consoleLoginProperties, current) != null) {
            ConsoleSessionAuthInterceptor.clearIdentity(session, consoleLoginProperties);
            return false;
        }
        return true;
    }

    /**
     * 从已校验的会话中读出稳定账户主键。
     *
     * @param request 当前控制台请求，用于检查会话或记录访问来源
     * @return 账户主键，属性不可解析时拒绝请求
     */
    private Long currentUserId(HttpServletRequest request) {
        Object value = request.getSession(false).getAttribute(
                consoleLoginProperties.getSessionUserIdAttribute());
        if (value instanceof Number number) return number.longValue();
        try {
            return Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("登录账户无效");
        }
    }

    /**
     * 从受信配置选择无凭据、查询串和片段的 HTTP 或 HTTPS 根地址，不采用外部 Host 构造邮件链接。
     *
     * @param request 本次邮箱操作的请求，地址来源只取服务端配置
     * @return 通过校验的邮件链接根地址
     */
    private String baseUrl(HttpServletRequest request) {
        String configured = credentialService == null ? consoleLoginProperties.getMail().getBaseUrl() : credentialService.mailBaseUrl();
        if (configured == null || configured.isBlank()) throw new IllegalStateException("请配置可信的控制台邮件链接地址 CONSOLE_MAIL_BASE_URL");
        java.net.URI uri;
        try { uri = java.net.URI.create(configured.trim()); }
        catch (IllegalArgumentException e) { throw new IllegalStateException("控制台邮件链接地址无效", e); }
        if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalStateException("控制台邮件链接地址必须为可信的 HTTP(S) 地址，且不含认证信息、查询或片段");
        }
        return configured.trim();
    }

    /** 控制台账号密码登录请求，密码仅供认证阶段校验。 */
    @Data
    public static class LoginRequest {
        private String username;
        private String password;
    }

    /** 账户注册信息。首次初始化使用登录资料，普通注册还需邮箱完成激活。 */
    @Data
    public static class RegistrationRequest {
        private String username;
        private String displayName;
        private String email;
        private String password;
    }

    /** 邮件确认请求，携带待验证的一次性令牌。 */
    @Data
    public static class TokenRequest {
        private String token;
    }

    /** 申请重发激活或找回邮件时使用的账户名或邮箱。 */
    @Data
    public static class IdentifierRequest {
        private String identifier;
    }

    /**
     * 查询密码恢复选项时只提供一种验证凭据。
     *
     * @param token 邮件密码重置令牌
     * @param recoveryKey 服务器签发的超管恢复码
     */
    public record RecoveryOptionsRequest(String token, String recoveryKey) {
        /**
         * 为日志输出隐藏两种一次性凭据。
         *
         * @return 固定的请求类型名称
         */
        @Override public String toString() { return "RecoveryOptionsRequest"; }
    }

    /** 以邮件令牌确认密码重置，同时继承新密码与 SFTP 联动选项。 */
    @lombok.EqualsAndHashCode(callSuper = true)
    @Data
    public static class PasswordResetRequest extends com.hengshucredit.rule.model.dto.ConsolePasswordResetRequest {
        @lombok.ToString.Exclude
        private String token;
    }

    /** 本人改密时额外提供当前密码，用于重新确认账户身份。 */
    @lombok.EqualsAndHashCode(callSuper = true)
    @Data
    public static class PasswordChangeRequest extends com.hengshucredit.rule.model.dto.ConsolePasswordResetRequest {
        @lombok.ToString.Exclude
        private String currentPassword;
    }

    /** 超管恢复所需的服务器一次性恢复码、新用户名和新密码。 */
    @lombok.EqualsAndHashCode(callSuper = true)
    @Data
    public static class EmergencyResetRequest extends com.hengshucredit.rule.model.dto.ConsolePasswordResetRequest {
        private String username;
        @lombok.ToString.Exclude
        private String recoveryKey;
    }

    /** 个人资料编辑请求，登录身份由会话确定，仅提交显示名与邮箱。 */
    @Data
    public static class ProfileRequest {
        private String displayName;
        private String email;
    }
}
