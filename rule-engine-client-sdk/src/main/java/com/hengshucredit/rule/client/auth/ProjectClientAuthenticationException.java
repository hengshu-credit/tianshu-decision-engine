package com.hengshucredit.rule.client.auth;

/**
 * SDK 对外报告的项目认证失败，保留平台错误分类，便于调用方区分权限问题与规则缺失。
 */
public class ProjectClientAuthenticationException extends com.hengshucredit.rule.model.PlatformException {

    /**
     * 使用明确的平台状态报告项目认证失败。
     *
     * @param code 认证失败对应的平台状态
     * @param detail 可展示的失败原因
     */
    public ProjectClientAuthenticationException(com.hengshucredit.rule.model.PlatformCode code, String detail) {
        super(code, detail);
    }

    /**
     * 转换认证异常时保留原始原因和平台分类。
     *
     * @param code 认证失败对应的平台状态
     * @param detail 可展示的失败原因
     * @param cause 底层认证或令牌交换异常
     */
    public ProjectClientAuthenticationException(com.hengshucredit.rule.model.PlatformCode code, String detail, Throwable cause) {
        super(code, detail, cause);
    }

    /**
     * 缺少更具体的分类时按 TOKEN_INVALID 报告认证失败。
     *
     * @param message 失败原因
     */
    public ProjectClientAuthenticationException(String message) {
        super(com.hengshucredit.rule.model.PlatformCode.TOKEN_INVALID, message);
    }

    /**
     * 按 TOKEN_INVALID 包装认证异常并保留原始异常链。
     *
     * @param message 失败原因
     * @param cause 底层异常
     */
    public ProjectClientAuthenticationException(String message, Throwable cause) {
        super(com.hengshucredit.rule.model.PlatformCode.TOKEN_INVALID, message, cause);
    }
}
