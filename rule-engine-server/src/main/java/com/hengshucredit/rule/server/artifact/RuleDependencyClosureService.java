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

/** 递归收集规则或模型执行所需的全部依赖。区分随包冻结、显式资源绑定与目标运行环境要求，并为循环或版本冲突提供定位信息。 */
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

    /**
     * 按定义和修订主键收集依赖，未指定修订时从发布记录解析。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @return 依赖列表、诊断和稳定摘要
     */
    public DependencyClosure resolve(Long definitionId, Long revisionId) {
        return resolve(definitionId, revisionId, null);
    }

    /**
     * 复核修订归属后递归解析，允许预检复用本次分析出的根字段，将快照冲突转为可展示的诊断。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 可选的来源修订主键
     * @param rootFields 已解析的根字段，缺省时按来源加载
     * @return 当前根规则的依赖闭包
     */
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

    /**
     * 当前请求的根配置仅存在于内存中，嵌套依赖仍读取已发布快照。
     *
     * @param revision 待分析的规则修订
     * @param fields 对应当前画布的字段分析结果
     * @return 不会持久化临时修订的预览依赖闭包
     */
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

    /**
     * 使用模型审批后实际落库的聚合作为根，核验并补齐文件摘要，沿输入来源、默认值、输出目标和转换操作数收集引用。
     *
     * @param model 带实际版本和完整输入输出字段的模型聚合
     * @return 包含模型原件及其上游资源的冻结闭包
     */
    public DependencyClosure resolveModelSnapshot(RuleModel model) {
        List<RuleValidationIssue> issues = new ArrayList<>();
        Map<String, ArtifactDependency> dependencies = new TreeMap<>();
        if (model == null || model.getId() == null || model.getCurrentVersion() == null
                || model.getInputFields() == null || model.getOutputFields() == null) {
            throw new IllegalArgumentException("模型版本必须包含实际落库的模型与输入输出字段");
        }
        boolean reference = modelFiles != null && modelFiles.requiresArchiveReference(model.getModelFileSize())
                && com.hengshucredit.rule.server.model.ModelFileFormat.PYTHON.equals(model.getModelFormat());
        byte[] bytes;
        if (reference) {
            String ref = modelFiles.pythonReference(model.getProjectId(), model.getModelFileName(), model.getModelDigest());
            if (!ref.equals(model.getModelContent())) throw new IllegalArgumentException("Python 模型原件归属或摘要不一致");
            modelFiles.verifyPythonReference(model.getProjectId(), ref, model.getModelDigest());
            bytes = model.getModelDigest().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        } else {
            bytes = ModelFileStore.bytes(modelFiles, model.getProjectId(), model.getModelFileName(),
                    model.getModelFormat(), model.getModelContent(), model.getModelDigest());
            String digest = Sha256Digests.bytes(bytes);
            if (validDigest(model.getModelDigest()) && !digest.equals(model.getModelDigest()))
                throw new IllegalArgumentException("模型文件与保存摘要不一致");
            model.setModelDigest(digest);
        }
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
                "application/octet-stream", reference ? PythonArtifactModels.ARCHIVE_REFERENCE : "EMBEDDED",
                reference ? Sha256Digests.bytes(bytes) : model.getModelDigest(), bytes, metadata));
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

    /**
     * 以规则主键与版本绑定共同识别访问路径，检测递归环并去重。子规则须使用可用发布记录及其冻结字段。
     *
     * @param definitionId 规则定义主键
     * @param revision 根节点的内存修订，子规则传空
     * @param resolvedFields 本次修订或发布快照解析出的字段
     * @param dependency 是否作为被调用的上游规则
     * @param bindingId 固定规则版本绑定主键，空时使用当前发布
     * @param dependencies 按组件标识去重的依赖集合
     * @param issues 收集引用错误和警告的列表
     * @param visitingRules 当前递归路径中的规则及版本绑定
     * @param visitedRules 已完成收集的规则及版本绑定
     */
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

    /**
     * 对照结构化引用绑定的函数主键检查编译脚本中的外部调用，缺少绑定的自定义函数记为错误。
     *
     * @param script 本次编译得到的QL脚本
     * @param modelJson 包含结构化引用的设计JSON文本
     * @param dependencies 按组件标识去重的依赖集合
     * @param issues 收集引用错误和警告的列表
     */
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

    /**
     * 判断函数能否由运行时或独立内置引擎直接提供，避免把其他业务执行注册的函数误当成内置函数。
     *
     * @param code 脚本中的函数调用名
     * @return 该名称是否属于平台内置函数
     */
    private static boolean builtinFunction(String code) {
        return RUNTIME_FUNCTIONS.contains(code) || BUILTIN_ENGINE.getRunner().getFunction(code) != null;
    }

    /**
     * 遍历操作数中的精确版本、函数、规则及字段引用。子规则内部诊断保留子路径，并把主路径定位到调用位置。
     *
     * @param modelJson 包含结构化引用的设计JSON文本
     * @param projectId 发起引用的规则或模型所属项目
     * @param dependencies 按组件标识去重的依赖集合
     * @param issues 收集引用错误和警告的列表
     * @param visitingRules 当前递归路径中的规则及版本绑定
     * @param visitedRules 已完成收集的规则及版本绑定
     */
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

    /**
     * 同时依据引用类型和资源主键选择收集路径，缺少任一项时记录错误，避免用可变编码猜测身份。
     *
     * @param rawType 原始refType标识
     * @param refId 对应资源表的主键
     * @param projectId 发起引用的规则或模型所属项目
     * @param path 问题在规则设计或字段配置中的位置
     * @param dependencies 按组件标识去重的依赖集合
     * @param issues 收集引用错误和警告的列表
     */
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

    /**
     * 直接引用外数接口时检查启用状态和数据源关系，登记显式绑定并递归检查接口执行配置。
     *
     * @param apiId 外数接口主键
     * @param projectId 发起引用的规则或模型所属项目
     * @param path 问题在规则设计或字段配置中的位置
     * @param dependencies 按组件标识去重的依赖集合
     * @param issues 收集引用错误和警告的列表
     */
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

    /**
     * 校验名单库归属和可用状态，为部署生成按名单库主键定位的绑定要求。
     *
     * @param listId 名单库主键
     * @param projectId 发起引用的规则或模型所属项目
     * @param path 问题在规则设计或字段配置中的位置
     * @param dependencies 按组件标识去重的依赖集合
     * @param issues 收集引用错误和警告的列表
     */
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

    /**
     * 校验变量与常量的真实类型，首次加入闭包时继续收集衍生配置和外部数据来源。
     *
     * @param refType 设计器声明的变量或常量类型
     * @param variableId 变量或常量主键
     * @param projectId 发起引用的规则或模型所属项目
     * @param path 问题在规则设计或字段配置中的位置
     * @param dependencies 按组件标识去重的依赖集合
     * @param issues 收集引用错误和警告的列表
     */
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

    /**
     * 按变量来源收集外数、数据库、SFTP 或名单的实际资源主键，同时检查请求覆盖、查询参数和远程路径中的依赖。
     *
     * @param variable 含来源配置的变量或对象字段投影
     * @param actualType 实际引用方的资源类型
     * @param path 问题在规则设计或字段配置中的位置
     * @param dependencies 按组件标识去重的依赖集合
     * @param issues 收集引用错误和警告的列表
     */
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

    /**
     * 按目标类型与实际来源主键登记一项绑定，无主键时把错误归因到引用该来源的变量。
     *
     * @param variable 含来源配置的变量或对象字段投影
     * @param actualType 实际引用方的资源类型
     * @param targetResourceType 部署时需选择的目标资源类型
     * @param sourceResourceId 外部资源的真实主键
     * @param path 问题在规则设计或字段配置中的位置
     * @param dependencies 按组件标识去重的依赖集合
     * @param issues 收集引用错误和警告的列表
     */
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

    /**
     * 通过主键查出资源展示信息并写入绑定说明，供目标环境提示候选，实际关联仍由主键决定。
     *
     * @param targetResourceType 部署时需选择的目标资源类型
     * @param resourceId 被引用资源的稳定主键
     * @param binding 待补充资源编码和名称的绑定映射
     */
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

    /**
     * 从输出字段主键追溯所属模型，再按该模型的正式发布版本冻结依赖。
     *
     * @param outputFieldId 模型输出字段主键
     * @param projectId 发起引用的规则或模型所属项目
     * @param path 问题在规则设计或字段配置中的位置
     * @param dependencies 按组件标识去重的依赖集合
     * @param issues 收集引用错误和警告的列表
     */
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

    /**
     * 校验模型范围、发布状态和版本唯一性。完整版本直接合并快照，旧格式沿字段补充依赖，Python 模型必须具备完整冻结版本。
     *
     * @param modelId 模型主键
     * @param projectId 发起引用的规则或模型所属项目
     * @param path 问题在规则设计或字段配置中的位置
     * @param dependencies 按组件标识去重的依赖集合
     * @param issues 收集引用错误和警告的列表
     */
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

    /**
     * 完整模型版本自身已封装依赖闭包。核对快照、双摘要和外数绑定后合并各组件，保留延迟读取权重的能力，不再读取当前字段。
     *
     * @param version 已发布的完整模型版本记录
     * @param path 问题在规则设计或字段配置中的位置
     * @param dependencies 按组件标识去重的依赖集合
     * @param issues 收集引用错误和警告的列表
     */
    @jakarta.annotation.Resource @org.springframework.context.annotation.Lazy
    private com.hengshucredit.rule.server.service.ModelVersionTestService modelRuntimes;

    private void addFrozenModelVersion(RuleModelVersion original, String path,
            Map<String, ArtifactDependency> dependencies, List<RuleValidationIssue> issues) {
        RuleModelVersion version = modelRuntimes == null ? original : modelRuntimes.businessRuntime(original);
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

    /**
     * 对解析出的 Python 依赖核验运行时就绪状态，非 Python 组件传空即可跳过。
     *
     * @param model 已从组件或固定引用中解析出的Python模型
     */
    private void requirePythonDependency(RuleModel model) {
        if (model == null) return;
        if (modelService == null) throw new IllegalArgumentException("Python Runtime 未配置");
        modelService.verifyPythonReady(model);
    }

    /**
     * 按结构化引用规则处理非空的模型来源、默认值、目标或转换操作数。
     *
     * @param json 单个操作数的JSON文本
     * @param projectId 发起引用的规则或模型所属项目
     * @param dependencies 按组件标识去重的依赖集合
     * @param issues 收集引用错误和警告的列表
     */
    private void collectModelOperand(String json, Long projectId, Map<String, ArtifactDependency> dependencies,
                                      List<RuleValidationIssue> issues) {
        if (json == null || json.isBlank()) return;
        collectStructuredReferences(json, projectId, dependencies, issues, new LinkedHashSet<>(), new LinkedHashSet<>());
    }

    /**
     * 从选中的稳定函数主键开始检查依赖，为本次递归建立独立的访问路径。
     *
     * @param functionId 函数主键
     * @param projectId 发起引用的规则或模型所属项目
     * @param path 问题在规则设计或字段配置中的位置
     * @param dependencies 按组件标识去重的依赖集合
     * @param issues 收集引用错误和警告的列表
     */
    private void addFunction(Long functionId, Long projectId, String path,
                             Map<String, ArtifactDependency> dependencies,
                             List<RuleValidationIssue> issues) {
        addFunction(functionId, projectId, path, dependencies, issues, new LinkedHashSet<>());
    }

    /**
     * 冻结启用的脚本函数并递归解析内部调用，检测同名歧义与循环。Java 或 Bean 实现登记为目标运行时要求。
     *
     * @param functionId 函数主键
     * @param projectId 发起引用的规则或模型所属项目
     * @param path 问题在规则设计或字段配置中的位置
     * @param dependencies 按组件标识去重的依赖集合
     * @param issues 收集引用错误和警告的列表
     * @param visitingFunctions 当前调用栈中的函数主键集合
     */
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

    /**
     * 对函数脚本内部调用查找已启用候选，优先同项目，无同项目候选时再查全局，调用方须拒绝多义结果。
     *
     * @param code 函数实现脚本实际调用的名称
     * @param projectId 发起引用的规则或模型所属项目
     * @return 供唯一性核验和主键绑定的函数列表
     */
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

    /**
     * 为无需业务主键的内置函数登记运行要求，以名称摘要生成组件路径。
     *
     * @param functionCode 经确认的内置函数编码
     * @param dependencies 按组件标识去重的依赖集合
     */
    private void addBuiltinFunctionRequirement(String functionCode,
                                               Map<String, ArtifactDependency> dependencies) {
        Map<String, Object> snapshot = Map.of("functionCode", functionCode, "builtin", true);
        addJsonDependency("BUILTIN_FUNCTION:" + functionCode, "BUILTIN_FUNCTION", null, null,
                "runtime/builtin-functions/" + Sha256Digests.text(functionCode) + ".json",
                "RUNTIME_REQUIREMENT", snapshot, dependencies);
    }

    /**
     * 加入完整数据对象、目标绑定和有效字段，接口来源还需收集外数执行依赖。
     *
     * @param objectId 数据对象主键
     * @param projectId 发起引用的规则或模型所属项目
     * @param path 问题在规则设计或字段配置中的位置
     * @param dependencies 按组件标识去重的依赖集合
     * @param issues 收集引用错误和警告的列表
     */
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

    /**
     * 展开对象根节点时读取其有效字段。
     *
     * @param objectId 数据对象主键
     * @return 当前对象中状态为启用的字段
     */
    protected List<RuleDataObjectField> loadDataObjectFields(Long objectId) {
        return dataObjectFieldMapper.selectList(new LambdaQueryWrapper<RuleDataObjectField>()
                .eq(RuleDataObjectField::getObjectId, objectId).eq(RuleDataObjectField::getStatus, 1));
    }

    /**
     * 从被引用的对象字段开始收集所属对象、父字段和关联变量，建立独立的父级访问集合。
     *
     * @param fieldId 数据对象字段主键
     * @param projectId 发起引用的规则或模型所属项目
     * @param path 问题在规则设计或字段配置中的位置
     * @param dependencies 按组件标识去重的依赖集合
     * @param issues 收集引用错误和警告的列表
     */
    private void addDataObjectField(Long fieldId, Long projectId, String path,
                                    Map<String, ArtifactDependency> dependencies,
                                    List<RuleValidationIssue> issues) {
        addDataObjectField(fieldId, projectId, path, dependencies, issues, new LinkedHashSet<>());
    }

    /**
     * 保存字段原始路径及引用关系，沿父级递归检测循环，并冻结来源配置和引用的变量或常量。
     *
     * @param fieldId 数据对象字段主键
     * @param projectId 发起引用的规则或模型所属项目
     * @param path 问题在规则设计或字段配置中的位置
     * @param dependencies 按组件标识去重的依赖集合
     * @param issues 收集引用错误和警告的列表
     * @param ancestors 本条父字段链中已访问的字段主键
     */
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

    /**
     * 在被调用规则的组件中固定版本绑定、修订摘要、脚本和字段，确保嵌套执行沿用选定发布内容。
     *
     * @param definition 规则定义及所属项目字段
     * @param published 选定的规则发布记录
     * @param resolvedFields 本次修订或发布快照解析出的字段
     * @param dependencies 按组件标识去重的依赖集合
     */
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

    /**
     * 将资源快照规范化为 JSON 并计算摘要，显式绑定另保留可移植的元数据。
     *
     * @param componentId 清单中唯一的组件标识
     * @param type 资源类型
     * @param id 来源资源主键，内置能力可为空
     * @param version 资源版本号，可为空
     * @param path 包内组件路径
     * @param mode 嵌入或运行要求模式
     * @param snapshot 需要冻结的业务属性
     * @param dependencies 按组件标识去重的依赖集合
     * @return 首次加入该组件时为真，已有等价记录时为假
     */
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

    /**
     * 合并同一身份的依赖。共享资源绑定允许多处引用，其他组件的内容或语义元数据冲突时拒绝合并。
     *
     * @param incoming 待归并的冻结依赖
     * @param dependencies 按组件标识去重的依赖集合
     * @return 本次是否新登记了组件
     */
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

    /**
     * 剔除已单独核对的标识和版本等元数据，比较剩余冻结配置。
     *
     * @param dependency 需要比较的组件依赖
     * @return 用于依赖冲突判断的规范 JSON
     */
    private String semanticMetadata(ArtifactDependency dependency) {
        Map<String, Object> metadata = new LinkedHashMap<>(dependency.getMetadata());
        for (String key : List.of("resourceType", "resourceId", "componentId", "version", "embeddingMode", "configurationDigest")) metadata.remove(key);
        return CanonicalJson.write(metadata);
    }

    /** 同一资源身份出现冲突的冻结内容，外层捕获后将其作为预检错误。 */
    private static final class DependencySnapshotConflict extends IllegalArgumentException {
        /**
         * 保存冲突所在的资源或组件标识，供诊断展示。
         *
         * @param message 具体冲突原因
         */
        private DependencySnapshotConflict(String message) { super(message); }
    }

    /**
     * 将模型或规则字段对象转换为独立的普通映射，供制品描述序列化。
     *
     * @param values 可能为空的字段实体集合
     * @return 保持字段顺序的映射列表
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> beanMaps(List<?> values) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object value : safe(values)) {
            result.add(JSON.parseObject(JSON.toJSONString(value), LinkedHashMap.class));
        }
        return result;
    }

    /**
     * 读取旧版内嵌模型内容，优先解码 Base64，无法解码时按 UTF-8 原文处理。
     *
     * @param content 历史版本中的模型内容文本
     * @return 模型原件字节，未提供时为空数组
     */
    private byte[] decodeModelContent(String content) {
        if (content == null) return new byte[0];
        try {
            return Base64.getDecoder().decode(content);
        } catch (IllegalArgumentException ignored) {
            return content.getBytes(StandardCharsets.UTF_8);
        }
    }

    /**
     * 判定变量来源是否需要进入外数、数据库或名单绑定收集分支。
     *
     * @param source 变量来源类型码
     * @return 是否为当前收集入口支持的外部来源
     */
    private boolean externalSource(String source) {
        if (source == null) return false;
        String normalized = source.toUpperCase(Locale.ROOT);
        return "API".equals(normalized) || "DB".equals(normalized)
                || "DATABASE".equals(normalized) || "LIST".equals(normalized)
                || "EXTERNAL".equals(normalized);
    }

    /**
     * 检查引用方与资源归属是否相符，全局或未标记范围的旧记录可用。
     *
     * @param scope 资源声明的作用范围
     * @param ownerProjectId 引用目标所属项目主键
     * @param projectId 发起引用的规则或模型所属项目
     * @return 资源是否可用于当前项目
     */
    private boolean available(String scope, Long ownerProjectId, Long projectId) {
        return scope == null || "GLOBAL".equalsIgnoreCase(scope)
                || (ownerProjectId != null && ownerProjectId.equals(projectId));
    }

    /**
     * 核验依赖启用状态，兼容未写状态的历史记录。
     *
     * @param status 资源或字段状态
     * @return 状态为空或为 1 时返回真
     */
    private boolean active(Integer status) {
        return status == null || status == 1;
    }

    /**
     * 选取模型摘要之前检查形式，内容一致性由文件校验步骤确认。
     *
     * @param digest 候选SHA-256摘要
     * @return 是否为 64 位小写十六进制文本
     */
    private boolean validDigest(String digest) {
        return digest != null && digest.matches("[0-9a-f]{64}");
    }

    /**
     * 统一引用类型枚举的大小写以便分派，资源名称原文保持不变。
     *
     * @param value 原始引用类型
     * @return 去除首尾空白的大写标识，空白时为空
     */
    private String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim().toUpperCase(Locale.ROOT);
    }

    /**
     * 兼容旧模型版本缺少属性时，优先使用冻结值，再读现有记录的后备值。
     *
     * @param first 版本快照字段
     * @param second 模型记录的后备字段
     * @param fallback 双方均未提供时的取值
     * @return 第一个非空白文本或默认值
     */
    private String firstText(String first, String second, String fallback) {
        if (first != null && !first.isBlank()) return first;
        if (second != null && !second.isBlank()) return second;
        return fallback;
    }

    /**
     * 遍历字段前统一处理缺失的集合。
     *
     * @param <T> 元素类型
     * @param values 待遍历的列表
     * @return 原集合或空列表
     */
    private <T> List<T> safe(List<T> values) {
        return values == null ? Collections.emptyList() : values;
    }

    /**
     * 按规则主键取得项目、类型与状态，供递归检查。
     *
     * @param definitionId 规则定义主键
     * @return 对应规则定义
     */
    protected RuleDefinition loadDefinition(Long definitionId) {
        return definitionService.getById(definitionId);
    }

    /**
     * 读取根修订并供调用方核对是否属于指定规则。
     *
     * @param revisionId 规则修订主键
     * @return 持久化规则修订
     */
    protected RuleRevision loadRevision(Long revisionId) {
        return revisionMapper.selectById(revisionId);
    }

    /**
     * 在处理嵌套调用时先取得有效发布，固定版本再按绑定解析。
     *
     * @param definitionId 规则定义主键
     * @return 生效的发布记录，缺失时为空
     */
    protected RulePublished loadPublishedRule(Long definitionId) {
        if (publishedMapper == null) return null;
        return publishedMapper.selectOne(new LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getDefinitionId, definitionId)
                .eq(RulePublished::getStatus, 1)
                .last("LIMIT 1"));
    }

    /**
     * 从已选发布记录的制品恢复字段，缺少解析器时返回明确的快照缺失诊断。
     *
     * @param published 选定的规则发布记录
     * @return 该版本的冻结字段和解析问题
     */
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

    /**
     * 按定义主键查询规则的设计内容记录。
     *
     * @param definitionId 规则定义主键
     * @return 规则内容实体
     */
    protected RuleDefinitionContent loadContent(Long definitionId) {
        return definitionService.getContent(definitionId);
    }

    /**
     * 未预先提供根字段时读取当前定义的输入。
     *
     * @param definitionId 规则定义主键
     * @return 输入字段记录列表
     */
    protected List<RuleDefinitionInputField> loadInputFields(Long definitionId) {
        return definitionService.listInputFields(definitionId);
    }

    /**
     * 未预先提供根字段时读取当前定义的输出。
     *
     * @param definitionId 规则定义主键
     * @return 含引用类型及主键的输出字段列表
     */
    protected List<RuleDefinitionOutputField> loadOutputFields(Long definitionId) {
        return definitionService.listOutputFields(definitionId);
    }

    /**
     * 按主键查找变量实体，供核对常量类型及来源。
     *
     * @param variableId 变量或常量主键
     * @return 对应变量或常量记录
     */
    protected RuleVariable loadVariable(Long variableId) {
        return variableMapper.selectById(variableId);
    }

    /**
     * 查找模型主记录以取得实际发布版本号。
     *
     * @param modelId 模型主键
     * @return 模型基础信息及发布状态
     */
    protected RuleModel loadModel(Long modelId) {
        return modelMapper.selectById(modelId);
    }

    /**
     * 在已发布内容的读取范围内精确查找模型版本，避免使用较新的草稿。
     *
     * @param modelId 模型主键
     * @param version 模型内部版本号
     * @return 该模型指定版本的快照
     */
    protected RuleModelVersion loadModelVersion(Long modelId, Integer version) {
        return readPublished(() -> modelVersionMapper.selectOne(new LambdaQueryWrapper<RuleModelVersion>()
                .eq(RuleModelVersion::getModelId, modelId)
                .eq(RuleModelVersion::getVersion, version)));
    }

    /**
     * 从输出字段查找所属模型主键，供后续完整版本解析。
     *
     * @param outputFieldId 模型输出字段主键
     * @return 对应模型输出字段
     */
    protected RuleModelOutputField loadModelOutputField(Long outputFieldId) {
        return modelOutputFieldMapper.selectById(outputFieldId);
    }

    /**
     * 为旧版模型按配置顺序恢复输入及其操作数。
     *
     * @param modelId 模型主键
     * @return 按排序字段排列的输入记录，未装配查询器时为空列表
     */
    protected List<RuleModelInputField> loadModelInputFields(Long modelId) {
        if (modelInputFieldMapper == null) return Collections.emptyList();
        return modelInputFieldMapper.selectList(new LambdaQueryWrapper<RuleModelInputField>()
                .eq(RuleModelInputField::getModelId, modelId)
                .orderByAsc(RuleModelInputField::getSortOrder));
    }

    /**
     * 为旧版模型按配置顺序恢复输出和转换操作数。
     *
     * @param modelId 模型主键
     * @return 按排序字段排列的输出记录，未装配查询器时为空列表
     */
    protected List<RuleModelOutputField> loadModelOutputFields(Long modelId) {
        if (modelOutputFieldMapper == null) return Collections.emptyList();
        return modelOutputFieldMapper.selectList(new LambdaQueryWrapper<RuleModelOutputField>()
                .eq(RuleModelOutputField::getModelId, modelId)
                .orderByAsc(RuleModelOutputField::getSortOrder));
    }

    /**
     * 根据已绑定的函数主键查找实现与签名。
     *
     * @param functionId 函数主键
     * @return 函数实体，未找到时为空
     */
    protected RuleFunction loadFunction(Long functionId) {
        return functionMapper.selectById(functionId);
    }

    /**
     * 追溯数据对象字段的父级和引用关系。
     *
     * @param fieldId 数据对象字段主键
     * @return 主键对应的对象字段
     */
    protected RuleDataObjectField loadDataObjectField(Long fieldId) {
        return dataObjectFieldMapper.selectById(fieldId);
    }

    /**
     * 检查对象归属及来源配置时加载对象根记录。
     *
     * @param objectId 数据对象主键
     * @return 数据对象实体
     */
    protected RuleDataObject loadDataObject(Long objectId) {
        return dataObjectMapper.selectById(objectId);
    }

    /** 一次依赖解析的稳定结果，调用方先检查错误再使用依赖清单和摘要生成制品。 */
    public static final class DependencyClosure {
        private final List<ArtifactDependency> dependencies;
        private final List<RuleValidationIssue> issues;
        private final String dependencyDigest;

        /**
         * 保存已排序的只读依赖列表、诊断和摘要。
         *
         * @param dependencies 按组件标识排序的依赖
         * @param issues 冻结的诊断列表
         * @param dependencyDigest 依赖集合的规范摘要
         */
        private DependencyClosure(List<ArtifactDependency> dependencies,
                                  List<RuleValidationIssue> issues, String dependencyDigest) {
            this.dependencies = dependencies;
            this.issues = issues;
            this.dependencyDigest = dependencyDigest;
        }

        /**
         * 按组件标识排序，以标识、内容摘要和嵌入方式生成稳定哈希，并复制结果列表。
         *
         * @param dependencies 收集到的组件列表
         * @param issues 解析期间记录的错误和警告
         * @return 供预检与制品生成共用的依赖闭包
         */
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

        /**
         * 组装制品时按确定顺序遍历已解析的所有依赖。
         *
         * @return 只读的依赖条目列表
         */
        public List<ArtifactDependency> getDependencies() {
            return dependencies;
        }

        /**
         * 将引用校验结果并入规则预检报告。
         *
         * @return 错误与警告的只读列表
         */
        public List<RuleValidationIssue> getIssues() {
            return issues;
        }

        /**
         * 核对发布证据时识别依赖集合是否变化。
         *
         * @return 根据排序后的依赖信息生成的 SHA-256 摘要
         */
        public String getDependencyDigest() {
            return dependencyDigest;
        }

        /**
         * 组装审批制品前判断是否存在阻断项。
         *
         * @return 至少有一条错误级别诊断时返回真
         */
        public boolean hasErrors() {
            return issues.stream().anyMatch(issue -> "ERROR".equals(issue.getSeverity()));
        }
    }
}
