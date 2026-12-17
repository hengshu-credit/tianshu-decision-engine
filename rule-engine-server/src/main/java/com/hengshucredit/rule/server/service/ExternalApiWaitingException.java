package com.hengshucredit.rule.server.service;

/** 外数按 WAIT 策略暂停当前订单，等待业务按 root trace 恢复。 */
public final class ExternalApiWaitingException extends com.hengshucredit.rule.core.engine.RuleSuspensionSignal {
    private final boolean manualReview;

    /**
     * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
     *
     * @param message 返回或记录的提示信息
     * @param cause 捕获的{@code Throwable}，用于保留原始失败原因
     */
    public ExternalApiWaitingException(String message, Throwable cause) {
        this(message, cause, false);
    }

    /**
     * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
     *
     * @param message 返回或记录的提示信息
     * @param cause 捕获的{@code Throwable}，用于保留原始失败原因
     * @param manualReview 是否手工评审
     */
    private ExternalApiWaitingException(String message, Throwable cause, boolean manualReview) {
        super(message, cause);
        this.manualReview = manualReview;
    }

    /**
     * 标记外部调用结局需要人工核实。调用入口见 {@code ExternalApiWorkflow.execute}。
     *
     * @param message 返回或记录的提示信息
     * @return 包含失败原因的 {@code ExternalApiWaitingException} 实例
     */
    static ExternalApiWaitingException manualReview(String message) {
        return new ExternalApiWaitingException(message, null, true);
    }

    /**
     * 沿异常链检查是否必须人工确认。调用入口见 {@code RuleExperimentService.execute}。
     *
     * @param failure 捕获的{@code Throwable}，用于保留原始失败原因
     * @return 沿异常链检查是否必须人工确认
     */
    public static boolean requiresReview(Throwable failure) {
        for (Throwable e = failure; e != null; e = e.getCause()) {
            if (e instanceof ExternalApiWaitingException wait && wait.manualReview) return true;
            if (e == e.getCause()) break;
        }
        return false;
    }

    /**
     * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
     *
     * @param message 返回或记录的提示信息
     */
    public ExternalApiWaitingException(String message) {
        this(message, null);
    }
}
