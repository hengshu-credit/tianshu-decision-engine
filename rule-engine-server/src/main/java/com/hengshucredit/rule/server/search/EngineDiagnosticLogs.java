package com.hengshucredit.rule.server.search;

import com.hengshucredit.rule.core.trace.ServiceTrace;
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

/**
 * 在常规日志之外采集引擎诊断信息，将本地持久化与 Elasticsearch 发送分开调度，避免阻塞业务日志线程。
 */
public final class EngineDiagnosticLogs extends UnsynchronizedAppenderBase<ILoggingEvent> implements AutoCloseable {
    /**
     * 日志线程送入缓冲队列的最小信息，持久化前还会核对消息是否为代码常量。
     *
     * @param at 事件发生的纪元毫秒数
     * @param level 日志级别
     * @param logger 记录器类名
     * @param message 未格式化且长度受限的候选消息
     * @param exceptionType 异常类名，可为空
     * @param trace 关联的执行追踪号，可为空
     */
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

    /**
     * 为引擎日志创建本机采集器，选择可用节点标识并初始化磁盘队列。
     *
     * @param context Logback 上下文
     * @param directory 持久化运维日志批次的目录
     * @param instanceId 显式配置的实例标识
     */
    EngineDiagnosticLogs(LoggerContext context, Path directory, String instanceId) {
        logger = context.getLogger("com.hengshucredit.rule");
        String fallback = System.getenv().getOrDefault("HOSTNAME", ManagementFactory.getRuntimeMXBean().getName());
        String candidate = instanceId == null || instanceId.isBlank() ? fallback : instanceId;
        node = ID.matcher(candidate).matches() ? candidate : UUID.randomUUID().toString();
        journal = new EngineLogJournal(directory);
        setContext(context);
        setName("TIANSHU_ENGINE_OPERATIONS");
    }

    /**
     * 为本地落盘或远程发送建立独立的单线程定时器。
     *
     * @param name 便于诊断的后台线程名
     * @return 使用守护线程的执行器
     */
    private static ScheduledExecutorService executor(String name) {
        return Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * 将采集器附加到引擎日志记录器，并分别调度本地落盘与 ES 投递。
     */
    void attach() {
        start();
        logger.addAppender(this);
        disk.scheduleWithFixedDelay(this::persist, 0, 200, TimeUnit.MILLISECONDS);
        es.scheduleWithFixedDelay(this::ship, 0, 1, TimeUnit.SECONDS);
    }

    /**
     * 服务就绪后接入远程日志写入器，允许之前暂存的事件开始投递。
     *
     * @param writer 已初始化的运维日志写入器
     */
    void ready(OperationalLogWriter writer) { destination = writer; }

    /**
     * 从引擎日志中提取级别、原始格式模板、异常类型和可用追踪号，不展开调用参数。
     *
     * @param event Logback 提供的原始事件
     */
    @Override protected void append(ILoggingEvent event) {
        String name = event.getLoggerName();
        if (event.getLevel() == null || event.getLevel() == Level.OFF || event.getLevel().toInt() == Level.ALL_INT
                || name == null || !CLASS.matcher(name).matches()) return;
        String text = event.getMessage();
        String exception = event.getThrowableProxy() == null ? null : event.getThrowableProxy().getClassName();
        String trace = RuntimeContextBridge.currentTraceIdIfPresent();
        if (ServiceTrace.requestId() != null && event.getLevel().isGreaterOrEqual(Level.WARN)) {
            ServiceTrace.event("diagnostic", event.getLevel().toString(), "logger", name,
                    "exception_type", exception, "trace_id", trace);
        }
        offer(new Capture(event.getTimeStamp(), event.getLevel().toString(), name,
                text != null && text.length() <= 512 ? text : null,
                exception != null && CLASS.matcher(exception).matches() ? exception : null,
                trace != null && ID.matcher(trace).matches() ? trace : null));
    }

    /**
     * 记录引擎启动、就绪、失败或停止阶段的固定日志。
     *
     * @param message 预定义的生命周期文本
     * @param level 日志级别
     */
    void lifecycle(String message, String level) {
        offer(new Capture(System.currentTimeMillis(), level, EngineDiagnosticLogs.class.getName(), message, null, null));
    }

    static final String START = "引擎正在启动", READY = "引擎已就绪", STOP = "引擎正在关闭", FAILED = "引擎启动失败";

    /**
     * 非阻塞地将运维事件放入有界队列，满载时累计溢出次数。
     *
     * @param item 待持久化的原始采集信息
     */
    private void offer(Capture item) {
        if (!queue.offer(item)) overflow.increment();
    }

    // 只保留字面量模板，排除拼接的业务输入、原始异常消息和动态 SQL。
    // 此处不渲染参数数组、MDC 或堆栈信息。
    private static final LoadingCache<String, Set<String>> TEMPLATES = Caffeine.newBuilder()
            .maximumSize(512).build(EngineDiagnosticLogs::classStrings);

    /**
     * 从引擎类文件的常量池提取短文本，用于核验消息是否为代码中声明的固定模板。
     *
     * @param name 日志对应的类全名
     * @return 允许落盘的常量字符串集合，读取失败时为空
     */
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

    /**
     * 批量提取队列事件，过滤非固定模板后写入本地日志。未成功落盘的当前批次留待重试。
     */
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

    /**
     * 在远端可用且退避结束后投递磁盘批次，部分未确认时停止本轮并安排重试。
     */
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

    /**
     * 记录发送失败并按连续失败次数指数退避，最长等待 32 秒。
     */
    private void retry() {
        sendErrors.increment();
        consecutiveFailures = Math.min(6, consecutiveFailures + 1);
        retryAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(1L << (consecutiveFailures - 1));
    }

    /**
     * 读取采集、落盘和发送各阶段的运行情况。
     *
     * @return 队列数量、落盘批次及各类失败和确认计数
     */
    public Map<String, Object> metrics() {
        return Map.of("buffered", queue.size() + waiting.size(), "diskBatches", journal.pendingBatches(),
                "overflow", overflow.sum(), "storageErrors", storageErrors.sum(),
                "deliveryErrors", sendErrors.sum(), "confirmed", confirmed.sum());
    }

    /**
     * 卸载日志采集器并停止远程发送，限时将剩余记录持久化供后续恢复。
     */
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
