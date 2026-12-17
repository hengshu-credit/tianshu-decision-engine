package com.hengshucredit.rule.server.openapi;

import com.hengshucredit.rule.model.PlatformCode;

/** 开放接口兼容工厂，结果码、描述和 HTTP 状态均引用全局字典。 */
public final class OpenApiStatuses {
    public static final String SUCCESS = PlatformCode.SUCCESS.code();
    public static final String PARAMETER_VALIDATION_ERROR = PlatformCode.PARAMETER_INVALID.code();
    public static final String REQUIRED_FIELD_MISSING = PlatformCode.REQUIRED_FIELD_MISSING.code();
    public static final String RESULT_ERROR = PlatformCode.RESULT_ERROR.code();
    public static final String TOKEN_EXPIRED = PlatformCode.TOKEN_INVALID.code();
    public static final String ACCOUNT_PASSWORD_ERROR = PlatformCode.CREDENTIAL_INVALID.code();
    public static final String IP_RESTRICTED = PlatformCode.IP_RESTRICTED.code();
    public static final String DOMAIN_RESTRICTED = PlatformCode.DOMAIN_RESTRICTED.code();
    public static final String ACCOUNT_DISABLED = PlatformCode.ACCOUNT_DISABLED.code();
    public static final String QPS_CONCURRENCY_EXCEEDED = PlatformCode.CAPACITY_EXCEEDED.code();
    public static final String REQUEST_TOO_FREQUENT = PlatformCode.REQUEST_TOO_FREQUENT.code();
    public static final String REQUEST_TIMEOUT = PlatformCode.REQUEST_TIMEOUT.code();
    public static final String WAITING_EXTERNAL = PlatformCode.WAITING_EXTERNAL.code();
    public static final String PRODUCT_UNAUTHORIZED = PlatformCode.PRODUCT_UNAUTHORIZED.code();
    public static final String DAILY_QUOTA_EXCEEDED = PlatformCode.DAILY_QUOTA_EXCEEDED.code();
    public static final String MONTHLY_QUOTA_EXCEEDED = PlatformCode.MONTHLY_QUOTA_EXCEEDED.code();
    public static final String REQUEST_PRODUCT_UNAUTHORIZED = PlatformCode.REQUEST_PRODUCT_UNAUTHORIZED.code();
    public static final String SYSTEM_ERROR = PlatformCode.SYSTEM_ERROR.code();

    /**
     * 限制实例化，各失败场景使用统一平台状态工厂。
     */
    private OpenApiStatuses() { }

    /**
     * 标记请求处理成功。
     *
     * @return 平台成功状态
     */
    public static OpenApiStatus success() {
        return new OpenApiStatus(PlatformCode.SUCCESS, null);
    }

    /**
     * 报告请求参数无法通过业务校验。
     *
     * @param detail 校验失败原因
     * @return 参数无效状态
     */
    public static OpenApiStatus parameterValidation(String detail) {
        return new OpenApiStatus(PlatformCode.PARAMETER_INVALID, detail);
    }

    /**
     * 标记默认值处理后仍缺少必要入参。
     *
     * @param detail 缺少的字段或请求头说明
     * @return 必填项缺失状态
     */
    public static OpenApiStatus requiredField(String detail) {
        return new OpenApiStatus(PlatformCode.REQUIRED_FIELD_MISSING, detail);
    }

    /**
     * 报告执行结果中的业务错误。
     *
     * @param detail 结果异常说明
     * @return 结果处理失败状态
     */
    public static OpenApiStatus resultError(String detail) {
        return new OpenApiStatus(PlatformCode.RESULT_ERROR, detail);
    }

    /**
     * 标记令牌过期或失效。
     *
     * @return 令牌无效状态
     */
    public static OpenApiStatus tokenExpired() {
        return new OpenApiStatus(PlatformCode.TOKEN_INVALID, null);
    }

    /**
     * 报告用户名或口令验证失败。
     *
     * @return 认证凭据无效状态
     */
    public static OpenApiStatus accountPasswordError() {
        return new OpenApiStatus(PlatformCode.CREDENTIAL_INVALID, null);
    }

    /**
     * 表示调用方地址不符合访问限制。
     *
     * @return 客户端 IP 受限状态
     */
    public static OpenApiStatus ipRestricted() {
        return new OpenApiStatus(PlatformCode.IP_RESTRICTED, null);
    }

    /**
     * 表示请求来源域名未获授权。
     *
     * @return 域名受限状态
     */
    public static OpenApiStatus domainRestricted() {
        return new OpenApiStatus(PlatformCode.DOMAIN_RESTRICTED, null);
    }

    /**
     * 表示鉴权关联的账户或项目不可用。
     *
     * @return 账户停用状态
     */
    public static OpenApiStatus accountDisabled() {
        return new OpenApiStatus(PlatformCode.ACCOUNT_DISABLED, null);
    }

    /**
     * 标记项目执行容量或并发限制拒绝。
     *
     * @return 容量超限状态
     */
    public static OpenApiStatus qpsConcurrencyExceeded() {
        return new OpenApiStatus(PlatformCode.CAPACITY_EXCEEDED, null);
    }

    /**
     * 标记短时间内请求频率超出限制。
     *
     * @return 请求过于频繁状态
     */
    public static OpenApiStatus requestTooFrequent() {
        return new OpenApiStatus(PlatformCode.REQUEST_TOO_FREQUENT, null);
    }

    /**
     * 表示请求未能在等待期限内完成。
     *
     * @return 请求超时状态
     */
    public static OpenApiStatus requestTimeout() {
        return new OpenApiStatus(PlatformCode.REQUEST_TIMEOUT, null);
    }

    /**
     * 表示当前执行尚需等待外部处理完成。
     *
     * @return 等待外部结果状态
     */
    public static OpenApiStatus waitingExternal() {
        return new OpenApiStatus(PlatformCode.WAITING_EXTERNAL, null);
    }

    /**
     * 表示当前鉴权身份未获得产品访问许可。
     *
     * @return 产品未授权状态
     */
    public static OpenApiStatus productUnauthorized() {
        return new OpenApiStatus(PlatformCode.PRODUCT_UNAUTHORIZED, null);
    }

    /**
     * 表示当日可用调用次数已耗尽。
     *
     * @return 日配额超限状态
     */
    public static OpenApiStatus dailyQuotaExceeded() {
        return new OpenApiStatus(PlatformCode.DAILY_QUOTA_EXCEEDED, null);
    }

    /**
     * 表示当月可用调用次数已耗尽。
     *
     * @return 月配额超限状态
     */
    public static OpenApiStatus monthlyQuotaExceeded() {
        return new OpenApiStatus(PlatformCode.MONTHLY_QUOTA_EXCEEDED, null);
    }

    /**
     * 表示当前凭据无权调用指定规则或其发布契约未启用。
     *
     * @return 所请求产品未授权状态
     */
    public static OpenApiStatus requestProductUnauthorized() {
        return new OpenApiStatus(PlatformCode.REQUEST_PRODUCT_UNAUTHORIZED, null);
    }

    /**
     * 在发布契约不可解析等内部故障时使用。
     *
     * @return 统一系统错误状态
     */
    public static OpenApiStatus systemError() {
        return new OpenApiStatus(PlatformCode.SYSTEM_ERROR, null);
    }
}
