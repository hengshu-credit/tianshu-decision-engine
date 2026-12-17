package com.hengshucredit.rule.model;

import java.util.Map;

/** HTTP 与 SDK 运行入口共用的规则执行请求。业务字段原样保留在 params。 */
public class RuleExecutionRequest {
    /** 规则业务输入，键保留调用方原始字段名。 */
    private Map<String, Object> params;
    /** 写入执行日志的调用方应用名。 */
    private String clientAppName;
    /** 本次调用是否采集轨迹，null 继承入口默认值。 */
    private Boolean traceEnabled;

    /** {@return params 内的业务键值，不包含调用应用名和追踪选项} */
    public Map<String, Object> getParams() { return params; }
    /**
     * 设置本次业务输入。
     *
     * @param params 以规则字段原名为键的对象，无参时使用空 Map
     */
    public void setParams(Map<String, Object> params) { this.params = params; }
    /** {@return 调用应用名称，未指定时为 null} */
    public String getClientAppName() { return clientAppName; }
    /**
     * 为本次调用标记应用来源。
     *
     * @param clientAppName 记录到执行日志的应用名，不作为项目选择条件
     */
    public void setClientAppName(String clientAppName) { this.clientAppName = clientAppName; }
    /** {@return 请求级追踪开关，null 表示沿用执行入口的默认值} */
    public Boolean getTraceEnabled() { return traceEnabled; }
    /**
     * 设置本次追踪偏好。
     *
     * @param traceEnabled true 请求采集，false 关闭，null 继承默认值
     */
    public void setTraceEnabled(Boolean traceEnabled) { this.traceEnabled = traceEnabled; }

    /**
     * 解析 HTTP 请求外层并浅拷贝业务字段。规则编码来自路径，应用名和追踪开关留在外层。
     * <p>示例为 {@code {"params":{"age":30},"traceEnabled":false}}。无业务字段时仍需传空对象。
     *
     * @param body 反序列化后的请求体，params 的键必须为字符串。追踪开关接受布尔值或 true、false 字符串
     * @return 保留原字段名的请求，未指定的追踪开关为 null，由执行入口决定默认值
     * @throws PlatformException 缺少 params、类型不符或追踪值无效
     */
    public static RuleExecutionRequest fromBody(Map<String, Object> body) {
        if (body == null || body.get("params") == null) {
            throw new PlatformException(PlatformCode.REQUIRED_FIELD_MISSING, "params 必须提供，可使用空对象");
        }
        if (!(body.get("params") instanceof Map<?, ?> raw)) {
            throw new PlatformException(PlatformCode.PARAMETER_INVALID, "params 必须为对象");
        }
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (!(entry.getKey() instanceof String key)) throw new PlatformException(PlatformCode.PARAMETER_INVALID, "params 字段名必须为字符串");
            params.put(key, entry.getValue());
        }
        Object trace = body.get("traceEnabled");
        if (trace != null && !(trace instanceof Boolean)
                && !(trace instanceof String text && ("true".equalsIgnoreCase(text) || "false".equalsIgnoreCase(text)))) {
            throw new PlatformException(PlatformCode.PARAMETER_INVALID, "traceEnabled 必须为 true 或 false");
        }
        RuleExecutionRequest request = new RuleExecutionRequest();
        request.setParams(params);
        request.setTraceEnabled(trace == null ? null : Boolean.valueOf(trace.toString()));
        request.setClientAppName(body.get("clientAppName") == null ? null : body.get("clientAppName").toString());
        return request;
    }
}
