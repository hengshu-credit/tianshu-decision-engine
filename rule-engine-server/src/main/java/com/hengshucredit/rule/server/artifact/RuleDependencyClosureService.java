package com.hengshucredit.rule.server.artifact;

import static com.hengshucredit.rule.server.security.PublishedDependencyRead.readPublished;

import com.hengshucredit.rule.server.service.DataObjectScriptPath;
import com.hengshucredit.rule.server.service.ModelFileStore;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.dto.RuleValidationIssue;
import com.hengshucredit.rule.model.entity.RuleDataObject;
import com.hengshucredit.rule.model.entity.RuleDataObjectField;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelInputField;
import com.hengshucredit.rule.model.entity.RuleModelOutputField;
import com.hengshucredit.rule.model.entity.RuleModelVersion;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectMapper;
import com.hengshucredit.rule.server.mapper.RuleFunctionMapper;
import com.hengshucredit.rule.server.mapper.RuleModelMapper;
import com.hengshucredit.rule.server.mapper.RuleModelInputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleModelOutputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleModelVersionMapper;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import com.hengshucredit.rule.server.mapper.RuleVariableMapper;
import com.hengshucredit.rule.server.service.OperandDependencyCollector;
import com.hengshucredit.rule.core.engine.QLExpressEngine;
import com.hengshucredit.rule.server.service.RuleDefinitionService;
import com.hengshucredit.rule.server.service.RuleFieldAnalyzer;
import com.hengshucredit.rule.server.service.RuleFunctionService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

@Service
public class RuleDependencyClosureService {
    @Resource private ModelFileStore modelFiles;
    @Resource @org.springframework.context.annotation.Lazy private com.hengshucredit.rule.server.service.RuleModelService modelService;
    @jakarta.annotation.Resource @org.springframework.context.annotation.Lazy
    private com.hengshucredit.rule.server.service.ResourceVersionService resourceVersions;
    @Resource
    private RuleDefinitionService definitionService;
    @Resource
    private RuleRevisionMapper revisionMapper;
    @Resource
    private RuleVariableMapper variableMapper;
    @Resource
    private RuleModelMapper modelMapper;
    @Resource
    private RuleModelVersionMapper modelVersionMapper;
    @Resource
    private RuleModelInputFieldMapper modelInputFieldMapper;
    @Resource
    private RuleModelOutputFieldMapper modelOutputFieldMapper;
    @Resource
    private RuleFunctionMapper functionMapper;
    @Resource
    private RuleDataObjectFieldMapper dataObjectFieldMapper;
    @Resource
    private RuleDataObjectMapper dataObjectMapper;
    @Resource private com.hengshucredit.rule.server.mapper.RuleExternalApiConfigMapper apiConfigMapper;
    @Resource private com.hengshucredit.rule.server.mapper.RuleDbDatasourceMapper dbDatasourceMapper;
    @Resource private com.hengshucredit.rule.server.mapper.RuleSftpDatasourceMapper sftpDatasourceMapper;
    @Resource private com.hengshucredit.rule.server.mapper.RuleListLibraryMapper listLibraryMapper;
    @Resource
    private RulePublishedMapper publishedMapper;
    @Resource private com.hengshucredit.rule.server.service.RuleVersionBindingService versionBindingService;
    @Resource
    private PublishedRuleFieldSnapshotResolver publishedFieldSnapshotResolver;
    @Resource
    private QLExpressEngine qlExpressEngine = new QLExpressEngine();

    // 独立注册表只包含平台内置函数，不受其他项目运行时注册的函数影响。
    private static final QLExpressEngine BUILTIN_ENGINE = new QLExpressEngine();

    private static final Set<String> RUNTIME_FUNCTIONS = Set.of(
            "executeRule", "executeRuleById", "executeRuleField", "executeRuleFieldById",
            "executeRuleVersionById", "executeRuleVersionFieldById", "terminateAllRules",
            "setRuntimeValue", "currentRule", "currentRuleName", "currentMatchedConditions",
            "sourceStatus", "sourceStatusValue", "externalApiValue", "recordRuleSetItem", "recordRuleSetSummary",
            "isInLists", "isInListsNumber", "listMatch", "listMatchNumber");

    public DependencyClosure resolve(Long definitionId, Long revisionId) {
        return resolve(definitionId, revisionId, null);
    }

    public DependencyClosure resolve(Long definitionId, Long revisionId,
                                     RuleFieldAnalyzer.ResolvedFields rootFields) {
        List<RuleValidationIssue> issues = new ArrayList<>();
        Map<String, ArtifactDependency> dependencies = new TreeMap<>();
        RuleRevision revision = revisionId == null ? null : loadRevision(revisionId);
        if (revisionId != null && revision == null) {
            issues.add(RuleValidationIssue.error("REVISION_NOT_FOUND", "$", "规则修订不存在"));
            return DependencyClosure.of(Collections.emptyList(), issues);
        }
        if (revision != null && !definitionId.equals(revision.getDefinitionId())) {
            issues.add(RuleValidationIssue.error("REVISION_DEFINITION_MISMATCH", "$", "修订不属于指定规则"));
            return DependencyClosure.of(Collections.emptyList(), issues);
        }
        try {
        collectDefinition(definitionId, revision, rootFields, false, null, dependencies, issues,
                new LinkedHashSet<>(), new LinkedHashSet<>());
        } catch (DependencySnapshotConflict error) {
            issues.add(RuleValidationIssue.error("DEPENDENCY_SNAPSHOT_CONFLICT", "$", error.getMessage()));
        }
        return DependencyClosure.of(new ArrayList<>(dependencies.values()), issues);
    }

    /** 当前请求的根配置仅存在于内存中，嵌套依赖仍读取已发布快照。 */
    public DependencyClosure resolvePreview(RuleRevision revision,
                                            RuleFieldAnalyzer.ResolvedFields fields) {
        List<RuleValidationIssue> issues = new ArrayList<>();
        Map<String, ArtifactDependency> dependencies = new TreeMap<>();
        try {
        collectDefinition(revision.getDefinitionId(), revision, fields, false, null,
                dependencies, issues, new LinkedHashSet<>(), new LinkedHashSet<>());
        } catch (DependencySnapshotConflict error) {
            issues.add(RuleValidationIssue.error("DEPENDENCY_SNAPSHOT_CONFLICT", "$", error.getMessage()));
        }
        return DependencyClosure.of(new ArrayList<>(dependencies.values()), issues);
    }

    /** 模型审批完成后的实际聚合是根，禁止再次按当前模型ID替换这个根。 */
    public DependencyClosure resolveModelSnapshot(RuleModel model) {
        List<RuleValidationIssue> issues = new ArrayList<>();
        Map<String, ArtifactDependency> dependencies = new TreeMap<>();
        if (model == null || model.getId() == null || model.getCurrentVersion() == null
                || model.getInputFields() == null || model.getOutputFields() == null) {
            throw new IllegalArgumentException("模型版本必须包含实际落库的模型与输入输出字段");
        }
        byte[] bytes = ModelFileStore.bytes(modelFiles, model.getProjectId(), model.getModelFileName(), model.getModelFormat(), model.getModelContent(), model.getModelDigest());
        String digest = Sha256Digests.bytes(bytes);
        if (validDigest(model.getModelDigest()) && !digest.equals(model.getModelDigest())) {
            throw new IllegalArgumentException("模型文件与保存摘要不一致");
        }
        model.setModelDigest(digest);
        Map<String, Object> root = CanonicalJson.readMap(CanonicalJson.write(model));
        root.remove("modelContent");
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("model", root);
        metadata.put("modelFormat", model.getModelFormat());
        metadata.put("inputFields", beanMaps(model.getInputFields()));
        metadata.put("outputFields", beanMaps(model.getOutputFields()));
        String componentId = "MODEL:" + model.getId() + ":" + model.getCurrentVersion();
        dependencies.put(componentId, new ArtifactDependency(componentId, "MODEL", model.getId(), model.getCurrentVersion(),
                "models/" + model.getId() + "/" + model.getCurrentVersion() + "." + model.getModelFormat().toLowerCase(Locale.ROOT),
                "application/octet-stream", "EMBEDDED", digest, bytes, metadata));
        try {
        for (RuleModelInputField field : model.getInputFields()) {
            if (field.getStatus() != null && field.getStatus() == 0) continue;
            if (field.getVarId() != null) collectFieldReference(field.getRefType(), field.getVarId(), model.getProjectId(),
                    "input." + field.getFieldName(), dependencies, issues);
            collectModelOperand(field.getSourceOperand(), model.getProjectId(), dependencies, issues);
            collectModelOperand(field.getDefaultOperand(), model.getProjectId(), dependencies, issues);
        }
        for (RuleModelOutputField field : model.getOutputFields()) {
            if (field.getVarId() != null) collectFieldReference(field.getRefType(), field.getVarId(), model.getProjectId(),
                    "output." + field.getFieldName(), dependencies, issues);
            collectModelOperand(field.getTargetOperand(), model.getProjectId(), dependencies, issues);
            collectModelOperand(field.getTransformOperand(), model.getProjectId(), dependencies, issues);
        }
        } catch (DependencySnapshotConflict error) {
            issues.add(RuleValidationIssue.error("DEPENDENCY_SNAPSHOT_CONFLICT", "$", error.getMessage()));
        }
        return DependencyClosure.of(new ArrayList<>(dependencies.values()), issues);
    }

