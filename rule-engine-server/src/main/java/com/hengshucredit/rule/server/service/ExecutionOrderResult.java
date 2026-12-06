package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.server.artifact.Sha256Digests;

/** 已持久接单的投递/轮询结局。可由人工恢复的订单，也有明确的本次处理结果。 */
public final class ExecutionOrderResult {
    private ExecutionOrderResult() {}
    public static String disposition(String status) {
        if (status == null) return "REVIEW";
        return switch (status) {
            case "SUCCEEDED" -> "SUCCEEDED";
            case "QUEUED", "RUNNING", "WAITING_EXTERNAL" -> "PENDING";
            case "FAILED_FINAL", "FAILED_RETRYABLE" -> "FAILED";
            default -> "REVIEW";
        };
    }

    public static String disposition(String status, java.time.LocalDateTime leaseUntil) {
        if ("WAITING_EXTERNAL".equals(status) && leaseUntil == null) return "REVIEW";
        return disposition(status);
    }

    public static <T> ApiResponse<T> failure(String state, String traceId, int attempt, String error) {
        PlatformCode code = "FAILED".equals(disposition(state)) ? PlatformCode.RESULT_ERROR : PlatformCode.EXECUTION_UNKNOWN;
        var response = ApiResponse.<T>fail(code, error == null || error.isBlank()
                ? "订单状态 " + state + "，尝试次数 " + attempt : error);
        response.setTraceId(traceId);
        return response;
    }

    static PlatformException invalidSnapshot() {
        return new PlatformException(PlatformCode.EXECUTION_UNKNOWN, "订单结果快照缺失、损坏或与接单记录不一致，请按追踪号核实");
    }

    // LONGTEXT 保存原始 JSON。校验原始字节，避免对金额、显式 null、嵌套对象重新序列化。
    private static final String HASH = "{\"snapshotSha256\":\"";
    static String protect(String json) {
        return HASH + Sha256Digests.text(json) + "\"," + json.substring(1);
    }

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
