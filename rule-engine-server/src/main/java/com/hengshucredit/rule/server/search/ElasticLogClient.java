package com.hengshucredit.rule.server.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/** Versioned monthly indices. Retrying an event always addresses the same concrete document. */
@Component
@ConditionalOnProperty(name = "rule-engine.search.enabled", havingValue = "true")
public class ElasticLogClient {
    public static final String EXECUTION = "execution-log",
            CALL = "runtime-call",
            HISTORY = "history-feature",
            STEPS = "rule-step",
            OPERATIONS = "operations";
    private static final ScheduledThreadPoolExecutor BODY_DEADLINES = newBodyDeadlines();

    private static ScheduledThreadPoolExecutor newBodyDeadlines() {
        var timer = new ScheduledThreadPoolExecutor(1, runnable -> {
            var thread = new Thread(runnable, "es-response-deadline");
            thread.setDaemon(true);
            return thread;
        });
        timer.setRemoveOnCancelPolicy(true);
        timer.setKeepAliveTime(30, TimeUnit.SECONDS);
        timer.allowCoreThreadTimeOut(true);
        return timer;
    }

    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyy.MM");
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final URI endpoint;
    private final String prefix;
    private final String authorization;
    private final ObjectMapper json;
    private final LongAdder fallback = new LongAdder();
    private final LongAdder reads = new LongAdder();
    private volatile long retryReadAfter;
    private final ElasticLogSchema schema;
    private final Set<String> verifiedIndices = ConcurrentHashMap.newKeySet();
    private volatile Set<String> replayIndices = ConcurrentHashMap.newKeySet();
    private volatile boolean schemaVerified;

    public ElasticLogClient(
            ObjectMapper json,
            @Value("${rule-engine.search.url}") URI endpoint,
            @Value("${rule-engine.search.index-prefix:tianshu}") String prefix,
            @Value("${rule-engine.search.api-key:}") String apiKey,
            @Value("${rule-engine.search.username:}") String username,
            @Value("${rule-engine.search.password:}") String password) {
        if (endpoint.getHost() == null
                || !List.of("http", "https").contains(endpoint.getScheme())
                || endpoint.getUserInfo() != null
                || endpoint.getRawQuery() != null
                || endpoint.getRawFragment() != null
                || !prefix.matches("[a-z0-9][a-z0-9-]{0,62}"))
            throw new IllegalArgumentException("ES 服务地址或索引前缀无效");
        this.json = json;
        this.endpoint = URI.create(endpoint.toString().replaceAll("/+$", "") + "/");
        this.prefix = prefix;
        this.schema = new ElasticLogSchema(this, prefix, json, "/elasticsearch/log-mappings.json");
        this.authorization =
                !apiKey.isBlank()
                        ? "ApiKey " + apiKey
                        : username.isBlank()
                                ? null
                                : "Basic "
                                        + Base64.getEncoder()
                                                .encodeToString(
                                                        (username + ":" + password)
                                                                .getBytes(StandardCharsets.UTF_8));
    }

    public record Ref(long id, LocalDateTime time, long revision) {
        public String key() {
            return id + "@" + time;
        }

        public String stamp() {
            return key() + "#" + revision;
        }
    }

    public record Document(String kind, Ref ref, Map<String, Object> source, String documentId) {
        public Document(String kind, Ref ref, Map<String, Object> source) {
            this(kind, ref, source, ref.key());
        }
    }

    public static String date(LocalDateTime time) {
        return time == null ? null : DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(time);
    }

    /** MySQL DATETIME(6) has microsecond precision and a wider year range than ES date_nanos. */
    public static long microsAtOrAfter(LocalDateTime time) {
        return time.toEpochSecond(java.time.ZoneOffset.UTC) * 1_000_000L
                + (time.getNano() + 999L) / 1000L;
    }

    String index(String kind, LocalDateTime time) {
        if ((!ElasticLogSchema.KINDS.contains(kind) && !OPERATIONS.equals(kind))
                || time.getYear() < 1 || time.getYear() > 9999)
            throw new IllegalArgumentException("ES 日志类别或月份无效");
        return prefix + "-" + kind + "-v1-" + MONTH.format(time);
    }

    public String historyIndices() {
        return prefix + "-" + HISTORY + "-v1-*";
    }

    /** 确认 ES HTTP、认证和响应格式均可用。 */
    public void testConnection() {
        if (authorization == null) {
            if (!request("GET", "", "", false).at("/version/number").isTextual())
                throw new IllegalStateException("ES 版本响应无效");
        } else if (!request("GET", "_security/_authenticate", "", false).path("username").isTextual()) {
            throw new IllegalStateException("ES 身份响应无效");
        }
    }

