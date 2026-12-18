package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.engine.ExecutionCapacityException;
import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.server.ruletest.TestRunQueues;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.LinkedHashMap;
import java.util.Map;

/** 在受控线程中执行模型推理，限定调用方等待时间。 */
@Service
public class ModelExecutionTimeoutExecutor {
    @Autowired(required = false) private com.hengshucredit.rule.server.security.ConsoleProjectAccess consoleProjects;

    private final ThreadPoolExecutor executor;

    /** 使用默认配置完成模型推理的初始化。 */
    public ModelExecutionTimeoutExecutor() {
        this(Math.max(2, Runtime.getRuntime().availableProcessors() / 2), 256);
    }

    /**
     * 初始化模型推理的运行参数。
     *
     * @param parallelism 并行度
     * @param queueCapacity 队列容量
     */
    @Autowired
    public ModelExecutionTimeoutExecutor(
            @Value("${rule-engine.model.execution-parallelism:8}") int parallelism,
            @Value("${rule-engine.model.execution-queue-capacity:256}") int queueCapacity) {
        int workers = Math.max(1, parallelism);
        int capacity = Math.max(1, queueCapacity);
        this.executor = new ThreadPoolExecutor(
                workers, workers, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(capacity),
                new ModelThreadFactory(), new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * 在指定时间限制内执行模型任务。调用入口见 {@code RuleModelService.executeWithModelCapacity}。
     *
     * @param <T> 调用方约定的返回值类型
     * @param task 需要调度执行且会返回结果的任务
     * @param timeoutMs 超时时间，单位为毫秒
     * @return 回调或转换方法产生的值
     * @throws ExecutionCapacityException 模型执行队列已满，请稍后重试
     * @throws IllegalArgumentException 模型执行超时（
     */
    public <T> T execute(Callable<T> task, int timeoutMs) {
        var pool = TestRunQueues.modelPoolOr(executor);
        final Future<T> future;
        try {
            var context = RuntimeContextBridge.captureContext();
            Callable<T> modelTask = () -> {
                try (var ignored = RuntimeContextBridge.installContext(context, null)) {
                    return task.call();
                }
            };
            future = pool.submit(consoleProjects == null ? modelTask : consoleProjects.wrap(modelTask));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            throw new ExecutionCapacityException(ExecutionCapacityException.Resource.MODEL_EXECUTION,
                    "模型执行队列已满，请稍后重试");
        }
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            cancelAndRemove(pool,future);
            throw new IllegalArgumentException("模型执行超时（" + timeoutMs + " ms）", e);
        } catch (InterruptedException e) {
            cancelAndRemove(pool,future);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("模型执行被中断", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            throw new IllegalStateException("模型执行失败: " + cause.getMessage(), cause);
        }
    }

    /**
     * 读取模型执行线程池当前负载。调用入口见 {@code RuleModelService.runtimeCapabilities}。
     *
     * @return 模型执行线程池当前负载
     */
    public Map<String, Object> snapshot() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("active", executor.getActiveCount());
        result.put("poolSize", executor.getPoolSize());
        result.put("queueDepth", executor.getQueue().size());
        result.put("queueCapacity", executor.getQueue().size() + executor.getQueue().remainingCapacity());
        result.put("completed", executor.getCompletedTaskCount());
        return result;
    }

    /**
     * 超时后取消任务并尝试移出等待队列。供 {@code execute} 使用。
     *
     * @param pool 本次提交任务实际使用的线程池
     * @param future 异步结果
     */
    private static void cancelAndRemove(ThreadPoolExecutor pool, Future<?> future) {
        future.cancel(true);
        pool.remove((Runnable) future);
    }

    /** 关闭模型推理，释放运行期间持有的资源。 */
    @PreDestroy
    public void close() {
        for (Runnable task : executor.shutdownNow()) {
            if (task instanceof Future<?> queued) queued.cancel(false);
        }
    }

    /** 为模型推理创建后台线程，集中设置线程名称和运行属性。 */
    private static class ModelThreadFactory implements ThreadFactory {
        private final AtomicInteger sequence = new AtomicInteger();

        /**
         * 创建执行后台任务的工作线程。
         *
         * @param runnable 要在当前执行策略下运行的任务
         * @return 尚未启动的工作线程
         */
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "model-execution-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