    private void collectDefinition(Long definitionId, RuleRevision revision,
                                   RuleFieldAnalyzer.ResolvedFields resolvedFields,
                                   boolean dependency, Long bindingId,
                                   Map<String, ArtifactDependency> dependencies,
                                   List<RuleValidationIssue> issues,
                                   Set<String> visitingRules, Set<String> visitedRules) {
        String referenceKey = definitionId + ":" + (bindingId == null ? "LATEST" : bindingId);
        if (!visitingRules.add(referenceKey)) {
            issues.add(RuleValidationIssue.error("RULE_DEPENDENCY_CYCLE", "$", "RULE", definitionId,
                    "规则依赖形成循环，ruleId=" + definitionId));
            return;
        }
        if (visitedRules.contains(referenceKey)) {
            visitingRules.remove(referenceKey);
            return;
        }
        RuleDefinition definition = loadDefinition(definitionId);
        if (definition == null) {
            issues.add(RuleValidationIssue.error("DEPENDENCY_NOT_FOUND", "$", "RULE", definitionId,
                    "规则依赖不存在"));
            visitingRules.remove(referenceKey);
            return;
        }
        if (dependency && !active(definition.getStatus())) {
            issues.add(RuleValidationIssue.error("INACTIVE_DEPENDENCY", "$", "RULE", definitionId,
                    "规则依赖已停用"));
        }

        String modelJson;
        String compiledScript;
        if (revision != null) {
            modelJson = revision.getModelJson();
            compiledScript = revision.getCompiledScript();
        } else {
            RulePublished published = loadPublishedRule(definitionId);
            if (bindingId != null && published != null) {
                try { published = versionBindingService.resolvePublished(published, bindingId); }
                catch (RuntimeException error) {
                    issues.add(RuleValidationIssue.error("RULE_VERSION_UNAVAILABLE", "$", "RULE", definitionId, error.getMessage()));
                    visitingRules.remove(referenceKey); return;
                }
            }
            if (published == null || !active(published.getStatus())) {
                issues.add(RuleValidationIssue.error("RULE_DEPENDENCY_NOT_PUBLISHED", "$",
                        "RULE", definitionId, "被调用规则尚未发布或已下线"));
                visitingRules.remove(referenceKey);
                return;
            }
            resolvedFields = resolvePublishedFields(published);
            issues.addAll(resolvedFields.getDiagnostics());
            if (resolvedFields.getDiagnostics().stream()
                    .anyMatch(issue -> "ERROR".equals(issue.getSeverity()))) {
                visitingRules.remove(referenceKey);
                return;
            }
            modelJson = published.getModelJson();
            compiledScript = published.getCompiledScript();
            addRuleSnapshot(definition, published, resolvedFields, dependencies);
        }
        if (modelJson == null || modelJson.isBlank()) {
            issues.add(RuleValidationIssue.error("EMPTY_RULE_CONTENT", "$", "RULE", definitionId,
                    "规则内容为空"));
        } else {
            collectStructuredReferences(modelJson, definition.getProjectId(), dependencies,
                    issues, visitingRules, visitedRules);
            validateScriptFunctionReferences(compiledScript, modelJson,
                    dependencies, issues);
        }
        List<RuleDefinitionInputField> inputFields = resolvedFields == null
                ? loadInputFields(definitionId) : resolvedFields.getInputFields();
        for (RuleDefinitionInputField field : safe(inputFields)) {
            if (active(field.getStatus())) {
                collectFieldReference(field.getRefType(), field.getVarId(), definition.getProjectId(),
                        "input." + field.getFieldName(), dependencies, issues);
            }
        }
        List<RuleDefinitionOutputField> outputFields = resolvedFields == null
                ? loadOutputFields(definitionId) : resolvedFields.getOutputFields();
        for (RuleDefinitionOutputField field : safe(outputFields)) {
            if (active(field.getStatus())) {
                if (resolvedFields != null && resolvedFields.isLocalOutput(field)) {
                    continue;
                }
                collectFieldReference(field.getRefType(), field.getVarId(), definition.getProjectId(),
                        "output." + field.getFieldName(), dependencies, issues);
            }
        }
        visitingRules.remove(referenceKey);
        visitedRules.add(referenceKey);
    }

    private void validateScriptFunctionReferences(String script, String modelJson,
                                                 Map<String, ArtifactDependency> dependencies,
                                                 List<RuleValidationIssue> issues) {
        if (script == null || script.isBlank()) return;
        Object model;
        try {
            model = JSON.parse(modelJson);
        } catch (RuntimeException invalid) {
            // 结构化引用阶段已记录模型 JSON 错误。
            return;
        }
        Set<String> boundFunctions = new LinkedHashSet<>();
        for (OperandDependencyCollector.Reference reference : OperandDependencyCollector.collectReferences(model)) {
            if (!"FUNCTION".equals(normalize(reference.getRefType())) || reference.getRefId() == null) continue;
            ArtifactDependency dependency = dependencies.get("FUNCTION:" + reference.getRefId());
            if (dependency != null) {
                String code = JSON.parseObject(new String(dependency.getContent(), StandardCharsets.UTF_8))
                        .getString("funcCode");
                if (code != null) boundFunctions.add(code);
            }
        }
        Set<String> functions;
        try {
            functions = qlExpressEngine.getRunner().getOutFunctions(script);
        } catch (RuntimeException error) {
            issues.add(RuleValidationIssue.error("INVALID_COMPILED_SCRIPT", "compiledScript",
                    error.getMessage() == null ? "编译脚本无法解析" : error.getMessage()));
            return;
        }
        for (String code : functions) {
            if (code == null || code.isBlank() || builtinFunction(code) || boundFunctions.contains(code)) continue;
            issues.add(RuleValidationIssue.error("FUNCTION_NOT_BOUND", "compiledScript." + code,
                    "QL 脚本函数缺少稳定 ID 绑定: " + code)
                    .withTitle("脚本函数尚未绑定")
                    .withNextAction("从函数选择器选择对应函数，保存并重新编译后提交校验"));
        }
    }

    private static boolean builtinFunction(String code) {
        return RUNTIME_FUNCTIONS.contains(code) || BUILTIN_ENGINE.getRunner().getFunction(code) != null;
    }

