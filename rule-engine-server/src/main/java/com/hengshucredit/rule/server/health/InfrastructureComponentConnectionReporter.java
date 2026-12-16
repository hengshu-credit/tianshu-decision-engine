package com.hengshucredit.rule.server.health;

import com.hengshucredit.rule.server.search.ElasticLogClient;
import com.hengshucredit.rule.server.search.KibanaDiscoverSetup;
import com.hengshucredit.rule.server.service.python.PythonRuntimeClient;
import com.hengshucredit.rule.server.sftp.DefaultSftpClient;
import com.hengshucredit.rule.server.upload.UploadSecurity;
import io.grpc.StatusRuntimeException;
import jakarta.annotation.PreDestroy;
import java.sql.SQLException;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.stereotype.Component;

/** 使用业务客户端从当前副本验证连接。可选依赖的故障仅进入运维日志。 */
@Component
public final class InfrastructureComponentConnectionReporter {
    private static final Logger LOG = LoggerFactory.getLogger(InfrastructureComponentConnectionReporter.class);
    private final ComponentSnapshot snapshot = ComponentSnapshot.forContainer();
    private final ScheduledExecutorService worker = Executors.newScheduledThreadPool(2, task -> {
        Thread thread = new Thread(task, "component-connection-check");
        thread.setDaemon(true);
        return thread;
    });
    private final DataSource database;
    private final RedisConnectionFactory redis;
    private final DefaultSftpClient sftp;
    private final UploadSecurity scanner;
    private final Optional<ElasticLogClient> search;
    private final Optional<KibanaDiscoverSetup> kibana;
    private final PythonRuntimeClient python;

    public InfrastructureComponentConnectionReporter(DataSource database, RedisConnectionFactory redis, DefaultSftpClient sftp,
            UploadSecurity scanner, Optional<ElasticLogClient> search, Optional<KibanaDiscoverSetup> kibana,
            PythonRuntimeClient python) {
        this.database = database;
        this.redis = redis;
        this.sftp = sftp;
        this.scanner = scanner;
        this.search = search;
        this.kibana = kibana;
        this.python = python;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        monitor("mysql", "spring.datasource", () -> {
            try (var connection = database.getConnection()) {
                if (!connection.isValid(2)) throw new SQLException("连接验证失败");
            }
        });
        monitor("redis", "spring.data.redis", () -> {
            try (var connection = redis.getConnection()) {
                if (!"PONG".equals(connection.ping())) throw new java.net.ProtocolException("Redis PING 响应无效");
            }
        });
        monitor("sftp", "ENGINE_SFTP_HOST", sftp::testConnection);
        if (scanner.configured()) monitor("clamd", "UPLOAD_ANTIVIRUS_HOST / LEDGER_ANTIVIRUS_HOST", scanner::testConnection);
        else disabled("clamd");
        search.ifPresentOrElse(es -> monitor("elasticsearch", "RULE_SEARCH_URL", es::testConnection),
                () -> disabled("elasticsearch"));
        kibana.filter(KibanaDiscoverSetup::enabled).ifPresentOrElse(
                client -> monitor("kibana", "KIBANA_INTERNAL_URL / KIBANA_PUBLIC_URL", client::testConnection),
                () -> disabled("kibana"));
        if (!python.enabled()) disabled("python");
        for (int i = 0; i < python.lifecycleNodeCount(); i++) {
            int node = i;
            monitor("python-" + (node + 1), "python", python.endpoint(node), () -> python.testConnection(node));
        }
    }

    private void disabled(String component) {
        snapshot.record(component, "DISABLED");
        LOG.info("基础组件未启用 component={}", component);
    }

    private void monitor(String component, String target, Probe probe) {
        monitor(component, component, target, probe);
    }

    private void monitor(String key, String component, String target, Probe probe) {
        var check = new ConnectionCheck(component, target, probe);
        worker.scheduleWithFixedDelay(() -> {
            check.run();
            if (!Thread.currentThread().isInterrupted()) snapshot.record(key, "UP".equals(check.previous) ? "UP" : "DOWN");
        }, 0, 30, TimeUnit.SECONDS);
    }

    @FunctionalInterface
    interface Probe { void verify() throws Exception; }

    static final class ConnectionCheck implements Runnable {
        private final String component;
        private final String target;
        private final Probe probe;
        private String previous;
        private long failedAt;
        private long lastWarning;
        private int failures;

        ConnectionCheck(String component, String target, Probe probe) {
            this.component = component;
            this.target = target;
            this.probe = probe;
        }

        @Override public void run() {
            try {
                probe.verify();
                if (failures > 0) {
                    LOG.info("基础组件连接成功 component={} target={} 已恢复 failures={} durationSeconds={}",
                            component, target, failures, TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - failedAt));
                    failures = 0;
                } else if (previous == null) {
                    LOG.info("基础组件连接成功 component={} target={}", component, target);
                }
                previous = "UP";
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (Exception failure) {
                String reason = reason(failure);
                long now = System.nanoTime();
                if (++failures == 1) failedAt = now;
                if (!reason.equals(previous) || now - lastWarning >= TimeUnit.MINUTES.toNanos(5)) {
                    LOG.warn("基础组件连接失败 component={} target={} reason={} failures={} durationSeconds={}",
                            component, target, reason, failures, TimeUnit.NANOSECONDS.toSeconds(now - failedAt));
                    lastWarning = now;
                }
                previous = reason;
            }
        }

        // 驱动异常、代理响应和 RPC description 可能含凭据，日志仅使用异常类型及协议状态码。
        private static String reason(Exception failure) {
            Throwable cause = failure;
            for (int i = 0; i < 16; i++) {
                if (cause instanceof StatusRuntimeException grpc) return "gRPC " + grpc.getStatus().getCode();
                if (cause instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().matches("[0-9A-Z]{5}"))
                    return "SQLState=" + sql.getSQLState() + " code=" + sql.getErrorCode();
                String message = cause.getMessage();
                if (message != null && message.matches("(ES|Kibana) HTTP [1-5][0-9]{2}")) return message;
                if (cause.getCause() == null) break;
                cause = cause.getCause();
            }
            return cause.getClass().getSimpleName();
        }
    }

    @PreDestroy public void close() {
        worker.shutdownNow();
    }
}
