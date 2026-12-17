package com.hengshucredit.rule.server.transfer;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 一个后台任务独占。保留每条动作，在百分比变化、达到批量上限或下一次心跳时一起提交。 */
final class TransferTaskProgress implements TransferProgress, AutoCloseable {
    /**
     * 临时迁移任务的一次进度通知，批量刷新时保留原顺序。
     *
     * @param percent 当前完成百分比
     * @param message 本次操作的进度说明
     */
    record Entry(int percent, String message) {}

    private final TransferTaskStore store;
    private final String id;
    private final List<Entry> pending = new ArrayList<>();
    private long lastWrite;
    private int lastPercent = -1;

    /**
     * 将进度缓冲关联到本次迁移任务，关闭时写入最后一批。
     *
     * @param store 迁移任务及文件分块存储
     * @param id 迁移任务标识
     */
    TransferTaskProgress(TransferTaskStore store, String id) {
        this.store = store;
        this.id = id;
    }

    /**
     * 缓存每条操作说明，进度提高、累积到 32 条或达到刷新间隔时批量写入。
     *
     * @param percent 当前完成百分比
     * @param message 本次处理的提示信息
     */
    @Override public void report(int percent, String message) {
        pending.add(new Entry(percent, message));
        if (percent > lastPercent || pending.size() >= 32
                || System.nanoTime() - lastWrite >= TimeUnit.MILLISECONDS.toNanos(350)) flush();
    }

    /**
     * 提交待写入的进度记录，更新已报告的最高百分比和写入时间。
     */
    void flush() {
        if (pending.isEmpty()) return;
        var batch = List.copyOf(pending);
        pending.clear();
        store.progressBatch(id, batch);
        lastPercent = Math.max(lastPercent, batch.get(batch.size() - 1).percent());
        lastWrite = System.nanoTime();
    }

    /**
     * 任务退出时刷新剩余进度，避免遗漏末尾不足一批的操作。
     */
    @Override public void close() { flush(); }
}
