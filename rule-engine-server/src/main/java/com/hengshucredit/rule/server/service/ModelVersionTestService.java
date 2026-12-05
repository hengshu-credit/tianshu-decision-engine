package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSONObject;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelVersion;
import com.hengshucredit.rule.server.artifact.ArtifactDependency;
import com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.DecisionArtifactPackage;
import com.hengshucredit.rule.server.artifact.DecisionArtifactPackageCodec;
import com.hengshucredit.rule.server.artifact.ModelApiBindingComponent;
import com.hengshucredit.rule.server.artifact.RuleDependencyClosureService;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.derived.DerivedVariableService;
import jakarta.annotation.Resource;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 模型版本测试只消费该版本保存的资源；没有完整快照时不回读当前配置补齐。 */
@Service
public class ModelVersionTestService {
    @Resource private ModelFileStore modelFiles;
    @Resource private RuleDependencyClosureService dependencyClosure;
    @Resource private ArtifactRuntimeSnapshotService runtimeSnapshots;
    @Resource private ModelExternalBindings externalBindings;
    @Resource @Lazy private RuleTestSchemaService schemas;
    @Resource @Lazy private VariableSourceResolver variableSourceResolver;
    @Resource private ObjectMapper objectMapper;
    private final DecisionArtifactPackageCodec codec = new DecisionArtifactPackageCodec();
    private final RuleTestExpectationService exactJson = new RuleTestExpectationService();

    public String capture(RuleModel model) {
        return captureForStorage(model).snapshot();
    }

    record Captured(String snapshot, String constraints) {}

    Captured captureForStorage(RuleModel model) {
        Prepared prepared = prepare(model);
        if (com.hengshucredit.rule.server.model.ModelFileFormat.PYTHON.equals(model.getModelFormat()) && !prepared.unavailable().isEmpty())
            throw new IllegalArgumentException("Python 模型不能冻结为可执行版本：" + String.join("；",prepared.unavailable()));
        Map<String, Object> metadata = exactJson.readJsonObject(CanonicalJson.write(model), "模型元信息");
        metadata.remove("modelContent");
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("formatVersion", 1);
        snapshot.put("model", metadata);
        snapshot.put("schema", prepared.schema());
        if (modelFiles != null) snapshot.put("packageFile", modelFiles.savePackage(prepared.encoded()));
        else snapshot.put("packageContent", Base64.getEncoder().encodeToString(prepared.encoded()));
        snapshot.put("packageDigest", prepared.packageDigest());
        snapshot.put("artifactDigest", prepared.artifactDigest());
        snapshot.put("unavailableReasons", prepared.unavailable());
        String constraints = model.getRuntimeConstraintsJson();
        var indexed = constraints != null && constraints.stripLeading().startsWith("{")
                ? CanonicalJson.readMap(constraints) : new LinkedHashMap<String,Object>();
        if (indexed.containsKey("pythonModelRefs") || !prepared.pythonRefs().isEmpty()) {
            indexed.remove("pythonModelRefs");
            if (!prepared.pythonRefs().isEmpty()) indexed.put("pythonModelRefs", prepared.pythonRefs());
            constraints = CanonicalJson.write(indexed);
        }
        return new Captured(CanonicalJson.write(snapshot), constraints);
    }

    private record Prepared(byte[] encoded, String artifactDigest, String packageDigest, RuleTestSchema schema,
                            ArtifactRuntimeSnapshotService.RuntimeSnapshot runtime, List<String> unavailable,
                            List<com.hengshucredit.rule.server.artifact.PythonArtifactModels.Reference> pythonRefs) {}

