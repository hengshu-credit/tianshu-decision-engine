package com.hengshucredit.rule.server.search;

import static org.junit.Assert.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Opt-in real ES tests. Each method owns an isolated prefix and deletes only exact names. */
public class ElasticLogSchemaUpgradeIntegrationTest {
    private static final List<String> FAMILIES =
            List.of(
                    ElasticLogClient.EXECUTION, ElasticLogClient.HISTORY,
                    ElasticLogClient.STEPS, ElasticLogClient.CALL);
    private static final String OLD_MAPPING =
            """
            {"mappings":{"dynamic":"strict","properties":{
              "id":{"type":"long"},
                  "stamp":{"type":"keyword","ignore_above":32,"meta":{"owner":"local"}},
                  "frames":{"type":"nested","dynamic":false,"properties":{"key":{"type":"keyword","ignore_above":1}}},
              "site_tag":{"type":"keyword"}
            }}}
            """;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private final List<String> resources = new ArrayList<>();
    private final String prefix = "qa-log-" + UUID.randomUUID();
    private URI endpoint;
    private String user, password, apiKey;

    @Before
    public void connect() throws Exception {
        Assume.assumeTrue(Boolean.getBoolean("elasticSchema.integration"));
        endpoint = URI.create(System.getenv("RULE_SEARCH_URL"));
        assertTrue("需要独立本机测试集群", InetAddress.getByName(endpoint.getHost()).isLoopbackAddress());
        user = System.getenv().getOrDefault("RULE_SEARCH_USERNAME", "");
        password = System.getenv().getOrDefault("RULE_SEARCH_PASSWORD", "");
        apiKey = System.getenv().getOrDefault("RULE_SEARCH_API_KEY", "");
        for (String kind : FAMILIES) resources.add("_index_template/" + family(kind));
    }

    private ElasticLogClient client() {
        return new ElasticLogClient(json, endpoint, prefix, apiKey, user, password);
    }

    private String family(String kind) {
        return prefix + "-" + kind + "-v1";
    }

    private JsonNode api(String method, String path, String body) throws Exception {
        var request =
                HttpRequest.newBuilder(endpoint.resolve("/" + path))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .method(method, HttpRequest.BodyPublishers.ofString(body));
        if (!apiKey.isEmpty()) request.header("Authorization", "ApiKey " + apiKey);
        else if (!user.isEmpty())
            request.header(
                    "Authorization",
                    "Basic "
                            + Base64.getEncoder()
                                    .encodeToString(
                                            (user + ":" + password)
                                                    .getBytes(StandardCharsets.UTF_8)));
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (method.equals("DELETE") && response.statusCode() == 404) return json.nullNode();
        assertTrue(
                method + " /" + path + " -> " + response.body(), response.statusCode() / 100 == 2);
        return json.readTree(response.body());
    }

    private void create(String path, String body) throws Exception {
        resources.add(path);
        api("PUT", path, body);
    }

    @After
    public void cleanup() throws Exception {
        for (int i = resources.size() - 1; i >= 0; i--) api("DELETE", resources.get(i), "");
    }

    @Test
    public void operationsReplayUsesOneDocumentPerNodeEventAndLinksEngineTrace() throws Exception {
        var writer = new OperationalLogWriter(client(), json, prefix);
        var at = java.time.Instant.parse("2026-12-01T12:00:00Z");
        String index = family(ElasticLogClient.OPERATIONS) + "-2026.12";
        resources.add("_index_template/" + family(ElasticLogClient.OPERATIONS));
        resources.add(index);
        String node = "a".repeat(32);
        var engine = OperationalEvent.engine(UUID.randomUUID(), at, "engine-a", "WARN", "example.Worker",
                "Worker timeout after {} retries", null, "integration-trace");
        var python = OperationalEvent.python(node, json.createObjectNode().put("nodeId", node)
                .put("eventId", "b".repeat(32)).put("occurredAtMs", at.toEpochMilli()).put("elapsedMs", 6)
                .put("mode", "ONLINE").put("stage", "INFER_COMPLETE").put("outcome", "TIMEOUT")
                .put("traceId", "integration-trace").put("projectId", "4").put("modelId", "9")
                .put("exceptionMessage", "private-canary").put("inputBytes", 36));
        assertEquals(List.of(true, true), writer.write(List.of(engine, python)));
        assertEquals(List.of(true, true), new OperationalLogWriter(client(), json, prefix).write(List.of(engine, python)));
        var result = api("POST", index + "/_search", """
                {"query":{"term":{"trace_id":"integration-trace"}}}
                """);
        assertEquals(2, result.at("/hits/total/value").intValue());
        assertFalse(result.toString().contains("private-canary"));
        var match = api("POST", index + "/_search", """
                {"query":{"bool":{"filter":[{"term":{"stage":"INFER_COMPLETE"}},{"term":{"project_id":4}},
                {"term":{"node_id":"%s"}}]}}}
                """.formatted(node));
        assertEquals(1, match.at("/hits/total/value").intValue());
        assertEquals(36, match.at("/hits/hits/0/_source/input_bytes").intValue());
    }

