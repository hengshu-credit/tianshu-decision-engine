package com.hengshucredit.rule.server.dashboard;

import com.hengshucredit.rule.server.consolelogin.RuleEngineConsoleLoginProperties;
import com.hengshucredit.rule.server.security.ConsolePermissionService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.stereotype.Service;

import java.util.Collections;

/** 将控制台账户权限和所选项目解析成看板查询范围。 */
@Service
public class DashboardAccessService {

    private final RuleEngineConsoleLoginProperties properties;
    private final ConsolePermissionService permissionService;

    /**
     * 初始化看板访问所需的协作组件。
     *
     * @param properties 当前环境的配置项
     * @param permissionService 控制台权限业务服务
     */
    public DashboardAccessService(
            RuleEngineConsoleLoginProperties properties,
            ConsolePermissionService permissionService) {
        this.properties = properties;
        this.permissionService = permissionService;
    }

    /**
     * 将当前用户权限和项目筛选转换成看板可读范围。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @return 看板访问上下文
     */
    public DashboardAccessContext resolve(HttpServletRequest request) {
        if (!properties.isEnabled()) {
            return new DashboardAccessContext(true, null, null,
                    Collections.emptySet());
        }
        HttpSession session = request.getSession(false);
        if (session == null) return restricted();
        Long userId = userId(session.getAttribute(
                properties.getSessionUserIdAttribute()));
        Object username = session.getAttribute(
                properties.getSessionUsernameAttribute());
        if (userId == null || username == null
                || username.toString().isBlank()) {
            return restricted();
        }
        return new DashboardAccessContext(false, userId,
                username.toString(),
                permissionService.scope(userId).availablePermissions());
    }

    /**
     * 判断当前查询是否需要额外限制数据范围。
     *
     * @return 看板访问上下文
     */
    private DashboardAccessContext restricted() {
        return new DashboardAccessContext(false, null, null,
                Collections.emptySet());
    }

    /**
     * 读取本次查询关联的控制台账户主键。供 {@code resolve} 使用。
     *
     * @param value 待处理的原值
     * @return 本次查询关联的控制台账户主键，无可用值时返回 null
     */
    private Long userId(Object value) {
        if (value instanceof Number number) return number.longValue();
        if (value == null) return null;
        try {
            return Long.valueOf(value.toString());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
