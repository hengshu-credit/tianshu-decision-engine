package com.hengshucredit.rule.server.service.python;

import com.hengshucredit.rule.core.trace.ServiceTrace;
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
    // 同一冻结版本的预览进程一次只接收一笔，其他版本可以同时试跑。排队不占线上额度。
    private final Cache<ModelKey, Semaphore> previewVersions = Caffeine.newBuilder().weakValues().build();
    private Semaphore previewSlots = new Semaphore(8);
    private Semaphore previewAdmission = new Semaphore(2, true);

    @Value("${PYTHON_RUNTIME_PREVIEW_WORKERS:2}")
    void configurePreviewWorkers(int workers) {
        if (workers < 1 || workers > 1024) throw new IllegalArgumentException("Python 预览进程数超出范围");
        previewSlots = new Semaphore(workers + 6);
        previewAdmission = new Semaphore(workers, true);
    }
    private final byte[] signingKey;
    private final Path exchange;
    private final int prepareSeconds;
    private final Cache<Identity, ModelKey> verified = Caffeine.newBuilder().maximumWeight(32L << 20)
            .weigher((Identity key, ModelKey value) -> Math.max(256, key.config().length() * 2)).build();

    /**
     * 保存同一运行时节点的持久连接与分权调用入口。
     *
     * @param channel 复用的gRPC连接
     * @param admin 管理操作使用的已鉴权客户端
     * @param data 线上预测使用的已鉴权客户端
     */
    private record Node(ManagedChannel channel, PythonRuntimeGrpc.PythonRuntimeBlockingStub admin,
                        PythonRuntimeGrpc.PythonRuntimeBlockingStub data) {}
    /**
     * 将项目、模型、文件及完整配置共同作为验签缓存键，任一变化都需要重新校验。
     *
     * @param project 协议格式的项目主键
     * @param model 协议格式的模型主键
     * @param digest 模型包的SHA-256摘要
     * @param config 保存签名与冻结配置的原始JSON
     */
    private record Identity(String project, String model, String digest, String config) {}

    /**
     * 按部署地址建立禁用自动重试的长连接，分别绑定管理和执行凭据，未配置地址时保持功能关闭。
     *
     * @param endpoints 逗号分隔的节点地址列表
     * @param admin 管理凭据
     * @param data 线上推理凭据
     * @param signingKey 校验冻结身份与签发上传凭证的部署密钥
     * @param exchange 共享制品交换目录
     * @param tlsDir 双向TLS证书及密钥目录
     * @param privateNetwork 是否显式允许专用网络明文通信
     * @param maxInflight 线上预测最大并发数
     * @param prepareSeconds 管理调用的超时秒数
     */
    public PythonRuntimeClient(@Value("${RULE_PYTHON_ENDPOINTS:}") String endpoints,
            @Value("${PYTHON_MANAGEMENT_TOKEN:}") String admin, @Value("${PYTHON_EXECUTION_TOKEN:}") String data,
            @Value("${RULE_AUTH_MASTER_KEY:}") String signingKey, @Value("${PYTHON_EXCHANGE_DIR:./data/python-exchange}") Path exchange,
            @Value("${PYTHON_TLS_DIR:}") String tlsDir, @Value("${PYTHON_TRUSTED_NETWORK:false}") boolean privateNetwork,
            @Value("${RULE_PYTHON_MAX_INFLIGHT:64}") int maxInflight, @Value("${RULE_PYTHON_PREPARE_SECONDS:600}") int prepareSeconds) {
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

    /**
     * 为指定连接绑定 Bearer 凭据，供后续 RPC 复用。
     *
     * @param channel 复用的gRPC连接
     * @param token 对应管理或执行权限的凭据
     * @return 带鉴权拦截器的阻塞式客户端
     */
    private static PythonRuntimeGrpc.PythonRuntimeBlockingStub stub(ManagedChannel channel, String token) {
        Metadata auth = new Metadata();
        auth.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + token);
        return PythonRuntimeGrpc.newBlockingStub(channel).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(auth));
    }

    /**
     * 业务发起远程调用前检查部署是否配置了节点。
     *
     * @return 当前客户端是否有可用的节点配置
     */
    public boolean enabled() { return !nodes.isEmpty(); }

    /**
     * 连接诊断时读取指定节点的目标信息。
     *
     * @param nodeIndex 从零开始的节点下标
     * @return gRPC 连接对应的服务地址
     */
    public String endpoint(int nodeIndex) {
        return nodes.get(nodeIndex).channel.authority();
    }

    /**
     * 用管理凭据读取环境模板探测连通性，三秒内未取得响应则由 RPC 报告失败。
     *
     * @param nodeIndex 从零开始的节点下标
     */
    public void testConnection(int nodeIndex) {
        nodes.get(nodeIndex).admin.withDeadlineAfter(3, TimeUnit.SECONDS).getProfiles(Scope.getDefaultInstance());
    }

    /** 必须使用 Python 运行时的操作在入口检查节点配置，未启用时抛出服务不可用异常。 */
    private void requireEnabled() {
        if (!enabled()) throw new PlatformException(PlatformCode.SERVICE_UNAVAILABLE, "当前部署未启用 Python Runtime");
    }
    /**
     * 把模型所属项目转成协议中的字符串主键，统一全局模型的表示。
     *
     * @param id 可为空或零的项目主键
     * @return 十进制项目标识，全局为零
     */
    static String project(Long id) { return id == null || id == 0 ? "0" : id.toString(); }
    /**
     * 使用管理凭据和统一的准备超时执行单次远程操作，将 gRPC 错误转换为管理端诊断。
     *
     * @param <T> 回调返回的业务结果类型
     * @param node 本次RPC选定的运行时节点
     * @param call 接收已设置期限的客户端并发起RPC的回调
     * @return 指定管理操作的结果
     */
    private <T> T control(Node node, Function<PythonRuntimeGrpc.PythonRuntimeBlockingStub,T> call) {
        try { return call.apply(node.admin.withDeadlineAfter(prepareSeconds, TimeUnit.SECONDS)); }
        catch (StatusRuntimeException failure) {
            if (failure.getStatus().getCode() == io.grpc.Status.Code.UNIMPLEMENTED)
                throw new IllegalArgumentException("当前 Python Runtime 缺少所需接口，请将运行时更新到与服务端匹配的版本后重试", failure);
            throw new IllegalArgumentException("Python Runtime 操作失败 " + failure.getStatus().getCode() + " "
                    + Objects.toString(failure.getStatus().getDescription(), ""), failure);
        }
    }
    /**
     * 为读取共享目录或提交共享作业选取固定节点。
     *
     * @return 部署配置中的首个节点，未启用时抛出异常
     */
    private Node first() { requireEnabled(); return nodes.get(0); }
    /**
     * 解码管理接口的对象型响应。
     *
     * @param doc 协议中承载JSON的文档消息
     * @return 按 UTF-8 解析的 JSON 对象
     */
    private static JSONObject json(Document doc) { return JSON.parseObject(doc.getJson().toStringUtf8()); }

    /**
     * 获取指定项目和全局的运行时环境目录，交由治理服务筛选。
     *
     * @param owner 所属项目主键，全局环境为空
     * @return 环境清单数组，未启用运行时时为空数组
     */
    public JSONArray catalog(Long owner) {
        if (!enabled()) return new JSONArray();
        Document doc = control(first(), s -> s.catalog(Scope.newBuilder().setProjectId(project(owner)).build()));
        return JSON.parseArray(doc.getJson().toStringUtf8());
    }
    /**
     * 使用自定义模板提交依赖构建作业。
     *
     * @param owner 所属项目主键，全局环境为空
     * @param name 环境展示名称
     * @param requirements 受管软件源中的依赖声明列表
     * @return 含任务标识的初始构建状态
     */
    public JSONObject build(Long owner, String name, List<String> requirements) {
        return build(owner, name, requirements, null);
    }
    /**
     * 模型发布需要所有节点预热成功。只有每个节点均可使用 GPU 时才允许选择该设备。
     *
     * @return 模板清单，关闭运行时时为空数组
     */
    public JSONArray profiles() {
        if (!enabled()) return new JSONArray();
        JSONArray result = nodeProfiles(first());
        JSONObject gpu = gpuProfile(result);
        if (gpu == null || !gpu.getBooleanValue("available")) return result;
        for (int i = 1; i < nodes.size(); i++) {
            JSONObject other;
            try {
                other = gpuProfile(nodeProfiles(nodes.get(i)));
            } catch (IllegalArgumentException unavailable) {
                other = null;
            }
            if (other == null || !other.getBooleanValue("available")) {
                gpu.put("available", false);
                gpu.put("reason", "运行节点 " + (i + 1) + " 未确认 GPU 可用，所有节点均需支持 CUDA。");
                break;
            }
        }
        return result;
    }

    private JSONArray nodeProfiles(Node node) {
        Document result = control(node, s -> s.withDeadlineAfter(5, TimeUnit.SECONDS).getProfiles(Scope.getDefaultInstance()));
        return JSON.parseArray(result.getJson().toStringUtf8());
    }

    private static JSONObject gpuProfile(JSONArray profiles) {
        for (int i = 0; i < profiles.size(); i++) {
            JSONObject profile = profiles.getJSONObject(i);
            if ("gpu".equals(profile.getString("id"))) return profile;
        }
        return null;
    }
    /**
     * 将所属项目、名称、依赖和运行基座提交给首个节点，保留旧版客户端的默认 CPU 模板。
     *
     * @param owner 所属项目主键，全局环境为空
     * @param name 环境展示名称
     * @param requirements 受管软件源中的依赖声明列表
     * @param profile 运行设备或旧环境模板标识
     * @return 可用来跟踪异步构建的任务记录
     */
    public JSONObject build(Long owner, String name, List<String> requirements, String profile) {
        return build(owner, name, requirements, profile, null);
    }

    /** 保留直接依赖的原始声明，另行传入重建时必须完整匹配的版本清单。 */
    public JSONObject build(Long owner, String name, List<String> requirements, String profile, PythonEnvironmentLock lock) {
        if ("gpu".equals(profile)) {
            JSONObject gpu = gpuProfile(profiles());
            if (gpu == null || !gpu.getBooleanValue("available")) {
                throw new IllegalArgumentException(gpu == null ? "当前运行时未提供 GPU 基座" : gpu.getString("reason"));
            }
        }
        var request = BuildRequest.newBuilder().setProjectId(project(owner)).setName(name)
                .setProfile(profile == null ? "custom" : profile).addAllRequirements(requirements);
        if (lock != null) request.setPythonVersion(lock.pythonVersion()).addAllLockedDependencies(lock.dependencies());
        var job = json(control(first(), s -> s.buildEnvironment(request.build())));
        // 旧版运行时会忽略未知的 protobuf 字段，不能将普通构建误报为已锁定。
        if (lock != null && (!lock.pythonVersion().equals(job.get("pythonVersion"))
                || !lock.dependencies().equals(job.get("lockedDependencies"))))
            throw new IllegalStateException("运行时未确认迁移版本清单，请检查构建任务并更新目标 Python Runtime");
        return job;
    }

    /**
     * 通过管理通道提交批量新增或单包变更，原依赖清单由运行时按源版本读取。
     *
     * @param owner 环境实际所属项目，全局为空
     * @param source 原环境版本标识
     * @param operation 依赖操作类型
     * @param packageName 包名
     * @param version 目标版本，空串按受管源解析
     * @param lines 批量新增的依赖声明，其他操作为空列表
     * @return 环境构建任务
     */
    public JSONObject changeDependency(Long owner, String source, String operation, String packageName, String version,
                                       List<String> lines) {
        var request = DependencyRequest.newBuilder().setProjectId(project(owner)).setSourceId(source)
                .setOperation(operation).setPackageName(packageName).setVersion(version).addAllRequirements(lines).build();
        return json(control(first(), s -> s.changeDependency(request)));
    }

    /**
     * 向受管运行时查询兼容当前解释器的依赖版本。
     * @param owner 所属项目，全局为空
     * @param name 包名
     * @param newerThan 原版本，仅升级时指定
     * @param sourceId 查询所用的环境版本，空值沿用默认源
     * @return 按版本从高到低排序的候选项
     */
    public JSONArray packageVersions(Long owner, String name, String newerThan, String sourceId) {
        var request = PackageVersionRequest.newBuilder().setProjectId(project(owner)).setPackageName(name)
                .setNewerThan(newerThan).setSourceId(sourceId).build();
        Document result = control(first(), s -> s.withDeadlineAfter(10, TimeUnit.SECONDS).packageVersions(request));
        return JSON.parseArray(result.getJson().toStringUtf8());
    }

    /** 使用管理通道读取或保存指定版本的下载源。空设置表示只读。 */
    public JSONObject environmentSources(Long owner, String sourceId, PythonEnvironmentController.DownloadSources settings) {
        var request = EnvironmentSourcesRequest.newBuilder().setProjectId(project(owner)).setSourceId(sourceId);
        if (settings != null) request.setSettingsJson(ByteString.copyFrom(CanonicalJson.writeBytes(settings)));
        return json(control(first(), s -> s.environmentSources(request.build())));
    }
    /**
     * 用项目与任务标识查询已提交的环境构建。
     *
     * @param owner 所属项目主键，全局环境为空
     * @param id 构建作业标识
     * @return 构建进度及终态结果
     */
    public JSONObject job(Long owner, String id) {
        var request = OperationRequest.newBuilder().setProjectId(project(owner)).setJobId(id).build();
        return json(control(first(), s -> s.getOperation(request)));
    }
    /**
     * 指示运行时按共享目录中的摘要检查文件树和入口，不直接发送文件正文。
     *
     * @param owner 所属项目主键，全局环境为空
     * @param filename 用于判断模型包格式的文件名
     * @param digest 模型包的SHA-256摘要
     * @return 文件清单与静态分析得到的候选入口
     */
    public JSONObject inspect(Long owner, String filename, String digest) {
        var req = InspectRequest.newBuilder().setProjectId(project(owner)).setFilename(filename)
                .setPackageDigest(digest).build();
        return json(control(first(), s -> s.inspect(req)));
    }

    /**
     * 为内存中的模型包计算摘要并原子暂存，同一内容已存在时复用。
     *
     * @param content 模型包原始字节
     * @return 运行时在收件区定位原件使用的摘要
     */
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

    /**
     * 提取允许下发给运行时的控制字段，排除旧签名及展示信息。
     *
     * @param config 模型入口与环境等执行配置
     * @return 按控制字段清单整理的入口和预热配置
     */
    public static JSONObject controlConfiguration(JSONObject config) {
        JSONObject source = new JSONObject(true);
        for (String field : CONTROL_FIELDS) if (config.containsKey(field)) source.put(field, config.get(field));
        // 未提供验分用例时仍须完成入口加载、契约解析及节点就绪检查。
        source.putIfAbsent("warmupCases", List.of());
        if (!(source.get("warmupCases") instanceof List<?> cases))
            throw new IllegalArgumentException("验分用例必须是数组");
        for (Object item : cases) {
            if (!(item instanceof Map<?, ?> sample) || !(sample.get("input") instanceof Map<?, ?>)
                    || !sample.containsKey("expected")) {
                throw new IllegalArgumentException("每个验分用例都需要输入对象 input 和预期结果 expected");
            }
        }
        return source;
    }

    /**
     * 先暂存模型包原件，再按共享制品引用调用各节点完成预热。
     *
     * @param model 绑定冻结执行身份的模型
     * @param filename 用于判断模型包格式的文件名
     * @param content 模型包原始字节
     * @param config 模型入口与环境等执行配置
     * @return 已保护私有配置并签名的执行配置
     */
    public JSONObject prepare(RuleModel model, String filename, byte[] content, JSONObject config) {
        return prepareStaged(model, filename, stage(content), config);
    }

    /**
     * 校验环境已发布，同步在用版本并逐节点预热。核对模型身份、包摘要和各节点契约一致后加密私有配置并签名。
     *
     * @param model 绑定冻结执行身份的模型
     * @param filename 用于判断模型包格式的文件名
     * @param digest 模型包的SHA-256摘要
     * @param config 模型入口与环境等执行配置
     * @return 可随模型版本持久化的冻结执行配置
     */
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
        result.put("warmupCaseCount", source.getJSONArray("warmupCases").size());
        result.put("signature", signature(req.getProjectId(), req.getModelId(), result));
        return result;
    }

    /**
     * 编辑或迁移前先核验模型绑定，再读取私有控件。
     *
     * @param model 绑定冻结执行身份的模型
     * @return 可用于重新准备版本的原始执行配置
     */
    public JSONObject managementControls(RuleModel model) {
        verifyBinding(model);
        return privateData.controls(model);
    }

    /**
     * 按模型归属、执行版本和环境摘要组装远程调用所需的七项身份。
     *
     * @param owner 协议格式的项目标识
     * @param id 协议格式的模型标识
     * @param config 包含执行与环境摘要的冻结配置
     * @return 运行时识别同一执行版本使用的协议键
     */
    private static ModelKey key(String owner, String id, JSONObject config) {
        return ModelKey.newBuilder().setProjectId(owner).setModelId(id).setExecutionVersion(config.getString("executionVersion"))
                .setExecutionDigest(config.getString("executionDigest")).setEnvironmentVersionId(config.getString("environmentVersionId"))
                .setEnvDigest(config.getString("envDigest")).setBaseProfileDigest(config.getString("baseProfileDigest")).build();
    }

    /**
     * 用部署密钥对规范 JSON 生成消息认证码，供模型绑定和上传票据共用。
     *
     * @param value 按用途与身份组织的签名内容
     * @return 小写十六进制 HMAC-SHA256
     */
    String mac(Object value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(signingKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(CanonicalJson.writeBytes(value)));
        } catch (GeneralSecurityException error) { throw new IllegalStateException(error); }
    }
    /**
     * 签署与模型执行相关的不可变配置，排除可独立保存的测试参数和签名本身。
     *
     * @param owner 协议格式的项目标识
     * @param id 协议格式的模型标识
     * @param config 待签署或复核的执行配置
     * @return 绑定项目与模型归属的签名
     */
    private String signature(String owner, String id, JSONObject config) {
        var immutable = new TreeMap<>(config);
        for (String mutable : List.of("testParams", "protectedTestParams", "testParamsSource", "signature")) immutable.remove(mutable);
        return mac(List.of("tianshu.python.binding.v1", owner, id, immutable));
    }

    /**
     * 在读取私有配置前确认模型归属、文件与执行契约的签名有效。
     *
     * @param model 绑定冻结执行身份的模型
     */
    public void verifyBinding(RuleModel model) { boundKey(model); }
    /**
     * 以完整归属和原始配置查找验签缓存，未命中时核对包摘要并进行恒定时间签名比较。
     *
     * @param model 绑定冻结执行身份的模型
     * @return 经核验并可直接用于 RPC 的模型身份
     */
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
    /**
     * 发布前依次要求所有节点恢复指定版本，任一节点无法就绪即阻止继续。
     *
     * @param model 绑定冻结执行身份的模型
     */
    public void verifyReady(RuleModel model) {
        requireReady(boundKey(model));
    }

    /**
     * 按冻结身份验证每个推理节点。多节点可能串行恢复大模型，切换前再以共享短期限续期，
     * 防止先完成节点的候选保护在等待后续节点时过期。
     *
     * @param key 已验签的线上或候选模型执行身份
     */
    void requireReady(ModelKey key) {
        requireEnabled();
        for (Node node : nodes) if (!json(control(node, s -> s.ensureReady(key))).getBooleanValue("ready"))
            throw new IllegalStateException("Python 模型尚未完成预热");
        if (nodes.size() > 1) {
            var deadline = io.grpc.Deadline.after(10, TimeUnit.SECONDS);
            for (Node node : nodes) {
                if (!json(control(node, s -> s.withDeadline(deadline).ensureReady(key))).getBooleanValue("ready"))
                    throw new IllegalStateException("Python 模型在切换前未能保持全部节点就绪");
            }
        }
    }

    /** 供试跑回调使用的单次预测入口，节点和执行身份已由客户端绑定。 */
    @FunctionalInterface
    public interface Prediction {
        /**
         * 在当前预览会话中按给定预算预测一条记录。
         *
         * @param inputs 按公开输入契约组织的字段
         * @param timeoutMs 本次预测总预算，单位毫秒
         * @return 符合已冻结输出契约的结果字段
         */
        Map<String,Object> infer(Map<String,Object> inputs, int timeoutMs);
    }

    /**
     * 在独立的预览并发额度内执行无需阶段追踪的试算。
     *
     * @param <T> 回调返回的业务结果类型
     * @param model 绑定冻结执行身份的模型
     * @param score 接收预览预测接口并执行业务试算的回调
     * @return 试算回调返回的业务结果
     */
    public <T> T withPreview(RuleModel model, Function<Prediction,T> score) {
        return withPreview(model, null, score);
    }

    /**
     * 选取一个预览节点并在剩余期限内恢复指定版本，在同一节点执行试算，结束后释放预览许可。
     *
     * @param <T> 回调返回的业务结果类型
     * @param model 绑定冻结执行身份的模型
     * @param trace 可选的本次调用追踪
     * @param score 接收预览预测接口并执行业务试算的回调
     * @return 回调在该预览版本上计算的结果
     */
    public <T> T withPreview(RuleModel model, PythonInferenceTrace trace, Function<Prediction,T> score) {
        if (!previewSlots.tryAcquire()) throw capacity();
        boolean admitted = false;
        Semaphore version = null;
        try {
            ModelKey key = boundKey(model);
            long remaining = Math.min(TimeUnit.SECONDS.toMillis(prepareSeconds), RequestDeadlineContext.remainingMillis());
            if (remaining <= 0) throw failure("TIMEOUT");
            var deadline = io.grpc.Deadline.after(remaining, TimeUnit.MILLISECONDS);
            var waitUntil = deadline.minimum(io.grpc.Deadline.after(30, TimeUnit.SECONDS));
            var gate = previewVersions.get(key, ignored -> new Semaphore(1, true));
            if (!gate.tryAcquire(waitUntil.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS)) {
                if (deadline.isExpired()) throw failure("TIMEOUT");
                throw capacity();
            }
            version = gate;
            admitted = previewAdmission.tryAcquire(waitUntil.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS);
            if (deadline.isExpired()) throw failure("TIMEOUT");
            if (!admitted) throw capacity();
            Node node = route(nextPreview);
            var ready = node.admin.withDeadline(deadline).ensurePreview(key);
            if (!json(ready).getBooleanValue("ready")) throw failure("UNAVAILABLE");
            return score.apply((inputs, budget) -> inferAt(node,key,inputs,budget,true,System.nanoTime(),trace));
        } catch (StatusRuntimeException error) {
            throw error.getStatus().getCode() == io.grpc.Status.Code.DEADLINE_EXCEEDED ? failure("TIMEOUT") : failure("UNAVAILABLE");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw failure("CANCELLED");
        } finally {
            if (admitted) previewAdmission.release();
            if (version != null) version.release();
            previewSlots.release();
        }
    }

    /**
     * 供生命周期事件投递器逐个枚举配置的节点。
     *
     * @return 需要轮询的运行时节点数
     */
    public int lifecycleNodeCount() { return nodes.size(); }

    /**
     * 从指定节点读取尚未确认的事件，后续确认须回到同一节点。
     *
     * @param nodeIndex 从零开始的节点下标
     * @param limit 请求的单批事件上限，最多100条
     * @return 含来源节点标识和事件列表的 JSON 字节串
     */
    public byte[] readLifecycleEvents(int nodeIndex, int limit) {
        var request = LifecycleReadRequest.newBuilder().setLimit(limit).build();
        return nodes.get(nodeIndex).admin.withDeadlineAfter(3, TimeUnit.SECONDS)
                .readLifecycleEvents(request).getJson().toByteArray();
    }

    /**
     * 向原读取节点确认已经持久化的事件，校验实际删除数未超过提交数。
     *
     * @param nodeIndex 从零开始的节点下标
     * @param nodeId 读取批次声明的来源节点标识
     * @param eventIds 已成功写入的事件标识列表
     * @return 本次实际确认的事件数量
     */
    public int acknowledgeLifecycleEvents(int nodeIndex, String nodeId, List<String> eventIds) {
        var request = LifecycleAckRequest.newBuilder().setNodeId(nodeId).addAllEventIds(eventIds).build();
        var reply = json(nodes.get(nodeIndex).admin.withDeadlineAfter(3, TimeUnit.SECONDS).ackLifecycleEvents(request));
        Integer acknowledged = reply.getInteger("acknowledged");
        if (acknowledged == null || acknowledged < 0 || acknowledged > eventIds.size())
            throw new IllegalStateException("Runtime 事件确认数量无效");
        return acknowledged;
    }

    /**
     * 在各节点分别同步权威在线版本清单，部分节点失败时仍尝试其余节点，结束后抛出首个错误。
     *
     * @param required 带数据库采集时间的完整在线版本集合
     */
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

    /**
     * 在三秒共享预算内逐节点申请撤回草稿退池，无法取得有效状态的节点记为不可用。
     *
     * @param key 已核验的冻结模型身份
     * @param idleMillis 要求的最短空闲毫秒数
     * @return 按节点编号排列的回收结果
     */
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
    /**
     * 逐个探测已验签版本的就绪状态，无法访问的节点按未就绪显示。
     *
     * @param model 绑定冻结执行身份的模型
     * @return 环境版本、执行摘要及节点就绪列表
     */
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
    /**
     * 按完整执行身份访问包内指定路径，下载时由运行时导出到共享目录。
     *
     * @param model 绑定冻结执行身份的模型
     * @param path 相对于模型包根目录的路径
     * @param download 为真时下载原文件，否则预览文本
     * @return 文本预览或可据以定位导出内容的文件信息
     */
    public JSONObject file(RuleModel model, String path, boolean download) {
        var req = FileRequest.newBuilder().setModel(boundKey(model)).setPath(path).setDownload(download).build();
        return json(control(first(), s -> s.readFile(req)));
    }
    /**
     * 在指定冻结文件树上提交按序编辑操作，保留原件。
     *
     * @param model 绑定冻结执行身份的模型
     * @param changes 已核验上传凭据的文件操作列表
     * @return 新包摘要和字节数，或内容未变标志
     */
    public JSONObject change(RuleModel model, List<?> changes) {
        var req = ChangeRequest.newBuilder().setModel(boundKey(model)).setChangesJson(ByteString.copyFrom(CanonicalJson.writeBytes(changes))).build();
        return json(control(first(), s -> s.changeFiles(req)));
    }
    /**
     * 仅在收件区或导出区按合法摘要查找普通文件，拒绝链接及未完成的制品。
     *
     * @param area incoming或exports交换区域
     * @param sha 64位小写十六进制摘要
     * @return 已准备好的共享制品路径
     */
    public Path artifact(String area, String sha) {
        if (!Set.of("incoming","exports").contains(area) || sha == null || !sha.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Python 制品引用无效");
        Path path = exchange.resolve(area).resolve(sha);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Python 制品尚未准备");
        return path;
    }

    /**
     * 从指定游标轮转选择节点，避开暂时连接失败的节点，全部失败时仍返回起始节点。
     *
     * @param cursor 线上或预览各自维护的轮转计数器
     * @return 本次调用的目标节点
     */
    private Node route(AtomicInteger cursor) {
        int start = Math.floorMod(cursor.getAndIncrement(), nodes.size());
        for (int i = 0; i < nodes.size(); i++) {
            Node node = nodes.get((start + i) % nodes.size());
            if (node.channel.getState(false) != ConnectivityState.TRANSIENT_FAILURE) return node;
        }
        return nodes.get(start);
    }
    /**
     * 不采集阶段信息时使用此入口提交单次线上预测。
     *
     * @param model 绑定冻结执行身份的模型
     * @param inputs 按公开输入契约组织的字段
     * @param timeoutMs 本次预测总预算，单位毫秒
     * @return 模型输出字段
     */
    public Map<String, Object> infer(RuleModel model, Map<String, Object> inputs, int timeoutMs) {
        return infer(model, inputs, timeoutMs, null);
    }

    /**
     * 尝试占用线上并发额度，核验冻结身份并在一个节点执行预测，结束后归还许可。
     *
     * @param model 绑定冻结执行身份的模型
     * @param inputs 按公开输入契约组织的字段
     * @param timeoutMs 本次预测总预算，单位毫秒
     * @param trace 可选的本次调用追踪
     * @return 经响应校验的输出字段
     */
    public Map<String, Object> infer(RuleModel model, Map<String, Object> inputs, int timeoutMs, PythonInferenceTrace trace) {
        long started = System.nanoTime();
        if (!admission.tryAcquire()) throw capacity();
        try {
            ModelKey key = boundKey(model);
            return inferAt(route(next), key, inputs, timeoutMs, false, started, trace);
        } finally { admission.release(); }
    }

    /**
     * 从总预算扣除本地准备耗时，以独立任务和尝试标识发送一次预测。核对响应归属与返回期限后才交付结果，结果未知时不重发。
     *
     * @param node 本次RPC选定的运行时节点
     * @param key 已核验的冻结模型身份
     * @param inputs 按公开输入契约组织的字段
     * @param timeoutMs 本次预测总预算，单位毫秒
     * @param preview 是否使用预览管理接口
     * @param started 预算起算时的单调时钟纳秒值
     * @param trace 可选的本次调用追踪
     * @return 运行时返回的非空 JSON 对象
     */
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
            ServiceTrace.event("grpc_out", "INFO", "operation", preview ? "InferPreview" : "Infer",
                    "destination_host", "python-runtime", "protocol", "grpc", "input_bytes", payload.length,
                    "task_id", task, "attempt_id", attempt, "trace_id", trace == null ? null : trace.traceId());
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
    /**
     * 为请求或响应生成追踪摘要，未配置字段投影时仅保留数量与字节数。
     *
     * @param key 已核验的冻结模型身份
     * @param input 是否为输入侧
     * @param values 待投影的字段映射
     * @param bytes JSON编码后的字节数
     * @return 可写入当前追踪阶段的受控摘要
     */
    private Map<String, Object> traceSummary(ModelKey key, boolean input, Map<String, Object> values, int bytes) {
        return traceValueFields == null ? Map.of("fieldCount", values.size(), "bytes", bytes)
                : traceValueFields.summary(key, input, values, bytes);
    }

    /**
     * 本地并发额度耗尽或远端拒绝受理时构造统一容量异常。
     *
     * @return 标明模型执行资源已满的异常
     */
    private static ExecutionCapacityException capacity() {
        return new ExecutionCapacityException(ExecutionCapacityException.Resource.MODEL_EXECUTION, "Python 模型执行容量已满");
    }
    /**
     * 将协议失败结果映射为平台可识别的错误类型。
     *
     * @param outcome 运行时返回的失败状态码
     * @return 容量、超时、输入、服务或模型执行异常
     */
    private static RuntimeException failure(String outcome) {
        return switch (outcome) {
            case "NOT_ACCEPTED" -> capacity();
            case "TIMEOUT", "CANCELLED" -> new PlatformException(PlatformCode.REQUEST_TIMEOUT, "Python 推理超时或取消");
            case "INVALID_INPUT" -> new PlatformException(PlatformCode.PARAMETER_INVALID, "输入不符合冻结的 Python 契约");
            case "UNAVAILABLE", "UNKNOWN_OUTCOME" -> new PlatformException(PlatformCode.SERVICE_UNAVAILABLE, "Python Runtime 不可用或调用结果未知");
            default -> new PlatformException(PlatformCode.MODEL_EXECUTION_ERROR, "Python 模型执行失败");
        };
    }
    /** 容器销毁客户端时立即关闭所有管理与推理共用的 gRPC 连接。 */
    @PreDestroy public void close() { nodes.forEach(node -> node.channel.shutdownNow()); }
}
