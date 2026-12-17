package com.hengshucredit.rule.client.http;

import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;

/** 调用失败与规则执行失败分开处理；不向异常消息复制上游响应体或凭据。 */
public class RuleHttpException extends PlatformException {
    private final int httpStatus;
    private final String executionStatus;
    private final String traceId;
    private final Long retryAfterMs;
    private String pollingDisposition;

    /**
     * 包装没有执行详情的上游请求失败。
     *
     * @param message 上游错误详情
     * @param httpStatus HTTP 状态，零表示未取得响应
     * @param platformCode 标准平台结果码
     */
    public RuleHttpException(String message, int httpStatus, String platformCode) {
        this(message, httpStatus, platformCode, null, null, null);
    }

    /**
     * 记录请求失败时的执行信息，平台码无法识别时按是否收到响应区分未知执行与协议错误。
     *
     * @param message 上游错误详情
     * @param httpStatus HTTP 状态，零表示未取得响应
     * @param platformCode 标准平台结果码
     * @param executionStatus 上游执行阶段
     * @param traceId 用于后续查询的追踪号
     * @param retryAfterMs 建议等待的毫秒数
     */
    public RuleHttpException(String message, int httpStatus, String platformCode,
                             String executionStatus, String traceId, Long retryAfterMs) {
        super(PlatformCode.find(platformCode) == null
                ? httpStatus == 0 ? PlatformCode.EXECUTION_UNKNOWN : PlatformCode.UPSTREAM_RESPONSE_INVALID
                : PlatformCode.find(platformCode), message);
        this.httpStatus = httpStatus;
        this.executionStatus = executionStatus == null && httpStatus == 0 ? "UNKNOWN" : executionStatus;
        this.traceId = traceId;
        this.retryAfterMs = retryAfterMs;
    }

    /**
     * 供调用方判断限流、服务异常或无响应。
     *
     * @return 原 HTTP 状态，未取得响应时为零
     */
    public int getHttpStatus() { return httpStatus; }
    /**
     * 为错误分支提供未映射的状态标识。
     *
     * @return 标准平台结果码
     */
    public String getPlatformCode() { return platformStatus().code(); }
    /**
     * 供调用方区分拒绝、处理中和执行未知等状态。
     *
     * @return 已知执行状态，可能为 null
     */
    public String getExecutionStatus() { return executionStatus; }
    /**
     * 为错误排查或后续查询定位执行记录。
     *
     * @return 上游追踪号，可能为 null
     */
    public String getTraceId() { return traceId; }
    /**
     * 为退避调度提供上游重试提示。
     *
     * @return 建议等待的毫秒数，未提供时为 null
     */
    public Long getRetryAfterMs() { return retryAfterMs; }
    /**
     * 供订单投递器决定后续动作。
     *
     * @return 上游轮询指示，未提供时为 null
     */
    public String getPollingDisposition() { return pollingDisposition; }
    /**
     * 在解析订单错误响应时记录轮询指示。
     *
     * @param value 上游返回的 pollingDisposition
     */
    void setPollingDisposition(String value) { pollingDisposition = value; }
}
