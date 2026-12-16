package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.artifact.CanonicalJson;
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
    public static final String PACKAGE_KIND = "TIANSHU_RESOURCE_TRANSFER";
    private final DecisionArtifactPackageCodec zip = DecisionArtifactPackageCodec.forTransfer();

    public byte[] encode(TransferBundle bundle) {
        return encode(bundle, Map.of());
    }

    byte[] encode(TransferBundle bundle, Map<String,TransferFunctionLibraries.Library> libraries) {
        return zip.encode(archive(bundle, libraries, null));
    }

    void encodeTo(TransferBundle bundle, Map<String,TransferFunctionLibraries.Library> libraries, java.io.OutputStream sink)
            throws java.io.IOException {
        zip.encodeTo(archive(bundle, libraries, null), sink);
    }

    void encodeTo(TransferSftpFiles.Packed files, Map<String,TransferFunctionLibraries.Library> libraries,
                  java.io.OutputStream sink) throws java.io.IOException {
        zip.encodeTo(archive(files.bundle(), libraries, files), sink);
    }

    private DecisionArtifactPackage archive(TransferBundle bundle, Map<String,TransferFunctionLibraries.Library> libraries,
                                            TransferSftpFiles.Packed files) {
        bundle.resources().forEach(TransferVersionReferences::descriptors);
        validate(bundle);
        DecisionArtifactPackage archive = new DecisionArtifactPackage();
        archive.putMetadata("packageKind", PACKAGE_KIND);
        boolean includesModels = bundle.resources().stream()
                .anyMatch(r -> r.key().startsWith("MODEL:") && r.configuration().get("modelContent") instanceof String);
        archive.putMetadata("resourceFormatVersion", bundle.resources().stream().anyMatch(r -> !r.pageSettings().isEmpty() || r.configuration().containsKey("_transferSourceModelVersion") || r.configuration().containsKey("_transferSourceGovernedSnapshot")) ? "4" : !libraries.isEmpty() ? "3" : includesModels ? "2" : "1");
        archive.putMetadata("roots", bundle.roots());
        archive.putMetadata("warnings", bundle.warnings());
        if (files != null && !files.descriptors().isEmpty()) {
            archive.putMetadata("resourceFormatVersion", "5");
            files.bodies().forEach((sha, bytes) -> archive.addComponent("sftp-files/" + sha + ".bin", "application/octet-stream", bytes));
        }
        Set<String> attached = new LinkedHashSet<>();
        for (var resource : bundle.resources()) {
            var configuration = new LinkedHashMap<>(resource.configuration());
            stripCredentials(resource.key(), configuration);
            if (configuration.containsKey("_transferSftp")) throw new IllegalArgumentException("配置包含保留的 SFTP 元数据");
            if (files != null && files.descriptors().containsKey(resource.key()))
                configuration.put("_transferSftp", files.descriptors().get(resource.key()));
            if (resource.key().startsWith("MODEL:") && configuration.get("modelContent") instanceof String content) {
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

    public Decoded decode(byte[] bytes) {
        return decode(bytes, false);
    }

    /** 上传包的所有条目均验证摘要，大模型在实际导入该资源时才展开。 */
    public Decoded decodeDeferred(byte[] bytes) {
        return decode(bytes, true);
    }

    private Decoded decode(byte[] bytes, boolean deferred) {
        return decode(zip.decodeRuntime(bytes), deferred);
    }

    public Decoded decodeDeferred(java.nio.file.Path file) {
        return decode(file, true);
    }

    Decoded decode(java.nio.file.Path file, boolean deferred) {
        return decode(zip.decodeTransferFile(file), deferred);
    }

    private Decoded decode(DecisionArtifactPackageCodec.DecodedPackage decoded, boolean deferred) {
        Map<String,DecisionArtifactPackage.Component> modelFiles = new LinkedHashMap<>();
        var archive = decoded.getArtifactPackage();
        if (!PACKAGE_KIND.equals(archive.getMetadata().get("packageKind"))
                || !Set.of("1","2","3","4","5").contains(archive.getMetadata().getOrDefault("resourceFormatVersion","")))
            throw new IllegalArgumentException("请选择天枢离线配置迁移包（版本 1 至 5）");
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
                if (!"5".equals(archive.getMetadata().get("resourceFormatVersion")) || !key.startsWith("VARIABLE:")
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
                if (!Set.of("3","4","5").contains(archive.getMetadata().get("resourceFormatVersion")) || !key.startsWith("FUNCTION:")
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
                binaries.add(binary.toString());
                if (deferred) modelFiles.put(key, file);
                else configuration.put("modelContent", java.util.Base64.getEncoder().encodeToString(file.getContent()));
            }
            List<Map<String,Object>> settings = value.get("pageSettings") instanceof List<?> list
                    ? list.stream().map(this::object).toList() : List.of();
            if (!settings.isEmpty() && !Set.of("4","5").contains(archive.getMetadata().get("resourceFormatVersion")))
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
        return new Decoded(bundle, decoded.getPackageDigest(), Map.copyOf(libraries), Map.copyOf(modelFiles), Map.copyOf(sftpFiles));
    }

    /** 冻结快照通常已经脱敏。历史或手工组装的包也不能用源端凭据替换目标凭据。 */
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

    private String path(String key) {
        TransferKey parsed = TransferKey.parse(key);
        return "resources/" + parsed.type().name() + "/" + parsed.id() + ".json";
    }

    private String binaryPath(String key) { return "model-files/" + TransferKey.parse(key).id() + ".bin"; }

    @SuppressWarnings("unchecked")
    private Map<String, Object> object(Object value) {
        if (!(value instanceof Map<?, ?>)) throw new IllegalArgumentException("迁移资源内容必须是 JSON 对象");
        return (Map<String, Object>) value;
    }

    private List<String> strings(Object value) {
        if (!(value instanceof List<?> list)) throw new IllegalArgumentException("迁移清单必须是数组");
        return list.stream().map(this::requiredText).toList();
    }
    private String requiredText(Object value) {
        if (!(value instanceof String text) || text.isBlank()) throw new IllegalArgumentException("迁移清单缺少字符串字段");
        return text;
    }
    private String optionalText(Object value) { return value == null ? null : requiredText(value); }
    public record Decoded(TransferBundle bundle, String packageDigest, Map<String,TransferFunctionLibraries.Requirement> libraries,
                          Map<String,DecisionArtifactPackage.Component> modelFiles, Map<String,TransferSftpFiles.Attachment> sftpFiles) {
        public Decoded(TransferBundle bundle, String packageDigest, Map<String,TransferFunctionLibraries.Requirement> libraries,
                       Map<String,DecisionArtifactPackage.Component> modelFiles) {
            this(bundle, packageDigest, libraries, modelFiles, Map.of());
        }
        Decoded withBundle(TransferBundle subset) {
            return new Decoded(subset, packageDigest, libraries, modelFiles, sftpFiles);
        }
    }
}
