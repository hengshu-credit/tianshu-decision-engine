package com.hengshucredit.rule.client.log;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.dto.ClientLogReceipt;
import com.hengshucredit.rule.client.http.PlatformHttpResponses;
import com.hengshucredit.rule.client.auth.ClientAuthConfig;
import com.hengshucredit.rule.client.auth.ClientRequestAuthenticator;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import okhttp3.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 通过有界队列在后台批量上报执行日志，支持逐项拒收回执、限次重试和有时限的关闭清理。
 */
public class HttpLogReporter implements ExecutionLogReporter {

    private static final Logger log = LoggerFactory.getLogger(HttpLogReporter.class);
    private static final MediaType JSON_TYPE = MediaType.parse("application/json; charset=utf-8");
    private static final int DEFAULT_BUFFER_SIZE = 500;
    private static final int DEFAULT_BATCH_SIZE = 50;
    private static final int DEFAULT_FLUSH_INTERVAL_MS = 5000;
    private static final int MAX_ATTEMPTS = 3;
    private static final long RETRY_DELAY_MS = 50L;
    private static final long SHUTDOWN_GRACE_MS = 500L;
    private static final RuleExecutionLog CLOSE_SIGNAL = new RuleExecutionLog();

    /**
     * HTTP 日志工作线程的生命周期状态，协调停止接收、排空队列和重新启动。
     */
    private enum LifecycleState {
        STOPPED,
        RUNNING,
        CLOSING
    }

    private final OkHttpClient httpClient;
    private final String reportUrl;
    private final ClientRequestAuthenticator authenticator;
    private final ArrayBlockingQueue<RuleExecutionLog> queue;
    private final int batchSize;
    private final int flushIntervalMs;
    private final long retryDelayMs;
    private final AtomicLong droppedLogCount = new AtomicLong();
    private final AtomicLong retryCount = new AtomicLong();
    private final AtomicLong failedBatchCount = new AtomicLong();
    private final AtomicLong failedLogCount = new AtomicLong();
    private final AtomicLong rejectedLogCount = new AtomicLong();
    private final AtomicLong reportedLogCount = new AtomicLong();
    private final Object lifecycleLock = new Object();
    private volatile Thread worker;
    private volatile LifecycleState lifecycleState = LifecycleState.STOPPED;
    private volatile long generation;
    private long abortGeneration = -1L;
    private Call activeCall;
    private long activeCallGeneration = -1L;
    private int activeBatchSize;
    private long activeBatchGeneration = -1L;
    private boolean activeFailureAccounted;

    /**
     * 使用默认缓冲设置启动不附加认证信息的 HTTP 上报器。
     *
     * @param serverUrl 服务根地址
     * @param timeoutMs 连接与读取超时毫秒数
     */
    public HttpLogReporter(String serverUrl, int timeoutMs) {
        this(serverUrl, timeoutMs, (ClientRequestAuthenticator) null);
    }

    /**
     * 使用兼容项目令牌启动批量上报。
     *
     * @param serverUrl 服务根地址
     * @param timeoutMs 连接与读取超时毫秒数
     * @param token 项目令牌，为空时不附加认证信息
     */
    public HttpLogReporter(String serverUrl, int timeoutMs, String token) {
        this(serverUrl, timeoutMs, token == null || token.isEmpty() ? null
                : new ClientRequestAuthenticator(serverUrl, timeoutMs, ClientAuthConfig.legacyToken(token)));
    }

    /**
     * 使用默认容量、批量和等待时间启动日志上报。
     *
     * @param serverUrl 服务根地址
     * @param timeoutMs 连接与读取超时毫秒数
     * @param authenticator 发送前处理认证的组件，可为空
     */
    public HttpLogReporter(String serverUrl, int timeoutMs, ClientRequestAuthenticator authenticator) {
        this(serverUrl, timeoutMs, authenticator,
                DEFAULT_BUFFER_SIZE, DEFAULT_BATCH_SIZE, DEFAULT_FLUSH_INTERVAL_MS);
    }

