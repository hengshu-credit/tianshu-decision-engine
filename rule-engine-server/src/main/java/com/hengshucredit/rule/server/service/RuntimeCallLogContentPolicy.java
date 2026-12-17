package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;
import org.springframework.stereotype.Component;

import jakarta.annotation.Resource;
import java.nio.charset.StandardCharsets;

/** 在同步或异步写入调用日志前，根据配置确定应当保留哪些内容。 */
@Component
public class RuntimeCallLogContentPolicy {
    @Resource
    private ExternalCallProperties properties;

    /**
     * 在写入前应用调用报文的留存策略。调用入口见 {@code RuleRuntimeCallLogService.safeSave}。
     *
     * @param log 模块调用日志
     */
    public void apply(RuleRuntimeCallLog log) {
        if (log == null) return;
        if (!properties.isRuntimeLogContentEnabled()) {
            clearContent(log);
            return;
        }
        int limit = properties.getRuntimeLogMaxFieldBytes();
        if (limit <= 0) return;
        log.setRequestHeaders(limit(log.getRequestHeaders(), limit));
        log.setRequestParams(limit(log.getRequestParams(), limit));
        log.setRequestBody(limit(log.getRequestBody(), limit));
        log.setRawRequestBody(limit(log.getRawRequestBody(), limit));
        log.setRawRequestMetadata(limit(log.getRawRequestMetadata(), limit));
        log.setOriginalRequestBody(limit(log.getOriginalRequestBody(), limit));
        log.setTraceSteps(limit(log.getTraceSteps(), limit));
        log.setResponseBody(limit(log.getResponseBody(), limit));
        log.setRawResponseBody(limit(log.getRawResponseBody(), limit));
        log.setRawResponseMetadata(limit(log.getRawResponseMetadata(), limit));
        log.setOriginalResponseBody(limit(log.getOriginalResponseBody(), limit));
    }

    /**
     * 清除不应长期保存的正文。供 {@code apply} 使用。
     *
     * @param log 模块调用日志
     */
    private void clearContent(RuleRuntimeCallLog log) {
        log.setRequestHeaders(null);
        log.setRequestParams(null);
        log.setRequestBody(null);
        log.setRawRequestBody(null);
        log.setRawRequestMetadata(null);
        log.setOriginalRequestBody(null);
        log.setTraceSteps(null);
        log.setResponseBody(null);
        log.setRawResponseBody(null);
        log.setRawResponseMetadata(null);
        log.setOriginalResponseBody(null);
    }

    /**
     * 限制可保留内容的大小。供 {@code apply} 使用。
     *
     * @param value 待处理的原值
     * @param maxBytes 最大字节数
     * @return 限制，无可用值时返回 null
     */
    private String limit(String value, int maxBytes) {
        if (value == null || value.getBytes(StandardCharsets.UTF_8).length <= maxBytes) return value;
        return null;
    }
}