    private void collectStructuredReferences(String modelJson, Long projectId,
                                             Map<String, ArtifactDependency> dependencies,
                                             List<RuleValidationIssue> issues,
                                             Set<String> visitingRules, Set<String> visitedRules) {
        Object root;
        try {
            root = JSON.parse(modelJson);
        } catch (RuntimeException e) {
            issues.add(RuleValidationIssue.error("INVALID_MODEL_JSON", "$", "规则模型 JSON 无法解析"));
            return;
        }
        for (OperandDependencyCollector.Reference reference
                : OperandDependencyCollector.collectReferences(root)) {
            String type = normalize(reference.getRefType());
            if (reference.getVersionId() != null) {
                try {
                    var call = new com.hengshucredit.rule.core.engine.ResourceVersionCall(type, reference.getRefId(), reference.getVersionId(), "", List.of(), null, null, reference.getVersionSource());
                    JSONObject snapshot = resourceVersions.snapshot(call, projectId);
                    requirePythonDependency(PythonArtifactModels.fixed(snapshot));
                    byte[] bytes = CanonicalJson.writeBytes(snapshot);
                    String key = "RESOURCE_VERSION:" + call.bindingKey();
                    ArtifactDependency previous = dependencies.putIfAbsent(key, new ArtifactDependency(key, "RESOURCE_VERSION", reference.getRefId(), snapshot.getInteger("version"),
                            "resources/versions/" + type + "-" + reference.getRefId() + "-" + call.versionToken().replace(':', '-') + ".json",
                            "application/json", "EMBEDDED", Sha256Digests.bytes(bytes), bytes, Map.of("versionId", reference.getVersionId())));
                    if (previous == null && ("VARIABLE".equals(type) || "CONSTANT".equals(type))) {
                        RuleVariable variable = snapshot.getJSONObject("payload").toJavaObject(RuleVariable.class);
                        if ("DERIVED".equals(variable.getVarSource())) collectStructuredReferences(variable.getSourceConfig(), projectId,
                                dependencies, issues, visitingRules, visitedRules);
                        if (externalSource(variable.getVarSource())) addExternalSourceBindings(variable, type, reference.getPath(), dependencies, issues);
                    }
                } catch (RuntimeException error) {
                    issues.add(RuleValidationIssue.error("RESOURCE_VERSION_INVALID", reference.getPath(), error.getMessage()));
                }
                continue;
            }
            if ("FUNCTION".equals(type)) {
                if (reference.getRefId() == null) {
                    if (reference.getDisplayCode() == null || reference.getDisplayCode().isBlank()) {
                        issues.add(RuleValidationIssue.error("MISSING_FUNCTION_ID", reference.getPath(),
                                "函数引用既无 functionId 也无内置函数编码"));
                    } else if (builtinFunction(reference.getDisplayCode())) {
                        addBuiltinFunctionRequirement(reference.getDisplayCode(), dependencies);
                    } else {
                        issues.add(RuleValidationIssue.error("MISSING_FUNCTION_ID", reference.getPath(),
                                "自定义函数引用缺少 functionId，请从函数选择器重新选择"));
                    }
                } else {
                    addFunction(reference.getRefId(), projectId, reference.getPath(), dependencies, issues);
                }
            } else if ("RULE".equals(type)) {
                if (reference.getRefId() == null) {
                    issues.add(RuleValidationIssue.error("MISSING_RULE_ID", reference.getPath(),
                            "规则调用缺少 ruleId，禁止通过规则编码关联"));
                } else {
                    boolean fixed = "FIXED".equals(reference.getVersionMode());
                    if (fixed && reference.getVersionBindingId() == null) {
                        issues.add(RuleValidationIssue.error("RULE_VERSION_MISSING", reference.getPath(), "指定版本缺少绑定 ID")); continue;
                    }
                    RuleDefinition target = loadDefinition(reference.getRefId());
                    if (target != null && !available(target.getScope(), target.getProjectId(), projectId)) {
                        issues.add(RuleValidationIssue.error("RULE_SCOPE_MISMATCH", reference.getPath(), "被调用规则不在当前项目范围内")); continue;
                    }
                    int issueStart = issues.size();
                    collectDefinition(reference.getRefId(), null, null, true, fixed ? reference.getVersionBindingId() : null, dependencies, issues,
                            visitingRules, visitedRules);
                    // 子规则内部的路径属于子规则。主规则的设计器只能定位到本次调用所在位置。
                    for (int i = issueStart; i < issues.size(); i++) {
                        RuleValidationIssue issue = issues.get(i);
                        if (!issue.getDetails().containsKey("dependencyRuleId")) {
                            issue.withSafeDetail("dependencyRuleId", reference.getRefId());
                            issue.withSafeDetail("dependencyPath", java.util.Objects.toString(issue.getPath(), "$"));
                        }
                        issue.setPath(reference.getPath());
                    }
                }
            } else {
                collectFieldReference(type, reference.getRefId(), projectId,
                        reference.getPath(), dependencies, issues);
            }
        }
    }

    private void collectFieldReference(String rawType, Long refId, Long projectId, String path,
                                       Map<String, ArtifactDependency> dependencies,
                                       List<RuleValidationIssue> issues) {
        String type = normalize(rawType);
        if (type == null || refId == null) {
            issues.add(RuleValidationIssue.error("MISSING_REFERENCE_ID", path,
                    "引用缺少 refType 或 refId，禁止通过 code/label 解析"));
            return;
        }
        switch (type) {
            case "VARIABLE", "CONSTANT" -> addVariable(type, refId, projectId, path, dependencies, issues);
            case "MODEL" -> addModel(refId, projectId, path, dependencies, issues);
            case "MODEL_OUTPUT" -> addModelOutput(refId, projectId, path, dependencies, issues);
            case "DATA_OBJECT" -> addDataObjectField(refId, projectId, path, dependencies, issues);
            case "DATA_OBJECT_ROOT" -> addDataObjectRoot(refId, projectId, path, dependencies, issues);
            case "EXTERNAL_API" -> addDirectExternalApi(refId, projectId, path, dependencies, issues);
            case "LIST_LIBRARY" -> addDirectList(refId, projectId, path, dependencies, issues);
            default -> issues.add(RuleValidationIssue.error("UNSUPPORTED_REFERENCE_TYPE", path,
                    type, refId, "不支持的引用类型: " + type));
        }
    }

    private void addDirectExternalApi(Long apiId, Long projectId, String path,
                                      Map<String, ArtifactDependency> dependencies,
                                      List<RuleValidationIssue> issues) {
        var api = apiConfigMapper == null ? null : apiConfigMapper.selectById(apiId);
        if (api == null || !active(api.getStatus())) {
            issues.add(RuleValidationIssue.error("DEPENDENCY_NOT_FOUND", path, "EXTERNAL_API", apiId,
                    "外数 API 不存在或已停用"));
            return;
        }
        if (api.getDatasourceId() == null) {
            issues.add(RuleValidationIssue.error("EXTERNAL_BINDING_SOURCE_ID_MISSING", path,
                    "外数 API 缺少数据源绑定"));
            return;
        }
        Map<String, Object> binding = new LinkedHashMap<>();
        binding.put("sourceComponentId", "EXTERNAL_API:" + apiId);
        binding.put("sourceType", "EXTERNAL_API");
        binding.put("sourceResourceId", apiId);
        binding.put("targetResourceType", "EXTERNAL_API");
        addSourceIdentity("EXTERNAL_API", apiId, binding);
        boolean added = addJsonDependency("BINDING:EXTERNAL_API:" + apiId, "BINDING", apiId, null,
                "bindings/resources/external_api/" + apiId + ".json", "EXPLICIT_BINDING", binding, dependencies);
        if (added && api.getExecutionConfig() != null) collectStructuredReferences(api.getExecutionConfig(), projectId,
                dependencies, issues, new LinkedHashSet<>(), new LinkedHashSet<>());
    }

    private void addDirectList(Long listId, Long projectId, String path,
                              Map<String, ArtifactDependency> dependencies, List<RuleValidationIssue> issues) {
        var library = listLibraryMapper == null ? null : listLibraryMapper.selectById(listId);
        if (library == null || !active(library.getStatus()) || !available(library.getScope(), library.getProjectId(), projectId)) {
            issues.add(RuleValidationIssue.error("DEPENDENCY_NOT_FOUND", path, "LIST_LIBRARY", listId, "名单不存在、已停用或不属于当前项目"));
            return;
        }
        Map<String, Object> binding = new LinkedHashMap<>();
        binding.put("sourceComponentId", "LIST_LIBRARY:" + listId);
        binding.put("sourceType", "LIST_LIBRARY"); binding.put("sourceResourceId", listId);
        binding.put("targetResourceType", "LIST_LIBRARY");
        addSourceIdentity("LIST_LIBRARY", listId, binding);
        addJsonDependency("BINDING:LIST_LIBRARY:" + listId, "BINDING", listId, null,
                "bindings/resources/list_library/" + listId + ".json", "EXPLICIT_BINDING", binding, dependencies);
    }

