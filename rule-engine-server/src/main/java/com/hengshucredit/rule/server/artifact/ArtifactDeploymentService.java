package com.hengshucredit.rule.server.artifact;

import com.hengshucredit.rule.server.service.ModelFileStore;

import com.hengshucredit.rule.server.service.ReservedContentCode;
import com.hengshucredit.rule.server.governance.ResourceCodeValidation;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.dto.ArtifactDeployRequest;
import com.hengshucredit.rule.model.dto.ArtifactImportResult;
import com.hengshucredit.rule.model.entity.ArtifactDeployment;
import com.hengshucredit.rule.model.entity.ArtifactResourceBinding;
import com.hengshucredit.rule.model.entity.DecisionArtifact;
import com.hengshucredit.rule.model.entity.DecisionArtifactComponent;
import com.hengshucredit.rule.model.entity.RuleDataObject;
import com.hengshucredit.rule.model.entity.RuleDbDatasource;
import com.hengshucredit.rule.model.entity.RuleSftpDatasource;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.model.entity.RuleListLibrary;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.server.mapper.ArtifactDeploymentMapper;
import com.hengshucredit.rule.server.mapper.ArtifactResourceBindingMapper;
import com.hengshucredit.rule.server.mapper.DecisionArtifactComponentMapper;
import com.hengshucredit.rule.server.mapper.DecisionArtifactMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectMapper;
import com.hengshucredit.rule.server.mapper.RuleDbDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleSftpDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalApiConfigMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleFunctionMapper;
import com.hengshucredit.rule.server.mapper.RuleListLibraryMapper;
import com.hengshucredit.rule.server.mapper.RuleModelMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import com.hengshucredit.rule.server.mapper.RuleVariableMapper;
import com.hengshucredit.rule.server.service.RuleDefinitionService;
import com.hengshucredit.rule.server.service.RuleLifecycleService;
import com.hengshucredit.rule.server.transfer.OfflineResourceTransferService;
import com.hengshucredit.rule.server.transfer.TransferRootRequest;
import com.hengshucredit.rule.server.transfer.TransferBundle;
import com.hengshucredit.rule.server.transfer.TransferExportRequest;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 处理决策制品的跨环境导入、授权查看和部署。先校验包内容与运行环境，再根据显式资源主键完成绑定并激活目标规则。 */
@Service
public class ArtifactDeploymentService {
    @Resource private ModelFileStore modelFiles;
    @Resource
    private com.hengshucredit.rule.server.security.ConsoleAccessGuard accessGuard;
    @Resource private com.hengshucredit.rule.server.security.ConsoleResourceAccess consoleResources;
    @Resource private com.hengshucredit.rule.server.security.ConsoleProjectAccess consoleProjects;
    @Resource private com.hengshucredit.rule.server.service.FunctionMethodCatalogService nativeFunctions;
    @Resource @org.springframework.context.annotation.Lazy private com.hengshucredit.rule.server.service.RuleModelService modelService;
    private static final Set<String> MODEL_TYPES = Set.of(
            "TABLE", "TREE", "FLOW", "RULE_SET", "CROSS", "CROSS_ADV", "SCORE", "SCORE_ADV", "SCRIPT");
    @Resource
    private DecisionArtifactMapper artifactMapper;
    @Resource
    private DecisionArtifactComponentMapper componentMapper;
    @Resource
    private ArtifactDeploymentMapper deploymentMapper;
    @Resource
    private ArtifactResourceBindingMapper bindingMapper;
    @Resource
    private RuntimeCompatibilityService compatibilityService;
    @Resource
    private RuleDefinitionService definitionService;
    @Resource
    private RuleProjectMapper projectMapper;
    @Resource
    private RuleLifecycleService lifecycleService;
    @Resource private com.hengshucredit.rule.server.mapper.RuleVersionBindingMapper versionBindingMapper;
    @Resource
    private RuleVariableMapper variableMapper;
    @Resource
    private RuleModelMapper modelMapper;
    @Resource
    private RuleFunctionMapper functionMapper;
    @Resource
    private RuleDataObjectMapper dataObjectMapper;
    @Resource
    private RuleExternalApiConfigMapper externalApiConfigMapper;
    @Resource
    private RuleExternalDatasourceMapper externalDatasourceMapper;
    @Resource
    private RuleDbDatasourceMapper dbDatasourceMapper;
    @Resource
    private RuleSftpDatasourceMapper sftpDatasourceMapper;
    @Resource
    private RuleListLibraryMapper listLibraryMapper;
    @Resource
    private OfflineResourceTransferService transferService;

    private final DecisionArtifactPackageCodec codec = new DecisionArtifactPackageCodec();

