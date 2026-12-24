package com.hengshucredit.rule.server.artifact;

import com.hengshucredit.rule.server.service.ModelFileStore;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.ArtifactDeployment;
import com.hengshucredit.rule.model.entity.ArtifactResourceBinding;
import com.hengshucredit.rule.model.entity.DecisionArtifact;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import com.hengshucredit.rule.model.entity.RuleDataObject;
import com.hengshucredit.rule.model.entity.RuleDataObjectField;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelInputField;
import com.hengshucredit.rule.model.entity.RuleModelOutputField;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.server.mapper.ArtifactDeploymentMapper;
import com.hengshucredit.rule.server.mapper.ArtifactResourceBindingMapper;
import com.hengshucredit.rule.server.mapper.DecisionArtifactMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectMapper;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 从不可变制品构建一次执行所需的冻结依赖视图。这里不回读变量、模型或函数主表。 */
@Service
public class ArtifactRuntimeSnapshotService {
    @Resource private ModelFileStore modelFiles;
    @Resource
    private DecisionArtifactMapper artifactMapper;
    @Resource
    private ArtifactDeploymentMapper deploymentMapper;
    @Resource
    private ArtifactResourceBindingMapper bindingMapper;
    @Resource
    private RuleDataObjectMapper dataObjectMapper;

    private final DecisionArtifactPackageCodec codec = new DecisionArtifactPackageCodec();
    private static final int MAX_DECODED_PACKAGES = 64;
    private static final long MAX_DECODED_BYTES = 64L * 1024 * 1024;
    private final Map<String, CachedPackage> decodedPackages = new LinkedHashMap<>(16, 0.75f, true);
    private long decodedBytes;
    private static final int MAX_MODEL_CONTENTS = 64;
    private static final long MAX_MODEL_CONTENT_BYTES = 32L * 1024 * 1024;
    private final Map<ModelContentKey, String> modelContents = new LinkedHashMap<>(16, 0.75f, true);
    private long modelContentBytes;

    // Immutable file references name the content digest. Cache only verified descriptors and
    // model references; mutable runtime objects and deployment bindings are rebuilt per request.
    private final CatalogReads catalogs = new CatalogReads();
    private final Object coldRead = new Object();

    /**
     * 在已验证模型缓存中区分不同项目、文件及实际大小，避免仅凭名称复用权重。
     *
     * @param projectId 所属项目主键，空值表示全局
     * @param filename 冻结的模型文件名
     * @param digest 模型内容摘要
     * @param length 文件字节数
     */
    private record ModelReferenceKey(Long projectId, String filename, String digest, int length) {}

    private final com.github.benmanes.caffeine.cache.Cache<ModelReferenceKey, String>
            verifiedModels =
                    com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                            .maximumSize(2048)
                            .build();

    /**
     * 判断数据库的包内容列是否存放共享归档引用，决定后续读取和缓存方式。
     *
     * @param artifact 已取得的制品记录，可携带共享存储引用
     * @return 是否需要通过模型文件存储解析引用
     */
    private boolean referenced(DecisionArtifact artifact) {
        byte[] stored = artifact.getPackageContent();
        return modelFiles != null
                && stored != null
                && stored.length <= 512
                && ModelFileStore.isReference(new String(stored, StandardCharsets.UTF_8));
    }

    /**
     * 为规则执行装配制品资源，使用目标部署的绑定关系恢复当前项目需要的数据源。
     *
     * @param artifactId 决策制品主键
     * @param definitionId 规则定义主键
     * @param executionProjectId 本次规则实际执行的项目主键
     * @return 本次执行独立使用的冻结依赖快照
     */
    public RuntimeSnapshot load(Long artifactId, Long definitionId, Long executionProjectId) {
        return materialize(loadArtifact(artifactId), artifactId, definitionId, executionProjectId, false);
    }

    /**
     * 测试目标已经读取和核对了制品实体，继续使用同一份字节解析执行快照。
     *
     * @param artifact 已取得的制品记录，可携带共享存储引用
     * @param definitionId 规则定义主键
     * @param executionProjectId 本次规则实际执行的项目主键
     * @return 基于已选定制品构造的执行快照
     */
    public RuntimeSnapshot loadFromArtifact(DecisionArtifact artifact, Long definitionId, Long executionProjectId) {
        if (artifact == null || artifact.getId() == null) throw new IllegalStateException("已发布规则缺少不可变决策制品");
        return materialize(artifact, artifact.getId(), definitionId, executionProjectId, false);
    }

    /**
     * 脚本准备和引用目录只需要模型描述时调用，仍校验原始制品。
     *
     * @param artifactId 决策制品主键
     * @param definitionId 规则定义主键
     * @param executionProjectId 本次规则实际执行的项目主键
     * @return 省略模型权重的已验证元数据视图
     */
    public RuntimeSnapshot loadVerifiedMetadata(Long artifactId, Long definitionId, Long executionProjectId) {
        return materialize(loadArtifact(artifactId), artifactId, definitionId, executionProjectId, true);
    }

    /**
     * 直接从已读制品构建引用目录，避免重新查询制品主表。
     *
     * @param artifact 已取得的制品记录，可携带共享存储引用
     * @param definitionId 规则定义主键
     * @param executionProjectId 本次规则实际执行的项目主键
     * @return 包含冻结字段和模型描述的轻量快照
     */
    public RuntimeSnapshot loadVerifiedMetadata(DecisionArtifact artifact, Long definitionId, Long executionProjectId) {
        return materialize(artifact, artifact.getId(), definitionId, executionProjectId, true);
    }

