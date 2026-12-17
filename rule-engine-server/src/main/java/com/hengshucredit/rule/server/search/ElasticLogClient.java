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

/**
 * 按月份定位 Elasticsearch 日志索引，写入时绑定确定的文档身份和修订，读取时复核数据库授权记录。
 */
@Component
@ConditionalOnProperty(name = "rule-engine.search.enabled", havingValue = "true")
public class ElasticLogClient {
    public static final String EXECUTION = "execution-log",
            CALL = "runtime-call",
            HISTORY = "history-feature",
            STEPS = "rule-step",
            OPERATIONS = "operations";
    private static final ScheduledThreadPoolExecutor BODY_DEADLINES = newBodyDeadlines();

    /**
     * 创建管理响应体读取期限的守护线程，移除已取消任务并允许空闲线程退出。
     *
     * @return 供所有 ES 请求共用的定时执行器
     */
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

    /**
     * 校验 Elasticsearch 服务根地址与索引前缀，优先采用 API Key 认证。
     *
     * @param json 序列化请求和解析响应的对象映射器
     * @param endpoint 不含凭据、查询或片段的服务根地址
     * @param prefix 索引名称前缀
     * @param apiKey 可选的访问密钥
     * @param username 备用 Basic 用户名
     * @param password 对应的认证口令
     */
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

    /**
     * 检索文档的来源身份，用主键和时间定位物理记录，再用修订号排除过期内容。
     *
     * @param id 原日志记录主键
     * @param time 定位分区和月索引的时间
     * @param revision 本次要读写的不可变修订号
     */
    public record Ref(long id, LocalDateTime time, long revision) {
        /**
         * 组合记录 ID 和时间以区分不同分区的同号记录。
         *
         * @return 用于定位文档的稳定键
         */
        public String key() {
            return id + "@" + time;
        }

        /**
         * 将修订号附在文档键之后，读取时核对是否仍为所需版本。
         *
         * @return 包含记录身份和修订号的校验标记
         */
        public String stamp() {
            return key() + "#" + revision;
        }
    }

    /**
     * 一条待索引的文档，允许多个检索类别共用同一条来源记录及修订。
     *
     * @param kind 执行、调用、历史字段、步骤或运维等类别
     * @param ref 原始记录及修订标识
     * @param source 提交给索引的字段内容
     * @param documentId 实际写入 ES 的稳定文档标识
     */
    public record Document(String kind, Ref ref, Map<String, Object> source, String documentId) {
        /**
         * 以原始记录身份作为默认文档 ID。
         *
         * @param kind 日志类别
         * @param ref MySQL原始记录的主键、时间和修订号
         * @param source 待索引的字段映射
         */
        public Document(String kind, Ref ref, Map<String, Object> source) {
            this(kind, ref, source, ref.key());
        }
    }

    /**
     * 按 ISO 本地日期时间格式写入日志字段，保留小数秒。
     *
     * @param time 原记录的本地时间
     * @return 序列化时间，缺失时为 null
     */
    public static String date(LocalDateTime time) {
        return time == null ? null : DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(time);
    }

    /**
     * 将查询边界向上取整到 MySQL DATETIME(6) 精度，避免丢失不足一微秒的余量。
     *
     * @param time 原记录的本地时间
     * @return 按 UTC 计算且不早于输入时刻的纪元微秒数
     */
    public static long microsAtOrAfter(LocalDateTime time) {
        return time.toEpochSecond(java.time.ZoneOffset.UTC) * 1_000_000L
                + (time.getNano() + 999L) / 1000L;
    }

    /**
     * 校验日志类别与年份后按月定位物理索引。
     *
     * @param kind 日志类别
     * @param time 原记录的本地时间
     * @return 包含前缀、类别、版本和月份的索引名
     */
    String index(String kind, LocalDateTime time) {
        if ((!ElasticLogSchema.KINDS.contains(kind) && !OPERATIONS.equals(kind))
                || time.getYear() < 1 || time.getYear() > 9999)
            throw new IllegalArgumentException("ES 日志类别或月份无效");
        return prefix + "-" + kind + "-v1-" + MONTH.format(time);
    }

    /**
     * 为历史聚合查询生成跨月份的索引范围。
     *
     * @return 全部历史月索引的通配模式
     */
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

    /**
     * 重新核对模板与物理月索引，完整检查结束后再开放索引读取及写入。
     */
    synchronized void templates() {
        schemaVerified = false;
        verifiedIndices.clear();
        Set<String> replay = ConcurrentHashMap.newKeySet();
        schema.reconcile(verifiedIndices, replay);
        replayIndices = replay;
        schemaVerified = true;
    }