    private void addVariable(String refType, Long variableId, Long projectId, String path,
                             Map<String, ArtifactDependency> dependencies,
                             List<RuleValidationIssue> issues) {
        RuleVariable variable = loadVariable(variableId);
        if (variable == null) {
            issues.add(RuleValidationIssue.error("DEPENDENCY_NOT_FOUND", path, refType, variableId,
                    "变量或常量不存在"));
            return;
        }
        if (!active(variable.getStatus()) || !available(variable.getScope(), variable.getProjectId(), projectId)) {
            issues.add(RuleValidationIssue.error("INACTIVE_DEPENDENCY", path, refType, variableId,
                    "变量或常量已停用或不属于当前项目"));
            return;
        }
        String actualType = "CONSTANT".equals(variable.getVarSource()) ? "CONSTANT" : "VARIABLE";
        if (!actualType.equals(refType)) {
            issues.add(RuleValidationIssue.error("REFERENCE_TYPE_MISMATCH", path, refType, variableId,
                    "引用类型与资源类型不一致"));
            return;
        }
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("id", variable.getId());
        snapshot.put("projectId", variable.getProjectId());
        snapshot.put("scope", variable.getScope());
        snapshot.put("varCode", variable.getVarCode());
        snapshot.put("varLabel", variable.getVarLabel());
        snapshot.put("scriptName", variable.getScriptName());
        snapshot.put("varType", variable.getVarType());
        snapshot.put("varSource", variable.getVarSource());
        snapshot.put("sourceConfig", variable.getSourceConfig());
        snapshot.put("recordResult", variable.getRecordResult());
        snapshot.put("defaultValue", variable.getDefaultValue());
        snapshot.put("valueRange", variable.getValueRange());
        snapshot.put("exampleValue", variable.getExampleValue());
        snapshot.put("description", variable.getDescription());
        snapshot.put("sortOrder", variable.getSortOrder());
        snapshot.put("status", variable.getStatus());
        if (!addJsonDependency(actualType + ":" + variableId, actualType, variableId, null,
                "variables/" + variableId + ".json", "EMBEDDED", snapshot, dependencies)) return;
        if ("DERIVED".equals(variable.getVarSource())) {
            collectStructuredReferences(variable.getSourceConfig(), projectId, dependencies,
                    issues, new LinkedHashSet<>(), new LinkedHashSet<>());
        }
        if (externalSource(variable.getVarSource())) {
            addExternalSourceBindings(variable, actualType, path, dependencies, issues);
        }
    }

    private void addExternalSourceBindings(RuleVariable variable, String actualType, String path,
                                           Map<String, ArtifactDependency> dependencies,
                                           List<RuleValidationIssue> issues) {
        JSONObject config;
        try {
            config = variable.getSourceConfig() == null || variable.getSourceConfig().isBlank()
                    ? new JSONObject() : JSON.parseObject(variable.getSourceConfig());
        } catch (RuntimeException error) {
            issues.add(RuleValidationIssue.error("INVALID_SOURCE_CONFIG", path,
                    actualType, variable.getId(), "外部变量 sourceConfig 不是有效 JSON"));
            return;
        }
        String source = variable.getVarSource().toUpperCase(Locale.ROOT);
        if ("API".equals(source) || "EXTERNAL".equals(source)) {
            addExternalBinding(variable, actualType, "EXTERNAL_API", config.getLong("apiConfigId"),
                    path, dependencies, issues);
            collectStructuredReferences(JSON.toJSONString(config.get("requestOverrides")), variable.getProjectId(), dependencies,
                    issues, new LinkedHashSet<>(), new LinkedHashSet<>());
            collectStructuredReferences(JSON.toJSONString(config.get("inputOverrides")), variable.getProjectId(), dependencies,
                    issues, new LinkedHashSet<>(), new LinkedHashSet<>());
            if (apiConfigMapper != null && config.getLong("apiConfigId") != null) {
                var api = apiConfigMapper.selectById(config.getLong("apiConfigId"));
                if (api != null && api.getExecutionConfig() != null) collectStructuredReferences(api.getExecutionConfig(), variable.getProjectId(), dependencies,
                        issues, new LinkedHashSet<>(), new LinkedHashSet<>());
            }
        } else if ("DB".equals(source) || "DATABASE".equals(source)) {
            addExternalBinding(variable, actualType, "DB_DATASOURCE",
                    config.containsKey("dbDatasourceId") ? config.getLong("dbDatasourceId") : config.getLong("datasourceId"),
                    path, dependencies, issues);
            JSONArray params = config.getJSONArray("params");
            if (params != null) {
                for (int index = 0; index < params.size(); index++) {
                    if (params.get(index) instanceof JSONObject operand && "REFERENCE".equals(operand.getString("kind"))) {
                        collectFieldReference(operand.getString("refType"), operand.getLong("refId"),
                                variable.getProjectId(), path + ".params[" + index + "]", dependencies, issues);
                    }
                }
            }
        } else if ("SFTP".equals(source)) {
            if (!Boolean.TRUE.equals(config.get("engineSftp"))) {
                addExternalBinding(variable, actualType, "SFTP", config.getLong("sftpDatasourceId"), path, dependencies, issues);
            }
            collectStructuredReferences(JSON.toJSONString(config.get("remotePath")), variable.getProjectId(),
                    dependencies, issues, new LinkedHashSet<>(), new LinkedHashSet<>());
        } else if ("LIST".equals(source)) {
            collectStructuredReferences(JSON.toJSONString(config.get("queryOperands")),
                    variable.getProjectId(), dependencies, issues, new LinkedHashSet<>(), new LinkedHashSet<>());
            JSONArray ids = config.getJSONArray("listIds");
            if (ids == null || ids.isEmpty()) {
                addExternalBinding(variable, actualType, "LIST_LIBRARY", null,
                        path, dependencies, issues);
                return;
            }
            for (int index = 0; index < ids.size(); index++) {
                addExternalBinding(variable, actualType, "LIST_LIBRARY", ids.getLong(index),
                        path + ".listIds[" + index + "]", dependencies, issues);
            }
        }
    }

    private void addExternalBinding(RuleVariable variable, String actualType,
                                    String targetResourceType, Long sourceResourceId, String path,
                                    Map<String, ArtifactDependency> dependencies,
                                    List<RuleValidationIssue> issues) {
        if (sourceResourceId == null) {
            issues.add(RuleValidationIssue.error("EXTERNAL_BINDING_SOURCE_ID_MISSING", path,
                    actualType, variable.getId(), "外部变量缺少可绑定的源资源 ID"));
            return;
        }
        Map<String, Object> binding = new LinkedHashMap<>();
        binding.put("sourceComponentId", actualType + ":" + variable.getId());
        binding.put("sourceType", variable.getVarSource());
        binding.put("sourceResourceId", sourceResourceId);
        binding.put("targetResourceType", targetResourceType);
        addSourceIdentity(targetResourceType, sourceResourceId, binding);
        String componentId = "BINDING:" + targetResourceType + ":" + sourceResourceId;
        addJsonDependency(componentId, "BINDING", sourceResourceId, null,
                "bindings/resources/" + targetResourceType.toLowerCase(Locale.ROOT)
                        + "/" + sourceResourceId + ".json",
                "EXPLICIT_BINDING", binding, dependencies);
    }

    private void addSourceIdentity(String targetResourceType, Long resourceId,
                                   Map<String, Object> binding) {
        if (resourceId == null) return;
        Object code = null;
        Object name = null;
        if ("EXTERNAL_API".equals(targetResourceType) && apiConfigMapper != null) {
            var api = apiConfigMapper.selectById(resourceId);
            if (api != null) { code = api.getApiCode(); name = api.getApiName(); }
        } else if ("DB_DATASOURCE".equals(targetResourceType) && dbDatasourceMapper != null) {
            var datasource = dbDatasourceMapper.selectById(resourceId);
            if (datasource != null) { code = datasource.getDatasourceCode(); name = datasource.getDatasourceName(); }
        } else if ("SFTP".equals(targetResourceType) && sftpDatasourceMapper != null) {
            var datasource = sftpDatasourceMapper.selectById(resourceId);
            if (datasource != null) { code = datasource.getDatasourceCode(); name = datasource.getDatasourceName(); }
        } else if ("LIST_LIBRARY".equals(targetResourceType) && listLibraryMapper != null) {
            var list = listLibraryMapper.selectById(resourceId);
            if (list != null) { code = list.getListCode(); name = list.getListName(); }
        }
        if (code != null) binding.put("sourceResourceCode", code);
        if (name != null) binding.put("sourceResourceName", name);
    }

    private void addModelOutput(Long outputFieldId, Long projectId, String path,
                                Map<String, ArtifactDependency> dependencies,
                                List<RuleValidationIssue> issues) {
        RuleModelOutputField output = loadModelOutputField(outputFieldId);
        if (output == null || output.getModelId() == null) {
            issues.add(RuleValidationIssue.error("DEPENDENCY_NOT_FOUND", path,
                    "MODEL_OUTPUT", outputFieldId, "模型输出字段不存在"));
            return;
        }
        addModel(output.getModelId(), projectId, path, dependencies, issues);
    }

