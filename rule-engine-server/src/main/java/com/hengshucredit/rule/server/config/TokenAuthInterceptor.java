package com.hengshucredit.rule.server.config;

import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.auth.ProjectAccessPolicy;
import com.hengshucredit.rule.server.auth.ProjectExecutionGuard;
import com.hengshucredit.rule.server.auth.TrustedClientAddressResolver;
import com.hengshucredit.rule.server.openapi.OpenApiErrorResponder;
import com.hengshucredit.rule.server.openapi.OpenApiStatus;
import com.hengshucredit.rule.server.openapi.OpenApiStatuses;
import com.hengshucredit.rule.server.service.ProjectAuthService;
import com.hengshucredit.rule.server.service.RequestDeadlineContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Token认证拦截器
 * 用于验证客户端请求的Token有效性
 */
@Slf4j
@Component
public class TokenAuthInterceptor implements HandlerInterceptor {
    
    @Autowired
    private ProjectAuthService projectAuthService;

    @Autowired
    private TrustedClientAddressResolver clientAddressResolver;

    @Autowired
    private ProjectExecutionGuard executionGuard;

    @Autowired(required = false)
    private OpenApiErrorResponder openApiErrorResponder;
    @Autowired(required = false)
    private com.hengshucredit.rule.server.system.SystemResponseMapping responseMapping;

    @Autowired private ExecutionAdmission admission;
    private static final String ADMISSION_ATTRIBUTE = TokenAuthInterceptor.class.getName() + ".admitted";

    private static final String PERMIT_ATTRIBUTE = TokenAuthInterceptor.class.getName() + ".permit";
    
    // 需要验证Token的路径（同步API）
    private static final String[] PROTECTED_PATH_PREFIXES = {
        "/api/sync",
        "/api/rule/sync",
        "/api/rule/runtime",
        "/api/rule/openapi",
        "/api/rule/log/report",
        "/api/rule/auth/token"
    };
    
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        String uri = request.getRequestURI();
        
        // 检查是否是需要保护的路径
        boolean needAuth = isProtectedPath(uri);
        
        // 不需要认证的路径直接放行
        if (!needAuth) {
            return true;
        }
        long requestStartedAt = RequestDeadlineContext.currentNanoTime();

        boolean tokenRequest = "/api/rule/auth/token".equals(uri);
        if (tokenRequest && !projectAuthService.isTokenRequestAllowed(request)) {
            projectAuthService.recordAccess(request, null, false, "RATE_LIMITED");
            writeError(request, response, OpenApiStatuses.requestTooFrequent());
            return false;
        }
        
