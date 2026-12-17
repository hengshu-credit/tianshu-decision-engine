package com.hengshucredit.rule.server.security;

import com.hengshucredit.rule.model.ApiResponse;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.server.consolelogin.RuleEngineConsoleLoginProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/** 在进入控制台处理器前核对方法或类声明的权限，无显式声明时按请求路径和方法识别，受保护路径缺少映射时拒绝。 */
@RequiredArgsConstructor
public class ConsolePermissionInterceptor implements HandlerInterceptor {
    public static final String AUTHORIZED_PERMISSION = ConsolePermissionInterceptor.class.getName() + ".permission";

    private final RuleEngineConsoleLoginProperties properties;
    private final ConsolePermissionService permissionService;

    /**
     * 优先检查方法及控制器显式授权，也可接受 anyOf 中的替代权限。通过后记录命中的权限供目标级检查。
     *
     * @param request 当前控制台 HTTP 请求
     * @param response 无权限时写回的 HTTP 响应
     * @param handler Spring 匹配的控制器或其他处理器
     * @return 请求可进入下一步时为 true，拒绝后返回 false
     * @throws Exception 执行请求拦截或返回响应失败
     */
    @Override
    public boolean preHandle(HttpServletRequest request,
                             HttpServletResponse response,
                             Object handler) throws Exception {
        if (!(handler instanceof HandlerMethod handlerMethod)) {
            return true;
        }
        RequirePermission requirement = handlerMethod.getMethodAnnotation(
                RequirePermission.class);
        if (requirement == null) {
            requirement = AnnotatedElementUtils.findMergedAnnotation(
                    handlerMethod.getBeanType(), RequirePermission.class);
        }
        if (requirement == null) {
            if (isDashboardPath(request)) {
                return true;
            }
            String implicitPermission =
                    resolveImplicitPermission(request);
            if (implicitPermission == null) {
                if (isProtectedManagementPath(request)) {
                    return deny(response, "PERMISSION_MAPPING_MISSING");
                }
                return true;
            }
            if ("sftp:logs".equals(implicitPermission)) {
                Long user = resolveUserId(request.getSession(false));
                if (user != null && permissionService.hasPermission(user, "builtin-sftp:logs")) {
                    request.setAttribute(AUTHORIZED_PERMISSION, "builtin-sftp:logs");
                    return true;
                }
            }
            return authorize(request, response, implicitPermission);
        }
        Long userId = resolveUserId(request.getSession(false));
        if (userId != null) {
            // 空权限只用于已登录用户的前端访问留痕，事件对象另行校验权限。
            if (requirement.value().isEmpty()) return true;
            if (permissionService.hasPermission(userId, requirement.value())) {
                request.setAttribute(AUTHORIZED_PERMISSION, requirement.value()); return true;
            }
            for (String code : requirement.anyOf()) if (permissionService.hasPermission(userId, code)) {
                request.setAttribute(AUTHORIZED_PERMISSION, code); return true;
            }
        }
        return deny(response, "PERMISSION_DENIED");
    }

    /**
     * 从会话解析账户并验证隐式权限，成功时把命中编码附到请求。
     *
     * @param request 当前控制台 HTTP 请求
     * @param response 无权限时写回的 HTTP 响应
     * @param permissionCode 从路由推断的权限编码
     * @return 允许访问时为 true，不允许时写回错误并返回 false
     * @throws Exception 执行请求拦截或返回响应失败
     */
    private boolean authorize(HttpServletRequest request,
                              HttpServletResponse response,
                              String permissionCode) throws Exception {
        Long userId = resolveUserId(request.getSession(false));
        if (userId != null
                && permissionService.hasPermission(
                userId, permissionCode)) {
            request.setAttribute(AUTHORIZED_PERMISSION, permissionCode);
            return true;
        }
        return deny(response, "PERMISSION_DENIED");
    }

