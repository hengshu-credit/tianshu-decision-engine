package com.hengshucredit.rule.server.transfer;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 一个后台任务独占。保留每条动作，在百分比变化、达到批量上限或下一次心跳时一起提交。 */
final class TransferTaskProgress implements TransferProgress, AutoCloseable {
    record Entry(int percent, String message) {}

    private final TransferTaskStore store;
    private final String id;
    private final List<Entry> pending = new ArrayList<>();
    private long lastWrite;
    private int lastPercent = -1;

    TransferTaskProgress(TransferTaskStore store, String id) {
        this.store = store;
        this.id = id;
    }

    @Override public void report(int percent, String message) {
        pending.add(new Entry(percent, message));
        if (percent > lastPercent || pending.size() >= 32
                || System.nanoTime() - lastWrite >= TimeUnit.MILLISECONDS.toNanos(350)) flush();
    }

    void flush() {
        if (pending.isEmpty()) return;
        var batch = List.copyOf(pending);
        pending.clear();
        store.progressBatch(id, batch);
        lastPercent = Math.max(lastPercent, batch.get(batch.size() - 1).percent());
        lastWrite = System.nanoTime();
    }

    @Override public void close() { flush(); }
}
