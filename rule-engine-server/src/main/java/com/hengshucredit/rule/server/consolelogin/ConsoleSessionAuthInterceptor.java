package com.hengshucredit.rule.server.consolelogin;

import com.hengshucredit.rule.model.ApiResponse;

import com.alibaba.fastjson.JSON;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.servlet.HandlerInterceptor;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.util.Objects;

/** 控制台登录启用后，按受保护路径核查会话身份、账户状态和权限版本。个人资料、偏好和改密接口单独纳入保护。 */
public class ConsoleSessionAuthInterceptor implements HandlerInterceptor {

    static final String SESSION_SEQUENCE = "RULE_CONSOLE_SESSION_SEQUENCE";
    static final String SESSION_REPLACED = "该账号已在其他位置登录或登录策略已更新，请重新登录";

    private final RuleEngineConsoleLoginProperties properties;
    private final AntPathMatcher pathMatcher = new AntPathMatcher();
    private DatabaseConsoleAccountService databaseAccountService;

    /**
     * 使用登录配置创建会话拦截器，数据库复核服务可稍后装配。
     *
     * @param properties 登录启用状态、路径及会话属性配置
     */
    public ConsoleSessionAuthInterceptor(
            RuleEngineConsoleLoginProperties properties) {
        this(properties, null);
    }

    /**
     * 将控制台登录设置和可用的实时账户服务注入拦截器。
     *
     * @param properties 登录启用状态、路径及会话属性配置
     * @param databaseAccountService 复核账户状态和会话有效序号的数据库服务
     */
    public ConsoleSessionAuthInterceptor(
            RuleEngineConsoleLoginProperties properties,
            DatabaseConsoleAccountService databaseAccountService) {
        this.properties = properties;
        this.databaseAccountService = databaseAccountService;
    }

    /**
     * 向已经注册的会话拦截器补充数据库复核服务。
     *
     * @param databaseAccountService 复核账户状态和会话有效序号的数据库服务
     */
    public void setDatabaseAccountService(
            DatabaseConsoleAccountService databaseAccountService) {
        this.databaseAccountService = databaseAccountService;
    }

    /**
     * 对命中的控制台请求检查登录属性及有效会话序号，身份失效时清除登录信息并写入 401。
     *
     * @param request 用于解析当前账户和权限范围的请求
     * @param response 用于写入响应头和响应体的 HTTP 响应
     * @param handler 此次 MVC 匹配的处理器
     * @return 无需认证或会话仍有效时放行，否则返回 false
     * @throws Exception 执行请求拦截或返回响应失败
     */
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        if (!properties.isEnabled()) {
            return true;
        }
        String uri = request.getRequestURI();
        boolean identityEndpoint = uri.equals("/api/auth/console/me") || uri.equals("/api/auth/console/profile")
                || uri.startsWith("/api/auth/console/profile/") || uri.equals("/api/auth/console/password/change")
                || uri.startsWith("/api/auth/console/preferences/");
        if (!identityEndpoint && !matchesAny(uri, properties.getIncludePatterns())) {
            return true;
        }
        if (!identityEndpoint && matchesAny(uri, properties.getExcludePatterns())) {
            return true;
        }
        HttpSession session = request.getSession(false);
        if (session == null) {
            return writeUnauthorized(response, "需要登录");
        }
        Object user = session.getAttribute(properties.getSessionUsernameAttribute());
        if (user == null) {
            return writeUnauthorized(response, "需要登录");
        }
        if (databaseAccountService == null) return true;
        Object userIdValue = session.getAttribute(
                properties.getSessionUserIdAttribute());
        var current = userIdValue instanceof Number id ? databaseAccountService.currentUser(id.longValue()) : null;
        String error = sessionError(session, properties, current);
        if (error == null) return true;
        clearIdentity(session, properties);
        return writeUnauthorized(response, error);
    }

    /**
     * 核对会话的权限版本和登录序号下限，区分权限变化与会话被替换。
     *
     * @param session 当前请求已有的会话
     * @param properties 登录启用状态、路径及会话属性配置
     * @param current 数据库最新的账户身份和会话序号范围
     * @return 失效提示，通过核验时返回 null
     */
    public static String sessionError(HttpSession session, RuleEngineConsoleLoginProperties properties,
                               DatabaseConsoleAccountService.ConsoleLoginResult current) {
        if (current == null || !current.authenticated() || !Objects.equals(current.permissionVersion(),
                session.getAttribute(properties.getSessionPermissionVersionAttribute()))) {
            return "会话权限已变更，请重新登录";
        }
        Object issued = session.getAttribute(SESSION_SEQUENCE);
        long sequence = issued instanceof Number number ? number.longValue() : 0;
        return sequence < current.sessionRange().minimumSequence() ? SESSION_REPLACED : null;
    }

    /**
     * 只撤销会话中的身份属性，保留会话容器，避免 Redis 并发请求无法提交响应。
     *
     * @param session 当前请求已有的会话
     * @param properties 登录启用状态、路径及会话属性配置
     */
    static void clearIdentity(HttpSession session, RuleEngineConsoleLoginProperties properties) {
        session.removeAttribute(SESSION_SEQUENCE);
        session.removeAttribute(properties.getSessionUsernameAttribute());
        session.removeAttribute(properties.getSessionOperatorNameAttribute());
        session.removeAttribute(properties.getSessionUserIdAttribute());
        session.removeAttribute(properties.getSessionPermissionVersionAttribute());
    }

    /**
     * 按 Ant 路径模式检查当前地址。
     *
     * @param uri 需要检查的请求 URI
     * @param patterns 配置的包含或排除模式集合
     * @return 匹配任何一个模式时为 true
     */
    private boolean matchesAny(String uri, Iterable<String> patterns) {
        for (String p : patterns) {
            if (pathMatcher.match(p, uri)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 返回符合平台响应约定的 JSON 未登录错误及 HTTP 401。
     *
     * @param response 用于写入响应头和响应体的 HTTP 响应
     * @param message 未登录、身份失效或被替换的提示
     * @return 固定为 false，阻止继续进入业务处理
     * @throws Exception 执行请求拦截或返回响应失败
     */
    private boolean writeUnauthorized(HttpServletResponse response, String message) throws Exception {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setCharacterEncoding("UTF-8");
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(JSON.toJSONString(ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.LOGIN_REQUIRED, message)));
        return false;
    }
}
