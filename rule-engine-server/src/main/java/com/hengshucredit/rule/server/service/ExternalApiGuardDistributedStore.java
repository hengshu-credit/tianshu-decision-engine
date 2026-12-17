package com.hengshucredit.rule.server.service;

/** 在多个运行节点间协调外数接口的速率限制和并发许可。 */
public interface ExternalApiGuardDistributedStore {

    /**
     * 尝试取得跨节点共享的调用许可。
     *
     * @param apiConfigId 外数接口配置主键
     * @param qps QPS
     * @param burstCapacity 突发容量
     * @param maxConcurrent 最大并发
     * @param leaseMillis 租约毫秒
     * @param permitId 许可主键
     * @return 是否取得许可及当前的限制状态
     */
    AcquireResult tryAcquire(Long apiConfigId, double qps, int burstCapacity,
                             int maxConcurrent, long leaseMillis, String permitId);

    /**
     * 释放本次操作占用的资源。
     *
     * @param apiConfigId 外数接口配置主键
     * @param permitId 许可主键
     */
    void release(Long apiConfigId, String permitId);

    /**
     * 释放试算占用的限流记录。
     *
     * @param apiConfigId 外数接口配置主键
     */
    default void invalidateTrial(Long apiConfigId) { }

    /** 保存本次申请许可是否成功及相关状态。 */
    enum AcquireResult {
        ACQUIRED,
        RATE_LIMITED,
        CONCURRENCY_LIMITED
    }
}
