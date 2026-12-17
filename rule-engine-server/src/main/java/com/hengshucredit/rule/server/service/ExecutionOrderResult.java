package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.server.artifact.Sha256Digests;

/** 已持久接单的投递/轮询结局。可由人工恢复的订单，也有明确的本次处理结果。 */
public final class ExecutionOrderResult {
    /** 仅提供静态操作，禁止外部实例化。 */
    private ExecutionOrderResult() {}
    /**
     * 把内部订单状态归并为 SUCCEEDED、PENDING、FAILED 或 REVIEW，未知状态需要人工核实。调用入口见 {@code failure}。
     *
     * @param status 接单后保存的执行状态
     * @return 与本次接单状态对应的处理结论
     */
    public static String disposition(String status) {
        if (status == null) return "REVIEW";
        return switch (status) {
            case "SUCCEEDED" -> "SUCCEEDED";
            case "QUEUED", "RUNNING", "WAITING_EXTERNAL" -> "PENDING";
            case "FAILED_FINAL", "FAILED_RETRYABLE" -> "FAILED";
            default -> "REVIEW";
        };
    }

    /**
     * 当等待外部确认的订单已无租约时标记为 REVIEW，其余情况按订单状态归类。调用入口见 {@code failure}。
     *
     * @param status 接单后保存的执行状态
     * @param leaseUntil 当前执行租约的结束时间，等待外部结果时用来判断是否需要人工核实
     * @return 与本次接单状态对应的处理结论
     */
    public static String disposition(String status, java.time.LocalDateTime leaseUntil) {
        if ("WAITING_EXTERNAL".equals(status) && leaseUntil == null) return "REVIEW";
        return disposition(status);
    }

    /**
     * 将状态和失败原因转换为携带原追踪号的响应。
     *
     * @param <T> 调用方约定的返回值类型
     * @param state 当前处理状态
     * @param traceId 执行追踪号
     * @param attempt 尝试
     * @param error 导致本次处理失败的异常
     * @return 封装业务结果和状态的接口响应
     */
    public static <T> ApiResponse<T> failure(String state, String traceId, int attempt, String error) {
        PlatformCode code = "FAILED".equals(disposition(state)) ? PlatformCode.RESULT_ERROR : PlatformCode.EXECUTION_UNKNOWN;
        var response = ApiResponse.<T>fail(code, error == null || error.isBlank()
                ? "订单状态 " + state + "，尝试次数 " + attempt : error);
        response.setTraceId(traceId);
        return response;
    }

    /**
     * 在订单快照缺失或不一致时返回待核实异常。
     *
     * @return 包含失败原因的 {@code PlatformException} 实例
     */
    static PlatformException invalidSnapshot() {
        return new PlatformException(PlatformCode.EXECUTION_UNKNOWN, "订单结果快照缺失、损坏或与接单记录不一致，请按追踪号核实");
    }

    // LONGTEXT 保存原始 JSON。校验原始字节，避免对金额、显式 null、嵌套对象重新序列化。
    private static final String HASH = "{\"snapshotSha256\":\"";
    /**
     * 为待保存的订单结果附加完整性保护。调用入口见 {@code RuleExperimentExecutionStateService.writeResult}。
     *
     * @param json JSON原文
     * @return 附带内容校验值的结果文本
     */
    static String protect(String json) {
        return HASH + Sha256Digests.text(json) + "\"," + json.substring(1);
    }

    /**
     * 读取并验证已持久化的结果。调用入口见 {@code RuleExperimentExecutionStateService.readResult}。
     *
     * @param stored 已保存的值
     * @return 通过完整性检查的原始结果内容
     */
    static String verified(String stored) {
        if (stored == null || stored.isBlank() || "null".equals(stored)) throw invalidSnapshot();
        if (!stored.startsWith(HASH)) {
            // V3 必须有校验值。旧快照仍由调用方核验成功标志和归属。
            if (stored.contains("\"snapshotVersion\"")) {
                try {
                    var old = com.alibaba.fastjson.JSON.parseObject(stored,com.alibaba.fastjson.parser.Feature.DisableSpecialKeyDetect);
                    if (old == null || old.getIntValue("snapshotVersion") >= 3) throw invalidSnapshot();
                } catch (com.alibaba.fastjson.JSONException | NumberFormatException malformed) { throw invalidSnapshot(); }
            }
            return stored;
        }
        int end = HASH.length() + 64;
        if (!stored.startsWith("\",", end)) throw invalidSnapshot();
        String payload = "{" + stored.substring(end + 2);
        if (!Sha256Digests.text(payload).equals(stored.substring(HASH.length(), end))) throw invalidSnapshot();
        return payload;
    }

    /**
     * 校验成功结果是否与接单身份相符。调用入口见 {@code RuleExecutionStateService.publicResult}。
     *
     * @param data 业务数据，读取 {@code success}、{@code result}、{@code snapshotVersion}等字段
     * @param trace 当前追踪信息
     * @param traceField 追踪字段
     */
    static void verifySuccess(JSONObject data, String trace, String traceField) {
        if (data == null || data.containsKey("success") && !Boolean.TRUE.equals(data.get("success"))
                || !data.containsKey("success") && !data.containsKey("result")
                || data.getIntValue("snapshotVersion") >= 3 && !data.containsKey("result")
                || data.getString("platformCode") != null && !PlatformCode.SUCCESS.code().equals(data.getString("platformCode"))
                || data.getString("executionStatus") != null && java.util.Set.of("FAILED_RETRYABLE","FAILED_FINAL",
                        "UNKNOWN","OUTCOME_UNKNOWN","WAITING_EXTERNAL","THROTTLED","TIMEOUT","ERROR").contains(data.getString("executionStatus"))
                || data.getString(traceField) != null && !java.util.Objects.equals(trace, data.getString(traceField)))
            throw invalidSnapshot();
    }
}