    /**
     * 写入 HTTP 403 和平台权限拒绝 JSON，终止请求。
     *
     * @param response 无权限时写回的 HTTP 响应
     * @param message 拒绝访问的具体原因
     * @return 固定为 false，供前置拦截阶段直接返回
     * @throws Exception 执行请求拦截或返回响应失败
     */
    private boolean deny(HttpServletResponse response,
                         String message) throws Exception {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setCharacterEncoding("UTF-8");
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(JSON.toJSONString(
                ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PERMISSION_DENIED, message)));
        return false;
    }

    /**
     * 检查请求是否属于必须存在权限映射的管理路径。
     *
     * @param request 当前控制台 HTTP 请求
     * @return 位于受保护管理前缀下时为 true
     */
    private boolean isProtectedManagementPath(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path != null && path.startsWith("/api/rule/");
    }

    /**
     * 区分由看板自身按数据范围鉴权的请求。
     *
     * @param request 当前控制台 HTTP 请求
     * @return 匹配看板根路径或子路径时为 true
     */
    private boolean isDashboardPath(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path != null && (path.equals("/api/rule/dashboard")
                || path.startsWith("/api/rule/dashboard/"));
    }

    /**
     * 按路径、请求方法及日志模块推断查看、创建、审批、提交等权限。
     *
     * @param request 当前控制台 HTTP 请求
     * @return 应校验的权限编码，无隐式映射时为空
     */
    private String resolveImplicitPermission(
            HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path == null || !path.startsWith("/api/rule/")) {
            return null;
        }
        // The shared log list applies an exact SQL equality filter for this single module.
        if ("/api/rule/runtime-log/list".equals(path) && "GET".equals(request.getMethod())
                && java.util.Arrays.equals(request.getParameterValues("moduleType"), new String[]{"SFTP"}))
            return "sftp:logs";
        String module = modulePermission(path);
        if (module == null) {
            return null;
        }
        if ("project".equals(module) && path.endsWith("/full")) {
            return "project-auth:reveal";
        }
        String method = request.getMethod();
        if ("GET".equalsIgnoreCase(method)
                || "HEAD".equalsIgnoreCase(method)
                || "OPTIONS".equalsIgnoreCase(method)) {
            return module + ":view";
        }
        String lowerPath = path.toLowerCase();
        if (lowerPath.matches(
                ".*/(approve|reject)(/.*)?$")) {
            return module + ":approve";
        }
        if (lowerPath.matches(
                ".*/(submit|publish|unpublish|offline|rollback)(/.*)?$")) {
            return module + ":submit";
        }
        if ("DELETE".equalsIgnoreCase(method)) return module + ":delete";
        if ("POST".equalsIgnoreCase(method) && (path.matches("/api/rule/(database|datasource|definition|project)") || path.equals("/api/rule/datasource/api-config"))) return module + ":create";
        return module + ":edit";
    }

    /**
     * 将规则管理路径的首段映射到业务权限模块。
     *
     * @param path 已匹配管理前缀的请求路径
     * @return 匹配的模块前缀，不支持的命名空间返回 null
     */
    private String modulePermission(String path) {
        String namespace = path.substring("/api/rule/".length()).split("/", 2)[0];
        return switch (namespace) {
            case "project", "model", "datasource", "database", "function",
                 "experiment", "list", "billing", "lineage" -> namespace;
            case "definition", "expression", "artifact" -> "rule";
            case "variable" -> "variable";
            case "dataobject" -> "object";
            case "field-validation" -> "validation";
            case "log", "runtime-log" -> "log";
            case "sftp" -> "sftp";
            default -> null;
        };
    }

    /**
     * 从已建立会话的账户属性中提取身份，不新建会话。
     *
     * @param session 请求当前的会话，允许为空
     * @return 账户主键，无法确认时为空
     */
    private Long resolveUserId(HttpSession session) {
        if (session == null) return null;
        Object value = session.getAttribute(properties.getSessionUserIdAttribute());
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) return null;
        try {
            return Long.valueOf(value.toString());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