    private Prepared prepare(RuleModel model) {
        var closure = dependencyClosure.resolveModelSnapshot(model);
        List<String> unavailable = new ArrayList<>();
        closure.getIssues().stream().filter(issue -> "ERROR".equals(issue.getSeverity()))
                .forEach(issue -> unavailable.add(issue.getMessage()));
        DecisionArtifactPackage pack = new DecisionArtifactPackage();
        pack.putMetadata("rootModelId", model.getId());
        pack.putMetadata("rootModelVersion", model.getCurrentVersion());
        List<Long> apiIds = closure.getDependencies().stream()
                .filter(dependency -> ("BINDING:EXTERNAL_API:" + dependency.getResourceId()).equals(dependency.getComponentId()))
                .map(ArtifactDependency::getResourceId).distinct().sorted().toList();
        for (ArtifactDependency dependency : closure.getDependencies()) {
            Map<String, Object> metadata = new LinkedHashMap<>(dependency.getMetadata());
            metadata.put("resourceType", dependency.getResourceType());
            metadata.put("componentId", dependency.getComponentId());
            metadata.put("resourceId", dependency.getResourceId());
            metadata.put("version", dependency.getVersion());
            metadata.put("embeddingMode", dependency.getEmbeddingMode());
            if (!apiIds.isEmpty() && "MODEL".equals(dependency.getResourceType())
                    && model.getId().equals(dependency.getResourceId())) metadata.put("frozenExternalApiIds", apiIds);
            dependency.addTo(pack, metadata);
            if ("MODEL".equals(dependency.getResourceType()) && !model.getId().equals(dependency.getResourceId())
                    && !metadata.containsKey("configurationDigest")) {
                unavailable.add("依赖模型版本缺少完整配置快照：" + dependency.getComponentId());
            }
            if ("DATA_OBJECT".equals(dependency.getResourceType())) {
                Object source = CanonicalJson.readMap(dependency.getContent()).get("objectSourceType");
                if (source != null && Set.of("API", "DB", "DATABASE").contains(String.valueOf(source).toUpperCase(java.util.Locale.ROOT))) {
                    unavailable.add("该版本的数据对象来源尚无独立执行快照：" + dependency.getComponentId());
                }
            }
        }
        // 环境绑定本身只说明资源身份。模型重现还需要能核验并恢复的本机正式执行版本。
        for (ArtifactDependency dependency : closure.getDependencies()) {
            if (!"EXPLICIT_BINDING".equals(dependency.getEmbeddingMode())) continue;
            Long apiId = dependency.getResourceId();
            if (apiId == null || !("BINDING:EXTERNAL_API:" + apiId).equals(dependency.getComponentId())
                    || externalBindings == null) {
                unavailable.add("该版本包含尚未冻结执行配置的外部资源：" + dependency.getComponentId());
                continue;
            }
            try {
                if (pack.getComponent(ModelApiBindingComponent.path(apiId)) != null) continue;
                JSONObject descriptor = externalBindings.capture(apiId, model.getProjectId());
                ModelApiBindingComponent.add(pack, apiId, descriptor);
            } catch (IllegalArgumentException error) {
                unavailable.add("无法冻结外数接口 " + apiId + "：" + error.getMessage());
            }
        }
        byte[] encoded = codec.encode(pack);
        var decoded = codec.decodeRuntime(encoded);
        RuleTestSchema schema = null;
        ArtifactRuntimeSnapshotService.RuntimeSnapshot runtime = null;
        try {
            runtime = runtimeSnapshots.loadModelVersion(encoded, decoded.getArtifactDigest(), decoded.getPackageDigest(), model.getProjectId());
            schema = schemas.buildModelSnapshot(model, runtime);
        } catch (IllegalArgumentException error) {
            unavailable.add("模型版本输入结构无法完整解析：" + error.getMessage());
        }
        var refs = pack.getComponents().values().stream()
                .flatMap(c -> com.hengshucredit.rule.server.artifact.PythonArtifactModels.residencyReferences(c).stream())
                .filter(r -> r.businessAnchor() != null || r.modelId() != model.getId() || r.version() != model.getCurrentVersion())
                .distinct().toList();
        return new Prepared(encoded, decoded.getArtifactDigest(), decoded.getPackageDigest(), schema, runtime,
                unavailable.stream().distinct().toList(), refs);
    }

    public Map<String, Object> context(RuleModelVersion version) {
        Loaded loaded = load(version);
        Map<String, Object> result = attribution(version, loaded.model());
        result.put("model", publicModel(loaded.metadata()));
        result.put("schema", schemas.withExamples(loaded.schema(), loaded.runtime(), loaded.model().getProjectId()));
        return result;
    }

    private Map<String, Object> publicModel(RuleModel metadata) {
        Map<String, Object> model = exactJson.readJsonObject(CanonicalJson.write(metadata), "模型元信息");
        model.remove("modelContent");
        // 只转换实体身份字段；样例和模型业务配置保持原类型与原文。
        for (String key : List.of("id", "projectId")) if (model.get(key) != null) model.put(key, String.valueOf(model.get(key)));
        for (String collection : List.of("inputFields", "outputFields")) {
            if (model.get(collection) instanceof List<?> fields) for (Object item : fields) {
                if (item instanceof Map<?, ?> raw) {
                    @SuppressWarnings("unchecked") Map<String, Object> field = (Map<String, Object>) raw;
                    for (String key : List.of("id", "modelId", "varId")) {
                        if (field.get(key) != null) field.put(key, String.valueOf(field.get(key)));
                    }
                }
            }
        }
        return model;
    }

