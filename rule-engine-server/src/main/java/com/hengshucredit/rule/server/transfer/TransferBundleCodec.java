package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.service.python.PythonUploadStore;
import com.hengshucredit.rule.server.artifact.DecisionArtifactPackage;
import com.hengshucredit.rule.server.artifact.DecisionArtifactPackageCodec;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 仅在用户导出请求中编码；复用 ZIP 完整性校验与解压预算，不写服务器文件或制品表。 */
public final class TransferBundleCodec {
    /** 仅保留冻结时确认的大小、摘要和读取方法，不持有模型数据或打开的连接。 */
    record ModelBody(int size, String digest, DecisionArtifactPackage.PayloadWriter writer) {}
    public static final String PACKAGE_KIND = "TIANSHU_RESOURCE_TRANSFER";
    private final DecisionArtifactPackageCodec zip = DecisionArtifactPackageCodec.forTransfer();

    /**
     * 生成不携带额外函数库的迁移包。
     *
     * @param bundle 迁移资源清单、起点与警告
     * @return 编码后的 ZIP 字节
     */
    public byte[] encode(TransferBundle bundle) {
        return encode(bundle, Map.of());
    }

    /**
     * 将业务清单和函数扩展组装成归档。
     *
     * @param bundle 迁移资源清单、起点与警告
     * @param libraries 按资源键关联的函数扩展包
     * @return 包含校验信息的迁移包字节
     */
    byte[] encode(TransferBundle bundle, Map<String,TransferFunctionLibraries.Library> libraries) {
        return encode(bundle, libraries, Map.of());
    }

    byte[] encode(TransferBundle bundle, Map<String,TransferFunctionLibraries.Library> libraries, Map<String,ModelBody> models) {
        return zip.encode(archive(bundle, libraries, null, models));
    }

    /**
     * 将资源及函数扩展归档直接写入目标流。
     *
     * @param bundle 迁移资源清单、起点与警告
     * @param libraries 按资源键关联的函数扩展包
     * @param sink 接收归档内容的输出流
     * @throws java.io.IOException 写入 ZIP 失败
     */
    void encodeTo(TransferBundle bundle, Map<String,TransferFunctionLibraries.Library> libraries, java.io.OutputStream sink)
            throws java.io.IOException {
        encodeTo(bundle, libraries, Map.of(), sink);
    }

    void encodeTo(TransferBundle bundle, Map<String,TransferFunctionLibraries.Library> libraries,
                  Map<String,ModelBody> models, java.io.OutputStream sink) throws java.io.IOException {
        zip.encodeTo(archive(bundle, libraries, null, models), sink);
    }

    /**
     * 将带 SFTP 文件描述和正文的迁移包写到输出流。
     *
     * @param files 已核对的资源清单与文件集合
     * @param libraries 按资源键关联的函数扩展包
     * @param sink 接收归档内容的输出流
     * @throws java.io.IOException 写入 ZIP 失败
     */
    void encodeTo(TransferSftpFiles.Packed files, Map<String,TransferFunctionLibraries.Library> libraries,
                  java.io.OutputStream sink) throws java.io.IOException {
        encodeTo(files, libraries, Map.of(), sink);
    }

    void encodeTo(TransferSftpFiles.Packed files, Map<String,TransferFunctionLibraries.Library> libraries,
                  Map<String,ModelBody> models, java.io.OutputStream sink) throws java.io.IOException {
        zip.encodeTo(archive(files.bundle(), libraries, files, models), sink);
    }

