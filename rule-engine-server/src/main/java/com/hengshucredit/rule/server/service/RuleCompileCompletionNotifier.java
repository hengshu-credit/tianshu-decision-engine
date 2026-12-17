package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.ApiResponse;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.async.DeferredResult;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** 设计器编译完成通知仅用于唤醒等待方。收到提示后仍需通过已鉴权的任务查询接口获取结果。 */
@Service
public class RuleCompileCompletionNotifier implements MessageListener {
    private static final String CHANNEL = "rule:designer:compile:completed";
    @Autowired(required = false) private RedisMessageListenerContainer listeners;
    @Autowired(required = false) private StringRedisTemplate redis;
    private final Map<String, Set<DeferredResult<ApiResponse<Boolean>>>> waiting = new HashMap<>();

    /** 注册编译完成频道监听器，接收其他节点发出的任务提示。 */
    @PostConstruct public void start() {
        if (listeners != null) listeners.addMessageListener(this, new ChannelTopic(CHANNEL));
    }

    /**
     * 为任务建立有界的异步等待，完成、超时或连接异常时移除订阅者。
     *
     * @param taskId 异步编译任务标识
     * @return 唤醒时为 true 的异步响应，等待上限或超时可返回 false
     */
    public DeferredResult<ApiResponse<Boolean>> await(String taskId) {
        DeferredResult<ApiResponse<Boolean>> result = new DeferredResult<>(10000L, ApiResponse.ok(false));
        synchronized (waiting) {
            if (waiting.size() >= 256 || waiting.getOrDefault(taskId, Set.of()).size() >= 8) {
                result.setResult(ApiResponse.ok(false));
                return result;
            }
            waiting.computeIfAbsent(taskId, key -> new HashSet<>()).add(result);
        }
        Runnable remove = () -> {
            synchronized (waiting) {
                Set<DeferredResult<ApiResponse<Boolean>>> subscribers = waiting.get(taskId);
                if (subscribers == null) return;
                subscribers.remove(result);
                if (subscribers.isEmpty()) waiting.remove(taskId);
            }
        };
        result.onCompletion(remove);
        result.onTimeout(remove);
        result.onError(error -> remove.run());
        return result;
    }

    /**
     * 先唤醒本节点的订阅者，再尽力向 Redis 发布任务标识，通知丢失时仍可轮询状态。
     *
     * @param taskId 异步编译任务标识
     */
    public void completed(String taskId) {
        wake(taskId);
        if (redis != null) {
            try { redis.convertAndSend(CHANNEL, taskId); }
            catch (RuntimeException ignored) { /* Timed status rechecks also cover lost cross-node hints. */ }
        }
    }

    /**
     * 取出并清除指定任务的订阅集合，通知各等待方重新查询。
     *
     * @param taskId 异步编译任务标识
     */
    void wake(String taskId) {
        Set<DeferredResult<ApiResponse<Boolean>>> subscribers;
        synchronized (waiting) { subscribers = waiting.remove(taskId); }
        if (subscribers != null) subscribers.forEach(result -> result.setResult(ApiResponse.ok(true)));
    }

    /**
     * 解码 Redis 消息中的任务标识并唤醒本地订阅者。
     *
     * @param message 完成提示消息
     * @param pattern Redis 匹配模式，按消息正文定位任务
     */
    @Override public void onMessage(Message message, byte[] pattern) {
        wake(new String(message.getBody(), StandardCharsets.UTF_8));
    }

    /** 关闭服务时移除 Redis 监听并结束仍在本机等待的订阅。 */
    @PreDestroy public void close() {
        if (listeners != null) listeners.removeMessageListener(this);
        List<String> tasks;
        synchronized (waiting) { tasks = List.copyOf(waiting.keySet()); }
        tasks.forEach(this::wake);
    }
}
