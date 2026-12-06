package com.hengshucredit.rule.server.search;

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

    public OperationalLogWriter(ElasticLogClient client, ObjectMapper json,
            @Value("${rule-engine.search.index-prefix:tianshu}") String prefix) {
        this.client = client;
        schema = new ElasticLogSchema(client, prefix, json, "/elasticsearch/operations-mappings.json");
    }

    /** A true entry confirms the exact document's index, ID, immutable revision and shard result. */
    public List<Boolean> write(List<OperationalEvent> events) {
        if (events.isEmpty()) return List.of();
        if (events.size() > 100) throw new IllegalArgumentException("运维事件批次超限");
        var docs = events.stream().map(OperationalEvent::document).toList();
        verify(docs);
        StringBuilder bulk = new StringBuilder();
        for (var doc : docs) bulk.append(client.bulkLine(doc));
        return client.sendVerifiedBulk(bulk.toString(), docs);
    }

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
