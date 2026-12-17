package com.hengshucredit.rule.server.service;

import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.LinkedHashMap;
import java.util.Map;

/** 调度对外规则执行任务，控制等待和可用执行容量。 */
@Component
public class OpenRuleExecutionExecutor {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hengshucredit.rule.server.security.ConsoleProjectAccess consoleProjects;

    private final ThreadPoolExecutor executor;
    private final AtomicLong submitted = new AtomicLong();
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong timedOut = new AtomicLong();

    /** 使用默认配置完成开放规则接口执行的初始化。 */
    public OpenRuleExecutionExecutor() {
        this(Math.max(4, Math.min(32, Runtime.getRuntime().availableProcessors())), 1000);
    }

    /**
     * 初始化开放规则接口执行的运行参数。
     *
     * @param workerThreads 工作进程线程
     * @param queueCapacity 队列容量
     */
    public OpenRuleExecutionExecutor(int workerThreads, int queueCapacity) {
        int threads = Math.max(1, workerThreads);
        this.executor = new ThreadPoolExecutor(threads, threads, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(Math.max(1, queueCapacity)), new OpenRuleThreadFactory(),
                new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * 在开放接口的执行容量内调度规则请求。
     *
     * @param <T> 调用方约定的返回值类型
     * @param task 需要调度执行且会返回结果的任务
     * @return 回调或转换方法产生的值
     */
    public <T> T execute(Callable<T> task) {
        int timeoutMs = RequestDeadlineContext.remainingMillis();
        if (timeoutMs == 0) throw new TimedOut();
        Long deadline = RequestDeadlineContext.capture();
        Callable<T> scopedTask = consoleProjects == null ? task : consoleProjects.wrap(task);
        Future<T> future;
        submitted.incrementAndGet();
        try {
            future = executor.submit(() -> {
                try (RequestDeadlineContext.Scope ignored = RequestDeadlineContext.install(deadline)) {
                    if (RequestDeadlineContext.remainingMillis() == 0) throw new TimedOut();
                    return scopedTask.call();
                }
            });
        } catch (RejectedExecutionException e) {
            rejected.incrementAndGet();
            throw new Busy(e);
        }
        try {
            return deadline == null
                    ? future.get() : future.get(RequestDeadlineContext.remainingMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            timedOut.incrementAndGet();
            cancelAndRemove(future);
            throw new TimedOut(e);
        } catch (InterruptedException e) {
            cancelAndRemove(future);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("开放规则执行被中断", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof TimedOut) timedOut.incrementAndGet();
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new IllegalStateException("开放规则执行失败", cause);
        }
    }

    /**
     * 取消超时任务并从执行队列移除。供 {@code execute} 使用。
     *
     * @param future 异步结果
     */
    private void cancelAndRemove(Future<?> future) {
        future.cancel(true);
        executor.remove((Runnable) future);
        executor.purge();
    }

    /**
     * 取得开放接口执行线程池的占用情况。
     *
     * @return 开放接口执行线程池的占用情况
     */
    public Map<String, Object> snapshot() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("poolSize", executor.getPoolSize());
        result.put("active", executor.getActiveCount());
        result.put("queueDepth", executor.getQueue().size());
        result.put("queueCapacity", executor.getQueue().remainingCapacity() + executor.getQueue().size());
        result.put("submitted", submitted.get());
        result.put("completed", executor.getCompletedTaskCount());
        result.put("rejected", rejected.get());
        result.put("timedOut", timedOut.get());
        return result;
    }

    /** 关闭开放规则接口执行，释放运行期间持有的资源。 */
    @PreDestroy
    public void close() {
        for (Runnable task : executor.shutdownNow()) {
            if (task instanceof Future<?> queued) queued.cancel(false);
        }
    }

    /** 标记本次等待已超过可用时间。 */
    public static class TimedOut extends RuntimeException {
        /** 构造超时异常，供开放规则接口执行使用。 */
        TimedOut() { super("项目请求总超时"); }
        /**
         * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
         *
         * @param cause 捕获的{@code Throwable}，用于保留原始失败原因
         */
        TimedOut(Throwable cause) { super("项目请求总超时", cause); }
    }

    /** 表示执行资源暂时不足。 */
    public static class Busy extends RuntimeException {
        /**
         * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
         *
         * @param cause 捕获的{@code Throwable}，用于保留原始失败原因
         */
        Busy(Throwable cause) { super("开放规则执行队列已满", cause); }
    }

    /** 为开放规则接口执行创建后台线程，集中设置线程名称和运行属性。 */
    private static class OpenRuleThreadFactory implements ThreadFactory {
        private final AtomicInteger sequence = new AtomicInteger();

        /**
         * 创建执行后台任务的工作线程。
         *
         * @param runnable 要在当前执行策略下运行的任务
         * @return 尚未启动的工作线程
         */
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "open-rule-execution-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
