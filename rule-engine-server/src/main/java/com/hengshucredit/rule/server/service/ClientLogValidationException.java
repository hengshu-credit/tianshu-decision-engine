package com.hengshucredit.rule.server.service;

/** 不可重试的客户端日志输入错误；HTTP 返回业务错误，Kafka 转入死信。 */
public class ClientLogValidationException extends IllegalArgumentException {
    private final int statusCode;

    /**
     * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
     *
     * @param statusCode 状态码
     * @param message 返回或记录的提示信息
     */
    public ClientLogValidationException(int statusCode, String message) {
        super(message);
        this.statusCode = statusCode;
    }

    /**
     * 读取状态码。
     *
     * @return 状态码
     */
    public int getStatusCode() { return statusCode; }
}
