package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.server.ruletest.TestRunQueues;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.LinkedHashMap;
import java.util.Map;

/** 调度变量来源解析任务，处理并发、等待和执行上下文传递。 */
@Component
public class SourceResolutionExecutor implements AutoCloseable {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hengshucredit.rule.server.security.ConsoleProjectAccess consoleProjects;

    private static final long SHUTDOWN_WAIT_SECONDS = 5L;
    private final int parallelism;
    private final ThreadPoolExecutor executor;
    private final AtomicLong submitted = new AtomicLong();
    private final AtomicLong completed = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private volatile boolean closed;

    /**
     * 初始化来源解析的运行参数。
     *
     * @param parallelism 并行度
     */
    public SourceResolutionExecutor(
            @Value("${rule-engine.source-resolution.parallelism:1}") int parallelism) {
        if (parallelism <= 0) {
            throw new IllegalArgumentException("Source resolution parallelism must be greater than zero");
        }
        this.parallelism = parallelism;
        this.executor = parallelism == 1 ? null : new ThreadPoolExecutor(
                parallelism,
                parallelism,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(parallelism * 4),
                new SourceResolutionThreadFactory(),
                (task, pool) -> {
                    if (pool.isShutdown()) throw new RejectedExecutionException("Source resolution executor is closed");
                    task.run();
                });
    }

    /**
     * 读取并行度。
     *
     * @return 并行度
     */
    public int getParallelism() {
        // VariableSourceResolver 在并行度为 1 时按原有串行路径逐项取值和保存检查点。
        return TestRunQueues.isolated() ? 1 : parallelism;
    }

    /**
     * 向执行线程池提交一次来源取值。调用入口见 {@code VariableSourceResolver.resolveVariableWave}。
     *
     * @param <T> 调用方约定的返回值类型
     * @param task 需要调度执行且会返回结果的任务
     * @return {@code CompletableFuture<T>} 实例
     */
    public <T> CompletableFuture<T> submit(Callable<T> task) {
        if (task == null) {
            throw new IllegalArgumentException("Source resolution task must not be null");
        }
        if (!closed && TestRunQueues.isolated()) return callInline(task);
        Callable<T> frozenTask = FrozenExternalApiScope.wrap(task);
        Callable<T> scopedTask = consoleProjects == null ? frozenTask : consoleProjects.wrap(frozenTask);
        submitted.incrementAndGet();
        if (closed) {
            CompletableFuture<T> rejected = CompletableFuture.failedFuture(
                    new RejectedExecutionException("Source resolution executor is closed"));
            observe(rejected);
            return rejected;
        }
        if (executor == null) {
            CompletableFuture<T> inline = callInline(scopedTask);
            observe(inline);
            return inline;
        }
        SourceResolutionTask<T> future = new SourceResolutionTask<>(scopedTask, RequestDeadlineContext.capture());
        observe(future);
        try {
            executor.execute(future);
        } catch (RejectedExecutionException rejected) {
            future.completeExceptionally(rejected);
        }
        return future;
    }

    /**
     * 统计正在运行及排队的来源任务。
     *
     * @return 取值线程池的任务与容量统计
     */
    public Map<String, Object> snapshot() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("parallelism", parallelism);
        result.put("submitted", submitted.get());
        result.put("completed", completed.get());
        result.put("failed", failed.get());
        result.put("queueDepth", executor == null ? 0 : executor.getQueue().size());
        result.put("active", executor == null ? 0 : executor.getActiveCount());
        return result;
    }

    /**
     * 记录来源任务的执行情况。供 {@code submit} 使用。
     *
     * @param <T> 调用方约定的返回值类型
     * @param future 异步结果
     */
    private <T> void observe(CompletableFuture<T> future) {
        future.whenComplete((value, error) -> {
            if (error == null) completed.incrementAndGet();
            else failed.incrementAndGet();
            if (future.isCancelled() && future instanceof Runnable queued && executor != null) {
                executor.remove(queued);
            }
        });
    }

    /**
     * 在调用线程中运行取值逻辑。供 {@code submit} 使用。
     *
     * @param <T> 调用方约定的返回值类型
     * @param task 需要调度执行且会返回结果的任务
     * @return {@code CompletableFuture<T>} 实例
     */
    private <T> CompletableFuture<T> callInline(Callable<T> task) {
        try {
            return CompletableFuture.completedFuture(task.call());
        } catch (Exception e) {
            CompletableFuture<T> failed = new CompletableFuture<>();
            failed.completeExceptionally(e);
            return failed;
        }
    }

    /**
     * 执行任务并返回本次解析结果。供 {@code run} 使用。
     *
     * @param <T> 调用方约定的返回值类型
     * @param task 需要调度执行且会返回结果的任务
     * @return 回调或转换方法产生的值
     */
    private static <T> T call(Callable<T> task) {
        try {
            return task.call();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new SourceResolutionTaskException(e);
        }
    }

    /** 停止接收新任务并关闭取值线程池。 */
    @Override
    @PreDestroy
    public void close() {
        closed = true;
        if (executor == null) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                cancelQueuedTasks();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancelQueuedTasks();
        }
    }

    /** 取消尚未开始的排队任务。供 {@code close} 使用。 */
    private void cancelQueuedTasks() {
        for (Runnable task : executor.shutdownNow()) {
            if (task instanceof SourceResolutionTask<?> queued) queued.cancel(false);
        }
    }

    /**
     * 来源解析使用的来源解析任务。
     *
     * @param <T> 调用方约定的返回值类型
     */
    private static final class SourceResolutionTask<T> extends CompletableFuture<T> implements Runnable {
        private final Callable<T> task;
        private final Long deadline;

        /**
         * 构造来源解析任务，供来源解析使用。
         *
         * @param task 需要调度执行且会返回结果的任务
         * @param deadline 截止时间
         */
        private SourceResolutionTask(Callable<T> task, Long deadline) {
            this.task = task;
            this.deadline = deadline;
        }

        /** 运行来源任务并处理退出时的上下文。 */
        @Override
        public void run() {
            if (isDone()) return;
            T value;
            try (RequestDeadlineContext.Scope ignored = RequestDeadlineContext.install(deadline)) {
                value = call(task);
            } catch (Throwable failure) {
                completeExceptionally(failure);
                return;
            }
            complete(value);
        }
    }

    /** 为来源解析创建后台线程，集中设置线程名称和运行属性。 */
    private static final class SourceResolutionThreadFactory implements ThreadFactory {
        private final AtomicInteger sequence = new AtomicInteger();

        /**
         * 创建执行后台任务的工作线程。
         *
         * @param runnable 要在当前执行策略下运行的任务
         * @return 尚未启动的工作线程
         */
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable,
                    "rule-source-resolver-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }

    /** 在来源解析过程中报告来源解析任务问题，供调用方识别失败原因。 */
    private static final class SourceResolutionTaskException extends RuntimeException {
        /**
         * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
         *
         * @param cause 捕获的{@code Exception}，用于保留原始失败原因
         */
        private SourceResolutionTaskException(Exception cause) {
            super(cause);
        }
    }
}
