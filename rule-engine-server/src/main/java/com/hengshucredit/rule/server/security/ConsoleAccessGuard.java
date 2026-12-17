package com.hengshucredit.rule.server.security;

import com.hengshucredit.rule.server.consolelogin.RuleEngineConsoleLoginProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import java.util.Locale;

/** 在跨模块业务流程中按真实资源类型检查权限，不能仅依赖入口模块权限。 */
@Service
@RequiredArgsConstructor
public class ConsoleAccessGuard {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private ConsoleProjectAccess projectAccess;
    private final RuleEngineConsoleLoginProperties properties;
    private final ConsolePermissionService permissions;

    public boolean can(String permission) {
        if (!properties.isEnabled()) return true;
        var scope = projectAccess == null ? null : projectAccess.current();
        if (scope != null) return scope.can(permission);
        // SDK、后台任务没有控制台请求；它们由各自的项目鉴权链路负责。
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) return true;
        if (com.hengshucredit.rule.server.auth.ProjectAuthContext.from(attributes.getRequest()) != null) return true;
        var session = attributes.getRequest().getSession(false);
        Object id = session == null ? null : session.getAttribute(properties.getSessionUserIdAttribute());
        return id instanceof Number number && permissions.hasPermission(number.longValue(), permission);
    }

    public void require(String... codes) {
        for (String code : codes) if (!can(code)) throw new ConsoleAccessDeniedException(code);
    }

    public void requireAny(String... codes) {
        for (String code : codes) if (can(code)) return;
        throw new ConsoleAccessDeniedException(String.join(", ", codes));
    }

    public void requireResource(String type, String action) {
        if (!canResource(type, action)) throw new ConsoleAccessDeniedException(resourceModule(type) + ":" + action);
    }

    public boolean canResource(String type, String action) {
        if ("TRANSFER_PLAN".equals(type)) return can("transfer:view") && ("view".equals(action) || can("transfer:import"));
        String module = resourceModule(type);
        if (can(module + ":" + action)) return true;
        if ("variable".equals(module) && (can("constant:" + action) || can("builtin-constant:" + action))) return true;
        return java.util.Set.of("variable", "constant", "object", "validation", "function").contains(module)
                && can("builtin-" + module + ":" + action);
    }

    public static String resourceModule(String type) {
        if (type == null) throw new IllegalArgumentException("资源类型不能为空");
        return switch (type.trim().toUpperCase(Locale.ROOT)) {
            case "VARIABLE" -> "variable";
            case "CONSTANT" -> "constant";
            case "DATA_OBJECT_ROOT", "DATA_OBJECT", "DATA_OBJECT_FIELD", "DATA_FIELD" -> "object";
            case "FIELD_VALIDATION" -> "validation";
            case "MODEL", "MODEL_OUTPUT", "MODEL_VERSION", "PYTHON_ENVIRONMENT" -> "model";
            case "EXTERNAL_DATASOURCE", "EXTERNAL_API", "API", "DATASOURCE" -> "datasource";
            case "DATABASE", "DB", "DB_DATASOURCE" -> "database";
            case "SFTP", "SFTP_DATASOURCE" -> "sftp";
            case "FUNCTION" -> "function";
            case "RULE", "RULE_VERSION", "RULE_PROJECT_BINDING" -> "rule";
            case "LIST", "LIST_LIBRARY", "LIST_RECORD_BATCH" -> "list";
            case "PROJECT" -> "project";
            case "BILLING_CONFIG", "BILLING_POLICY" -> "billing";
            case "SYSTEM_SETTING" -> "system";
            case "EXPERIMENT" -> "experiment";
            case "TRANSFER_PLAN" -> "transfer";
            default -> throw new IllegalArgumentException("不支持的资源类型: " + type);
        };
    }
}
