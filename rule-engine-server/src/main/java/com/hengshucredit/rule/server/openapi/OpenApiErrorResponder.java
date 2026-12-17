package com.hengshucredit.rule.server.openapi;

import com.hengshucredit.rule.core.trace.TraceIdGenerator;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import org.springframework.stereotype.Component;

import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/** 在进入 Controller 前失败时仍按开放接口统一模板响应。 */
@Component
public class OpenApiErrorResponder {
    @Resource
    private OpenApiContractService contractService;
    @Resource
    private OpenResponseRenderer responseRenderer;

    /**
     * 优先按当前已授权契约渲染错误，无法解析时使用默认契约。限流响应附重试与限制信息。
     *
     * @param request 包含已认证上下文和规则路径的请求
     * @param response 写入状态、响应头与 JSON 正文的对象
     * @param status 本次失败对应的标准状态
     * @throws IOException 无法写入响应正文
     */
    public void write(HttpServletRequest request, HttpServletResponse response,
                      OpenApiStatus status) throws IOException {
        OpenApiContract contract = contractService.defaultContract();
        String traceId = TraceIdGenerator.generate("AP", "G", TraceIdGenerator.GLOBAL_SCOPE_CODE);
        try {
            ProjectAuthContext authContext = ProjectAuthContext.from(request);
            if (authContext == null) throw new IllegalStateException("No authenticated project context");
            OpenApiContractService.ResolvedContract resolved = contractService.resolve(
                    authContext.getAuthId(), request.getHeader("X-Auth-Code"), ruleCode(request.getRequestURI()));
            contract = resolved.getContract();
            traceId = resolved.newTraceId();
        } catch (RuntimeException ignored) {
        }
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("error.message", status.getMessage());
        OpenResponseRenderer.RenderedResponse rendered = responseRenderer.render(contract, status, traceId, values);
        response.setStatus(rendered.getHttpStatus());
        for (Map.Entry<String, String> header : rendered.getHeaders().entrySet()) {
            response.setHeader(header.getKey(), header.getValue());
        }
        if (status.getHttpStatus() == 429) {
            response.setHeader("Retry-After", "1");
            response.setHeader("X-Rule-Queue-Depth", "0");
            response.setHeader("X-Rule-Limit-Name",
                    OpenApiStatuses.QPS_CONCURRENCY_EXCEEDED.equals(status.getCode())
                            ? "project-execution-guard" : "token-request-rate");
        }
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(com.alibaba.fastjson.JSON.toJSONString(rendered.getBody()));
    }

    /**
     * 从开放接口路径提取规则调用编码。
     *
     * @param uri 请求 URI
     * @return 规则编码，前缀不匹配时为空串
     */
    private String ruleCode(String uri) {
        String[] prefixes = {"/api/rule/openapi/"};
        if (uri != null) {
            for (String prefix : prefixes) {
                if (uri.startsWith(prefix)) return uri.substring(prefix.length());
            }
        }
        return "";
    }
}