    /**
     * 校验引用并移除凭据，分离模型原件，按摘要去重函数库和文件，最后检查组件总量。
     *
     * @param bundle 迁移资源清单、起点与警告
     * @param libraries 按资源键关联的函数扩展包
     * @param files 可选的 SFTP 文件清单与正文
     * @return 待编码的迁移归档及格式元数据
     */
    private DecisionArtifactPackage archive(TransferBundle bundle, Map<String,TransferFunctionLibraries.Library> libraries,
                                            TransferSftpFiles.Packed files, Map<String,ModelBody> models) {
        bundle.resources().forEach(TransferVersionReferences::descriptors);
        validate(bundle);
        DecisionArtifactPackage archive = new DecisionArtifactPackage();
        archive.putMetadata("packageKind", PACKAGE_KIND);
        boolean includesModels = !models.isEmpty() || bundle.resources().stream()
                .anyMatch(r -> r.key().startsWith("MODEL:") && r.configuration().get("modelContent") instanceof String);
        archive.putMetadata("resourceFormatVersion", bundle.resources().stream().anyMatch(r -> !r.pageSettings().isEmpty() || r.configuration().containsKey("_transferSourceModelVersion") || r.configuration().containsKey("_transferSourceGovernedSnapshot")) ? "4" : !libraries.isEmpty() ? "3" : includesModels ? "2" : "1");
        archive.putMetadata("roots", bundle.roots());
        archive.putMetadata("warnings", bundle.warnings());
        if (files != null && !files.descriptors().isEmpty()) {
            archive.putMetadata("resourceFormatVersion", "5");
            files.bodies().forEach((sha, bytes) -> archive.addComponent("sftp-files/" + sha + ".bin", "application/octet-stream", bytes));
        }
        if (bundle.resources().stream().anyMatch(r -> r.configuration().containsKey(TransferFreeze.META)))
            archive.putMetadata("resourceFormatVersion","6");
        Set<String> attached = new LinkedHashSet<>();
        for (var resource : bundle.resources()) {
            var configuration = new LinkedHashMap<>(resource.configuration());
            stripCredentials(resource.key(), configuration);
            if (configuration.containsKey("_transferSftp")) throw new IllegalArgumentException("配置包含保留的 SFTP 元数据");
            if (files != null && files.descriptors().containsKey(resource.key()))
                configuration.put("_transferSftp", files.descriptors().get(resource.key()));
            var body = models.get(resource.key());
            if (body != null) {
                String binary = binaryPath(resource.key());
                archive.addStreamComponent(binary, body.size(), body.digest(), body.writer());
                configuration.put("_transferModelFile", binary);
            } else if (resource.key().startsWith("MODEL:") && configuration.get("modelContent") instanceof String content) {
                String binary = binaryPath(resource.key());
                archive.addBase64Component(binary, "application/octet-stream", content);
                configuration.remove("modelContent");
                configuration.put("_transferModelFile", binary);
            }
            var lib = libraries.get(resource.key());
            if (lib != null) {
                String entry = "function-jars/" + lib.digest() + ".jar";
                if (attached.add(entry)) archive.addComponent(entry, "application/java-archive", lib.bytes());
                configuration.put("_transferFunctionJar", lib.digest());
            }
            var row = new TransferBundle.Resource(resource.key(), configuration, resource.references(),
                    resource.requiredEnvironmentFields(), resource.versionReferences(), resource.pageSettings());
            archive.addComponent(path(resource.key()), "application/json", CanonicalJson.writeBytes(row));
        }
        long size = archive.getComponents().values().stream().mapToLong(DecisionArtifactPackage.Component::size).sum();
        if (size > TransferTaskStore.MAX_SIZE || archive.getComponents().size() >= 10000)
            throw new IllegalArgumentException("配置包内容超过解包上限，请分批导出");
        return archive;
    }

    /**
     * 解码内存中的迁移包并将模型原件还原到配置。
     *
     * @param bytes 迁移包原始字节
     * @return 带包摘要、业务清单及校验后附件的解码结果
     */
    public Decoded decode(byte[] bytes) {
        return decode(bytes, false);
    }

    /**
     * 上传包的所有条目均验证摘要，大模型在实际导入该资源时才展开。
     *
     * @param bytes 迁移包原始字节
     * @return 带包摘要、业务清单及校验后附件的解码结果
     */
    public Decoded decodeDeferred(byte[] bytes) {
        return decode(bytes, true);
    }

    /**
     * 校验内存归档后按所选策略处理模型正文。
     *
     * @param bytes 迁移包原始字节
     * @param deferred 是否延迟展开模型原件
     * @return 带包摘要、业务清单及校验后附件的解码结果
     */
    private Decoded decode(byte[] bytes, boolean deferred) {
        return decode(zip.decodeRuntime(bytes), deferred);
    }

    /**
     * 从受限文件读取器解码迁移包，保留模型文件组件以供按需读取。
     *
     * @param file 待处理的迁移包文件
     * @return 带包摘要、业务清单及校验后附件的解码结果
     */
    public Decoded decodeDeferred(java.nio.file.Path file) {
        return decode(file, true);
    }

