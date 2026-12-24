package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.artifact.PythonArtifactModels;
import com.hengshucredit.rule.server.artifact.DecisionArtifactPackage;
import com.hengshucredit.rule.model.entity.DecisionArtifact;
import com.hengshucredit.rule.server.model.ModelFileFormat;
import com.hengshucredit.rule.server.service.python.PythonUploadStore;
import com.hengshucredit.rule.server.upload.UploadSecurity;
import com.hengshucredit.rule.server.sftp.SftpObjectStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** 不可变模型原件及冻结制品。数据库只记录相对标识，传输包携带真实字节。 */
@Component
public final class ModelFileStore {
    private record LocalFile(ModelFileStore store, String reference) {}
    private static final ThreadLocal<Map<LocalFile, Supplier<byte[]>>> LOCAL_MODELS = new ThreadLocal<>();

    /** 从解析目标到完成离线订单均只读本机。嵌套规则复用该笔已校验的归档引用，不污染生产缓存。 */
    public static <T> T localOnly(Supplier<T> work) {
        if (isLocalOnly()) return work.get();
        LOCAL_MODELS.set(new LinkedHashMap<>());
        try {
            return work.get();
        } finally {
            LOCAL_MODELS.remove();
        }
    }

    public static boolean isLocalOnly() { return LOCAL_MODELS.get() != null; }

    public static final class LocalArtifactUnavailable extends IllegalArgumentException {
        private LocalArtifactUnavailable() {
            super("本地未找到可用的离线制品，请预先准备对应版本的制品文件");
        }
    }

    private static void requireWritable() {
        if (isLocalOnly()) throw new IllegalStateException("离线测试不允许写入、扫描或同步制品");
    }

    private static final String PREFIX = "ts-file-v1:";
    private static final Pattern KEY = Pattern.compile("(models/[0-9]+|packages)/[0-9a-f]{2}/[\\p{L}\\p{N}_.-]+--[0-9a-f]{64}\\.(onnx|pmml|py|zip|7z|tar(?:\\.(?:gz|bz2|xz))?|tgz|tbz2|txz)");
    private final Path root;
    private final SftpObjectStore shared;
    private final UploadSecurity security;
    private final long fileLimit;
    @Value(ModelFileFormat.PYTHON_SIZE_PROPERTY)
    private long pythonFileLimit = ModelFileFormat.PYTHON_MAX_BYTES;
    private final long cacheLimit;
    private final Map<String, byte[]> cache = new LinkedHashMap<>(16, 0.75f, true);
    private long cachedBytes;
    private final VerifiedFileCache largeFiles = new VerifiedFileCache();
    @Value("${rule-engine.model.local-file-cache-bytes:1073741824}")
    private long localFileCacheBytes;

    /** 关闭本节点使用的模型文件缓存。 */
    @jakarta.annotation.PreDestroy
    void closeLocalCache() { largeFiles.close(); }

    /**
     * 使用默认配置完成模型文件的初始化。
     *
     * @param directory 文件所在目录
     * @param fileLimit 文件限制
     * @param cacheLimit 缓存限制
     * @param security 安全
     */
    public ModelFileStore(String directory, long fileLimit, long cacheLimit, UploadSecurity security) {
        this(directory, fileLimit, cacheLimit, security, null);
    }

    /**
     * 初始化模型文件所需的协作组件。
     *
     * @param directory 文件所在目录
     * @param fileLimit 文件限制
     * @param cacheLimit 缓存限制
     * @param security 安全
     * @param shared SFTP对象存储组件
     */
    @org.springframework.beans.factory.annotation.Autowired
    public ModelFileStore(@Value("${rule-engine.model.storage-directory:./data/model-files}") String directory,
                          @Value("${rule-engine.model.max-file-size-bytes:268435456}") long fileLimit,
                          @Value("${rule-engine.model.file-cache-bytes:134217728}") long cacheLimit,
                          UploadSecurity security, SftpObjectStore shared) {
        this.shared = shared;
        this.root = Path.of(directory).toAbsolutePath().normalize();
        this.fileLimit = fileLimit;
        this.cacheLimit = cacheLimit;
        this.security = security;
    }

    /**
     * 判断是否为引用。
     *
     * @param value 待处理的原值
     * @return 是否为引用
     */
    public static boolean isReference(String value) { return value != null && value.startsWith(PREFIX); }