    /**
     * 核对归档与清单摘要，查找目标规则最近的成功部署并装配绑定。缺失或损坏时停止执行。
     *
     * @param artifact 已取得的制品记录，可携带共享存储引用
     * @param artifactId 决策制品主键
     * @param definitionId 规则定义主键
     * @param executionProjectId 本次规则实际执行的项目主键
     * @param catalog 是否只加载模型描述而省略权重
     * @return 按当前项目与部署隔离的执行或目录快照
     */
    private RuntimeSnapshot materialize(DecisionArtifact artifact, Long artifactId, Long definitionId, Long executionProjectId, boolean catalog) {
        if (artifact == null || artifact.getPackageContent() == null) {
            throw new IllegalStateException("已发布规则缺少不可变决策制品");
        }
        DecisionArtifactPackageCodec.DecodedPackage decoded =
                decodeVerified(artifact, null, catalog || referenced(artifact));
        if (!same(artifact.getArtifactDigest(), decoded.getArtifactDigest())
                || !same(artifact.getPackageDigest(), decoded.getPackageDigest())) {
            throw new IllegalStateException("已发布决策制品摘要校验失败");
        }

        ArtifactDeployment deployment = loadDeployment(artifactId, definitionId);
        Map<String, Long> bindings = new LinkedHashMap<>();
        if (deployment != null) {
            for (ArtifactResourceBinding binding : safe(loadBindings(deployment.getId()))) {
                if (binding.getComponentId() != null && binding.getTargetResourceId() != null) {
                    bindings.put(binding.getComponentId(), binding.getTargetResourceId());
                }
            }
        }

        return buildSnapshot(
                decoded,
                bindings,
                deployment != null,
                artifactId,
                artifact.getArtifactDigest(),
                executionProjectId,
                catalog,
                referenced(artifact) ? artifact : null);
    }

    /**
     * 模型测试复用规则制品的有界解码缓存，核验模型外数绑定完整性，不叠加跨环境部署映射。
     *
     * @param content 模型版本的完整冻结包字节
     * @param artifactDigest 按规范清单计算的逻辑制品摘要
     * @param packageDigest 完整ZIP原件的SHA-256摘要
     * @param projectId 所属项目主键，空值表示全局
     * @return 由模型版本自身内容生成的可执行快照
     */
    public RuntimeSnapshot loadModelVersion(byte[] content, String artifactDigest, String packageDigest, Long projectId) {
        return loadModelVersion(content, artifactDigest, packageDigest, projectId, true);
    }

    /**
     * 按调用用途读取模型冻结包，需要执行时额外验证每个显式外数引用都有冻结绑定。
     *
     * @param content 模型版本的完整冻结包字节
     * @param artifactDigest 按规范清单计算的逻辑制品摘要
     * @param packageDigest 完整ZIP原件的SHA-256摘要
     * @param projectId 所属项目主键，空值表示全局
     * @param requireExecutable 是否验证模型外数绑定闭包
     * @return 模型专属的依赖快照
     */
    public RuntimeSnapshot loadModelVersion(byte[] content, String artifactDigest, String packageDigest, Long projectId,
                                            boolean requireExecutable) {
        DecisionArtifact artifact = new DecisionArtifact();
        artifact.setPackageContent(content);
        artifact.setArtifactDigest(artifactDigest);
        artifact.setPackageDigest(packageDigest);
        var decoded = decodeVerified(artifact);
        if (requireExecutable) ModelApiBindingComponent.verifyModelClosure(decoded.getArtifactPackage());
        return buildSnapshot(
                decoded,
                Collections.emptyMap(),
                false,
                null,
                artifactDigest,
                projectId,
                false,
                null);
    }

