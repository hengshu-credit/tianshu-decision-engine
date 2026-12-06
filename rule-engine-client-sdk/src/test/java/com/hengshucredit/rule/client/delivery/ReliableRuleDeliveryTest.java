package com.hengshucredit.rule.client.delivery;

import com.hengshucredit.rule.client.auth.ClientAuthConfig;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class ReliableRuleDeliveryTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private final byte[] storageKey = new byte[32];
    private final MutableClock clock = new MutableClock();
    private final Map<String, Object> body = Map.of("params", Map.of("document", "private-original-input"));
    private Path directory;
    private int port;
    private ReliableRuleDelivery delivery;
    private HttpServer server;

    @Before public void setup() throws Exception {
        directory = temporary.newFolder().toPath();
        new java.security.SecureRandom().nextBytes(storageKey);
        try (var socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        delivery = open();
    }
    @After public void close() {
        if (server != null) server.stop(0);
        if (delivery != null) delivery.close();
    }
    private ReliableRuleDelivery open() {
        return open(Duration.ofHours(1));
    }
    private ReliableRuleDelivery open(Duration maxAge) {
        return new ReliableRuleDelivery("http://127.0.0.1:" + port, ClientAuthConfig.legacyToken("secret-transport-token"),
                "project-1", directory, storageKey, maxAge, 1000, clock, false);
    }
    private void restart() {
        delivery.close();
        delivery = open();
    }

    @Test public void offlineReconnectLostReceiptRestartAndConcurrentDuplicatesExecuteOneOrder() throws Exception {
        var submitters = Executors.newFixedThreadPool(8);
        try {
            var futures = new ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 0; i < 24; i++) futures.add(submitters.submit(() -> delivery.submit("Order_1", "Risk", body).status()));
            for (var future : futures) assertEquals("QUEUED", future.get());
        } finally { submitters.shutdownNow(); }
        assertEquals(PlatformCode.IDEMPOTENCY_CONFLICT,
                assertThrows(PlatformException.class, () -> delivery.submit("Order_1", "Other", body)).platformStatus());
        assertEquals(PlatformCode.IDEMPOTENCY_CONFLICT,
                assertThrows(PlatformException.class, () -> delivery.submit("Order_1", "Risk", Map.of("params", Map.of()))).platformStatus());
        assertTrue(delivery.processNext()); // real connection refused
        assertEquals("QUEUED", delivery.get("Order_1").status());
        clock.advance(Duration.ofMinutes(3));
        restart();
        AtomicInteger posts = new AtomicInteger(), lookups = new AtomicInteger();
        Map<String,String> remoteOrders = new java.util.concurrent.ConcurrentHashMap<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/api/rule/sync/orders/Risk", request -> {
            String key = request.getRequestHeaders().getFirst("Idempotency-Key");
            String received = new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (!"POST".equals(request.getRequestMethod()) || !"Order_1".equals(key)
                    || !"secret-transport-token".equals(request.getRequestHeaders().getFirst("X-Rule-Token"))
                    || !received.equals("{\"params\":{\"document\":\"private-original-input\"}}")) {
                request.sendResponseHeaders(400, -1); request.close(); return;
            }
            remoteOrders.putIfAbsent(key, received);
            if (posts.incrementAndGet() == 1) { request.close(); return; } // committed upstream, lost HTTP response
            respond(request, PlatformCode.RESULT_PENDING, null, "trace-1");
        });
        server.createContext("/api/rule/runtime/executions/trace-1", request -> {
            if (!"GET".equals(request.getRequestMethod())) { request.sendResponseHeaders(405, -1); request.close(); return; }
            if (request.getRequestURI().getPath().endsWith("/result")) {
                respond(request, PlatformCode.SUCCESS, "{\"success\":true,\"result\":{\"ref\":null,\"literal\":{\"$ref\":\"business-field\"},\"n\":42}}", "trace-1");
            } else {
                String disposition = lookups.incrementAndGet() == 1 ? "PENDING" : "SUCCEEDED";
                respond(request, PlatformCode.SUCCESS, "{\"traceId\":\"trace-1\",\"pollingDisposition\":\"" + disposition + "\"}", null);
            }
        });
        server.start();
        assertTrue(delivery.processNext());
        restart();
        clock.advance(Duration.ofSeconds(3));
        assertTrue(delivery.processNext());
        assertEquals("POLLING", delivery.get("Order_1").status());
        restart();
        for (int i = 0; i < 3; i++) {
            clock.advance(Duration.ofMinutes(1));
            assertTrue(delivery.processNext());
        }
        var receipt = delivery.get("Order_1");
        assertEquals("SUCCEEDED", receipt.status());
        assertEquals(42, receipt.result().at("/result/n").intValue());
        assertTrue(receipt.result().at("/result/ref").isNull());
        assertEquals("business-field", receipt.result().at("/result/literal/$ref").asText());
        restart();
        assertEquals(receipt, delivery.submit("Order_1", "Risk", body));
        assertFalse(delivery.processNext());
        assertEquals(2, posts.get());
        assertEquals(2, lookups.get());
        assertEquals(1, remoteOrders.size());
        delivery.close();
        delivery = null;
        String disk = Files.readString(directory.resolve("orders.mv.db"), StandardCharsets.ISO_8859_1);
        assertFalse(disk.contains("private-original-input"));
        assertFalse(disk.contains("secret-transport-token"));
    }

    @Test public void lostAcknowledgementPastOrderDeadlineRequiresReviewAndNeverResubmits() throws Exception {
        AtomicInteger posts = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", request -> { posts.incrementAndGet(); request.close(); });
        server.start();
        delivery.submit("ambiguous", "Risk", body);
        assertTrue(delivery.processNext());
        restart();
        clock.advance(Duration.ofHours(2));
        delivery.processNext();
        assertEquals("REVIEW", delivery.get("ambiguous").status());
        assertEquals(1, posts.get());
        assertFalse(delivery.processNext());
    }

    @Test public void missingReceiptReplaysOriginalKeyAfter37SecondsAndHoursOfDowntime() throws Exception {
        delivery.close();
        delivery = open(Duration.ofDays(1));
        Map<String,String> receipts = new java.util.concurrent.ConcurrentHashMap<>();
        AtomicInteger posts = new AtomicInteger();
        com.sun.net.httpserver.HttpHandler upstream = request -> {
            String key = request.getRequestHeaders().getFirst("Idempotency-Key");
            String original = new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String previous = receipts.putIfAbsent(key, original);
            if (previous != null && !previous.equals(original)) {
                respond(request, PlatformCode.IDEMPOTENCY_CONFLICT, null, null);
            } else if (posts.incrementAndGet() < 3) {
                request.close(); // order was durably accepted but each of the first two responses was lost
            } else respond(request, PlatformCode.SUCCESS, "{\"success\":true,\"result\":42}", "trace-original");
        };
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/api/rule/sync/orders/Risk", upstream);
        server.start();
        delivery.submit("same-order", "Risk", body);
        assertTrue(delivery.processNext());
        clock.advance(Duration.ofSeconds(37));
        assertTrue(delivery.processNext());
        assertEquals(2, posts.get());
        server.stop(0);
        clock.advance(Duration.ofHours(2));
        restart();
        assertTrue(delivery.processNext()); // genuine connection refusal retains the uncertain original order
        assertEquals("QUEUED", delivery.get("same-order").status());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/api/rule/sync/orders/Risk", upstream);
        server.start();
        clock.advance(Duration.ofSeconds(10));
        assertTrue(delivery.processNext());
        var receipt = delivery.get("same-order");
        assertEquals("SUCCEEDED", receipt.status());
        assertEquals("trace-original", receipt.traceId());
        assertEquals(42, receipt.result().get("result").asInt());
        assertEquals(Set.of("same-order"), receipts.keySet());
        assertEquals(3, posts.get());
        assertFalse(delivery.processNext());
    }

    @Test public void upstreamReviewAndFailureStopPollingAndExpiredOfflineOrderClearlyFails() throws Exception {
        AtomicInteger posts = new AtomicInteger(), gets = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/api/rule/sync/orders", request ->
                respond(request, PlatformCode.RESULT_PENDING, null, "trace-" + posts.incrementAndGet()));
        server.createContext("/api/rule/runtime/executions", request -> {
            int n = gets.incrementAndGet();
            respond(request, PlatformCode.SUCCESS, "{\"traceId\":\"trace-" + n + "\",\"status\":\"state\",\"pollingDisposition\":\""
                    + (n == 1 ? "REVIEW" : "FAILED") + "\"}", null);
        });
        server.start();
        for (var state : List.of("REVIEW", "FAILED")) {
            delivery.submit(state, "Risk", body);
            assertTrue(delivery.processNext());
            clock.advance(Duration.ofSeconds(2));
            assertTrue(delivery.processNext());
            assertEquals(state, delivery.get(state).status());
            assertFalse(delivery.processNext());
        }
        delivery.submit("unattempted", "Risk", body);
        clock.advance(Duration.ofHours(2));
        assertEquals("FAILED", delivery.get("unattempted").status());
        assertEquals(0, delivery.get("unattempted").attempts());
        assertEquals(2, posts.get());
        assertEquals(2, gets.get());
    }

    @Test public void nonSuccessResultWithReviewDispositionIsTerminalEvenOn504() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/api/rule/sync/orders", request -> respond(request, PlatformCode.RESULT_PENDING, null, "trace-1"));
        server.createContext("/api/rule/runtime/executions", request -> {
            if (request.getRequestURI().getPath().endsWith("/result")) {
                respond(request, PlatformCode.EXECUTION_UNKNOWN, "{\"traceId\":\"trace-1\",\"pollingDisposition\":\"REVIEW\"}", "trace-1");
            } else {
                respond(request, PlatformCode.SUCCESS, "{\"traceId\":\"trace-1\",\"pollingDisposition\":\"SUCCEEDED\"}", null);
            }
        });
        server.start();
        delivery.submit("review", "Risk", body);
        assertTrue(delivery.processNext());
        clock.advance(Duration.ofSeconds(2));
        assertTrue(delivery.processNext());
        assertTrue(delivery.processNext());
        assertEquals("REVIEW", delivery.get("review").status());
        assertEquals("trace-1", delivery.get("review").traceId());
        assertFalse(delivery.processNext());
    }

    @Test public void incompleteOrContradictoryImmediateResultRequiresReviewButExplicitNullIsValid() throws Exception {
        Map<String,String> variants = Map.of(
                "missing", "",
                "failed", ",\"result\":42,\"executionStatus\":\"FAILED_RETRYABLE\"",
                "unknown", ",\"result\":42,\"executionStatus\":\"OUTCOME_UNKNOWN\"",
                "pending", ",\"result\":42,\"pollingDisposition\":\"PENDING\"",
                "cross-trace", ",\"result\":42",
                "unexpected", ",\"result\":42,\"executionStatus\":\"NEW_STATUS\"",
                "code", ",\"result\":42,\"platformCode\":\"200001\"",
                "valid", ",\"result\":null,\"executionStatus\":\"SUCCESS\",\"platformCode\":\"000000\"");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/api/rule/sync/orders", request -> {
            String key = request.getRequestHeaders().getFirst("Idempotency-Key");
            if ("cross-trace".equals(key)) request.getResponseHeaders().set("X-Trace-Id", "trace-other");
            respond(request, PlatformCode.SUCCESS, "{\"success\":true" + variants.get(key) + "}", "trace-" + key);
        });
        server.start();
        for (String key : variants.keySet()) {
            delivery.submit(key, "Risk", body);
            assertTrue(delivery.processNext());
            var receipt = delivery.get(key);
            assertEquals(key, "valid".equals(key) ? "SUCCEEDED" : "REVIEW", receipt.status());
            assertEquals("cross-trace".equals(key) ? null : "trace-" + key, receipt.traceId());
            if ("valid".equals(key)) assertTrue(receipt.result().at("/result").isNull());
            else assertNull(receipt.result());
        }
        restart();
        assertFalse(delivery.processNext());
        assertEquals("REVIEW", delivery.get("missing").status());
    }

    @Test public void wrongOrderResultRetainsAcceptedTraceAndDoesNotDeliverPayload() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/api/rule/sync/orders", request -> respond(request, PlatformCode.RESULT_PENDING, null, "trace-a"));
        server.createContext("/api/rule/runtime/executions", request -> {
            if (request.getRequestURI().getPath().endsWith("/result")) {
                respond(request, PlatformCode.SUCCESS, "{\"success\":true,\"result\":42}", "trace-b");
            } else respond(request, PlatformCode.SUCCESS, "{\"pollingDisposition\":\"SUCCEEDED\"}", "trace-a");
        });
        server.start();
        delivery.submit("wrong-trace", "Risk", body);
        assertTrue(delivery.processNext());
        clock.advance(Duration.ofSeconds(2));
        assertTrue(delivery.processNext());
        assertTrue(delivery.processNext());
        var receipt = delivery.get("wrong-trace");
        assertEquals("REVIEW", receipt.status());
        assertEquals("trace-a", receipt.traceId());
        assertNull(receipt.result());
        assertFalse(delivery.processNext());
    }

    @Test public void closedStoreReturnsUnconfirmedAndWrongKeyCannotOpenStoredInputs() {
        delivery.submit("existing", "Risk", body);
        delivery.close();
        PlatformException unavailable = assertThrows(PlatformException.class, () -> delivery.submit("new", "Risk", body));
        assertEquals(PlatformCode.SERVICE_UNAVAILABLE, unavailable.platformStatus());
        storageKey[0] ^= 1;
        assertThrows(PlatformException.class, this::open);
        storageKey[0] ^= 1;
        delivery = open();
        assertEquals("QUEUED", delivery.get("existing").status());
        assertEquals(PlatformCode.RESOURCE_NOT_FOUND, assertThrows(PlatformException.class, () -> delivery.get("new")).platformStatus());
    }

    @Test public void corruptStoredResultsAreQueryableAfterRestartAndNeverSubmittedAgain() throws Exception {
        var keys = List.of("missing", "broken", "edited", "healthy");
        AtomicInteger posts = acceptSuccesses(keys);
        try (var db = openForInspection(); var sql = db.createStatement()) {
            sql.executeUpdate("UPDATE orders SET result=NULL WHERE order_key='missing'");
            sql.executeUpdate("UPDATE orders SET result='{' WHERE order_key='broken'");
            sql.executeUpdate("UPDATE orders SET result=REPLACE(result,'42','73') WHERE order_key='edited'");
        }
        delivery = open();
        for (int pass = 0; pass < 2; pass++) {
            for (String key : keys.subList(0, 3)) {
                var receipt = delivery.get(key);
                assertEquals(key, "REVIEW", receipt.status());
                assertNull(receipt.traceId()); // the checksum binds the trace to this order as well as the result
                assertNull(receipt.result());
                assertEquals(receipt, delivery.submit(key, "Risk", body));
            }
            assertEquals(42, delivery.get("healthy").result().at("/result").intValue());
            assertFalse(delivery.processNext());
            restart();
        }
        assertEquals(keys.size(), posts.get());
    }

    @Test public void identityBindingDetectsCrossOrderCopyAndRuleChangeAndMissingLegacyDigest() throws Exception {
        var keys = List.of("source", "swapped", "changed-rule", "changed-trace", "old");
        AtomicInteger posts = acceptSuccesses(keys);
        try (var db = openForInspection(); var sql = db.createStatement()) {
            // Copy a complete otherwise valid outcome including the trace and the original checksum.
            sql.executeUpdate("UPDATE orders SET (trace_id,result,result_digest)="
                    + "(SELECT trace_id,result,result_digest FROM orders WHERE order_key='source') WHERE order_key='swapped'");
            sql.executeUpdate("UPDATE orders SET rule_code='Other' WHERE order_key='changed-rule'");
            sql.executeUpdate("UPDATE orders SET trace_id='trace-other' WHERE order_key='changed-trace'");
            sql.executeUpdate("UPDATE orders SET result_digest=NULL WHERE order_key='old'");
        }
        delivery = open();
        for (String key : keys.subList(1, keys.size())) {
            assertEquals(key, "REVIEW", delivery.get(key).status());
            assertNull(delivery.get(key).result());
            assertNull(delivery.get(key).traceId());
        }
        assertEquals("SUCCEEDED", delivery.get("source").status());
        restart();
        assertEquals("REVIEW", delivery.get("swapped").status());
        assertFalse(delivery.processNext());
        assertEquals(keys.size(), posts.get());
    }

    @Test public void upgradesLegacyStoreWithoutEndorsingAnUnverifiedHistoricalResult() throws Exception {
        AtomicInteger posts = acceptSuccesses(List.of("legacy"));
        try (var db = openForInspection(); var sql = db.createStatement()) {
            sql.execute("ALTER TABLE orders DROP COLUMN result_digest");
        }
        delivery = open();
        assertEquals("REVIEW", delivery.get("legacy").status());
        assertFalse(delivery.processNext());
        delivery.submit("after-upgrade", "Risk", body);
        assertTrue(delivery.processNext());
        restart();
        assertEquals("REVIEW", delivery.get("legacy").status());
        assertEquals(42, delivery.get("after-upgrade").result().at("/result").intValue());
        assertEquals(2, posts.get());
    }

    private AtomicInteger acceptSuccesses(List<String> keys) throws IOException {
        AtomicInteger posts = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/api/rule/sync/orders", request -> {
            posts.incrementAndGet();
            respond(request, PlatformCode.SUCCESS, "{\"success\":true,\"result\":42}", "trace-" + request.getRequestHeaders().getFirst("Idempotency-Key"));
        });
        server.start();
        for (String key : keys) {
            delivery.submit(key, "Risk", body);
            assertTrue(delivery.processNext());
            assertEquals("SUCCEEDED", delivery.get(key).status());
        }
        delivery.close();
        delivery = null;
        return posts;
    }

    private java.sql.Connection openForInspection() throws java.sql.SQLException {
        String secret = Base64.getEncoder().encodeToString(storageKey);
        return java.sql.DriverManager.getConnection("jdbc:h2:file:" + directory.resolve("orders") + ";CIPHER=AES;IFEXISTS=TRUE",
                "orders", secret + " " + secret);
    }

    static void respond(HttpExchange request, PlatformCode code, String data, String trace) throws IOException {
        byte[] json = ("{\"code\":\"" + code.code() + "\",\"message\":\"" + code.message() + "\",\"success\":" + (code == PlatformCode.SUCCESS)
                + ",\"data\":" + data + (trace == null ? "" : ",\"traceId\":\"" + trace + "\"") + "}").getBytes(StandardCharsets.UTF_8);
        request.sendResponseHeaders(code.httpStatus(), json.length);
        request.getResponseBody().write(json);
        request.close();
    }

    private static class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");
        void advance(Duration amount) { now = now.plus(amount); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
