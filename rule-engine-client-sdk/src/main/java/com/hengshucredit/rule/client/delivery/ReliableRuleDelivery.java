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

/** Encrypted local acceptance and bounded delivery to the server order endpoint. No Redis or upstream startup call. */
public final class ReliableRuleDelivery implements AutoCloseable {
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

    public ReliableRuleDelivery(String serverUrl, ClientAuthConfig auth, String callerScope, Path directory,
                                byte[] storageKey, Duration maxAge, int httpTimeoutMs) {
        this(serverUrl, auth, callerScope, directory, storageKey, maxAge, httpTimeoutMs, Clock.systemUTC(), true);
    }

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

    public Receipt get(String orderKey) {
        validateKey(orderKey);
        DeliveryStore.Row row = store.get(orderKey, clock.millis());
        if (row == null) throw new PlatformException(PlatformCode.RESOURCE_NOT_FOUND, "本地未找到该订单");
        return receipt(row);
    }

    private static void validateKey(String key) {
        // The public runtime also accepts this key as one URL path segment.
        if (key == null || !key.matches("[a-zA-Z0-9][a-zA-Z0-9._~-]{0,127}")) {
            throw new IllegalArgumentException("订单号须以字母或数字开头，限 128 位，可含 . _ ~ -");
        }
    }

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

    private void drain() {
        try {
            while (!worker.isShutdown() && processNext()) { /* process due orders in scheduled order */ }
        } catch (RuntimeException failure) {
            log.error("客户端订单库读写失败，后台投递将重试");
        }
    }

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

    private long delayHint(RuleHttpException error) {
        return error.getRetryAfterMs() == null ? 0 : error.getRetryAfterMs();
    }

    private static boolean validTrace(String trace) {
        return trace != null && !trace.isBlank() && !trace.equals(".") && !trace.equals("..")
                && !trace.contains("/") && !trace.contains("\\");
    }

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

    private static boolean consistentSuccess(Object status) {
        return status == null || "SUCCESS".equals(status) || "SUCCEEDED".equals(status);
    }

    private void stop(DeliveryStore.Row row, String phase, String detail) {
        store.finish(row, phase, row.traceId(), detail, null, Long.MAX_VALUE);
    }

    private void later(DeliveryStore.Row row, String phase, String trace, String detail, long hinted) {
        long backoff = Math.min(60_000, 1000L << Math.min(6, row.attempts()));
        long delay = Math.max(backoff, Math.min(windowMs, hinted));
        store.finish(row, phase, trace, detail, null, Math.min(row.deadline(), clock.millis() + delay));
    }

    @Override public void close() {
        worker.shutdownNow();
        try { worker.awaitTermination(21, TimeUnit.SECONDS); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        store.close();
    }
}