    /**
     * 从已验证组件恢复本次执行的对象和字段，按显式映射更新来源配置。导入制品不得使用来源环境的本机外数绑定。
     *
     * @param decoded 通过完整性校验的解码结果
     * @param bindings 从组件标识到目标资源主键的显式映射
     * @param imported 是否存在跨环境部署
     * @param artifactId 决策制品主键
     * @param artifactDigest 按规范清单计算的逻辑制品摘要
     * @param executionProjectId 本次规则实际执行的项目主键
     * @param catalog 是否只加载模型描述而省略权重
     * @param reference 持有共享归档引用的制品，本地字节模式下为空
     * @return 完成引用映射和模型外数归属校验的快照
     */
    private RuntimeSnapshot buildSnapshot(
            DecisionArtifactPackageCodec.DecodedPackage decoded,
            Map<String, Long> bindings,
            boolean imported,
            Long artifactId,
            String artifactDigest,
            Long executionProjectId,
            boolean catalog,
            DecisionArtifact reference) {
        RuntimeSnapshot snapshot = new RuntimeSnapshot();
        snapshot.imported = imported;
        snapshot.artifactId = artifactId;
        snapshot.artifactDigest = artifactDigest;
        snapshot.modelType = text(decoded.getArtifactPackage().getMetadata().get("modelType"));
        snapshot.bindings.putAll(bindings);
        Map<Long, RuleDataObject> boundDataObjects = new LinkedHashMap<>();
        for (DecisionArtifactPackage.Component component
                : decoded.getArtifactPackage().getComponents().values()) {
            String resourceType = text(component.getMetadata().get("resourceType"));
            if ("rule/model.json".equals(component.getPath())) {
                snapshot.modelJson = new String(component.getContent(), StandardCharsets.UTF_8);
            } else if ("rule/open-api.json".equals(component.getPath())) {
                snapshot.openApiConfigJson = new String(component.getContent(), StandardCharsets.UTF_8);
            } else if ("runtime/compiled.ql".equals(component.getPath())) {
                snapshot.compiledScript = new String(component.getContent(), StandardCharsets.UTF_8);
            } else if ("VARIABLE".equals(resourceType) || "CONSTANT".equals(resourceType)) {
                RuleVariable variable = JSON.parseObject(component.getContent(), RuleVariable.class);
                variable.setProjectId(executionProjectId);
                variable.setScope("PROJECT");
                variable.setStatus(1);
                applyVariableBinding(variable, bindings);
                snapshot.variables.add(variable);
            } else if (ModelApiBindingComponent.TYPE.equals(resourceType)) {
                if (imported) throw new IllegalArgumentException("导入制品包含本机模型外数版本绑定，请在目标环境重新绑定模型并发布");
                JSONObject descriptor = ModelApiBindingComponent.read(component);
                snapshot.frozenModelApis.put(descriptor.getLong("apiId"), descriptor);
            } else if ("RESOURCE_VERSION".equals(resourceType)) {
                JSONObject version = JSON.parseObject(component.getContent());
                snapshot.resourceVersions.put(version.getString("key"), version);
            } else if ("FUNCTION".equals(resourceType)) {
                RuleFunction function = JSON.parseObject(component.getContent(), RuleFunction.class);
                function.setProjectId(executionProjectId);
                function.setScope("PROJECT");
                function.setStatus(1);
                snapshot.functions.add(function);
            } else if ("MODEL".equals(resourceType)) {
                RuleModel frozen =
                        model(
                                component,
                                executionProjectId,
                                decoded.getPackageDigest(),
                                catalog,
                                reference);
                snapshot.models.add(frozen);
                // 兼容原制品的接口 ID 清单，运行版本由模型输入策略决定。
                if (component.getMetadata().getOrDefault("externalApiIds", component.getMetadata().get("frozenExternalApiIds")) instanceof List<?> apiIds) {
                    snapshot.modelApiIds.put(frozen.getId(), apiIds.stream().map(id -> Long.valueOf(String.valueOf(id))).toList());
                }
            } else if ("DATA_OBJECT_ROOT".equals(resourceType)) {
                RuleDataObject object = JSON.parseObject(component.getContent(), RuleDataObject.class);
                Long targetId = bindings.get("BINDING:DATA_OBJECT:" + object.getId());
                if (targetId != null && dataObjectMapper != null) {
                    RuleDataObject target = boundDataObjects.computeIfAbsent(targetId, dataObjectMapper::selectById);
                    if (target != null) { object.setSourceType(target.getSourceType()); object.setSourceContent(target.getSourceContent()); }
                }
                snapshot.dataObjects.add(object);
                snapshot.referencePaths.put("DATA_OBJECT_ROOT:" + object.getId(),
                        object.getScriptName() == null || object.getScriptName().isBlank() ? object.getObjectCode() : object.getScriptName());
            } else if ("DATA_OBJECT".equals(resourceType)) {
                RuleDataObjectField dataObjectField = JSON.parseObject(
                        component.getContent(), RuleDataObjectField.class);
                applyDataObjectBinding(dataObjectField, bindings, boundDataObjects);
                snapshot.dataObjectFields.add(dataObjectField);
                JSONObject field = JSON.parseObject(component.getContent());
                if (field.getString("referencePath") != null) {
                    snapshot.referencePaths.put("DATA_OBJECT:" + field.getLong("id"), field.getString("referencePath"));
                }
            } else if ("RULE".equals(resourceType)) {
                snapshot.nestedRules.add(JSON.parseObject(component.getContent(), NestedRuleSnapshot.class));
            } else if ("BINDING".equals(resourceType)) {
                JSONObject binding = JSON.parseObject(component.getContent());
                Map<String, Object> display = new LinkedHashMap<>();
                for (String key : List.of("sourceResourceId", "sourceResourceCode", "sourceResourceName", "targetResourceType"))
                    if (binding.containsKey(key)) display.put(key, binding.get(key));
                snapshot.displayBindings.add(display);
            } else if ("rule/input-fields.json".equals(component.getPath())) {
                snapshot.inputFields.addAll(JSON.parseArray(
                        new String(component.getContent(), StandardCharsets.UTF_8),
                        RuleDefinitionInputField.class));
            } else if ("rule/output-fields.json".equals(component.getPath())) {
                snapshot.outputFields.addAll(JSON.parseArray(
                        new String(component.getContent(), StandardCharsets.UTF_8),
                        RuleDefinitionOutputField.class));
            }
        }
        if (!snapshot.getFrozenModelApisFor(snapshot.modelApiIds.keySet()).keySet().equals(snapshot.frozenModelApis.keySet())) {
            throw new IllegalArgumentException("模型外数版本缺少所属模型，请重新发布完整模型版本");
        }
        return snapshot;
    }

    /**
     * 将对象字段的数据来源替换成已绑定的目标对象配置，同一次执行内按目标主键复用查询结果。
     *
     * @param field 需要原地恢复来源的冻结字段
     * @param bindings 从组件标识到目标资源主键的显式映射
     * @param boundDataObjects 仅本次快照使用的目标对象缓存
     */
    private void applyDataObjectBinding(RuleDataObjectField field, Map<String, Long> bindings,
                                        Map<Long, RuleDataObject> boundDataObjects) {
        if (field == null || field.getObjectId() == null || bindings == null || bindings.isEmpty()
                || dataObjectMapper == null) return;
        Long targetId = bindings.get("BINDING:DATA_OBJECT:" + field.getObjectId());
        if (targetId == null) return;
        if (!boundDataObjects.containsKey(targetId)) {
            boundDataObjects.put(targetId, dataObjectMapper.selectById(targetId));
        }
        RuleDataObject target = boundDataObjects.get(targetId);
        if (target == null) return;
        field.setObjectSourceType(target.getSourceType());
        field.setObjectSourceContent(target.getSourceContent());
    }

    /**
     * 为需要完整执行组件的调用方校验和解码归档，复用按原件摘要索引的缓存。
     *
     * @param artifact 已取得的制品记录，可携带共享存储引用
     * @return 可用于构建执行快照的制品内容
     */
    DecisionArtifactPackageCodec.DecodedPackage decodeVerified(DecisionArtifact artifact) {
        return decodeVerified(artifact, null, false);
    }

    /**
     * 字段投影按指定路径减少保留内容，仍验证整个归档，可复用已经缓存的完整制品。
     *
     * @param artifact 已取得的制品记录，可携带共享存储引用
     * @param retainedPaths 需要读取的组件路径集合，空引用表示不限制路径
     * @return 至少包含所需路径的解码结果
     */
    DecisionArtifactPackageCodec.DecodedPackage decodeVerified(DecisionArtifact artifact, java.util.Set<String> retainedPaths) {
        return decodeVerified(artifact, retainedPaths, false);
    }

