package com.hengshucredit.rule.server.service;

import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

/** 当前同步请求的单调时钟截止时间。 */
public final class RequestDeadlineContext {
    private static final ThreadLocal<Long> DEADLINE = new ThreadLocal<>();
    private static volatile LongSupplier nanoTime = System::nanoTime;

    /** 仅提供静态操作，禁止外部实例化。 */
    private RequestDeadlineContext() {
    }

    /**
     * 为当前请求设置等待时限。
     *
     * @param timeoutMs 超时时间，单位为毫秒
     */
    public static void start(int timeoutMs) {
        startAt(nanoTime.getAsLong(), timeoutMs);
    }

    /**
     * 读取计算相对超时的单调时钟。
     *
     * @return 用于比较相对耗时的纳秒读数
     */
    public static long currentNanoTime() {
        return nanoTime.getAsLong();
    }

    /**
     * 从指定的起始时间建立请求时限。调用入口见 {@code start}。
     *
     * @param startedAtNanos 已启动的时间纳秒
     * @param timeoutMs 超时时间，单位为毫秒
     */
    public static void startAt(long startedAtNanos, int timeoutMs) {
        if (timeoutMs > 0) DEADLINE.set(startedAtNanos + timeoutMs * 1_000_000L);
        else DEADLINE.remove();
    }

    /**
     * 取现有截止时间与本次限制中更短的一项。调用入口见 {@code ExternalApiTrialService.execute}。
     *
     * @param timeoutMs 超时时间，单位为毫秒
     * @return 作用范围
     */
    public static Scope limit(int timeoutMs) {
        Long previous = DEADLINE.get();
        if (timeoutMs > 0) {
            long limited = nanoTime.getAsLong() + timeoutMs * 1_000_000L;
            if (previous == null || limited < previous) DEADLINE.set(limited);
        }
        return new Scope(previous);
    }

    /**
     * 捕获当前请求的截止时间。
     *
     * @return 采集
     */
    static Long capture() { return DEADLINE.get(); }

    /**
     * 在工作线程安装调用方剩余的等待时限。调用入口见 {@code SourceResolutionExecutor.run}。
     *
     * @param deadline 截止时间
     * @return 作用范围
     */
    static Scope install(Long deadline) {
        Long previous = DEADLINE.get();
        if (deadline == null) DEADLINE.remove();
        else DEADLINE.set(deadline);
        return new Scope(previous);
    }

    /**
     * 计算距离请求截止还可等待的毫秒数。调用入口见 {@code check}。
     *
     * @return 距离请求截止还可等待的毫秒数
     */
    public static int remainingMillis() {
        Long deadline = DEADLINE.get();
        if (deadline == null) return Integer.MAX_VALUE;
        long remaining = deadline - nanoTime.getAsLong();
        if (remaining <= 0) return 0;
        return (int) Math.min(Integer.MAX_VALUE, (remaining + 999_999L) / 1_000_000L);
    }

    /**
     * 检查本次请求是否已经超时。
     *
     * @throws TimeoutException 本次请求已超过等待时限
     */
    public static void check() throws TimeoutException {
        if (remainingMillis() == 0) throw new DeadlineTimeoutException();
    }

    /**
     * 判断当前请求是否已用尽可等待时间。调用入口见 {@code ExternalApiWorkflow.execute}。
     *
     * @param failure 捕获的{@code Throwable}，用于保留原始失败原因
     * @return 当前请求是否已用尽可等待时间
     */
    static boolean isDeadlineExceeded(Throwable failure) {
        if (remainingMillis() != 0) return false;
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof DeadlineTimeoutException) return true;
            if (current == current.getCause()) break;
        }
        return false;
    }

    /** 移除当前线程的请求时限。 */
    public static void clear() {
        DEADLINE.remove();
    }

    /**
     * 设置纳秒时间来源。
     *
     * @param source 长整数供应商
     */
    static void setNanoTimeSource(LongSupplier source) {
        nanoTime = source;
    }

    /** 恢复默认的单调时钟来源。 */
    static void resetNanoTimeSource() {
        nanoTime = System::nanoTime;
    }

    /** 本地请求预算耗尽；与供应商套接字超时区分。 */
    public static final class DeadlineTimeoutException extends TimeoutException {
        /** 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。 */
        DeadlineTimeoutException() { super("项目请求总超时"); }
    }

    /** 保存进入当前操作前的上下文，结束时用于恢复。 */
    public static final class Scope implements AutoCloseable {
        private Long previous;
        private boolean closed;

        /**
         * 构造作用域，供请求截止时间使用。
         *
         * @param previous 上一次
         */
        private Scope(Long previous) {
            this.previous = previous;
        }

        /** 结束请求截止时间的作用范围的使用，释放本次调用占用的资源。 */
        @Override
        public void close() {
            if (closed) return;
            closed = true;
            if (previous == null) DEADLINE.remove();
            else DEADLINE.set(previous);
            previous = null;
        }
    }
}
