package com.hengshucredit.rule.server.service;

/** 提供跨节点原子更新外数熔断状态的存储接口。 */
public interface ExternalApiCircuitBreakerDistributedStore {

    /**
     * 申请本次操作所需的资源或许可。
     *
     * @param apiConfigId 外数接口配置主键
     * @param failureRate 失败频率
     * @param minCalls 最小调用
     * @param windowSize 窗口大小
     * @param openSeconds 打开，单位为秒
     * @param halfOpenCalls 半开打开调用
     * @return 当前接口的熔断许可状态
     */
    AcquireResult acquire(Long apiConfigId, int failureRate, int minCalls,
                          int windowSize, int openSeconds, int halfOpenCalls);

    /**
     * 记录本次外数接口熔断器分布式信息。
     *
     * @param apiConfigId 外数接口配置主键
     * @param halfOpen 是否半开打开
     * @param success 本次处理是否成功
     * @param failureRate 失败频率
     * @param minCalls 最小调用
     * @param windowSize 窗口大小
     * @param openSeconds 打开，单位为秒
     * @param halfOpenCalls 半开打开调用
     */
    void record(Long apiConfigId, boolean halfOpen, boolean success, int failureRate,
                int minCalls, int windowSize, int openSeconds, int halfOpenCalls);

    /**
     * 清除试算会话对应的共享熔断状态。
     *
     * @param apiConfigId 外数接口配置主键
     */
    default void invalidateTrial(Long apiConfigId) { }

    /** 保存本次申请许可是否成功及相关状态。 */
    enum AcquireResult {
        CLOSED,
        HALF_OPEN,
        OPEN
    }
}