    /**
     * 按存储方式选择共享目录缓存或实际字节校验，再按体积和用途解码。目录及字段投影不会写入完整执行缓存。
     *
     * @param artifact 已取得的制品记录，可携带共享存储引用
     * @param retainedPaths 需要读取的组件路径集合，空引用表示不限制路径
     * @param catalog 是否只加载模型描述而省略权重
     * @return 经检查且未附加本次部署绑定的组件视图
     */
    private DecisionArtifactPackageCodec.DecodedPackage decodeVerified(DecisionArtifact artifact, java.util.Set<String> retainedPaths, boolean catalog) {
        byte[] stored = artifact.getPackageContent();
        if ((catalog || retainedPaths != null) && referenced(artifact)) {
            var key =
                    new CatalogKey(
                            new String(stored, StandardCharsets.UTF_8),
                            artifact.getPackageDigest(),
                            artifact.getArtifactDigest());
            if (ModelFileStore.isLocalOnly()) {
                var known = catalogs.cache.getIfPresent(key);
                if (known != null) return known;
                var verified = codec.decodeCatalog(modelFiles.resolveArtifact(stored, key.packageDigest()));
                if (!same(verified.getPackageDigest(), key.packageDigest())
                        || !same(verified.getArtifactDigest(), key.artifactDigest()))
                    throw new IllegalStateException("已发布决策制品摘要校验失败");
                return verified;
            }
            return catalogs.cache.get(
                    key,
                    ref -> {
                        synchronized (coldRead) {
                            var verified =
                                    codec.decodeCatalog(
                                            modelFiles.resolveArtifact(
                                                    stored, ref.packageDigest()));
                            if (!same(verified.getPackageDigest(), ref.packageDigest())
                                    || !same(verified.getArtifactDigest(), ref.artifactDigest()))
                                throw new IllegalStateException("已发布决策制品摘要校验失败");
                            return verified;
                        }
                    });
        }
        byte[] content = modelFiles == null ? stored : modelFiles.resolveArtifact(stored, artifact.getPackageDigest());
        String digest = Sha256Digests.bytes(content);
        // 每次验证实际字节，不能仅凭数据库里的摘要命中缓存而漏过内容被修改的情况。
        if (!same(digest, artifact.getPackageDigest())) {
            throw new IllegalStateException("已发布决策制品摘要校验失败");
        }
        synchronized (decodedPackages) {
            CachedPackage cached = decodedPackages.get(digest);
            if (cached != null) return cached.decoded();
        }
        // 解压在锁外进行；缓存只保留未绑定的组件，每次执行仍创建独立变量和模型。
        DecisionArtifactPackageCodec.DecodedPackage decoded;
        if (catalog) decoded = codec.decodeCatalog(content);
        else if (retainedPaths != null) decoded = codec.decode(content, retainedPaths);
        else if (content.length > MAX_DECODED_BYTES) decoded = codec.decodeRuntime(content);
        else decoded = codec.decode(content);
        if (!same(decoded.getArtifactDigest(), artifact.getArtifactDigest())) {
            throw new IllegalStateException("已发布决策制品摘要校验失败");
        }
        if (catalog || retainedPaths != null || ModelFileStore.isLocalOnly()) return decoded; // A projection must never populate the full execution cache.
        long weight = CanonicalJson.writeBytes(decoded.getArtifactPackage().getMetadata()).length;
        for (DecisionArtifactPackage.Component component : decoded.getArtifactPackage().getComponents().values()) {
            weight += component.size() + CanonicalJson.writeBytes(component.getMetadata()).length;
        }
        if (weight <= MAX_DECODED_BYTES) {
            synchronized (decodedPackages) {
                CachedPackage existing = decodedPackages.get(digest);
                if (existing != null) return existing.decoded();
                while (!decodedPackages.isEmpty() && (decodedPackages.size() >= MAX_DECODED_PACKAGES
                        || decodedBytes + weight > MAX_DECODED_BYTES)) {
                    var oldest = decodedPackages.entrySet().iterator();
                    decodedBytes -= oldest.next().getValue().weight();
                    oldest.remove();
                }
                decodedPackages.put(digest, new CachedPackage(decoded, weight));
                decodedBytes += weight;
            }
        }
        return decoded;
    }

    /**
     * 将不可变存储引用与原件、逻辑摘要共同作为目录缓存键。
     *
     * @param reference 共享归档的不可变文件引用
     * @param packageDigest 完整ZIP原件的SHA-256摘要
     * @param artifactDigest 按规范清单计算的逻辑制品摘要
     */
    private record CatalogKey(String reference, String packageDigest, String artifactDigest) { }

    /** 缓存经核验的共享归档目录，避免为重复的字段查询长期持有整个原包。 */
    private static final class CatalogReads {
        final com.github.benmanes.caffeine.cache.Cache<CatalogKey, DecisionArtifactPackageCodec.DecodedPackage> cache =
                com.github.benmanes.caffeine.cache.Caffeine.newBuilder().maximumWeight(16L * 1024 * 1024)
                        .weigher((CatalogKey key, DecisionArtifactPackageCodec.DecodedPackage decoded) -> {
                            var pack = decoded.getArtifactPackage();
                            long bytes = 256L + CanonicalJson.writeBytes(pack.getMetadata()).length;
                            for (var component : pack.getComponents().values()) {
                                bytes += 128L + CanonicalJson.writeBytes(component.getMetadata()).length;
                                if (!"MODEL".equals(component.getMetadata().get("resourceType"))) bytes += component.size();
                            }
                            return (int)Math.min(Integer.MAX_VALUE, bytes);
                        }).build();


    }

    /**
     * 记录完整制品解码结果及其预算占用，供按最近使用顺序回收。
     *
     * @param decoded 通过完整性校验的解码结果
     * @param weight 组件与元数据估算占用的字节数
     */
    private record CachedPackage(DecisionArtifactPackageCodec.DecodedPackage decoded, long weight) { }

    /**
     * 用原件摘要和包内路径同时标识缓存的模型正文，防止不同制品的同名文件互用。
     *
     * @param packageDigest 完整ZIP原件的SHA-256摘要
     * @param path 组件在制品包内的相对路径
     */
    private record ModelContentKey(String packageDigest, String path) { }

