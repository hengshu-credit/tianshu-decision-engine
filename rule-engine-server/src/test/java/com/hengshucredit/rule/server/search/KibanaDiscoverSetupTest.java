package com.hengshucredit.rule.server.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class KibanaDiscoverSetupTest {
    private static final String VIEW = "client-a-execution-and-call-logs";
    private static final String VIEW_NAME = "执行与调用日志（client-a）";
    private static final String PATTERNS = "client-a-execution-log-v1-*,client-a-runtime-call-v1-*";
    private static final String SEARCH = "client-a-order-history";
    private static final String VIEW_API = "/es/api/data_views/data_view";
    private static final String SEARCH_API = "/es/api/saved_objects/search/" + SEARCH;
    private final ObjectMapper json = new ObjectMapper();
    private final List<KibanaDiscoverSetup> instances = new ArrayList<>();
    private final List<String> writes = new CopyOnWriteArrayList<>();
    private final List<String> headers = new CopyOnWriteArrayList<>();
    private volatile JsonNode view, search;
    private volatile int status;
    private volatile int viewCreateStatus = 200;
    private volatile JsonNode viewAfterFailure;
    private final List<String> viewReads = new CopyOnWriteArrayList<>();
    private volatile CountDownLatch waitForResponse;
    private final CountDownLatch received = new CountDownLatch(1);
    private HttpServer server;
    private MockEnvironment env;

    @Before
    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        env = new MockEnvironment().withProperty("rule-engine.search.index-prefix", "client-a")
                .withProperty("KIBANA_INTERNAL_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/es/")
                .withProperty("KIBANA_PUBLIC_URL", "https://console.example/es/")
                .withProperty("rule-engine.search.api-key", "es-key");
    }

    @After
    public void stop() {
        if (waitForResponse != null) waitForResponse.countDown();
        instances.forEach(KibanaDiscoverSetup::close);
        server.stop(0);
    }

    private KibanaDiscoverSetup instance() {
        var setup = new KibanaDiscoverSetup(json, env);
        instances.add(setup);
        return setup;
    }

    private static Map<String, Object> metrics(KibanaDiscoverSetup setup) {
        var data = new LinkedHashMap<String, Object>();
        setup.addMetrics(data);
        return data;
    }

    @Test(timeout = 8000)
    public void startsInBackgroundAndRestartsWithoutRewritingEitherObject() throws Exception {
        var setup = instance();
        waitForResponse = new CountDownLatch(1);
        setup.start();
        assertTrue(received.await(3, TimeUnit.SECONDS));
        assertEquals(Map.of("kibanaStatus", "CHECKING"), metrics(setup));
        waitForResponse.countDown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!"READY".equals(metrics(setup).get("kibanaStatus")) && System.nanoTime() < deadline)
            Thread.sleep(10);
        var ready = Map.of("kibanaStatus", "READY",
                "kibanaUrl", "https://console.example/es/app/discover#/view/" + SEARCH);
        assertEquals(ready, metrics(setup));
        assertEquals(PATTERNS, view.get("title").textValue());
        assertEquals("created_at", view.get("timeFieldName").textValue());
        assertTrue(view.get("allowNoIndex").asBoolean());
        JsonNode attributes = search.get("attributes");
        assertTrue(attributes.get("timeRestore").asBoolean());
        assertEquals(json.readTree("{\"from\":\"1970-01-01T00:00:00.000Z\",\"to\":\"now+1d\"}"), attributes.get("timeRange"));
        assertEquals(json.readTree("[[\"created_at\",\"asc\"]]"), attributes.get("sort"));
        assertTrue(attributes.get("columns").toString().contains("\"order_no\""));
        assertEquals(VIEW, search.at("/references/0/id").textValue());
        assertEquals(search.at("/references/0/name").textValue(), json.readTree(
                attributes.at("/kibanaSavedObjectMeta/searchSourceJSON").textValue()).get("indexRefName").textValue());
        var restart = instance();
        restart.attempt();
        assertEquals(ready, metrics(restart));
        assertEquals(List.of(VIEW_API, SEARCH_API), writes);
        assertTrue(headers.stream().allMatch("ApiKey es-key"::equals));
    }

    @Test
    public void reusesCompatibleViewWithLegacyIdAndDedicatedCredential() {
        view = json.valueToTree(Map.of("id", "legacy-id", "name", VIEW_NAME,
                "title", PATTERNS, "timeFieldName", "created_at"));
        env.setProperty("KIBANA_SETUP_USERNAME", "setup");
        env.setProperty("KIBANA_SETUP_PASSWORD", "pw");
        var setup = instance();
        setup.attempt();
        assertEquals("READY", metrics(setup).get("kibanaStatus"));
        assertEquals("legacy-id", search.at("/references/0/id").textValue());
        assertEquals(List.of(SEARCH_API), writes);
        assertTrue(headers.stream().allMatch("Basic c2V0dXA6cHc="::equals));
    }

    @Test
    public void sameNameWithWiderIndexOrChangedTimeFieldIsNeverOverwritten() {
        for (var pair : List.of(List.of("*", "created_at"), List.of(PATTERNS, "started_at"))) {
            view = json.valueToTree(Map.of("id", "legacy", "name", VIEW_NAME,
                    "title", pair.get(0), "timeFieldName", pair.get(1)));
            var setup = instance();
            setup.attempt();
            assertEquals("RETRYING", metrics(setup).get("kibanaStatus"));
            assertFalse(metrics(setup).containsKey("kibanaUrl"));
        }
        assertTrue(writes.isEmpty());
    }

    @Test
    public void validatesConcurrentCreationAndProtectsUnrelatedSavedSearch() {
        viewCreateStatus = 409;
        viewAfterFailure = json.valueToTree(Map.of("id", VIEW, "title", PATTERNS, "timeFieldName", "created_at"));
        var setup = instance();
        setup.attempt();
        assertEquals(List.of(VIEW_API + "/" + VIEW), viewReads);
        assertEquals("READY", metrics(setup).get("kibanaStatus"));
        assertEquals(List.of(VIEW_API, SEARCH_API), writes);
        ((ObjectNode) search.at("/references/0")).put("id", "other-logs");
        ((ObjectNode) search.at("/attributes/timeRange")).put("from", "now-15m");
        var upgraded = instance();
        upgraded.attempt();
        assertEquals("READY", metrics(upgraded).get("kibanaStatus"));
        assertEquals("1970-01-01T00:00:00.000Z", search.at("/attributes/timeRange/from").asText());
        assertEquals(VIEW, search.at("/references/0/id").asText());
        ((ObjectNode) search.at("/attributes")).put("description", "independent saved search");
        var conflict = instance();
        conflict.attempt();
        assertEquals("RETRYING", metrics(conflict).get("kibanaStatus"));
        assertFalse(metrics(conflict).containsKey("kibanaUrl"));
        assertEquals(List.of(VIEW_API, SEARCH_API, SEARCH_API), writes);
    }

    @Test
    public void recoversPersistedViewAfterKibanaReturns400InTheSameAttempt() {
        viewCreateStatus = 400;
        viewAfterFailure = json.valueToTree(Map.of("id", VIEW, "title", PATTERNS, "timeFieldName", "created_at"));
        var setup = instance();
        setup.attempt();
        assertEquals("READY", metrics(setup).get("kibanaStatus"));
        assertEquals(List.of(VIEW_API + "/" + VIEW), viewReads);
        assertEquals(VIEW, search.at("/references/0/id").asText());
        assertEquals(List.of(VIEW_API, SEARCH_API), writes);
    }

    @Test
    public void preservesCreateErrorWhenReadbackIsMissingOrConflicts() {
        viewCreateStatus = 400;
        for (var candidate : List.of(Map.<String, String>of(),
                Map.of("id", VIEW, "title", "*", "timeFieldName", "created_at"),
                Map.of("id", VIEW, "title", PATTERNS, "timeFieldName", "started_at"))) {
            view = null;
            viewAfterFailure = candidate.isEmpty() ? null : json.valueToTree(candidate);
            writes.clear();
            viewReads.clear();
            var setup = instance();
            setup.attempt();
            assertEquals(Map.of("kibanaStatus", "RETRYING", "kibanaLastError", "Kibana HTTP 400"), metrics(setup));
            assertEquals(List.of(VIEW_API + "/" + VIEW), viewReads);
            assertEquals(List.of(VIEW_API), writes);
            assertNull(search);
        }
    }

    @Test
    public void forbiddenCreationNeverFallsBackToReadingTheView() {
        viewCreateStatus = 403;
        var setup = instance();
        setup.attempt();
        assertEquals("Kibana HTTP 403", metrics(setup).get("kibanaLastError"));
        assertTrue(viewReads.isEmpty());
        assertEquals(List.of(VIEW_API), writes);
    }

    @Test
    public void doesNotUseEsKeyWhenExplicitConfigurationIsIncompleteOrForbidden() {
        env.setProperty("KIBANA_SETUP_USERNAME", "incomplete");
        var incomplete = instance();
        incomplete.start();
        assertEquals("CONFIG_ERROR", metrics(incomplete).get("kibanaStatus"));
        assertTrue(headers.isEmpty());
        env.setProperty("KIBANA_SETUP_API_KEY", "dedicated");
        var denied = instance();
        status = 403;
        denied.attempt();
        assertEquals(Map.of("kibanaStatus", "RETRYING", "kibanaLastError", "Kibana HTTP 403"), metrics(denied));
        assertEquals(List.of("ApiKey dedicated"), headers);
        env.setProperty("KIBANA_PUBLIC_URL", "");
        var disabled = instance();
        disabled.start();
        assertEquals(Map.of("kibanaStatus", "DISABLED"), metrics(disabled));
        assertEquals(1, headers.size());
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            received.countDown();
            if (waitForResponse != null) {
                try { waitForResponse.await(3, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getRawPath();
            headers.add(exchange.getRequestHeaders().getFirst("Authorization"));
            if (status != 0) {
                reply(exchange, status, Map.of("message", "sensitive upstream error"));
            } else if (method.equals("GET") && path.equals("/es/api/data_views")) {
                reply(exchange, 200, Map.of("data_view", view == null ? List.of() : List.of(view)));
            } else if (method.equals("GET") && path.startsWith(VIEW_API + "/")) {
                viewReads.add(path);
                if (view != null && path.equals(VIEW_API + "/" + view.get("id").asText()))
                    reply(exchange, 200, Map.of("data_view", view));
                else reply(exchange, 404, Map.of("statusCode", 404));
            } else if (method.equals("GET") && path.equals(SEARCH_API)) {
                reply(exchange, search == null ? 404 : 200, search == null ? Map.of("statusCode", 404) : search);
            } else if (method.equals("PUT") && path.equals(SEARCH_API) && search != null) {
                writes.add(path);
                var body = (ObjectNode) json.readTree(exchange.getRequestBody());
                if (!search.get("version").equals(body.get("version"))) reply(exchange, 409, Map.of());
                else {
                    search = body.put("id", SEARCH).put("type", "search").put("version", "v2");
                    reply(exchange, 200, search);
                }
            } else if (method.equals("POST") && exchange.getRequestURI().getQuery() == null
                    && "tianshu".equals(exchange.getRequestHeaders().getFirst("kbn-xsrf"))) {
                writes.add(path);
                var body = (ObjectNode) json.readTree(exchange.getRequestBody());
                if (path.equals(VIEW_API) && view == null && !body.path("override").asBoolean()) {
                    view = viewCreateStatus == 200 ? body.get("data_view") : viewAfterFailure;
                    reply(exchange, viewCreateStatus, viewCreateStatus == 200 ? body : Map.of("statusCode", viewCreateStatus));
                } else if (path.equals(SEARCH_API) && search == null) {
                    search = body.put("id", SEARCH).put("type", "search").put("version", "v1");
                    reply(exchange, 200, search);
                } else reply(exchange, 409, Map.of());
            } else reply(exchange, 400, Map.of());
        }
    }

    private void reply(HttpExchange exchange, int code, Object object) throws IOException {
        byte[] bytes = json.writeValueAsBytes(object);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(code, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