    /**
     * 按业务吞吐配置有界队列和批量发送，使用默认重试间隔。
     *
     * @param serverUrl 服务根地址
     * @param timeoutMs 连接与读取超时毫秒数
     * @param authenticator 发送前处理认证的组件
     * @param bufferSize 最多排队的条数
     * @param batchSize 单批条数上限
     * @param flushIntervalMs 首条入批后最多等待的毫秒数
     */
    public HttpLogReporter(String serverUrl, int timeoutMs, ClientRequestAuthenticator authenticator,
                           int bufferSize, int batchSize, int flushIntervalMs) {
        this(serverUrl, timeoutMs, authenticator, bufferSize, batchSize, flushIntervalMs,
                RETRY_DELAY_MS);
    }

    /**
     * 初始化有界队列和 HTTP 客户端并启动后台线程。
     *
     * @param serverUrl 服务根地址
     * @param timeoutMs 连接与读取超时毫秒数
     * @param authenticator 发送前处理认证的组件
     * @param bufferSize 排队条数上限
     * @param batchSize 单批条数上限
     * @param flushIntervalMs 凑批等待毫秒数
     * @param retryDelayMs 按失败次数递增的重试基础间隔，单位毫秒
     * @throws IllegalArgumentException 请求超时或重试间隔不为正数
     */
    HttpLogReporter(String serverUrl, int timeoutMs, ClientRequestAuthenticator authenticator,
                    int bufferSize, int batchSize, int flushIntervalMs, long retryDelayMs) {
        if (timeoutMs <= 0) {
            throw new IllegalArgumentException("timeoutMs must be greater than 0");
        }
        if (retryDelayMs <= 0) {
            throw new IllegalArgumentException("retryDelayMs must be greater than 0");
        }
        String baseUrl = serverUrl.endsWith("/") ? serverUrl.substring(0, serverUrl.length() - 1) : serverUrl;
        this.reportUrl = baseUrl + "/api/rule/log/report";
        this.authenticator = authenticator;
        this.queue = new ArrayBlockingQueue<>(Math.max(1, bufferSize));
        this.batchSize = Math.max(1, batchSize);
        this.flushIntervalMs = Math.max(1, flushIntervalMs);
        this.retryDelayMs = retryDelayMs;
        this.httpClient = new OkHttpClient.Builder()
                .addInterceptor(new com.hengshucredit.rule.client.http.ServiceTraceInterceptor())
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build();
        start();
    }

    /**
     * 启动新一代上报线程，运行中重复调用无效。
     *
     * @throws IllegalStateException 上一次关闭尚未完成
     */
    @Override
    public void start() {
        synchronized (lifecycleLock) {
            if (lifecycleState == LifecycleState.RUNNING) return;
            if (lifecycleState == LifecycleState.CLOSING
                    || (worker != null && worker.isAlive())) {
                throw new IllegalStateException("previous HTTP log reporter worker is still shutting down");
            }
            long workerGeneration = ++generation;
            lifecycleState = LifecycleState.RUNNING;
            worker = new Thread(() -> runLoop(workerGeneration), "rule-client-log-reporter");
            worker.setDaemon(true);
            worker.start();
        }
    }

    /**
     * 逐条尝试入队，不等待 HTTP 回执。队列已满或正在关闭时计为丢弃。
     *
     * @param logs 执行日志列表，空项跳过
     */
    @Override
    public void report(List<RuleExecutionLog> logs) {
        if (logs == null || logs.isEmpty()) {
            return;
        }
        for (RuleExecutionLog entry : logs) {
            if (entry == null) continue;
            synchronized (lifecycleLock) {
                if (lifecycleState != LifecycleState.RUNNING || !queue.offer(entry)) {
                    recordDropped(1);
                }
            }
        }
    }

    /**
     * 统计未进入发送流程的日志损失。
     *
     * @return 队列满、上报器关闭或关闭超时清理导致的累计丢弃条数
     */
    public long getDroppedLogCount() {
        return droppedLogCount.get();
    }

    /**
     * 统计首次请求之后实际发起的再次尝试。
     *
     * @return 按批计算的累计重试次数
     */
    public long getRetryCount() {
        return retryCount.get();
    }

    /**
     * 统计未能获得有效回执的整批发送。
     *
     * @return 累计失败批次数
     */
    public long getFailedBatchCount() {
        return failedBatchCount.get();
    }

    /**
     * 汇总整批失败与回执中明确拒收的记录。
     *
     * @return 累计失败日志条数
     */
    public long getFailedLogCount() {
        return failedLogCount.get();
    }

    /**
     * 统计已收到上游成功确认的日志。
     *
     * @return 扣除明确拒收项后的累计条数
     */
    public long getReportedLogCount() {
        return reportedLogCount.get();
    }

