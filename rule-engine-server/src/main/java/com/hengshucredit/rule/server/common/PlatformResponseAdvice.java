package com.hengshucredit.rule.server.common;

import com.hengshucredit.rule.core.trace.ServiceTrace;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.dto.RuleResult;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/** 在响应写出前根据内部平台状态设置 HTTP 状态和追踪头。文件与第三方原始报文保持原样。 */
@RestControllerAdvice
public class PlatformResponseAdvice implements ResponseBodyAdvice<Object> {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hengshucredit.rule.server.system.SystemResponseMapping mapping;
    /**
     * 允许转换前检查各类控制器返回值，实际只处理统一响应。
     *
     * @param method 方法返回值元信息
     * @param converter Spring 选中的响应转换器
     * @return 始终为 true
     */
    @Override public boolean supports(MethodParameter method, Class<? extends HttpMessageConverter<?>> converter) {
        return true;
    }

    /**
     * 外部路径应用展示码表。统一响应按内部分类写入状态与追踪头，限流时增加按秒取整的重试提示。
     *
     * @param body 待写出的响应体
     * @param method 控制器返回值信息
     * @param mediaType 协商后的响应媒体类型
     * @param converter 消息转换器类型
     * @param request 用于识别原始请求路径的对象
     * @param response 待更新状态和头部的 HTTP 响应
     * @return 原响应对象，统一响应的展示映射可原地更新
     */
    @Override public Object beforeBodyWrite(Object body, MethodParameter method, MediaType mediaType,
            Class<? extends HttpMessageConverter<?>> converter, ServerHttpRequest request, ServerHttpResponse response) {
        if (body instanceof ApiResponse<?> envelope) {
            String path = request.getURI().getPath();
            if (request instanceof org.springframework.http.server.ServletServerHttpRequest servlet
                    && servlet.getServletRequest().getAttribute(jakarta.servlet.RequestDispatcher.ERROR_REQUEST_URI) instanceof String original) path = original;
            if (mapping != null && com.hengshucredit.rule.server.system.SystemResponseMapping.externalPath(path)) mapping.apply(envelope, response.getHeaders()::set);
            if (envelope.status().httpStatus() >= 400 || envelope.getTraceId() != null) {
                ServiceTrace.event("platform_response", envelope.status().httpStatus() >= 500 ? "ERROR" : envelope.status().httpStatus() >= 400 ? "WARN" : "INFO",
                        "root_trace_id", envelope.getTraceId(), "error_code", envelope.status().name(),
                        "status_code", envelope.status().httpStatus());
            }
            response.setStatusCode(HttpStatusCode.valueOf(envelope.status().httpStatus()));
            if (envelope.getTraceId() != null) response.getHeaders().set("X-Trace-Id", envelope.getTraceId());
            if (envelope.status().httpStatus() == 429) {
                Long delay = envelope.getData() instanceof RuleResult result ? result.getRetryAfterMs() : null;
                response.getHeaders().set("Retry-After", String.valueOf(delay == null ? 1 : Math.max(1, (delay + 999) / 1000)));
            }
        }
        return body;
    }
}
