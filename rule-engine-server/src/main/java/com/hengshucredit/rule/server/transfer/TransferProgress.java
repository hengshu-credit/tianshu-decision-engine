package com.hengshucredit.rule.server.transfer;

/** 按实际完成的工作单元换算阶段进度，子包使用各自的区间。 */
@FunctionalInterface
interface TransferProgress {
    TransferProgress NONE = (percent, message) -> {};

    void report(int percent, String message);

    /** 审批方案只保存当前进度。相同百分比的高频刷新合并，长阶段仍更新心跳。 */
    static TransferProgress latest(TransferProgress sink) {
        return new TransferProgress() {
            private int high = -1;
            private long lastWrite;

            @Override public void report(int percent, String message) {
                if (percent <= high && System.nanoTime() - lastWrite < java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(350)) return;
                high = Math.max(high, percent);
                sink.report(high, message);
                lastWrite = System.nanoTime();
            }
        };
    }

    default TransferProgress range(int from, int to, String prefix) {
        return (percent, message) -> report(from + (to - from) * percent / 100, prefix + message);
    }
}
