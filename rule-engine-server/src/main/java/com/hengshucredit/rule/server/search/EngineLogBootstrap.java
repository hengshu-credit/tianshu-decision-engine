package com.hengshucredit.rule.server.search;

import ch.qos.logback.classic.LoggerContext;
import com.hengshucredit.rule.server.RuleEngineApplication;
import java.nio.file.Path;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.boot.context.event.ApplicationFailedEvent;
import org.springframework.boot.context.event.ApplicationPreparedEvent;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.logging.LoggingApplicationListener;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;

/** Attach after Boot has applied the site's logging levels, before schema upgrades and model warmup. */
public final class EngineLogBootstrap implements ApplicationListener<ApplicationEvent>, Ordered {
    private EngineDiagnosticLogs logs;
    private ConfigurableApplicationContext context;
    private SpringApplication application;

    @Override public int getOrder() { return LoggingApplicationListener.DEFAULT_ORDER + 1; }

    @Override public void onApplicationEvent(ApplicationEvent event) {
        try {
            if (event instanceof ApplicationEnvironmentPreparedEvent prepared) {
                var env = prepared.getEnvironment();
                if (logs == null && prepared.getSpringApplication().getAllSources().contains(RuleEngineApplication.class)
                        && env.getProperty("rule-engine.search.enabled", Boolean.class, false)
                        && LoggerFactory.getILoggerFactory() instanceof LoggerContext logging) {
                    application = prepared.getSpringApplication();
                    logs = new EngineDiagnosticLogs(logging, journalDirectory(env),
                            env.getProperty("RULE_ENGINE_INSTANCE_ID"));
                    logs.attach();
                    logs.lifecycle(EngineDiagnosticLogs.START, "INFO");
                }
            } else if (logs != null) {
                if (event instanceof ApplicationPreparedEvent prepared && prepared.getSpringApplication() == application) {
                    context = prepared.getApplicationContext();
                    context.getBeanFactory().registerSingleton("engineDiagnosticLogs", logs);
                } else if (event instanceof ApplicationReadyEvent ready && ready.getApplicationContext() == context) {
                    logs.ready(context.getBean(OperationalLogWriter.class));
                    logs.lifecycle(EngineDiagnosticLogs.READY, "INFO");
                } else if (event instanceof ApplicationFailedEvent failure && failure.getSpringApplication() == application ||
                        event instanceof ContextClosedEvent closed && closed.getApplicationContext() == context) {
                    boolean failed = event instanceof ApplicationFailedEvent;
                    logs.lifecycle(failed ? EngineDiagnosticLogs.FAILED : EngineDiagnosticLogs.STOP, failed ? "ERROR" : "INFO");
                    logs.close();
                    logs = null;
                }
            }
        } catch (RuntimeException diagnosticsUnavailable) {
            // Bootstrap diagnostics cannot veto Spring startup, shutdown or the original failure.
            System.err.println("引擎运维日志接入异常：" + diagnosticsUnavailable.getClass().getSimpleName());
        }
    }

    static Path journalDirectory(Environment env) {
        String configured = env.getProperty("rule-engine.search.engine-log-directory");
        if (configured != null && !configured.isBlank()) return Path.of(configured);
        Path journal = Path.of(env.getProperty("rule-engine.execution-persistence.journal-dir",
                "./logs/execution-persistence-journal")).toAbsolutePath().normalize();
        // Existing Compose files put the container hostname below this shared, mounted directory.
        for (Path part = journal; part != null && part.getFileName() != null; part = part.getParent()) {
            if ("execution-persistence-journal".equals(part.getFileName().toString())) return part.resolveSibling("engine-operations");
        }
        return journal.resolve("engine-operations");
    }
}