    @Test
    public void freshTemplatesApplyToEveryFamilyAndNewMonth() throws Exception {
        client().templates();
        for (String kind : FAMILIES) {
            String name = family(kind);
            var template =
                    api("GET", "_index_template/" + name, "")
                            .at("/index_templates/0/index_template");
            assertEquals(name + "-*", template.at("/index_patterns/0").asText());
            assertEquals(prefix + "-log-replicas-v1", template.at("/composed_of/0").asText());
            assertEquals("strict", template.at("/template/mappings/dynamic").asText());
            String index = name + "-2031.03";
            create(index, "{}");
            assertMapping(index);
        }
    }

    @Test
    public void repairsAnIncompatibleManagedTemplateBeforeAnyDocumentsAreWritten()
            throws Exception {
        String name = family(ElasticLogClient.CALL);
        api(
                "PUT",
                "_index_template/" + name,
                """
                {"index_patterns":["%s-*"],"template":{"mappings":{
                  "_source":{"enabled":false},"properties":{"id":{"type":"keyword"},
                    "frames":{"type":"object"},
                    "local_label":{"type":"keyword"}}}}}
                """
                        .formatted(name));
        client().templates();
        String index = name + "-2032.12";
        create(index, "{}");
        assertMapping(index);
        String doc = "{\"id\":31,\"local_label\":\"kept\"}";
        api("PUT", index + "/_doc/verify", doc);
        assertEquals(json.readTree(doc), api("GET", index + "/_doc/verify", "").get("_source"));
    }

    @Test
    public void futureVersionIsPreservedAndItsIncompatibleEffectiveMappingBlocksStartup()
            throws Exception {
        client().templates();
        String name = family(ElasticLogClient.EXECUTION);
        String path = "_index_template/" + name;
        var template = (ObjectNode) api("GET", path, "").at("/index_templates/0/index_template");
        ((ObjectNode) template.get("_meta")).put("tianshu_log_schema_version", 1000);
        api("PUT", path, template.toString());
        client().templates();
        assertEquals(template, api("GET", path, "").at("/index_templates/0/index_template"));
        ((ObjectNode) template.at("/template/mappings/properties")).remove("started_micros");
        api("PUT", path, template.toString());
        var failure = assertThrows(IllegalStateException.class, () -> client().templates());
        assertTrue(failure.toString(), failure.toString().contains("started_micros"));
        assertEquals(template, api("GET", path, "").at("/index_templates/0/index_template"));
    }