    /**
     * 读取模型原始字节。调用入口见 {@code ModelVersionTestService.load}。
     *
     * @param store 存储
     * @param owner 资源归属方
     * @param filename 文件名
     * @param format 格式，分支判断包括{@code PMML}
     * @param content 资源内容
     * @param digest 用于核对内容一致性的摘要
     * @return 原始内容的字节数组
     * @throws IllegalStateException 未配置模型文件仓库
     * @throws IllegalArgumentException 模型文件与版本格式不一致
     */
    public static byte[] bytes(ModelFileStore store, Long owner, String filename, String format, String content, String digest) {
        if (store == null) {
            if (isReference(content)) throw new IllegalStateException("未配置模型文件仓库");
            return legacyBytes(content);
        }
        String name = filename == null || filename.isBlank() ? "model." + ("PMML".equalsIgnoreCase(format) ? "pmml" : "onnx") : filename;
        if (format != null && (!format.equalsIgnoreCase(ModelFileFormat.detect(name))
                || isReference(content) && !format.equalsIgnoreCase(ModelFileFormat.detect(content)))) {
            throw new IllegalArgumentException("模型文件与版本格式不一致");
        }
        return store.model(owner, name, content, digest);
    }

    /**
     * 计算模型内容摘要。调用入口见 {@code install}。
     *
     * @param content 资源内容
     * @return 模型内容摘要
     * @throws IllegalArgumentException 模型文件标识无效
     */
    public static String contentDigest(String content) {
        if (!isReference(content)) return Sha256Digests.bytes(legacyBytes(content));
        if (!KEY.matcher(content.substring(PREFIX.length())).matches()) throw new IllegalArgumentException("模型文件标识无效");
        int start = content.lastIndexOf("--") + 2;
        return content.substring(start, start + 64);
    }

    /**
     * 读取旧存储格式的文件内容。供 {@code bytes} 使用。
     *
     * @param content 资源内容
     * @return 按所选存储位置读取的文件原始字节
     * @throws IllegalArgumentException 模型内容为空
     */
    private static byte[] legacyBytes(String content) {
        if (content == null) throw new IllegalArgumentException("模型内容为空");
        try { return Base64.getDecoder().decode(content); }
        catch (IllegalArgumentException invalidBase64) {
            if (content.stripLeading().startsWith("<")) return content.getBytes(StandardCharsets.UTF_8);
            throw invalidBase64;
        }
    }

    /**
     * 读取当前快照绑定的字节内容。调用入口见 {@code checkedSnapshot}。
     *
     * @param store 存储
     * @param snapshot 本次操作所依据的快照
     * @return 按所选存储位置读取的文件原始字节
     * @throws IllegalStateException 未配置版本制品仓库
     */
    public static byte[] snapshotBytes(ModelFileStore store, Map<String, Object> snapshot) {
        if (snapshot.get("packageFile") instanceof String file) {
            if (store == null) throw new IllegalStateException("未配置版本制品仓库");
            return store.packageBytes(file, String.valueOf(snapshot.get("packageDigest")));
        }
        return Base64.getDecoder().decode(String.valueOf(snapshot.get("packageContent")));
    }

    /**
     * 历史快照外移后仍按原序列化内容验证原配置摘要，保持已发布制品的归因。
     *
     * @param store 存储
     * @param json JSON原文
     * @param expected 预期值
     * @return 通过文件引用核对的快照内容
     */
    public static Map<String,Object> checkedSnapshot(ModelFileStore store, String json, String expected) {
        if (json == null || expected == null) throw new IllegalArgumentException("缺少模型版本快照");
        // 旧快照的 packageContent 可能超过普通 JSON 字符串读取上限。
        Map<String,Object> snapshot = com.hengshucredit.rule.server.artifact.CanonicalJson.readModelSnapshot(json);
        if (Sha256Digests.text(json).equals(expected)) return snapshot;
        if (store != null && expected.equals(snapshot.get("legacyInlineDigest")) && snapshot.containsKey("packageFile")) {
            var original = new LinkedHashMap<>(snapshot);
            original.remove("legacyInlineDigest");
            original.remove("packageFile");
            original.put("packageContent", Base64.getEncoder().encodeToString(snapshotBytes(store, snapshot)));
            if (expected.equals(Sha256Digests.text(com.hengshucredit.rule.server.artifact.CanonicalJson.write(original)))) return snapshot;
        }
        throw new IllegalArgumentException("模型版本执行快照摘要校验失败");
    }

    /**
     * 确定模型文件所属的存储范围。供 {@code model} 使用。
     *
     * @param projectId 本次访问资源所属的项目主键
     * @return 模型文件所属的存储范围
     */
    private static String scope(Long projectId) { return "models/" + (projectId == null ? 0L : projectId); }

    /**
     * 验收模型文件并取得不可变引用。调用入口见 {@code ingestConfiguration}。
     *
     * @param projectId 本次访问资源所属的项目主键
     * @param filename 文件名
     * @param bytes 原始字节序列
     * @return 用于持久化的模型文件引用
     */
    public String accept(Long projectId, String filename, byte[] bytes) {
        return saveOriginal(projectId, filename, bytes, false);
    }