    /**
     * 校验磁盘 ZIP 后选择立即或延迟读取模型正文。
     *
     * @param file 待处理的迁移包文件
     * @param deferred 是否延迟展开模型原件
     * @return 带包摘要、业务清单及校验后附件的解码结果
     */
    Decoded decode(java.nio.file.Path file, boolean deferred) {
        return decode(zip.decodeTransferFile(file), deferred);
    }

    /**
     * 核对格式版本、资源路径、附件身份与摘要，拒绝未绑定模型、函数库或 SFTP 文件。
     *
     * @param decoded 通过归档校验的制品包及其摘要
     * @param deferred 是否延迟展开模型原件
     * @return 带包摘要、业务清单及校验后附件的解码结果
     */
    private Decoded decode(DecisionArtifactPackageCodec.DecodedPackage decoded, boolean deferred) {
        Map<String,DecisionArtifactPackage.Component> modelFiles = new LinkedHashMap<>();
        var archive = decoded.getArtifactPackage();
        if (!PACKAGE_KIND.equals(archive.getMetadata().get("packageKind"))
                || !Set.of("1","2","3","4","5","6").contains(archive.getMetadata().getOrDefault("resourceFormatVersion","")))
            throw new IllegalArgumentException("请选择天枢离线配置迁移包（版本 1 至 6）");
        var sftpFiles = new LinkedHashMap<String, TransferSftpFiles.Attachment>();
        var sftpPaths = new LinkedHashSet<String>();
        List<TransferBundle.Resource> resources = new ArrayList<>();
        Set<String> binaries = new LinkedHashSet<>();
        Map<String,TransferFunctionLibraries.Requirement> libraries = new LinkedHashMap<>();
        Set<String> verifiedJars = new LinkedHashSet<>();
        for (var component : archive.getComponents().values()) {
            if (component.getPath().startsWith("model-files/") || component.getPath().startsWith("function-jars/")
                    || component.getPath().startsWith("sftp-files/")) continue;
            Map<String, Object> value = component.getPath().startsWith("resources/MODEL/")
                    ? CanonicalJson.readLegacyModelComponent(component.getContent()) : CanonicalJson.readMap(component.getContent());
            String key = requiredText(value.get("key"));
            if (key.startsWith("LIST_RECORD_BATCH:"))
                throw new IllegalArgumentException("迁移包只允许包含名单库配置，禁止导入名单记录批次");
            if (!path(key).equals(component.getPath()) || !"application/json".equals(component.getMediaType()))
                throw new IllegalArgumentException("迁移资源清单与文件路径不匹配: " + key);
            List<TransferBundle.Reference> references = new ArrayList<>();
            if (!(value.get("references") instanceof List<?> items)) throw new IllegalArgumentException("迁移引用清单缺失");
            for (Object item : items) {
                Map<String, Object> reference = object(item);
                references.add(new TransferBundle.Reference(requiredText(reference.get("path")),
                        requiredText(reference.get("targetKey")), optionalText(reference.get("childPath")),
                        Boolean.TRUE.equals(reference.get("external")),
                        optionalText(reference.get("targetCode")), optionalText(reference.get("targetName"))));
            }
            var configuration = object(value.get("configuration"));
            stripCredentials(key, configuration);
            if (configuration.containsKey("_transferSftp")) {
                var meta = object(configuration.remove("_transferSftp"));
                if (!Set.of("5","6").contains(archive.getMetadata().get("resourceFormatVersion")) || !key.startsWith("VARIABLE:")
                        || !"SFTP".equals(configuration.get("varSource")) || !(meta.get("included") instanceof Boolean included)
                        || !(meta.get("size") instanceof Number size) || !size.toString().matches("[1-9][0-9]{0,7}"))
                    throw new IllegalArgumentException("SFTP 文件绑定无效");
                var descriptor = new TransferSftpFiles.Descriptor(requiredText(meta.get("sha256")), size.intValue(), included);
                var source = TransferSftpFiles.sourceConfig(configuration);
                if (!Boolean.TRUE.equals(source.get("engineSftp")) || source.get("sftpDatasourceId") != null
                        || source.get("fileAddress") != null || source.get("uploadRemotePath") != null
                        || !descriptor.relative().equals(source.get("remotePath"))
                        || references.stream().anyMatch(ref -> ref.path().startsWith("/sourceConfig")))
                    throw new IllegalArgumentException("SFTP 文件与变量路径不匹配");
                var body = archive.getComponent(descriptor.entry());
                if (included != (body != null) || body != null && (!descriptor.sha256().equals(body.digest())
                        || descriptor.size() != body.size() || !"application/octet-stream".equals(body.getMediaType())))
                    throw new IllegalArgumentException("SFTP 文件与清单不匹配");
                if (included) sftpPaths.add(descriptor.entry());
                sftpFiles.put(key, new TransferSftpFiles.Attachment(descriptor, body));
            }
            Object library = configuration.remove("_transferFunctionJar");
            if (library != null) {
                boolean bean = "BEAN".equals(configuration.get("implType"));
                Object target = configuration.get(bean ? "implBeanName" : "implClass");
                if (!Set.of("3","4","5","6").contains(archive.getMetadata().get("resourceFormatVersion")) || !key.startsWith("FUNCTION:")
                        || (!bean && !"JAVA".equals(configuration.get("implType"))) || !(target instanceof String className) || className.isBlank()
                        || !(library instanceof String digest) || !digest.matches("[a-f0-9]{64}"))
                    throw new IllegalArgumentException("迁移函数 JAR 绑定无效：" + key);
                var requirement = new TransferFunctionLibraries.Requirement(className, digest);
                var jar = archive.getComponent(requirement.path());
                if (jar == null || !"application/java-archive".equals(jar.getMediaType()))
                    throw new IllegalArgumentException("迁移包缺少函数 JAR：" + className);
                if (verifiedJars.add(requirement.path()) && !digest.equals(com.hengshucredit.rule.server.artifact.Sha256Digests.bytes(jar.getContent())))
                    throw new IllegalArgumentException("迁移函数 JAR 摘要不匹配");
                libraries.put(key, requirement);
            }
            Object binary = configuration.remove("_transferModelFile");
            if (binary != null) {
                if (!key.startsWith("MODEL:") || !binaryPath(key).equals(binary) || configuration.containsKey("modelContent"))
                    throw new IllegalArgumentException("迁移模型原件与资源不匹配");
                var file = archive.getComponent(binary.toString());
                if (file == null || !"application/octet-stream".equals(file.getMediaType())) throw new IllegalArgumentException("迁移模型原件缺失");
                if (file.size() <= 0 || file.size() > (1L << 30)
                        || configuration.get("modelDigest") instanceof String declared && !file.digest().equals(declared)
                        || configuration.get("modelFileSize") instanceof Number size && size.longValue() != file.size())
                    throw new IllegalArgumentException("迁移模型原件大小或摘要不匹配：" + key);
                binaries.add(binary.toString());
                if (deferred) modelFiles.put(key, file);
                else configuration.put("modelContent", java.util.Base64.getEncoder().encodeToString(file.getContent()));
            }
            List<Map<String,Object>> settings = value.get("pageSettings") instanceof List<?> list
                    ? list.stream().map(this::object).toList() : List.of();
            if (!settings.isEmpty() && !Set.of("4","5","6").contains(archive.getMetadata().get("resourceFormatVersion")))
                throw new IllegalArgumentException("此迁移包版本不支持附属配置");
            resources.add(new TransferBundle.Resource(key, configuration, references,
                    strings(value.get("requiredEnvironmentFields")), value.get("versionReferences") instanceof List<?> versions
                        ? versions.stream().map(this::object).toList() : List.of(), settings));
        }
        if (archive.getComponents().keySet().stream().anyMatch(p -> p.startsWith("model-files/") && !binaries.contains(p)))
            throw new IllegalArgumentException("迁移包包含未绑定的模型原件");
        if (archive.getComponents().keySet().stream().anyMatch(p -> p.startsWith("function-jars/") && !verifiedJars.contains(p)))
            throw new IllegalArgumentException("迁移包包含未绑定的函数 JAR");
        if (archive.getComponents().keySet().stream().anyMatch(p -> p.startsWith("sftp-files/") && !sftpPaths.contains(p)))
            throw new IllegalArgumentException("迁移包包含未绑定的 SFTP 文件");
        TransferBundle bundle = new TransferBundle(strings(archive.getMetadata().get("roots")), resources,
                strings(archive.getMetadata().get("warnings")));
        bundle.resources().forEach(TransferVersionReferences::descriptors);
        validate(bundle);
        if ("6".equals(archive.getMetadata().get("resourceFormatVersion"))) TransferFreeze.validate(bundle);
        return new Decoded(bundle, decoded.getPackageDigest(), Map.copyOf(libraries), Map.copyOf(modelFiles), Map.copyOf(sftpFiles));
    }

