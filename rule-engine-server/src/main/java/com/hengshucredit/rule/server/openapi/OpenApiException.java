package com.hengshucredit.rule.server.openapi;

/**
 * 携带标准开放接口状态的业务异常，便于鉴权、参数映射和响应入口使用同一套错误语义。
 */
public class OpenApiException extends RuntimeException {
    private final OpenApiStatus status;

    /**
     * 将平台状态保存在开放接口异常中，供上层统一渲染。
     *
     * @param status 本次接口失败对应的业务状态
     */
    public OpenApiException(OpenApiStatus status) {
        super(status == null ? null : status.getMessage());
        this.status = status;
    }

    /**
     * 从异常中还原标准响应信息。
     *
     * @return 构造异常时传入的业务状态
     */
    public OpenApiStatus getStatus() {
        return status;
    }
}
