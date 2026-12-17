package com.hengshucredit.rule.server.service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * 使用有界队列批量写入日志，负责提交、积压处理和关闭时的收尾。
 *
 * @param <T> 调用方约定的返回值类型
 */
class BoundedAsyncLogWriter<T> implements AutoCloseable {

    /**
     * 接收已归集的一批日志，实际存储方式由具体实现提供。
     *
     * @param <T> 调用方约定的返回值类型
     */
    interface BatchSink<T> {
        /**
         * 写入有界异步日志写入器。
         *
         * @param batch 批次
         * @throws Exception 批量写入日志失败
         */
        void write(List<T> batch) throws Exception;
    }

    private final ArrayBlockingQueue<T> detailQueue;
    private final ArrayBlockingQueue<T> metadataQueue;
    private final int batchSize;
    private final long flushMillis;
    private final long shutdownWaitMillis;
    private final Function<T, T> metadataOnly;
    private final BatchSink<T> sink;
    private final ExecutorService executor;
    private final AtomicLong droppedBodies = new AtomicLong();
    private final AtomicLong droppedLogs = new AtomicLong();
    private volatile boolean running;

    /**
     * 初始化有界异步日志写入器的运行参数。
     *
     * @param capacity 容量
     * @param batchSize 批次大小
     * @param flushMillis 刷新毫秒
     * @param shutdownWaitMillis 关闭等待毫秒数
     * @param threadName 线程名称
     * @param metadataOnly 将输入转换为目标值的函数
     * @param sink 写入目标
     */
    BoundedAsyncLogWriter(int capacity, int batchSize, long flushMillis, long shutdownWaitMillis,
                          String threadName, Function<T, T> metadataOnly, BatchSink<T> sink) {
        int boundedCapacity = Math.max(2, capacity);
        int metadataCapacity = Math.max(1, boundedCapacity / 10);
        int detailCapacity = Math.max(1, boundedCapacity - metadataCapacity);
        this.detailQueue = new ArrayBlockingQueue<>(detailCapacity);
        this.metadataQueue = new ArrayBlockingQueue<>(metadataCapacity);
        this.batchSize = Math.max(1, batchSize);
        this.flushMillis = Math.max(10L, flushMillis);
        this.shutdownWaitMillis = Math.max(0L, shutdownWaitMillis);
        this.metadataOnly = metadataOnly;
        this.sink = sink;
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable, threadName);
            thread.setDaemon(true);
            return thread;
        };
        this.executor = Executors.newSingleThreadExecutor(threadFactory);
    }

    /** 启动有界异步日志写入器。 */
    void start() {
        if (running) return;
        running = true;
        executor.submit(this::runLoop);
    }

    /**
     * 向有界队列提交事件，避免业务线程无限等待。
     *
     * @param event 当前处理的事件
     * @return 本次操作是否成功
     */
    boolean offer(T event) {
        if (event == null) return false;
        if (detailQueue.offer(event)) return true;
        T metadata = metadataOnly.apply(event);
        if (metadataQueue.offer(metadata)) {
            droppedBodies.incrementAndGet();
            return true;
        }
        droppedBodies.incrementAndGet();
        droppedLogs.incrementAndGet();
        return false;
    }

    /**
     * 读取丢弃的报文。
     *
     * @return 因容量限制舍弃的正文数
     */
    long getDroppedBodies() { return droppedBodies.get(); }
    /**
     * 读取丢弃的日志。
     *
     * @return 未能入队的日志条数
     */
    long getDroppedLogs() { return droppedLogs.get(); }
    /**
     * 估算明细正文占用的容量。
     *
     * @return 明细正文占用的容量
     */
    int detailSize() { return detailQueue.size(); }
    /**
     * 估算日志元数据占用的容量。
     *
     * @return 日志元数据占用的容量
     */
    int metadataSize() { return metadataQueue.size(); }

    /** 循环取出待写日志并按批次提交。 */
    private void runLoop() {
        boolean metadataFirst = false;
        while (running || !detailQueue.isEmpty() || !metadataQueue.isEmpty()) {
            try {
                List<T> batch = new ArrayList<>(batchSize);
                T first = metadataFirst ? metadataQueue.poll() : detailQueue.poll();
                if (first == null) first = metadataFirst ? detailQueue.poll() : metadataQueue.poll();
                if (first == null) first = detailQueue.poll(flushMillis, TimeUnit.MILLISECONDS);
                metadataFirst = !metadataFirst;
                if (first == null) continue;
                batch.add(first);
                detailQueue.drainTo(batch, batchSize - batch.size());
                if (batch.size() < batchSize) {
                    metadataQueue.drainTo(batch, batchSize - batch.size());
                }
                try {
                    sink.write(batch);
                } catch (Exception failure) {
                    requeue(batch);
                    try {
                        Thread.sleep(Math.min(1000L, Math.max(10L, flushMillis)));
                    } catch (InterruptedException interrupted) {
                        if (!running) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            } catch (InterruptedException e) {
                if (running) continue;
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    /**
     * 将暂时未能写入的日志重新放回队列。供 {@code runLoop} 使用。
     *
     * @param batch 批次
     */
    private void requeue(List<T> batch) {
        for (T event : batch) {
            if (detailQueue.offer(event)) continue;
            T metadata = metadataOnly.apply(event);
            if (metadataQueue.offer(metadata)) {
                droppedBodies.incrementAndGet();
            } else {
                droppedBodies.incrementAndGet();
                droppedLogs.incrementAndGet();
            }
        }
    }

    /** 停止接收日志并结束后台写入。 */
    @Override
    public void close() {
        running = false;
        executor.shutdown();
        try {
            if (!executor.awaitTermination(shutdownWaitMillis, TimeUnit.MILLISECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
    }
}