    /**
     * 单独统计无需重试的上游拒收。
     *
     * @return 有效回执中永久拒收的累计条数
     */
    public long getRejectedLogCount() {
        return rejectedLogCount.get();
    }

    /**
     * 后台线程按条数或等待窗口收集日志，关闭时尽快排空队列并在退出时通知等待者。
     *
     * @param workerGeneration 本次启动分配的线程代次
     */
    private void runLoop(long workerGeneration) {
        try {
            while (shouldContinue(workerGeneration)) {
                List<RuleExecutionLog> batch = new ArrayList<>(batchSize);
                try {
                    RuleExecutionLog first = queue.poll(flushIntervalMs, TimeUnit.MILLISECONDS);
                    if (first == null) continue;
                    if (first == CLOSE_SIGNAL) continue;
                    batch.add(first);
                    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(flushIntervalMs);
                    while (isRunning(workerGeneration) && batch.size() < batchSize) {
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0) break;
                        RuleExecutionLog next = queue.poll(remaining, TimeUnit.NANOSECONDS);
                        if (next == null) break;
                        if (next == CLOSE_SIGNAL) break;
                        batch.add(next);
                    }
                } catch (InterruptedException e) {
                    if (isRunning(workerGeneration)) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    Thread.interrupted();
                }
                while (batch.size() < batchSize) {
                    RuleExecutionLog next = queue.poll();
                    if (next == null || next == CLOSE_SIGNAL) break;
                    batch.add(next);
                }
                if (!batch.isEmpty()) {
                    sendWithRetry(batch, workerGeneration);
                }
            }
        } finally {
            synchronized (lifecycleLock) {
                if (worker == Thread.currentThread() && generation == workerGeneration) {
                    worker = null;
                    lifecycleState = LifecycleState.STOPPED;
                    lifecycleLock.notifyAll();
                }
            }
        }
    }

    /**
     * 判断当前后台线程是否还需等待或处理积压日志。
     *
     * @param workerGeneration 线程启动时的代次
     * @return 代次仍有效且正在运行或队列尚未排空时为 true
     */
    private boolean shouldContinue(long workerGeneration) {
        return generation == workerGeneration
                && (lifecycleState == LifecycleState.RUNNING || !queue.isEmpty());
    }

    /**
     * 检查当前线程能否继续等待新日志凑批。
     *
     * @param workerGeneration 线程启动时的代次
     * @return 代次匹配且处于运行状态时为 true
     */
    private boolean isRunning(long workerGeneration) {
        return generation == workerGeneration && lifecycleState == LifecycleState.RUNNING;
    }

    /**
     * 每批最多发送三次。收到部分拒收回执时分别计数，关闭中止与发送失败共用一次失败记录。
     *
     * @param batch 本次发送的有序日志列表
     * @param workerGeneration 负责发送的线程代次
     */
    private void sendWithRetry(List<RuleExecutionLog> batch, long workerGeneration) {
        synchronized (lifecycleLock) {
            activeBatchSize = batch.size();
            activeBatchGeneration = workerGeneration;
            activeFailureAccounted = false;
        }
        Exception lastFailure = null;
        int attempts = 0;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            if (!beginAttempt(workerGeneration, attempt)) break;
            attempts = attempt;
            try {
                List<ClientLogReceipt.Rejection> rejected = sendBatch(batch, workerGeneration);
                synchronized (lifecycleLock) {
                    if (!activeFailureAccounted) {
                        reportedLogCount.addAndGet(batch.size() - rejected.size());
                        failedLogCount.addAndGet(rejected.size());
                        rejectedLogCount.addAndGet(rejected.size());
                    }
                    clearActiveBatch(workerGeneration);
                }
                for (var item : rejected) {
                    String trace = batch.get(item.index()).getTraceId();
                    log.warn("客户端执行日志被永久拒收，index={}，traceId={}，code={}", item.index(),
                            com.hengshucredit.rule.core.trace.TraceIdGenerator.isValid(trace) ? trace : "invalid", item.code());
                }
                return;
            } catch (ShutdownAbortException e) {
                lastFailure = e;
                break;
            } catch (Exception e) {
                lastFailure = e;
                if (attempt >= MAX_ATTEMPTS) break;
                try {
                    Thread.sleep(retryDelayMs * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.interrupted();
                }
            }
        }
        recordFailedActiveBatch(workerGeneration);
        long failed = failedBatchCount.get();
        clearActiveBatch(workerGeneration);
        log.warn("HTTP log report failed after {} attempts; batchSize={}, totalFailedBatches={}, error={}",
                attempts, batch.size(), failed,
                lastFailure == null ? "shutdown requested" : lastFailure.getMessage());
    }

    /**
     * 发送前排除已中止的旧线程，并为第二次及后续尝试计数。
     *
     * @param workerGeneration 当前线程代次
     * @param attempt 从一开始的发送次数
     * @return 允许继续发起请求时为 true
     */
    private boolean beginAttempt(long workerGeneration, int attempt) {
        synchronized (lifecycleLock) {
            if (abortGeneration == workerGeneration || generation != workerGeneration) {
                return false;
            }
            if (attempt > 1) retryCount.incrementAndGet();
            return true;
        }
    }

    /**
     * 发送结束后清理本代次的在途批次标记，避免影响后续启动。
     *
     * @param workerGeneration 完成发送的线程代次
     */
    private void clearActiveBatch(long workerGeneration) {
        synchronized (lifecycleLock) {
            if (activeBatchGeneration == workerGeneration) {
                activeBatchSize = 0;
                activeBatchGeneration = -1L;
            }
        }
    }

    /**
     * 发送单批并核验平台响应。所有记录都有追踪号时请求逐条回执，兼容旧服务端的空数据成功响应。
     *
     * @param batch 按回执索引顺序排列的日志
     * @param workerGeneration 负责发送的线程代次
     * @return 永久拒收项，整批确认成功时为空
     * @throws Exception 认证、传输、回执校验失败或关闭中止发送
     */
    private List<ClientLogReceipt.Rejection> sendBatch(List<RuleExecutionLog> batch, long workerGeneration) throws Exception {
        RequestBody body = RequestBody.create(JSON.toJSONString(batch), JSON_TYPE);
        var builder = new Request.Builder().url(reportUrl).post(body);
        boolean supportsReceipt = batch.stream().allMatch(log -> log.getTraceId() != null && !log.getTraceId().isBlank());
        if (supportsReceipt) builder.header(ClientLogReceipt.HEADER, "1");
        Request request = builder.build();
        if (authenticator != null) request = authenticator.authenticate(request);
        Call call = httpClient.newCall(request);
        synchronized (lifecycleLock) {
            if (abortGeneration == workerGeneration || generation != workerGeneration) {
                throw new ShutdownAbortException();
            }
            activeCall = call;
            activeCallGeneration = workerGeneration;
        }
        try (Response response = call.execute()) {
            var envelope = PlatformHttpResponses.read(response);
            PlatformHttpResponses.requireSuccess(response, envelope);
            // 旧服务端成功时 data 为空，保留整批已确认的契约。
            if (!supportsReceipt || envelope.get("data") == null) return List.of();
            return readRejected(envelope.get("data"), batch.size());
        } finally {
            synchronized (lifecycleLock) {
                if (activeCall == call && activeCallGeneration == workerGeneration) {
                    activeCall = null;
                    activeCallGeneration = -1L;
                }
            }
        }
    }

    /**
     * 核对回执总数、拒收索引范围和唯一性，并限制为永久拒收状态。
     *
     * @param data 上游成功响应中的 data
     * @param batchSize 原发送批次的条数
     * @return 含批内索引和标准码的拒收记录
     * @throws IOException 回执不符合协议
     */
    private List<ClientLogReceipt.Rejection> readRejected(Object data, int batchSize) throws IOException {
        if (!(data instanceof JSONObject receipt) || !Integer.valueOf(batchSize).equals(receipt.get("received"))
                || !(receipt.get("rejected") instanceof List<?> entries)) throw new IOException("日志接收回执无效");
        boolean[] seen = new boolean[batchSize];
        var rejected = new ArrayList<ClientLogReceipt.Rejection>();
        for (Object entry : entries) {
            if (!(entry instanceof JSONObject item) || !(item.get("index") instanceof Integer index)
                    || index < 0 || index >= batchSize || seen[index] || !(item.get("code") instanceof String code)) {
                throw new IOException("日志拒收回执无效");
            }
            PlatformCode status = PlatformCode.find(code);
            if (status == null || !(status.httpStatus() == 400 || status.httpStatus() == 403 || status.httpStatus() == 409)) {
                throw new IOException("日志拒收回执缺少永久拒收状态");
            }
            seen[index] = true;
            rejected.add(new ClientLogReceipt.Rejection(index, code));
        }
        return rejected;
    }

    /**
     * 停止接收日志并限时等待排空。超过宽限时间后取消在途调用，分别统计失败批次和丢弃条目。
     */
    @Override
    public void close() {
        Thread closingWorker;
        long closingGeneration;
        synchronized (lifecycleLock) {
            if (lifecycleState == LifecycleState.STOPPED) return;
            closingWorker = worker;
            closingGeneration = generation;
            if (lifecycleState == LifecycleState.RUNNING) {
                lifecycleState = LifecycleState.CLOSING;
            }
            queue.offer(CLOSE_SIGNAL);
            if (Thread.currentThread() == closingWorker) return;
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SHUTDOWN_GRACE_MS);
        joinUntil(closingWorker, deadline);
        if (closingWorker != null && closingWorker.isAlive()) {
            Call call = null;
            synchronized (lifecycleLock) {
                if (generation == closingGeneration
                        && lifecycleState == LifecycleState.CLOSING) {
                    abortGeneration = closingGeneration;
                    if (activeCallGeneration == closingGeneration) {
                        call = activeCall;
                    }
                }
            }
            if (call != null) call.cancel();
            joinUntil(closingWorker, deadline + TimeUnit.MILLISECONDS.toNanos(SHUTDOWN_GRACE_MS));
        }
        synchronized (lifecycleLock) {
            if (generation == closingGeneration
                    && lifecycleState == LifecycleState.CLOSING
                    && closingWorker != null && closingWorker.isAlive()) {
                int queued = removePendingLogs();
                int active = activeBatchGeneration == closingGeneration ? activeBatchSize : 0;
                if (active > 0) {
                    recordFailedActiveBatch(closingGeneration);
                }
                if (queued > 0) recordDropped(queued);
                log.warn("HTTP log reporter shutdown deadline exceeded; activeLogs={}, droppedQueued={}",
                        active, queued);
            }
            if (generation == closingGeneration && worker == closingWorker
                    && (closingWorker == null || !closingWorker.isAlive())) {
                worker = null;
                if (lifecycleState == LifecycleState.CLOSING) {
                    lifecycleState = LifecycleState.STOPPED;
                }
            }
        }
    }

    /**
     * 按剩余宽限时间等待发送线程退出，等待被打断时恢复当前线程中断标记。
     *
     * @param thread 待退出的后台线程
     * @param deadline 以 System.nanoTime 计量的截止时刻
     */
    private void joinUntil(Thread thread, long deadline) {
        if (thread == null) return;
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) return;
        try {
            long millis = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining));
            thread.join(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 关闭超时时清空尚未发送的队列。
     *
     * @return 排除关闭信号后的实际日志条数
     */
    private int removePendingLogs() {
        int count = 0;
        RuleExecutionLog entry;
        while ((entry = queue.poll()) != null) {
            if (entry != CLOSE_SIGNAL) count++;
        }
        return count;
    }

    /**
     * 累计丢弃数量，首次及跨越整百时记录告警。
     *
     * @param count 本次丢弃条数
     */
    private void recordDropped(long count) {
        long dropped = droppedLogCount.addAndGet(count);
        if (dropped == count || dropped % 100 < count) {
            log.warn("HTTP log buffer is full or closed; dropped newest log, totalDropped={}", dropped);
        }
    }

    /**
     * 在关闭和发送线程之间对同一在途批次只统计一次失败。
     *
     * @param workerGeneration 待结算批次所属的线程代次
     */
    private void recordFailedActiveBatch(long workerGeneration) {
        synchronized (lifecycleLock) {
            if (activeBatchGeneration != workerGeneration) return;
            if (activeFailureAccounted) return;
            activeFailureAccounted = true;
            failedBatchCount.incrementAndGet();
            failedLogCount.addAndGet(activeBatchSize);
        }
    }

    /**
     * 标识关闭过程主动取消的 HTTP 日志上报，以便工作线程停止重试。
     */
    private static class ShutdownAbortException extends IOException {
        /**
         * 标识关闭过程主动中止的发送，使重试循环立即退出。
         */
        private ShutdownAbortException() {
            super("HTTP log reporter shutdown requested");
        }
    }
}
