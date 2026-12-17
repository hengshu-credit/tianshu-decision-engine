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

/**
 * 在配置的 Kibana 空间创建或复用日志数据视图和订单历史搜索，后台重试独立于业务日志的持久化与投递。
 */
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

    /**
     * 表示 Discover 配置从禁用、待检查到就绪或等待重试的当前阶段。
     */
    private enum Status { DISABLED, CONFIG_ERROR, PENDING, CHECKING, RETRYING, READY }
    /**
     * 一轮 Discover 初始化或核对后的公开状态，供运维指标读取。
     *
     * @param status 当前配置阶段
     * @param error 可公开的问题摘要，无故障时为空
     */
    private record Outcome(Status status, String error) {}
    private volatile Outcome outcome;

    /**
     * 从环境解析 Kibana 内外地址、凭据和索引前缀，确定是否需要启动 Discover 配置。
     *
     * @param json 序列化请求和解析响应的对象映射器
     * @param env 服务启动环境
     */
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

    /**
     * 校验 Kibana HTTP(S) 地址，保留端口和基础路径，拒绝内嵌凭据和查询参数。
     *
     * @param address 原始服务地址
     * @return 去掉末尾斜杠的地址，无效时为 null
     */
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

    /**
     * 优先使用专用 Kibana 凭据，仅在全部未设置时沿用 ES 认证配置。
     *
     * @param env 服务启动环境
     * @return 可直接用于 Authorization 的请求头值，配置不全时为空
     */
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

    /**
     * 就绪后在后台检查待配置的 Discover 对象，配置有误时仅记录提示。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (outcome.status() == Status.PENDING) worker.execute(this::attempt);
        else if (outcome.status() == Status.CONFIG_ERROR) LOG.warn("Discover 配置未就绪 ({})", outcome.error());
    }

    /**
     * 区分未启用 Kibana 和已配置但尚未就绪的状态。
     *
     * @return 未明确禁用时为 true
     */
    public boolean enabled() {
        return outcome.status() != Status.DISABLED;
    }

    /**
     * 使用 Discover 的只读接口验证实际空间和访问凭据。
     *
     * @throws IOException Kibana 接口通信或响应读取失败
     * @throws InterruptedException 等待 Kibana 响应时线程被中断
     */
    public void testConnection() throws IOException, InterruptedException {
        if (outcome.status() == Status.DISABLED) throw new IOException("Kibana 未配置");
        if (outcome.status() == Status.CONFIG_ERROR) throw new IOException(outcome.error());
        if (!api("GET", VIEWS, null, false).path("data_view").isArray())
            throw new SetupFailure("Kibana 数据视图列表格式无效");
    }

    /**
     * 核对数据视图与保存的搜索，失败后间隔三十秒重试并仅记录可公开的错误分类。
     */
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

    /**
     * 复用兼容数据视图或新建后核实真实对象，并发创建时只接受精确匹配的回读结果。
     *
     * @return 可供搜索使用的数据视图 ID
     * @throws IOException Kibana 接口通信或响应读取失败
     * @throws InterruptedException 等待 Kibana 响应时线程被中断
     */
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

    /**
     * 核对视图身份、索引范围和时间字段。
     *
     * @param view 实际数据视图
     * @param id 期望的视图 ID
     * @param title 允许访问的索引范围
     * @return 三项均与预期相符时为 true
     */
    private static boolean matchesView(JsonNode view, String id, String title) {
        return id.equals(view.path("id").asText()) && title.equals(view.path("title").asText())
                && "created_at".equals(view.path("timeFieldName").asText());
    }

    /**
     * 创建或更新受管的订单历史搜索，更新需使用读到的版本，写后重新校验。
     *
     * @param viewId 已验证的数据视图 ID
     * @throws IOException Kibana 接口通信或响应读取失败
     * @throws InterruptedException 等待 Kibana 响应时线程被中断
     */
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

    /**
     * 比较已有搜索的身份、数据视图引用及全部受管属性。
     *
     * @param search 实际保存的搜索
     * @param attributes 所需的搜索属性
     * @param references 期望的数据视图关联列表
     * @return 现有配置符合预期时为 true
     */
    private boolean matches(JsonNode search, Map<String, Object> attributes, List<Map<String, String>> references) {
        if (!(prefix + "-order-history").equals(search.path("id").asText()) || !"search".equals(search.path("type").asText())
                || !json.valueToTree(references).equals(search.path("references"))) return false;
        for (var entry : attributes.entrySet())
            if (!json.valueToTree(entry.getValue()).equals(search.path("attributes").path(entry.getKey()))) return false;
        return true;
    }

    /**
     * 使用配置的凭据发送 Kibana 请求，区分可选对象缺失与其他错误。
     *
     * @param method HTTP请求方法
     * @param path 目标接口的相对路径
     * @param body 待序列化的请求对象，可为空
     * @param optional 是否允许查询的对象尚未创建
     * @return JSON 对象响应，允许缺失且返回 404 时为 null
     * @throws IOException Kibana 接口通信或响应读取失败
     * @throws InterruptedException 等待 Kibana 响应时线程被中断
     */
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

    /**
     * 封装 Discover 资源检查中的协议错误与状态码，避免把认证信息或原始响应传到运维日志。
     */
    private static final class SetupFailure extends IOException {
        private static final long serialVersionUID = 1L;
        final int status;
        /**
         * 保存 Discover 响应结构或对象冲突的诊断，状态置零。
         *
         * @param message 诊断提示
         */
        SetupFailure(String message) {
            super(message);
            status = 0;
        }
        /**
         * 按上游状态构造 Kibana 调用错误，不保留可能携带敏感数据的原文。
         *
         * @param status 上游HTTP状态码
         */
        SetupFailure(int status) {
            super("Kibana HTTP " + status);
            this.status = status;
        }
    }

    /**
     * 在指标中追加当前 Discover 状态及可用的公开地址，仅在就绪后提供访问链接。
     *
     * @param metrics 接收统计值的指标映射
     */
    void addMetrics(Map<String, Object> metrics) {
        Outcome snapshot = outcome;
        metrics.put("kibanaStatus", snapshot.status().name());
        if (snapshot.error() != null) metrics.put("kibanaLastError", snapshot.error());
        if (snapshot.status() == Status.READY)
            metrics.put("kibanaUrl", publicBase + "/app/discover#/view/" + prefix + "-order-history");
    }

    /**
     * 关闭 Discover 后台检查器，取消尚未开始的重试。
     */
    @PreDestroy
    public void close() {
        worker.shutdownNow();
    }
}
