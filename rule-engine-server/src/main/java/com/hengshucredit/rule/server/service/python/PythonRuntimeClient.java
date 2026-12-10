package com.hengshucredit.rule.server.service.python;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.google.protobuf.ByteString;
import com.hengshucredit.rule.core.engine.ExecutionCapacityException;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.python.protocol.*;
import com.hengshucredit.rule.server.service.RequestDeadlineContext;
import com.hengshucredit.rule.server.service.PythonTraceValueFields;
import io.grpc.ConnectivityState;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.MetadataUtils;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/** 使用不可变执行身份复用 gRPC channel。仅管理操作可以准备模型，推理不访问制品和环境目录。 */
@Service
public final class PythonRuntimeClient {
    @jakarta.annotation.Resource private PythonEnvironmentRegistry environments;
    @jakarta.annotation.Resource private PythonTraceValueFields traceValueFields;
    @jakarta.annotation.Resource private PythonModelPrivateData privateData;
    @jakarta.annotation.Resource @org.springframework.context.annotation.Lazy private PythonResidencyService residency;
    private static final int MAX_MESSAGE = 8 << 20;
    private static final List<String> CONTROL_FIELDS = List.of("environmentVersionId", "entrypoint", "warmupCases",
            "workers", "inputSchema", "outputSchema", "resources", "outputName", "initialize", "warmup", "shutdown",
            "resourceModules", "nativeThreads", "memoryLimitBytes", "startupTimeoutMs");
    private final List<Node> nodes = new ArrayList<>();
    private final AtomicInteger next = new AtomicInteger();
    private final AtomicInteger nextPreview = new AtomicInteger();
    private final Semaphore admission;
    private final Semaphore previewAdmission = new Semaphore(1);
    private final byte[] signingKey;
    private final Path exchange;
    private final int prepareSeconds;
    private final Cache<Identity, ModelKey> verified = Caffeine.newBuilder().maximumWeight(32L << 20)
            .weigher((Identity key, ModelKey value) -> Math.max(256, key.config().length() * 2)).build();

    private record Node(ManagedChannel channel, PythonRuntimeGrpc.PythonRuntimeBlockingStub admin,
                        PythonRuntimeGrpc.PythonRuntimeBlockingStub data) {}
    private record Identity(String project, String model, String digest, String config) {}

    public PythonRuntimeClient(@Value("${RULE_PYTHON_ENDPOINTS:}") String endpoints,
            @Value("${PYTHON_MANAGEMENT_TOKEN:}") String admin, @Value("${PYTHON_EXECUTION_TOKEN:}") String data,
            @Value("${RULE_AUTH_MASTER_KEY:}") String signingKey, @Value("${PYTHON_EXCHANGE_DIR:./data/python-exchange}") Path exchange,
            @Value("${PYTHON_TLS_DIR:}") String tlsDir, @Value("${PYTHON_TRUSTED_NETWORK:false}") boolean privateNetwork,
            @Value("${RULE_PYTHON_MAX_INFLIGHT:64}") int maxInflight, @Value("${RULE_PYTHON_PREPARE_SECONDS:180}") int prepareSeconds) {
        this.signingKey = signingKey.getBytes(StandardCharsets.UTF_8);
        this.exchange = exchange.toAbsolutePath().normalize();
        this.admission = new Semaphore(Math.max(1, maxInflight));
        this.prepareSeconds = Math.max(1, prepareSeconds);
        if (endpoints.isBlank()) return;
        if (Math.min(admin.length(), data.length()) < 32 || admin.equals(data) || signingKey.isBlank())
            throw new IllegalArgumentException("启用 Python Runtime 需要独立管理、推理凭据和部署主密钥");
        for (String endpoint : new LinkedHashSet<>(Arrays.asList(endpoints.split(",")))) {
            String target = endpoint.trim();
            if (!target.matches("[A-Za-z0-9.-]+:[1-9][0-9]{0,4}"))
                throw new IllegalArgumentException("Python Runtime 地址格式应为 host:port");
            NettyChannelBuilder builder = NettyChannelBuilder.forTarget(target).disableRetry().maxInboundMessageSize(MAX_MESSAGE);
            if (!tlsDir.isBlank()) {
                Path dir = Path.of(tlsDir);
                try {
                    builder.sslContext(GrpcSslContexts.forClient().trustManager(dir.resolve("ca.crt").toFile())
                            .keyManager(dir.resolve("client.crt").toFile(), dir.resolve("client.key").toFile()).build());
                } catch (SSLException error) { throw new IllegalStateException("无法读取 Python Runtime mTLS 配置", error); }
            } else {
                if (!privateNetwork && !target.startsWith("127.0.0.1:") && !target.startsWith("localhost:"))
                    throw new IllegalArgumentException("跨主机 Python Runtime 需要配置 mTLS");
                builder.usePlaintext();
            }
            ManagedChannel channel = builder.build();
            nodes.add(new Node(channel, stub(channel, admin), stub(channel, data)));
        }
    }

