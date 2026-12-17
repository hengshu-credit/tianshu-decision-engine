package com.hengshucredit.rule.server.system;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.ExternalCodeMapping;
import org.springframework.stereotype.Component;
import java.util.function.BiConsumer;

/** 为 SDK 同步和对外 HTTP 响应提供同一生效结果码映射，短暂缓存配置并在变更后刷新。 */
@Component
public class SystemResponseMapping {
    private final SystemSettingsService settings;
    private volatile ExternalCodeMapping cached = ExternalCodeMapping.DEFAULT;
    private volatile long expiresAt;
    /**
     * 绑定系统中已审批生效的结果码配置来源。
     *
     * @param settings 系统配置读写服务
     */
    public SystemResponseMapping(SystemSettingsService settings) { this.settings = settings; }
    /**
     * 缓存到期后重新读取生效映射，读取失败时保留上一个版本并在五秒后重试。
     *
     * @return 当前可用的外部结果码映射
     */
    public ExternalCodeMapping current() {
        if (System.nanoTime() < expiresAt) return cached;
        synchronized (this) {
            if (System.nanoTime() >= expiresAt) {
                try { cached = settings.mapping(); }
                catch (RuntimeException error) { org.slf4j.LoggerFactory.getLogger(getClass()).warn("结果码映射读取失败，保留上一生效版本 {}", cached.version()); }
                expiresAt = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            }
            return cached;
        }
    }
    /**
     * 收到配置通知时立即使缓存到期，下一次读取重新加载。
     *
     * @param notification 触发缓存失效的系统变更通知
     */
    @org.springframework.transaction.event.TransactionalEventListener(phase = org.springframework.transaction.event.TransactionPhase.AFTER_COMMIT)
    public void changed(SystemNotification notification) { expiresAt = 0; }
    /**
     * 映射对外响应，启用时在响应头保留标准结果码和映射版本，便于客户端还原。
     *
     * @param <T> 业务数据类型
     * @param response 平台原始响应
     * @param header 写入响应头名称和值的回调
     * @return 保留业务数据的映射响应
     */
    public <T> ApiResponse<T> apply(ApiResponse<T> response, BiConsumer<String, String> header) {
        ExternalCodeMapping mapping = current();
        if (mapping.enabled()) {
            header.accept(ExternalCodeMapping.STANDARD_CODE_HEADER, response.status().code());
            header.accept(ExternalCodeMapping.VERSION_HEADER, Long.toString(mapping.version()));
        }
        return response.mapExternal(mapping);
    }
    /**
     * 根据请求地址判断是否属于执行、同步、鉴权或日志上报等外部接口。
     *
     * @param path 待判断的HTTP请求路径
     * @return 是否应应用对外响应映射
     */
    public static boolean externalPath(String path) {
        return path != null && (path.startsWith("/api/rule/sync/") || path.startsWith("/api/sync/")
                || path.startsWith("/api/rule/runtime/") || path.startsWith("/api/rule/openapi/")
                || path.equals("/api/rule/auth/token") || path.equals("/api/rule/log/report"));
    }
}
