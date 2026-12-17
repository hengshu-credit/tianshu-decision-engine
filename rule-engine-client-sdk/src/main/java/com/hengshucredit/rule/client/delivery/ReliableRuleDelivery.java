package com.hengshucredit.rule.client.delivery;

import com.alibaba.fastjson.JSONObject;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.hengshucredit.rule.client.auth.ClientAuthConfig;
import com.hengshucredit.rule.client.auth.ClientRequestAuthenticator;
import com.hengshucredit.rule.client.auth.ProjectClientAuthenticationException;
import com.hengshucredit.rule.client.http.RuleHttpException;
import com.hengshucredit.rule.client.sync.HttpSyncClient;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.model.RuleExecutionRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 先在本机加密保存订单，再由后台线程在限定时间内向上游投递或查询。启动时无需连接 Redis 或调用上游。
 */
public final class ReliableRuleDelivery implements AutoCloseable {
    /**
     * 调用方据此区分本地受理、已完成和待人工核实的订单，查询时继续使用原订单号。
     *
     * @param orderKey 原始幂等键
     * @param ruleCode 受理的规则编码
     * @param status 本地处理状态
     * @param traceId 上游执行追踪号，可为空
     * @param deadlineEpochMs 自动处理截止时间，单位为纪元毫秒
     * @param attempts 已开始的尝试次数
     * @param detail 状态说明或失败原因
     * @param result 核验通过的业务结果，其余状态为空
     */
    public record Receipt(String orderKey, String ruleCode, String status, String traceId, long deadlineEpochMs,
                          int attempts, String detail, JsonNode result) { }

    private static final Logger log = LoggerFactory.getLogger(ReliableRuleDelivery.class);
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final HttpSyncClient http;
    private final DeliveryStore store;
    private final Clock clock;
    private final long windowMs;
    private final ScheduledExecutorService worker;

    /**
     * 打开加密本地库并启动单线程投递任务。受理时无需上游在线，使用结束后调用 close。
     *
     * @param serverUrl 规则服务根地址
     * @param auth 上游身份凭据
     * @param callerScope 与订单库绑定的稳定调用身份
     * @param directory 订单文件目录
     * @param storageKey 独立的 32 字节存储密钥
     * @param maxAge 从受理起算的自动处理期限，最长七天
     * @param httpTimeoutMs 单次请求超时，1 至 10000 毫秒
     */
    public ReliableRuleDelivery(String serverUrl, ClientAuthConfig auth, String callerScope, Path directory,
                                byte[] storageKey, Duration maxAge, int httpTimeoutMs) {
        this(serverUrl, auth, callerScope, directory, storageKey, maxAge, httpTimeoutMs, Clock.systemUTC(), true);
    }

    /**
     * 初始化投递器并允许注入时钟及手动调度，以复现超期和重启场景。
     *
     * @param serverUrl 规则服务根地址
     * @param auth 上游身份凭据
     * @param callerScope 与订单库绑定的稳定调用身份
     * @param directory 订单文件目录
     * @param storageKey 独立的 32 字节存储密钥
     * @param maxAge 自动处理期限
     * @param httpTimeoutMs 请求超时毫秒数
     * @param clock 用于截止时间和重试计算的时钟
     * @param start 是否立即启动后台轮询
     */
    ReliableRuleDelivery(String serverUrl, ClientAuthConfig auth, String callerScope, Path directory, byte[] storageKey,
                         Duration maxAge, int httpTimeoutMs, Clock clock, boolean start) {
        if (callerScope == null || callerScope.isBlank()) throw new IllegalArgumentException("必须配置稳定的上游调用身份");
        if (httpTimeoutMs <= 0 || httpTimeoutMs > 10_000) throw new IllegalArgumentException("投递 HTTP 超时须在 1 至 10000 毫秒内");
        windowMs = maxAge.toMillis();
        if (windowMs <= 0 || windowMs > Duration.ofDays(7).toMillis()) throw new IllegalArgumentException("投递总期限须大于零且不超过七天");
        this.clock = clock;
        http = new HttpSyncClient(serverUrl, httpTimeoutMs, new ClientRequestAuthenticator(serverUrl, httpTimeoutMs, auth));
        store = new DeliveryStore(directory, storageKey, serverUrl + "\n" + callerScope);
        worker = Executors.newSingleThreadScheduledExecutor(action -> {
            Thread thread = new Thread(action, "rule-order-delivery");
            thread.setDaemon(true);
            return thread;
        });
        if (start) worker.scheduleWithFixedDelay(this::drain, 0, 250, TimeUnit.MILLISECONDS);
    }

