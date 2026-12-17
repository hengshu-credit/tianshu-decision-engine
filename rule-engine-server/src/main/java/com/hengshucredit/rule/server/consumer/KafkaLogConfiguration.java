package com.hengshucredit.rule.server.consumer;

import com.hengshucredit.rule.server.service.ClientLogValidationException;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.RetryListener;
import org.springframework.kafka.support.ProducerListener;
import org.springframework.util.backoff.FixedBackOff;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.List;

/**
 * 服务端执行日志的 Kafka 消费配置，绑定逐条确认、可重试故障处理与死信发送策略。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "rule-engine.kafka", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(KafkaProperties.class)
public class KafkaLogConfiguration {
    private static final Logger log = LoggerFactory.getLogger(KafkaLogConfiguration.class);

    /**
     * 为日志消费组件绑定 rule-engine.kafka 配置。
     *
     * @return 保存主题归属、消费组及重试设置的配置对象
     */
    @Bean
    @org.springframework.boot.context.properties.ConfigurationProperties(prefix = "rule-engine.kafka")
    public RuleKafkaLogProperties kafkaLogProperties() {
        return new RuleKafkaLogProperties();
    }

    /**
     * 将 Kafka 日志消费结果接入应用监控。
     *
     * @param registry Micrometer 指标注册表
     * @return 按处理结果分类的记录计数器
     */
    @Bean
    public KafkaLogMetrics kafkaLogMetrics(MeterRegistry registry) {
        return new KafkaLogMetrics(registry);
    }

    /**
     * 校验日志主题配置后为死信发送启用幂等生产、全副本确认和有界超时。
     *
     * @param kafka Spring Kafka 连接配置
     * @param properties 日志消费及主题绑定选项
     * @param environment 读取显式集群地址的环境
     * @param bundles 可选的 SSL 配置集合提供者
     * @return 死信主题专用字符串生产者工厂
     */
    @Bean(destroyMethod = "destroy")
    public DefaultKafkaProducerFactory<String, String> kafkaLogDltProducerFactory(
            KafkaProperties kafka, RuleKafkaLogProperties properties, Environment environment,
            ObjectProvider<SslBundles> bundles) {
        validate(properties, environment);
        Map<String, Object> config = new HashMap<>(kafka.buildProducerProperties(bundles.getIfAvailable()));
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        config.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 10000);
        config.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 10000);
        config.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 30000);
        return new DefaultKafkaProducerFactory<>(config);
    }

    /**
     * 创建死信发送模板，失败日志只记录主题与分区。
     *
     * @param factory 死信消息生产者工厂
     * @return 带受限错误日志的 Kafka 模板
     */
    @Bean
    public KafkaTemplate<String, String> kafkaLogDltTemplate(
            @Qualifier("kafkaLogDltProducerFactory") DefaultKafkaProducerFactory<String, String> factory) {
        KafkaTemplate<String, String> template = new KafkaTemplate<>(factory);
        // 默认 ProducerListener 可能输出 value，执行日志仅记录位置。
        template.setProducerListener(new ProducerListener<>() {
            /**
             * 发送失败时仅记录死信位置，避免输出原始日志正文。
             *
             * @param record 发送失败的消息
             * @param metadata 可选的代理回执元数据
             * @param error 发送异常
             */
            @Override
            public void onError(ProducerRecord<String, String> record, RecordMetadata metadata, Exception error) {
                log.warn("Kafka DLT send failed: topic={}, partition={}", record.topic(), record.partition());
            }
        });
        return template;
    }

    /**
     * 将无法消费的日志送到同名 .DLT 主题并等待确认，发送失败交给框架继续处理。
     *
     * @param template 死信发送模板
     * @return 已配置确认超时的死信恢复器
     */
    @Bean
    public DeadLetterPublishingRecoverer kafkaLogRecoverer(
            @Qualifier("kafkaLogDltTemplate") KafkaTemplate<String, String> template) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(template,
                (record, error) -> new TopicPartition(record.topic() + ".DLT", -1)) {
            /**
             * 发送死信并核对结果，异常仅包含原记录所在位置。
             *
             * @param record 待发送的死信记录
             * @param operations 实际发送操作入口
             * @param original 原始消费记录
             */
            @Override
            protected void publish(ProducerRecord<Object, Object> record, KafkaOperations<Object, Object> operations,
                                   ConsumerRecord<?, ?> original) {
                try {
                    // 保留框架的有界 broker 确认，避免默认失败日志携带 ProducerRecord 正文。
                    verifySendResult(operations, record, operations.send(record), original);
                } catch (RuntimeException failure) {
                    throw new KafkaException("Kafka DLT publish failed: " + original.topic() + "-"
                            + original.partition() + "@" + original.offset());
                }
            }
        };
        recoverer.setFailIfSendResultIsError(true);
        recoverer.setLogRecoveryRecord(false);
        recoverer.setWaitForSendResultTimeout(Duration.ofSeconds(35));
        recoverer.setThrowIfNoDestinationReturned(true);
        return recoverer;
    }

    /**
     * 设置固定间隔重试，客户端日志校验错误直接进入恢复流程，各类结果独立计数。
     *
     * @param kafkaLogRecoverer 不可恢复消息的死信处理器
     * @param properties 重试间隔及次数配置
     * @param metrics 日志消费统计
     * @return 监听容器的公共错误处理器
     */
    @Bean
    public DefaultErrorHandler kafkaLogErrorHandler(
            @Qualifier("kafkaLogRecoverer") DeadLetterPublishingRecoverer kafkaLogRecoverer,
                                                    RuleKafkaLogProperties properties, KafkaLogMetrics metrics) {
        DefaultErrorHandler handler = new DefaultErrorHandler(kafkaLogRecoverer,
                new FixedBackOff(properties.getRetryIntervalMs(), properties.getMaxRetries()));
        handler.addNotRetryableExceptions(ClientLogValidationException.class);
        handler.setRetryListeners(new RetryListener() {
            /**
             * 记录失败消息的位置和尝试次数，首次之后才计为重试。
             *
             * @param record 失败的消费记录
             * @param error 处理异常
             * @param deliveryAttempt 从一开始的投递次数
             */
            @Override
            public void failedDelivery(ConsumerRecord<?, ?> record, Exception error, int deliveryAttempt) {
                if (deliveryAttempt > 1) metrics.increment("retry");
                log.warn("Kafka log delivery failed: topic={}, partition={}, offset={}, attempt={}",
                        record.topic(), record.partition(), record.offset(), deliveryAttempt);
            }
            /**
             * 死信写入已确认后累计恢复记录数。
             *
             * @param record 已转入死信的消息
             * @param error 原消费异常
             */
            @Override
            public void recovered(ConsumerRecord<?, ?> record, Exception error) {
                metrics.increment("dead_letter");
            }
            /**
             * 统计死信恢复失败并记录原消息所在位置。
             *
             * @param record 原消费记录
             * @param original 初始处理异常
             * @param failure 死信写入异常
             */
            @Override
            public void recoveryFailed(ConsumerRecord<?, ?> record, Exception original, Exception failure) {
                metrics.increment("dead_letter_failure");
                log.warn("Kafka log recovery failed: topic={}, partition={}, offset={}",
                        record.topic(), record.partition(), record.offset());
            }
        });
        return handler;
    }

    /**
     * 构造单条确认的日志监听容器，关闭自动提交和自动建主题，未记录偏移时从最早可用消息读取。
     *
     * @param kafka Kafka 连接选项
     * @param properties 日志消费配置
     * @param environment 显式集群地址的属性来源
     * @param bundles 可选 SSL 配置集合
     * @param kafkaLogErrorHandler 重试与死信统一处理器
     * @return 使用独立错误策略的消费者容器工厂
     */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> kafkaLogListenerContainerFactory(
            KafkaProperties kafka, RuleKafkaLogProperties properties, Environment environment,
            ObjectProvider<SslBundles> bundles,
            @Qualifier("kafkaLogErrorHandler") DefaultErrorHandler kafkaLogErrorHandler) {
        validate(properties, environment);
        Map<String, Object> config = new HashMap<>(kafka.buildConsumerProperties(bundles.getIfAvailable()));
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        config.put(ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, false);
        ConcurrentKafkaListenerContainerFactory<String, String> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(new DefaultKafkaConsumerFactory<>(config));
        factory.setBatchListener(false);
        factory.setCommonErrorHandler(kafkaLogErrorHandler);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.RECORD);
        return factory;
    }

    /**
     * 校验显式配置的集群地址以及日志主题与项目绑定。
     *
     * @param properties 待验证的消费配置
     * @param environment 读取集群地址列表的环境
     */
    private void validate(RuleKafkaLogProperties properties, Environment environment) {
        List<String> servers = Binder.get(environment)
                .bind("spring.kafka.bootstrap-servers", Bindable.listOf(String.class)).orElse(List.of());
        properties.validate(servers.isEmpty() || servers.stream().anyMatch(String::isBlank)
                ? null : String.join(",", servers));
    }
}

