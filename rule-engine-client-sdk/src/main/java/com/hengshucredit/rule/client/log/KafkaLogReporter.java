package com.hengshucredit.rule.client.log;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.client.RuleEngineClientConfig;
import com.hengshucredit.rule.client.auth.ClientAuthConfig;
import com.hengshucredit.rule.client.auth.ClientRequestAuthenticator;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Kafka 发送和确认均不占用规则执行线程；HTTP 补报沿用有界队列和项目鉴权。 */
public class KafkaLogReporter implements ExecutionLogReporter {

    public static final String PROJECT_ID_HEADER = "X-Rule-Project-Id";
    private static final Logger log = LoggerFactory.getLogger(KafkaLogReporter.class);
    private static final long SHUTDOWN_GRACE_MS = 500L;

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final String topic;
    private final byte[] projectId;
    private final int capacity;
    private final HttpLogReporter httpFallback;
    private final ThreadPoolExecutor sender;
    private final Object lifecycleLock = new Object();
    // 包括等待发送和等待 broker 确认的日志，总量受同一个容量限制。
    private final Set<Delivery> pending = new LinkedHashSet<>();
    private final AtomicLong successCount = new AtomicLong();
    private final AtomicLong failureCount = new AtomicLong();
    private final AtomicLong fallbackAttemptCount = new AtomicLong();
    private final AtomicLong droppedLogCount = new AtomicLong();
    private boolean closed;