    /**
     * 在未接入文件存储时按需编码模型原件，用独立预算缓存字符串，避免挤占解码缓存。
     *
     * @param component 当前处理的制品组件
     * @param packageDigest 完整ZIP原件的SHA-256摘要
     * @return 组件内容的 Base64 字符串
     */
    private String modelContent(DecisionArtifactPackage.Component component, String packageDigest) {
        ModelContentKey key = new ModelContentKey(packageDigest, component.getPath());
        synchronized (modelContents) {
            String cached = modelContents.get(key);
            if (cached != null) return cached;
        }
        String content = Base64.getEncoder().encodeToString(component.getContent());
        // 独立预算避免大字符串挤掉已解压包，多模型轮转时不能退化为重复解压。
        // 按每字符两字节保守计量，缓存只持有不可变字符串，不持有执行DTO或模型字节数组。
        long weight = 2L * content.length();
        if (weight <= MAX_MODEL_CONTENT_BYTES) {
            synchronized (modelContents) {
                String existing = modelContents.get(key);
                if (existing != null) return existing;
                while (!modelContents.isEmpty() && (modelContents.size() >= MAX_MODEL_CONTENTS
                        || modelContentBytes + weight > MAX_MODEL_CONTENT_BYTES)) {
                    var oldest = modelContents.entrySet().iterator();
                    modelContentBytes -= 2L * oldest.next().getValue().length();
                    oldest.remove();
                }
                modelContents.put(key, content);
                modelContentBytes += weight;
            }
        }
        return content;
    }

    /**
     * 根据元数据重建模型和字段。Python 模型须核对冻结归属，其他模型采用执行项目，目录查询省略原件。
     *
     * @param component 当前处理的制品组件
     * @param executionProjectId 本次规则实际执行的项目主键
     * @param packageDigest 完整ZIP原件的SHA-256摘要
     * @param catalog 是否只加载模型描述而省略权重
     * @param reference 持有共享归档引用的制品，本地字节模式下为空
     * @return 本次调用可独立使用的模型对象
     */
    private RuleModel model(
            DecisionArtifactPackage.Component component,
            Long executionProjectId,
            String packageDigest,
            boolean catalog,
            DecisionArtifact reference) {
        Object modelMetadata = component.getMetadata().get("model");
        if (modelMetadata == null) {
            throw new IllegalStateException("模型制品组件缺少冻结元数据: " + component.getPath());
        }
        RuleModel model = JSON.parseObject(JSON.toJSONString(modelMetadata), RuleModel.class);
        boolean python = com.hengshucredit.rule.server.model.ModelFileFormat.PYTHON.equalsIgnoreCase(model.getModelFormat());
        if (python) {
            model.setModelFormat(com.hengshucredit.rule.server.model.ModelFileFormat.PYTHON);
            boolean global = "GLOBAL".equals(model.getScope()) && (model.getProjectId() == null || model.getProjectId() == 0);
            boolean owned = "PROJECT".equals(model.getScope()) && model.getProjectId() != null && model.getProjectId() > 0
                    && java.util.Objects.equals(model.getProjectId(), executionProjectId);
            if (!global && !owned)
                throw new IllegalArgumentException("冻结 Python 模型不属于当前执行项目，请在目标项目重建模型");
        } else {
            model.setProjectId(executionProjectId);
            model.setScope("PROJECT");
        }
        Long fileOwner = model.getProjectId();
        model.setStatus(1);
        if (PythonArtifactModels.isArchiveReference(component)) {
            PythonArtifactModels.requireArchiveIdentity(component, model);
            if (modelFiles == null) throw new IllegalArgumentException("缺少受管 Python 模型原件存储");
            model.setModelContent(catalog ? null : modelFiles.pythonReference(fileOwner,
                    model.getModelFileName(), model.getModelDigest()));
        } else if (catalog) model.setModelContent(null);
        else if (modelFiles == null) model.setModelContent(modelContent(component, packageDigest));
        else {
            String filename =
                    model.getModelFileName() == null
                            ? "model." + model.getModelFormat().toLowerCase(java.util.Locale.ROOT)
                            : model.getModelFileName();
            if (reference == null)
                model.setModelContent(
                        modelFiles.fromVerifiedSnapshot(
                                fileOwner,
                                filename,
                                component.size(),
                                component.digest(),
                                component::getContent));
            else if (ModelFileStore.isLocalOnly()) {
                model.setModelContent(modelFiles.fromVerifiedSnapshot(fileOwner, filename, component.size(),
                        component.digest(), () -> codec.readVerifiedModel(
                                modelFiles.resolveArtifact(reference.getPackageContent(), packageDigest), component)));
            } else {
                var key =
                        new ModelReferenceKey(
                                fileOwner, filename, component.digest(), component.size());
                model.setModelContent(
                        verifiedModels.get(
                                key,
                                modelKey -> {
                                    synchronized (coldRead) {
                                        return modelFiles.fromVerifiedSnapshot(
                                                fileOwner,
                                                filename,
                                                component.size(),
                                                component.digest(),
                                                () ->
                                                        codec.readVerifiedModel(
                                                                modelFiles.resolveArtifact(
                                                                        reference
                                                                                .getPackageContent(),
                                                                        packageDigest),
                                                                component));
                                    }
                                }));
            }
        }
        model.setInputFields(parseList(component.getMetadata().get("inputFields"), RuleModelInputField.class));
        model.setOutputFields(parseList(component.getMetadata().get("outputFields"), RuleModelOutputField.class));
        return model;
    }

    /**
     * 重新反序列化模型字段，避免执行时改写共享组件中的对象。
     *
     * @param <T> 目标字段类型
     * @param value 组件元数据中的字段数组
     * @param type 字段对应的Java类
     * @return 独立的字段列表，缺失时返回可写空列表
     */
    private <T> List<T> parseList(Object value, Class<T> type) {
        if (value == null) return new ArrayList<>();
        JSONArray array = JSON.parseArray(JSON.toJSONString(value));
        List<T> result = new ArrayList<>();
        for (int i = 0; i < array.size(); i++) {
            result.add(array.getObject(i, type));
        }
        return result;
    }

