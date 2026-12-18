package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** 离线和批量工作各自限流。审批或恢复权领取前先占位，单笔线上仍在请求线程执行。 */
@Component
public class TestRunQueues implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(TestRunQueues.class);
    private final ConsoleProjectAccess projects;
    private final Lane offlineSingle;
    private final Lane productionBatch;
    private final Lane offlineBatch;
    private volatile boolean closed;

    TestRunQueues(ConsoleProjectAccess projects) {
        this(projects, 1,4, 1,10, 1,10);
    }

    @Autowired
    TestRunQueues(ConsoleProjectAccess projects,
                  @Value("${rule-engine.test-run.offline-single.parallelism:1}") int singles,
                  @Value("${rule-engine.test-run.offline-single.queue-capacity:4}") int singleQueue,
                  @Value("${rule-engine.test-run.production-batch.parallelism:1}") int batches,
                  @Value("${rule-engine.test-run.production-batch.queue-capacity:10}") int batchQueue,
                  @Value("${rule-engine.test-run.offline-batch.parallelism:1}") int offlineBatches,
                  @Value("${rule-engine.test-run.offline-batch.queue-capacity:10}") int offlineBatchQueue) {
        this.projects = projects;
        offlineSingle = new Lane("offline-single",singles,singleQueue);
        productionBatch = new Lane("production-batch",batches,batchQueue);
        offlineBatch = new Lane("offline-batch",offlineBatches,offlineBatchQueue);
    }

    /** 仅由本组件创建的低优先级工作线程使用测试调度，不依赖可变线程名或请求参数。 */
    public static boolean isolated() {
        return Thread.currentThread() instanceof Worker;
    }

    /** 推理仍需单独的可中断线程来执行超时控制，按外层测试的并发上限分池。 */
    public static ThreadPoolExecutor modelPoolOr(ThreadPoolExecutor original) {
        return Thread.currentThread() instanceof Worker worker && !original.isShutdown()
                ? worker.lane.models : original;
    }

    /** 兼容旧控制台试算。已有测试工作线程时继续当前任务，禁止递归排队等待自身。 */
    public <T> T callOffline(Supplier<T> work) {
        if (isolated()) return work.get();
        try (var ticket = reserve(offlineSingle)) {
            return ticket.call(work);
        }
    }

    Ticket reserve(TestRunRequest request) {
        if (request.batch()) return reserve(request.offline() ? offlineBatch : productionBatch);
        return reserve(request.offline() ? offlineSingle : null);
    }

    private Ticket reserve(Lane lane) {
        if (closed) throw new IllegalArgumentException("测试服务正在停止");
        if (lane != null && !lane.slots.tryAcquire()) {
            throw new IllegalArgumentException((lane == offlineSingle ? "离线单笔" : "批量") + "测试队列已满，请稍后再试");
        }
        return new Ticket(lane);
    }

    final class Ticket implements AutoCloseable {
        private final Lane lane;
        private boolean used;

        private Ticket(Lane lane) { this.lane = lane; }

        void execute(Runnable work) {
            execute(work, () -> {});
        }

        void execute(Runnable work, Runnable discarded) {
            if (lane == null) throw new IllegalStateException("单笔线上测试须同步执行");
            dispatch(work,discarded);
        }

        <T> T call(Supplier<T> work) {
            if (lane == null) {
                claim();
                return work.get();
            }
            // 仅同步任务继承当前账户，异步批次由 TestRunService 逐行复核持久化的账户。
            var result = new FutureTask<T>(projects.wrap(work::get));
            Job job = dispatch(result, () -> result.cancel(false));
            try {
                // FutureTask 的结果可能先于工作线程归还许可，零排队位时不能误拒绝下一个请求。
                job.finished.await();
                return result.get();
            } catch (InterruptedException e) {
                result.cancel(true);
                if (lane.pool.remove(job)) job.discard();
                Thread.currentThread().interrupt();
                throw new IllegalStateException("测试被中断",e);
            } catch (ExecutionException e) {
                if (e.getCause() instanceof RuntimeException failure) throw failure;
                if (e.getCause() instanceof Error error) throw error;
                throw new IllegalStateException("测试执行失败",e.getCause());
            }
        }

        private Job dispatch(Runnable work, Runnable discarded) {
            var job = new Job(lane,work,discarded,new CountDownLatch(1));
            claim();
            try {
                lane.pool.execute(job);
                return job;
            } catch (RejectedExecutionException e) {
                lane.slots.release();
                throw e;
            }
        }

        private synchronized void claim() {
            if (used) throw new IllegalStateException("测试队列预留已使用或已释放");
            used = true;
        }

        @Override public synchronized void close() {
            if (!used && lane != null) lane.slots.release();
            used = true;
        }
    }

    private record Job(Lane lane, Runnable work, Runnable discarded, CountDownLatch finished) implements Runnable {
        @Override public void run() {
            try { work.run(); }
            finally { release(); }
        }

        void discard() {
            try { discarded.run(); }
            finally { release(); }
        }

        private void release() {
            lane.slots.release();
            finished.countDown();
        }
    }

    private static final class Worker extends Thread {
        final Lane lane;

        Worker(Runnable work, String name, Lane lane) {
            super(null,work,name,0,false);
            this.lane = lane;
            setDaemon(true);
            setPriority(Thread.NORM_PRIORITY - 2);
        }
    }

    private static final class Lane {
        final Semaphore slots;
        final ThreadPoolExecutor pool;
        final ThreadPoolExecutor models;

        Lane(String name, int workers, int queue) {
            if (workers < 1 || queue < 0) throw new IllegalArgumentException("测试并发必须为正，队列容量不能为负");
            int limit = Math.addExact(workers,queue);
            slots = new Semaphore(limit);
            // 许可限制运行中、排队中和已预留的总数。线程归还许可到领取下一任务之间仍能接纳已预留的任务。
            pool = executor(name,workers,limit);
            models = executor(name + "-model",workers,workers);
        }

        private ThreadPoolExecutor executor(String name, int workers, int limit) {
            var sequence = new AtomicInteger();
            return new ThreadPoolExecutor(workers,workers,0,TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(limit),
                    work -> new Worker(work,"rule-test-" + name + "-" + sequence.incrementAndGet(),this),
                    new ThreadPoolExecutor.AbortPolicy());
        }

        void stop() {
            var pending = pool.shutdownNow();
            for (Runnable queued : models.shutdownNow()) {
                if (queued instanceof Future<?> future) future.cancel(false);
            }
            for (Runnable queued : pending) {
                try { ((Job) queued).discard(); }
                catch (RuntimeException failure) { log.warn("停止测试服务时回收排队任务失败",failure); }
            }
        }
    }

    @Override @PreDestroy public void close() {
        closed = true;
        offlineSingle.stop();
        productionBatch.stop();
        offlineBatch.stop();
    }
}
