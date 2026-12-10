package com.hengshucredit.rule.server.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Creates Discover objects in the configured space independently of MySQL/ES log delivery. */
@Component
@ConditionalOnProperty(name = "rule-engine.search.enabled", havingValue = "true")
public class KibanaDiscoverSetup {
    private static final Logger LOG = LoggerFactory.getLogger(KibanaDiscoverSetup.class);
    private static final String VIEWS = "/api/data_views";
    private static final String VIEW = VIEWS + "/data_view";
    private static final String INDEX_REF = "kibanaSavedObjectMeta.searchSourceJSON.index";
    private static final String SEARCH_DESCRIPTION = "天枢自动维护的订单历史。按订单号或追踪号筛选执行与调用记录。";
    private final ObjectMapper json;
    private final String prefix;
    private final String publicBase;
    private final String apiBase;
    private final String authorization;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "kibana-discover-setup");
        thread.setDaemon(true);
        return thread;
    });

    private enum Status { DISABLED, CONFIG_ERROR, PENDING, CHECKING, RETRYING, READY }
    private record Outcome(Status status, String error) {}
    private volatile Outcome outcome;

    public KibanaDiscoverSetup(ObjectMapper json, Environment env) {
        this.json = json;
        prefix = env.getProperty("rule-engine.search.index-prefix", "tianshu");
        String address = env.getProperty("KIBANA_PUBLIC_URL", "");
        publicBase = baseUrl(address);
        String internal = env.getProperty("KIBANA_INTERNAL_URL", "");
        apiBase = internal.isBlank() ? publicBase : baseUrl(internal);
        authorization = authorization(env);
        if (address.isBlank()) outcome = new Outcome(Status.DISABLED, null);
        else if (publicBase == null || apiBase == null || !prefix.matches("[a-z0-9][a-z0-9-]{0,62}"))
            outcome = new Outcome(Status.CONFIG_ERROR, "Kibana 地址或索引前缀无效");
        else if (authorization == null)
            outcome = new Outcome(Status.CONFIG_ERROR, "Kibana 配置需要 API Key 或完整的用户名和密码");
        else outcome = new Outcome(Status.PENDING, null);
    }

    static String baseUrl(String address) {
        if (address == null || address.isBlank()) return null;
        try {
            URI url = URI.create(address.trim());
            if (("https".equalsIgnoreCase(url.getScheme()) || "http".equalsIgnoreCase(url.getScheme()))
                    && url.getHost() != null && url.getRawUserInfo() == null && url.getPort() <= 65535
                    && url.getRawQuery() == null && url.getRawFragment() == null)
                return url.toASCIIString().replaceAll("/+$", "");
        } catch (IllegalArgumentException ignored) {
            // The supplied URL may contain a secret.
        }
        return null;
    }

    private static String authorization(Environment env) {
        String key = env.getProperty("KIBANA_SETUP_API_KEY", "");
        String user = env.getProperty("KIBANA_SETUP_USERNAME", "");
        String password = env.getProperty("KIBANA_SETUP_PASSWORD", "");
        if (key.isEmpty() && user.isEmpty() && password.isEmpty()) {
            key = env.getProperty("rule-engine.search.api-key", "");
            user = env.getProperty("rule-engine.search.username", "");
            password = env.getProperty("rule-engine.search.password", "");
        }
        if (!key.isBlank()) return "ApiKey " + key;
        if (user.isBlank() || password.isBlank()) return null;
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (outcome.status() == Status.PENDING) worker.execute(this::attempt);
        else if (outcome.status() == Status.CONFIG_ERROR) LOG.warn("Discover 配置未就绪 ({})", outcome.error());
    }

    public boolean enabled() {
        return outcome.status() != Status.DISABLED;
    }

    /** 使用 Discover 的只读接口验证实际空间和访问凭据。 */
    public void testConnection() throws IOException, InterruptedException {
        if (outcome.status() == Status.DISABLED) throw new IOException("Kibana 未配置");
        if (outcome.status() == Status.CONFIG_ERROR) throw new IOException(outcome.error());
        if (!api("GET", VIEWS, null, false).path("data_view").isArray())
            throw new SetupFailure("Kibana 数据视图列表格式无效");
    }

    void attempt() {
        Outcome previous = outcome;
        if (previous.status() != Status.PENDING && previous.status() != Status.RETRYING) return;
        outcome = new Outcome(Status.CHECKING, null);
        try {
            ensureSearch(ensureDataView());
            outcome = new Outcome(Status.READY, null);
            LOG.info("Kibana 订单历史 Discover 会话已就绪");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failure) {
            // Proxy bodies and client exceptions can echo credentials or raw user data.
            String reason = failure instanceof SetupFailure ? failure.getMessage() : failure.getClass().getSimpleName();
            outcome = new Outcome(Status.RETRYING, reason);
            if (!reason.equals(previous.error())) LOG.warn("Kibana Discover 配置将重试 ({})", reason);
            if (!worker.isShutdown()) worker.schedule(this::attempt, 30, TimeUnit.SECONDS);
        }
    }

    private String ensureDataView() throws IOException, InterruptedException {
        String id = prefix + "-execution-and-call-logs";
        String name = "执行与调用日志（" + prefix + "）";
        String title = prefix + "-" + ElasticLogClient.EXECUTION + "-v1-*,"
                + prefix + "-" + ElasticLogClient.CALL + "-v1-*";
        JsonNode views = api("GET", VIEWS, null, false).path("data_view");
        if (!views.isArray()) throw new SetupFailure("Kibana 数据视图列表格式无效");
        String selected = null;
        for (JsonNode view : views) {
            String candidate = view.path("id").asText();
            if (id.equals(candidate)) {
                selected = id;
                break;
            }
            if (name.equals(view.path("name").asText())) selected = candidate;
        }
        JsonNode actual;
        if (selected == null) {
            selected = id;
            try {
                actual = api("POST", VIEW, Map.of("data_view", Map.of("id", id, "name", name, "title", title,
                        "timeFieldName", "created_at", "allowNoIndex", true)), false).path("data_view");
            } catch (SetupFailure creation) {
                if (creation.status != 400 && creation.status != 409) throw creation;
                // Kibana 8.17 can persist the view before returning 400 while setting the space default.
                // A concurrent server can also create it first. Only trust the object read at our exact ID.
                try {
                    actual = api("GET", VIEW + "/" + id, null, false).path("data_view");
                } catch (IOException readback) {
                    creation.addSuppressed(readback);
                    throw creation;
                }
                if (matchesView(actual, id, title)) return id;
                throw creation;
            }
        } else {
            if (selected.isBlank() || ".".equals(selected) || "..".equals(selected))
                throw new SetupFailure("Kibana 数据视图 ID 无效");
            actual = api("GET", VIEW + "/" + UriUtils.encode(selected, StandardCharsets.UTF_8), null, false).path("data_view");
        }
        if (!matchesView(actual, selected, title))
            throw new SetupFailure("同 ID 或同名数据视图的索引或时间字段不符");
        return selected;
    }

    private static boolean matchesView(JsonNode view, String id, String title) {
        return id.equals(view.path("id").asText()) && title.equals(view.path("title").asText())
                && "created_at".equals(view.path("timeFieldName").asText());
    }

    private void ensureSearch(String viewId) throws IOException, InterruptedException {
        String id = prefix + "-order-history";
        String path = "/api/saved_objects/search/" + id;
        JsonNode search = api("GET", path, null, true);
        Map<String, String> reference = Map.of("type", "index-pattern", "name", INDEX_REF, "id", viewId);
        String source = """
                {"indexRefName":"kibanaSavedObjectMeta.searchSourceJSON.index","query":{"language":"kuery","query":""},"filter":[]}
                """.trim();
        Map<String, Object> attributes = Map.of(
                "title", "订单历史（" + prefix + "）",
                "description", SEARCH_DESCRIPTION,
                "columns", List.of("created_at", "order_no", "trace_id", "rule_code", "module_type",
                        "action_type", "target_code", "call_id", "attempt_no", "success", "cost_ms"),
                "sort", List.of(List.of("created_at", "asc")),
                "timeRestore", true,
                "timeRange", Map.of("from", "1970-01-01T00:00:00.000Z", "to", "now+1d"),
                "kibanaSavedObjectMeta", Map.of("searchSourceJSON", source));
        var references = List.of(reference);
        if (search == null) {
            api("POST", path, Map.of("attributes", attributes, "references", references), false);
        } else {
            if (matches(search, attributes, references)) return;
            if (!SEARCH_DESCRIPTION.equals(search.at("/attributes/description").asText()))
                throw new SetupFailure("同 ID 的 Discover 会话已被其他对象占用");
            String version = search.path("version").asText();
            if (version.isBlank()) throw new SetupFailure("缺少 Discover 会话并发版本");
            api("PUT", path, Map.of("attributes", attributes, "references", references, "version", version), false);
        }
        // Re-read what Kibana persisted after migrations and any competing server's update.
        if (!matches(api("GET", path, null, false), attributes, references))
            throw new SetupFailure("Discover 会话写入后复核失败");
    }

    private boolean matches(JsonNode search, Map<String, Object> attributes, List<Map<String, String>> references) {
        if (!(prefix + "-order-history").equals(search.path("id").asText()) || !"search".equals(search.path("type").asText())
                || !json.valueToTree(references).equals(search.path("references"))) return false;
        for (var entry : attributes.entrySet())
            if (!json.valueToTree(entry.getValue()).equals(search.path("attributes").path(entry.getKey()))) return false;
        return true;
    }

    /** Creation never overwrites. Updates use the version observed by this server. */
    private JsonNode api(String method, String path, Object body, boolean optional) throws IOException, InterruptedException {
        var builder = HttpRequest.newBuilder(URI.create(apiBase + path)).timeout(Duration.ofSeconds(12))
                .header("Authorization", authorization).header("kbn-xsrf", "tianshu").header("Accept", "application/json");
        if (body != null) builder.header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        var response = http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        if (optional && response.statusCode() == 404) return null;
        if (response.statusCode() / 100 != 2) throw new SetupFailure(response.statusCode());
        JsonNode result = json.readTree(response.body());
        if (result == null || !result.isObject()) throw new SetupFailure("Kibana 响应格式无效");
        return result;
    }

    private static final class SetupFailure extends IOException {
        private static final long serialVersionUID = 1L;
        final int status;
        SetupFailure(String message) {
            super(message);
            status = 0;
        }
        SetupFailure(int status) {
            super("Kibana HTTP " + status);
            this.status = status;
        }
    }

    void addMetrics(Map<String, Object> metrics) {
        Outcome snapshot = outcome;
        metrics.put("kibanaStatus", snapshot.status().name());
        if (snapshot.error() != null) metrics.put("kibanaLastError", snapshot.error());
        if (snapshot.status() == Status.READY)
            metrics.put("kibanaUrl", publicBase + "/app/discover#/view/" + prefix + "-order-history");
    }

    @PreDestroy
    public void close() {
        worker.shutdownNow();
    }
}
