package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.server.service.DBConnectPools;
import com.alibaba.fastjson.JSON;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 通过 Redis 广播数据库数据源的连接池失效通知，各服务副本按数据源主键清理本机连接。
 */
@Component
public class DatabasePoolRefreshNotifier implements MessageListener {
    public static final String CHANNEL = "rule:push:database";

    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private RedisMessageListenerContainer listenerContainer;
    @Resource
    private DBConnectPools pools;

    /**
     * 将当前节点注册到 Redis 连接池刷新频道。
     */
    @PostConstruct
    public void subscribe() {
        listenerContainer.addMessageListener(this, new ChannelTopic(CHANNEL));
    }

    /**
     * 向其他节点发送数据源刷新通知，发送失败时保留版本检查的恢复途径。
     *
     * @param datasourceId 发生变更的数据库数据源主键
     */
    public void publish(Long datasourceId) {
        if (datasourceId == null) return;
        try {
            stringRedisTemplate.convertAndSend(CHANNEL, JSON.toJSONString(Map.of("datasourceId", datasourceId)));
        } catch (RuntimeException ignored) {
            // 当前节点已经刷新；其他节点会在下一次配置版本检查或重启时收敛。
        }
    }

    /**
     * 解析 Redis 通知并刷新对应连接池，忽略无效消息以保持订阅工作。
     *
     * @param message 包含数据源 ID 的通知
     * @param pattern Redis 回调提供的匹配模式
     */
    @Override
    public void onMessage(Message message, byte[] pattern) {
        try {
            String body = new String(message.getBody(), StandardCharsets.UTF_8);
            Long datasourceId = JSON.parseObject(body).getLong("datasourceId");
            if (datasourceId != null) pools.refresh(datasourceId);
        } catch (RuntimeException ignored) {
            // 非法通知不能阻断 Redis 订阅线程。
        }
    }
}