    /**
     * 核对上传摘要、原生代码权限及目标兼容性后保存制品和组件索引，重复导入时校验原件一致。
     *
     * @param bytes 上传的完整ZIP字节
     * @param expectedPackageDigest 调用方声明的包摘要，可省略
     * @param actor 记录本次操作的操作者标识
     * @return 制品标识、是否重复、兼容结论和待绑定组件
     */
    @Transactional
    public ArtifactImportResult importArtifact(byte[] bytes, String expectedPackageDigest, String actor) {
        if (consoleProjects != null) consoleProjects.requirePermission("rule:upload", null);
        DecisionArtifactPackageCodec.DecodedPackage decoded = codec.decode(bytes);
        requireNativePackagePermission(decoded.getArtifactPackage());
        if (expectedPackageDigest != null && !expectedPackageDigest.isBlank()
                && !expectedPackageDigest.equals(decoded.getPackageDigest())) {
            throw new IllegalArgumentException("制品包摘要与上传声明不一致");
        }
        packageModelType(decoded.getArtifactPackage());
        RuntimeCompatibilityService.CompatibilityReport compatibility =
                compatibility(decoded.getArtifactPackage());
        if (!compatibility.isCompatible()) {
            throw new IllegalArgumentException("目标运行时不兼容: " + compatibility.getErrors().get(0));
        }
        DecisionArtifact existing = findArtifactByDigest(decoded.getArtifactDigest());
        if (existing != null) {
            if (!decoded.getPackageDigest().equals(existing.getPackageDigest())) {
                throw new IllegalArgumentException("相同制品摘要对应不同包摘要");
            }
            return importResult(existing, decoded.getArtifactPackage(), compatibility, true);
        }

        DecisionArtifact artifact = new DecisionArtifact();
        artifact.setArtifactDigest(decoded.getArtifactDigest());
        artifact.setPackageDigest(decoded.getPackageDigest());
        artifact.setFormatVersion(DecisionArtifactPackage.FORMAT_VERSION);
        artifact.setManifestJson(manifestJson(decoded.getArtifactPackage(), decoded.getArtifactDigest()));
        DecisionArtifactPackage.Component validation =
                decoded.getArtifactPackage().getComponent("validation/report.json");
        artifact.setValidationReportJson(validation == null ? null
                : new String(validation.getContent(), java.nio.charset.StandardCharsets.UTF_8));
        artifact.setRuntimeConstraintsJson(CanonicalJson.write(Map.of(
                "source", "IMPORTED", "compatibility", compatibility)));
        artifact.setPackageContent(modelFiles == null ? bytes : modelFiles.artifactContent(decoded.getArtifactPackage(), bytes));
        artifact.setPackageSize((long) bytes.length);
        artifact.setCreateBy(actor);
        artifact.setCreateTime(LocalDateTime.now());
        insertArtifact(artifact);

        for (DecisionArtifactPackage.Component component
                : decoded.getArtifactPackage().getComponents().values()) {
            Map<String, Object> metadata = component.getMetadata();
            DecisionArtifactComponent record = new DecisionArtifactComponent();
            record.setArtifactId(artifact.getId());
            record.setComponentId(text(metadata.get("componentId"), "IMPORTED:" + component.getPath()));
            record.setComponentType(text(metadata.get("resourceType"), "RULE"));
            record.setSourceType(text(metadata.get("resourceType"), "IMPORTED"));
            record.setSourceId(longValue(metadata.get("resourceId")));
            record.setSourceVersion(integerValue(metadata.get("version")));
            record.setPackagePath(component.getPath());
            record.setMediaType(component.getMediaType());
            record.setContentDigest(Sha256Digests.bytes(component.getContent()));
            record.setContentSize((long) component.getContent().length);
            record.setMetadataJson(PythonArtifactModels.storedComponentMetadata(component, metadata));
            record.setCreateTime(LocalDateTime.now());
            insertComponent(record);
        }
        return importResult(artifact, decoded.getArtifactPackage(), compatibility, false);
    }

