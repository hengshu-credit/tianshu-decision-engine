package com.hengshucredit.rule.server.openapi;

import com.hengshucredit.rule.model.PlatformCode;

/**
 * 由平台状态派生的成功标记、结果码、标准提示及 HTTP 状态，同时保留本次业务诊断详情。
 */
public class OpenApiStatus {
    private final boolean success;
    private final String code;
    private final String message;
    private final int httpStatus;
    private final String detail;

    /**
     * 从统一平台码派生成功标志、标准提示和 HTTP 状态，另行保存业务详情。
     *
     * @param platform 非空标准平台状态
     * @param detail 本次调用的具体说明
     */
    public OpenApiStatus(PlatformCode platform, String detail) {
        java.util.Objects.requireNonNull(platform);
        this.success = platform == PlatformCode.SUCCESS;
        this.code = platform.code();
        this.message = platform.message();
        this.httpStatus = platform.httpStatus();
        this.detail = detail;
    }

    /**
     * 获取本次失败的补充说明。
     *
     * @return 业务详情，未提供时为 null
     */
    public String getDetail() { return detail; }

    /**
     * 判断请求处理的标准平台结论。
     *
     * @return 仅平台成功状态返回 true
     */
    public boolean isSuccess() {
        return success;
    }

    /**
     * 为外部码映射提供平台原始标识。
     *
     * @return 标准平台结果码
     */
    public String getCode() {
        return code;
    }

    /**
     * 取得与平台结果码对应的固定提示。
     *
     * @return 标准结果消息
     */
    public String getMessage() {
        return message;
    }

    /**
     * 确定响应实际采用的传输状态。
     *
     * @return 标准结果码对应的 HTTP 状态
     */
    public int getHttpStatus() {
        return httpStatus;
    }
}