    /**
     * 校验并按键排序序列化请求，先在本地持久受理，再由后台投递。重试时沿用同一订单号。
     *
     * @param orderKey 调用方生成的稳定幂等键
     * @param ruleCode 原始规则编码
     * @param body 符合规则执行契约的请求体
     * @return 新订单或原订单当前的回执，受理后可能仍在排队
     * @throws IllegalArgumentException 订单号、规则编码或请求内容无效
     * @throws PlatformException 幂等键冲突或受理状态无法确认
     */
    public Receipt submit(String orderKey, String ruleCode, Map<String, Object> body) {
        validateKey(orderKey);
        if (ruleCode == null || ruleCode.isBlank() || ruleCode.equals(".") || ruleCode.equals("..")
                || ruleCode.contains("/") || ruleCode.contains("\\")) throw new IllegalArgumentException("规则编码无效");
        RuleExecutionRequest.fromBody(body);
        String canonical;
        try { canonical = JSON.writeValueAsString(body); }
        catch (IOException error) { throw new IllegalArgumentException("订单请求须可序列化为 JSON"); }
        long now = clock.millis();
        return receipt(store.accept(orderKey, ruleCode, canonical, now, now + windowMs));
    }

    /**
     * 按受理时的订单号读取本地回执，查询本身不发起上游执行。
     *
     * @param orderKey 原始幂等键
     * @return 包含本地处理进度或已核实结果的回执
     * @throws PlatformException 订单不存在或本地存储不可用
     */
    public Receipt get(String orderKey) {
        validateKey(orderKey);
        DeliveryStore.Row row = store.get(orderKey, clock.millis());
        if (row == null) throw new PlatformException(PlatformCode.RESOURCE_NOT_FOUND, "本地未找到该订单");
        return receipt(row);
    }

    /**
     * 确认订单号可直接用作公开查询接口的单段路径。
     *
     * @param key 长度不超过 128 且以字母或数字开头的订单号
     * @throws IllegalArgumentException 订单号不符合允许的字符或长度限制
     */
    private static void validateKey(String key) {
        // The public runtime also accepts this key as one URL path segment.
        if (key == null || !key.matches("[a-zA-Z0-9][a-zA-Z0-9._~-]{0,127}")) {
            throw new IllegalArgumentException("订单号须以字母或数字开头，限 128 位，可含 . _ ~ -");
        }
    }

    /**
     * 交付成功结果前核对摘要、追踪号、成功标志和结果字段，损坏记录转入待核实状态。
     *
     * @param row 从本地订单库读取的快照
     * @return 仅在核对通过后含有结果的回执
     */
    private Receipt receipt(DeliveryStore.Row row) {
        JsonNode result = null;
        if ("SUCCEEDED".equals(row.phase())) {
            if (row.verifiedResult()) {
                try { result = JSON.readTree(row.result()); }
                catch (JsonProcessingException damagedJson) { result = null; }
            }
            if (result == null || !result.isObject() || !result.has("result") || !result.path("success").isBoolean()
                    || !result.path("success").booleanValue() || !Objects.equals(row.traceId(), result.path("traceId").textValue())) {
                row = store.quarantineResult(row.orderKey());
                result = null;
            }
        }
        return new Receipt(row.orderKey(), row.ruleCode(), row.phase(), row.traceId(), row.deadline(), row.attempts(), row.detail(), result);
    }

    /**
     * 定时消费已经到期的任务，队列暂空或关闭时结束本轮，存储异常留待下轮重试。
     */
    private void drain() {
        try {
            while (!worker.isShutdown() && processNext()) { /* process due orders in scheduled order */ }
        } catch (RuntimeException failure) {
            log.error("客户端订单库读写失败，后台投递将重试");
        }
    }

