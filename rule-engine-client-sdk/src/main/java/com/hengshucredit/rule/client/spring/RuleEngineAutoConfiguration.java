package com.hengshucredit.rule.client.spring;

import com.hengshucredit.rule.client.RuleEngineClient;
import com.hengshucredit.rule.client.RuleEngineClientConfig;
import com.hengshucredit.rule.client.log.ExecutionLogReporter;
import com.hengshucredit.rule.client.log.KafkaLogReporter;
import com.hengshucredit.rule.client.log.LogReportTransport;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.kafka.core.KafkaTemplate;

/**
 * 根据 Spring 客户端属性组装并启动 SDK，接入应用已有的 Redis 连接、函数容器及可选日志通道。
 */
@AutoConfiguration(after = {RedisAutoConfiguration.class, KafkaAutoConfiguration.class})
@ConditionalOnProperty(prefix = "rule-engine.client", name = "server-url")
public class RuleEngineAutoConfiguration {

    /**
     * 为 Spring 配置绑定提供客户端属性对象。
     *
     * @return 接收 rule-engine.client 前缀配置的实例
     */
    @Bean
    @ConfigurationProperties(prefix = "rule-engine.client")
    public RuleEngineClientProperties ruleEngineClientProperties() {
        return new RuleEngineClientProperties();
    }

    /**
     * 显式选择 Kafka 且开启本机日志时，使用应用的 KafkaTemplate 补充缺省日志上报器。
     */
    @Configuration
    @ConditionalOnClass(KafkaTemplate.class)
    @ConditionalOnBean(KafkaTemplate.class)
    @ConditionalOnProperty(prefix = "rule-engine.client", name = "log-report-transport", havingValue = "KAFKA")
    static class KafkaLogReporterConfiguration {

        /**
         * 本机执行且显式选择 Kafka 时，按客户端配置创建容器托管的上报器。
         *
         * @param kafkaTemplate 应用提供的发送模板
         * @param props 项目、认证和日志选项
         * @return 支持可选 HTTP 补报的 Kafka 上报器
         */
        @Bean
        @ConditionalOnMissingBean(ExecutionLogReporter.class)
        @ConditionalOnProperty(prefix = "rule-engine.client", name = "log-report-enabled", havingValue = "true", matchIfMissing = true)
        @ConditionalOnProperty(prefix = "rule-engine.client", name = "server-side-execution", havingValue = "false", matchIfMissing = true)
        public ExecutionLogReporter kafkaLogReporter(KafkaTemplate<String, String> kafkaTemplate,
                                                     RuleEngineClientProperties props) {
            RuleEngineClientConfig config = new RuleEngineClientConfig();
            config.setServerUrl(props.getServerUrl());
            config.setHttpTimeoutMs(props.getHttpTimeoutMs());
            config.setAuthConfig(props.toAuthConfig());
            config.setProjectId(props.getProjectId());
            config.setKafkaLogTopic(props.getKafkaLogTopic());
            config.setKafkaHttpFallbackEnabled(props.isKafkaHttpFallbackEnabled());
            config.setLogBufferSize(props.getLogBufferSize());
            config.setLogBatchSize(props.getLogBatchSize());
            config.setLogFlushIntervalMs(props.getLogFlushIntervalMs());
            return new KafkaLogReporter(kafkaTemplate, config);
        }
    }

    /**
     * 应用未自行声明客户端时，根据执行模式装配依赖并启动客户端。
     *
     * @param props 已绑定的客户端属性
     * @param connectionFactoryProvider 提供本机订阅所需连接工厂
     * @param applicationContext 供 Bean 函数查找实现的容器
     * @param logReporterProvider 可选的外部日志上报器来源
     * @return 已启动的 SDK 实例
     * @throws IllegalStateException 缺少本地 Redis 连接工厂或显式启用的 Kafka 上报器
     */
    @Bean
    @ConditionalOnMissingBean
    public RuleEngineClient ruleEngineClient(RuleEngineClientProperties props,
                                              ObjectProvider<RedisConnectionFactory> connectionFactoryProvider,
                                              ApplicationContext applicationContext,
                                              ObjectProvider<ExecutionLogReporter> logReporterProvider) {
        RedisConnectionFactory connectionFactory = connectionFactoryProvider.getIfAvailable();
        RuleEngineClient.Builder builder = RuleEngineClient.builder()
                .serverUrl(props.getServerUrl())
                .appName(props.getAppName())
                .projectCode(props.getProjectCode())
                .token(props.getToken())
                .authConfig(props.toAuthConfig())
                .applicationContext(applicationContext)
                .l1CacheMaxSize(props.getL1CacheMaxSize())
                .httpTimeoutMs(props.getHttpTimeoutMs())
                .logReportEnabled(props.isLogReportEnabled())
                .logReportTransport(props.getLogReportTransport())
                .logBufferSize(props.getLogBufferSize())
                .logBatchSize(props.getLogBatchSize())
                .logFlushIntervalMs(props.getLogFlushIntervalMs())
                .projectId(props.getProjectId())
                .traceEnabled(props.isTraceEnabled())
                .serverSideExecution(props.isServerSideExecution());

        if (connectionFactory != null) builder.connectionFactory(connectionFactory);

        ExecutionLogReporter reporter = shouldUseExternalReporter(props) ? logReporterProvider.getIfAvailable() : null;
        if (reporter == null && shouldUseExternalReporter(props)
                && props.getLogReportTransport() == LogReportTransport.KAFKA) {
            throw new IllegalStateException("Kafka 日志上报需要 spring-kafka 依赖和 KafkaTemplate Bean");
        }
        if (reporter != null) {
            builder.logReporter(reporter);
        }

        RuleEngineClient client = builder.build();
        client.start();
        return client;
    }

    /**
     * 决定装配客户端时是否向容器查找日志上报器。
     *
     * @param properties 客户端执行模式与日志开关
     * @return 本机执行且开启日志上报时为 true
     */
    static boolean shouldUseExternalReporter(RuleEngineClientProperties properties) {
        return properties.isLogReportEnabled() && !properties.isServerSideExecution();
    }
}
