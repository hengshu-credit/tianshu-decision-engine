package com.hengshucredit.rule.server.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.protobuf.ByteString;
import com.hengshucredit.rule.server.python.protocol.Document;
import com.hengshucredit.rule.server.python.protocol.LifecycleAckRequest;
import com.hengshucredit.rule.server.python.protocol.LifecycleReadRequest;
import com.hengshucredit.rule.server.python.protocol.PythonRuntimeGrpc;
import com.hengshucredit.rule.server.service.python.PythonRuntimeClient;
import com.sun.net.httpserver.HttpServer;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.Assert.*;

public class PythonLifecycleDeliveryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ONE = "1".repeat(32), TWO = "2".repeat(32);
    private static final String INDEX = "qa-operations-v1-2026.12";
    private static final Instant TIME = Instant.parse("2026-12-01T00:01:00Z");

    private static class Node extends PythonRuntimeGrpc.PythonRuntimeImplBase implements AutoCloseable {
        final String id;
        final Server server;
        final List<String> pending;
        final List<LifecycleAckRequest> acks = new ArrayList<>();
        boolean failAck;

        Node(String id, String... events) throws Exception {
            this.id = id;
            pending = new ArrayList<>(List.of(events));
            server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0)).addService(this).build().start();
        }

        @Override public synchronized void readLifecycleEvents(LifecycleReadRequest req, StreamObserver<Document> observer) {
            var batch = JSON.createObjectNode().put("nodeId", id).put("droppedSinceStart", 3);
            ArrayNode events = batch.putArray("events");
            pending.stream().limit(req.getLimit()).forEach(event -> events.addObject().put("eventId", event)
                    .put("nodeId", id).put("occurredAtMs", TIME.toEpochMilli()).put("elapsedMs", 17)
                    .put("stage", "WORKER_REPLACE").put("outcome", "TIMEOUT").put("mode", "ONLINE")
                    .put("projectId", "9").put("inputBytes", 123).put("exceptionMessage", "private-canary"));
            reply(batch, observer);
        }

        @Override public synchronized void ackLifecycleEvents(LifecycleAckRequest req, StreamObserver<Document> observer) {
            acks.add(req);
            if (failAck) {
                failAck = false;
                observer.onError(Status.UNAVAILABLE.asRuntimeException());
                return;
            }
            int size = pending.size();
            if (id.equals(req.getNodeId())) pending.removeAll(req.getEventIdsList());
            reply(JSON.createObjectNode().put("acknowledged", size - pending.size()), observer);
        }

        private void reply(ObjectNode result, StreamObserver<Document> observer) {
            observer.onNext(Document.newBuilder().setJson(ByteString.copyFromUtf8(result.toString())).build());
            observer.onCompleted();
        }
        String endpoint() { return "127.0.0.1:" + server.getPort(); }
        @Override public void close() { server.shutdownNow(); }
    }

    @Test(timeout = 30000)
    public void partialBulkAndLostAckReplayOnlyUnconfirmedNodeScopedEvents() throws Exception {
        AtomicBoolean reject = new AtomicBoolean(true);
        var sent = new CopyOnWriteArrayList<String>();
        List<String> bodies = new CopyOnWriteArrayList<>();
        HttpServer es = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        es.createContext("/_bulk", exchange -> {
            try (exchange) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                bodies.add(body);
                var result = JSON.createObjectNode();
                ArrayNode items = result.putArray("items");
                List<String> lines = body.lines().toList();
                for (int i = 0; i < lines.size(); i += 2) {
                    var header = JSON.readTree(lines.get(i)).get("index");
                    String id = header.path("_id").asText();
                    sent.add(id);
                    ObjectNode item = items.addObject().putObject("index");
                    item.put("_index", header.get("_index").asText()).put("_id", id).put("_version", 1)
                            .put("status", id.endsWith(TWO) && reject.get() ? 429 : 201);
                    item.putObject("_shards").put("successful", 1).put("failed", 0);
                }
                byte[] response = JSON.writeValueAsBytes(result);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        es.start();
        try (var a = new Node("a".repeat(32), ONE, TWO); var b = new Node("b".repeat(32), ONE)) {
            b.failAck = true;
            var runtime = new PythonRuntimeClient(a.endpoint() + "," + b.endpoint(), "m".repeat(32), "p".repeat(32),
                    "local-test", Path.of("."), "", false, 1, 5);
            try {
                var client = new ElasticLogClient(JSON, URI.create("http://127.0.0.1:" + es.getAddress().getPort()),
                        "qa", "", "", "");
                var writer = new OperationalLogWriter(client, JSON, "qa");
                ReflectionTestUtils.setField(writer, "reconciled", true);
                ReflectionTestUtils.setField(writer, "verified", new HashSet<>(Set.of(INDEX)));
                var first = new PythonLifecycleDelivery(runtime, writer, JSON);
                first.poll();
                first.close();
                assertEquals(List.of(TWO), a.pending);
                assertEquals(List.of(ONE), b.pending);
                assertEquals(List.of(ONE), a.acks.get(0).getEventIdsList());
                assertEquals(a.id, a.acks.get(0).getNodeId());
                assertEquals(b.id, b.acks.get(0).getNodeId());
                assertEquals(2L, first.metrics().get("failedBatches").longValue());
                assertEquals(6L, first.metrics().get("reportedDropsSinceRuntimeStart").longValue());

                // Another engine instance can continue immediately with neither a local offset nor a new document ID.
                reject.set(false);
                var second = new PythonLifecycleDelivery(runtime, writer, JSON);
                second.poll();
                second.close();
                assertTrue(a.pending.isEmpty());
                assertTrue(b.pending.isEmpty());
                String aOne = "PYTHON_RUNTIME:" + a.id + ":" + ONE;
                String aTwo = "PYTHON_RUNTIME:" + a.id + ":" + TWO;
                String bOne = "PYTHON_RUNTIME:" + b.id + ":" + ONE;
                assertEquals(List.of(aOne, aTwo, bOne, aTwo, bOne), sent);
                for (String body : bodies) {
                    assertFalse(body.contains("private-canary"));
                    assertTrue(body.contains("\"project_id\":9"));
                    assertTrue(body.contains("\"input_bytes\":123"));
                }
            } finally { runtime.close(); }
        } finally { es.stop(0); }
    }

    @Test
    public void engineAndPythonShareStrictMappingAndDoNotAcceptOtherNodesEvents() throws Exception {
        UUID id = UUID.randomUUID();
        var event = OperationalEvent.engine(id, TIME, "engine-a", "WARN", "com.example.Engine",
                "retrying after {} failures", "java.io.IOException", "test-trace").document();
        assertEquals("ENGINE:engine-a:" + id, event.documentId());
        assertEquals("ENGINE_LOG", event.source().get("event_type"));
        assertEquals("java.io.IOException", event.source().get("exception_type"));
        assertEquals("test-trace", event.source().get("trace_id"));
        try (var stream = getClass().getResourceAsStream("/elasticsearch/operations-mappings.json")) {
            var mapping = JSON.readTree(stream);
            assertEquals("strict", mapping.get("dynamic").asText());
            for (String key : event.source().keySet()) assertTrue(mapping.get("properties").has(key));
            assertFalse(mapping.get("properties").has("body"));
        }
        assertThrows(IllegalArgumentException.class, () -> OperationalEvent.python("a".repeat(32),
                JSON.createObjectNode().put("nodeId", "b".repeat(32))));
    }
}