    Map<String, Object> draftContext(ModelDraftTestService.Draft draft) {
        Prepared prepared = prepareDraft(draft);
        Map<String, Object> result = draftAttribution(draft, prepared);
        Map<String, Object> metadata = publicModel(draft.model());
        metadata.remove("currentVersion");
        result.put("model", metadata);
        result.put("schema", schemas.withExamples(prepared.schema(), prepared.runtime(), draft.model().getProjectId()));
        return result;
    }

    Map<String, Object> executeDraft(ModelDraftTestService.Draft draft, String expectedDigest, Map<String, Object> params) {
        Prepared prepared = prepareDraft(draft);
        Map<String, Object> identity = draftAttribution(draft, prepared);
        if (!identity.get("configurationDigest").equals(expectedDigest))
            throw new IllegalArgumentException("模型草稿或其依赖已变化，请重新打开测试");
        VariableResolveOptions options = VariableResolveOptions.consoleTest();
        options.setDraftTestModelId(draft.model().getId());
        var result = execute(prepared.runtime(), draft.model(), params, options);
        result.remove("version");
        result.putAll(identity);
        return result;
    }

    private Prepared prepareDraft(ModelDraftTestService.Draft draft) {
        Prepared prepared = prepare(draft.model());
        if (!prepared.unavailable().isEmpty())
            throw new IllegalArgumentException("模型草稿暂不能执行：" + String.join("；", prepared.unavailable()));
        return prepared;
    }

    private Map<String, Object> draftAttribution(ModelDraftTestService.Draft draft, Prepared prepared) {
        RuleModel model = draft.model();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("executionSource", "DRAFT");
        result.put("draftId", draft.requestId().toString());
        result.put("modelId", model.getId().toString());
        result.put("modelCode", model.getModelCode());
        result.put("modelName", model.getModelName());
        result.put("projectId", model.getProjectId() == null ? null : model.getProjectId().toString());
        result.put("projectCode", model.getProjectCode());
        result.put("modelDigest", model.getModelDigest());
        result.put("snapshotDigest", draft.snapshotDigest());
        result.put("configurationDigest", Sha256Digests.text(CanonicalJson.write(
                List.of(draft.requestId(), draft.snapshotDigest(), prepared.artifactDigest()))));
        return result;
    }

    public Map<String, Object> execute(RuleModelVersion version, Map<String, Object> params) {
        return execute(version, params, VariableResolveOptions.consoleTest());
    }

    public RuleModel executableModel(RuleModelVersion version) {
        return load(version).model();
    }

    public Map<String, Object> execute(RuleModelVersion version, Map<String, Object> params, VariableResolveOptions options) {
        Loaded loaded = load(version);
        var runtime = loaded.runtime();
        var parent = options.getRuntimeSnapshot();
        var caller = options.getProjectAuthContext();
        if (caller != null && caller.isInstitutionAccess() && (parent == null || !parent.isImported())
                && !caller.allowsDependency(loaded.metadata().getScope(), loaded.metadata().getProjectId()))
            throw new IllegalArgumentException("指定模型版本超出本次执行范围");
        if (parent != null && parent.isImported()) runtime.inheritImportedOrigin();
        RuleModel model = loaded.model();
        Map<String, Object> result = execute(runtime, model, params, options);
        result.putAll(attribution(version, model));
        return result;
    }

    private Map<String, Object> execute(ArtifactRuntimeSnapshotService.RuntimeSnapshot runtime, RuleModel model,
                                        Map<String, Object> params, VariableResolveOptions options) {
        options.setTestedModelId(model.getId());
        options.setTestedModelInput(params);
        options.setRequiredScriptNames(Set.of(model.getModelCode()));
        options.setRequiredNamesUpstreamOnly(true);
        if (options.getExecutionProjectId() == null) options.setExecutionProjectId(model.getProjectId());
        options.setRuntimeSnapshot(runtime);
        DerivedVariableService.prepareSnapshot(options, null, runtime);
        variableSourceResolver.resolveIntoSnapshot(runtime.getVariables(), runtime.getModels(), runtime.getFunctions(),
                params == null ? new LinkedHashMap<>() : new LinkedHashMap<>(params), options);
        return new LinkedHashMap<>(options.getInvocationCache().resolve("MODEL:" + model.getId(),
                () -> { throw new IllegalStateException("选定模型版本未进入执行计划"); }));
    }

