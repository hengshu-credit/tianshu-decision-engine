package com.hengshucredit.rule.server.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.hengshucredit.rule.server.mapper.RuleProjectAuthTokenMapper;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/** 合并同一令牌短时间内的访问时间更新，减少频繁写库。 */
@Component
public class ProjectTokenLastUsedCoalescer {

    private final ExternalCallProperties properties;
    private final RuleProjectAuthTokenMapper tokenMapper;
    private final Map<Long, LocalDateTime> pending = new LinkedHashMap<>();
    private final Cache<Long, Long> nextAllowedMillis;
    private final ScheduledExecutorService executor;

    /**
     * 初始化项目令牌最近使用合并器所需的协作组件。
     *
     * @param properties 当前环境的配置项
     * @param tokenMapper 项目鉴权令牌数据访问接口
     */
    public ProjectTokenLastUsedCoalescer(ExternalCallProperties properties,
                                         RuleProjectAuthTokenMapper tokenMapper) {
        this.properties = properties;
        this.tokenMapper = tokenMapper;
        this.nextAllowedMillis = Caffeine.newBuilder()
                .maximumSize(Math.max(1, properties.getTokenLastUsedMaxEntries()))
                .expireAfterAccess(Math.max(60L, properties.getTokenLastUsedCoalesceSeconds() * 2L),
                        TimeUnit.SECONDS)
                .build();
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "project-token-last-used-writer");
            thread.setDaemon(true);
            return thread;
        };
        this.executor = Executors.newSingleThreadScheduledExecutor(factory);
    }

    /** 启动项目令牌最近使用合并器。由容器在依赖注入完成后调用。 */
    @PostConstruct
    public void start() {
        executor.scheduleWithFixedDelay(this::safeFlush, 1L, 1L, TimeUnit.SECONDS);
    }

    /**
     * 暂存令牌最近一次成功访问的时间。调用入口见 {@code ProjectAuthService.authenticateBearerToken}。
     *
     * @param tokenId 令牌记录主键
     * @param usedTime 已用时间
     */
    public void touch(Long tokenId, LocalDateTime usedTime) {
        if (tokenId == null || usedTime == null) return;
        long nowMillis = usedTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        Long nextAllowed = nextAllowedMillis.getIfPresent(tokenId);
        if (nextAllowed != null && nowMillis < nextAllowed) return;
        nextAllowedMillis.put(tokenId, nowMillis + properties.getTokenLastUsedCoalesceSeconds() * 1000L);
        synchronized (pending) {
            if (pending.containsKey(tokenId) || pending.size() < properties.getTokenLastUsedMaxEntries()) {
                pending.put(tokenId, usedTime);
            }
        }
    }

    /** 合并同一令牌的更新并批量写回数据库。调用入口见 {@code close}。 */
    void flush() {
        Map<Long, LocalDateTime> batch;
        synchronized (pending) {
            if (pending.isEmpty()) return;
            batch = new LinkedHashMap<>(pending);
            pending.clear();
        }
        for (Map.Entry<Long, LocalDateTime> entry : batch.entrySet()) {
            try {
                tokenMapper.updateLastUsedTime(entry.getKey(), entry.getValue());
            } catch (RuntimeException ignored) {
                // Last-used telemetry must not affect token authentication.
            }
        }
    }

    /** 定时写回令牌访问时间并隔离本次写入异常。 */
    private void safeFlush() {
        try {
            flush();
        } catch (RuntimeException ignored) {
            // Keep the scheduled writer alive after an unexpected mapper failure.
        }
    }

    /** 关闭项目令牌最近使用合并器，释放运行期间持有的资源。 */
    @PreDestroy
    public void close() {
        executor.shutdown();
        flush();
    }
}