    /**
     * 处理一笔到期订单，按当前阶段提交、轮询状态或读取结果，并记录后续动作。
     *
     * @return 本轮已取出并尝试处理订单时为 true
     */
    boolean processNext() {
        var row = store.next(clock.millis());
        if (row == null) return false;
        try {
            if ("QUEUED".equals(row.phase())) {
                success(row, http.submitOrder(row.ruleCode(), row.orderKey(), row.body()));
            } else if ("FETCHING_RESULT".equals(row.phase())) {
                success(row, http.readOrder(row.traceId(), true));
            } else {
                JSONObject data = http.readOrder(row.traceId(), false);
                if (!Objects.equals(row.traceId(), data.getString("traceId"))) {
                    stop(row, "REVIEW", "状态回执追踪号不一致");
                } else {
                    switch (Objects.toString(data.get("pollingDisposition"), "")) {
                        case "PENDING" -> later(row, "POLLING", row.traceId(), data.getString("status"), 0);
                        case "SUCCEEDED" -> store.finish(row, "FETCHING_RESULT", row.traceId(), null, null, clock.millis());
                        case "FAILED" -> stop(row, "FAILED", data.getString("status"));
                        default -> stop(row, "REVIEW", "上游执行状态需核实：" + data.getString("status"));
                    }
                }
            }
        } catch (RuleHttpException error) {
            handleHttpFailure(row, error);
        } catch (ProjectClientAuthenticationException error) {
            // Token acquisition failed before this business request could be sent.
            store.unsentOnFirstAttempt(row);
            if (error.platformStatus().httpStatus() >= 500) later(row, row.phase(), row.traceId(), "上游认证服务暂不可用", 0);
            else stop(row, row.firstSend() == null && row.traceId() == null ? "FAILED" : "REVIEW", error.platformStatus().message());
        } catch (IOException error) {
            if (error instanceof HttpSyncClient.OrderNotSentException) store.unsentOnFirstAttempt(row);
            later(row, row.phase(), row.traceId(), "上游暂时不可达或回执未确认（" + error.getClass().getSimpleName() + "）", 0);
        }
        return true;
    }

    /**
     * 按平台状态、追踪号和轮询指示决定重试或结束，回执矛盾时停止自动处理。
     *
     * @param row 发起请求前的订单状态
     * @param error 上游非成功响应及重试提示
     */
    private void handleHttpFailure(DeliveryStore.Row row, RuleHttpException error) {
        PlatformCode code = error.platformStatus();
        String trace = error.getTraceId();
        if ("REVIEW".equals(error.getExecutionStatus()) || row.traceId() != null && trace != null && !row.traceId().equals(trace)) {
            stop(row, "REVIEW", "上游回执需按原订单核实");
        } else if (code == PlatformCode.IDEMPOTENCY_CONFLICT) {
            stop(row, "FAILED", code.message());
        } else if (error.getPollingDisposition() != null) {
            String disposition = error.getPollingDisposition();
            if (!validTrace(trace) || row.traceId() != null && !row.traceId().equals(trace)) {
                stop(row, "REVIEW", "上游回执追踪号不一致");
            } else if ("PENDING".equals(disposition)) {
                later(row, "POLLING", trace, code.message(), delayHint(error));
            } else {
                store.finish(row, "FAILED".equals(disposition) ? "FAILED" : "REVIEW",
                        trace, code.message(), null, Long.MAX_VALUE);
            }
        } else if ("QUEUED".equals(row.phase()) && validTrace(trace)) {
            later(row, "POLLING", trace, code.message(), delayHint(error));
        } else if (error.getHttpStatus() >= 500 || error.getHttpStatus() == 429
                || code == PlatformCode.RESULT_PENDING || code == PlatformCode.EXECUTION_IN_PROGRESS) {
            later(row, row.phase(), row.traceId(), code.message(), delayHint(error));
        } else if (code == PlatformCode.UPSTREAM_RESPONSE_INVALID) {
            stop(row, "REVIEW", "上游回执协议无效，请核实订单");
        } else {
            stop(row, row.firstSend() == null && row.traceId() == null ? "FAILED" : "REVIEW", code.message());
        }
    }

