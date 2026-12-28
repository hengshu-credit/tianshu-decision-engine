package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.google.protobuf.ByteString;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.python.protocol.*;
import com.hengshucredit.rule.server.service.python.PythonRuntimeClient;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 隔离 gRPC 端点仅起到远程 worker 的作用，测试经过真实客户端的签名、截止时间和协议处理。 */
public final class PythonRuntimeFixture extends PythonRuntimeGrpc.PythonRuntimeImplBase implements AutoCloseable {
    private final Server server;
    public final PythonRuntimeClient client;
    public volatile boolean ready = true;
    public volatile String outcome = "SUCCESS";
    public volatile boolean differentContract;
    public volatile PrepareRequest prepared;
    public volatile DependencyRequest dependency;
    public volatile List<Map<String, Object>> catalogRows = List.of();
    public volatile BuildRequest environmentBuild;
    public boolean ignoreLock;
    public volatile InferRequest inferred;
    public java.util.function.Function<InferRequest, ByteString> diagnostics = ignored -> ByteString.EMPTY;
    public volatile Residency residency;
    public final java.util.concurrent.atomic.AtomicInteger inferenceCalls = new java.util.concurrent.atomic.AtomicInteger();
    public final java.util.concurrent.atomic.AtomicInteger previewCalls = new java.util.concurrent.atomic.AtomicInteger();
    public final java.util.concurrent.atomic.AtomicInteger previewPrepares = new java.util.concurrent.atomic.AtomicInteger();

    public PythonRuntimeFixture(Path directory) throws IOException {
        this(directory, 1);
    }
    public PythonRuntimeFixture(Path directory, int maxInflight) throws IOException {
        server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0)).addService(this).build().start();
        client = new PythonRuntimeClient("127.0.0.1:" + server.getPort(), "a".repeat(40), "d".repeat(40),
                "s".repeat(40), directory, "", false, maxInflight, 10);
        var keys = new com.hengshucredit.rule.server.auth.ProjectAuthProperties();
        keys.setActiveKeyId("test-key");
        keys.setMasterKeys(Map.of("test-key","isolated-environment-sample-key-for-tests"));
        var vault = new com.hengshucredit.rule.server.service.python.PythonModelPrivateData(new com.hengshucredit.rule.server.auth.CredentialCipher(keys));
        org.springframework.test.util.ReflectionTestUtils.setField(client,"privateData",vault);
        // 此夹具的单一环境视为已审批，真实 MySQL 状态门禁另由 PythonEnvironmentRegistryTest 验证。
        org.springframework.test.util.ReflectionTestUtils.setField(client,"environments",
                new com.hengshucredit.rule.server.service.python.PythonEnvironmentRegistry(null,null,"") {
                    @Override public void requireActive(Long owner, String environment) {
                        if (!List.of("b".repeat(64),"e".repeat(64)).contains(environment) || !Long.valueOf(7).equals(owner))
                            throw new IllegalArgumentException("环境不属于测试项目");
                    }
                });
    }
    public static JSONObject controls() {
        JSONObject config = new JSONObject();
        config.put("environmentVersionId", "b".repeat(64));
        config.put("entrypoint", Map.of("kind", "FUNCTION", "target", "myscore:score", "inputMode", "PAYLOAD"));
        config.put("warmupCases", List.of(Map.of("input", Map.of(), "expected", Map.of("score", 7))));
        return config;
    }
    public String address() { return "127.0.0.1:" + server.getPort(); }
    @Override public void catalog(Scope request, StreamObserver<Document> response) {
        response.onNext(Document.newBuilder().setJson(ByteString.copyFrom(CanonicalJson.writeBytes(catalogRows))).build());
        response.onCompleted();
    }
    @Override public void buildEnvironment(BuildRequest request, StreamObserver<Document> response) {
        environmentBuild = request;
        var job = new java.util.LinkedHashMap<String,Object>();
        job.put("jobId", "build1");
        job.put("state", "PENDING");
        if (!ignoreLock && !request.getPythonVersion().isEmpty()) {
            job.put("pythonVersion", request.getPythonVersion());
            job.put("lockedDependencies", request.getLockedDependenciesList());
        }
        response.onNext(Document.newBuilder().setJson(ByteString.copyFrom(CanonicalJson.writeBytes(job))).build());
        response.onCompleted();
    }
    @Override public void changeDependency(DependencyRequest request, StreamObserver<Document> response) {
        dependency = request;
        response.onNext(Document.newBuilder().setJson(ByteString.copyFromUtf8("{\"jobId\":\"job1\"}")).build());
        response.onCompleted();
    }
    @Override public void prepare(PrepareRequest request, StreamObserver<Prepared> response) {
        prepared = request;
        JSONObject source = JSON.parseObject(request.getConfigJson().toStringUtf8());
        JSONObject config = new JSONObject();
        config.putAll(source);
        config.put("sourceControls", source);
        String digest = Sha256Digests.text(request.getPackageDigest() + request.getConfigJson().toStringUtf8());
        var key = ModelKey.newBuilder().setProjectId(request.getProjectId()).setModelId(request.getModelId())
                .setEnvironmentVersionId(request.getEnvironmentVersionId()).setEnvDigest("c".repeat(64))
                .setBaseProfileDigest("d".repeat(64)).setExecutionDigest(digest).setExecutionVersion(digest).build();
        config.put("packageDigest", request.getPackageDigest());
        config.put("executionDigest", digest);
        config.put("executionVersion", digest);
        config.put("envDigest", key.getEnvDigest());
        config.put("baseProfileDigest", key.getBaseProfileDigest());
        config.put("contractDigest", differentContract ? "2".repeat(64) : "1".repeat(64));
        config.put("inputSchema", Map.of("type","object","properties",Map.of("age",Map.of("type", List.of("integer","null")))));
        config.put("outputSchema", Map.of("type","object","properties",Map.of("score",Map.of("type","integer"))));
        response.onNext(Prepared.newBuilder().setModel(key).setConfigJson(ByteString.copyFrom(CanonicalJson.writeBytes(config))).build());
        response.onCompleted();
    }
    @Override public void infer(InferRequest request, StreamObserver<InferResponse> response) {
        inferenceCalls.incrementAndGet();
        respond(request, response);
    }
    @Override public void inferPreview(InferRequest request, StreamObserver<InferResponse> response) {
        previewCalls.incrementAndGet();
        respond(request, response);
    }
    private void respond(InferRequest request, StreamObserver<InferResponse> response) {
        inferred = request;
        response.onNext(InferResponse.newBuilder().setModel(request.getModel()).setTaskId(request.getTaskId())
                .setAttemptId(request.getAttemptId()).setOutcome(outcome)
                .setStageSummaryJson(diagnostics.apply(request))
                .setOutputJson(ByteString.copyFromUtf8("{\"score\":7}")).build());
        response.onCompleted();
    }
    @Override public void ensureReady(ModelKey key, StreamObserver<Document> response) {
        response.onNext(Document.newBuilder().setJson(ByteString.copyFromUtf8("{\"ready\":" + ready + "}")).build());
        response.onCompleted();
    }
    @Override public void ensurePreview(ModelKey key, StreamObserver<Document> response) {
        previewPrepares.incrementAndGet();
        ensureReady(key, response);
    }
    @Override public void syncResidency(Residency request, StreamObserver<Document> response) {
        residency = request;
        response.onNext(Document.getDefaultInstance());
        response.onCompleted();
    }
    @Override public void close() throws InterruptedException {
        client.close();
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }
}
