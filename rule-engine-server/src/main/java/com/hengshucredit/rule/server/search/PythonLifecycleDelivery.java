package com.hengshucredit.rule.server.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.server.service.python.PythonRuntimeClient;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;

@Service
@ConditionalOnProperty(name = "rule-engine.search.enabled", havingValue = "true")
public class PythonLifecycleDelivery {
    private static final int LIMIT = 100;
    private final PythonRuntimeClient runtime;
    private final OperationalLogWriter writer;
    private final ObjectMapper json;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "python-lifecycle-delivery");
        thread.setDaemon(true);
        return thread;
    });
    private final int[] failuresByNode;
    private final long[] retryAfter;
    private final AtomicLongArray reportedDrops;
    private final LongAdder confirmed = new LongAdder();
    private final LongAdder failures = new LongAdder();
    private final LongAdder invalid = new LongAdder();

    public PythonLifecycleDelivery(PythonRuntimeClient runtime, OperationalLogWriter writer, ObjectMapper json) {
        this.runtime = runtime;
        this.writer = writer;
        this.json = json;
        failuresByNode = new int[runtime.lifecycleNodeCount()];
        retryAfter = new long[failuresByNode.length];
        reportedDrops = new AtomicLongArray(failuresByNode.length);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (failuresByNode.length > 0) worker.scheduleWithFixedDelay(this::poll, 1, 1, TimeUnit.SECONDS);
    }

    void poll() {
        for (int node = 0; node < failuresByNode.length && !Thread.currentThread().isInterrupted(); node++) {
            if (retryAfter[node] != 0 && System.nanoTime() - retryAfter[node] < 0) continue;
            try {
                if (!deliver(node)) throw new IllegalStateException("运维事件批次部分未确认");
                retryAfter[node] = 0;
                failuresByNode[node] = 0;
            } catch (RuntimeException | IOException unavailable) {
                // No remote response or body is copied to another log. The source node retains unacknowledged IDs.
                failures.increment();
                failuresByNode[node] = Math.min(6, failuresByNode[node] + 1);
                retryAfter[node] = System.nanoTime() + TimeUnit.SECONDS.toNanos(1L << failuresByNode[node]);
            }
        }
    }

    private boolean deliver(int node) throws IOException {
        JsonNode batch = json.readTree(runtime.readLifecycleEvents(node, LIMIT));
        String nodeId = batch.path("nodeId").textValue();
        JsonNode items = batch.path("events");
        if (!OperationalEvent.validNode(nodeId) || !items.isArray() || items.size() > LIMIT)
            throw new IllegalArgumentException("Runtime 事件批次无效");
        JsonNode dropped = batch.path("droppedSinceStart");
        if (dropped.isIntegralNumber() && dropped.canConvertToLong() && dropped.longValue() >= 0)
            reportedDrops.set(node, dropped.longValue());
        if (items.isEmpty()) return true;
        List<OperationalEvent> events = new ArrayList<>();
        var seen = new HashSet<String>();
        for (JsonNode item : items) {
            try {
                OperationalEvent event = OperationalEvent.python(nodeId, item);
                if (seen.add(event.eventId())) events.add(event);
            } catch (IllegalArgumentException malformed) {
                invalid.increment();
            }
        }
        if (events.isEmpty()) return false;
        List<Boolean> accepted = writer.write(events);
        if (accepted.size() != events.size()) return false;
        List<String> acknowledged = new ArrayList<>();
        for (int i = 0; i < events.size(); i++)
            if (Boolean.TRUE.equals(accepted.get(i))) acknowledged.add(events.get(i).eventId());
        if (!acknowledged.isEmpty())
            confirmed.add(runtime.acknowledgeLifecycleEvents(node, nodeId, acknowledged));
        return acknowledged.size() == items.size();
    }

    public Map<String, Long> metrics() {
        long dropped = 0;
        for (int i = 0; i < reportedDrops.length(); i++) dropped += reportedDrops.get(i);
        return Map.of("confirmed", confirmed.sum(), "failedBatches", failures.sum(),
                "invalidItems", invalid.sum(), "reportedDropsSinceRuntimeStart", dropped);
    }

    @PreDestroy
    public void close() { worker.shutdownNow(); }
}