    /**
     * 按变量来源重写外数、数据库、SFTP 和名单引用。优先采用资源级映射，兼容旧包的变量级映射。
     *
     * @param variable 本次执行的变量副本
     * @param bindings 从组件标识到目标资源主键的显式映射
     */
    private void applyVariableBinding(RuleVariable variable, Map<String, Long> bindings) {
        if (variable == null || variable.getSourceConfig() == null || bindings.isEmpty()) return;
        JSONObject config = JSON.parseObject(variable.getSourceConfig());
        Long fallback = bindings.get("BINDING:VARIABLE:" + variable.getId());
        String source = variable.getVarSource() == null ? "" : variable.getVarSource().toUpperCase();
        if ("API".equals(source) || "EXTERNAL".equals(source)) {
            replaceSingle(config, "apiConfigId", "EXTERNAL_API", bindings, fallback);
        } else if ("DB".equals(source) || "DATABASE".equals(source)) {
            replaceSingle(config, config.containsKey("dbDatasourceId") ? "dbDatasourceId" : "datasourceId",
                    "DB_DATASOURCE", bindings, fallback);
        } else if ("SFTP".equals(source)) {
            if (!Boolean.TRUE.equals(config.get("engineSftp"))) replaceSingle(config, "sftpDatasourceId", "SFTP", bindings, fallback);
        } else if ("LIST".equals(source)) {
            JSONArray ids = config.getJSONArray("listIds");
            if (ids != null) {
                JSONArray rebound = new JSONArray();
                for (int i = 0; i < ids.size(); i++) {
                    Long sourceId = ids.getLong(i);
                    Long targetId = bindings.get("BINDING:LIST_LIBRARY:" + sourceId);
                    rebound.add(targetId == null ? (fallback == null ? sourceId : fallback) : targetId);
                }
                config.put("listIds", rebound);
            } else if (fallback != null) {
                config.put("listIds", List.of(fallback));
            }
        }
        variable.setSourceConfig(config.toJSONString());
    }

    /**
     * 替换来源配置中的单个引用，资源级映射缺失时尝试变量级映射，均不存在则保留旧值。
     *
     * @param config 待就地更新的来源配置
     * @param key 存放来源主键的配置字段
     * @param type 绑定的目标资源类型
     * @param bindings 从组件标识到目标资源主键的显式映射
     * @param fallback 旧版变量级绑定的目标主键
     */
    private void replaceSingle(JSONObject config, String key, String type,
                               Map<String, Long> bindings, Long fallback) {
        Long sourceId = config.getLong(key);
        Long targetId = sourceId == null ? null : bindings.get("BINDING:" + type + ":" + sourceId);
        if (targetId == null) targetId = fallback;
        if (targetId != null) config.put(key, targetId);
    }

    /**
     * 将可选的清单属性转换为文本，避免把空值写成字符串。
     *
     * @param value 清单字段值
     * @return 属性文本或空值
     */
    private String text(Object value) {
        return value == null ? null : value.toString();
    }

    /**
     * 验证归档或制品摘要时要求比较基准存在。
     *
     * @param left 基准摘要
     * @param right 待核对摘要
     * @return 基准非空且两项相同时为真
     */
    private boolean same(String left, String right) {
        return left != null && left.equals(right);
    }

    /**
     * 让绑定读取流程在没有查询结果时仍可直接遍历。
     *
     * @param <T> 集合元素类型
     * @param values 可为空的查询结果
     * @return 原列表或空列表
     */
    private <T> List<T> safe(List<T> values) {
        return values == null ? Collections.emptyList() : values;
    }

    /**
     * 查询制品原始存储记录，文件引用留给解码阶段处理。
     *
     * @param artifactId 决策制品主键
     * @return 命中的制品记录，未找到时为空
     */
    protected DecisionArtifact loadArtifact(Long artifactId) {
        return artifactMapper.selectById(artifactId);
    }

    /**
     * 查找该制品在目标规则上最后一次生效的部署，确定是否需要跨环境重绑定。
     *
     * @param artifactId 决策制品主键
     * @param definitionId 规则定义主键
     * @return 最近的已部署记录，未部署时为空
     */
    protected ArtifactDeployment loadDeployment(Long artifactId, Long definitionId) {
        if (deploymentMapper == null) return null;
        return deploymentMapper.selectOne(new LambdaQueryWrapper<ArtifactDeployment>()
                .eq(ArtifactDeployment::getArtifactId, artifactId)
                .eq(ArtifactDeployment::getTargetDefinitionId, definitionId)
                .eq(ArtifactDeployment::getStatus, "DEPLOYED")
                .orderByDesc(ArtifactDeployment::getId)
                .last("LIMIT 1"));
    }

    /**
     * 按持久化顺序恢复指定部署的显式绑定。
     *
     * @param deploymentId 目标环境中的制品部署主键
     * @return 组件与目标资源主键的关联列表
     */
    protected List<ArtifactResourceBinding> loadBindings(Long deploymentId) {
        if (bindingMapper == null) return Collections.emptyList();
        return bindingMapper.selectList(new LambdaQueryWrapper<ArtifactResourceBinding>()
                .eq(ArtifactResourceBinding::getDeploymentId, deploymentId)
                .orderByAsc(ArtifactResourceBinding::getId));
    }

    /** 每次执行独立使用的规则依赖视图，包含冻结脚本、模型、字段、嵌套规则和本次部署的资源映射。 */
    public static final class RuntimeSnapshot {
        private boolean imported;
        /**
         * 执行模型或解析固定引用时判断是否沿用导入来源限制。
         *
         * @return 本次快照是否来自导入或继承了导入标记
         */
        public boolean isImported() { return imported; }
        /** 让嵌套模型继承父制品的导入状态，发现本机专用外数绑定时要求在目标环境重新发布。 */
        public void inheritImportedOrigin() {
            if (!frozenModelApis.isEmpty()) throw new IllegalArgumentException("导入模型须在目标环境重新绑定外数版本后发布");
            imported = true;
        }
        private Long artifactId;
        private String artifactDigest;
        private String modelType;
        private String modelJson;
        private String openApiConfigJson;
        private String compiledScript;
        private final List<RuleVariable> variables = new ArrayList<>();
        private final List<RuleModel> models = new ArrayList<>();
        private final List<RuleFunction> functions = new ArrayList<>();
        private final List<RuleDefinitionInputField> inputFields = new ArrayList<>();
        private final List<RuleDefinitionOutputField> outputFields = new ArrayList<>();
        private final List<RuleDataObjectField> dataObjectFields = new ArrayList<>();
        private final List<RuleDataObject> dataObjects = new ArrayList<>();
        private final List<NestedRuleSnapshot> nestedRules = new ArrayList<>();
        private final List<Map<String, Object>> displayBindings = new ArrayList<>();
        private final Map<String, Long> bindings = new LinkedHashMap<>();
        private final Map<String, String> referencePaths = new LinkedHashMap<>();
        private final Map<String, JSONObject> resourceVersions = new LinkedHashMap<>();
        private final Map<Long, JSONObject> frozenModelApis = new LinkedHashMap<>();
        private final Map<Long, List<Long>> modelApiIds = new LinkedHashMap<>();
        /**
         * 供执行器按接口主键读取模型冻结的外数版本证明。
         *
         * @return 不可修改的接口绑定映射视图
         */
        public Map<Long, JSONObject> getFrozenModelApis() { return Collections.unmodifiableMap(frozenModelApis); }

