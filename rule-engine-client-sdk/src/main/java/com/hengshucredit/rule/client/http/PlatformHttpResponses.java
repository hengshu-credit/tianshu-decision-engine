package com.hengshucredit.rule.client.http;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.ExternalCodeMapping;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleExperimentExecuteResult;
import okhttp3.Response;
import java.io.IOException;

/** Java SDK 的服务端响应解析器，保留平台码、固定描述、trace 和重试信息。 */
public final class PlatformHttpResponses {
    /**
     * 限制实例化，平台响应解析通过静态方法调用。
     */
    private PlatformHttpResponses() { }

    /**
     * 消费一次 HTTP 响应体，核对标准码、状态和成功标志。外部映射经响应头验证后还原为标准码并另存外部信息。
     *
     * @param response 尚未读取正文的上游响应
     * @return 已核验的平台响应对象
     * @throws IOException 响应体读取失败
     * @throws RuleHttpException 响应格式或结果码协议不一致
     */
    public static JSONObject read(Response response) throws IOException {
        if (response.body() == null) throw invalid(response.code());
        JSONObject body;
        try { body = JSON.parseObject(response.body().string(), com.alibaba.fastjson.parser.Feature.DisableSpecialKeyDetect); }
        catch (RuntimeException e) { throw invalid(response.code()); }
        if (body == null || !(body.get("code") instanceof String code)) {
            throw invalid(response.code());
        }
        body.remove("_externalCode"); body.remove("_externalMessage"); body.remove("_mappingVersion");
        String standard = response.header(ExternalCodeMapping.STANDARD_CODE_HEADER);
        PlatformCode status = PlatformCode.find(standard == null ? code : standard);
        if (status == null) throw invalid(response.code());
        if (response.code() != status.httpStatus()
                || !Boolean.valueOf(status == PlatformCode.SUCCESS).equals(body.get("success"))
                || !(body.get("message") instanceof String message)) throw invalid(response.code());
        if (standard == null) {
            if (!status.message().equals(message)) throw invalid(response.code());
        } else {
            try {
                String version = response.header(ExternalCodeMapping.VERSION_HEADER);
                if (version == null || !version.matches("[0-9]{1,18}") || code.isEmpty() || message.isBlank()) throw new IllegalArgumentException();
                new ExternalCodeMapping.Entry(code, message);
                body.put("_externalCode", code); body.put("_externalMessage", message); body.put("_mappingVersion", Long.parseLong(version));
                // 内部同步、鉴权和重试仍读取标准码，公开结果在下面单独应用展示映射。
                body.put("code", status.code()); body.put("message", status.message());
            } catch (IllegalArgumentException error) { throw invalid(response.code()); }
        }
        return body;
    }

    /**
     * 在读取只允许成功的数据前同时检查 HTTP 与平台状态。
     *
     * @param response 上游 HTTP 响应
     * @param body 已还原标准码的响应体
     * @throws RuleHttpException 请求失败或两层状态矛盾
     */
    public static void requireSuccess(Response response, JSONObject body) {
        if (!response.isSuccessful() && PlatformCode.SUCCESS.code().equals(body.getString("code"))) throw invalid(response.code());
        if (!response.isSuccessful() || !PlatformCode.SUCCESS.code().equals(body.getString("code"))) {
            throw error(response, body);
        }
    }

    /**
     * 解码规则结果，补齐错误详情、追踪号及重试建议后应用外部码映射。
     *
     * @param response 提供传输状态和响应头的响应
     * @param body 已核验的平台响应体
     * @return 保留业务失败状态的规则结果
     */
    public static RuleResult ruleResult(Response response, JSONObject body) {
        JSONObject data = executionData(response, body);
        String code = body.getString("code");
        RuleResult result;
        try { result = data.toJavaObject(RuleResult.class); }
        catch (RuntimeException e) { throw invalid(response.code()); }
        if (!result.isSuccess()) result.setPlatformCode(code);
        if (!result.isSuccess()) result.setErrorMessage(body.getString("detail"));
        if (result.getTraceId() == null) result.setTraceId(trace(response, body));
        if (result.getRetryAfterMs() == null) result.setRetryAfterMs(retryAfter(response));
        return result.mapExternal(mapping(body));
    }

    /**
     * 解码实验结果，保留失败原因并从平台响应补齐实验追踪号。
     *
     * @param response 提供传输状态和响应头的响应
     * @param body 已核验的平台响应体
     * @return 应用外部码映射后的实验结果
     */
    public static RuleExperimentExecuteResult experimentResult(Response response, JSONObject body) {
        JSONObject data = executionData(response, body);
        RuleExperimentExecuteResult result;
        try { result = data.toJavaObject(RuleExperimentExecuteResult.class); }
        catch (RuntimeException e) { throw invalid(response.code()); }
        if (!result.isSuccess()) result.setPlatformCode(body.getString("code"));
        if (!result.isSuccess()) result.setErrorMessage(body.getString("detail"));
        if (result.getExperimentTraceId() == null) result.setExperimentTraceId(trace(response, body));
        return result.mapExternal(mapping(body));
    }

