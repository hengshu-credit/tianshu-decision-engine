package com.hengshucredit.rule.server.publish;

import com.hengshucredit.rule.model.dto.RulePushMessage;
import com.alibaba.fastjson.JSON;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;

/**
 * 通过 Redis 通知 SDK 更新本机资源，按真实项目编码路由项目消息，全局变更使用广播频道。
 */
@Service
public class RulePushService {

    private static final Logger log = LoggerFactory.getLogger(RulePushService.class);
    private static final String BROADCAST_CHANNEL = "rule:push:broadcast";

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    /**
     * 发送规则、函数或计费通知，兼容无需读取发送结果的调用方。
     *
     * @param message 含动作和可选项目编码的推送消息
     */
    public void push(RulePushMessage message) {
        pushReliable(message);
    }

    /**
     * 根据项目编码选择项目频道或全局广播，记录发送失败以供补偿。
     *
     * @param message 待发送的资源变更
     * @return Redis 发布调用未抛出异常时为 true
     */
    public boolean pushReliable(RulePushMessage message) {
        String projectCode = trimToNull(message.getProjectCode());
        if (projectCode != null) {
            return pushToAppReliable(projectCode, message);
        }
        String json = JSON.toJSONString(message);
        try {
            stringRedisTemplate.convertAndSend(BROADCAST_CHANNEL, json);
            log.info("Rule pushed to Redis: {} action={}", message.getRuleCode(), message.getAction());
            return true;
        } catch (Exception e) {
            log.error("Failed to push rule to Redis: {}", e.getMessage(), e);
            return false;
        }
    }

    /**
     * 向指定项目频道发送通知，供兼容旧方法签名的调用方使用。
     *
     * @param appName 历史参数名，实际传入订阅项目编码
     * @param message 待发送的变更消息
     */
    public void pushToApp(String appName, RulePushMessage message) {
        pushToAppReliable(appName, message);
    }

    /**
     * 序列化变更并发布到指定的 rule:push 项目频道。
     *
     * @param appName 用于拼接频道的真实项目编码
     * @param message 待发送的变更消息
     * @return Redis 发布调用成功时为 true
     */
    public boolean pushToAppReliable(String appName, RulePushMessage message) {
        String channel = "rule:push:" + appName;
        String json = JSON.toJSONString(message);
        try {
            stringRedisTemplate.convertAndSend(channel, json);
            return true;
        } catch (Exception e) {
            log.error("Failed to push rule to app {}: {}", appName, e.getMessage(), e);
            return false;
        }
    }

    /**
     * 统一处理可选项目路由，空白编码进入全局广播路径。
     *
     * @param value 原始项目编码
     * @return 去除首尾空白的编码，未提供时为 null
     */
    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