    private void addModel(Long modelId, Long projectId, String path,
                          Map<String, ArtifactDependency> dependencies,
                          List<RuleValidationIssue> issues) {
        RuleModel model = loadModel(modelId);
        if (model == null) {
            issues.add(RuleValidationIssue.error("DEPENDENCY_NOT_FOUND", path, "MODEL", modelId,
                    "模型不存在"));
            return;
        }
        if (!active(model.getStatus()) || !available(model.getScope(), model.getProjectId(), projectId)) {
            issues.add(RuleValidationIssue.error("INACTIVE_DEPENDENCY", path, "MODEL", modelId,
                    "模型已停用或不属于当前项目"));
            return;
        }
        Integer version = model.getPublishedVersion();
        if (version == null || version <= 0) {
            issues.add(RuleValidationIssue.error("MODEL_VERSION_MISSING", path, "MODEL", modelId,
                    "模型尚未发布，请先发布上游模型"));
            return;
        }
        ArtifactDependency existing = dependencies.values().stream()
                .filter(item -> "MODEL".equals(item.getResourceType()) && modelId.equals(item.getResourceId())).findFirst().orElse(null);
        if (existing != null) {
            if (!version.equals(existing.getVersion())) {
                issues.add(RuleValidationIssue.error("MODEL_VERSION_CONFLICT", path, "MODEL", modelId,
                        "同一模型依赖出现不同版本: " + modelId));
            }
            return;
        }
        RuleModelVersion snapshot = loadModelVersion(modelId, version);
        if (snapshot == null) {
            issues.add(RuleValidationIssue.error("MODEL_VERSION_MISSING", path, "MODEL", modelId,
                    "模型版本快照不存在: " + version));
            return;
        }
        if (snapshot.getStatus() != null && !active(snapshot.getStatus())) {
            issues.add(RuleValidationIssue.error("INACTIVE_DEPENDENCY", path, "MODEL", modelId,
                    "模型版本已停用: " + version));
            return;
        }
        if (snapshot.getExecutionSnapshotJson() != null && !snapshot.getExecutionSnapshotJson().isBlank()) {
            addFrozenModelVersion(snapshot, path, dependencies, issues);
            return;
        }
        if (com.hengshucredit.rule.server.model.ModelFileFormat.PYTHON.equals(snapshot.getModelFormat())) {
            issues.add(RuleValidationIssue.error("MODEL_VERSION_SNAPSHOT_INVALID", path, "MODEL", modelId, "Python 模型必须有完整的冻结版本"));
            return;
        }
        String stored = snapshot.getModelContent() == null ? model.getModelContent() : snapshot.getModelContent();
        byte[] content = modelFiles == null ? decodeModelContent(stored) : ModelFileStore.bytes(modelFiles,
                model.getProjectId(), firstText(snapshot.getModelFileName(), model.getModelFileName(), null),
                firstText(snapshot.getModelFormat(), model.getModelFormat(), null), stored, snapshot.getModelDigest());
        String digest = validDigest(snapshot.getModelDigest()) ? snapshot.getModelDigest()
                : validDigest(model.getModelDigest()) ? model.getModelDigest() : Sha256Digests.bytes(content);
        String format = firstText(snapshot.getModelFormat(), model.getModelFormat(), "MODEL");
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("modelFormat", format);
        metadata.put("inputSchemaJson", firstText(snapshot.getInputSchemaJson(), model.getInputSchemaJson(), null));
        metadata.put("outputSchemaJson", firstText(snapshot.getOutputSchemaJson(), model.getOutputSchemaJson(), null));
        metadata.put("runtimeConstraintsJson", firstText(snapshot.getRuntimeConstraintsJson(),
                model.getRuntimeConstraintsJson(), null));
        Map<String, Object> modelSnapshot = new LinkedHashMap<>();
        modelSnapshot.put("id", model.getId());
        modelSnapshot.put("projectId", model.getProjectId());
        modelSnapshot.put("scope", model.getScope());
        modelSnapshot.put("modelCode", model.getModelCode());
        modelSnapshot.put("modelName", model.getModelName());
        modelSnapshot.put("modelType", model.getModelType());
        modelSnapshot.put("modelFormat", format);
        modelSnapshot.put("modelFileName", firstText(snapshot.getModelFileName(), model.getModelFileName(), null));
        modelSnapshot.put("modelFileSize", snapshot.getModelFileSize() == null
                ? model.getModelFileSize() : snapshot.getModelFileSize());
        modelSnapshot.put("modelDigest", digest);
        modelSnapshot.put("modelConfig", firstText(snapshot.getModelConfig(), model.getModelConfig(), null));
        modelSnapshot.put("inputSchemaJson", firstText(snapshot.getInputSchemaJson(), model.getInputSchemaJson(), null));
        modelSnapshot.put("outputSchemaJson", firstText(snapshot.getOutputSchemaJson(), model.getOutputSchemaJson(), null));
        modelSnapshot.put("validationReportJson", firstText(snapshot.getValidationReportJson(), model.getValidationReportJson(), null));
        modelSnapshot.put("runtimeConstraintsJson", firstText(snapshot.getRuntimeConstraintsJson(), model.getRuntimeConstraintsJson(), null));
        modelSnapshot.put("executionTimeoutMs", model.getExecutionTimeoutMs());
        modelSnapshot.put("currentVersion", version);
        modelSnapshot.put("status", 1);
        metadata.put("model", modelSnapshot);
        List<RuleModelInputField> modelInputs = loadModelInputFields(modelId);
        List<RuleModelOutputField> modelOutputs = loadModelOutputFields(modelId);
        metadata.put("inputFields", beanMaps(modelInputs));
        metadata.put("outputFields", beanMaps(modelOutputs));
        ArtifactDependency dependency = new ArtifactDependency("MODEL:" + modelId + ":" + version,
                "MODEL", modelId, version,
                "models/" + modelId + "/" + version + "." + format.toLowerCase(Locale.ROOT),
                "application/octet-stream", "EMBEDDED", digest, content, metadata);
        dependencies.putIfAbsent(dependency.getComponentId(), dependency);
        for (RuleModelInputField field : modelInputs) {
            if (field.getVarId() != null) collectFieldReference(field.getRefType(), field.getVarId(), projectId,
                    path + ".input." + field.getFieldName(), dependencies, issues);
            collectModelOperand(field.getSourceOperand(), projectId, dependencies, issues);
            collectModelOperand(field.getDefaultOperand(), projectId, dependencies, issues);
        }
        for (RuleModelOutputField field : modelOutputs) {
            if (field.getVarId() != null) collectFieldReference(field.getRefType(), field.getVarId(), projectId,
                    path + ".output." + field.getFieldName(), dependencies, issues);
            collectModelOperand(field.getTargetOperand(), projectId, dependencies, issues);
            collectModelOperand(field.getTransformOperand(), projectId, dependencies, issues);
        }
    }

