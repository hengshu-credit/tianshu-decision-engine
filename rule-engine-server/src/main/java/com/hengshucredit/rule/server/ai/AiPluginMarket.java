package com.hengshucredit.rule.server.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

/** dsh-market 的只读目录适配器。安装仍由原生 profile 插件管理器完成。 */
@Component
public final class AiPluginMarket {
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);
    private static final long CACHE_MILLIS = 10 * 60 * 1000L;
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public record Category(String id, String label) {}
    public record Plugin(String name, String title, String description, String homepage, String repository,
                         String category, String categoryLabel, String version, String installSpec,
                         String dshEngine, String sourceType) {}
    public record Page(String source, String updated, int total, List<Category> categories, List<Plugin> plugins) {}
    private record Snapshot(String source, String updated, List<Category> categories, List<Plugin> plugins, long loadedAt) {}

    private final ObjectMapper json;
    private final URI source;
    private final AtomicReference<Snapshot> cached = new AtomicReference<>();

    public AiPluginMarket(ObjectMapper json,
                          @Value("${TIANSHU_DSH_MARKET_URL:https://dshmarket.com/index.json}") String sourceUrl) {
        this.json = json;
        this.source = URI.create(sourceUrl);
        if (!"https".equalsIgnoreCase(source.getScheme())) throw new IllegalArgumentException("dsh-market 目录必须使用 HTTPS");
    }

    public Page search(String query, String category, int limit, boolean refresh) {
        var snapshot = load(refresh);
        String needle = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        String selected = category == null ? "" : category.strip();
        var rows = snapshot.plugins().stream()
                .filter(item -> selected.isBlank() || selected.equals(item.category()))
                .filter(item -> needle.isBlank() || searchable(item).contains(needle))
                .sorted(Comparator.comparing(Plugin::title, String.CASE_INSENSITIVE_ORDER))
                .limit(Math.max(1, Math.min(limit, 50)))
                .toList();
        return new Page(snapshot.source(), snapshot.updated(), snapshot.plugins().size(), snapshot.categories(), rows);
    }

    private Snapshot load(boolean refresh) {
        var current = cached.get();
        if (!refresh && current != null && System.currentTimeMillis() - current.loadedAt() < CACHE_MILLIS) return current;
        try {
            var request = HttpRequest.newBuilder(source).timeout(REQUEST_TIMEOUT).header("Accept", "application/json").GET().build();
            var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8));
            if (response.statusCode() != 200) throw new IllegalArgumentException("dsh-market 目录返回 HTTP " + response.statusCode());
            var root = json.readTree(response.body());
            var parsed = parse(root);
            cached.set(parsed);
            return parsed;
        } catch (IOException | InterruptedException error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            if (current != null) return current;
            throw new IllegalArgumentException("无法读取 dsh-market 目录，请稍后重试", error);
        }
    }

    private Snapshot parse(JsonNode root) {
        var categories = new ArrayList<Category>();
        root.path("metadata").path("categories").properties().forEach(entry -> {
            String label = text(entry.getValue(), entry.getKey());
            categories.add(new Category(entry.getKey(), label));
        });
        var byId = new LinkedHashMap<String, Category>();
        categories.forEach(item -> byId.put(item.id(), item));
        var plugins = new ArrayList<Plugin>();
        for (JsonNode item : root.path("plugins")) {
            String name = text(item.path("name"), "");
            if (name.isBlank()) continue;
            String title = text(item.path("title"), name);
            String description = text(item.path("description").path("zh"), text(item.path("description").path("en"), ""));
            String homepage = text(item.path("homepage"), "");
            String repository = text(item.path("repository").path("url"), "");
            String category = text(item.path("metadata").path("category"), "");
            String categoryLabel = byId.getOrDefault(category, new Category(category, category)).label();
            JsonNode version = item.path("versions").isArray() && item.path("versions").size() > 0
                    ? item.path("versions").get(0) : null;
            String versionName = version == null ? "" : text(version.path("version"), "");
            JsonNode sourceNode = version == null ? null : version.path("source");
            String sourceType = sourceNode == null ? "" : text(sourceNode.path("type"), "");
            String installSpec = "npm".equalsIgnoreCase(sourceType) ? name : repository;
            String dshEngine = version == null ? "" : text(version.path("engines").path("dsh"), "");
            if (installSpec.isBlank()) continue;
            plugins.add(new Plugin(name, title, description, homepage, repository, category, categoryLabel,
                    versionName, installSpec, dshEngine, sourceType));
        }
        return new Snapshot(source.toString(), text(root.path("updated"), ""), List.copyOf(categories), List.copyOf(plugins), System.currentTimeMillis());
    }

    private static String text(JsonNode node, String fallback) {
        if (node == null || node.isMissingNode() || node.isNull()) return fallback;
        if (node.isObject()) {
            String localized = text(node.path("zh"), "");
            if (localized.isBlank()) localized = text(node.path("en"), "");
            if (localized.isBlank()) localized = text(node.path("title"), "");
            return localized.isBlank() ? fallback : localized;
        }
        String value = node.asText();
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String searchable(Plugin item) {
        return String.join(" ", item.name(), item.title(), item.description(), item.category(), item.categoryLabel(), item.repository())
                .toLowerCase(Locale.ROOT);
    }
}