    private static PythonRuntimeGrpc.PythonRuntimeBlockingStub stub(ManagedChannel channel, String token) {
        Metadata auth = new Metadata();
        auth.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + token);
        return PythonRuntimeGrpc.newBlockingStub(channel).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(auth));
    }

    public boolean enabled() { return !nodes.isEmpty(); }

    public String endpoint(int nodeIndex) {
        return nodes.get(nodeIndex).channel.authority();
    }

    public void testConnection(int nodeIndex) {
        nodes.get(nodeIndex).admin.withDeadlineAfter(3, TimeUnit.SECONDS).getProfiles(Scope.getDefaultInstance());
    }

    private void requireEnabled() {
        if (!enabled()) throw new PlatformException(PlatformCode.SERVICE_UNAVAILABLE, "当前部署未启用 Python Runtime");
    }
    static String project(Long id) { return id == null || id == 0 ? "0" : id.toString(); }
    private <T> T control(Node node, Function<PythonRuntimeGrpc.PythonRuntimeBlockingStub,T> call) {
        try { return call.apply(node.admin.withDeadlineAfter(prepareSeconds, TimeUnit.SECONDS)); }
        catch (StatusRuntimeException failure) {
            throw new IllegalArgumentException("Python Runtime 操作失败 " + failure.getStatus().getCode() + " "
                    + Objects.toString(failure.getStatus().getDescription(), ""), failure);
        }
    }
    private Node first() { requireEnabled(); return nodes.get(0); }
    private static JSONObject json(Document doc) { return JSON.parseObject(doc.getJson().toStringUtf8()); }

    public JSONArray catalog(Long owner) {
        if (!enabled()) return new JSONArray();
        Document doc = control(first(), s -> s.catalog(Scope.newBuilder().setProjectId(project(owner)).build()));
        return JSON.parseArray(doc.getJson().toStringUtf8());
    }
    public JSONObject build(Long owner, String name, List<String> requirements) {
        return build(owner, name, requirements, null);
    }
    public JSONArray profiles() {
        if (!enabled()) return new JSONArray();
        return JSON.parseArray(control(first(), s -> s.getProfiles(Scope.getDefaultInstance())).getJson().toStringUtf8());
    }
    public JSONObject build(Long owner, String name, List<String> requirements, String profile) {
        var request = BuildRequest.newBuilder().setProjectId(project(owner)).setName(name)
                .setProfile(profile == null ? "custom" : profile).addAllRequirements(requirements).build();
        return json(control(first(), s -> s.buildEnvironment(request)));
    }
    public JSONObject job(Long owner, String id) {
        var request = OperationRequest.newBuilder().setProjectId(project(owner)).setJobId(id).build();
        return json(control(first(), s -> s.getOperation(request)));
    }
    public JSONObject inspect(Long owner, String filename, String digest) {
        var req = InspectRequest.newBuilder().setProjectId(project(owner)).setFilename(filename)
                .setPackageDigest(digest).build();
        return json(control(first(), s -> s.inspect(req)));
    }

    public String stage(byte[] content) {
        requireEnabled();
        String digest = Sha256Digests.bytes(content);
        Path dest = exchange.resolve("incoming").resolve(digest);
        try {
            Files.createDirectories(dest.getParent());
            if (!Files.isRegularFile(dest, LinkOption.NOFOLLOW_LINKS)) {
                Path temp = Files.createTempFile(dest.getParent(), "upload-", ".part");
                try {
                    Files.write(temp, content);
                    if (Files.getFileStore(temp).supportsFileAttributeView("posix")) {
                        Files.setPosixFilePermissions(temp, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
                    }
                    try { Files.move(temp, dest, StandardCopyOption.ATOMIC_MOVE); }
                    catch (java.nio.file.FileAlreadyExistsException concurrent) { /* same digest */ }
                } finally { Files.deleteIfExists(temp); }
            }
            return digest;
        } catch (IOException error) { throw new IllegalStateException("无法暂存 Python 模型制品", error); }
    }

    public static JSONObject controlConfiguration(JSONObject config) {
        JSONObject source = new JSONObject(true);
        for (String field : CONTROL_FIELDS) if (config.containsKey(field)) source.put(field, config.get(field));
        return source;
    }

    public JSONObject prepare(RuleModel model, String filename, byte[] content, JSONObject config) {
        return prepareStaged(model, filename, stage(content), config);
    }

    public JSONObject prepareStaged(RuleModel model, String filename, String digest, JSONObject config) {
        requireEnabled();
        if (model.getId() == null || model.getId() <= 0 || config == null)
            throw new IllegalArgumentException("预热需要模型 ID、入口和环境版本");
        if (environments == null) throw new IllegalStateException("Python 环境发布目录未配置");
        environments.requireActive(model.getProjectId(), config.getString("environmentVersionId"));
        if (residency != null) {
            // A newly allocated draft can already hold MySQL locks. Read only committed state on a separate turn.
            if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) residency.poll();
            else residency.refresh();
        }
        JSONObject source = controlConfiguration(config);
        var req = PrepareRequest.newBuilder().setProjectId(project(model.getProjectId())).setModelId(model.getId().toString())
                .setFilename(filename).setPackageDigest(digest).setEnvironmentVersionId(source.getString("environmentVersionId"))
                .setConfigJson(ByteString.copyFrom(CanonicalJson.writeBytes(source))).build();
        JSONObject result = null;
        for (Node node : nodes) {
            Prepared response = control(node, s -> s.prepare(req));
            JSONObject candidate = JSON.parseObject(response.getConfigJson().toStringUtf8());
            if (!response.getModel().equals(key(req.getProjectId(), req.getModelId(), candidate))
                    || !Objects.equals(digest, candidate.getString("packageDigest"))
                    || !Objects.equals(req.getEnvironmentVersionId(), candidate.getString("environmentVersionId"))
                    || result != null && !Objects.equals(result.getString("contractDigest"), candidate.getString("contractDigest"))
                    || result != null && !Objects.equals(result.getString("executionDigest"), candidate.getString("executionDigest")))
                throw new IllegalStateException("Runtime 返回的执行身份或节点契约不一致");
            result = candidate;
        }
        privateData.protect(model, Objects.requireNonNull(result), source);
        result.put("signature", signature(req.getProjectId(), req.getModelId(), result));
        return result;
    }

    public JSONObject managementControls(RuleModel model) {
        verifyBinding(model);
        return privateData.controls(model);
    }

    private static ModelKey key(String owner, String id, JSONObject config) {
        return ModelKey.newBuilder().setProjectId(owner).setModelId(id).setExecutionVersion(config.getString("executionVersion"))
                .setExecutionDigest(config.getString("executionDigest")).setEnvironmentVersionId(config.getString("environmentVersionId"))
                .setEnvDigest(config.getString("envDigest")).setBaseProfileDigest(config.getString("baseProfileDigest")).build();
    }

    String mac(Object value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(signingKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(CanonicalJson.writeBytes(value)));
        } catch (GeneralSecurityException error) { throw new IllegalStateException(error); }
    }
    private String signature(String owner, String id, JSONObject config) {
        var immutable = new TreeMap<>(config);
        for (String mutable : List.of("testParams", "protectedTestParams", "testParamsSource", "signature")) immutable.remove(mutable);
        return mac(List.of("tianshu.python.binding.v1", owner, id, immutable));
    }

    public void verifyBinding(RuleModel model) { boundKey(model); }
    ModelKey boundKey(RuleModel model) {
        requireEnabled();
        if (model.getId() == null || model.getModelConfig() == null) throw new IllegalArgumentException("缺少冻结的 Python 模型身份");
        Identity identity = new Identity(project(model.getProjectId()), model.getId().toString(), model.getModelDigest(), model.getModelConfig());
        return verified.get(identity, value -> {
            JSONObject cfg = JSON.parseObject(value.config());
            if (cfg == null || !Objects.equals(value.digest(), cfg.getString("packageDigest"))
                    || !MessageDigest.isEqual(signature(value.project(), value.model(), cfg).getBytes(StandardCharsets.US_ASCII),
                        Objects.toString(cfg.getString("signature"), "").getBytes(StandardCharsets.US_ASCII)))
                throw new IllegalArgumentException("Python 执行版本、模型归属、文件或契约签名不匹配");
            return key(value.project(), value.model(), cfg);
        });
    }
    public void verifyReady(RuleModel model) {
        ModelKey key = boundKey(model);
        for (Node node : nodes) if (!json(control(node, s -> s.ensureReady(key))).getBooleanValue("ready"))
            throw new IllegalStateException("Python 模型尚未完成预热");
    }

    @FunctionalInterface
    public interface Prediction {
        Map<String,Object> infer(Map<String,Object> inputs, int timeoutMs);
    }

    public <T> T withPreview(RuleModel model, Function<Prediction,T> score) {
        return withPreview(model, null, score);
    }

    public <T> T withPreview(RuleModel model, PythonInferenceTrace trace, Function<Prediction,T> score) {
        if (!previewAdmission.tryAcquire()) throw capacity();
        try {
            ModelKey key = boundKey(model);
            Node node = route(nextPreview);
            long remaining = Math.min(TimeUnit.SECONDS.toMillis(prepareSeconds),RequestDeadlineContext.remainingMillis());
            if (remaining <= 0) throw failure("TIMEOUT");
            var ready = node.admin.withDeadlineAfter(remaining,TimeUnit.MILLISECONDS).ensurePreview(key);
            if (!json(ready).getBooleanValue("ready")) throw failure("UNAVAILABLE");
            return score.apply((inputs, budget) -> inferAt(node,key,inputs,budget,true,System.nanoTime(),trace));
        } catch (StatusRuntimeException error) {
            throw error.getStatus().getCode() == io.grpc.Status.Code.DEADLINE_EXCEEDED ? failure("TIMEOUT") : failure("UNAVAILABLE");
        } finally { previewAdmission.release(); }
    }

    public int lifecycleNodeCount() { return nodes.size(); }

    /** Lifecycle batches belong to a particular node; never round-robin an acknowledgement. */
    public byte[] readLifecycleEvents(int nodeIndex, int limit) {
        var request = LifecycleReadRequest.newBuilder().setLimit(limit).build();
        return nodes.get(nodeIndex).admin.withDeadlineAfter(3, TimeUnit.SECONDS)
                .readLifecycleEvents(request).getJson().toByteArray();
    }

    public int acknowledgeLifecycleEvents(int nodeIndex, String nodeId, List<String> eventIds) {
        var request = LifecycleAckRequest.newBuilder().setNodeId(nodeId).addAllEventIds(eventIds).build();
        var reply = json(nodes.get(nodeIndex).admin.withDeadlineAfter(3, TimeUnit.SECONDS).ackLifecycleEvents(request));
        Integer acknowledged = reply.getInteger("acknowledged");
        if (acknowledged == null || acknowledged < 0 || acknowledged > eventIds.size())
            throw new IllegalStateException("Runtime 事件确认数量无效");
        return acknowledged;
    }

    void syncResidency(Residency required) {
        RuntimeException firstFailure = null;
        for (Node node : nodes) {
            try { node.admin.withDeadlineAfter(5, TimeUnit.SECONDS).syncResidency(required); }
            catch (StatusRuntimeException unavailable) {
                if (firstFailure == null) firstFailure = new IllegalStateException("Python 节点尚未确认在线版本清单", unavailable);
            }
        }
        if (firstFailure != null) throw firstFailure;
    }

    List<Map<String,Object>> retireWithdrawn(ModelKey key, int idleMillis) {
        requireEnabled();
        var request = RetireDraftRequest.newBuilder().setProjectId(key.getProjectId()).addWithdrawn(key)
                .setMinIdleMs(idleMillis).build();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        List<Map<String,Object>> results = new ArrayList<>();
        for (Node node : nodes) {
            long remaining = until - System.nanoTime();
            String state = "UNAVAILABLE";
            if (remaining > 0) {
                try {
                    var reply = json(node.admin.withDeadlineAfter(remaining, TimeUnit.NANOSECONDS).retireDrafts(request));
                    var statuses = reply.getJSONObject("versions");
                    String reported = statuses == null ? null : statuses.getString(key.getExecutionDigest());
                    if ("RETIRED".equals(reported) || "COLD".equals(reported) || "IN_USE".equals(reported)) state = reported;
                } catch (StatusRuntimeException unavailable) {
                    // Other nodes may already have retired this generation. Explicit retries are idempotent.
                }
            }
            results.add(Map.of("node", results.size() + 1, "state", state));
        }
        return results;
    }
    public Map<String, Object> status(RuleModel model) {
        ModelKey key = boundKey(model);
        List<Map<String,Object>> states = new ArrayList<>();
        for (Node node : nodes) {
            boolean ready;
            try { ready = json(control(node, s -> s.getCapacity(key))).getBooleanValue("ready"); }
            catch (RuntimeException problem) { ready = false; }
            states.add(Map.of("index", states.size() + 1, "ready", ready));
        }
        return Map.of("enabled", true, "environmentVersionId", key.getEnvironmentVersionId(),
                "executionDigest", key.getExecutionDigest(), "nodes", states);
    }
    public JSONObject file(RuleModel model, String path, boolean download) {
        var req = FileRequest.newBuilder().setModel(boundKey(model)).setPath(path).setDownload(download).build();
        return json(control(first(), s -> s.readFile(req)));
    }
    public JSONObject change(RuleModel model, List<?> changes) {
        var req = ChangeRequest.newBuilder().setModel(boundKey(model)).setChangesJson(ByteString.copyFrom(CanonicalJson.writeBytes(changes))).build();
        return json(control(first(), s -> s.changeFiles(req)));
    }
    public Path artifact(String area, String sha) {
        if (!Set.of("incoming","exports").contains(area) || sha == null || !sha.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Python 制品引用无效");
        Path path = exchange.resolve(area).resolve(sha);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Python 制品尚未准备");
        return path;
    }

    private Node route(AtomicInteger cursor) {
        int start = Math.floorMod(cursor.getAndIncrement(), nodes.size());
        for (int i = 0; i < nodes.size(); i++) {
            Node node = nodes.get((start + i) % nodes.size());
            if (node.channel.getState(false) != ConnectivityState.TRANSIENT_FAILURE) return node;
        }
        return nodes.get(start);
    }
    public Map<String, Object> infer(RuleModel model, Map<String, Object> inputs, int timeoutMs) {
        return infer(model, inputs, timeoutMs, null);
    }

    public Map<String, Object> infer(RuleModel model, Map<String, Object> inputs, int timeoutMs, PythonInferenceTrace trace) {
        long started = System.nanoTime();
        if (!admission.tryAcquire()) throw capacity();
        try {
            ModelKey key = boundKey(model);
            return inferAt(route(next), key, inputs, timeoutMs, false, started, trace);
        } finally { admission.release(); }
    }

    private Map<String,Object> inferAt(Node node, ModelKey key, Map<String,Object> inputs, int timeoutMs, boolean preview,
                                       long started, PythonInferenceTrace trace) {
        PythonInferenceTrace.Stage stage = trace == null ? null : trace.start("PYTHON_INFER", "调用 Python Runtime");
        ByteString runtimeSummary = ByteString.EMPTY;
        try (stage) {
            byte[] payload = CanonicalJson.writeBytes(inputs);
            if (payload.length > MAX_MESSAGE - 8192) throw new IllegalArgumentException("Python 模型输入超限");
            int remaining = Math.min(RequestDeadlineContext.remainingMillis(),
                    timeoutMs - (int)TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            if (remaining <= 0) {
                if (stage != null) stage.outcome("TIMEOUT");
                throw failure("TIMEOUT");
            }
            String task = UUID.randomUUID().toString(), attempt = UUID.randomUUID().toString();
            if (stage != null) stage.request(task, attempt, traceSummary(key, true, inputs, payload.length));
            var req = InferRequest.newBuilder().setModel(key).setTaskId(task).setAttemptId(attempt).setInputJson(ByteString.copyFrom(payload))
                    .setTraceId(trace == null ? "" : trace.traceId()).setIncludeStageSummary(stage != null)
                    .setRemainingMs(remaining).build();
            var response = preview ? node.admin.withDeadlineAfter(remaining, TimeUnit.MILLISECONDS).inferPreview(req)
                    : node.data.withDeadlineAfter(remaining, TimeUnit.MILLISECONDS).infer(req);
            if (!task.equals(response.getTaskId()) || !attempt.equals(response.getAttemptId()) || !key.equals(response.getModel())) {
                if (stage != null) stage.outcome("UNKNOWN_OUTCOME");
                throw failure("UNKNOWN_OUTCOME");
            }
            if (stage != null) {
                runtimeSummary = response.getStageSummaryJson();
                stage.outcome("SUCCESS".equals(response.getOutcome()) ? "MODEL_ERROR" : response.getOutcome());
            }
            if (!"SUCCESS".equals(response.getOutcome())) throw failure(response.getOutcome());
            if (RequestDeadlineContext.remainingMillis() <= 0 || System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(timeoutMs)) {
                if (stage != null) stage.outcome("TIMEOUT");
                throw failure("TIMEOUT");
            }
            JSONObject obj = JSON.parseObject(response.getOutputJson().toStringUtf8());
            if (obj == null) throw failure("MODEL_ERROR");
            if (stage != null) {
                stage.outcome("SUCCESS");
                stage.response(traceSummary(key, false, obj, response.getOutputJson().size()));
                stage.success();
            }
            return obj;
        } catch (StatusRuntimeException problem) {
            if (stage != null) stage.outcome(switch (problem.getStatus().getCode()) {
                case DEADLINE_EXCEEDED -> "TIMEOUT";
                case RESOURCE_EXHAUSTED -> "NOT_ACCEPTED";
                default -> "UNKNOWN_OUTCOME";
            });
            throw switch (problem.getStatus().getCode()) {
                case DEADLINE_EXCEEDED -> failure("TIMEOUT");
                case RESOURCE_EXHAUSTED -> capacity();
                default -> failure("UNKNOWN_OUTCOME");
            };
        } finally {
            // 先完成原有结果与截止时间校验，再解析可选遥测。
            if (stage != null) stage.runtimeStages(runtimeSummary);
        }
    }
    private Map<String, Object> traceSummary(ModelKey key, boolean input, Map<String, Object> values, int bytes) {
        return traceValueFields == null ? Map.of("fieldCount", values.size(), "bytes", bytes)
                : traceValueFields.summary(key, input, values, bytes);
    }

    private static ExecutionCapacityException capacity() {
        return new ExecutionCapacityException(ExecutionCapacityException.Resource.MODEL_EXECUTION, "Python 模型执行容量已满");
    }
    private static RuntimeException failure(String outcome) {
        return switch (outcome) {
            case "NOT_ACCEPTED" -> capacity();
            case "TIMEOUT", "CANCELLED" -> new PlatformException(PlatformCode.REQUEST_TIMEOUT, "Python 推理超时或取消");
            case "INVALID_INPUT" -> new PlatformException(PlatformCode.PARAMETER_INVALID, "输入不符合冻结的 Python 契约");
            case "UNAVAILABLE", "UNKNOWN_OUTCOME" -> new PlatformException(PlatformCode.SERVICE_UNAVAILABLE, "Python Runtime 不可用或调用结果未知");
            default -> new PlatformException(PlatformCode.MODEL_EXECUTION_ERROR, "Python 模型执行失败");
        };
    }
    @PreDestroy public void close() { nodes.forEach(node -> node.channel.shutdownNow()); }
}
