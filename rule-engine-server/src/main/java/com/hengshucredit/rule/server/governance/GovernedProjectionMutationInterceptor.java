package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.model.ApiResponse;

import com.alibaba.fastjson.JSON;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 在 HTTP 边界拒绝绕过审批的旧版直接写入接口。审批通过后的进程内业务写入仍由资源适配器负责。
 */
public class GovernedProjectionMutationInterceptor implements HandlerInterceptor {

    public static final String ERROR_CODE = "GOVERNANCE_APPROVAL_REQUIRED";

    /**
     * 拦截标记为直接修改生效记录的旧入口，写入统一的 HTTP 409 响应。
     *
     * @param request 原始 HTTP 请求
     * @param response 接收冲突错误的 HTTP 响应
     * @param handler Spring 选择的请求处理器
     * @return 仅非受限处理器允许继续执行
     * @throws Exception 输出响应失败
     */
    @Override
    public boolean preHandle(HttpServletRequest request,
                             HttpServletResponse response,
                             Object handler) throws Exception {
        if (!(handler instanceof HandlerMethod handlerMethod)
                || handlerMethod.getMethodAnnotation(
                GovernedProjectionMutation.class) == null) {
            return true;
        }
        response.setStatus(HttpServletResponse.SC_CONFLICT);
        response.setCharacterEncoding("UTF-8");
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(JSON.toJSONString(ApiResponse.fail(
                com.hengshucredit.rule.model.PlatformCode.GOVERNANCE_CONFLICT, ERROR_CODE)));
        return false;
    }
}
