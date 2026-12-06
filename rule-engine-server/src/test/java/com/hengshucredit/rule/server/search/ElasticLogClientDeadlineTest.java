package com.hengshucredit.rule.server.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

/** 代理先返回响应头后停滞；另一副本应能取得同一批文件的锁并重投。 */
public class ElasticLogClientDeadlineTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test public void interruptedResponseBodyReleasesJournalAndTheNextReplicaConfirmsTheSameId() throws Exception {
        var json = new ObjectMapper();
        var directory = folder.getRoot().toPath();
        var journal = new EngineLogJournal(directory);
        var id = UUID.randomUUID();
        assertTrue(journal.append(List.of(new EngineLogJournal.Entry(id, 1700000000000L, "node", "INFO",
                getClass().getName(), "ready", null, null))));
        var headersSent = new CountDownLatch(1);
        var releaseServer = new CountDownLatch(1);
        var acceptedId = new AtomicBoolean();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService workers = Executors.newCachedThreadPool();
        server.setExecutor(workers);
        server.createContext("/_resolve/index/qa-operations-v1-2023.11", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                headersSent.countDown();
                try { releaseServer.await(20, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        });
        server.createContext("/_bulk", exchange -> {
            try (exchange) {
                var header = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).lines().findFirst().orElseThrow();
                var metadata = json.readTree(header).get("index");
                String documentId = metadata.get("_id").asText();
                acceptedId.set(documentId.equals("ENGINE:node:" + id));
                byte[] reply = json.writeValueAsBytes(Map.of("items", List.of(Map.of("index", Map.of(
                        "_id", documentId, "_index", metadata.get("_index").asText(), "_version", 1,
                        "status", 201, "_shards", Map.of("failed", 0, "successful", 1))))));
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        server.start();
        var client = new ElasticLogClient(json, URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "qa", "", "", "");
        try {
            var timedOut = workers.submit(() -> assertThrows(IllegalStateException.class,
                    () -> journal.deliver(batch -> {
                        client.request("GET", "_resolve/index/qa-operations-v1-2023.11", "", false);
                        throw new AssertionError("不完整的响应不能确认运维日志");
                    })));
            assertTrue(headersSent.await(5, TimeUnit.SECONDS));
            // 服务仍在等待 releaseServer。已有 4 秒的普通请求预算必须结束正文读取并释放共享锁。
            assertNotNull(timedOut.get(8, TimeUnit.SECONDS));
            var next = new EngineLogJournal(directory);
            assertEquals(new EngineLogJournal.Delivery(1, 1), next.deliver(batch -> {
                var docs = batch.stream().map(OperationalEvent::document).toList();
                return client.sendVerifiedBulk(client.bulkLine(docs.get(0)), docs);
            }));
            assertTrue(acceptedId.get());
            assertEquals(0, next.deliver(batch -> { throw new AssertionError("已确认批次不应重发"); }).attempted());
        } finally {
            releaseServer.countDown();
            server.stop(0);
            workers.shutdownNow();
        }
    }
}
