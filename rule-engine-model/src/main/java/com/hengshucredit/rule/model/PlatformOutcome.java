package com.hengshucredit.rule.model;

/** 只有明确的执行结果实现此契约，不推断业务数据中 success/code 字段的含义。 */
public interface PlatformOutcome {
    /**
     * 向统一响应声明领域执行状态，供框架选择平台码和 HTTP 状态。
     *
     * @return 未做对外映射的非空平台状态
     */
    PlatformCode platformStatus();
    /**
     * 向响应外层提供本次执行的具体原因。
     *
     * @return 请求级说明，无需补充时返回 null
     */
    String platformDetail();
    /**
     * 提供外层响应与执行日志的关联标识。
     *
     * @return 本次追踪号，未采集或未实现时为 null
     */
    default String platformTraceId() { return null; }
}
