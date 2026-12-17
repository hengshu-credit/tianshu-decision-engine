package com.hengshucredit.rule.server.security;

import com.hengshucredit.rule.server.consolelogin.RuleEngineConsoleLoginProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import java.util.Locale;

/** 用于跨模块调用前的功能权限检查。按真实资源类型解析模块，具体项目和资源归属另由目标授权校验。 */
@Service
@RequiredArgsConstructor
public class ConsoleAccessGuard {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private ConsoleProjectAccess projectAccess;
    private final RuleEngineConsoleLoginProperties properties;
    private final ConsolePermissionService permissions;

    /**
     * 从当前授权范围或会话读取操作资格，关闭控制台登录时不限制。
     *
     * @param permission 要检查的完整权限编码
     * @return 当前身份具有指定功能权限时为 true
     */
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

    /**
     * 要求同时具备传入的全部权限，遇到缺失项立即拒绝。
     *
     * @param codes 当前业务流程依赖的权限编码集合
     */
    public void require(String... codes) {
        for (String code : codes) if (!can(code)) throw new ConsoleAccessDeniedException(code);
    }

    /**
     * 检查是否至少具有一个候选权限，全部缺失时拒绝。
     *
     * @param codes 允许该操作的候选权限编码
     */
    public void requireAny(String... codes) {
        for (String code : codes) if (can(code)) return;
        throw new ConsoleAccessDeniedException(String.join(", ", codes));
    }

    /**
     * 按资源类型和动作核对业务模块权限，失败时报告具体操作。
     *
     * @param type 实际业务资源类型
     * @param action 待检查的资源操作
     */
    public void requireResource(String type, String action) {
        if (!canResource(type, action)) throw new ConsoleAccessDeniedException(resourceModule(type) + ":" + action);
    }

    /**
     * 区分普通模块、内置资源与迁移计划等特殊授权路径。
     *
     * @param type 实际业务资源类型
     * @param action 待检查的资源操作
     * @return 当前身份可执行所选资源动作时为 true
     */
    public boolean canResource(String type, String action) {
        if ("TRANSFER_PLAN".equals(type)) return can("transfer:view") && ("view".equals(action) || can("transfer:import"));
        String module = resourceModule(type);
        if (can(module + ":" + action)) return true;
        if ("variable".equals(module) && (can("constant:" + action) || can("builtin-constant:" + action))) return true;
        return java.util.Set.of("variable", "constant", "object", "validation", "function").contains(module)
                && can("builtin-" + module + ":" + action);
    }

    /**
     * 从固定资源类型表中选择对应的权限前缀，未知类型报告参数错误。
     *
     * @param type 实际业务资源类型
     * @return 业务权限模块编码
     */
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