    /**
     * 冻结快照通常已经脱敏。历史或手工组装的包也不能用源端凭据替换目标凭据。
     *
     * @param key 包含资源类型与源主键的迁移键
     * @param configuration 待迁移的业务配置
     */
    private static void stripCredentials(String key, Map<String, Object> configuration) {
        var type = TransferKey.parse(key).type();
        Set<String> fields = switch (type) {
            case SFTP -> com.hengshucredit.rule.server.governance.CredentialChanges.SFTP_FIELDS;
            case DATABASE -> com.hengshucredit.rule.server.governance.CredentialChanges.DATABASE_FIELDS;
            case EXTERNAL_DATASOURCE -> Set.of("authConfig");
            case EXTERNAL_API -> Set.of("authApiConfig", "headerConfig", "asyncCallbackConfig", "signatureSecret");
            case PROJECT -> Set.of("accessToken", "secret", "privateKey");
            default -> Set.of();
        };
        configuration.keySet().removeIf(name -> fields.stream().anyMatch(name::equalsIgnoreCase)
                || "clearCredentials".equalsIgnoreCase(name) || "secretPayloadCiphertext".equalsIgnoreCase(name));
        if (type == TransferResourceType.EXTERNAL_API && configuration.get("executionConfig") != null) {
            Object execution = configuration.get("executionConfig");
            Object plan = execution instanceof String text && !text.isBlank() ? CanonicalJson.readMap(text) : execution;
            if (plan instanceof Map<?, ?> map && map.get("steps") instanceof List<?> steps) {
                boolean changed = false;
                for (var step : steps)
                    if (step instanceof Map<?, ?> item && item.get("callback") instanceof Map<?, ?> callback)
                        changed |= callback.keySet().removeIf(name -> "signatureSecret".equalsIgnoreCase(String.valueOf(name)));
                if (changed && execution instanceof String) configuration.put("executionConfig", CanonicalJson.write(plan));
            }
        }
    }