    /** 完整模型版本自身已经封装闭包；不能重新收集它的当前字段或当前上游配置。 */
    private void addFrozenModelVersion(RuleModelVersion version, String path,
            Map<String, ArtifactDependency> dependencies, List<RuleValidationIssue> issues) {
        try {
            Map<String, Object> snapshot = ModelFileStore.checkedSnapshot(modelFiles, version.getExecutionSnapshotJson(), version.getExecutionSnapshotDigest());
            if (!(snapshot.get("model") instanceof Map<?, ?> model)
                    || !String.valueOf(version.getModelId()).equals(String.valueOf(model.get("id")))
                    || !String.valueOf(version.getVersion()).equals(String.valueOf(model.get("currentVersion")))) {
                throw new IllegalArgumentException("模型版本快照归属不匹配");
            }
            if (snapshot.get("unavailableReasons") instanceof List<?> reasons && !reasons.isEmpty()) {
                throw new IllegalArgumentException("模型版本依赖未完整冻结: " + reasons);
            }
            var codec = new DecisionArtifactPackageCodec();
            var decoded = codec.decodeCatalog(ModelFileStore.snapshotBytes(modelFiles, snapshot));
            if (!decoded.getArtifactDigest().equals(snapshot.get("artifactDigest"))
                    || !decoded.getPackageDigest().equals(snapshot.get("packageDigest"))) {
                throw new IllegalArgumentException("模型版本制品摘要不匹配");
            }
            ModelApiBindingComponent.verifyModelClosure(decoded.getArtifactPackage());
            for (DecisionArtifactPackage.Component component : decoded.getArtifactPackage().getComponents().values()) {
                requirePythonDependency(PythonArtifactModels.component(component));
                Map<String, Object> metadata = new LinkedHashMap<>(component.getMetadata());
                String type = String.valueOf(metadata.get("resourceType"));
                String key = String.valueOf(metadata.get("componentId"));
                Long id = metadata.get("resourceId") == null ? null : Long.valueOf(String.valueOf(metadata.get("resourceId")));
                Integer number = metadata.get("version") == null ? null : Integer.valueOf(String.valueOf(metadata.get("version")));
                if ("MODEL".equals(type)) {
                    if (version.getModelId().equals(id)) metadata.put("configurationDigest", version.getExecutionSnapshotDigest());
                    if (dependencies.values().stream().anyMatch(item -> "MODEL".equals(item.getResourceType())
                            && java.util.Objects.equals(id, item.getResourceId()) && !key.equals(item.getComponentId()))) {
                        throw new IllegalArgumentException("同一模型依赖出现不同版本: " + id);
                    }
                }
                ArtifactDependency frozen = ArtifactDependency.frozen(key, type, id, number,
                        String.valueOf(metadata.get("embeddingMode")), component, metadata,
                        "MODEL".equals(type) ? () -> codec.readVerifiedModel(ModelFileStore.snapshotBytes(modelFiles, snapshot), component)
                                : component::immutableContent,
                        "MODEL".equals(type) ? sink -> codec.writeVerifiedModel(ModelFileStore.snapshotBytes(modelFiles, snapshot), component, sink)
                                : null);
                mergeDependency(frozen, dependencies);
            }
        } catch (RuntimeException error) {
            issues.add(RuleValidationIssue.error("MODEL_VERSION_SNAPSHOT_INVALID", path, "MODEL", version.getModelId(), error.getMessage()));
        }
    }

    private void requirePythonDependency(RuleModel model) {
        if (model == null) return;
        if (modelService == null) throw new IllegalArgumentException("Python Runtime 未配置");
        modelService.verifyPythonReady(model);
    }

    private void collectModelOperand(String json, Long projectId, Map<String, ArtifactDependency> dependencies,
                                      List<RuleValidationIssue> issues) {
        if (json == null || json.isBlank()) return;
        collectStructuredReferences(json, projectId, dependencies, issues, new LinkedHashSet<>(), new LinkedHashSet<>());
    }

    private void addFunction(Long functionId, Long projectId, String path,
                             Map<String, ArtifactDependency> dependencies,
                             List<RuleValidationIssue> issues) {
        addFunction(functionId, projectId, path, dependencies, issues, new LinkedHashSet<>());
    }

    private void addFunction(Long functionId, Long projectId, String path,
                             Map<String, ArtifactDependency> dependencies,
                             List<RuleValidationIssue> issues,
                             Set<Long> visitingFunctions) {
        if (!visitingFunctions.add(functionId)) {
            issues.add(RuleValidationIssue.error("FUNCTION_SCRIPT_CYCLE", path, "函数脚本存在循环依赖: FUNCTION:" + functionId));
            return;
        }
        RuleFunction function = loadFunction(functionId);
        if (function == null) {
            issues.add(RuleValidationIssue.error("DEPENDENCY_NOT_FOUND", path, "FUNCTION", functionId,
                    "函数不存在"));
            visitingFunctions.remove(functionId);
            return;
        }
        if (!active(function.getStatus()) || !available(function.getScope(), function.getProjectId(), projectId)) {
            issues.add(RuleValidationIssue.error("INACTIVE_DEPENDENCY", path, "FUNCTION", functionId,
                    "函数已停用或不属于当前项目"));
            visitingFunctions.remove(functionId);
            return;
        }
        String implType = firstText(function.getImplType(), null, "SCRIPT").toUpperCase(Locale.ROOT);
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("id", function.getId());
        snapshot.put("projectId", function.getProjectId());
        snapshot.put("scope", function.getScope());
        snapshot.put("funcCode", function.getFuncCode());
        snapshot.put("funcName", function.getFuncName());
        snapshot.put("paramsJson", function.getParamsJson());
        snapshot.put("returnType", function.getReturnType());
        snapshot.put("implType", implType);
        snapshot.put("status", function.getStatus());
        String mode;
        if ("SCRIPT".equals(implType)) {
            snapshot.put("implScript", function.getImplScript());
            mode = "EMBEDDED";
        } else {
            snapshot.put("implClass", function.getImplClass());
            snapshot.put("implMethod", function.getImplMethod());
            snapshot.put("implBeanName", function.getImplBeanName());
            mode = "RUNTIME_REQUIREMENT";
        }
        addJsonDependency("FUNCTION:" + functionId, "FUNCTION", functionId, null,
                "functions/" + functionId + ".json", mode, snapshot, dependencies);
        if ("SCRIPT".equals(implType) && function.getImplScript() != null
                && !function.getImplScript().isBlank()) {
            Set<String> calls;
            try {
                calls = qlExpressEngine.getRunner().getOutFunctions(function.getImplScript());
            } catch (RuntimeException error) {
                issues.add(RuleValidationIssue.error("FUNCTION_SCRIPT_INVALID", path + ".implScript",
                        error.getMessage() == null ? "函数脚本无法解析" : error.getMessage()));
                visitingFunctions.remove(functionId);
                return;
            }
            for (String code : calls) {
                if (code == null || code.isBlank() || builtinFunction(code)) continue;
                List<RuleFunction> candidates = loadFunctionsByCode(code, projectId);
                if (candidates.isEmpty()) {
                    issues.add(RuleValidationIssue.error("FUNCTION_DEPENDENCY_NOT_FOUND",
                            path + ".implScript." + code, "函数脚本引用不存在: " + code));
                } else if (candidates.size() > 1) {
                    issues.add(RuleValidationIssue.error("FUNCTION_DEPENDENCY_AMBIGUOUS",
                            path + ".implScript." + code, "函数脚本引用存在多个可用函数: " + code));
                } else {
                    addFunction(candidates.get(0).getId(), projectId,
                            path + ".implScript." + code, dependencies, issues, visitingFunctions);
                }
            }
        }
        visitingFunctions.remove(functionId);
    }

    protected List<RuleFunction> loadFunctionsByCode(String code, Long projectId) {
        List<RuleFunction> candidates = functionMapper.selectList(new LambdaQueryWrapper<RuleFunction>()
                .eq(RuleFunction::getFuncCode, code)
                .eq(RuleFunction::getStatus, 1));
        List<RuleFunction> projectFunctions = candidates.stream()
                .filter(function -> RuleFunctionService.SCOPE_PROJECT.equals(function.getScope())
                        && projectId != null && projectId.equals(function.getProjectId()))
                .toList();
        if (!projectFunctions.isEmpty()) return projectFunctions;
        return candidates.stream().filter(function -> RuleFunctionService.SCOPE_GLOBAL.equals(function.getScope())).toList();
    }

    private void addBuiltinFunctionRequirement(String functionCode,
                                               Map<String, ArtifactDependency> dependencies) {
        Map<String, Object> snapshot = Map.of("functionCode", functionCode, "builtin", true);
        addJsonDependency("BUILTIN_FUNCTION:" + functionCode, "BUILTIN_FUNCTION", null, null,
                "runtime/builtin-functions/" + Sha256Digests.text(functionCode) + ".json",
                "RUNTIME_REQUIREMENT", snapshot, dependencies);
    }

    private void addDataObjectRoot(Long objectId, Long projectId, String path,
                                   Map<String, ArtifactDependency> dependencies, List<RuleValidationIssue> issues) {
        RuleDataObject object = loadDataObject(objectId);
        if (object == null || !active(object.getStatus()) || !available(object.getScope(), object.getProjectId(), projectId)) {
            issues.add(RuleValidationIssue.error("DEPENDENCY_NOT_FOUND", path, "DATA_OBJECT_ROOT", objectId, "数据对象不存在、已停用或不属于当前项目"));
            return;
        }
        if (!addJsonDependency("DATA_OBJECT_ROOT:" + objectId, "DATA_OBJECT_ROOT", objectId, null,
                "data-objects/" + objectId + ".json", "EMBEDDED", JSON.parseObject(JSON.toJSONString(object)), dependencies)) return;
        Map<String, Object> binding = new LinkedHashMap<>();
        binding.put("sourceComponentId", "DATA_OBJECT_ROOT:" + objectId); binding.put("sourceType", object.getSourceType());
        binding.put("sourceObjectId", objectId); binding.put("targetResourceType", "DATA_OBJECT_ROOT");
        addJsonDependency("BINDING:DATA_OBJECT:" + objectId, "BINDING", objectId, null,
                "bindings/data-objects/" + objectId + ".json", "EXPLICIT_BINDING", binding, dependencies);
        for (RuleDataObjectField field : loadDataObjectFields(objectId)) {
            addDataObjectField(field.getId(), projectId, path, dependencies, issues);
        }
        if ("API".equals(object.getSourceType())) {
            RuleVariable source = new RuleVariable(); source.setId(objectId); source.setProjectId(projectId);
            source.setVarSource("API"); source.setSourceConfig(object.getSourceContent());
            addExternalSourceBindings(source, "DATA_OBJECT_ROOT", path, dependencies, issues);
        }
    }

