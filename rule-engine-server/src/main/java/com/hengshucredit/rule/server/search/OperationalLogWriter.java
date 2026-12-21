package com.hengshucredit.rule.server.search;

import com.hengshucredit.rule.core.trace.ServiceTrace;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Java 和 Python 的后台消费者共用同一运维索引；它独立于业务日志的 MySQL 待办。 */
@Service
@ConditionalOnProperty(name = "rule-engine.search.enabled", havingValue = "true")
public class OperationalLogWriter {
    private final ElasticLogClient client;
    private final ElasticLogSchema schema;
    private final Set<String> verified = new HashSet<>();
    private boolean reconciled;
    private long retryAfter;

    /**
     * 使用独立的运维日志契约初始化写入器。
     *
     * @param client Elasticsearch日志客户端
     * @param json 序列化请求和解析响应的对象映射器
     * @param prefix 索引名称前缀
     */
    public OperationalLogWriter(ElasticLogClient client, ObjectMapper json,
            @Value("${rule-engine.search.index-prefix:tianshu}") String prefix) {
        this.client = client;
        schema = new ElasticLogSchema(client, prefix, json, "/elasticsearch/operations-mappings.json");
    }

    /**
     * 核验目标月索引后批量写入，逐项核实索引、身份、不可变修订和分片结果。
     *
     * @param events 单批最多一百个运维事件
     * @return 与事件顺序一致的逐项确认标记
     */
    public List<Boolean> write(List<OperationalEvent> events) {
        if (events.isEmpty()) return List.of();
        if (events.size() > 100) throw new IllegalArgumentException("运维事件批次超限");
        var docs = events.stream().map(OperationalEvent::document).toList();
        verify(docs);
        StringBuilder bulk = new StringBuilder();
        for (var doc : docs) bulk.append(client.bulkLine(doc));
        var confirmed = client.sendVerifiedBulk(bulk.toString(), docs);
        if (ServiceTrace.enabled()) {
            for (int i = 0; i < docs.size(); i++) {
                var source = docs.get(i).source();
                if (Boolean.TRUE.equals(confirmed.get(i)) && "PYTHON_RUNTIME".equals(source.get("source"))) {
                    ServiceTrace.event("python_lifecycle", "INFO", "lifecycle", source);
                }
            }
        }
        return confirmed;
    }

    /**
     * 检查运维模板和首次写入的月份，异常时清理核验记录并等待十秒再试。
     *
     * @param docs 按请求次序排列的待写文档
     */
    private synchronized void verify(List<ElasticLogClient.Document> docs) {
        if (retryAfter != 0 && System.nanoTime() - retryAfter < 0)
            throw new IllegalStateException("运维索引结构等待重试");
        try {
            if (!reconciled) {
                schema.reconcile(ElasticLogClient.OPERATIONS, verified, new HashSet<>());
                reconciled = true;
            }
            for (var doc : docs) {
                String name = client.index(doc.kind(), doc.ref().time());
                if (!verified.contains(name)) {
                    schema.verifyWriteTarget(name);
                    verified.add(name);
                }
            }
            retryAfter = 0;
        } catch (RuntimeException failure) {
            verified.clear();
            reconciled = false;
            retryAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            throw failure;
        }
    }
}