    /**
     * 检查起点与资源的唯一性、内部上游完整性及引用路径可读性。
     *
     * @param bundle 迁移资源清单、起点与警告
     */
    private void validate(TransferBundle bundle) {
        if (bundle == null || bundle.roots().isEmpty() || bundle.resources().isEmpty())
            throw new IllegalArgumentException("请选择至少一个导出资源");
        Set<String> keys = new LinkedHashSet<>();
        for (var resource : bundle.resources()) {
            if (!keys.add(resource.key())) throw new IllegalArgumentException("迁移资源重复: " + resource.key());
        }
        if (new LinkedHashSet<>(bundle.roots()).size() != bundle.roots().size() || !keys.containsAll(bundle.roots()))
            throw new IllegalArgumentException("迁移起点重复或未包含在离线包中");
        Map<String, TransferBundle.Resource> indexed = new LinkedHashMap<>();
        bundle.resources().forEach(resource -> indexed.put(resource.key(), resource));
        for (var resource : bundle.resources()) {
            Set<String> paths = new LinkedHashSet<>();
            for (var reference : resource.references()) {
                if (!paths.add(reference.path())) throw new IllegalArgumentException("迁移引用路径重复: " + resource.key() + reference.path());
                if (!reference.external() && !keys.contains(reference.targetKey())) {
                    throw new IllegalArgumentException("离线包缺少上游依赖: " + reference.targetKey());
                }
                TransferJsonPath.read(resource.configuration(), reference.path());
                if (reference.childPath() != null && !reference.external())
                    TransferJsonPath.read(indexed.get(reference.targetKey()).configuration(), reference.childPath());
            }
        }
    }

