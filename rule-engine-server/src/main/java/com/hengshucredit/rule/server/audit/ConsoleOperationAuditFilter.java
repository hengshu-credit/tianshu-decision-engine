package com.hengshucredit.rule.server.audit;

import com.hengshucredit.rule.server.auth.TrustedClientAddressResolver;
import com.hengshucredit.rule.server.consolelogin.RuleEngineConsoleLoginProperties;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.Locale;

/** 在过滤器入口记录会话、来源和计时信息，控制器处理结束后根据响应及异常确定结果并追加日志。 */
@Slf4j
@Component
@Order(20)
@RequiredArgsConstructor
public class ConsoleOperationAuditFilter extends OncePerRequestFilter {
    private final RuleEngineConsoleLoginProperties properties;
    private final TrustedClientAddressResolver addressResolver;
    private final ConsoleOperationAudit audit;
    private final ConsoleOperationLogService logs;

    /**
     * 根据路径与请求方法决定是否跳过审计，保留登录和退出操作。
     *
     * @param request 当前 HTTP 请求
     * @return 非控制台请求、同步执行等对外接口和普通预检请求返回 true
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path.equals("/api/auth/console/login") || path.equals("/api/auth/console/logout")) return false;
        return !path.startsWith("/api/rule/") || path.startsWith("/api/rule/sync/")
                || path.startsWith("/api/rule/openapi/") || path.startsWith("/api/rule/runtime/")
                || path.equals("/api/rule/auth/token") || path.equals("/api/rule/log/report")
                || "OPTIONS".equals(request.getMethod());
    }

    /**
     * 建立请求级审计状态并执行后续处理。在退出时为可识别的操作者记录成败和耗时，业务异常继续向上传递。
     *
     * @param request 当前 HTTP 请求
     * @param response 读取最终 HTTP 状态的响应对象
     * @param chain 继续处理登录、鉴权及控制器方法的过滤器链
     * @throws ServletException 请求过滤或后续处理发生Servlet异常
     * @throws IOException 执行请求拦截或返回响应失败
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
        var state = new ConsoleOperationAudit.State();
        request.setAttribute(ConsoleOperationAudit.STATE, state);
        var entry = state.log;
        HttpSession session = request.getSession(false);
        if (session != null) {
            Object id = session.getAttribute(properties.getSessionUserIdAttribute());
            if (id instanceof Number number) entry.setUserId(number.longValue());
            Object username = session.getAttribute(properties.getSessionUsernameAttribute());
            if (username != null) entry.setUsername(username.toString());
        }
        if (entry.getUsername() == null && !properties.isEnabled()) entry.setUsername(ConsoleOperatorResolver.SYSTEM_CONSOLE);
        entry.setRequestMethod(request.getMethod());
        entry.setRequestPath(ConsoleOperationAudit.limit(request.getRequestURI(), 512));
        entry.setPagePath(pagePath(request.getHeader("X-Console-Page")));
        entry.setModule(module(request.getRequestURI()));
        entry.setAction(action(request.getMethod(), request.getRequestURI()));
        entry.setClientIp(addressResolver.resolveTransport(request));
        entry.setBrowserHeadersJson(browserHeaders(request));
        entry.setCreateTime(LocalDateTime.now());
        boolean thrown = false;
        try { chain.doFilter(request, response); }
        catch (ServletException | IOException | RuntimeException error) { thrown = true; throw error; }
        finally {
            if (entry.getUsername() == null && request.getSession(false) != null) {
                HttpSession authenticated = request.getSession(false);
                Object id = authenticated.getAttribute(properties.getSessionUserIdAttribute());
                Object username = authenticated.getAttribute(properties.getSessionUsernameAttribute());
                if (id instanceof Number number && username != null) { entry.setUserId(number.longValue()); entry.setUsername(username.toString()); }
            }
            if (entry.getUsername() != null) {
                int code = thrown ? 500 : entry.getResultCode() == null ? response.getStatus() : entry.getResultCode();
                entry.setResultCode(code);
                entry.setOutcome(code == 401 || code == 403 ? "DENIED" : code >= 200 && code < 300 && !state.executionFailed ? "SUCCESS" : "FAILED");
                entry.setDurationMs((System.nanoTime() - state.started) / 1_000_000);
                entry.setLeaveTime(LocalDateTime.now());
                audit.finish(request);
                try { logs.append(entry); }
                catch (RuntimeException error) { log.error("操作日志写入失败: actor={}, method={}, path={}", entry.getUsername(), entry.getRequestMethod(), entry.getRequestPath(), error); }
            }
        }
    }

    /**
     * 从请求头白名单读取浏览器和语言信息，清理控制字符并限制长度。
     *
     * @param request 当前 HTTP 请求
     * @return 规范化的请求头摘要 JSON，没有可用字段时为空
     */
    static String browserHeaders(HttpServletRequest request) {
        var headers = new java.util.LinkedHashMap<String,String>();
        for (String name : java.util.List.of("User-Agent", "Accept-Language", "Sec-CH-UA", "Sec-CH-UA-Platform", "Sec-CH-UA-Mobile")) {
            String value = request.getHeader(name);
            if (value != null && !value.isBlank()) headers.put(name,
                    ConsoleOperationAudit.limit(value.replaceAll("[\\p{Cntrl}]", " ").trim(), name.equals("User-Agent") ? 384 : 112));
        }
        return headers.isEmpty() ? null : com.hengshucredit.rule.server.artifact.CanonicalJson.write(headers);
    }