    /**
     * 在同一事务内核对目标规则与全部资源绑定，写入部署和逐项绑定记录，再激活对应规则。
     *
     * @param request 明确指定目标规则或新建选项的部署请求
     * @param actor 记录本次操作的操作者标识
     * @return 已经生效的目标部署记录
     */
    @Transactional
    public ArtifactDeployment deploy(ArtifactDeployRequest request, String actor) {
        validateRequest(request);
        if (Boolean.TRUE.equals(request.getCreateRule())) {
            if (consoleProjects != null) {
                consoleProjects.requirePermission("rule:deploy", request.getTargetProjectId());
                consoleProjects.requirePermission("rule:create", request.getTargetProjectId());
            }
        } else if (consoleResources != null) {
            consoleResources.require("RULE", request.getTargetDefinitionId(), "deploy");
            consoleResources.require("RULE", request.getTargetDefinitionId(), "edit");
        }
        DecisionArtifact artifact = loadArtifact(request.getArtifactId());
        if (artifact == null) throw new IllegalArgumentException("决策制品不存在");
        DecisionArtifactPackageCodec.DecodedPackage decoded = decodeStoredArtifact(artifact);
        requireNativePackagePermission(decoded.getArtifactPackage());
        String modelType = packageModelType(decoded.getArtifactPackage());
        var model = decoded.getArtifactPackage().getComponent("rule/model.json");
        if (model != null) ResourceCodeValidation.requireValid(ResourceCodeValidation.designer(modelType,
                new String(model.getContent(), java.nio.charset.StandardCharsets.UTF_8)));
        if (!blank(request.getTargetModelType()) && !modelType.equals(normalizeModelType(request.getTargetModelType()))) {
            throw new IllegalArgumentException("目标模型类型必须与制品一致，请使用制品提供的类型");
        }
        RuntimeCompatibilityService.CompatibilityReport compatibility =
                compatibility(decoded.getArtifactPackage());
        if (!compatibility.isCompatible()) {
            throw new IllegalArgumentException("目标运行时不兼容: " + compatibility.getErrors().get(0));
        }

        Long definitionId;
        Long targetProjectId;
        if (Boolean.TRUE.equals(request.getCreateRule())) {
            targetProjectId = request.getTargetProjectId();
            validateTargetProject(targetProjectId);
            ArtifactDeployRequest derived = new ArtifactDeployRequest();
            org.springframework.beans.BeanUtils.copyProperties(request, derived);
            derived.setTargetModelType(modelType);
            definitionId = createTargetDefinition(derived);
        } else {
            RuleDefinition target = loadDefinition(request.getTargetDefinitionId());
            if (target == null) throw new IllegalArgumentException("显式指定的目标规则不存在");
            if (Integer.valueOf(-1).equals(target.getStatus())) throw new IllegalArgumentException("目标规则已删除，不能部署制品");
            if (!modelType.equals(normalizeModelType(target.getModelType()))) {
                throw new IllegalArgumentException("目标规则类型与制品不一致，请选择相同类型的规则或创建目标规则");
            }
            definitionId = target.getId();
            targetProjectId = target.getProjectId();
            if (targetProjectId == null && "GLOBAL".equalsIgnoreCase(target.getScope())) targetProjectId = 0L;
            if (request.getTargetProjectId() != null && !request.getTargetProjectId().equals(targetProjectId)) {
                throw new IllegalArgumentException("目标规则不属于所选择的目标项目");
            }
            validateTargetProject(targetProjectId);
        }

        for (var component : decoded.getArtifactPackage().getComponents().values()) {
            var python = PythonArtifactModels.component(component);
            if (python != null) modelService.requireApprovedPythonArtifact(python, targetProjectId);
        }
        Map<String, String> requirements = bindingRequirements(decoded.getArtifactPackage());
        Map<String, Long> requestedBindings = request.getBindings() == null
                ? Collections.emptyMap() : request.getBindings();
        Set<String> missing = new LinkedHashSet<>(requirements.keySet());
        missing.removeAll(requestedBindings.keySet());
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("缺少显式资源绑定: " + missing);
        }
        Set<String> unknown = new LinkedHashSet<>(requestedBindings.keySet());
        unknown.removeAll(requirements.keySet());
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("包含制品未声明的资源绑定: " + unknown);
        }
        for (Map.Entry<String, String> requirement : requirements.entrySet()) {
            Long targetId = requestedBindings.get(requirement.getKey());
            if (targetId == null) throw new IllegalArgumentException("绑定目标 ID 不能为空: " + requirement.getKey());
            validateTargetBinding(requirement.getValue(), targetId, targetProjectId);
        }
        for (var reference : ruleReferences(decoded.getArtifactPackage())) {
            if (!"FIXED".equals(reference.getVersionMode())) continue;
            var target = versionBindingMapper.selectById(requestedBindings.get("RULE_VERSION:" + reference.getVersionBindingId()));
            if (target == null || !java.util.Objects.equals(target.getDefinitionId(), requestedBindings.get("RULE:" + reference.getRefId())))
                throw new IllegalArgumentException("指定版本绑定不属于所绑定的规则");
        }

        ArtifactDeployment deployment = new ArtifactDeployment();
        deployment.setArtifactId(artifact.getId());
        deployment.setEnvironmentCode(request.getEnvironmentCode());
        deployment.setTargetDefinitionId(definitionId);
        deployment.setCreateRule(Boolean.TRUE.equals(request.getCreateRule()) ? 1 : 0);
        deployment.setStatus("DEPLOYED");
        deployment.setCompatibilityReportJson(CanonicalJson.write(compatibility));
        deployment.setBindingReportJson(CanonicalJson.write(requestedBindings));
        deployment.setDeployBy(actor);
        deployment.setDeployTime(LocalDateTime.now());
        deployment.setCreateTime(LocalDateTime.now());
        insertDeployment(deployment);

        for (Map.Entry<String, String> requirement : requirements.entrySet()) {
            ArtifactResourceBinding binding = new ArtifactResourceBinding();
            binding.setDeploymentId(deployment.getId());
            binding.setComponentId(requirement.getKey());
            binding.setResourceType(requirement.getValue());
            binding.setTargetResourceId(requestedBindings.get(requirement.getKey()));
            binding.setBindingDigest(Sha256Digests.text(CanonicalJson.write(Map.of(
                    "componentId", requirement.getKey(),
                    "resourceType", requirement.getValue(),
                    "targetResourceId", requestedBindings.get(requirement.getKey())))));
            binding.setCreateTime(LocalDateTime.now());
            insertBinding(binding);
        }
        activateImportedArtifact(artifact.getId(), definitionId, actor);
        return deployment;
    }

    /**
     * 下载前检查规则及各组件的访问权限，涉及模型原件时追加下载权限校验。
     *
     * @param artifactId 决策制品主键
     * @return 带原件内容的制品查询结果
     */
    public DecisionArtifact getArtifact(Long artifactId) {
        DecisionArtifact artifact = loadArtifact(artifactId);
        requireArtifactAccess(artifact, true);
        return artifact;
    }

    /**
     * 导入或部署前检查 Python 模型的管理权限及绑定签名，并核验普通与固定版本原生函数的使用权限。
     *
     * @param artifactPackage 已组装的决策制品包
     */
    private void requireNativePackagePermission(DecisionArtifactPackage artifactPackage) {
        for (var component : artifactPackage.getComponents().values()) {
            var python = PythonArtifactModels.component(component);
            if (python != null) {
                if (modelService == null) throw new IllegalArgumentException("当前部署未配置 Python 模型");
                modelService.requirePythonManagement();
                modelService.verifyPythonBinding(python);
            }
            if (nativeFunctions == null) continue;
            String type = String.valueOf(component.getMetadata().get("resourceType"));
            if ("FUNCTION".equals(type)) nativeFunctions.requireNativePermission(com.alibaba.fastjson.JSON.parseObject(component.getContent(), com.hengshucredit.rule.model.entity.RuleFunction.class));
            if ("RESOURCE_VERSION".equals(type)) {
                var snapshot = com.alibaba.fastjson.JSON.parseObject(component.getContent());
                if ("FUNCTION".equals(snapshot.getString("refType"))) nativeFunctions.requireNativePermission(snapshot.getObject("payload", com.hengshucredit.rule.model.entity.RuleFunction.class));
            }
        }
    }

    /**
     * 按本地规则或导入来源校验制品和组件访问权限，下载时进一步核对模型原件授权。
     *
     * @param artifact 含归档内容的制品记录
     * @param download 是否需要取得完整归档原件
     */
    private void requireArtifactAccess(DecisionArtifact artifact, boolean download) {
        if (accessGuard == null || artifact == null || artifact.getPackageContent() == null) return;
        accessGuard.require("rule:view");
        boolean local = artifact.getDefinitionId() != null && artifact.getDefinitionId() > 0;
        if (local && consoleResources != null) consoleResources.require("RULE", artifact.getDefinitionId(), download ? "download" : "view");
        if (!local && consoleProjects != null) consoleProjects.requirePermission(download ? "rule:download" : "rule:view", null);
        for (var component : codec.decode(artifact.getPackageContent()).getArtifactPackage().getComponents().values()) {
            String type = String.valueOf(component.getMetadata().get("resourceType"));
            var python = download ? PythonArtifactModels.component(component) : null;
            if (python != null) {
                if (modelService == null) throw new IllegalStateException("Python 模型原件的下载授权不可用");
                modelService.requirePythonManagement();
                if (consoleProjects != null) consoleProjects.requirePermission("model:download", python.getProjectId());
            }
            if ("BINDING".equals(type)) {
                var binding = com.alibaba.fastjson.JSON.parseObject(component.getContent());
                accessGuard.requireResource(binding.getString("targetResourceType"), "view");
                requireComponentAccess(local, binding.getString("targetResourceType"), binding.getLong("sourceResourceId"));
            } else if (Set.of("VARIABLE", "CONSTANT", "MODEL", "FUNCTION", "RULE", "DATA_OBJECT", "DATA_OBJECT_ROOT").contains(type)) {
                accessGuard.requireResource(type, "view");
                Object id = component.getMetadata().get("resourceId");
                if (download && "MODEL".equals(type)) {
                    if (local && consoleResources != null) consoleResources.require("MODEL", id instanceof Number n ? n.longValue() : null, "download");
                    if (!local && consoleProjects != null) consoleProjects.requirePermission("model:download", null);
                }
                requireComponentAccess(local, "DATA_OBJECT".equals(type) ? "DATA_FIELD" : type, id instanceof Number number ? number.longValue() : null);
            } else if ("RESOURCE_VERSION".equals(type)) {
                var version = com.alibaba.fastjson.JSON.parseObject(component.getContent());
                String refType = version.getString("refType");
                if (refType == null) throw new IllegalArgumentException("制品资源版本缺少引用类型");
                accessGuard.requireResource(refType, "view");
                requireComponentAccess(local, "DATA_OBJECT".equals(refType) ? "DATA_FIELD" : refType, version.getLong("refId"));
            }
        }
    }

    /**
     * 本地组件按稳定主键检查资源可见性，导入组件按目标环境的模块权限核验。
     *
     * @param local 是否有本地来源规则
     * @param type 用于授权的实际资源类型
     * @param id 来源资源主键
     */
    private void requireComponentAccess(boolean local, String type, Long id) {
        if (local && consoleResources != null) consoleResources.require(type, id, "view");
        if (!local && consoleProjects != null) consoleProjects.requirePermission(
                com.hengshucredit.rule.server.security.ConsoleAccessGuard.resourceModule(type) + ":view", null);
    }

    /**
     * 定位制品对应的源规则，以该规则为根导出配置迁移包。
     *
     * @param artifactId 决策制品主键
     * @param includeDependencies 是否一并导出依赖资源
     * @param output 已授权下载的归档流
     * @return 写入的迁移清单
     */
    public TransferBundle migrationPackage(Long artifactId, boolean includeDependencies, java.io.OutputStream output)
            throws java.io.IOException {
        DecisionArtifact artifact = loadArtifact(artifactId);
        if (artifact == null || transferService == null) {
            throw new IllegalArgumentException("决策制品不存在或暂不支持配置迁移包");
        }
        requireArtifactAccess(artifact, true);
        Long definitionId = artifact.getDefinitionId();
        if (definitionId == null && artifact.getPackageContent() != null) {
            Object value = codec.decode(artifact.getPackageContent()).getArtifactPackage()
                    .getMetadata().get("definitionId");
            if (value instanceof Number number) definitionId = number.longValue();
            else if (value != null) {
                try { definitionId = Long.valueOf(String.valueOf(value)); }
                catch (RuntimeException ignored) { }
            }
        }
        if (definitionId == null) throw new IllegalArgumentException("决策制品缺少源规则定义");
        return transferService.writeExport(new TransferExportRequest(
                List.of(new TransferRootRequest("RULE", definitionId)), includeDependencies), output);
    }

    /**
     * 在查看权限核验后组装审计信息，避免把归档正文返回给详情页。
     *
     * @param artifactId 决策制品主键
     * @return 来源、摘要、兼容约束、创建信息及组件清单
     */
    public Map<String, Object> describeArtifact(Long artifactId) {
        DecisionArtifact artifact = loadArtifact(artifactId);
        requireArtifactAccess(artifact, false);
        if (artifact == null) throw new IllegalArgumentException("决策制品不存在");
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("id", artifact.getId());
        detail.put("definitionId", artifact.getDefinitionId());
        detail.put("revisionId", artifact.getRevisionId());
        detail.put("artifactDigest", artifact.getArtifactDigest());
        detail.put("packageDigest", artifact.getPackageDigest());
        detail.put("formatVersion", artifact.getFormatVersion());
        detail.put("manifestJson", artifact.getManifestJson());
        detail.put("validationReportJson", artifact.getValidationReportJson());
        detail.put("runtimeConstraintsJson", artifact.getRuntimeConstraintsJson());
        detail.put("packageSize", artifact.getPackageSize());
        detail.put("createBy", artifact.getCreateBy());
        detail.put("createTime", artifact.getCreateTime());
        detail.put("components", loadComponents(artifactId));
        return detail;
    }

    /**
     * 核实制品存在后读取历次部署。
     *
     * @param artifactId 决策制品主键
     * @return 按最新部署优先排列的记录列表
     */
    public List<ArtifactDeployment> listDeployments(Long artifactId) {
        if (loadArtifact(artifactId) == null) throw new IllegalArgumentException("决策制品不存在");
        return safe(loadDeployments(artifactId));
    }

    /**
     * 查询单次部署保存的显式映射，供核对资源去向。
     *
     * @param deploymentId 目标环境中的制品部署主键
     * @return 按记录主键排序的组件绑定列表
     */
    public List<ArtifactResourceBinding> listBindings(Long deploymentId) {
        if (deploymentId == null) throw new IllegalArgumentException("deploymentId 不能为空");
        return safe(loadBindings(deploymentId));
    }

    /**
     * 为部署表单准备绑定项及同编码候选。建议值只用于展示，提交仍需显式指定目标主键。
     *
     * @param artifactId 决策制品主键
     * @param targetProjectId 目标项目主键，零表示全局
     * @return 制品类型、绑定需求、候选资源和建议主键
     */
    public Map<String, Object> deploymentOptions(Long artifactId, Long targetProjectId) {
        DecisionArtifact artifact = loadArtifact(artifactId);
        if (artifact == null) throw new IllegalArgumentException("决策制品不存在");
        DecisionArtifactPackage artifactPackage = decodeStoredArtifact(artifact).getArtifactPackage();
        String modelType = packageModelType(artifactPackage);
        List<Map<String, Object>> requirements = new ArrayList<>();
        for (Map.Entry<String, String> requirement : bindingRequirements(artifactPackage).entrySet()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("componentId", requirement.getKey());
            item.put("resourceType", requirement.getValue());
            String candidateType = candidateType(requirement.getValue());
            Map<String, Object> source = sourceIdentity(artifactPackage, requirement.getKey());
            if (source.get("code") == null && transferService != null) {
                Long sourceId = sourceResourceId(artifactPackage, requirement.getKey());
                Map<String, String> identity = transferService.sourceIdentity(candidateType(requirement.getValue()), sourceId);
                source.put("code", identity.get("code"));
                source.put("name", identity.get("name"));
            }
            item.put("sourceCode", source.get("code"));
            item.put("sourceName", source.get("name"));
            List<Map<String, Object>> candidates = transferService == null ? List.of()
                    : transferService.targetCandidates(candidateType, (String) source.get("code"), targetProjectId);
            item.put("candidates", candidates);
            item.put("suggestedTargetId", source.get("code") != null && !candidates.isEmpty()
                    ? candidates.get(0).get("id") : null);
            item.put("sameCodeCandidateCount", candidates.size());
            requirements.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("artifactId", artifactId);
        result.put("modelType", modelType);
        result.put("requirements", requirements);
        return result;
    }

    /**
     * 将清单中的资源类型转换为迁移服务的候选分类。
     *
     * @param resourceType 被引用的资源类型
     * @return 对应的候选检索类型
     */
    private String candidateType(String resourceType) {
        if ("DB_DATASOURCE".equals(resourceType)) return "DATABASE";
        if ("SFTP_DATASOURCE".equals(resourceType)) return "SFTP";
        if ("DATA_OBJECT_ROOT".equals(resourceType)) return "DATA_OBJECT";
        return resourceType;
    }

    /**
     * 取得绑定源的展示编码与名称，旧规则缺少元数据时从组件正文读取。
     *
     * @param artifactPackage 已组装的决策制品包
     * @param componentId 清单中唯一的组件标识
     * @return 仅供展示和候选提示的来源信息
     */
    private Map<String, Object> sourceIdentity(DecisionArtifactPackage artifactPackage, String componentId) {
        for (DecisionArtifactPackage.Component component : artifactPackage.getComponents().values()) {
            Map<String, Object> metadata = component.getMetadata();
            if (!componentId.equals(metadata.get("componentId"))) continue;
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("code", metadata.get("sourceResourceCode"));
            result.put("name", metadata.get("sourceResourceName"));
            if (result.get("code") == null) result.put("code", metadata.get("ruleCode"));
            if (result.get("name") == null) result.put("name", metadata.get("ruleName"));
            if (result.get("code") == null && "RULE".equals(metadata.get("resourceType"))) {
                Map<String, Object> content = CanonicalJson.readMap(new String(component.getContent(), java.nio.charset.StandardCharsets.UTF_8));
                result.put("code", content.get("ruleCode"));
                result.put("name", content.get("ruleName"));
            }
            return result;
        }
        return new LinkedHashMap<>();
    }

    /**
     * 查询指定组件的原资源主键，用于补充缺失的候选展示信息。
     *
     * @param artifactPackage 已组装的决策制品包
     * @param componentId 清单中唯一的组件标识
     * @return 可解析的来源主键，缺失或格式异常时为空
     */
    private Long sourceResourceId(DecisionArtifactPackage artifactPackage, String componentId) {
        for (DecisionArtifactPackage.Component component : artifactPackage.getComponents().values()) {
            Map<String, Object> metadata = component.getMetadata();
            if (!componentId.equals(metadata.get("componentId"))) continue;
            Object value = metadata.get("sourceResourceId");
            if (value instanceof Number number) return number.longValue();
            try { return value == null ? null : Long.valueOf(String.valueOf(value)); }
            catch (RuntimeException ignored) { return null; }
        }
        return null;
    }

    /**
     * 为首次和重复导入统一生成后续部署所需信息。
     *
     * @param artifact 含归档内容的制品记录
     * @param artifactPackage 已组装的决策制品包
     * @param compatibility 目标运行时兼容性报告
     * @param duplicate 是否复用了既有制品
     * @return 包含兼容性及显式绑定需求的导入结果
     */
    private ArtifactImportResult importResult(DecisionArtifact artifact,
                                              DecisionArtifactPackage artifactPackage,
                                              RuntimeCompatibilityService.CompatibilityReport compatibility,
                                              boolean duplicate) {
        ArtifactImportResult result = new ArtifactImportResult();
        result.setArtifactId(artifact.getId());
        result.setArtifactDigest(artifact.getArtifactDigest());
        result.setPackageDigest(artifact.getPackageDigest());
        result.setModelType(packageModelType(artifactPackage));
        result.setDuplicate(duplicate);
        result.setCompatible(compatibility.isCompatible());
        result.setCompatibilityReportJson(CanonicalJson.write(compatibility));
        result.setRequiredBindingComponentIds(new ArrayList<>(bindingRequirements(artifactPackage).keySet()));
        return result;
    }

    /**
     * 检查制品主键、保留字与目标选择，新建和使用既有规则必须二选一。
     *
     * @param request 明确指定目标规则或新建选项的部署请求
     */
    private void validateRequest(ArtifactDeployRequest request) {
        if (request == null || request.getArtifactId() == null) {
            throw new IllegalArgumentException("artifactId 不能为空");
        }
        boolean create = Boolean.TRUE.equals(request.getCreateRule());
        ReservedContentCode.requireAllowed(request.getEnvironmentCode());
        if (create) ReservedContentCode.requireAllowed(request.getTargetRuleCode());
        if (create == (request.getTargetDefinitionId() != null)) {
            throw new IllegalArgumentException("必须且只能选择 createRule=true 或显式 targetDefinitionId");
        }
        if (create && (blank(request.getTargetRuleCode()) || blank(request.getTargetRuleName())
                || request.getTargetProjectId() == null)) {
            throw new IllegalArgumentException("新建目标规则必须显式提供项目、规则编码和名称");
        }
    }

    /**
     * 区分显式全局目标与项目目标，锁定项目并拒绝不存在或已删除的项目。
     *
     * @param projectId 目标项目主键，零表示全局
     */
    private void validateTargetProject(Long projectId) {
        if (projectId == null || projectId < 0) throw new IllegalArgumentException("目标项目无效，请明确选择项目或全局作用范围");
        if (projectId == 0) return;
        RuleProject project = loadProject(projectId);
        if (project == null || Integer.valueOf(-1).equals(project.getStatus())) {
            throw new IllegalArgumentException("目标项目不存在或已删除");
        }
    }

    /**
     * 解码数据库归档，并将计算出的逻辑及原件摘要与存储记录逐项比较。
     *
     * @param artifact 含归档内容的制品记录
     * @return 两个摘要均匹配的解码结果
     */
    private DecisionArtifactPackageCodec.DecodedPackage decodeStoredArtifact(DecisionArtifact artifact) {
        DecisionArtifactPackageCodec.DecodedPackage decoded = codec.decode(artifact.getPackageContent());
        if (!java.util.Objects.equals(artifact.getArtifactDigest(), decoded.getArtifactDigest())
                || !java.util.Objects.equals(artifact.getPackageDigest(), decoded.getPackageDigest())) {
            throw new IllegalArgumentException("数据库中的决策制品摘要校验失败");
        }
        return decoded;
    }

    /**
     * 从制品清单取得受支持的设计器类型，缺失时拒绝由目标请求猜测。
     *
     * @param artifactPackage 已组装的决策制品包
     * @return 清单中声明的规范模型类型
     */
    private String packageModelType(DecisionArtifactPackage artifactPackage) {
        Object raw = artifactPackage.getMetadata().get("modelType");
        String type = raw instanceof String value ? value : "";
        if (!MODEL_TYPES.contains(type)) {
            throw new IllegalArgumentException("制品缺少受支持的规范模型类型，请从原环境重新导出");
        }
        return type;
    }

    /**
     * 比较目标类型前去除首尾空白并按固定区域转大写。
     *
     * @param value 目标规则声明的设计器类型
     * @return 用于枚举比较的模型类型码，空值转为空串
     */
    private String normalizeModelType(String value) { return value == null ? "" : value.trim().toUpperCase(Locale.ROOT); }

    /**
     * 合并规则、固定规则版本及显式绑定组件的要求，缺少版本主键或重复声明时终止部署。
     *
     * @param artifactPackage 已组装的决策制品包
     * @return 组件标识到目标资源类型的有序映射
     */
    private Map<String, String> bindingRequirements(DecisionArtifactPackage artifactPackage) {
        Map<String, String> result = new java.util.TreeMap<>();
        for (var reference : ruleReferences(artifactPackage)) {
            result.put("RULE:" + reference.getRefId(), "RULE");
            if ("FIXED".equals(reference.getVersionMode())) {
                if (reference.getVersionBindingId() == null) throw new IllegalArgumentException("制品指定版本缺少绑定 ID");
                result.put("RULE_VERSION:" + reference.getVersionBindingId(), "RULE_VERSION");
            }
        }
        for (DecisionArtifactPackage.Component component : artifactPackage.getComponents().values()) {
            Map<String, Object> metadata = component.getMetadata();
            if (!"EXPLICIT_BINDING".equals(metadata.get("embeddingMode"))) continue;
            String componentId = text(metadata.get("componentId"), null);
            String targetType = text(metadata.get("targetResourceType"), null);
            if (componentId == null || targetType == null) {
                throw new IllegalArgumentException("显式绑定组件缺少 componentId 或 targetResourceType: "
                        + component.getPath());
            }
            if (result.put(componentId, targetType) != null) {
                throw new IllegalArgumentException("显式绑定组件 ID 重复: " + componentId);
            }
        }
        return result;
    }

    /**
     * 从冻结设计内容提取含稳定主键的嵌套规则引用。
     *
     * @param artifactPackage 已组装的决策制品包
     * @return 部署时需要重新绑定的规则引用列表
     */
    private List<com.hengshucredit.rule.server.service.OperandDependencyCollector.Reference> ruleReferences(DecisionArtifactPackage artifactPackage) {
        DecisionArtifactPackage.Component model = artifactPackage.getComponent("rule/model.json");
        if (model == null) return Collections.emptyList();
        return com.hengshucredit.rule.server.service.OperandDependencyCollector.collectReferences(
                com.alibaba.fastjson.JSON.parse(new String(model.getContent(), java.nio.charset.StandardCharsets.UTF_8)))
                .stream().filter(ref -> "RULE".equals(ref.getRefType()) && ref.getRefId() != null).toList();
    }

    /**
     * 按实际组件内容补算摘要和大小，为导入记录构建审计清单。
     *
     * @param artifactPackage 已组装的决策制品包
     * @param digest 已验证的逻辑制品摘要
     * @return 含来源元数据和组件详情的规范 JSON 文本
     */
    private String manifestJson(DecisionArtifactPackage artifactPackage, String digest) {
        List<Map<String, Object>> components = new ArrayList<>();
        for (DecisionArtifactPackage.Component component : artifactPackage.getComponents().values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("path", component.getPath());
            item.put("mediaType", component.getMediaType());
            item.put("size", component.getContent().length);
            item.put("digest", Sha256Digests.bytes(component.getContent()));
            item.put("metadata", component.getMetadata());
            components.add(item);
        }
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("formatVersion", DecisionArtifactPackage.FORMAT_VERSION);
        manifest.put("artifactDigest", digest);
        manifest.put("metadata", artifactPackage.getMetadata());
        manifest.put("components", components);
        return CanonicalJson.write(manifest);
    }

    /**
     * 校验目标规则名称及模型类型等可选配置。
     *
     * @param value 待检查的文本
     * @return 值为空或仅有空白字符时为真
     */
    private boolean blank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * 提取组件描述中的文本，旧包缺少字段时补入约定值。
     *
     * @param value 清单属性
     * @param fallback 属性缺失时采用的文本
     * @return 原值的字符串形式或后备值
     */
    private String text(Object value, String fallback) {
        return value == null ? fallback : value.toString();
    }

    /**
     * 将可选数值元数据转换为来源资源主键。
     *
     * @param value 组件的来源标识
     * @return 长整型主键，非数值时为空
     */
    private Long longValue(Object value) {
        return value instanceof Number number ? number.longValue() : null;
    }

    /**
     * 从可选元数据读取来源版本，兼容未记录版本的旧包。
     *
     * @param value 组件声明的来源版本
     * @return 整型版本号，非数值时为空
     */
    private Integer integerValue(Object value) {
        return value instanceof Number number ? number.intValue() : null;
    }

    /**
     * 导入与实际部署前都按目标运行环境重新检查制品要求。
     *
     * @param artifactPackage 已组装的决策制品包
     * @return 阻止部署的错误和可接受的警告
     */
    protected RuntimeCompatibilityService.CompatibilityReport compatibility(
            DecisionArtifactPackage artifactPackage) {
        return compatibilityService.validate(artifactPackage);
    }

    /**
     * 按逻辑内容查找既有记录并按需恢复共享归档，供重复导入核对。
     *
     * @param digest 逻辑清单摘要
     * @return 匹配的制品，未命中时为空
     */
    protected DecisionArtifact findArtifactByDigest(String digest) {
        return ModelFileStore.hydrated(modelFiles, artifactMapper.selectOne(new LambdaQueryWrapper<DecisionArtifact>()
                .eq(DecisionArtifact::getArtifactDigest, digest).last("LIMIT 1")));
    }

    /**
     * 根据制品主键查询记录并恢复外部存储的原件。
     *
     * @param artifactId 决策制品主键
     * @return 包含完整归档内容的制品，未命中时为空
     */
    protected DecisionArtifact loadArtifact(Long artifactId) {
        return ModelFileStore.hydrated(modelFiles, artifactMapper.selectById(artifactId));
    }

    /**
     * 保存通过核验的导入记录，供后续组件关联。
     *
     * @param artifact 含归档内容的制品记录
     */
    protected void insertArtifact(DecisionArtifact artifact) {
        artifactMapper.insert(artifact);
    }

    /**
     * 将组件的来源、大小和可核验摘要写入本地索引。
     *
     * @param component 关联导入制品的组件记录
     */
    protected void insertComponent(DecisionArtifactComponent component) {
        componentMapper.insert(component);
    }

    /**
     * 部署到既有规则时锁定目标行，防止类型或所属项目并发变化。
     *
     * @param definitionId 规则定义主键
     * @return 目标定义，未找到时为空
     */
    protected RuleDefinition loadDefinition(Long definitionId) {
        return definitionService.getOne(new LambdaQueryWrapper<RuleDefinition>()
                .eq(RuleDefinition::getId, definitionId).last("FOR UPDATE"));
    }

    /**
     * 在部署事务中锁定所选项目以复核状态。
     *
     * @param projectId 目标项目主键，零表示全局
     * @return 目标项目记录，未找到时为空
     */
    protected RuleProject loadProject(Long projectId) {
        return projectMapper.selectOne(new LambdaQueryWrapper<RuleProject>()
                .eq(RuleProject::getId, projectId).last("FOR UPDATE"));
    }

    /**
     * 仅在显式选择新建时，按请求中的项目、编码、名称和制品确认的类型初始化目标规则。
     *
     * @param request 明确指定目标规则或新建选项的部署请求
     * @return 新规则的稳定主键
     */
    protected Long createTargetDefinition(ArtifactDeployRequest request) {
        RuleDefinition definition = new RuleDefinition();
        definition.setProjectId(request.getTargetProjectId());
        definition.setRuleCode(request.getTargetRuleCode());
        definition.setRuleName(request.getTargetRuleName());
        definition.setModelType(request.getTargetModelType());
        definition.setDescription("由不可变决策制品跨环境创建");
        return definitionService.createWithContent(definition).getId();
    }

    /**
     * 检查绑定目标有效且范围相容。规则版本继续核对所属规则，外数接口继续核对所属数据源。
     *
     * @param targetResourceType 清单要求的目标资源类型
     * @param targetResourceId 用户明确选定的目标资源主键
     * @param targetProjectId 目标项目主键，零表示全局
     */
    protected void validateTargetBinding(String targetResourceType, Long targetResourceId,
                                         Long targetProjectId) {
        switch (targetResourceType) {
            case "RULE" -> {
                RuleDefinition rule = definitionService.getById(targetResourceId);
                assertActiveAndOwned(rule == null ? null : rule.getStatus(), rule == null ? null : rule.getScope(),
                        rule == null ? null : rule.getProjectId(), targetProjectId, targetResourceType);
            }
            case "RULE_VERSION" -> {
                var binding = versionBindingMapper.selectById(targetResourceId);
                if (binding == null || !Integer.valueOf(1).equals(binding.getStatus())) throw new IllegalArgumentException("指定版本不存在或已下线");
                validateTargetBinding("RULE", binding.getDefinitionId(), targetProjectId);
            }
            case "VARIABLE" -> {
                RuleVariable resource = variableMapper.selectById(targetResourceId);
                assertActiveAndOwned(resource == null ? null : resource.getStatus(),
                        resource == null ? null : resource.getScope(),
                        resource == null ? null : resource.getProjectId(), targetProjectId, targetResourceType);
            }
            case "MODEL" -> {
                RuleModel resource = modelMapper.selectById(targetResourceId);
                assertActiveAndOwned(resource == null ? null : resource.getStatus(),
                        resource == null ? null : resource.getScope(),
                        resource == null ? null : resource.getProjectId(), targetProjectId, targetResourceType);
            }
            case "FUNCTION" -> {
                RuleFunction resource = functionMapper.selectById(targetResourceId);
                assertActiveAndOwned(resource == null ? null : resource.getStatus(),
                        resource == null ? null : resource.getScope(),
                        resource == null ? null : resource.getProjectId(), targetProjectId, targetResourceType);
            }
            case "DATA_OBJECT_ROOT" -> {
                RuleDataObject resource = dataObjectMapper.selectById(targetResourceId);
                assertActiveAndOwned(resource == null ? null : resource.getStatus(),
                        resource == null ? null : resource.getScope(),
                        resource == null ? null : resource.getProjectId(), targetProjectId, targetResourceType);
            }
            case "DB_DATASOURCE" -> {
                RuleDbDatasource resource = dbDatasourceMapper.selectById(targetResourceId);
                assertActiveAndOwned(resource == null ? null : resource.getStatus(),
                        resource == null ? null : resource.getScope(),
                        resource == null ? null : resource.getProjectId(), targetProjectId, targetResourceType);
            }
            case "SFTP" -> {
                RuleSftpDatasource resource = sftpDatasourceMapper.selectById(targetResourceId);
                assertActiveAndOwned(resource == null ? null : resource.getStatus(),
                        resource == null ? null : resource.getScope(),
                        resource == null ? null : resource.getProjectId(), targetProjectId, targetResourceType);
            }
            case "LIST_LIBRARY" -> {
                RuleListLibrary resource = listLibraryMapper.selectById(targetResourceId);
                assertActiveAndOwned(resource == null ? null : resource.getStatus(),
                        resource == null ? null : resource.getScope(),
                        resource == null ? null : resource.getProjectId(), targetProjectId, targetResourceType);
            }
            case "EXTERNAL_API" -> {
                RuleExternalApiConfig api = externalApiConfigMapper.selectById(targetResourceId);
                if (api == null || !active(api.getStatus())) {
                    throw new IllegalArgumentException("绑定目标不存在或已停用: EXTERNAL_API:" + targetResourceId);
                }
                RuleExternalDatasource datasource = externalDatasourceMapper.selectById(api.getDatasourceId());
                assertActiveAndOwned(datasource == null ? null : datasource.getStatus(),
                        datasource == null ? null : datasource.getScope(),
                        datasource == null ? null : datasource.getProjectId(), targetProjectId, targetResourceType);
            }
            default -> throw new IllegalArgumentException("不支持的目标绑定资源类型: " + targetResourceType);
        }
    }

    /**
     * 检查资源处于启用状态且作用范围允许目标项目访问，兼容未声明范围的历史记录。
     *
     * @param status 目标资源状态
     * @param scope 全局或项目范围
     * @param ownerProjectId 目标资源所属项目主键
     * @param targetProjectId 目标项目主键，零表示全局
     * @param type 错误提示使用的目标资源类型
     */
    private void assertActiveAndOwned(Integer status, String scope, Long ownerProjectId,
                                      Long targetProjectId, String type) {
        if (!active(status) || !(scope == null || "GLOBAL".equalsIgnoreCase(scope)
                || (ownerProjectId != null && ownerProjectId.equals(targetProjectId)))) {
            throw new IllegalArgumentException("绑定目标不存在、已停用或不属于目标项目: " + type);
        }
    }

    /**
     * 判断绑定对象能否在目标环境使用。
     *
     * @param status 数据库记录的资源状态
     * @return 只有状态值为 1 时返回真
     */
    private boolean active(Integer status) {
        return status != null && status == 1;
    }

    /**
     * 资源映射落库后交由规则生命周期服务在目标规则激活制品。
     *
     * @param artifactId 决策制品主键
     * @param definitionId 规则定义主键
     * @param actor 记录本次操作的操作者标识
     */
    protected void activateImportedArtifact(Long artifactId, Long definitionId, String actor) {
        lifecycleService.activateImportedArtifact(artifactId, definitionId, actor);
    }

    /**
     * 保存本次目标选择、操作者以及兼容和绑定报告，取得部署主键。
     *
     * @param deployment 待持久化的部署记录
     */
    protected void insertDeployment(ArtifactDeployment deployment) {
        deploymentMapper.insert(deployment);
    }

    /**
     * 保存单个组件的目标主键和绑定内容摘要，供实际执行时重新映射。
     *
     * @param binding 已关联部署主键的绑定记录
     */
    protected void insertBinding(ArtifactResourceBinding binding) {
        bindingMapper.insert(binding);
    }

    /**
     * 构建制品审计详情时按登记顺序读取组件。
     *
     * @param artifactId 决策制品主键
     * @return 按主键升序排列的组件索引
     */
    protected List<DecisionArtifactComponent> loadComponents(Long artifactId) {
        return componentMapper.selectList(new LambdaQueryWrapper<DecisionArtifactComponent>()
                .eq(DecisionArtifactComponent::getArtifactId, artifactId)
                .orderByAsc(DecisionArtifactComponent::getId));
    }

    /**
     * 追溯制品部署历史时优先显示最近记录。
     *
     * @param artifactId 决策制品主键
     * @return 按主键降序排列的部署记录
     */
    protected List<ArtifactDeployment> loadDeployments(Long artifactId) {
        return deploymentMapper.selectList(new LambdaQueryWrapper<ArtifactDeployment>()
                .eq(ArtifactDeployment::getArtifactId, artifactId)
                .orderByDesc(ArtifactDeployment::getId));
    }

    /**
     * 为部署详情按保存顺序加载资源映射。
     *
     * @param deploymentId 目标环境中的制品部署主键
     * @return 属于该次部署的绑定记录列表
     */
    protected List<ArtifactResourceBinding> loadBindings(Long deploymentId) {
        return bindingMapper.selectList(new LambdaQueryWrapper<ArtifactResourceBinding>()
                .eq(ArtifactResourceBinding::getDeploymentId, deploymentId)
                .orderByAsc(ArtifactResourceBinding::getId));
    }

    /**
     * 统一处理未返回集合的查询，便于直接遍历。
     *
     * @param <T> 查询记录类型
     * @param values 可为空的查询结果
     * @return 原查询结果或空列表
     */
    private <T> List<T> safe(List<T> values) {
        return values == null ? Collections.emptyList() : values;
    }
}