    /**
     * 根据资源类型和原始主键生成无业务名称的固定归档路径。
     *
     * @param key 包含资源类型与源主键的迁移键
     * @return 资源 JSON 的包内路径
     */
    private String path(String key) {
        TransferKey parsed = TransferKey.parse(key);
        return "resources/" + parsed.type().name() + "/" + parsed.id() + ".json";
    }

    /**
     * 按源模型主键定位独立的文件组件。
     *
     * @param key 包含资源类型与源主键的迁移键
     * @return 模型二进制原件的包内路径
     */
    private String binaryPath(String key) { return "model-files/" + TransferKey.parse(key).id() + ".bin"; }

    /**
     * 校验清单节点确为 JSON 对象后读取。
     *
     * @param value 待检查的字段值
     * @return 资源或引用的字段映射
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> object(Object value) {
        if (!(value instanceof Map<?, ?>)) throw new IllegalArgumentException("迁移资源内容必须是 JSON 对象");
        return (Map<String, Object>) value;
    }

    /**
     * 验证清单为数组并逐项读取非空文本。
     *
     * @param value 待检查的字段值
     * @return 保持输入次序的文本列表
     */
    private List<String> strings(Object value) {
        if (!(value instanceof List<?> list)) throw new IllegalArgumentException("迁移清单必须是数组");
        return list.stream().map(this::requiredText).toList();
    }
    /**
     * 校验迁移清单中的必填文本属性。
     *
     * @param value 待检查的字段值
     * @return 非空白的原始字符串
     */
    private String requiredText(Object value) {
        if (!(value instanceof String text) || text.isBlank()) throw new IllegalArgumentException("迁移清单缺少字符串字段");
        return text;
    }
    /**
     * 读取允许缺失的清单文本，存在时仍校验非空白。
     *
     * @param value 待检查的字段值
     * @return 原始文本或 null
     */
    private String optionalText(Object value) { return value == null ? null : requiredText(value); }
    /**
     * 完成归档完整性核验后的逻辑清单，按资源键保存可在写入阶段按需读取的附件。
     *
     * @param bundle 已解析的配置和依赖
     * @param packageDigest 完整迁移包的摘要
     * @param libraries 目标环境须已部署的函数库要求
     * @param modelFiles 延迟展开的模型原始文件
     * @param sftpFiles 随变量携带的 SFTP 文件描述和可选正文
     */
    public record Decoded(TransferBundle bundle, String packageDigest, Map<String,TransferFunctionLibraries.Requirement> libraries,
                          Map<String,DecisionArtifactPackage.Component> modelFiles, Map<String,TransferSftpFiles.Attachment> sftpFiles,
                          Map<String,PythonUploadStore.Verified> scanned) {
        public Decoded(TransferBundle bundle, String packageDigest, Map<String,TransferFunctionLibraries.Requirement> libraries,
                       Map<String,DecisionArtifactPackage.Component> modelFiles, Map<String,TransferSftpFiles.Attachment> sftpFiles) {
            this(bundle, packageDigest, libraries, modelFiles, sftpFiles, Map.of());
        }
        Decoded withScans(Map<String,PythonUploadStore.Verified> files) {
            return new Decoded(bundle, packageDigest, libraries, modelFiles, sftpFiles, Map.copyOf(files));
        }
        /**
         * 兼容尚无 SFTP 附件的归档，保留原始摘要和模型组件。
         *
         * @param bundle 迁移资源清单、起点与警告
         * @param packageDigest 迁移包整体摘要
         * @param libraries 按资源键索引的函数库要求
         * @param modelFiles 按资源键索引的模型原件
         */
        public Decoded(TransferBundle bundle, String packageDigest, Map<String,TransferFunctionLibraries.Requirement> libraries,
                       Map<String,DecisionArtifactPackage.Component> modelFiles) {
            this(bundle, packageDigest, libraries, modelFiles, Map.of());
        }
        /**
         * 替换待处理的逻辑资源集合，继续沿用同一个原包摘要及附件。
         *
         * @param subset 本轮预检或导入所需的资源子集
         * @return 带包摘要、业务清单及校验后附件的解码结果
         */
        Decoded withBundle(TransferBundle subset) {
            return new Decoded(subset, packageDigest, libraries, modelFiles, sftpFiles, scanned);
        }
    }
}
