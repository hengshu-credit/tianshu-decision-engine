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

@RequiredArgsConstructor
public class ConsolePermissionInterceptor implements HandlerInterceptor {
    public static final String AUTHORIZED_PERMISSION = ConsolePermissionInterceptor.class.getName() + ".permission";

    private final RuleEngineConsoleLoginProperties properties;
    private final ConsolePermissionService permissionService;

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

    private boolean deny(HttpServletResponse response,
                         String message) throws Exception {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setCharacterEncoding("UTF-8");
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(JSON.toJSONString(
                ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PERMISSION_DENIED, message)));
        return false;
    }

    private boolean isProtectedManagementPath(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path != null && path.startsWith("/api/rule/");
    }

    private boolean isDashboardPath(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path != null && (path.equals("/api/rule/dashboard")
                || path.startsWith("/api/rule/dashboard/"));
    }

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
