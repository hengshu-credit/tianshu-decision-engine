package com.hengshucredit.rule.server.transfer;

/** 按实际完成的工作单元换算阶段进度，子包使用各自的区间。 */
@FunctionalInterface
interface TransferProgress {
    TransferProgress NONE = (percent, message) -> {};

    /**
     * 将当前阶段的进度和说明交给上层任务。
     *
     * @param percent 当前处理进度百分比
     * @param message 本次处理的提示信息
     */
    void report(int percent, String message);

    /**
     * 审批方案只保存当前进度。相同百分比的高频刷新合并，长阶段仍更新心跳。
     *
     * @param sink 实际持久化进度的接收器
     * @return 只写入最新进度的回调适配器
     */
    static TransferProgress latest(TransferProgress sink) {
        return new TransferProgress() {
            private int high = -1;
            private long lastWrite;

            /**
             * 保留最高进度，合并 350 毫秒内相同或回退的进度通知。
             *
             * @param percent 本轮报告的百分比
             * @param message 本次处理的提示信息
             */
            @Override public void report(int percent, String message) {
                if (percent <= high && System.nanoTime() - lastWrite < java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(350)) return;
                high = Math.max(high, percent);
                sink.report(high, message);
                lastWrite = System.nanoTime();
            }
        };
    }

    /**
     * 将子任务的零至一百进度换算到上层指定区间。
     *
     * @param from 起始百分比
     * @param to 结束百分比
     * @param prefix 追加在子任务提示前的文本
     * @return 可供子任务直接调用的报告器
     */
    default TransferProgress range(int from, int to, String prefix) {
        return (percent, message) -> report(from + (to - from) * percent / 100, prefix + message);
    }
}
