package com.hengshucredit.rule.server.system;

import com.hengshucredit.rule.server.consolelogin.RuleEngineConsoleLoginProperties;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsolePermissionService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** 系统配置需要真实控制台身份，不能被关闭控制台登录或项目凭证绕过。 */
@Component
public class SystemSettingsAccess {
    private final ConsolePermissionService permissions;
    private final RuleEngineConsoleLoginProperties properties;
    /**
     * 关联控制台权限目录与会话属性配置。
     *
     * @param permissions 按当前账户核验权限的服务
     * @param properties 控制台登录及会话设置
     */
    public SystemSettingsAccess(ConsolePermissionService permissions, RuleEngineConsoleLoginProperties properties) {
        this.permissions = permissions; this.properties = properties;
    }
    /**
     * 在现有会话中取得真实账户主键并检查权限，登录关闭或缺少权限时拒绝访问。
     *
     * @param request 携带控制台会话的HTTP请求
     * @param permission 本次操作的系统级权限码
     */
    public void require(HttpServletRequest request, String permission) {
        if (!properties.isEnabled()) throw new ConsoleAccessDeniedException("系统配置需要启用控制台登录");
        var session = request.getSession(false);
        Object id = session == null ? null : session.getAttribute(properties.getSessionUserIdAttribute());
        if (!(id instanceof Number number) || !permissions.hasPermission(number.longValue(), permission)) throw new ConsoleAccessDeniedException(permission);
    }
    /** 在 Web 请求内要求系统编辑权限，供审批草稿规范化和生效阶段复核。 */
    public void requireWrite() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) require(attrs.getRequest(), "system:edit");
    }
}