    protected List<RuleDataObjectField> loadDataObjectFields(Long objectId) {
        return dataObjectFieldMapper.selectList(new LambdaQueryWrapper<RuleDataObjectField>()
                .eq(RuleDataObjectField::getObjectId, objectId).eq(RuleDataObjectField::getStatus, 1));
    }

    private void addDataObjectField(Long fieldId, Long projectId, String path,
                                    Map<String, ArtifactDependency> dependencies,
                                    List<RuleValidationIssue> issues) {
        addDataObjectField(fieldId, projectId, path, dependencies, issues, new LinkedHashSet<>());
    }

    private void addDataObjectField(Long fieldId, Long projectId, String path,
                                    Map<String, ArtifactDependency> dependencies,
                                    List<RuleValidationIssue> issues, Set<Long> ancestors) {
        if (!ancestors.add(fieldId)) {
            issues.add(RuleValidationIssue.error("DATA_OBJECT_PARENT_CYCLE", path, "数据对象父级字段存在循环"));
            return;
        }
        RuleDataObjectField field = loadDataObjectField(fieldId);
        if (field == null) {
            issues.add(RuleValidationIssue.error("DEPENDENCY_NOT_FOUND", path,
                    "DATA_OBJECT", fieldId, "数据对象字段不存在"));
            return;
        }
        if (!active(field.getStatus()) || !available(field.getScope(), field.getProjectId(), projectId)) {
            issues.add(RuleValidationIssue.error("INACTIVE_DEPENDENCY", path,
                    "DATA_OBJECT", fieldId, "数据对象字段已停用或不属于当前项目"));
            return;
        }
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("id", field.getId());
        snapshot.put("objectId", field.getObjectId());
        snapshot.put("varCode", field.getVarCode());
        snapshot.put("scriptName", field.getScriptName());
        snapshot.put("varType", field.getVarType());
        snapshot.put("sourcePath", field.getSourcePath());
        snapshot.put("sourceConfig", field.getSourceConfig());
        snapshot.put("genericType", field.getGenericType());
        snapshot.put("refObjectId", field.getRefObjectId());
        snapshot.put("refVariableId", field.getRefVariableId());
        snapshot.put("referenceMode", field.getReferenceMode());
        snapshot.put("parentFieldId", field.getParentFieldId());
        snapshot.put("recordResult", field.getRecordResult());
        RuleDataObject owner = field.getObjectId() == null ? null : loadDataObject(field.getObjectId());
        snapshot.put("lazyReference", owner != null && Boolean.TRUE.equals(owner.getLazyLoadReferences()));
        snapshot.put("objectSourceType", owner == null ? null : owner.getSourceType());
        snapshot.put("objectSourceContent", owner == null ? null : owner.getSourceContent());
        snapshot.put("objectScriptName", owner == null ? null : owner.getScriptName());
        snapshot.put("objectCode", owner == null ? null : owner.getObjectCode());
        String objectPath = owner == null ? null : owner.getScriptName();
        if (owner != null && (objectPath == null || objectPath.isBlank())) objectPath = owner.getObjectCode();
        String fieldPath = DataObjectScriptPath.resolve(objectPath, field, this::loadDataObjectField);
        snapshot.put("referencePath", fieldPath);
        if (!addJsonDependency("DATA_OBJECT:" + fieldId, "DATA_OBJECT", fieldId, null,
                "data-object-fields/" + fieldId + ".json", "EMBEDDED", snapshot, dependencies)) return;
        if (owner != null && "API".equals(owner.getSourceType())) {
            RuleVariable sourceVariable = new RuleVariable();
            sourceVariable.setId(fieldId); sourceVariable.setProjectId(projectId); sourceVariable.setVarSource("API");
            JSONObject config = owner.getSourceContent() == null ? new JSONObject() : JSON.parseObject(owner.getSourceContent());
            if (field.getSourceConfig() != null) config.putAll(JSON.parseObject(field.getSourceConfig()));
            sourceVariable.setSourceConfig(config.toJSONString());
            addExternalSourceBindings(sourceVariable, "DATA_OBJECT", path, dependencies, issues);
        }
        if (field.getParentFieldId() != null) {
            addDataObjectField(field.getParentFieldId(), projectId, path + ".parentFieldId", dependencies, issues, ancestors);
        }
        if (field.referencesValue()) {
            RuleVariable referenced = loadVariable(field.getRefVariableId());
            String referenceType = referenced != null && "CONSTANT".equals(referenced.getVarSource()) ? "CONSTANT" : "VARIABLE";
            addVariable(referenceType, field.getRefVariableId(), projectId,
                    path + ".refVariableId", dependencies, issues);
        }
        if (field.getObjectId() != null) {
            RuleDataObject object = loadDataObject(field.getObjectId());
            if (object == null || !active(object.getStatus())) {
                issues.add(RuleValidationIssue.error("DEPENDENCY_NOT_FOUND", path,
                        "DATA_OBJECT_ROOT", field.getObjectId(), "字段所属数据对象不存在或已停用"));
            } else if (object.getSourceType() != null && !object.getSourceType().isBlank()) {
                Map<String, Object> binding = new LinkedHashMap<>();
                binding.put("sourceComponentId", "DATA_OBJECT:" + fieldId);
                binding.put("sourceType", object.getSourceType());
                binding.put("sourceObjectId", object.getId());
                binding.put("targetResourceType", "DATA_OBJECT_ROOT");
                addJsonDependency("BINDING:DATA_OBJECT:" + object.getId(), "BINDING", object.getId(),
                        null, "bindings/data-objects/" + object.getId() + ".json",
                        "EXPLICIT_BINDING", binding, dependencies);
            }
        }
    }