    /**
     * 为下一次调度提取上游等待建议。
     *
     * @param error 包含重试信息的上游异常
     * @return 建议等待的毫秒数，未提供时为零
     */
    private long delayHint(RuleHttpException error) {
        return error.getRetryAfterMs() == null ? 0 : error.getRetryAfterMs();
    }

    /**
     * 在拼接状态或结果查询路径前检查追踪号。
     *
     * @param trace 上游返回的追踪号
     * @return 非空、非点目录且不含路径分隔符时为 true
     */
    private static boolean validTrace(String trace) {
        return trace != null && !trace.isBlank() && !trace.equals(".") && !trace.equals("..")
                && !trace.contains("/") && !trace.contains("\\");
    }

    /**
     * 核对追踪号和各项成功标志后保存完整结果。允许显式空结果，缺少字段或状态矛盾时转待核实。
     *
     * @param row 提交或取结果时的订单快照
     * @param data 上游响应中的业务数据
     */
    private void success(DeliveryStore.Row row, JSONObject data) {
        if (!(data.get("traceId") instanceof String trace) || !validTrace(trace)
                || row.traceId() != null && !row.traceId().equals(trace)) {
            stop(row, "REVIEW", "结果回执缺少匹配的追踪号");
            return;
        }
        Object platformCode = data.get("platformCode");
        if (!Boolean.TRUE.equals(data.get("success")) || !data.containsKey("result")
                || !consistentSuccess(data.get("executionStatus")) || !consistentSuccess(data.get("status"))
                || data.get("pollingDisposition") != null && !"SUCCEEDED".equals(data.get("pollingDisposition"))
                || platformCode != null && !PlatformCode.SUCCESS.code().equals(platformCode)) {
            store.finish(row, "REVIEW", trace, "结果回执缺少业务结果或成功状态不一致，请按追踪号核实", null, Long.MAX_VALUE);
            return;
        }
        try {
            store.finish(row, "SUCCEEDED", trace, null, JSON.writeValueAsString(data), Long.MAX_VALUE);
        } catch (JsonProcessingException failure) {
            store.finish(row, "REVIEW", trace, "上游结果无法序列化，请按追踪号核实", null, Long.MAX_VALUE);
        }
    }

    /**
     * 检查可选状态字段与已声明的成功结果是否相容。
     *
     * @param status 执行状态或订单状态
     * @return 未提供状态或值为 SUCCESS、SUCCEEDED 时为 true
     */
    private static boolean consistentSuccess(Object status) {
        return status == null || "SUCCESS".equals(status) || "SUCCEEDED".equals(status);
    }

    /**
     * 保留已知追踪号并终止自动处理。
     *
     * @param row 待结束的订单
     * @param phase 失败或待核实状态
     * @param detail 停止原因
     */
    private void stop(DeliveryStore.Row row, String phase, String detail) {
        store.finish(row, phase, row.traceId(), detail, null, Long.MAX_VALUE);
    }

    /**
     * 比较指数退避与上游建议，按较长的等待时间安排下次尝试，最晚到订单截止时刻。
     *
     * @param row 保留尝试次数和期限的订单
     * @param phase 下次应处理的阶段
     * @param trace 已确认的追踪号，可为空
     * @param detail 本次尝试的状态说明
     * @param hinted 上游建议等待毫秒数，缺省传零
     */
    private void later(DeliveryStore.Row row, String phase, String trace, String detail, long hinted) {
        long backoff = Math.min(60_000, 1000L << Math.min(6, row.attempts()));
        long delay = Math.max(backoff, Math.min(windowMs, hinted));
        store.finish(row, phase, trace, detail, null, Math.min(row.deadline(), clock.millis() + delay));
    }

    /**
     * 中断后台任务并最多等待 21 秒，然后关闭本地订单库。
     */
    @Override public void close() {
        worker.shutdownNow();
        try { worker.awaitTermination(21, TimeUnit.SECONDS); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        store.close();
    }
}