    /**
     * 接收Python模型包并核验文件内容。调用入口见 {@code RuleModelService.buildUploadSnapshot}。
     *
     * @param owner 资源归属方
     * @param filename 文件名
     * @param staged 暂存的数据
     * @return 用于持久化的模型文件引用
     * @throws IllegalArgumentException Python 模型包格式或大小无效
     * @throws IOException 读取历史模型原件失败
     */
    public String acceptPython(Long owner, String filename, PythonUploadStore.Verified staged) throws IOException {
        requireWritable();
        UploadSecurity.filename(filename);
        if (!ModelFileFormat.PYTHON.equals(ModelFileFormat.detect(filename)) || staged.size() > pythonFileLimit)
            throw new IllegalArgumentException("Python 模型包格式或大小无效");
        // 源文件逐块在 Runtime 解码，归档前缀可在传送到 SFTP 之前检查。
        if (!filename.toLowerCase(Locale.ROOT).endsWith(".py")) {
            try (var src = Files.newInputStream(staged.path())) { ModelFileFormat.checkPythonContainer(filename, src.readNBytes(512)); }
        }
        String ref = key(scope(owner), filename, staged.digest());
        if (shared != null) shared.putArchive(ref, staged.digest(), staged.path(), staged.size());
        else {
            Path destination = path(ref);
            Files.createDirectories(destination.getParent());
            Path tmp = Files.createTempFile(destination.getParent(), ".python-", ".tmp");
            try {
                Files.copy(staged.path(), tmp, StandardCopyOption.REPLACE_EXISTING);
                Files.move(tmp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(tmp); }
        }
        return ref;
    }

    /**
     * 冻结版本或数据库历史记录可复用已扫描的同摘要文件；外部新上传始终重新扫描。
     *
     * @param projectId 本次访问资源所属的项目主键
     * @param filename 文件名
     * @param bytes 原始字节序列
     * @return 来源快照
     */
    public String fromSnapshot(Long projectId, String filename, byte[] bytes) {
        return saveOriginal(projectId, filename, bytes, true);
    }

    /**
     * 制品解码已验证原件摘要。目标安装已有相同原件时只校验存储，不展开第二份模型权重。
     *
     * @param projectId 本次访问资源所属的项目主键
     * @param filename 文件名
     * @param length 数据长度
     * @param digest 用于核对内容一致性的摘要
     * @param source 在需要时提供值的回调
     * @return 来源已核验快照
     */
    public String fromVerifiedSnapshot(Long projectId, String filename, int length, String digest,
                                       java.util.function.Supplier<byte[]> source) {
        UploadSecurity.filename(filename);
        if (length <= 0 || length > fileLimit || digest == null || !digest.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("冻结模型文件大小或摘要无效");
        ModelFileFormat.detect(filename);
        String reference = key(scope(projectId), filename, digest);
        if (isLocalOnly()) {
            // 已有输出时不展开任何模型。仅当本笔确实需要推理时，才读取绑定的本地制品组件。
            LOCAL_MODELS.get().putIfAbsent(new LocalFile(this, reference), () -> {
                byte[] original = source.get();
                if (original == null || original.length != length) throw new LocalArtifactUnavailable();
                checkDigest(original, digest);
                return original;
            });
            return reference;
        }
        if (shared != null ? shared.contains(reference) : Files.exists(path(reference), LinkOption.NOFOLLOW_LINKS)) {
            if (largeFiles.verifies(reference, digest, length)) return reference;
            if (verifiedRead(reference, digest).length != length) throw new IllegalArgumentException("冻结模型大小不匹配");
            return reference;
        }
        byte[] original = source.get();
        if (original.length != length) throw new IllegalArgumentException("冻结模型大小不匹配");
        checkDigest(original, digest);
        return accept(projectId, filename, original);
    }

    /**
     * 检查并保存模型原件，返回持久化使用的存储标识。供 {@code accept} 使用。
     *
     * @param projectId 本次访问资源所属的项目主键
     * @param filename 文件名
     * @param bytes 原始字节序列
     * @param trustedSnapshot 是否可信快照
     * @return 用于持久化的模型文件引用
     * @throws IllegalArgumentException 模型大小超过限制或为空
     */
    private String saveOriginal(Long projectId, String filename, byte[] bytes, boolean trustedSnapshot) {
        requireWritable();
        UploadSecurity.filename(filename);
        if (bytes.length == 0 || bytes.length > fileLimit) throw new IllegalArgumentException("模型大小超过限制或为空");
        ModelFileFormat.detect(filename);
        String digest = Sha256Digests.bytes(bytes);
        String reference = key(scope(projectId), filename, digest);
        if (trustedSnapshot && (shared != null ? shared.contains(reference) : Files.exists(path(reference), LinkOption.NOFOLLOW_LINKS))) {
            verifiedRead(reference, digest);
            return reference;
        }
        screen(filename, bytes);
        install(reference, bytes);
        return reference;
    }

    /**
     * 用小样本确认当前节点的 ClamD 能处理 INSTREAM，导入时仍独立扫描每个原件。
     *
     * @return 扫描问题，无可用值时返回 null
     */
    public String importScanIssue() {
        requireWritable();
        var probe = security.scan("tianshu-upload-readiness".getBytes(StandardCharsets.US_ASCII));
        if ("CLEAN".equals(probe.status())) return null;
        return "模型扫描服务未就绪：" + probe.message() + "。请核对 ClamD、病毒库与服务端连接后重新预检。";
    }

    /**
     * 在文件落库前执行安全检查。供 {@code saveOriginal} 使用。
     *
     * @param filename 文件名
     * @param bytes 原始字节序列
     */
    private void screen(String filename, byte[] bytes) {
        requireWritable();
        if (bytes.length == 0 || bytes.length > fileLimit) throw new IllegalArgumentException("模型文件大小无效");
        var result = security.scan(bytes);
        if (!"CLEAN".equals(result.status())) {
            throw new IllegalArgumentException("模型安全检测 " + result.status() + "：" + result.message() + "。模型未入库");
        }
        checkStandalone(filename, bytes);
    }

    private static void checkStandalone(String filename, byte[] bytes) {
        switch (ModelFileFormat.detect(filename)) {
            case "PMML" -> requireStandalonePmml(bytes);
            case "ONNX" -> com.hengshucredit.rule.server.upload.StandaloneOnnx.require(bytes);
            case ModelFileFormat.PYTHON -> ModelFileFormat.checkPythonContainer(filename, bytes);
            default -> throw new IllegalArgumentException("不支持的模型文件格式");
        }
    }

    /**
     * 外来迁移包只能携带原件，本机存储定位符不能从迁移包导入。
     *
     * @param cfg 配置
     * @param owner 资源归属方
     */
    public void ingestConfiguration(Map<String, Object> cfg, Long owner) {
        cfg.remove("_modelContentVersionId");
        if (!(cfg.get("modelContent") instanceof String data) || isReference(data)) {
            throw new IllegalArgumentException("模型迁移包缺少可验证的原始文件");
        }
        if (data.length() > 4L * ((fileLimit + 2) / 3)) throw new IllegalArgumentException("模型迁移原件超过上传大小上限");
        ingestConfiguration(cfg, owner, legacyBytes(data));
    }

    /**
     * 导入配置中携带的文件并建立存储引用。
     *
     * @param cfg 配置
     * @param owner 资源归属方
     * @param bytes 原始字节序列
     * @throws IllegalArgumentException 模型迁移原件超过上传大小上限
     */
    public void ingestConfiguration(Map<String,Object> cfg, Long owner, byte[] bytes) {
        if (bytes.length > fileLimit) throw new IllegalArgumentException("模型迁移原件超过上传大小上限");
        checkDigest(bytes, (String) cfg.get("modelDigest"));
        String ref = accept(owner, (String) cfg.get("modelFileName"), bytes);
        cfg.put("modelContent", ref);
        cfg.put("modelDigest", Sha256Digests.bytes(bytes));
        cfg.put("modelFileSize", (long) bytes.length);
    }

    /**
     * 检查嵌入配置的模型内容。调用入口见 {@code importLegacyFile}。
     *
     * @param pack 打包
     */
    public void screenEmbeddedModels(DecisionArtifactPackage pack) {
        for (var c : pack.getComponents().values()) {
            if ("MODEL".equals(c.getMetadata().get("resourceType"))) {
                Object declared = c.getMetadata().get("modelFormat");
                Object nested = c.getMetadata().get("model") instanceof Map<?,?> m ? m.get("modelFormat") : null;
                String format = String.valueOf(nested == null ? declared : nested);
                if (declared != null && !format.equalsIgnoreCase(declared.toString())) throw new IllegalArgumentException("制品模型格式声明冲突");
                String filename = c.getMetadata().get("model") instanceof Map<?,?> model && model.get("modelFileName") instanceof String name
                        ? name : "embedded." + format;
                if (!format.equalsIgnoreCase(ModelFileFormat.detect(filename))) throw new IllegalArgumentException("制品模型文件格式声明冲突");
                if (PythonArtifactModels.isArchiveReference(c)) {
                    var model = PythonArtifactModels.component(c);
                    PythonArtifactModels.requireArchiveIdentity(c, model);
                    String ref = pythonReference(model.getProjectId(), filename, model.getModelDigest());
                    verifyPythonReference(model.getProjectId(), ref, model.getModelDigest());
                } else screen(UploadSecurity.filename(filename), c.getContent());
            }
        }
    }

    /**
     * 获取制品可传输的实际文件内容。调用入口见 {@code ModelFileMigration.artifacts}。
     *
     * @param pack 打包
     * @param bytes 原始字节序列
     * @return 制品内容的字节数组
     */
    public byte[] artifactContent(DecisionArtifactPackage pack, byte[] bytes) {
        if (!hasStoredModels(pack)) return bytes;
        String digest = Sha256Digests.bytes(bytes);
        String ref = key("packages", "snapshot.zip", digest);
        install(ref, bytes);
        if (cacheLimit > 0 && bytes.length > cacheLimit / 4) largeFiles.put(ref, bytes, localFileCacheBytes);
        return ref.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 判断制品内容是否引用独立存储的模型文件。供 {@code artifactContent} 使用。
     *
     * @param pack 打包
     * @return 制品内容是否引用独立存储的模型文件
     */
    private boolean hasStoredModels(DecisionArtifactPackage pack) {
        return pack.getComponents().values().stream().anyMatch(c -> "MODEL".equals(c.getMetadata().get("resourceType"))
                || c.getPath().startsWith("resources/versions/MODEL-")
                || c.getPath().startsWith("resources/versions/MODEL_OUTPUT-"));
    }

    /**
     * 判断制品是否使用共享文件存储。
     *
     * @param pack 打包
     * @return 制品是否使用共享文件存储
     */
    public boolean storesSharedArchive(DecisionArtifactPackage pack) { return shared != null && hasStoredModels(pack); }

    /**
     * 将归档内容写入共享存储。
     *
     * @param pack 打包
     * @param archive 归档
     * @param digest 用于核对内容一致性的摘要
     * @param length 数据长度
     * @return 归档的字节数组
     */
    public byte[] storeArchive(DecisionArtifactPackage pack, Path archive, String digest, int length) {
        requireWritable();
        String ref = key("packages", "snapshot.zip", digest);
        shared.putArchive(ref, digest, archive, length);
        return ref.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 读取模型原件。调用入口见 {@code bytes}。
     *
     * @param projectId 本次访问资源所属的项目主键
     * @param fileName 文件名
     * @param content 资源内容
     * @param expectedDigest 预期摘要
     * @return 模型的字节数组
     */
    public byte[] model(Long projectId, String fileName, String content, String expectedDigest) {
        if (content == null || content.isBlank()) throw new IllegalArgumentException("模型文件内容为空");
        if (!isReference(content)) {
            byte[] legacy = legacyBytes(content);
            checkDigest(legacy, expectedDigest);
            if (isLocalOnly()) {
                if (legacy.length == 0 || legacy.length > fileLimit) throw new IllegalArgumentException("模型文件大小无效");
                checkStandalone(fileName, legacy);
            } else fromSnapshot(projectId, fileName, legacy);
            return legacy;
        }
        if (!content.startsWith(PREFIX + scope(projectId) + "/")) throw new IllegalArgumentException("模型文件不属于此作用域");
        return verifiedRead(content, expectedDigest);
    }

    /** 在申请模型字节数组前核对普通模型的内存限额。 */
    public void requireInMemorySize(long size) {
        if (size <= 0 || size > fileLimit) throw new IllegalArgumentException("模型迁移原件超过上传大小上限或为空");
    }

    /** 直接将已固定版本的原件流写入归档。核对受管归属与绑定，拒绝变更后的内容。 */
    public void exportOriginal(Long owner, String ref, String digest, long size, java.io.OutputStream output)
            throws IOException {
        if (!isReference(ref) || !ref.startsWith(PREFIX + scope(owner) + "/")
                || !contentDigest(ref).equals(digest))
            throw new IllegalArgumentException("迁移模型文件与作用域或摘要不符");
        try (var in = shared == null ? Files.newInputStream(path(ref)) : shared.openBoundModel(ref, digest)) {
            com.hengshucredit.rule.server.artifact.DecisionArtifactPackageCodec.copyVerified(in, output, size, digest);
        }
    }

    /** 超过内存原件上限的 Python 包按项目与摘要冻结，避免复制权重至每个下游制品。 */
    public boolean requiresArchiveReference(Long bytes) {
        return bytes != null && bytes > Math.min(fileLimit, 256L << 20);
    }

    /** 只按服务端的规则构造受管原件位置，拒绝来自制品的任意路径。 */
    public String pythonReference(Long owner, String filename, String digest) {
        UploadSecurity.filename(filename);
        if (!ModelFileFormat.PYTHON.equals(ModelFileFormat.detect(filename))
                || digest == null || !digest.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Python 模型原件标识无效");
        return key(scope(owner), filename, digest);
    }

    /**
     * 治理快照只需验证原件归属及摘要，不展开归档也不在堆上构造完整副本。
     *
     * @param projectId 本次访问资源所属的项目主键
     * @param ref 需要定位的资源引用
     * @param expected 预期值
     */
    public void verifyPythonReference(Long projectId, String ref, String expected) {
        if (!isReference(ref) || !ref.startsWith(PREFIX + scope(projectId) + "/")
                || !ModelFileFormat.PYTHON.equals(ModelFileFormat.detect(ref)) || !contentDigest(ref).equals(expected))
            throw new IllegalArgumentException("Python 原件与项目归属或摘要不符");
        if (isLocalOnly()) {
            verifiedRead(ref, expected);
            return;
        }
        Path local = path(ref);
        try (var input = shared == null ? Files.newInputStream(local) : shared.openBoundModel(ref, expected)) {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] block = new byte[65536];
            long size = 0;
            for (int n; (n = input.read(block)) != -1;) {
                size += n;
                if (size > pythonFileLimit) throw new IllegalArgumentException("Python 原件超过文件上限");
                digest.update(block, 0, n);
            }
            if (size == 0 || !java.util.HexFormat.of().formatHex(digest.digest()).equals(expected))
                throw new IllegalArgumentException("Python 原件内容与摘要不符");
        } catch (IOException | java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException("不能验证 Python 模型原件", error);
        }
    }

    /**
     * 将模型引用迁移到目标位置。调用入口见 {@code ModelFileMigration.models}。
     *
     * @param owner 资源归属方
     * @param filename 文件名
     * @param content 资源内容
     * @param digest 用于核对内容一致性的摘要
     * @return 迁移后的内容或文件引用
     */
    public String relocate(Long owner, String filename, String content, String digest) {
        if (isReference(content)) {
            if (ModelFileFormat.PYTHON.equals(ModelFileFormat.detect(filename)))
                verifyPythonReference(owner, content, digest);
            else model(owner, filename, content, digest);
            return content;
        }
        byte[] original = legacyBytes(content);
        checkDigest(original, digest);
        return fromSnapshot(owner, filename, original);
    }

    /**
     * 将决策制品包写入文件存储。调用入口见 {@code ModelFileMigration.snapshots}。
     *
     * @param bytes 原始字节序列
     * @return 制品包对应的存储标识
     */
    public String savePackage(byte[] bytes) {
        String reference = key("packages", "snapshot.zip", Sha256Digests.bytes(bytes));
        install(reference, bytes);
        return reference;
    }

    /**
     * 按制品引用读取完整包内容。调用入口见 {@code snapshotBytes}。
     *
     * @param value 待处理的原值
     * @param digest 用于核对内容一致性的摘要
     * @return 按所选存储位置读取的文件原始字节
     * @throws IllegalArgumentException 模型制品引用类型无效
     */
    public byte[] packageBytes(String value, String digest) {
        if (!isReference(value)) return Base64.getDecoder().decode(value);
        if (!value.startsWith(PREFIX + "packages/")) throw new IllegalArgumentException("模型制品引用类型无效");
        return verifiedRead(value, digest);
    }

    /**
     * 查找制品实际使用的文件。调用入口见 {@code hydrated}。
     *
     * @param stored 已保存的值
     * @param digest 用于核对内容一致性的摘要
     * @return 制品的字节数组
     */
    public byte[] resolveArtifact(byte[] stored, String digest) {
        if (stored == null || stored.length > 512 || stored.length < PREFIX.length() || stored[0] != 't') return stored;
        String ref = new String(stored, StandardCharsets.UTF_8);
        return isReference(ref) ? packageBytes(ref, digest) : stored;
    }

    /**
     * 将文件内容还原到需要真实字节的制品对象中。
     *
     * @param store 存储
     * @param artifact 冻结的规则制品与摘要
     * @return 决策制品
     */
    public static DecisionArtifact hydrated(ModelFileStore store, DecisionArtifact artifact) {
        if (store != null && artifact != null) artifact.setPackageContent(store.resolveArtifact(artifact.getPackageContent(), artifact.getPackageDigest()));
        return artifact;
    }

    /**
     * 依据文件标识生成本地缓存键。供 {@code savePackage} 使用。
     *
     * @param directory 文件所在目录
     * @param filename 文件名
     * @param digest 用于核对内容一致性的摘要
     * @return 用于区分模型文件的键
     */
    private static String key(String directory, String filename, String digest) {
        String lower = filename.toLowerCase(Locale.ROOT);
        int dot = lower.endsWith(".tar.gz") || lower.endsWith(".tar.bz2") || lower.endsWith(".tar.xz")
                ? lower.lastIndexOf(".tar.") : filename.lastIndexOf('.');
        String stem = filename.substring(0, dot).replaceAll("[^\\p{L}\\p{N}_.-]", "_");
        stem = stem.codePoints().limit(42).collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
        if (stem.isBlank() || stem.matches("(?i)^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?$")) stem = "_" + stem;
        return PREFIX + directory + "/" + digest.substring(0, 2) + "/" + stem + "--" + digest + filename.substring(dot).toLowerCase(Locale.ROOT);
    }

    /**
     * 将存储标识解析为本地路径。供 {@code install} 使用。
     *
     * @param reference 当前字段或资源引用
     * @return 解析得到的本地文件路径
     * @throws IllegalArgumentException 模型文件标识无效
     * @throws IllegalStateException 模型存储目录包含符号链接
     */
    private Path path(String reference) {
        String key = reference.substring(PREFIX.length());
        if (!KEY.matcher(key).matches()) throw new IllegalArgumentException("模型文件标识无效");
        Path target = root.resolve(key).normalize();
        for (Path p = target; !p.equals(root); p = p.getParent()) {
            if (Files.isSymbolicLink(p)) throw new IllegalStateException("模型存储目录包含符号链接");
        }
        return target;
    }

    /**
     * 安装通过校验的文件副本。供 {@code savePackage} 使用。
     *
     * @param reference 当前字段或资源引用
     * @param bytes 原始字节序列
     * @throws IllegalStateException 写入失败或本地存储卷不支持同目录原子重命名
     */
    private void install(String reference, byte[] bytes) {
        requireWritable();
        if (shared != null) {
            shared.put(reference, contentDigest(reference), bytes);
            return;
        }
        Path dest = path(reference);
        if (Files.isRegularFile(dest, LinkOption.NOFOLLOW_LINKS)) {
            verifiedRead(reference, null);
            return;
        }
        try {
            Files.createDirectories(dest.getParent());
            Path temp = Files.createTempFile(dest.getParent(), ".upload-", ".tmp");
            try {
                try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                    ByteBuffer buffer = ByteBuffer.wrap(bytes);
                    while (buffer.hasRemaining()) channel.write(buffer);
                    channel.force(true);
                }
                try {
                    Files.move(temp, dest, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    throw new IOException("模型存储卷必须支持同目录原子重命名", unsupported);
                } catch (IOException raced) {
                    // Windows may return AccessDeniedException when another writer already installed the same immutable file.
                    if (!Files.isRegularFile(dest, LinkOption.NOFOLLOW_LINKS)) throw raced;
                    verifiedRead(reference, null);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException e) { throw new IllegalStateException("写入模型存储失败", e); }
    }

    /**
     * 读取文件并核对其内容摘要。供 {@code model} 使用。
     *
     * @param ref 需要定位的资源引用
     * @param expected 预期值
     * @return 已核验读取的字节数组
     * @throws IllegalStateException 模型文件缺失或无法读取
     */
    private byte[] verifiedRead(String ref, String expected) {
        String digest = contentDigest(ref);
        checkExpected(expected, digest);
        synchronized (cache) {
            byte[] found = cache.get(ref);
            if (found != null) return found.clone();
        }
        if (shared != null && cacheLimit > 0 && localFileCacheBytes > 0) {
            byte[] local = largeFiles.read(ref, digest);
            if (local != null) return local;
        }
        try {
            long limit = ref.startsWith(PREFIX + "models/") ? fileLimit : 512L * 1024 * 1024;
            byte[] bytes;
            if (isLocalOnly()) {
                if (Files.isRegularFile(path(ref), LinkOption.NOFOLLOW_LINKS)) {
                    bytes = readFile(ref, limit);
                    checkDigest(bytes, digest);
                    return bytes;
                }
                var component = LOCAL_MODELS.get().get(new LocalFile(this, ref));
                if (component == null) throw new LocalArtifactUnavailable();
                return component.get();
            }
            if (shared != null) {
                if (!shared.contains(ref)) importLegacyFile(ref, digest, limit);
                bytes = shared.read(ref, digest, limit);
            } else {
                bytes = readFile(ref, limit);
            }
            checkDigest(bytes, digest);
            if (shared != null && cacheLimit > 0 && bytes.length > cacheLimit / 4 && localFileCacheBytes >= bytes.length)
                largeFiles.put(ref, bytes, localFileCacheBytes);
            else if (bytes.length <= cacheLimit) synchronized (cache) {
                if (cache.put(ref, bytes.clone()) == null) cachedBytes += bytes.length;
                while (cachedBytes > cacheLimit) {
                    var iterator = cache.entrySet().iterator();
                    cachedBytes -= iterator.next().getValue().length;
                    iterator.remove();
                }
            }
            return bytes;
        } catch (IOException e) { throw new IllegalStateException("模型文件缺失或无法读取：" + ref, e); }
    }

    /**
     * 读取模型文件的原始字节。供 {@code ensureShared} 使用。
     *
     * @param ref 需要定位的资源引用
     * @param limit 本次读取的数量上限
     * @return 文件的字节数组
     * @throws IllegalArgumentException 文件超出读取上限
     * @throws IOException 读取历史模型原件失败
     */
    private byte[] readFile(String ref, long limit) throws IOException {
        Path source = path(ref);
        if (Files.size(source) > limit) throw new IllegalArgumentException("文件超出读取上限");
        return Files.readAllBytes(source);
    }

    /**
     * 确认当前文件可以从共享存储读取。
     * Explicit migration reads through to storage even if a JVM has already warmed its cache.
     * <p>调用入口见 {@code ModelFileMigration.ensureModel}。
     *
     * @param ref 需要定位的资源引用
     * @param expected 预期值
     */
    public void ensureShared(String ref, String expected) {
        requireWritable();
        if (!isReference(ref)) throw new IllegalArgumentException("缺少不可变文件引用");
        String digest = contentDigest(ref);
        checkExpected(expected, digest);
        long limit = ref.startsWith(PREFIX + "packages/") ? 512L * 1024 * 1024 : fileLimit;
        try {
            if (shared == null) {
                checkDigest(readFile(ref, limit),digest);
            } else {
                if (!shared.contains(ref)) importLegacyFile(ref,digest,limit);
                shared.read(ref,digest,limit);
            }
        } catch (IOException e) { throw new IllegalStateException("迁移时无法读取旧模型卷：" + ref, e); }
    }

    /**
     * 核对文件与预期摘要是否相符。供 {@code ensureShared} 使用。
     *
     * @param expected 预期值
     * @param digest 用于核对内容一致性的摘要
     * @throws IllegalArgumentException 模型引用与保存摘要不一致
     */
    private static void checkExpected(String expected, String digest) {
        if (expected != null && !expected.isBlank() && !digest.equalsIgnoreCase(expected))
            throw new IllegalArgumentException("模型引用与保存摘要不一致");
    }

    /**
     * 导入旧版本保存在本机的模型文件。供 {@code ensureShared} 使用。
     *
     * @param ref 需要定位的资源引用
     * @param digest 用于核对内容一致性的摘要
     * @param limit 本次读取的数量上限
     * @throws IOException 读取历史模型原件失败
     */
    private void importLegacyFile(String ref, String digest, long limit) throws IOException {
        if (shared.restoreFromDatabase(ref, digest, limit)) return;
        byte[] bytes = readFile(ref, limit);
        checkDigest(bytes, digest);
        boolean archive = ref.startsWith(PREFIX + "packages/");
        if (archive) {
            var decoded = new com.hengshucredit.rule.server.artifact.DecisionArtifactPackageCodec().decode(bytes);
            screenEmbeddedModels(decoded.getArtifactPackage());
        } else {
            screen(path(ref).getFileName().toString(), bytes);
        }
        shared.put(ref, digest, bytes);
    }

    /**
     * 校验文件摘要格式和内容一致性。供 {@code model} 使用。
     *
     * @param bytes 原始字节序列
     * @param digest 用于核对内容一致性的摘要
     * @throws IllegalArgumentException 模型文件内容摘要校验失败
     */
    private static void checkDigest(byte[] bytes, String digest) {
        if (digest != null && !digest.isBlank() && !digest.equalsIgnoreCase(Sha256Digests.bytes(bytes))) {
            throw new IllegalArgumentException("模型文件内容摘要校验失败");
        }
    }

    /**
     * 校验PMML可独立加载，避免依赖额外文件。供 {@code screen} 使用。
     *
     * @param bytes 原始字节序列
     */
    private static void requireStandalonePmml(byte[] bytes) {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        try {
            var reader = factory.createXMLStreamReader(new ByteArrayInputStream(bytes));
            try {
                boolean rootSeen = false;
                while (reader.hasNext()) {
                    int event = reader.next();
                    if (event == XMLStreamConstants.DTD) throw new IllegalArgumentException("PMML 禁止文档类型声明");
                    if (event == XMLStreamConstants.START_ELEMENT && !rootSeen) {
                        if (!"PMML".equals(reader.getLocalName())) throw new IllegalArgumentException("模型根元素必须为 PMML");
                        rootSeen = true;
                    }
                }
                if (!rootSeen) throw new IllegalArgumentException("PMML 文档为空");
            } finally { reader.close(); }
        } catch (javax.xml.stream.XMLStreamException e) { throw new IllegalArgumentException("PMML 文档无效", e); }
    }
}
