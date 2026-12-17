package com.hengshucredit.rule.server.auth;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;

/** 在同步、运行、开放接口、日志上报与令牌请求进入鉴权前限制报文大小，并提供可供验签重复读取的原文。 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class ProjectAuthBodyFilter extends OncePerRequestFilter {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hengshucredit.rule.server.system.SystemResponseMapping responseMapping;

    private static final String[] PATH_PREFIXES = {
            "/api/sync",
            "/api/rule/sync",
            "/api/rule/runtime",
            "/api/rule/openapi",
            "/api/rule/log/report",
            "/api/rule/auth/token"
    };

    /**
     * 以完整前缀或其子路径匹配受保护的业务端点。
     *
     * @param request 待进入鉴权链的 HTTP 请求
     * @return 路径无需缓存报文时为 true
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        for (String prefix : PATH_PREFIXES) {
            if (uri.equals(prefix) || uri.startsWith(prefix + "/")) return false;
        }
        return true;
    }

    /**
     * 先检查声明长度，再按实际读取量缓存正文。超限时终止后续处理并返回错误。
     *
     * @param request 待进入鉴权链的 HTTP 请求
     * @param response 用于写回拒绝状态的 HTTP 响应
     * @param filterChain 接收缓存包装请求的后续过滤器链
     * @throws ServletException 请求过滤或后续处理发生Servlet异常
     * @throws IOException 读取鉴权请求或写出错误响应失败
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (request.getContentLengthLong() > CachedBodyHttpServletRequest.MAX_BODY_SIZE) {
            rejectOversizedBody(response);
            return;
        }
        try {
            filterChain.doFilter(new CachedBodyHttpServletRequest(request), response);
        } catch (RequestBodyTooLargeException e) {
            rejectOversizedBody(response);
        }
    }

    /**
     * 为超限请求写入 HTTP 413 和经过对外结果码映射的 JSON 错误。
     *
     * @param response 用于写回拒绝状态的 HTTP 响应
     * @throws IOException 读取鉴权请求或写出错误响应失败
     */
    private void rejectOversizedBody(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
        response.setContentType("application/json;charset=UTF-8");
        var body = com.hengshucredit.rule.model.ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.REQUEST_TOO_LARGE, null);
        if (responseMapping != null) responseMapping.apply(body, response::setHeader);
        response.getWriter().write(com.alibaba.fastjson.JSON.toJSONString(body));
    }
}
