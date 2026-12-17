package com.hengshucredit.rule.server.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/** 为服务端缓存与消息订阅配置共用的 Redis 连接。 */
@Configuration
public class RedisConfig {

    /**
     * 创建以字符串读写键值的操作模板。
     *
     * @param connectionFactory 当前部署选择的 Redis 连接工厂
     * @return 提供字符串序列化的 Redis 模板
     */
    @Bean
    public StringRedisTemplate stringRedisTemplate(RedisConnectionFactory connectionFactory) {
        return new StringRedisTemplate(connectionFactory);
    }

    /**
     * 为规则等变更通知准备可注册监听器的订阅容器。
     *
     * @param connectionFactory 当前部署选择的 Redis 连接工厂
     * @return 绑定当前连接工厂的消息监听容器
     */
    @Bean(destroyMethod = "destroy")
    public RedisMessageListenerContainer redisMessageListenerContainer(
            RedisConnectionFactory connectionFactory) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        return container;
    }
}
