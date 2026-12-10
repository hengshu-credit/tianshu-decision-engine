package com.hengshucredit.rule.server.search;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.UnsynchronizedAppenderBase;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Pattern;
import org.springframework.asm.ClassReader;

/** Captures project logs alongside the normal appenders. Filesystem and ES work run on separate threads. */
public final class EngineDiagnosticLogs extends UnsynchronizedAppenderBase<ILoggingEvent> implements AutoCloseable {
    private record Capture(long at, String level, String logger, String message, String exceptionType, String trace) {}
    private static final Pattern CLASS = Pattern.compile("[a-zA-Z0-9_.$]{1,256}");
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9._:@-]{1,128}");
    private final ArrayBlockingQueue<Capture> queue = new ArrayBlockingQueue<>(2048);
    private final LongAdder overflow = new LongAdder(), storageErrors = new LongAdder(), sendErrors = new LongAdder();
    private final LongAdder confirmed = new LongAdder();
    private final AtomicBoolean closing = new AtomicBoolean();
    private final Logger logger;
    private final String node;
    private final EngineLogJournal journal;
    private final ScheduledExecutorService disk = executor("engine-log-spool");
    private final ScheduledExecutorService es = executor("engine-log-ship");
    private volatile OperationalLogWriter destination;
    private volatile List<EngineLogJournal.Entry> waiting = List.of();
    private long retryAfter;
    private int consecutiveFailures;

    EngineDiagnosticLogs(LoggerContext context, Path directory, String instanceId) {
        logger = context.getLogger("com.hengshucredit.rule");
        String fallback = System.getenv().getOrDefault("HOSTNAME", ManagementFactory.getRuntimeMXBean().getName());
        String candidate = instanceId == null || instanceId.isBlank() ? fallback : instanceId;
        node = ID.matcher(candidate).matches() ? candidate : UUID.randomUUID().toString();
        journal = new EngineLogJournal(directory);
        setContext(context);
        setName("TIANSHU_ENGINE_OPERATIONS");
    }

    private static ScheduledExecutorService executor(String name) {
        return Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        });
    }

    void attach() {
        start();
        logger.addAppender(this);
        disk.scheduleWithFixedDelay(this::persist, 0, 200, TimeUnit.MILLISECONDS);
        es.scheduleWithFixedDelay(this::ship, 0, 1, TimeUnit.SECONDS);
    }

    void ready(OperationalLogWriter writer) { destination = writer; }

    @Override protected void append(ILoggingEvent event) {
        String name = event.getLoggerName();
        if (event.getLevel() == null || event.getLevel() == Level.OFF || event.getLevel().toInt() == Level.ALL_INT
                || name == null || !CLASS.matcher(name).matches()) return;
        String text = event.getMessage();
        String exception = event.getThrowableProxy() == null ? null : event.getThrowableProxy().getClassName();
        String trace = RuntimeContextBridge.currentTraceIdIfPresent();
        offer(new Capture(event.getTimeStamp(), event.getLevel().toString(), name,
                text != null && text.length() <= 512 ? text : null,
                exception != null && CLASS.matcher(exception).matches() ? exception : null,
                trace != null && ID.matcher(trace).matches() ? trace : null));
    }

    void lifecycle(String message, String level) {
        offer(new Capture(System.currentTimeMillis(), level, EngineDiagnosticLogs.class.getName(), message, null, null));
    }

    static final String START = "引擎正在启动", READY = "引擎已就绪", STOP = "引擎正在关闭", FAILED = "引擎启动失败";

    private void offer(Capture item) {
        if (!queue.offer(item)) overflow.increment();
    }

    // Looking up literal templates also excludes concatenated business input, raw exception messages
    // and dynamically generated SQL. Never render the argument array, MDC or stack trace here.
    private static final LoadingCache<String, Set<String>> TEMPLATES = Caffeine.newBuilder()
            .maximumSize(512).build(EngineDiagnosticLogs::classStrings);

    private static Set<String> classStrings(String name) {
        if (!name.startsWith("com.hengshucredit.rule.")) return Set.of();
        try (var input = EngineDiagnosticLogs.class.getResourceAsStream("/" + name.replace('.', '/') + ".class")) {
            if (input == null) return Set.of();
            var reader = new ClassReader(input);
            char[] buffer = new char[reader.getMaxStringLength()];
            Set<String> values = new HashSet<>();
            for (int i = 1; i < reader.getItemCount(); i++) {
                int offset = reader.getItem(i);
                if (offset > 0 && reader.readByte(offset - 1) == 8) { // JVM CONSTANT_String
                    String value = (String) reader.readConst(i, buffer);
                    if (value.length() <= 512) values.add(value);
                }
            }
            return values;
        } catch (IOException | RuntimeException unreadable) {
            return Set.of();
        }
    }

    private void persist() {
        try {
            for (int i = 0; i < 8; i++) {
                if (waiting.isEmpty()) {
                    List<Capture> raw = new ArrayList<>();
                    queue.drainTo(raw, EngineLogJournal.BATCH);
                    if (raw.isEmpty()) return;
                    waiting = raw.stream().map(c -> new EngineLogJournal.Entry(UUID.randomUUID(), c.at(), node,
                            c.level(), c.logger(), c.message() != null && TEMPLATES.get(c.logger()).contains(c.message())
                                    ? c.message() : null, c.exceptionType(), c.trace())).toList();
                }
                if (!journal.append(waiting)) return;
                waiting = List.of();
            }
        } catch (IOException | RuntimeException failure) {
            storageErrors.increment();
        }
    }

    private void ship() {
        OperationalLogWriter writer = destination;
        if (writer == null || (retryAfter != 0 && System.nanoTime() - retryAfter < 0)) return;
        try {
            for (int i = 0; i < 8; i++) {
                var delivery = journal.deliver(writer::write);
                confirmed.add(delivery.confirmed());
                if (delivery.attempted() != delivery.confirmed()) {
                    retry();
                    return;
                }
                if (delivery.attempted() == 0) break;
                consecutiveFailures = 0;
                retryAfter = 0;
            }
        } catch (IOException | RuntimeException failure) {
            retry();
        }
    }

    private void retry() {
        sendErrors.increment();
        consecutiveFailures = Math.min(6, consecutiveFailures + 1);
        retryAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(1L << (consecutiveFailures - 1));
    }

    public Map<String, Object> metrics() {
        return Map.of("buffered", queue.size() + waiting.size(), "diskBatches", journal.pendingBatches(),
                "overflow", overflow.sum(), "storageErrors", storageErrors.sum(),
                "deliveryErrors", sendErrors.sum(), "confirmed", confirmed.sum());
    }

    @Override public void close() {
        if (!closing.compareAndSet(false, true)) return;
        logger.detachAppender(this);
        stop();
        es.shutdownNow();
        // Persist shutdown diagnostics without waiting for an unavailable ES endpoint.
        disk.execute(() -> {
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500);
            do {
                persist();
                if (waiting.isEmpty() && queue.isEmpty()) return;
                try { Thread.sleep(20); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            } while (System.nanoTime() - until < 0);
            int remaining = waiting.size() + queue.size();
            overflow.add(remaining);
            System.err.println("停止时尚未落盘的引擎运维日志数：" + remaining);
        });
        disk.shutdown();
        try { disk.awaitTermination(2, TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
