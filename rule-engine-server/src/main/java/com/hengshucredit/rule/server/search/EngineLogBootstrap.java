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

/**
 * 在 Spring 应用日志级别生效后、数据库升级和模型预热前接入引擎运维日志，跟随应用生命周期清理。
 */
public final class EngineLogBootstrap implements ApplicationListener<ApplicationEvent>, Ordered {
    private EngineDiagnosticLogs logs;
    private ConfigurableApplicationContext context;
    private SpringApplication application;

    /**
     * 确定引擎日志接入在 Spring 启动事件中的处理顺序。
     *
     * @return 紧随默认日志监听器的顺序值
     */
    @Override public int getOrder() { return LoggingApplicationListener.DEFAULT_ORDER + 1; }

    /**
     * 随应用生命周期创建采集器、安装写入器并在退出时清理，诊断故障不影响应用启动。
     *
     * @param event 环境准备、上下文就绪、启动失败或关闭事件
     */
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

    /**
     * 优先使用显式目录，旧版容器布局下从执行日志目录定位共享挂载路径。
     *
     * @param env 服务启动环境
     * @return 引擎运维事件的本地持久化目录
     */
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