        /** 普通执行只需要模型和接口的关联，不消费历史审批快照。 */
        public List<Long> modelExternalApis(Long modelId) { return modelApiIds.getOrDefault(modelId, List.of()); }
        /**
         * 只为本次使用的模型汇集其声明的外数版本，缺少任何绑定都会拒绝执行。
         *
         * @param modelIds 本次需要解析的模型主键集合
         * @return 按接口主键去重的绑定描述
         */
        public Map<Long, JSONObject> getFrozenModelApisFor(java.util.Collection<Long> modelIds) {
            Map<Long, JSONObject> selected = new LinkedHashMap<>();
            for (Long modelId : modelIds) {
                for (Long apiId : modelApiIds.getOrDefault(modelId, List.of())) {
                    JSONObject binding = frozenModelApis.get(apiId);
                    if (binding == null) throw new IllegalArgumentException("缺少模型外数版本绑定: " + apiId);
                    selected.put(apiId, binding);
                }
            }
            return selected;
        }
        /**
         * 解析固定版本操作数时读取制品中保存的精确载荷。
         *
         * @return 按版本键索引的资源快照
         */
        public Map<String, JSONObject> getResourceVersions() { return resourceVersions; }

        /**
         * 在执行日志中标识本次使用的制品。
         *
         * @return 制品主键，独立模型快照可为空
         */
        public Long getArtifactId() { return artifactId; }
        /**
         * 关联发布时的逻辑制品与本次执行。
         *
         * @return 按规范清单计算的制品摘要
         */
        public String getArtifactDigest() { return artifactDigest; }
        /**
         * 根据冻结清单选择对应的规则运行方式。
         *
         * @return 制品中的设计器类型
         */
        public String getModelType() { return modelType; }
        /**
         * 回放或分析执行路径时获取该版本的设计内容。
         *
         * @return 制品中的规则模型 JSON
         */
        public String getModelJson() { return modelJson; }
        /**
         * 在开放接口映射输入和输出时使用该规则版本的配置。
         *
         * @return 冻结映射文本，未配置时为空
         */
        public String getOpenApiConfigJson() { return openApiConfigJson; }
        /**
         * 提供与当前依赖快照一起发布的执行脚本。
         *
         * @return 包含内嵌函数的 QL 脚本
         */
        public String getCompiledScript() { return compiledScript; }
        /**
         * 供变量解析器使用已应用部署映射的冻结来源。
         *
         * @return 本次执行的变量与常量列表
         */
        public List<RuleVariable> getVariables() { return variables; }
        /**
         * 执行模型引用时按主键从当前集合定位。
         *
         * @return 冻结模型列表，目录模式仅含描述
         */
        public List<RuleModel> getModels() { return models; }
        /**
         * 运行脚本前使用制品冻结的函数实现与签名。
         *
         * @return 当前快照的函数列表
         */
        public List<RuleFunction> getFunctions() { return functions; }
        /**
         * 绑定调用参数时读取规则发布版本的入参。
         *
         * @return 冻结的规则输入字段列表
         */
        public List<RuleDefinitionInputField> getInputFields() { return inputFields; }
        /**
         * 投影执行结果时按制品字段及引用类型处理。
         *
         * @return 冻结的规则输出字段列表
         */
        public List<RuleDefinitionOutputField> getOutputFields() { return outputFields; }
        /**
         * 解析对象成员和关联变量时读取字段来源。
         *
         * @return 包含当前来源映射的数据对象字段
         */
        public List<RuleDataObjectField> getDataObjectFields() { return dataObjectFields; }
        /**
         * 构造对象级上下文时读取原始标识及绑定后的来源。
         *
         * @return 本次执行使用的数据对象列表
         */
        public List<RuleDataObject> getDataObjects() { return dataObjects; }
        /**
         * 进入子规则前查阅当前制品包含的发布版本。
         *
         * @return 嵌套规则及各自的字段快照
         */
        public List<NestedRuleSnapshot> getNestedRules() { return nestedRules; }
        /**
         * 展示依赖关系时读取源资源的身份说明。
         *
         * @return 按组件提取的来源与目标类型信息
         */
        public List<Map<String, Object>> getDisplayBindings() { return displayBindings; }
        /**
         * 解析跨环境资源引用时查询本次部署的明确选择。
         *
         * @return 组件标识到目标资源主键的映射
         */
        public Map<String, Long> getBindings() { return bindings; }
        /**
         * 为对象和字段引用恢复脚本中的访问位置。
         *
         * @return 按资源类型与主键索引的引用路径
         */
        public Map<String, String> getReferencePaths() { return referencePaths; }

        /**
         * 优先按定义主键匹配快照中的子规则，仅在没有提供主键时兼容旧调用的编码查找。
         *
         * @param definitionId 子规则定义主键
         * @param ruleCode 兼容旧调用的子规则编码
         * @return 首个匹配的子规则快照，未找到时为空
         */
        public NestedRuleSnapshot findNestedRule(Long definitionId, String ruleCode) {
            for (NestedRuleSnapshot rule : nestedRules) {
                if (definitionId != null && definitionId.equals(rule.getDefinitionId())) return rule;
                if (definitionId == null && ruleCode != null && ruleCode.equals(rule.getRuleCode())) return rule;
            }
            return null;
        }
    }