    /**
     * 为指定项目初始化单线程 Kafka 发送器，排队和等待确认的日志共享容量限制。
     *
     * @param kafkaTemplate 发送消息并返回异步确认的模板
     * @param config 项目 ID、主题、容量和 HTTP 补报配置
     * @throws IllegalArgumentException 必需配置无效或补报凭据不全
     */
    public KafkaLogReporter(KafkaTemplate<String, String> kafkaTemplate, RuleEngineClientConfig config) {
        if (kafkaTemplate == null) throw new IllegalArgumentException("KafkaTemplate is required");
        if (config.getProjectId() <= 0) throw new IllegalArgumentException("Kafka 日志上报必须配置真实 project-id");
        if (!hasText(config.getKafkaLogTopic())) throw new IllegalArgumentException("kafka-log-topic 不能为空");
        if (config.getLogBufferSize() <= 0) throw new IllegalArgumentException("log-buffer-size 必须大于 0");
        this.kafkaTemplate = kafkaTemplate;
        this.topic = config.getKafkaLogTopic();
        this.projectId = Long.toString(config.getProjectId()).getBytes(StandardCharsets.UTF_8);
        this.capacity = config.getLogBufferSize();
        this.httpFallback = createHttpFallback(config);
        this.sender = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity), task -> {
                    Thread thread = new Thread(task, "rule-client-kafka-log-reporter");
                    thread.setDaemon(true);
                    return thread;
                });
    }

    /**
     * 按开关创建带项目认证的 HTTP 补报通道，优先采用显式认证配置。
     *
     * @param config 上游地址、凭据及日志缓冲参数
     * @return 已启动的 HTTP 上报器，关闭补报时为 null
     */
    private static HttpLogReporter createHttpFallback(RuleEngineClientConfig config) {
        if (!config.isKafkaHttpFallbackEnabled()) return null;
        ClientAuthConfig auth = config.getAuthConfig();
        if (auth == null && hasText(config.getToken())) auth = ClientAuthConfig.legacyToken(config.getToken());
        if (!validAuth(auth)) {
            throw new IllegalArgumentException("Kafka HTTP 补报必须配置完整项目鉴权；"
                    + "如不需要补报，请显式关闭 kafka-http-fallback-enabled");
        }
        if (!hasText(config.getServerUrl())) throw new IllegalArgumentException("HTTP 补报需要 server-url");
        return new HttpLogReporter(config.getServerUrl(), config.getHttpTimeoutMs(),
                new ClientRequestAuthenticator(config.getServerUrl(), config.getHttpTimeoutMs(), auth),
                config.getLogBufferSize(), config.getLogBatchSize(), config.getLogFlushIntervalMs());
    }

    /**
     * 按认证方式检查 HTTP 补报所需的项目凭据是否齐全。
     *
     * @param auth 待用于补报的认证配置
     * @return 支持该项目认证方式且必要字段完整时为 true
     */
    private static boolean validAuth(ClientAuthConfig auth) {
        if (auth == null || !hasText(auth.getAuthType())) return false;
        return switch (auth.getAuthType().toUpperCase(Locale.ROOT)) {
            case ClientAuthConfig.LEGACY_TOKEN -> hasText(auth.getLegacyToken());
            case ClientAuthConfig.BASIC -> hasText(auth.getUsername()) && hasText(auth.getPassword());
            case ClientAuthConfig.API_KEY -> hasText(auth.getApiKey()) && hasText(auth.getApiKeyParameterName())
                    && ("HEADER".equalsIgnoreCase(auth.getApiKeyPlacement())
                    || "QUERY".equalsIgnoreCase(auth.getApiKeyPlacement()));
            case ClientAuthConfig.HMAC_SHA256 -> hasText(auth.getAccessKey()) && hasText(auth.getHmacSecret());
            default -> false;
        };
    }

    /**
     * 检查主题、凭据或追踪号是否有实际内容。
     *
     * @param value 待检查的文本
     * @return 非 null 且非空白时为 true
     */
    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * 将带追踪号的日志异步交给 Kafka 线程，容量耗尽时按失败策略处理。
     *
     * @param logs 待提交的执行日志，缺少追踪号的记录会丢弃
     */
    @Override
    public void report(List<RuleExecutionLog> logs) {
        if (logs == null) return;
        for (RuleExecutionLog entry : logs) {
            if (entry == null) continue;
            synchronized (lifecycleLock) {
                if (closed || !hasText(entry.getTraceId())) {
                    droppedLogCount.incrementAndGet();
                    log.warn("Kafka execution log rejected: reporter closed or traceId missing");
                    continue;
                }
                if (pending.size() >= capacity) {
                    failed(entry, "Kafka log buffer is full");
                    continue;
                }
                Delivery delivery = new Delivery(entry);
                pending.add(delivery);
                try {
                    sender.execute(() -> send(delivery));
                } catch (RuntimeException error) {
                    complete(delivery, error);
                }
            }
        }
    }

    /**
     * 在发送线程中以追踪号为消息键写入项目 ID 请求头，并注册确认回调。
     *
     * @param delivery 尚待确认的单条日志
     */
    private void send(Delivery delivery) {
        synchronized (lifecycleLock) {
            if (!pending.contains(delivery)) return;
        }
        try {
            ProducerRecord<String, String> record = new ProducerRecord<>(topic,
                    delivery.entry.getTraceId(), JSON.toJSONString(delivery.entry));
            record.headers().add(PROJECT_ID_HEADER, projectId.clone());
            kafkaTemplate.send(record).whenComplete((result, error) -> complete(delivery, error));
        } catch (Exception error) {
            complete(delivery, error);
        }
    }

    /**
     * 统一处理发送异常和异步确认，移除待确认项后通知关闭线程，忽略已结算的迟到回调。
     *
     * @param delivery 回调关联的投递对象
     * @param error 发送异常，成功确认时为 null
     */
    private void complete(Delivery delivery, Throwable error) {
        synchronized (lifecycleLock) {
            // 关闭时已经补报的未知结果，后续回调不重复计数或补报。
            if (!pending.remove(delivery)) return;
            if (error == null) successCount.incrementAndGet();
            else failed(delivery.entry, error.getMessage());
            lifecycleLock.notifyAll();
        }
    }

    /**
     * 累计 Kafka 失败次数并尝试 HTTP 补报，未开启补报时累计丢弃数。
     *
     * @param entry 未获确认的日志
     * @param reason 发送失败或容量不足的原因
     */
    private void failed(RuleExecutionLog entry, String reason) {
        long failures = failureCount.incrementAndGet();
        if (httpFallback != null) {
            fallbackAttemptCount.incrementAndGet();
            httpFallback.report(Collections.singletonList(entry));
        } else {
            droppedLogCount.incrementAndGet();
        }
        if (failures == 1 || failures % 100 == 0) {
            log.warn("Kafka execution log delivery failed; totalFailures={}, httpFallback={}, error={}",
                    failures, httpFallback != null, reason);
        }
    }

    /**
     * 统计代理已确认的 Kafka 消息。
     *
     * @return 累计成功确认条数
     */
    public long getSuccessCount() { return successCount.get(); }
    /**
     * 统计容量不足、发送失败和关闭时仍未确认的投递。
     *
     * @return 累计 Kafka 失败条数
     */
    public long getFailureCount() { return failureCount.get(); }
    /**
     * 表示提交 HTTP 队列的次数，不代表 HTTP 服务端已经接收。
     *
     * @return 尝试交给 HTTP 通道的累计条数
     */
    public long getFallbackAttemptCount() { return fallbackAttemptCount.get(); }
    /**
     * 查询通过备用 HTTP 通道成功补报的数量。
     *
     * @return HTTP 确认接收的累计条数，未启用时为零
     */
    public long getFallbackSuccessCount() { return httpFallback == null ? 0 : httpFallback.getReportedLogCount(); }
    /**
     * 查询补报过程中发送失败或被拒收的数量。
     *
     * @return HTTP 失败日志条数，未启用时为零
     */
    public long getFallbackFailedLogCount() { return httpFallback == null ? 0 : httpFallback.getFailedLogCount(); }
    /**
     * 汇总 Kafka 直接丢弃和 HTTP 补报队列丢弃。
     *
     * @return 两个通道累计丢弃条数之和
     */
    public long getDroppedLogCount() {
        return droppedLogCount.get() + (httpFallback == null ? 0 : httpFallback.getDroppedLogCount());
    }
    /**
     * 在生命周期锁内读取当前缓冲占用。
     *
     * @return 等待发送与等待代理确认的日志总数
     */
    public int getPendingLogCount() {
        synchronized (lifecycleLock) { return pending.size(); }
    }

    /**
     * 停止接收并限时等待确认。未确认项按失败策略处理完毕后再关闭 HTTP 补报通道。
     */
    @Override
    public void close() {
        boolean interrupted = false;
        synchronized (lifecycleLock) {
            if (closed) return;
            closed = true;
            sender.shutdown();
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SHUTDOWN_GRACE_MS);
            while (!pending.isEmpty()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                try {
                    TimeUnit.NANOSECONDS.timedWait(lifecycleLock, remaining);
                } catch (InterruptedException error) {
                    interrupted = true;
                    break;
                }
            }
            sender.shutdownNow();
            for (Delivery delivery : List.copyOf(pending)) {
                complete(delivery, new IllegalStateException("Kafka delivery unconfirmed at shutdown"));
            }
        }
        // sender 不再能提交补报后，再让 HTTP reporter 有界排空并关闭。
        if (httpFallback != null) httpFallback.close();
        if (interrupted) Thread.currentThread().interrupt();
    }

    /**
     * 单次 Kafka 日志投递的跟踪对象，用对象身份区分多次提交并避免关闭后迟到回调重复计数。
     */
    private static class Delivery {
        private final RuleExecutionLog entry;

        /**
         * 为一次提交创建独立的回调身份，避免相同日志的多次提交相互抵消。
         *
         * @param entry 本次投递的执行记录
         */
        private Delivery(RuleExecutionLog entry) {
            this.entry = entry;
        }
    }
}
