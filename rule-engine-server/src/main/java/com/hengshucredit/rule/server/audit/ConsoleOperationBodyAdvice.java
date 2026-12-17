package com.hengshucredit.rule.server.audit;

import lombok.RequiredArgsConstructor;
import org.springframework.core.MethodParameter;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.*;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;
import java.lang.reflect.Type;

/** 在 Spring 消息转换前后把请求及响应元信息交给操作审计，业务对象保持原样。 */
@ControllerAdvice
@RequiredArgsConstructor
public class ConsoleOperationBodyAdvice extends RequestBodyAdviceAdapter implements ResponseBodyAdvice<Object> {
    private final ConsoleOperationAudit audit;
    /**
     * 为所有请求体转换器注册读取回调，是否采集由请求审计状态决定。
     *
     * @param parameter 控制器方法参数描述
     * @param type 反序列化目标类型
     * @param converter Spring 选用的消息转换器类型
     * @return 始终为 true
     */
    @Override public boolean supports(MethodParameter parameter, Type type, Class<? extends HttpMessageConverter<?>> converter) { return true; }
    /**
     * 请求体读取完成后在 Servlet 上下文中提取审计元信息。
     *
     * @param body 消息转换器生成的请求对象
     * @param input 本次读取的 HTTP 输入消息
     * @param parameter 控制器方法参数描述
     * @param type 反序列化目标类型
     * @param converter Spring 选用的消息转换器类型
     * @return 未经改写的原请求体对象
     */
    @Override public Object afterBodyRead(Object body, HttpInputMessage input, MethodParameter parameter, Type type, Class<? extends HttpMessageConverter<?>> converter) {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) audit.capture(attributes.getRequest(), body);
        return body;
    }
    /**
     * 对所有响应体转换器开放写出前回调。
     *
     * @param parameter 控制器方法的返回值描述
     * @param converter Spring 选用的消息转换器类型
     * @return 始终为 true
     */
    @Override public boolean supports(MethodParameter parameter, Class<? extends HttpMessageConverter<?>> converter) { return true; }
    /**
     * 在 Servlet 响应序列化前采集操作结果，其他请求类型直接透传。
     *
     * @param body 待序列化的业务响应
     * @param parameter 控制器返回值描述
     * @param mediaType 响应选择的媒体类型
     * @param converter 响应消息转换器类型
     * @param request 当前服务端请求
     * @param response 待写出的服务端响应
     * @return 未经改写的原响应体
     */
    @Override public Object beforeBodyWrite(Object body, MethodParameter parameter, MediaType mediaType, Class<? extends HttpMessageConverter<?>> converter, ServerHttpRequest request, ServerHttpResponse response) {
        if (request instanceof ServletServerHttpRequest servlet) audit.result(servlet.getServletRequest(), body);
        return body;
    }
}