    @Test
    public void concurrentUpgradeRepairsOldMonthsAndPreservesDocumentsAndReplicaPolicy()
            throws Exception {
        String name = family(ElasticLogClient.EXECUTION);
        String older = name + "-2019.01", newer = name + "-2022.02";
        String outside = name + "-archive",
                otherPrefix = prefix + "-other-execution-log-v1-2019.01";
        for (String index : List.of(older, newer, outside, otherPrefix)) create(index, OLD_MAPPING);
        var outsideMapping = api("GET", outside + "/_mapping", "");
        var otherMapping = api("GET", otherPrefix + "/_mapping", "");
        var document = "{\"id\":12,\"frames\":[{\"key\":\"step\"}],\"site_tag\":\"keep\"}";
        api("PUT", older + "/_doc/saved?refresh=true", document);
        String component = prefix + "-log-replicas-v1";
        create(
                "_component_template/" + component,
                """
                {"template":{"settings":{"index":{"number_of_replicas":"0"}}}}
                """);
        api(
                "PUT",
                "_index_template/" + name,
                """
                {"index_patterns":["%s-*"],"composed_of":["%s"],"_meta":{"owner":"qa"},
                 "template":{"settings":{"index.refresh_interval":"7s"},
                             "mappings":{"dynamic":"strict","properties":{"site_tag":{"type":"keyword"}}}}}
                """
                        .formatted(name, component));
        // Delete the dependent template before the owned component in cleanup.
        resources.add("_index_template/" + name);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a =
                    pool.submit(
                            () -> {
                                start.await();
                                client().templates();
                                return true;
                            });
            var b =
                    pool.submit(
                            () -> {
                                start.await();
                                client().templates();
                                return true;
                            });
            start.countDown();
            assertTrue(a.get(60, TimeUnit.SECONDS));
            assertTrue(b.get(60, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertMapping(older);
        assertMapping(newer);
        var oldFields = api("GET", older + "/_mapping", "").get(older).at("/mappings/properties");
        assertEquals(1024, oldFields.at("/stamp/ignore_above").intValue());
        assertEquals("local", oldFields.at("/stamp/meta/owner").textValue());
        assertEquals(
                Integer.MAX_VALUE,
                oldFields.at("/frames/properties/key/ignore_above").asInt(Integer.MAX_VALUE));
        assertEquals(json.readTree(document), api("GET", older + "/_doc/saved", "").get("_source"));
        assertEquals(outsideMapping, api("GET", outside + "/_mapping", ""));
        assertEquals(otherMapping, api("GET", otherPrefix + "/_mapping", ""));
        String future = name + "-2030.11";
        create(future, "{}");
        assertMapping(future);
        var settings = api("GET", future + "/_settings", "").get(future).at("/settings/index");
        assertEquals("0", settings.path("number_of_replicas").asText());
        assertEquals("7s", settings.path("refresh_interval").asText());
        var template =
                api("GET", "_index_template/" + name, "").at("/index_templates/0/index_template");
        assertEquals("qa", template.at("/_meta/owner").asText());
        assertEquals(
                "keyword", template.at("/template/mappings/properties/site_tag/type").asText());
        var restarted =
                new ElasticLogClient(json, endpoint, prefix, apiKey, user, password) {
                    @Override
                    JsonNode request(String method, String path, String body, boolean ndjson) {
                        assertTrue(
                                "已完成升级的集群不应再次写入 " + method + " " + path,
                                method.equals("GET")
                                        || (method.equals("POST")
                                                && path.startsWith(
                                                        "_index_template/_simulate_index/")));
                        return super.request(method, path, body, ndjson);
                    }
                };
        restarted.templates();
        assertEquals(
                template,
                api("GET", "_index_template/" + name, "").at("/index_templates/0/index_template"));
    }

    private void assertMapping(String index) throws Exception {
        var mapping = api("GET", index + "/_mapping", "").get(index).get("mappings");
        assertEquals("strict", mapping.path("dynamic").asText());
        assertEquals("long", mapping.at("/properties/id/type").asText());
        assertEquals("nested", mapping.at("/properties/frames/type").asText());
        assertEquals("long", mapping.at("/properties/frames/properties/ruleId/type").asText());
        assertEquals(
                "double", mapping.at("/properties/numeric_fields/properties/value/type").asText());
        assertEquals("keyword", mapping.at("/properties/body/type").asText());
        assertEquals(
                json.getNodeFactory().booleanNode(false), mapping.at("/properties/body/index"));
    }

    @Test
    public void incompatibleNestedFieldKeepsTheOriginalIndexAndStoredSource() throws Exception {
        String index = family(ElasticLogClient.HISTORY) + "-2017.06";
        create(
                index,
                """
                {"mappings":{"properties":{"numeric_fields":{"type":"nested",
                 "properties":{"value":{"type":"keyword"}}}}}}
                """);
        String doc = "{\"numeric_fields\":[{\"value\":\"legacy\"}]}";
        api("PUT", index + "/_doc/saved?refresh=true", doc);
        var before = api("GET", index + "/_mapping", "");
        var failure = assertThrows(IllegalStateException.class, () -> client().templates());
        assertTrue(failure.toString(), failure.toString().contains(index));
        assertTrue(failure.toString(), failure.toString().contains("numeric_fields.value"));
        assertEquals(before, api("GET", index + "/_mapping", ""));
        assertEquals(json.readTree(doc), api("GET", index + "/_doc/saved", "").get("_source"));
    }

    @Test
    public void repairedHistoryMonthWithUnindexedDocumentsStaysOutOfAggregatesAfterRestart()
            throws Exception {
        var oldTime = LocalDateTime.of(2019, 1, 7, 0, 0);
        var goodTime = oldTime.plusMonths(1);
        var newTime = oldTime.plusMonths(2);
        var es = client();
        assertFalse(es.canAggregateHistory(oldTime));
        String oldIndex = es.index(ElasticLogClient.HISTORY, oldTime);
        String goodIndex = es.index(ElasticLogClient.HISTORY, goodTime);
        ObjectNode contract;
        try (var stream = getClass().getResourceAsStream("/elasticsearch/log-mappings.json")) {
            contract = (ObjectNode) json.readTree(stream);
        }
        var legacy = contract.deepCopy();
        legacy.put("dynamic", false);
        legacy.putObject("_meta").put("owner", "legacy-site");
        ((ObjectNode) legacy.get("properties")).remove("match_keys");
        create(oldIndex, json.writeValueAsString(Map.of("mappings", legacy)));
        String document = "{\"match_keys\":[\"historic\"]}";
        api("PUT", oldIndex + "/_doc/saved?refresh=true", document);
        create(goodIndex, json.writeValueAsString(Map.of("mappings", contract)));
        // Upgrading the execution index in this otherwise correct history month is independent.
        create(es.index(ElasticLogClient.EXECUTION, goodTime), OLD_MAPPING);
        es.templates();
        var oldMapping = api("GET", oldIndex + "/_mapping", "").get(oldIndex).get("mappings");
        assertEquals("keyword", oldMapping.at("/properties/match_keys/type").textValue());
        assertEquals("legacy-site", oldMapping.at("/_meta/owner").textValue());
        assertTrue(oldMapping.at("/_meta/tianshu_history_requires_replay").asBoolean());
        assertEquals(
                json.readTree(document), api("GET", oldIndex + "/_doc/saved", "").get("_source"));
        String match = "{\"query\":{\"term\":{\"match_keys\":\"historic\"}}}";
        assertEquals(0, api("POST", oldIndex + "/_count", match).get("count").intValue());
        assertFalse(es.canAggregateHistory(oldTime));
        assertTrue(es.canAggregateHistory(goodTime));
        assertFalse(es.canAggregateHistory(newTime));
        var ref = new ElasticLogClient.Ref(82, newTime, 1);
        var doc =
                new ElasticLogClient.Document(
                        ElasticLogClient.HISTORY, ref, Map.of("match_keys", List.of("historic")));
        String newIndex = es.index(doc.kind(), newTime);
        resources.add(newIndex);
        assertEquals(List.of(true), es.bulk(es.bulkLine(doc), List.of(doc)));
        assertEquals(1, api("POST", newIndex + "/_count", match).get("count").intValue());
        assertTrue(es.canAggregateHistory(newTime));
        var restarted = client();
        restarted.templates();
        assertFalse(restarted.canAggregateHistory(oldTime));
        assertTrue(restarted.canAggregateHistory(goodTime));
        assertTrue(restarted.canAggregateHistory(newTime));
    }

    @Test
    public void higherPriorityTemplateForNextMonthBlocksVerification() throws Exception {
        String name = family(ElasticLogClient.CALL);
        String nextMonth =
                YearMonth.now().plusMonths(1).format(DateTimeFormatter.ofPattern("yyyy.MM"));
        String index = name + "-" + nextMonth;
        create(
                "_index_template/" + prefix + "-shadow",
                """
                {"index_patterns":["%s"],"priority":700,"template":{
                  "mappings":{"properties":{"trace_id":{"type":"long"}}}}}
                """
                        .formatted(index));
        var failure = assertThrows(IllegalStateException.class, () -> client().templates());
        assertTrue(failure.toString(), failure.toString().contains(index));
    }

    @Test
    public void monthlyAliasCannotUpgradeOrWriteThroughToAnotherIndex() throws Exception {
        var es = client();
        es.templates();
        String target = prefix + "-external-store";
        var ref = new ElasticLogClient.Ref(71L, LocalDateTime.of(2016, 5, 1, 0, 0), 1);
        var doc =
                new ElasticLogClient.Document(
                        ElasticLogClient.HISTORY, ref, Map.of("stamp", ref.stamp()));
        String alias = es.index(doc.kind(), ref.time());
        create(
                target,
                """
                {"aliases":{"%s":{}},"mappings":{"properties":{"site":{"type":"keyword"}}}}
                """
                        .formatted(alias));
        var original = api("GET", target + "/_mapping", "");
        assertThrows(IllegalStateException.class, () -> es.bulk(es.bulkLine(doc), List.of(doc)));
        var failure = assertThrows(IllegalStateException.class, () -> client().templates());
        assertTrue(failure.toString(), failure.toString().contains(alias));
        assertEquals(original, api("GET", target + "/_mapping", ""));
        assertEquals(0, api("GET", target + "/_count", "").get("count").intValue());
    }

    @Test
    public void dataStreamWithMonthlyNameKeepsItsBackingIndexAndContents() throws Exception {
        String stream = family(ElasticLogClient.STEPS) + "-2015.07";
        create(
                "_index_template/" + prefix + "-data-stream",
                """
                {"index_patterns":["%s"],"priority":600,"data_stream":{},
                 "template":{"mappings":{"properties":{"@timestamp":{"type":"date"}}}}}
                """
                        .formatted(stream));
        create("_data_stream/" + stream, "");
        String doc = "{\"@timestamp\":\"2015-07-01T00:00:00Z\"}";
        api("PUT", stream + "/_create/keep?refresh=true", doc);
        var before = api("GET", stream + "/_mapping", "");
        var failure = assertThrows(IllegalStateException.class, () -> client().templates());
        assertTrue(failure.toString(), failure.toString().contains(stream));
        assertEquals(before, api("GET", stream + "/_mapping", ""));
        assertEquals(
                json.readTree(doc), api("GET", stream + "/_search", "").at("/hits/hits/0/_source"));
    }

    @Test
    public void competingFirstWritesCreateOnePhysicalMonthAndKeepBothEvents() throws Exception {
        var barrier = new CyclicBarrier(2);
        String index = family(ElasticLogClient.EXECUTION) + "-2011.04";
        resources.add(index);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var results = new ArrayList<java.util.concurrent.Future<List<Boolean>>>();
            for (long id : List.of(11L, 12L)) {
                var es =
                        new ElasticLogClient(json, endpoint, prefix, apiKey, user, password) {
                            @Override
                            JsonNode request(
                                    String method, String path, String body, boolean ndjson) {
                                if (method.equals("PUT") && path.equals(index)) {
                                    try {
                                        barrier.await(10, TimeUnit.SECONDS);
                                    } catch (Exception e) {
                                        throw new AssertionError("两个实例需要同时创建月索引", e);
                                    }
                                }
                                return super.request(method, path, body, ndjson);
                            }
                        };
                es.templates();
                var ref = new ElasticLogClient.Ref(id, LocalDateTime.of(2011, 4, 2, 0, 0), 1);
                var doc =
                        new ElasticLogClient.Document(
                                ElasticLogClient.EXECUTION, ref, Map.of("stamp", ref.stamp()));
                results.add(pool.submit(() -> es.bulk(es.bulkLine(doc), List.of(doc))));
            }
            for (var result : results)
                assertEquals(List.of(true), result.get(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(2, api("GET", index + "/_count", "").get("count").intValue());
        assertMapping(index);
    }

    @Test
    public void firstWriteToAnUnseenMonthRequiresItsActualEffectiveMapping() throws Exception {
        var es = client();
        es.templates();
        var ref = new ElasticLogClient.Ref(91L, LocalDateTime.of(2033, 10, 4, 0, 0), 1);
        var doc =
                new ElasticLogClient.Document(
                        ElasticLogClient.CALL, ref, Map.of("stamp", ref.stamp()));
        String index = es.index(doc.kind(), ref.time());
        String shadow = "_index_template/" + prefix + "-write-shadow";
        create(
                shadow,
                """
                {"index_patterns":["%s"],"priority":700,"template":{
                  "mappings":{"properties":{"stamp":{"type":"long"}}}}}
                """
                        .formatted(index));
        resources.add(index);
        assertThrows(IllegalStateException.class, () -> es.bulk(es.bulkLine(doc), List.of(doc)));
        assertEquals(0, api("GET", "_resolve/index/" + index + "*", "").path("indices").size());
        api("DELETE", shadow, "");
        es.templates();
        assertEquals(List.of(true), es.bulk(es.bulkLine(doc), List.of(doc)));
        assertMapping(index);
        assertEquals(
                ref.stamp(),
                api("GET", index + "/_doc/" + ref.key(), "").at("/_source/stamp").asText());
    }
}