    private void addRuleSnapshot(RuleDefinition definition, RulePublished published,
                                 RuleFieldAnalyzer.ResolvedFields resolvedFields,
                                 Map<String, ArtifactDependency> dependencies) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("definitionId", definition.getId());
        snapshot.put("ruleCode", published.getRuleCode());
        if (resolvedFields.getSnapshotModelType() != null) {
            snapshot.put("modelType", resolvedFields.getSnapshotModelType());
        }
        snapshot.put("version", published.getVersion());
        snapshot.put("versionBindingId", published.getVersionBindingId());
        snapshot.put("bindingGeneration", published.getBindingGeneration());
        snapshot.put("revisionId", published.getRevisionId());
        snapshot.put("artifactDigest", published.getArtifactDigest());
        snapshot.put("modelJson", published.getModelJson());
        snapshot.put("compiledScript", published.getCompiledScript());
        snapshot.put("compiledType", published.getCompiledType());
        snapshot.put("inputFields", beanMaps(resolvedFields.getInputFields()));
        snapshot.put("outputFields", beanMaps(resolvedFields.getOutputFields()));
        Integer version = published.getVersion();
        String componentId = "RULE:" + definition.getId() + ":" + (version == null ? 0 : version);
        addJsonDependency(componentId, "RULE", definition.getId(), version,
                "rules/" + definition.getId() + "/" + (version == null ? 0 : version) + ".json", "EMBEDDED", snapshot, dependencies);
    }

    private boolean addJsonDependency(String componentId, String type, Long id, Integer version,
                                   String path, String mode, Map<String, Object> snapshot,
                                   Map<String, ArtifactDependency> dependencies) {
        byte[] content = CanonicalJson.writeBytes(snapshot);
        Map<String, Object> metadata = "EXPLICIT_BINDING".equals(mode)
                ? new LinkedHashMap<>(snapshot) : Collections.emptyMap();
        ArtifactDependency dependency = new ArtifactDependency(componentId, type, id, version,
                path, "application/json", mode, Sha256Digests.bytes(content), content,
                metadata);
        return mergeDependency(dependency, dependencies);
    }

    private boolean mergeDependency(ArtifactDependency incoming, Map<String, ArtifactDependency> dependencies) {
        if (Set.of("VARIABLE", "CONSTANT").contains(incoming.getResourceType())
                && dependencies.values().stream().anyMatch(item -> Set.of("VARIABLE", "CONSTANT").contains(item.getResourceType())
                && java.util.Objects.equals(item.getResourceId(), incoming.getResourceId())
                && !item.getComponentId().equals(incoming.getComponentId()))) {
            throw new DependencySnapshotConflict("同一变量身份存在不同来源类型的冻结配置冲突: " + incoming.getResourceId());
        }
        ArtifactDependency existing = dependencies.putIfAbsent(incoming.getComponentId(), incoming);
        if (existing == null) return true;
        // 多个来源可以绑定同一个环境资源；sourceComponentId是引用归因，不是另一份资源配置。
        if ("BINDING".equals(incoming.getResourceType())) return false;
        if (!existing.getContentDigest().equals(incoming.getContentDigest())
                || !semanticMetadata(existing).equals(semanticMetadata(incoming))) {
            throw new DependencySnapshotConflict("同一依赖身份的冻结配置冲突: " + incoming.getComponentId());
        }
        return false;
    }

    private String semanticMetadata(ArtifactDependency dependency) {
        Map<String, Object> metadata = new LinkedHashMap<>(dependency.getMetadata());
        for (String key : List.of("resourceType", "resourceId", "componentId", "version", "embeddingMode", "configurationDigest")) metadata.remove(key);
        return CanonicalJson.write(metadata);
    }

    private static final class DependencySnapshotConflict extends IllegalArgumentException {
        private DependencySnapshotConflict(String message) { super(message); }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> beanMaps(List<?> values) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object value : safe(values)) {
            result.add(JSON.parseObject(JSON.toJSONString(value), LinkedHashMap.class));
        }
        return result;
    }

    private byte[] decodeModelContent(String content) {
        if (content == null) return new byte[0];
        try {
            return Base64.getDecoder().decode(content);
        } catch (IllegalArgumentException ignored) {
            return content.getBytes(StandardCharsets.UTF_8);
        }
    }

    private boolean externalSource(String source) {
        if (source == null) return false;
        String normalized = source.toUpperCase(Locale.ROOT);
        return "API".equals(normalized) || "DB".equals(normalized)
                || "DATABASE".equals(normalized) || "LIST".equals(normalized)
                || "EXTERNAL".equals(normalized);
    }

    private boolean available(String scope, Long ownerProjectId, Long projectId) {
        return scope == null || "GLOBAL".equalsIgnoreCase(scope)
                || (ownerProjectId != null && ownerProjectId.equals(projectId));
    }

    private boolean active(Integer status) {
        return status == null || status == 1;
    }

    private boolean validDigest(String digest) {
        return digest != null && digest.matches("[0-9a-f]{64}");
    }

    private String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim().toUpperCase(Locale.ROOT);
    }

    private String firstText(String first, String second, String fallback) {
        if (first != null && !first.isBlank()) return first;
        if (second != null && !second.isBlank()) return second;
        return fallback;
    }

    private <T> List<T> safe(List<T> values) {
        return values == null ? Collections.emptyList() : values;
    }

    protected RuleDefinition loadDefinition(Long definitionId) {
        return definitionService.getById(definitionId);
    }

    protected RuleRevision loadRevision(Long revisionId) {
        return revisionMapper.selectById(revisionId);
    }

    protected RulePublished loadPublishedRule(Long definitionId) {
        if (publishedMapper == null) return null;
        return publishedMapper.selectOne(new LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getDefinitionId, definitionId)
                .eq(RulePublished::getStatus, 1)
                .last("LIMIT 1"));
    }

    protected RuleFieldAnalyzer.ResolvedFields resolvePublishedFields(RulePublished published) {
        if (publishedFieldSnapshotResolver == null) {
            RuleValidationIssue issue = RuleValidationIssue.error(
                    "FROZEN_REVISION_FIELD_SNAPSHOT_MISSING", "$.ruleFields",
                    "RULE", published == null ? null : published.getDefinitionId(),
                    "已发布规则字段快照解析器不可用")
                    .withRevisionId(published == null ? null : published.getRevisionId());
            return new RuleFieldAnalyzer.ResolvedFields(
                    Collections.emptyList(), Collections.emptyList(),
                    Collections.singletonList(issue), Collections.emptySet(),
                    Collections.emptyMap(), Collections.emptyMap());
        }
        return publishedFieldSnapshotResolver.resolve(published);
    }

    protected RuleDefinitionContent loadContent(Long definitionId) {
        return definitionService.getContent(definitionId);
    }

    protected List<RuleDefinitionInputField> loadInputFields(Long definitionId) {
        return definitionService.listInputFields(definitionId);
    }

    protected List<RuleDefinitionOutputField> loadOutputFields(Long definitionId) {
        return definitionService.listOutputFields(definitionId);
    }

    protected RuleVariable loadVariable(Long variableId) {
        return variableMapper.selectById(variableId);
    }

    protected RuleModel loadModel(Long modelId) {
        return modelMapper.selectById(modelId);
    }

    protected RuleModelVersion loadModelVersion(Long modelId, Integer version) {
        return readPublished(() -> modelVersionMapper.selectOne(new LambdaQueryWrapper<RuleModelVersion>()
                .eq(RuleModelVersion::getModelId, modelId)
                .eq(RuleModelVersion::getVersion, version)));
    }

    protected RuleModelOutputField loadModelOutputField(Long outputFieldId) {
        return modelOutputFieldMapper.selectById(outputFieldId);
    }

    protected List<RuleModelInputField> loadModelInputFields(Long modelId) {
        if (modelInputFieldMapper == null) return Collections.emptyList();
        return modelInputFieldMapper.selectList(new LambdaQueryWrapper<RuleModelInputField>()
                .eq(RuleModelInputField::getModelId, modelId)
                .orderByAsc(RuleModelInputField::getSortOrder));
    }

    protected List<RuleModelOutputField> loadModelOutputFields(Long modelId) {
        if (modelOutputFieldMapper == null) return Collections.emptyList();
        return modelOutputFieldMapper.selectList(new LambdaQueryWrapper<RuleModelOutputField>()
                .eq(RuleModelOutputField::getModelId, modelId)
                .orderByAsc(RuleModelOutputField::getSortOrder));
    }

    protected RuleFunction loadFunction(Long functionId) {
        return functionMapper.selectById(functionId);
    }

    protected RuleDataObjectField loadDataObjectField(Long fieldId) {
        return dataObjectFieldMapper.selectById(fieldId);
    }

    protected RuleDataObject loadDataObject(Long objectId) {
        return dataObjectMapper.selectById(objectId);
    }

    public static final class DependencyClosure {
        private final List<ArtifactDependency> dependencies;
        private final List<RuleValidationIssue> issues;
        private final String dependencyDigest;

        private DependencyClosure(List<ArtifactDependency> dependencies,
                                  List<RuleValidationIssue> issues, String dependencyDigest) {
            this.dependencies = dependencies;
            this.issues = issues;
            this.dependencyDigest = dependencyDigest;
        }

        public static DependencyClosure of(List<ArtifactDependency> dependencies,
                                           List<RuleValidationIssue> issues) {
            List<ArtifactDependency> sorted = new ArrayList<>(dependencies == null
                    ? Collections.emptyList() : dependencies);
            sorted.sort(java.util.Comparator.comparing(ArtifactDependency::getComponentId));
            List<Map<String, Object>> digestSource = sorted.stream().map(dependency -> {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("componentId", dependency.getComponentId());
                item.put("digest", dependency.getContentDigest());
                item.put("embeddingMode", dependency.getEmbeddingMode());
                return item;
            }).toList();
            return new DependencyClosure(List.copyOf(sorted), List.copyOf(issues == null
                    ? Collections.emptyList() : issues),
                    Sha256Digests.bytes(CanonicalJson.writeBytes(digestSource)));
        }

        public List<ArtifactDependency> getDependencies() {
            return dependencies;
        }

        public List<RuleValidationIssue> getIssues() {
            return issues;
        }

        public String getDependencyDigest() {
            return dependencyDigest;
        }

        public boolean hasErrors() {
            return issues.stream().anyMatch(issue -> "ERROR".equals(issue.getSeverity()));
        }
    }
}
