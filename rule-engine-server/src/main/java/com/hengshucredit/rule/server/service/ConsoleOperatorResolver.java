package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.server.consolelogin.RuleEngineConsoleLoginProperties;
import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** 从当前控制台身份取得业务记录使用的操作人信息。 */
@Service
public class ConsoleOperatorResolver {
    public static final String SYSTEM_CONSOLE = "SYSTEM_CONSOLE";

    @Resource
    private RuleEngineConsoleLoginProperties consoleLoginProperties;
    @Resource
    private com.hengshucredit.rule.server.mapper.ConsoleUserMapper userMapper;

    /**
     * 批量取得记录所属操作人的展示名称。
     *
     * @param actor 操作人标识
     * @return 按账户主键索引的展示名称
     */
    public java.util.Set<String> namesFor(String actor) {
        if (actor == null || actor.isBlank()) return java.util.Set.of();
        if (userMapper == null) return java.util.Set.of(actor);
        var names = userMapper.operatorNames(actor);
        return names.isEmpty() ? java.util.Set.of(actor) : java.util.Set.copyOf(names);
    }

    /**
     * 从当前会话确定业务记录使用的操作人。调用入口见 {@code RuleDesignerService.actor}。
     *
     * @return 当前操作人标识
     */
    public String resolve() {
        if (consoleLoginProperties == null || !consoleLoginProperties.isEnabled()) {
            return SYSTEM_CONSOLE;
        }
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) {
            return SYSTEM_CONSOLE;
        }
        HttpServletRequest request = attributes.getRequest();
        HttpSession session = request.getSession(false);
        if (session == null) return SYSTEM_CONSOLE;
        Object value = session.getAttribute(consoleLoginProperties.getSessionOperatorNameAttribute());
        if (value == null) value = session.getAttribute(consoleLoginProperties.getSessionUsernameAttribute());
        if (value == null || value.toString().isBlank()) return SYSTEM_CONSOLE;
        return value.toString();
    }
}