    synchronized void templates() {
        schemaVerified = false;
        verifiedIndices.clear();
        Set<String> replay = ConcurrentHashMap.newKeySet();
        schema.reconcile(verifiedIndices, replay);
        replayIndices = replay;
        schemaVerified = true;
    }

    private synchronized void verifyWriteTargets(List<Document> docs) {
        if (!schemaVerified) throw new ElasticLogSchema.SchemaException("ES 日志映射尚未就绪");
        try {
            for (Document doc : docs) {
                String name = index(doc.kind(), doc.ref().time());
                if (!verifiedIndices.contains(name)) {
                    if (schema.verifyWriteTarget(name)) replayIndices.add(name);
                    verifiedIndices.add(name);
                }
            }
        } catch (ElasticLogSchema.SchemaException e) {
            schemaVerified = false;
            throw e;
        }
    }

    String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (IOException e) {
            throw new IllegalArgumentException("无法序列化检索文档", e);
        }
    }

    String bulkLine(Document document) {
        var ref = document.ref();
        return encode(
                        Map.of(
                                "index",
                                Map.of(
                                        "_index",
                                        index(document.kind(), ref.time()),
                                        "_id",
                                        document.documentId(),
                                        "version",
                                        ref.revision(),
                                        "version_type",
                                        "external_gte")))
                + "\n"
                + encode(document.source())
                + "\n";
    }

    List<Boolean> bulk(String body, List<Document> docs) {
        verifyWriteTargets(docs);
        return sendVerifiedBulk(body, docs);
    }

    List<Boolean> sendVerifiedBulk(String body, List<Document> docs) {
        JsonNode items = request("POST", "_bulk?refresh=wait_for", body, true).path("items");
        if (!items.isArray() || items.size() != docs.size())
            throw new IllegalStateException("ES 批次确认数量不符");
        List<Boolean> accepted = new ArrayList<>();
        for (int i = 0; i < docs.size(); i++) {
            var item = items.get(i).path("index");
            Document doc = docs.get(i);
            accepted.add(
                    doc.documentId().equals(item.path("_id").asText())
                            && index(doc.kind(), doc.ref().time())
                                    .equals(item.path("_index").asText())
                            && item.path("status").asInt() >= 200
                            && item.path("status").asInt() < 300
                            && item.path("_version").asLong() == doc.ref().revision()
                            && item.path("_shards").path("failed").asInt(-1) == 0
                            && item.path("_shards").path("successful").asInt() > 0);
        }
        return accepted;
    }

    /**
     * Callers already hold a permission-filtered MySQL identity and revision for every requested
     * record.
     */
    public Map<Ref, String> bodies(String kind, Collection<Ref> refs) {
        Map<Ref, String> result = new LinkedHashMap<>();
        fields(kind, refs, "body")
                .forEach(
                        (ref, source) -> {
                            if (source.path("body").isTextual())
                                result.put(ref, source.path("body").textValue());
                        });
        return result;
    }

    public Map<Ref, JsonNode> fields(String kind, Collection<Ref> refs, String fields) {
        if (refs.isEmpty() || coolingDown()) return Map.of();
        List<Ref> ordered = List.copyOf(refs);
        var keys =
                ordered.stream()
                        .map(ref -> Map.of("_index", index(kind, ref.time()), "_id", ref.key()))
                        .toList();
        try {
            var docs =
                    request(
                                    "POST",
                                    "_mget?_source_includes=stamp," + fields,
                                    encode(Map.of("docs", keys)),
                                    false)
                            .path("docs");
            Map<Ref, JsonNode> result = new LinkedHashMap<>();
            if (docs.isArray() && docs.size() == ordered.size())
                for (int i = 0; i < docs.size(); i++) {
                    var doc = docs.get(i);
                    var ref = ordered.get(i);
                    var source = doc.path("_source");
                    if (doc.path("found").asBoolean()
                            && ref.key().equals(doc.path("_id").asText())
                            && index(kind, ref.time()).equals(doc.path("_index").asText())
                            && ref.revision() == doc.path("_version").asLong()
                            && ref.stamp().equals(source.path("stamp").asText()))
                        result.put(ref, source);
                }
            reads.add(result.size());
            fallback.add(ordered.size() - result.size());
            return result;
        } catch (IllegalStateException e) {
            readFailure();
            return Map.of();
        }
    }

    /** Mapping changes do not rebuild inverted terms on documents already in the month. */
    public boolean canAggregateHistory(LocalDateTime createdAt) {
        String name = index(HISTORY, createdAt);
        return schemaVerified && verifiedIndices.contains(name) && !replayIndices.contains(name);
    }

    public JsonNode historySearch(Map<String, Object> query) {
        if (!schemaVerified || coolingDown()) return null;
        try {
            JsonNode result =
                    request(
                            "POST",
                            historyIndices() + "/_search?allow_partial_search_results=false",
                            encode(query),
                            false);
            if (!result.path("timed_out").isBoolean()
                    || result.path("timed_out").asBoolean()
                    || result.path("_shards").path("failed").asInt(-1) != 0) return null;
            reads.increment();
            return result;
        } catch (IllegalStateException e) {
            readFailure();
            return null;
        }
    }

    private boolean coolingDown() {
        return retryReadAfter != 0 && System.nanoTime() - retryReadAfter < 0;
    }

    private void readFailure() {
        fallback.increment();
        retryReadAfter = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    }

    public Map<String, Long> readMetrics() {
        return Map.of("esReads", reads.sum(), "mysqlFallbacks", fallback.sum());
    }

    enum ResourceError {
        OTHER,
        ABSENT,
        ALREADY_EXISTS
    }

    static final class HttpFailure extends IllegalStateException {
        final int status;
        final ResourceError resourceError;

        HttpFailure(int status, ResourceError resourceError) {
            super("ES HTTP " + status);
            this.status = status;
            this.resourceError = resourceError;
        }
    }

    private HttpFailure httpFailure(int status, String path, java.io.InputStream stream) {
        // Only typed, resource-specific ES errors establish absence or concurrent creation.
        // Response text and proxy errors can contain credentials or business data.
        ResourceError resourceError = ResourceError.OTHER;
        if (status == 404 || status == 400 || status == 409) {
            try {
                String resource = path.split("[?]", 2)[0];
                String name = resource.substring(resource.lastIndexOf('/') + 1);
                JsonNode error = json.readTree(stream.readNBytes(16 * 1024)).path("error");
                String type = error.path("type").asText();
                String reason = error.path("reason").asText();
                if (status == 404
                        && (resource.startsWith("_index_template/")
                                        && type.equals("resource_not_found_exception")
                                        && reason.equals(
                                                "index template matching [" + name + "] not found")
                                || resource.startsWith("_resolve/index/")
                                        && type.equals("index_not_found_exception")
                                        && name.equals(error.path("index").asText()))) {
                    resourceError = ResourceError.ABSENT;
                } else if ((status == 400 || status == 409)
                        && (resource.startsWith("_index_template/")
                                        && type.equals("illegal_argument_exception")
                                        && reason.equals(
                                                "index template [" + name + "] already exists")
                                || !resource.contains("/")
                                        && type.equals("resource_already_exists_exception")
                                        && name.equals(error.path("index").asText()))) {
                    resourceError = ResourceError.ALREADY_EXISTS;
                }
            } catch (IOException | RuntimeException ignored) {
                // A malformed response still reports the original HTTP status.
            }
        }
        return new HttpFailure(status, resourceError);
    }

    JsonNode request(String method, String path, String body, boolean ndjson) {
        Duration timeout = Duration.ofSeconds(ndjson ? 15 : 4);
        var builder =
                HttpRequest.newBuilder(endpoint.resolve(path))
                        .timeout(timeout)
                        .header(
                                "Content-Type",
                                ndjson ? "application/x-ndjson" : "application/json");
        if (authorization != null) builder.header("Authorization", authorization);
        var request = builder.method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var stream = response.body()) {
                // JDK 在收到响应头时就交付 InputStream，正文继续使用本次请求的剩余预算。
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new HttpTimeoutException("ES 响应读取超时");
                var expiry = BODY_DEADLINES.schedule(() -> {
                    try { stream.close(); } catch (IOException ignored) { }
                }, remaining, TimeUnit.NANOSECONDS);
                try {
                    if (response.statusCode() / 100 != 2)
                        throw httpFailure(response.statusCode(), path, stream);
                    JsonNode result = json.readTree(stream);
                    if (System.nanoTime() - deadline >= 0) throw new HttpTimeoutException("ES 响应读取超时");
                    if (result == null || !result.isObject())
                        throw new IllegalStateException("ES 响应格式无效");
                    return result;
                } finally {
                    expiry.cancel(false);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("ES 调用中断", e);
        } catch (IOException e) {
            throw new IllegalStateException("ES 连接或响应读取失败", e);
        }
    }
}
