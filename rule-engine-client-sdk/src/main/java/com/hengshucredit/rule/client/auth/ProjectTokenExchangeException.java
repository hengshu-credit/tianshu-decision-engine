package com.hengshucredit.rule.client.auth;

import com.hengshucredit.rule.model.PlatformCode;
import java.io.IOException;

/** 保留 Token 端点的平台错误，同时沿用既有刷新退避和宽限期行为。 */
public class ProjectTokenExchangeException extends IOException {
    private final PlatformCode platformStatus;
    private final int httpStatus;
    private final String traceId;
    private com.hengshucredit.rule.model.ExternalCodeMapping mapping = com.hengshucredit.rule.model.ExternalCodeMapping.DEFAULT;

    /**
     * 将令牌端点的失败封装为可参与刷新退避的 I/O 异常。
     *
     * @param code 端点返回的标准平台状态
     * @param httpStatus 端点响应的 HTTP 状态
     * @param traceId 上游返回的追踪号，可为空
     */
    public ProjectTokenExchangeException(PlatformCode code, int httpStatus, String traceId) {
        super(code.message());
        this.platformStatus = code;
        this.httpStatus = httpStatus;
        this.traceId = traceId;
    }
    /**
     * 供调用方分类处理令牌交换失败。
     *
     * @return 上游标准平台状态
     */
    public PlatformCode platformStatus() { return platformStatus; }
    /**
     * 供诊断令牌端点的传输结果。
     *
     * @return 令牌端点的 HTTP 状态码
     */
    public int httpStatus() { return httpStatus; }
    /**
     * 关联服务端的令牌交换记录。
     *
     * @return 上游追踪号，未提供时为 null
     */
    public String traceId() { return traceId; }
    /**
     * 将上游码表快照附在异常上，供后续错误转换使用。
     *
     * @param value 该次响应携带的外部结果码映射
     * @return 当前异常，便于继续抛出
     */
    public ProjectTokenExchangeException mapExternal(com.hengshucredit.rule.model.ExternalCodeMapping value) { mapping = value; return this; }
    /**
     * 读取令牌交换失败时对应的结果码映射。
     *
     * @return 异常携带的映射，未设置时使用默认映射
     */
    public com.hengshucredit.rule.model.ExternalCodeMapping mapping() { return mapping; }
}