    /**
     * 清理前端提供的页面位置，剔除未经允许的参数。
     *
     * @param path 页面路径请求头或活动上报中的原值
     * @return 可记录的相对路径，输入无效时为空
     */
    public static String pagePath(String path) {
        return ConsoleOperationPage.sanitize(path);
    }

    /**
     * 将接口命名空间归入操作日志模块，同类页面和接口使用同一模块编码。
     *
     * @param path 已经匹配控制台审计范围的请求路径
     * @return 供日志筛选的模块编码
     */
    static String module(String path) {
        if (path.startsWith("/api/auth/console/")) return "account";
        String namespace = path.substring("/api/rule/".length()).split("/", 2)[0];
        return switch (namespace) {
            case "definition", "expression", "artifact" -> "rule";
            case "variable", "dataobject", "field-validation" -> "field";
            case "runtime-log" -> "log";
            case "governance" -> "approval";
            case "console" -> "account";
            default -> namespace;
        };
    }

    /**
     * 结合请求方法和具体路径识别登录、查看、导出、审批或执行等初始动作。
     *
     * @param method 实际 HTTP 方法
     * @param path 已经匹配控制台审计范围的请求路径
     * @return 后续可由请求元信息修正的动作编码
     */
    static String action(String method, String path) {
        if (path.equals("/api/auth/console/login")) return "LOGIN";
        if (path.equals("/api/auth/console/logout")) return "LOGOUT";
        if (path.startsWith("/api/rule/transfer/preview") || path.equals("/api/rule/expression/schema")
                || path.equals("/api/rule/test-schema") || path.equals("/api/rule/function/methods")
                || path.matches("/api/rule/definition/[0-9]+/revisions/[0-9]+/preflight")) return "READ";
        if (path.equals("/api/rule/variable/preview")) return "DEBUG";
        if ("GET".equals(method) || "HEAD".equals(method)) return path.contains("download") || path.endsWith("/export") ? "EXPORT" : "READ";
        String lower = path.toLowerCase(Locale.ROOT);
        if ("DELETE".equals(method) || lower.matches("/api/rule/governance/rules/[^/]+/delete")) return "DELETE";
        if (lower.matches(".*/publish(/.*)?$")) return "PUBLISH";
        if (lower.matches(".*/(offline|unpublish)(/.*)?$")) return "OFFLINE";
        if (lower.matches(".*/(rollback|restore)(/.*)?$")) return "ROLLBACK";
        if (lower.matches(".*/compile(/.*)?$")) return "COMPILE";
        for (String action : new String[]{"approve", "reject", "submit", "cancel", "import", "export"}) {
            if (lower.matches(".*/" + action + "(?:/.*)?$")) return action.toUpperCase(Locale.ROOT);
        }
        if (lower.matches(".*/(execute|execute-validated|test|invoke|invoke-preview|auth-test|replay|query|trials)(/.*)?$")) return "DEBUG";
        if ("POST".equals(method) && (lower.matches(".*/(upload|copy|temporary-draft)(/.*)?$")
                || lower.matches("/api/rule/(project|definition|variable|dataobject|function|datasource|database|experiment|list/library|billing/config)")
                || lower.matches(".*/api-scenarios$") || lower.endsWith("/revisions/draft"))) return "CREATE";
        return "UPDATE";
    }
}