    /** 记录随父规则冻结的子规则执行信息，使嵌套调用可以还原原有版本、脚本和字段。 */
    public static final class NestedRuleSnapshot {
        private Long definitionId;
        private String ruleCode;
        private String ruleName;
        private String modelType;
        private Integer version;
        private Long versionBindingId;
        private Long bindingGeneration;
        private Long revisionId;
        private String artifactDigest;
        private String modelJson;
        private String compiledScript;
        private String compiledType;
        private List<RuleDefinitionInputField> inputFields = new ArrayList<>();
        private List<RuleDefinitionOutputField> outputFields = new ArrayList<>();

        /**
         * 通过稳定主键将嵌套调用定位到正确子规则。
         *
         * @return 子规则定义主键
         */
        public Long getDefinitionId() { return definitionId; }
        /**
         * 从冻结组件恢复子规则的稳定身份。
         *
         * @param definitionId 规则定义主键
         */
        public void setDefinitionId(Long definitionId) { this.definitionId = definitionId; }
        /**
         * 用于执行追踪展示及兼容缺少主键的旧记录。
         *
         * @return 发布时保存的子规则编码
         */
        public String getRuleCode() { return ruleCode; }
        /**
         * 保留冻结时使用的规则编码原文。
         *
         * @param ruleCode 子规则的展示编码
         */
        public void setRuleCode(String ruleCode) { this.ruleCode = ruleCode; }
        /**
         * 生成调用追踪时标识被调用规则。
         *
         * @return 子规则发布时的名称
         */
        public String getRuleName() { return ruleName; }
        /**
         * 从组件恢复用于追踪的名称。
         *
         * @param ruleName 子规则名称原文
         */
        public void setRuleName(String ruleName) { this.ruleName = ruleName; }
        /**
         * 执行子规则前确定其设计器类型。
         *
         * @return 冻结的模型类型编码
         */
        public String getModelType() { return modelType; }
        /**
         * 记录子规则所采用的设计器类型。
         *
         * @param modelType 子规则冻结的模型类型
         */
        public void setModelType(String modelType) { this.modelType = modelType; }
        /**
         * 追踪本次实际使用的子规则版本。
         *
         * @return 发布记录中的版本号
         */
        public Integer getVersion() { return version; }
        /**
         * 在还原子规则组件时保存其发布版本。
         *
         * @param version 随制品冻结的子规则版本号
         */
        public void setVersion(Integer version) { this.version = version; }
        /**
         * 固定版本调用时识别具体的版本绑定。
         *
         * @return 版本绑定主键，未指定时可为空
         */
        public Long getVersionBindingId() { return versionBindingId; }
        /**
         * 恢复子规则引用指定的版本绑定。
         *
         * @param value 冻结时选定的版本绑定主键
         */
        public void setVersionBindingId(Long value) { versionBindingId = value; }
        /**
         * 区分同一版本绑定先后生效的不同内容。
         *
         * @return 本次冻结的绑定代次
         */
        public Long getBindingGeneration() { return bindingGeneration; }
        /**
         * 在子规则快照中保存当时的绑定代次。
         *
         * @param value 版本绑定的代次编号
         */
        public void setBindingGeneration(Long value) { bindingGeneration = value; }
        /**
         * 查看子规则实际对应的修订，避免混用当前草稿。
         *
         * @return 来源规则修订主键
         */
        public Long getRevisionId() { return revisionId; }
        /**
         * 关联此次发布使用的规则修订。
         *
         * @param value 来源规则修订主键
         */
        public void setRevisionId(Long value) { revisionId = value; }
        /**
         * 为嵌套调用日志提供制品内容身份。
         *
         * @return 子规则逻辑制品摘要
         */
        public String getArtifactDigest() { return artifactDigest; }
        /**
         * 从发布记录恢复嵌套制品摘要。
         *
         * @param value 子规则逻辑制品摘要
         */
        public void setArtifactDigest(String value) { artifactDigest = value; }
        /**
         * 回溯子规则执行路径时读取设计内容。
         *
         * @return 子规则冻结的模型原文
         */
        public String getModelJson() { return modelJson; }
        /**
         * 将子规则原始设计内容保存到本次快照。
         *
         * @param modelJson 子规则模型JSON
         */
        public void setModelJson(String modelJson) { this.modelJson = modelJson; }
        /**
         * 执行嵌套规则时读取冻结脚本。
         *
         * @return 子规则编译后的脚本文本
         */
        public String getCompiledScript() { return compiledScript; }
        /**
         * 记录与子规则版本一起发布的执行代码。
         *
         * @param compiledScript 子规则的编译脚本
         */
        public void setCompiledScript(String compiledScript) { this.compiledScript = compiledScript; }
        /**
         * 选择子规则脚本的执行方式。
         *
         * @return 发布记录中的编译类型
         */
        public String getCompiledType() { return compiledType; }
        /**
         * 从嵌套组件中恢复编译类型。
         *
         * @param compiledType 子规则脚本的编译类型标识
         */
        public void setCompiledType(String compiledType) { this.compiledType = compiledType; }
        /**
         * 调用子规则前确认该版本的可用入参。
         *
         * @return 子规则冻结的输入字段
         */
        public List<RuleDefinitionInputField> getInputFields() { return inputFields; }
        /**
         * 载入子规则的入参清单，缺失时初始化可写空列表。
         *
         * @param inputFields 子规则发布时的输入字段
         */
        public void setInputFields(List<RuleDefinitionInputField> inputFields) {
            this.inputFields = inputFields == null ? new ArrayList<>() : inputFields;
        }
        /**
         * 将子规则结果映射回调用方时读取出参。
         *
         * @return 子规则冻结的输出字段
         */
        public List<RuleDefinitionOutputField> getOutputFields() { return outputFields; }
        /**
         * 载入子规则出参，缺失时初始化可写空列表。
         *
         * @param outputFields 子规则发布时的输出字段
         */
        public void setOutputFields(List<RuleDefinitionOutputField> outputFields) {
            this.outputFields = outputFields == null ? new ArrayList<>() : outputFields;
        }
    }
}