        ProjectAuthContext context = projectAuthService.authenticate(request);
        if (context == null) {
            if (tokenRequest) {
                projectAuthService.recordTokenFailure(request);
            }
            projectAuthService.recordAccess(request, null, false, "INVALID_CREDENTIAL");
            log.warn("Invalid project credential for request: {}", uri);
            writeError(request, response, projectAuthService.authenticationFailureStatus(request));
            return false;
        }
        context.attach(request);
        if (context.isInstitutionAccess() && !institutionRoute(request.getMethod(), uri)) {
            projectAuthService.recordAccess(request, context, false, "RESOURCE_NOT_ALLOWED");
            writeError(request, response, OpenApiStatuses.requestProductUnauthorized());
            return false;
        }
        ProjectAccessPolicy policy = context.getAccessPolicy();
        String clientIp = clientAddressResolver.resolve(request);
        if (!policy.getIpWhitelist().isEmpty()
                && !clientAddressResolver.matchesIp(clientIp, policy.getIpWhitelist())) {
            projectAuthService.recordAccess(request, context, false, "IP_NOT_ALLOWED");
            writeError(request, response, OpenApiStatuses.ipRestricted());
            return false;
        }
        if (!clientAddressResolver.matchesHost(request.getHeader("Host"), policy.getHostWhitelist())) {
            projectAuthService.recordAccess(request, context, false, "HOST_NOT_ALLOWED");
            writeError(request, response, OpenApiStatuses.domainRestricted());
            return false;
        }
        if (isExecutionPath(uri)) {
            try {
                boolean registerFirst = deferredExecution(uri);
                if (!registerFirst && admission != null) {
                    var lane = admission.forProject(context.getProjectId());
                    if (!lane.enter(requestStartedAt, policy.getRequestTimeoutMs())) {
                        request.setAttribute(ADMISSION_ATTRIBUTE + ".depth", lane.depth());
                        writeError(request, response, OpenApiStatuses.qpsConcurrencyExceeded());
                        return false;
                    }
                    request.setAttribute(ADMISSION_ATTRIBUTE, lane);
                }
                // A durable submission is authenticated here. Its project permit is acquired when execution actually starts.
                if (!registerFirst) request.setAttribute(PERMIT_ATTRIBUTE, executionGuard.acquire(context.getAuthId(), policy));
                RequestDeadlineContext.startAt(requestStartedAt, policy.getRequestTimeoutMs());
            } catch (ProjectExecutionGuard.Rejected e) {
                releaseAdmission(request);
                projectAuthService.recordAccess(request, context, false, e.getReason().name());
                writeError(request, response, OpenApiStatuses.qpsConcurrencyExceeded());
                return false;
            } catch (RuntimeException error) {
                releaseAdmission(request);
                throw error;
            }
        }
        if ("GRACE".equals(context.getAuthPhase())) {
            response.setHeader("X-Rule-Token-State", "grace");
        }
        if (tokenRequest) {
            projectAuthService.clearTokenFailures(request);
        }
        try {
            projectAuthService.recordAccess(request, context, true, null);
            return true;
        } catch (RuntimeException error) {
            afterCompletion(request, response, handler, error);
            throw error;
        }
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        Object permit = request.getAttribute(PERMIT_ATTRIBUTE);
        if (permit instanceof ProjectExecutionGuard.Permit) {
            ((ProjectExecutionGuard.Permit) permit).close();
            request.removeAttribute(PERMIT_ATTRIBUTE);
        }
        releaseAdmission(request);
        RequestDeadlineContext.clear();
    }

    private void releaseAdmission(HttpServletRequest request) {
        if (request.getAttribute(ADMISSION_ATTRIBUTE) instanceof ExecutionAdmission lane) {
            request.removeAttribute(ADMISSION_ATTRIBUTE);
            lane.leave();
        }
    }

    private void writeError(HttpServletRequest request, HttpServletResponse response,
                            OpenApiStatus status) throws java.io.IOException {
        if (request.getRequestURI() != null && request.getRequestURI().startsWith("/api/rule/openapi/")
                && openApiErrorResponder != null) {
            openApiErrorResponder.write(request, response, status);
            return;
        }
        response.setStatus(status.getHttpStatus());
        addCapacityHeaders(request, response, status);
        response.setContentType("application/json;charset=UTF-8");
        var body = com.hengshucredit.rule.model.ApiResponse.fail(
                com.hengshucredit.rule.model.PlatformCode.find(status.getCode()), status.getDetail());
        if (responseMapping != null) responseMapping.apply(body, response::setHeader);
        response.getWriter().write(com.alibaba.fastjson.JSON.toJSONString(body));
    }

    private void addCapacityHeaders(HttpServletRequest request, HttpServletResponse response,
                                    OpenApiStatus status) {
        if (status == null || status.getHttpStatus() != 429) return;
        response.setHeader("Retry-After", "1");
        Object queued = request.getAttribute(ADMISSION_ATTRIBUTE + ".depth");
        response.setHeader("X-Rule-Queue-Depth", queued == null ? "0" : queued.toString());
        String limitName = OpenApiStatuses.QPS_CONCURRENCY_EXCEEDED.equals(status.getCode())
                ? "project-execution-guard" : "token-request-rate";
        response.setHeader("X-Rule-Limit-Name", queued == null ? limitName : "server-execution");
    }

    static boolean institutionRoute(String method, String uri) {
        if ("GET".equals(method)) return uri.matches("/api/rule/runtime/executions/[^/]+(?:/result)?");
        return "POST".equals(method) && (uri.equals("/api/rule/auth/token")
                || uri.matches("/api/rule/(?:sync/(?:execute|orders)|runtime/experiment/execute|openapi)/[^/]+")
                || uri.matches("/api/rule/runtime/executions/[^/]+/resume"));
    }

    private static boolean deferredExecution(String uri) {
        return uri.startsWith("/api/rule/runtime/experiment/execute/") || uri.startsWith("/api/rule/sync/execute/")
                || uri.startsWith("/api/rule/sync/orders/")
                || uri.startsWith("/api/rule/openapi/");
    }

    static boolean isExecutionPath(String uri) {
        return uri != null && (uri.startsWith("/api/rule/openapi/")
                || uri.startsWith("/api/rule/sync/execute/")
                || uri.startsWith("/api/rule/sync/orders/")
                || uri.startsWith("/api/rule/runtime/experiment/execute/")
                || uri.startsWith("/api/rule/runtime/executions/") && uri.endsWith("/resume"));
    }

    static boolean isProtectedPath(String uri) {
        if (uri == null) {
            return false;
        }
        for (String path : PROTECTED_PATH_PREFIXES) {
            if (uri.equals(path) || uri.startsWith(path + "/")) {
                return true;
            }
        }
        return false;
    }
    
}