    /**
     * 检查执行数据中的成功标志是否与平台状态相符，允许结构完整的业务失败结果。
     *
     * @param response 上游 HTTP 响应
     * @param body 已核验的平台响应体
     * @return 可反序列化的 data 对象
     * @throws RuleHttpException 数据缺失或状态矛盾
     */
    private static JSONObject executionData(Response response, JSONObject body) {
        if (!(body.get("data") instanceof JSONObject data) || !(data.get("success") instanceof Boolean)) {
            requireSuccess(response, body);
            throw invalid(response.code());
        }
        if (data.getBooleanValue("success") != PlatformCode.SUCCESS.code().equals(body.getString("code"))) throw invalid(response.code());
        if (data.getBooleanValue("success") && !response.isSuccessful()) throw invalid(response.code());
        return data;
    }

    /**
     * 将平台失败转换为 SDK 异常，优先保留上游执行状态、追踪号及轮询指示。
     *
     * @param response 上游 HTTP 响应
     * @param body 已还原标准码的响应体
     * @return 带有本次响应元数据的异常
     */
    public static RuleHttpException error(Response response, JSONObject body) {
        String code = body.getString("code");
        JSONObject data = body.get("data") instanceof JSONObject object ? object : null;
        String status = data == null ? null : data.getString("executionStatus");
        if (status == null) {
            status = switch (PlatformCode.find(code)) {
                case IDEMPOTENCY_CONFLICT -> "CONFLICT";
                case EXECUTION_IN_PROGRESS -> "IN_PROGRESS";
                case WAITING_EXTERNAL -> "WAITING_EXTERNAL";
                case EXECUTION_UNKNOWN, REQUEST_TIMEOUT -> "UNKNOWN";
                case CAPACITY_EXCEEDED, REQUEST_TOO_FREQUENT -> "THROTTLED";
                default -> "REJECTED";
            };
        }
        String trace = trace(response, body);
        if (trace == null && data != null) trace = data.getString("traceId");
        RuleHttpException error = new RuleHttpException(body.getString("detail"), response.code(), code, status, trace, retryAfter(response));
        if (data != null) error.setPollingDisposition(data.getString("pollingDisposition"));
        error.mapExternal(mapping(body)); return error;
    }

    /**
     * 从已验证的响应重建该标准码对应的外部映射。
     *
     * @param body 包含内部映射元数据的响应体
     * @return 单条映射或默认映射
     */
    public static ExternalCodeMapping mapping(JSONObject body) {
        if (!(body.get("_externalCode") instanceof String code)) return ExternalCodeMapping.DEFAULT;
        return new ExternalCodeMapping(body.getLongValue("_mappingVersion"), true, java.util.Map.of(body.getString("code"),
                new ExternalCodeMapping.Entry(code, body.getString("_externalMessage"))));
    }

    /**
     * 解析状态查询并单独恢复内嵌执行结果的外部码，避免混用查询状态和执行状态。
     *
     * @param response 状态查询的 HTTP 响应
     * @param body 已核验的平台响应体
     * @return 含可选执行结果的状态对象
     */
    public static com.hengshucredit.rule.model.dto.RuleExecutionStatus executionStatus(Response response, JSONObject body) {
        requireSuccess(response, body);
        if (!(body.get("data") instanceof JSONObject data)) throw invalid(response.code());
        var status = data.toJavaObject(com.hengshucredit.rule.model.dto.RuleExecutionStatus.class);
        if (status.getResult() != null && body.containsKey("_externalCode") && data.get("result") instanceof JSONObject raw) {
            var result = status.getResult();
            if (!(raw.get("code") instanceof String code) || !(raw.get("message") instanceof String message)) throw invalid(response.code());
            result.mapExternal(new ExternalCodeMapping(body.getLongValue("_mappingVersion"), true, java.util.Map.of(result.platformStatus().code(), new ExternalCodeMapping.Entry(code, message))));
        }
        return status;
    }

    /**
     * 优先从响应体提取追踪号，缺失时查 X-Trace-Id 头。
     *
     * @param response 上游 HTTP 响应
     * @param body 平台响应体
     * @return 追踪号，未提供时为 null
     */
    private static String trace(Response response, JSONObject body) {
        String trace = body.getString("traceId");
        return trace == null || trace.isBlank() ? response.header("X-Trace-Id") : trace;
    }

    /**
     * 将 Retry-After 秒数换算为非负毫秒数。
     *
     * @param response 上游 HTTP 响应
     * @return 建议等待时间，头缺失、格式错误或溢出时为 null
     */
    private static Long retryAfter(Response response) {
        try {
            if (response.header("Retry-After") != null) return Math.multiplyExact(Math.max(0, Long.parseLong(response.header("Retry-After"))), 1000);
        } catch (ArithmeticException | NumberFormatException ignored) { }
        return null;
    }

    /**
     * 将格式或状态冲突统一标为上游响应无效。
     *
     * @param httpStatus 收到的 HTTP 状态码
     * @return 保留传输状态的协议异常
     */
    public static RuleHttpException invalid(int httpStatus) {
        return new RuleHttpException(null, httpStatus, PlatformCode.UPSTREAM_RESPONSE_INVALID.code());
    }
}
