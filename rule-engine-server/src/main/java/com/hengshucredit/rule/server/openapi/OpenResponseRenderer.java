package com.hengshucredit.rule.server.openapi;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** 使用固定平台外层结构渲染开放接口，模板仅定制 data 和业务响应头。 */
@Component
public class OpenResponseRenderer {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hengshucredit.rule.server.system.SystemResponseMapping responseMapping;

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z0-9_.-]+)}");
    private static final Pattern HEADER_NAME = Pattern.compile("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$");
    private static final List<String> FORBIDDEN_HEADERS = Arrays.asList(
            "content-length", "transfer-encoding", "connection", "set-cookie", "host", "content-type", "x-trace-id", "retry-after", "x-rule-standard-code", "x-rule-code-mapping-version");

    /**
     * 按成功或错误模板生成 data，再统一写入平台状态、追踪号和外部码映射头。
     *
     * @param contract 已发布响应契约
     * @param status 本次标准平台状态
     * @param traceId 本次请求追踪号
     * @param values 供模板引用的业务字段
     * @return 含正文、响应头及 HTTP 状态的渲染结果
     */
    public RenderedResponse render(OpenApiContract contract, OpenApiStatus status, String traceId,
                                   Map<String, Object> values) {
        validate(contract);
        var mapping = responseMapping == null ? com.hengshucredit.rule.model.ExternalCodeMapping.DEFAULT : responseMapping.current();
        var standard = com.hengshucredit.rule.model.PlatformCode.find(status.getCode());
        Map<String, Object> context = new LinkedHashMap<>();
        if (values != null) context.putAll(values);
        context.put("status.success", status.isSuccess());
        context.put("status.code", mapping.code(standard));
        context.put("status.message", mapping.message(standard));
        context.put("status.detail", status.getDetail());
        context.put("status.httpStatus", status.getHttpStatus());
        context.put("traceId", traceId);
        Object dataTemplate = status.isSuccess() ? contract.getSuccessDataTemplate() : contract.getErrorDataTemplate();
        Object data = renderValue(dataTemplate, context);
        context.put("data", data);
        JSONObject body = new JSONObject(true);
        body.put("success", status.isSuccess());
        body.put("code", mapping.code(standard));
        body.put("message", mapping.message(standard));
        body.put("detail", status.getDetail());
        body.put("traceId", traceId);
        body.put("data", data);
        Map<String, String> headers = renderHeaders(contract.getResponseHeaders(), context);
        headers.put("Content-Type", "application/json");
        headers.put("X-Trace-Id", traceId);
        if (mapping.enabled()) {
            headers.put(com.hengshucredit.rule.model.ExternalCodeMapping.STANDARD_CODE_HEADER, standard.code());
            headers.put(com.hengshucredit.rule.model.ExternalCodeMapping.VERSION_HEADER, Long.toString(mapping.version()));
        }
        return new RenderedResponse(body, headers, status.getHttpStatus());
    }

    /**
     * 在保存或渲染前检查契约及响应头配置。
     *
     * @param contract 待检查的开放接口契约
     */
    public void validate(OpenApiContract contract) {
        if (contract == null) throw new IllegalArgumentException("开放接口配置不能为空");
        validateHeaders(contract.getResponseHeaders());
    }

    /**
     * 递归渲染对象和数组。完整占位符保留原始值类型，嵌入文本的缺失值按空串处理。
     *
     * @param template 当前模板节点
     * @param context 占位符名称到值的映射
     * @return 渲染后的对象、数组或标量
     */
    private Object renderValue(Object template, Map<String, Object> context) {
        if (template instanceof Map) {
            JSONObject result = new JSONObject(true);
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) template).entrySet()) {
                result.put(String.valueOf(entry.getKey()), renderValue(entry.getValue(), context));
            }
            return result;
        }
        if (template instanceof List) {
            JSONArray result = new JSONArray();
            for (Object item : (List<?>) template) result.add(renderValue(item, context));
            return result;
        }
        if (!(template instanceof String)) return template;
        String text = (String) template;
        Matcher exact = PLACEHOLDER.matcher(text);
        if (exact.matches()) return context.get(exact.group(1));
        Matcher matcher = PLACEHOLDER.matcher(text);
        StringBuffer result = new StringBuffer();
        while (matcher.find()) {
            Object value = context.get(matcher.group(1));
            matcher.appendReplacement(result, Matcher.quoteReplacement(value == null ? "" : String.valueOf(value)));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    /**
     * 根据模板生成自定义响应头，空值输出空串。
     *
     * @param templates 响应头模板
     * @param context 含业务结果及平台字段的上下文
     * @return 渲染完成的头字段映射
     */
    private Map<String, String> renderHeaders(Map<String, String> templates, Map<String, Object> context) {
        if (templates == null || templates.isEmpty()) return new LinkedHashMap<>();
        Map<String, String> headers = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : templates.entrySet()) {
            Object rendered = renderValue(entry.getValue(), context);
            headers.put(entry.getKey(), rendered == null ? "" : String.valueOf(rendered));
        }
        return headers;
    }

    /**
     * 拒绝非法头名、平台保留头和跨域控制头。
     *
     * @param headers 声明的响应头名称与模板
     */
    private void validateHeaders(Map<String, String> headers) {
        if (headers == null) return;
        for (String name : headers.keySet()) {
            String normalized = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
            if (!HEADER_NAME.matcher(name == null ? "" : name).matches()
                    || FORBIDDEN_HEADERS.contains(normalized)
                    || normalized.startsWith("access-control-")) {
                throw new IllegalArgumentException("不允许配置响应 Header: " + name);
            }
        }
    }

    /**
     * 契约模板渲染后的最终响应，封装 JSON 正文、只读响应头和 HTTP 状态。
     */
    public static class RenderedResponse {
        private final Object body;
        private final Map<String, String> headers;
        private final int httpStatus;

        /**
         * 封装最终响应，并对响应头提供只读视图。
         *
         * @param body 已渲染的 JSON 正文
         * @param headers 最终响应头
         * @param httpStatus 实际 HTTP 状态码
         */
        private RenderedResponse(Object body, Map<String, String> headers, int httpStatus) {
            this.body = body;
            this.headers = Collections.unmodifiableMap(headers);
            this.httpStatus = httpStatus;
        }

        /**
         * 为 HTTP 写出读取已生成的标准响应。
         *
         * @return 包含业务数据与状态的响应体
         */
        public Object getBody() {
            return body;
        }

        /**
         * 取得平台头和通过校验的自定义响应头。
         *
         * @return 最终头字段的只读视图
         */
        public Map<String, String> getHeaders() {
            return headers;
        }

        /**
         * 读取该响应对应的传输协议状态。
         *
         * @return 对外返回的 HTTP 状态码
         */
        public int getHttpStatus() {
            return httpStatus;
        }
    }
}
