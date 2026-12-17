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

/** 控制业务侧规则同步、调用、日志上报和令牌签发的鉴权边界。执行请求另行处理访问策略、超时和资源许可。 */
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
    
    /**
     * 校验调用凭据、机构路由、来源限制及执行预算，记录鉴权结果。被拒绝时写入错误并停止后续操作。
     *
     * @param request 待验证或已完成的 HTTP 请求
     * @param response 用于写入认证状态、错误和容量提示的响应
     * @param handler Spring 匹配的请求处理器
     * @return 通过鉴权或无需业务鉴权时为 true
     * @throws Exception 执行请求拦截或返回响应失败
     */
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

    /**
     * 在执行结束或抛出异常后关闭已有项目许可、释放排队名额并清理请求期限。
     *
     * @param request 待验证或已完成的 HTTP 请求
     * @param response 用于写入认证状态、错误和容量提示的响应
     * @param handler Spring 匹配的请求处理器
     * @param ex 处理器抛出的异常，正常结束时为空
     */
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

    /**
     * 若本请求已取得执行名额，先移除请求属性再归还名额，防止重复释放。
     *
     * @param request 待验证或已完成的 HTTP 请求
     */
    private void releaseAdmission(HttpServletRequest request) {
        if (request.getAttribute(ADMISSION_ATTRIBUTE) instanceof ExecutionAdmission lane) {
            request.removeAttribute(ADMISSION_ATTRIBUTE);
            lane.leave();
        }
    }

    /**
     * 按访问路径选择开放接口或统一平台错误格式，设置对应 HTTP 状态及响应内容。
     *
     * @param request 待验证或已完成的 HTTP 请求
     * @param response 用于写入认证状态、错误和容量提示的响应
     * @param status 本次拒绝访问或容量不足的接口状态
     * @throws java.io.IOException 执行请求拦截或返回响应失败
     */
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

    /**
     * 在容量拒绝时设置建议重试间隔、队列深度和限制来源，便于调用方决定重试时机。
     *
     * @param request 待验证或已完成的 HTTP 请求
     * @param response 用于写入认证状态、错误和容量提示的响应
     * @param status 本次拒绝访问或容量不足的接口状态
     */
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

    /**
     * 检查机构身份可使用的换取令牌、提交执行、状态查询与恢复路径。
     *
     * @param method 请求使用的 HTTP 方法
     * @param uri 不带查询参数的请求路径
     * @return 请求方法和路径同时匹配机构开放范围时为 true
     */
    static boolean institutionRoute(String method, String uri) {
        if ("GET".equals(method)) return uri.matches("/api/rule/runtime/executions/[^/]+(?:/result)?");
        return "POST".equals(method) && (uri.equals("/api/rule/auth/token")
                || uri.matches("/api/rule/(?:sync/(?:execute|orders)|runtime/experiment/execute|openapi)/[^/]+")
                || uri.matches("/api/rule/runtime/executions/[^/]+/resume"));
    }

    /**
     * 识别先登记订单再由执行通道处理的入口。
     *
     * @param uri 不带查询参数的请求路径
     * @return 需延后申请执行资源时为 true
     */
    private static boolean deferredExecution(String uri) {
        return uri.startsWith("/api/rule/runtime/experiment/execute/") || uri.startsWith("/api/rule/sync/execute/")
                || uri.startsWith("/api/rule/sync/orders/")
                || uri.startsWith("/api/rule/openapi/");
    }

    /**
     * 判断是否应应用业务执行并发及期限限制，包含订单恢复请求。
     *
     * @param uri 不带查询参数的请求路径
     * @return 属于规则、实验执行或恢复路径时为 true
     */
    static boolean isExecutionPath(String uri) {
        return uri != null && (uri.startsWith("/api/rule/openapi/")
                || uri.startsWith("/api/rule/sync/execute/")
                || uri.startsWith("/api/rule/sync/orders/")
                || uri.startsWith("/api/rule/runtime/experiment/execute/")
                || uri.startsWith("/api/rule/runtime/executions/") && uri.endsWith("/resume"));
    }

    /**
     * 按完整前缀或其子路径匹配业务侧鉴权范围。
     *
     * @param uri 不带查询参数的请求路径
     * @return 需校验业务凭据时为 true
     */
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
