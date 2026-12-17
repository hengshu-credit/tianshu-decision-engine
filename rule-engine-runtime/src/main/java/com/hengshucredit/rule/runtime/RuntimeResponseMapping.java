package com.hengshucredit.rule.runtime;

import com.hengshucredit.rule.client.RuleEngineClient;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.ExternalCodeMapping;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/** 本地鉴权/参数错误与实际执行结果使用同一映射快照。 */
@RestControllerAdvice
public class RuntimeResponseMapping implements ResponseBodyAdvice<Object> {
    private final ObjectProvider<RuleEngineClient> sdk;
    /**
     * 为响应写出阶段保留按需获取 SDK 的入口，允许无 SDK 的部署模式。
     *
     * @param sdk 可选的运行时客户端提供器
     */
    public RuntimeResponseMapping(ObjectProvider<RuleEngineClient> sdk) { this.sdk = sdk; }
    /**
     * 在每次响应写出前读取客户端最新的结果码映射。
     *
     * @return 当前映射，未配置 SDK 时使用默认映射
     */
    private ExternalCodeMapping current() {
        RuleEngineClient client = sdk.getIfAvailable();
        return client == null ? ExternalCodeMapping.DEFAULT : client.getCodeMapping();
    }
    /**
     * 让所有响应进入统一处理，在写出时再按响应体类型判断是否映射。
     *
     * @param method 控制器返回值声明
     * @param converter 即将写出响应的消息转换器类型
     * @return 始终为 true
     */
    @Override public boolean supports(MethodParameter method, Class<? extends HttpMessageConverter<?>> converter) { return true; }
    /**
     * 对平台响应原地映射外部结果码，启用映射时同步写入标准码和映射版本响应头。
     *
     * @param body 控制器返回的响应体
     * @param method 控制器返回值声明
     * @param type 协商后的响应媒体类型
     * @param converter 即将写出响应的消息转换器类型
     * @param request 当前 HTTP 请求
     * @param response 接收结果码元数据的 HTTP 响应
     * @return 原响应体对象，非平台响应保持原样
     */
    @Override public Object beforeBodyWrite(Object body, MethodParameter method, MediaType type,
            Class<? extends HttpMessageConverter<?>> converter, ServerHttpRequest request, ServerHttpResponse response) {
        if (body instanceof ApiResponse<?> envelope) {
            ExternalCodeMapping mapping = current();
            envelope.mapExternal(mapping);
            if (mapping.enabled()) {
                response.getHeaders().set(ExternalCodeMapping.STANDARD_CODE_HEADER, envelope.status().code());
                response.getHeaders().set(ExternalCodeMapping.VERSION_HEADER, Long.toString(mapping.version()));
            }
        }
        return body;
    }
}