    private Map<String, Object> attribution(RuleModelVersion version, RuleModel model) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("modelId", String.valueOf(version.getModelId()));
        result.put("modelCode", model.getModelCode());
        result.put("modelName", model.getModelName());
        result.put("projectId", model.getProjectId() == null ? null : String.valueOf(model.getProjectId()));
        result.put("projectCode", model.getProjectCode());
        result.put("version", version.getVersion());
        result.put("modelDigest", model.getModelDigest());
        result.put("configurationDigest", version.getExecutionSnapshotDigest());
        return result;
    }

    private Loaded load(RuleModelVersion version) {
        return load(version, true);
    }

    public RuleModel restoreModel(RuleModelVersion version) {
        return restoreModel(version, false);
    }

    public RuleModel restoreModel(RuleModelVersion version, boolean preserveFieldIds) {
        Loaded loaded = load(version, false);
        RuleModel restored = loaded.metadata();
        restored.setModelContent(loaded.model().getModelContent());
        // 字段是配置内容；历史物理行ID不能覆盖当前行，审批落库后重新捕获实际ID。
        boolean keepIdentity = preserveFieldIds || com.hengshucredit.rule.server.model.ModelFileFormat.PYTHON.equals(restored.getModelFormat());
        restored.getInputFields().forEach(field -> { if (!keepIdentity) field.setId(null); field.setModelId(restored.getId()); });
        restored.getOutputFields().forEach(field -> { if (!keepIdentity) field.setId(null); field.setModelId(restored.getId()); });
        return restored;
    }

    private Loaded load(RuleModelVersion version, boolean requireExecutable) {
        if (version == null) throw new IllegalArgumentException("模型版本不存在");
        String json = version.getExecutionSnapshotJson();
        if (json == null || json.isBlank() || version.getExecutionSnapshotDigest() == null) {
            throw new IllegalArgumentException("该历史模型版本缺少完整执行快照，不能执行；请保存并审批新的模型配置版本");
        }
        Map<String, Object> snapshot = ModelFileStore.checkedSnapshot(modelFiles, json, version.getExecutionSnapshotDigest());
        if (!"1".equals(String.valueOf(snapshot.get("formatVersion")))) throw new IllegalArgumentException("模型版本执行快照格式不支持");
        if (!(snapshot.get("model") instanceof Map<?, ?> rawModel)
                || !String.valueOf(version.getModelId()).equals(String.valueOf(rawModel.get("id")))
                || !String.valueOf(version.getVersion()).equals(String.valueOf(rawModel.get("currentVersion")))) {
            throw new IllegalArgumentException("模型版本执行快照归属不匹配");
        }
        Object reasons = snapshot.get("unavailableReasons");
        if (requireExecutable && reasons instanceof List<?> list && !list.isEmpty()) {
            throw new IllegalArgumentException("该模型版本暂不能完整复现：" + String.join("；", list.stream().map(String::valueOf).toList()));
        }
        if (requireExecutable && !(snapshot.get("schema") instanceof Map<?, ?>)) throw new IllegalArgumentException("模型版本缺少冻结测试字段");
        RuleTestSchema schema = objectMapper.convertValue(snapshot.get("schema"), RuleTestSchema.class);
        RuleModel modelMetadata = objectMapper.convertValue(rawModel, RuleModel.class);
        byte[] content;
        try { content = ModelFileStore.snapshotBytes(modelFiles, snapshot); }
        catch (IllegalArgumentException error) { throw new IllegalArgumentException("模型版本执行制品内容损坏", error); }
        var runtime = runtimeSnapshots.loadModelVersion(content, String.valueOf(snapshot.get("artifactDigest")),
                String.valueOf(snapshot.get("packageDigest")), modelMetadata.getProjectId(), requireExecutable);
        RuleModel root = runtime.getModels().stream().filter(model -> version.getModelId().equals(model.getId())
                && version.getVersion().equals(model.getCurrentVersion())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("模型版本执行制品缺少对应模型"));
        if (!java.util.Objects.equals(root.getModelDigest(), modelMetadata.getModelDigest())) {
            throw new IllegalArgumentException("模型版本文件摘要不一致");
        }
        if (!root.getModelDigest().equals(Sha256Digests.bytes(ModelFileStore.bytes(modelFiles, root.getProjectId(), root.getModelFileName(), root.getModelFormat(), root.getModelContent(), root.getModelDigest())))) {
            throw new IllegalArgumentException("模型版本文件内容与摘要不一致");
        }
        return new Loaded(root, modelMetadata, schema, runtime);
    }

    private record Loaded(RuleModel model, RuleModel metadata, RuleTestSchema schema, ArtifactRuntimeSnapshotService.RuntimeSnapshot runtime) { }
}