    /**
     * 写入前核对尚未验证的月份，发现映射冲突时撤销就绪标记。
     *
     * @param docs 按请求次序排列的待写文档
     */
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

    /**
     * 将检索文档或请求序列化为 JSON。
     *
     * @param value 待编码的对象
     * @return 用于发送的 JSON 文本
     */
    String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (IOException e) {
            throw new IllegalArgumentException("无法序列化检索文档", e);
        }
    }

    /**
     * 生成批量写入所需的操作行与文档行，使用外部修订号防止迟到更新覆盖新版本。
     *
     * @param document 目标文档及版本身份
     * @return 以换行结束的两行 NDJSON
     */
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

    /**
     * 检查涉及月份后提交日志批次。
     *
     * @param body 已编码的请求正文
     * @param docs 按请求次序排列的待写文档
     * @return 与输入逐项对应的写入确认标记
     */
    List<Boolean> bulk(String body, List<Document> docs) {
        verifyWriteTargets(docs);
        return sendVerifiedBulk(body, docs);
    }

    /**
     * 对已验证的批次逐项核对索引、文档 ID、修订号和分片确认。
     *
     * @param body 已编码的请求正文
     * @param docs 按请求次序排列的待写文档
     * @return 每项是否确实按指定版本写入
     */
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
     * 仅按已授权的 MySQL 身份及修订批量读取存储的日志正文。
     *
     * @param kind 日志类别
     * @param refs 已通过权限过滤的记录身份和修订信息
     * @return 校验通过且具有文本正文的记录映射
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

    /**
     * 按原始记录顺序批量读取指定字段，拒绝索引、主键或版本不一致的结果，失败时退回数据库路径。
     *
     * @param kind 日志类别
     * @param refs 已通过权限过滤的记录身份和修订信息
     * @param fields 逗号分隔的检索字段名
     * @return 已核对身份和修订标记的结果子集
     */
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

    /**
     * 判断历史月份是否可直接聚合。修改映射不会自动重建既有文档的倒排索引。
     *
     * @param createdAt 历史记录创建时间
     * @return 已验证且无需重放该月份时为 true
     */
    public boolean canAggregateHistory(LocalDateTime createdAt) {
        String name = index(HISTORY, createdAt);
        return schemaVerified && verifiedIndices.contains(name) && !replayIndices.contains(name);
    }

    /**
     * 跨历史月索引查询，仅接收未超时且没有失败分片的完整结果。
     *
     * @param query 历史查询及聚合条件
     * @return 完整查询响应，不可用时为 null
     */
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

    /**
     * 判断最近一次读取失败后的暂缓期是否仍有效。
     *
     * @return 暂不应访问 ES 时为 true
     */
    private boolean coolingDown() {
        return retryReadAfter != 0 && System.nanoTime() - retryReadAfter < 0;
    }

    /**
     * 记录一次数据库回退，并在五秒内暂停新的 ES 读取尝试。
     */
    private void readFailure() {
        fallback.increment();
        retryReadAfter = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    }

    /**
     * 汇总检索加速与数据库回退情况。
     *
     * @return ES 读取和 MySQL 回退的累计计数
     */
    public Map<String, Long> readMetrics() {
        return Map.of("esReads", reads.sum(), "mysqlFallbacks", fallback.sum());
    }

    /**
     * 区分已确认的资源缺失、并发创建和其他 HTTP 错误，供索引初始化决定是否继续。
     */
    enum ResourceError {
        OTHER,
        ABSENT,
        ALREADY_EXISTS
    }

    /**
     * 仅保留 Elasticsearch 返回的状态和已核实的资源错误类别，避免将上游响应内容带入日志。
     */
    static final class HttpFailure extends IllegalStateException {
        final int status;
        final ResourceError resourceError;

        /**
         * 记录 HTTP 状态和已核实的资源错误分类，避免保留代理响应正文。
         *
         * @param status 上游HTTP状态码
         * @param resourceError 资源缺失、并发创建或其他错误
         */
        HttpFailure(int status, ResourceError resourceError) {
            super("ES HTTP " + status);
            this.status = status;
            this.resourceError = resourceError;
        }
    }

    /**
     * 仅在资源名和错误类型都符合预期时识别缺失或已存在，解析异常保留原 HTTP 状态。
     *
     * @param status 上游HTTP状态码
     * @param path 目标接口的相对路径
     * @param stream 上游错误响应流
     * @return 不含响应原文的类型化失败
     */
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

    /**
     * 向 ES 发起请求，响应头和正文共用截止时间，读取超时会主动关闭流。
     *
     * @param method HTTP请求方法
     * @param path 目标接口的相对路径
     * @param body 已编码的请求正文
     * @param ndjson 是否提交批量行格式并使用相应超时
     * @return 解析为对象的 JSON 响应
     */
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
