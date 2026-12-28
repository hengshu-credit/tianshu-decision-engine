package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.service.ModelFileStore;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.dto.GovernanceDraftRequest;
import com.hengshucredit.rule.model.dto.GovernanceReviewRequest;
import com.hengshucredit.rule.model.dto.GovernanceSubmitRequest;
import com.hengshucredit.rule.model.dto.RuleLifecycleActionRequest;
import com.hengshucredit.rule.model.dto.RuleDraftSaveRequest;
import com.hengshucredit.rule.model.entity.GovernedResource;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import com.hengshucredit.rule.server.governance.GovernedResourceAdapter;
import com.hengshucredit.rule.server.governance.ResourceSnapshot;
import com.hengshucredit.rule.server.governance.GovernanceResourceTypes;
import com.hengshucredit.rule.server.governance.GovernanceSecretCodec;
import com.hengshucredit.rule.server.mapper.GovernedResourceMapper;
import com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper;
import com.hengshucredit.rule.server.mapper.RuleVersionBindingMapper;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import com.hengshucredit.rule.server.service.RuleDefinitionService;
import com.hengshucredit.rule.server.service.RuleDraftService;
import com.hengshucredit.rule.server.service.RuleLifecycleService;
import com.hengshucredit.rule.server.service.RuleProjectService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.hengshucredit.rule.server.governance.ResourceVersionLines;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 将已确认的离线包写入目标环境；过程复用治理审批及规则草稿机制。 */
@Service
public class OfflineResourceImportService {
    @Resource private ModelFileStore modelFiles;
    @Resource private TransferPythonModel pythonModels;
    @Resource private TransferSftpFiles sftpFiles;
    @Resource private com.hengshucredit.rule.server.security.ConsoleProjectAccess consoleProjects;
    @Resource private com.hengshucredit.rule.server.security.ConsoleResourceAccess consoleResources;
    @Resource private com.hengshucredit.rule.server.security.ConsoleAccessGuard accessGuard;
    @Resource private com.hengshucredit.rule.server.governance.GovernedResourceAdapterRegistry adapterRegistry;
    @Resource private GovernanceApprovalService approvalService;
    @Resource private GovernedResourceMapper governedResourceMapper;
    @Resource private GovernedResourceVersionMapper governedResourceVersionMapper;
    @Resource private RuleVersionBindingMapper ruleVersionBindingMapper;
    @Resource private com.hengshucredit.rule.server.mapper.RuleDefinitionMapper ruleDefinitionMapper;
    @Resource private RuleDefinitionService definitionService;
    @Resource private RuleLifecycleService lifecycleService;
    @Resource private com.hengshucredit.rule.server.service.RuleGovernanceSubmissionService ruleGovernanceSubmissionService;
    @Resource private RuleDraftService draftService;
    @Resource private RuleProjectService projectService;
    @Resource private GovernanceSecretCodec secretCodec;
    @Resource private com.hengshucredit.rule.server.governance.GovernanceResourceBootstrapService governanceBootstrapService;
    @jakarta.annotation.Resource private TransferFunctionLibraries functionLibraries;
    private final TransferBundleCodec codec = new TransferBundleCodec();
    @Resource private TransferVersionService versionTransfers;
    @Resource private TransferFixedVersionPlan fixedVersions;
    @Resource private TransferPageSettings pageSettings;
    @Resource private org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Resource private com.hengshucredit.rule.server.mapper.RuleBillingConfigMapper billingMapper;
    @Resource private TransferFunctionTargets functionTargets;
    @Resource private TransferProjectUpdate projectUpdates;
    @Resource private OfflineResourceTransferService transferService;

    /**
     * 校验迁移包并展开可兼容的历史规则绑定，按单包选项执行导入。
     *
     * @param bytes 迁移包原始字节
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param actor 当前操作人标识
     * @return 资源处理结果与目标身份映射
     */
    @Transactional
    public Map<String, Object> apply(byte[] bytes, TransferImportOptions options, String actor) {
        return apply(TransferArchivedRuleVersions.expand(codec.decodeDeferred(bytes)), options, actor, TransferInstallationBindings.Profile.EMPTY, false);
    }

    /**
     * 使用本机安装绑定导入已解析配置，默认关闭导入后核验和进度通知。
     *
     * @param decoded 已校验的迁移包清单及附件
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param actor 当前操作人标识
     * @param bindings 目标环境提供的本机配置绑定
     * @param preserveSourceScope 是否保留来源项目和共享全局资源的范围
     * @return 按资源汇总的导入结果
     */
    Map<String,Object> apply(TransferBundleCodec.Decoded decoded, TransferImportOptions options, String actor, TransferInstallationBindings.Profile bindings, boolean preserveSourceScope) {
        return apply(decoded, options, actor, bindings, preserveSourceScope, false, TransferProgress.NONE);
    }

    /**
     * 启用可选的进度上报和导入后核验，需要覆盖时在本次事务重新取得候选。
     *
     * @param decoded 已校验的迁移包清单及附件
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param actor 当前操作人标识
     * @param bindings 目标环境提供的本机配置绑定
     * @param preserveSourceScope 是否保留来源项目和共享全局资源的范围
     * @param verifyAfterImport 是否在写入后执行导入核验
     * @param progress 接收阶段进度和说明的回调
     * @return 导入回执及可选核验信息
     */
    Map<String,Object> apply(TransferBundleCodec.Decoded decoded, TransferImportOptions options, String actor,
                             TransferInstallationBindings.Profile bindings, boolean preserveSourceScope, boolean verifyAfterImport, TransferProgress progress) {
        return apply(decoded, options, actor, bindings, preserveSourceScope, verifyAfterImport, progress, null);
    }

    /**
     * 合集可传入同一事务、任何成员写入前已锁定的候选，保留成员自己的覆盖选择及跳过依赖。
     *
     * @param decoded 已校验的迁移包清单及附件
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param actor 当前操作人标识
     * @param bindings 目标环境提供的本机配置绑定
     * @param preserveSourceScope 是否保留来源项目和共享全局资源的范围
     * @param verifyAfterImport 是否在写入后执行导入核验
     * @param progress 接收阶段进度和说明的回调
     * @param frozenCandidates 写入前已锁定的覆盖候选，可为空
     * @return 本成员的处理明细及目标主键映射
     */
    Map<String,Object> apply(TransferBundleCodec.Decoded decoded, TransferImportOptions options, String actor,
                             TransferInstallationBindings.Profile bindings, boolean preserveSourceScope, boolean verifyAfterImport,
                             TransferProgress progress, List<TransferOverwriteCandidate> frozenCandidates) {
        return com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler.withTransferActions(() ->
                applyAuthorized(decoded, options, actor, bindings, preserveSourceScope, verifyAfterImport, progress, frozenCandidates));
    }

    /**
     * 在迁移授权上下文中先核对权限、附件、项目和覆盖证据，按依赖顺序写入资源，再应用附属配置。
     *
     * @param decoded 已校验的迁移包清单及附件
     * @param submitted 提交时确认的导入方案
     * @param actor 当前操作人标识
     * @param bindings 目标环境提供的本机配置绑定
     * @param preserveSourceScope 是否保留来源项目和共享全局资源的范围
     * @param verifyAfterImport 是否在写入后执行导入核验
     * @param progress 接收阶段进度和说明的回调
     * @param frozenCandidates 写入前已锁定的覆盖候选，可为空
     * @return 逐资源结果、目标 ID 和固定版本映射等回执信息
     */
    private Map<String,Object> applyAuthorized(TransferBundleCodec.Decoded decoded, TransferImportOptions submitted, String actor,
                             TransferInstallationBindings.Profile bindings, boolean preserveSourceScope, boolean verifyAfterImport,
                             TransferProgress progress, List<TransferOverwriteCandidate> frozenCandidates) {
        progress.report(1, "校验导入权限、目标范围和资源依赖");
        if (submitted == null) throw new IllegalArgumentException("请选择导入作用范围及目标项目");
        if (actor == null || actor.isBlank()) actor = ConsoleOperatorResolver.SYSTEM_CONSOLE;
        TransferBundle decodedBundle = decoded.bundle();
        var scoped = TransferImportScope.resolve(TransferSelection.select(decodedBundle, submitted),decodedBundle,submitted,projectUpdates);
        var selectedResources = decoded.sftpFiles().isEmpty() ? scoped : sftpFiles.bind(scoped, decoded.sftpFiles());
        var restoredFiles = new HashSet<String>();
        if (submitted.decisions()!=null && submitted.decisions().rows()!=null
                && submitted.decisions().rows().stream().anyMatch(row -> row.action().startsWith("OVERWRITE")))
            throw new IllegalArgumentException("禁止在迁移时覆盖生产版本，请重新提交独立版本方案");
        var options=submitted.decisions()==null ? submitted : transferService.bindAvailable(decoded,submitted,selectedResources);
        selectedResources.forEach(TransferVersionReferences::descriptors);
        boolean updatingProject = preserveSourceScope && options.updatingSetProject();
        boolean publishImmediately = Boolean.TRUE.equals(options.publishRules()) && !verifyAfterImport;
        Map<String,TransferOverwriteCandidate> reviewed = new LinkedHashMap<>();
        Map<String,String> skipped = Map.of();
        if (options.overwriteSelection() != null) {
            var candidates = frozenCandidates;
            if (candidates == null) {
                var preview = transferService.preview(decoded, options, progress.range(1, 5, ""), preserveSourceScope, true);
                candidates = ((List<?>)preview.get("overwriteCandidates")).stream().map(TransferOverwriteCandidate.class::cast).toList();
            }
            for (var candidate : candidates) reviewed.put(candidate.sourceKey(), candidate);
            skipped = TransferOverwriteCandidate.skipped(selectedResources, candidates, options.overwriteSelection(), true);
        }
        var skippedKeys = skipped.keySet();
        var active = selectedResources.stream().filter(resource -> !skippedKeys.contains(resource.key())).toList();
        if (accessGuard != null) {
            accessGuard.require("transfer:import");
            for (TransferBundle.Resource resource : selectedResources) accessGuard.requireResource(TransferKey.parse(resource.key()).type().name(), "view");
            for (String key : options.normalizedResourceBindings().keySet()) accessGuard.requireResource(TransferKey.parse(key).type().name(), "view");
            if (!"GLOBAL".equals(options.normalizedScope()) && Boolean.TRUE.equals(options.createProject()))
                accessGuard.require("project:create", "project:submit", "project:approve", "approval:submit", "approval:approve");
        }
        var jarCache = new java.util.HashMap<java.nio.file.Path,TransferFunctionLibraries.Library>();
        for (var resource : active) {
            var requirement = decoded.libraries().get(resource.key());
            if (requirement != null) {
                var issue = functionLibraries.issue(requirement, resource.configuration(), jarCache);
                if (issue != null) throw new IllegalArgumentException(issue);
            }
        }
        if (active.stream().anyMatch(resource -> resource.key().startsWith("RULE_VERSION:") || !TransferVersionReferences.scan(resource.configuration()).isEmpty()))
            versionTransfers.validate(active, options);
        Set<String> selectedKeys = selectedResources.stream().map(TransferBundle.Resource::key)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        TransferBundle bundle = new TransferBundle(decodedBundle.roots().stream()
                .filter(selectedKeys::contains).toList(), selectedResources, decodedBundle.warnings());
        boolean global = "GLOBAL".equals(options.normalizedScope());
        boolean createProject = !global && Boolean.TRUE.equals(options.createProject());
        boolean hasProjectResource = bundle.resources().stream().anyMatch(resource ->
                TransferKey.parse(resource.key()).type() == TransferResourceType.PROJECT);
        if (!"GLOBAL".equals(options.normalizedScope()) && (options.targetProjectId() == null || options.targetProjectId() <= 0)
                && !Boolean.TRUE.equals(options.createProject())
                && (options.projectBindings() == null || options.projectBindings().isEmpty())
                && (bundle.resources().stream().anyMatch(resource -> !"GLOBAL".equalsIgnoreCase(String.valueOf(resource.configuration().get("scope"))))
                || hasProjectResource)) {
            throw new IllegalArgumentException("项目级离线资源导入必须选择目标项目");
        }
        Map<String, TransferBundle.Resource> byKey = bundle.resources().stream()
                .collect(java.util.stream.Collectors.toMap(TransferBundle.Resource::key, value -> value,
                        (left, right) -> left, LinkedHashMap::new));
        List<TransferBundle.Resource> ordered = topologicalOrder(bundle.resources());
        validateProjectTargets(ordered, options, createProject);
        Map<String, Long> idMap = new LinkedHashMap<>();
        Set<Long> newApis = new HashSet<>();
        Set<Long> newRuleDrafts = new HashSet<>();
        Map<String, Object> versionMapping = new LinkedHashMap<>();
        Map<String,Long> importedHeads = new LinkedHashMap<>();
        Map<String,Long> resourceApprovals = new LinkedHashMap<>();
        if (options.projectBindings() != null) {
            options.projectBindings().forEach((sourceId, targetId) -> {
                try {
                    long parsedSourceId = Long.parseLong(String.valueOf(sourceId));
                    if (parsedSourceId > 0 && targetId != null && targetId > 0) {
                        idMap.put("PROJECT:" + parsedSourceId, targetId);
                    }
                } catch (RuntimeException ignored) {
                    // 非数字源项目键在预检阶段提示，导入不按名称猜测映射。
                }
            });
        }
        options.normalizedResourceBindings().forEach((sourceKey, targetId) -> {
            if (targetId == null || targetId <= 0) {
                throw new IllegalArgumentException("资源关联目标 ID 无效: " + sourceKey);
            }
            TransferKey target = TransferKey.parse(sourceKey);
            validateExternalTarget(target, targetId, options);
            idMap.put(sourceKey, targetId);
        });
        validateExternalReferences(active, idMap, options);
        Map<String, Map<Long, Long>> childMap = new HashMap<>();
        List<Map<String, Object>> result = new ArrayList<>();
        Long effectiveTargetProjectId = global ? Long.valueOf(0) : options.targetProjectId();
        RuleProject boundProject = updatingProject ? projectService.getById(effectiveTargetProjectId) : null;
        boolean createdProject = false;
        if (createProject) {
            TransferBundle.Resource template = ordered.stream()
                    .filter(resource -> TransferKey.parse(resource.key()).type() == TransferResourceType.PROJECT)
                    .findFirst().orElse(null);
            Map<String, Object> projectConfig = template == null ? new LinkedHashMap<>() : copy(template.configuration());
            TransferFreeze.strip(projectConfig);
            if (template != null && "SUFFIX".equals(options.normalizedResourcePolicy())) {
                addSuffix(projectConfig, TransferResourceType.PROJECT, options.normalizedSuffix());
            }
            progress.report(5, "创建目标项目 · " + options.projectCode());
            var projectChoice=template==null ? null : options.decision(template.key());
            if (projectChoice!=null && !"PUBLISH".equals(projectChoice.delivery())) {
                var proposed=new LinkedHashMap<String,Object>(projectConfig);
                proposed.remove("id"); proposed.remove("accessToken"); proposed.remove("traceScopeCode");
                proposed.put("projectCode", firstText(options.projectCode(),proposed.get("projectCode")));
                proposed.put("projectName", firstText(options.projectName(),proposed.get("projectName")));
                effectiveTargetProjectId=approveResource(TransferResourceType.PROJECT,null,options,null,
                        ResourceSnapshot.ofJson(CanonicalJson.write(proposed)),actor,new HashMap<>(),null,template.key(),importedHeads,resourceApprovals);
            } else effectiveTargetProjectId = importProject(projectConfig, options, actor);
            if (template != null) idMap.put(template.key(), effectiveTargetProjectId);
            createdProject = true;
        }
        var snapshots = new TransferSnapshots(governedResourceMapper, governedResourceVersionMapper);
        for (TransferBundle.Resource resource : ordered) {
            try {
            com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler.beginTransferResource();
            TransferKey sourceKey = TransferKey.parse(resource.key());
            progress.report(10 + 80 * result.size() / ordered.size(), "导入配置 " + (result.size() + 1) + "/"
                    + ordered.size() + " · " + resource.key() + " · " + resource.configuration().get(sourceKey.type().codeField));
            if (skippedKeys.contains(resource.key())) {
                if (sourceKey.type() == TransferResourceType.PROJECT)
                    idMap.put(resource.key(), resolveTargetProjectId(Map.of("projectId", sourceKey.id()), options, effectiveTargetProjectId));
                result.add(row(resource, null, "SKIPPED", skipped.get(resource.key())));
                continue;
            }
            if (sourceKey.type() == TransferResourceType.RULE_VERSION) {
                Long targetBinding = versionTransfers.bindLegacyRule(resource, options, idMap, effectiveTargetProjectId, byKey, importedHeads);
                idMap.put(resource.key(), targetBinding);
                result.add(row(resource, targetBinding, "REBOUND", "使用预检确认的目标规则和版本，不按同号版本推断"));
                continue;
            }
            if (sourceKey.type() == TransferResourceType.PROJECT && "GLOBAL".equals(options.normalizedScope())) {
                idMap.put(resource.key(), 0L);
                result.add(row(resource, 0L, "SKIPPED", "全局导入不创建项目，项目级资源将按全局范围写入"));
                continue;
            }
            Map<String, Object> configuration = TransferBundle.copyConfiguration(resource.configuration());
            if (sourceKey.type() == TransferResourceType.PROJECT) {
                // 项目归属仅由显式 ID / 新建选项决定，不受普通资源冲突策略影响。
                if (!createProject) {
                    Long targetId = resolveTargetProjectId(Map.of("projectId", sourceKey.id()), options, options.targetProjectId());
                    idMap.put(resource.key(), targetId);
                    result.add(row(resource, targetId, "BOUND", "已绑定目标项目"));
                    continue;
                }
                result.add(row(resource, effectiveTargetProjectId, "CREATED", null));
                continue;
            }
            boolean platformFunction = sourceKey.type() == TransferResourceType.FUNCTION && TransferFunctionTargets.reserved(configuration);
            var originalModel = decoded.modelFiles().get(resource.key());
            bindings.bind(resource, configuration);
            if (originalModel != null && modelFiles == null)
                configuration.put("modelContent", java.util.Base64.getEncoder().encodeToString(originalModel.getContent()));
            TransferFreeze.strip(configuration);
            configuration.remove("_transferSourceModelVersion");
            configuration.remove("_transferSourceFunctionVersion");
            configuration.remove("_transferOriginScope");
            boolean protectedGlobal=Boolean.TRUE.equals(configuration.remove("_transferProtectedGlobal"));
            boolean preserveGlobal=Boolean.TRUE.equals(configuration.remove("_transferPreserveGlobal"));
            Long globalDestination=number(configuration.remove("_transferGlobalDestination"));
            Object newGlobal=configuration.remove("_transferNewGlobalProject");
            if (protectedGlobal || preserveGlobal || platformFunction) {
                configuration.put("scope", "GLOBAL");
                configuration.put("projectId", 0L);
            } else if (preserveSourceScope && TransferProjectUpdate.shared(resource, byKey)) {
                configuration.put("scope", "GLOBAL");
                configuration.put("projectId", 0L);
                if (!updatingProject && sourceKey.type() != TransferResourceType.FUNCTION) bootstrapShared(sourceKey.type(), configuration);
            } else applyTargetScope(configuration, sourceKey.type(), options, effectiveTargetProjectId);
            if (globalDestination != null) {
                consoleProjects.requirePermission("transfer:import",globalDestination);
                configuration.put("scope","PROJECT"); configuration.put("projectId",globalDestination);
            } else if (newGlobal!=null) throw new IllegalStateException("独立全局内容的目标项目尚未建立");
            Long resourceTargetProjectId = number(configuration.get("projectId"));
            if (consoleProjects != null) consoleProjects.requirePermission("transfer:import", resourceTargetProjectId);
            if (sourceKey.type() == TransferResourceType.MODEL
                    && (configuration.containsKey("_modelContentVersionId") || ModelFileStore.isReference((String)configuration.get("modelContent")))) {
                throw new IllegalArgumentException("迁移模型必须携带原始文件，不能指定本机存储标识或本机文件版本");
            }
            rewriteReferences(configuration, resource, byKey, idMap, childMap, options.normalizedFieldBindings());
            if (updatingProject) {
                configuration.put("projectId", resourceTargetProjectId);
                configuration.put("scope", resourceTargetProjectId == 0 ? "GLOBAL" : "PROJECT");
                var actualProject=resourceTargetProjectId==0 ? null : globalDestination==null ? boundProject : projectService.getById(globalDestination);
                if (configuration.containsKey("projectCode")) configuration.put("projectCode", actualProject==null ? null : actualProject.getProjectCode());
                if (configuration.containsKey("projectName")) configuration.put("projectName", actualProject==null ? null : actualProject.getProjectName());
            }
            TransferFunctionTargets.Match functionMatch = null;
            if (sourceKey.type() == TransferResourceType.FUNCTION && (platformFunction || options.decision(resource.key()) == null && (options.updateFunctions()
                    || preserveSourceScope && "GLOBAL".equals(resource.configuration().get("scope"))))) {
                configuration.put("projectId", resourceTargetProjectId);
                configuration.put("scope", resourceTargetProjectId == 0 ? "GLOBAL" : "PROJECT");
                functionMatch = functionTargets.resolve(resource.configuration(), configuration, resourceTargetProjectId,
                        options.updateFunctions(), preserveSourceScope, true);
                if (functionMatch != null) {
                    if (functionMatch.reused()) {
                        if (reviewed.containsKey(resource.key())) requireReviewedTarget(options, reviewed, resource, functionMatch.id());
                        idMap.put(resource.key(), functionMatch.id());
                        if (resource.configuration().containsKey(TransferFreeze.META))
                            importedHeads.put(resource.key(),fixedVersions.builtin(resource,functionMatch.id(),true).getId());
                        result.add(row(resource, functionMatch.id(), "REUSED", functionMatch.message()));
                        continue;
                    }
                    if (!functionMatch.update()) throw new IllegalArgumentException(functionMatch.message());
                }
            }
            Long generatedBillingId = null;
            if (sourceKey.type() == TransferResourceType.BILLING_CONFIG && "API".equals(configuration.get("billingTarget"))
                    && ("API_" + resource.configuration().get("targetRefId")).equals(configuration.get("billingCode"))) {
                Long targetApi = idMap.get("EXTERNAL_API:" + resource.configuration().get("targetRefId"));
                if (targetApi == null || !targetApi.equals(number(configuration.get("targetRefId"))))
                    throw new IllegalArgumentException("接口专属计费项缺少关联目标接口");
                String billingCode = "API_" + targetApi;
                TransferResourceComparison.rebindApiBilling(configuration, targetApi);
                var auto = billingMapper.selectOne(new LambdaQueryWrapper<com.hengshucredit.rule.model.entity.RuleBillingConfig>()
                        .eq(com.hengshucredit.rule.model.entity.RuleBillingConfig::getProjectId, resourceTargetProjectId)
                        .eq(com.hengshucredit.rule.model.entity.RuleBillingConfig::getBillingCode, billingCode)
                        .eq(com.hengshucredit.rule.model.entity.RuleBillingConfig::getTargetRefId, targetApi)
                        .eq(com.hengshucredit.rule.model.entity.RuleBillingConfig::getBillingTarget, "API"));
                if (auto != null) {
                    governanceBootstrapService.ensure("BILLING_CONFIG", auto.getId());
                    if (newApis.contains(targetApi)) generatedBillingId = auto.getId();
                }
            }
            ExistingResource existing = null;
            var decision=options.decision(resource.key());
            Long importedOwner = resource.latestResourceKey() == null ? null : idMap.get(resource.latestResourceKey());
            if (protectedGlobal) {
                var target=projectUpdates.find(sourceKey.type(),configuration,0,true);
                if (target==null) throw new IllegalArgumentException("未找到已核对的内置资源：" + resource.key());
                existing=new ExistingResource(target.id(),target.configuration(),target.status(),null);
                importedHeads.put(resource.key(),fixedVersions.builtin(resource,target.id(),true).getId());
            } else if (decision!=null && decision.targetId()!=null && !"CREATE".equals(decision.action())) {
                var target=projectUpdates.byId(sourceKey.type(),decision.targetId(),resourceTargetProjectId,true);
                existing=new ExistingResource(target.id(),target.configuration(),target.status(),null);
                TransferProjectUpdate.preserveConnection(sourceKey.type(),configuration,target.configuration());
            } else if (importedOwner != null && resource.fixedBusinessVersion() != null) {
                var owner = adapterRegistry.require(sourceKey.type().name()).loadEffective(importedOwner);
                var ownerConfiguration = CanonicalJson.readMap(owner.snapshotJson());
                existing = new ExistingResource(importedOwner, ownerConfiguration, owner.effectiveStatus(), owner);
                // The user may have suffixed the live selection. All its archived versions share this destination identity.
                configuration.put(sourceKey.type().codeField, ownerConfiguration.get(sourceKey.type().codeField));
            } else if (functionMatch == null && updatingProject) {
                var match = projectUpdates.find(sourceKey.type(), configuration,resourceTargetProjectId,true);
                if (match != null) {
                    existing = new ExistingResource(match.id(),match.configuration(),match.status(),null);
                    TransferProjectUpdate.preserveConnection(sourceKey.type(), configuration, match.configuration());
                }
            } else if (functionMatch == null) existing = findExisting(sourceKey.type(), configuration, resourceTargetProjectId, resource.references(), snapshots);
            Long existingId = existing != null ? existing.id() : functionMatch == null ? null : functionMatch.id();
            boolean generatedHere = generatedBillingId != null && generatedBillingId.equals(existingId);
            if (existingId != null && consoleResources != null) consoleResources.require(sourceKey.type().name(), existingId, "view");
            if (!TransferVersionReferences.scan(resource.configuration()).isEmpty())
                versionMapping.putAll(versionTransfers.rewrite(configuration, resource, options, idMap, resourceTargetProjectId, byKey, childMap, importedHeads));
            String defaultPolicy = sourceKey.type() == TransferResourceType.VARIABLE
                    ? options.normalizedVariablePolicy() : options.normalizedResourcePolicy();
            String policy = options.normalizedResourceActions().getOrDefault(resource.key(), defaultPolicy);
            if (decision!=null && Set.of("REUSE","OVERWRITE","OVERWRITE_FIXED").contains(decision.action()) && existingId==null)
                throw new IllegalArgumentException("所选迁移操作需要匹配的目标资源：" + resource.key());
            if (decision != null && !"CREATE".equals(decision.action()) && decision.targetId()!=null && !decision.targetId().equals(existingId))
                throw new IllegalArgumentException("目标资源已变化：" + resource.key());
            if (decision != null && "CREATE".equals(decision.action()) && existingId!=null)
                throw new IllegalArgumentException("目标编码已存在，请选择其他编码：" + resource.key());
            TransferFixedVersionPlan.Choice fixed = null;
            if (options.fixedImport(resource) && existingId != null) {
                boolean selectedOverwrite = options.overwritesFixed(resource.key(), preserveSourceScope);
                if (selectedOverwrite) throw new IllegalArgumentException("迁移不能覆盖生产指定版本");
                fixed = fixedVersions.compare(resource, existingId, configuration, originalModel,true,decision);
                if (decision != null && decision.targetVersion()!=null && fixed.numbered()==null)
                    throw new IllegalArgumentException("目标业务版本已变化，请重新预检");
                if (decision != null && "REUSE".equals(decision.action()) && (fixed.same()==null
                        || decision.targetVersion()!=null && !fixed.same().getId().equals(fixed.numbered().getId())))
                    throw new IllegalArgumentException("指定版本与重绑后的配置不一致，请选择新增独立版本");
                if (fixed.draftId()!=null) {
                    idMap.put(resource.key(),existingId);
                    var reusedDraft = row(resource,existingId,"DRAFT_REUSED","复用相同内容的草稿，保持未发布");
                    if (decision!=null && !"DRAFT".equals(decision.delivery()) && TransferEnvironment.supported(sourceKey.type())) {
                        approvalService.submit(fixed.draftId(),new GovernanceSubmitRequest(),actor);
                        reusedDraft.put("status","PENDING");
                        reusedDraft.put("message","复用已有草稿并提交审核");
                        if ("PUBLISH".equals(decision.delivery())) {
                            var approved=approvalService.approve(fixed.draftId(),new GovernanceReviewRequest(),actor);
                            if (!"APPROVED".equals(approved.getStatus())) throw new IllegalArgumentException("复用的草稿未通过发布校验");
                            importedHeads.put(resource.key(),fixedVersions.applied(fixed.draftId()).getId());
                            reusedDraft.put("status","PUBLISHED");
                            reusedDraft.put("message","复用已有草稿并发布");
                        }
                    }
                    if (sourceKey.type()==TransferResourceType.RULE) {
                        reusedDraft.put("revisionId",fixed.draftId());
                        newRuleDrafts.add(existingId);
                    } else reusedDraft.put("approvalRequestId",fixed.draftId());
                    result.add(reusedDraft);
                    continue;
                }
                if (fixed.same() != null) {
                    idMap.put(resource.key(), existingId);
                    importedHeads.put(resource.key(), sourceKey.type() == TransferResourceType.RULE
                            ? versionTransfers.ruleBinding(existingId, fixed.same().getDisplayVersion()) : fixed.same().getId());
                    var snapshotConfig = CanonicalJson.readMap(fixed.same().getSnapshotJson());
                    if (sourceKey.type() == TransferResourceType.MODEL) childMap.put(resource.key(),
                            TransferModelFields.outputMapping(resource.configuration(), snapshotConfig));
                    if (sourceKey.type() == TransferResourceType.DATA_OBJECT) childMap.put(resource.key(),
                            reusedFieldMap(resource.configuration(), snapshotConfig));
                    var reuse = row(resource,existingId,"REUSED","复用已发布业务版本 v" + fixed.same().getDisplayVersion());
                    reuse.put("targetSnapshotId",fixed.same().getId());
                    reuse.put("appliedSnapshotId",fixed.same().getId());
                    reuse.put("businessVersion",fixed.same().getDisplayVersion());
                    result.add(reuse);
                    continue;
                }
            }
            if (fixed==null && TransferEnvironment.supported(sourceKey.type()) && fixedVersions!=null) {
                var prepared = fixedVersions.prepareNew(resource,decision,configuration);
                if (!prepared.missing().isEmpty() && (decision==null || !"DRAFT".equals(decision.delivery())))
                    throw new IllegalArgumentException("缺少"+String.join("、",prepared.missing())+"，只能保存草稿");
            }
            boolean identical = false;
            if (decision == null && fixed == null && updatingProject && existing != null) {
                policy = TransferProjectUpdate.action(sourceKey.type(), configuration, existing.configuration(), existing.status(), resourceTargetProjectId == 0, originalModel);
                if ("BLOCK".equals(policy)) throw new IllegalArgumentException("不兼容的更新目标：" + resource.key());
            }
            if (fixed != null || decision == null && (generatedHere || functionMatch != null)) policy = "OVERWRITE";
            if (existing != null && "SUFFIX".equals(policy) && !updatingProject) {
                boolean same = "IDENTICAL".equals(TransferResourceComparison.importConflict(sourceKey.type(), configuration,
                        existing.configuration(), existing.snapshot(), adapterRegistry, originalModel));
                if (sourceKey.type() == TransferResourceType.RULE)
                    same = "ACTIVE".equals(existing.status()) && java.util.Objects.equals(configuration.get("modelType"), existing.configuration().get("modelType"))
                            && draftService.compareImport(existingId, configuration, !Boolean.TRUE.equals(options.publishRules())).same();
                if (same && (resource.pageSettings().isEmpty() || transferService.reviewSettings(resource, existingId, options, byKey, idMap,
                        options.overwriteSelection() != null).fields().isEmpty())) {
                    identical = true;
                    policy = "REUSE";
                }
            }
            if (existing != null && "OVERWRITE".equals(policy) && !generatedHere && fixed == null) {
                if (sourceKey.type() == TransferResourceType.VARIABLE && !TransferResourceComparison.sameVariableType(configuration, existing.configuration()))
                    throw new IllegalArgumentException("变量类型不一致，不能覆盖：" + resource.key());
                if (sourceKey.type() == TransferResourceType.RULE) {
                    if (!java.util.Objects.equals(configuration.get("modelType"), existing.configuration().get("modelType")))
                        throw new IllegalArgumentException("规则模型类型不一致，不能覆盖：" + resource.key());
                    identical = draftService.compareImport(existingId, configuration,
                            !publishImmediately && !updatingProject).same();
                } else if (!updatingProject) {
                    identical = "IDENTICAL".equals(TransferResourceComparison.importConflict(sourceKey.type(),
                            configuration, existing.configuration(), existing.snapshot(), adapterRegistry, originalModel));
                }
                if (identical) policy = "REUSE";
            }
            if ("OVERWRITE".equals(policy) && existingId != null && !generatedHere && fixed == null) {
                requireReviewedTarget(options, reviewed, resource, existingId);
                if (updatingProject && existing != null) {
                    if (projectUpdates.hasPendingDraft(sourceKey.type(),existingId)) throw new IllegalArgumentException("目标配置已有编辑或审批中的草稿：" + resource.key());
                    if (sourceKey.type() != TransferResourceType.RULE) governanceBootstrapService.ensure(sourceKey.type().name(),existingId);
                }
            } else if (reviewed.containsKey(resource.key()) && (existingId == null ||
                    !reviewed.get(resource.key()).targetKey().equals(sourceKey.type() + ":" + existingId)))
                throw new IllegalArgumentException("覆盖目标已变化，请重新预检：" + resource.key());
            if (sourceKey.type() == TransferResourceType.RULE && ruleDefinitionMapper != null) {
                RuleDefinition occupied = ruleDefinitionMapper.selectOne(new LambdaQueryWrapper<RuleDefinition>()
                        .eq(RuleDefinition::getRuleCode, configuration.get("ruleCode")));
                if (occupied != null && !occupied.getId().equals(existingId)) {
                    if (!"SUFFIX".equals(policy)) throw new IllegalArgumentException("规则编码在其他项目或未发布规则中已存在，请选择新建并追加后缀: " + configuration.get("ruleCode"));
                    addSuffix(configuration, sourceKey.type(), options.normalizedSuffix());
                    existingId = null;
                }
            }
            if (existingId != null && "REUSE".equals(policy)) {
                if (decision == null && !updatingProject && !identical && !(sourceKey.type() == TransferResourceType.VARIABLE
                        ? TransferResourceComparison.reusable(sourceKey.type(), configuration, existing.configuration(), existing.status())
                        : "IDENTICAL".equals(TransferResourceComparison.importConflict(sourceKey.type(), configuration, existing.configuration(), existing.snapshot(), adapterRegistry, originalModel)))) {
                    throw new IllegalArgumentException("资源不能复用（类型、配置、启用状态或环境凭据未匹配）: " + resource.key()
                            + "；请选择覆盖已有配置或新建并追加后缀，变量类型冲突只能新建并追加后缀");
                }
                idMap.put(resource.key(), existingId);
                if (sourceKey.type() == TransferResourceType.DATA_OBJECT) childMap.put(resource.key(),
                        reusedFieldMap(resource.configuration(), existing.configuration()));
                if (sourceKey.type() == TransferResourceType.MODEL) childMap.put(resource.key(),
                        TransferModelFields.outputMapping(resource.configuration(), existing.configuration()));
                result.add(row(resource, existingId, "REUSED", null));
                continue;
            }
            if (existingId != null && "OVERWRITE".equals(policy)) {
                if (!generatedHere && fixed == null) {
                    if (consoleResources != null) consoleResources.requirePermission(sourceKey.type().name(), existingId, "transfer:overwrite");
                    // 兼容历史申请中的 UPDATE 身份和权限，旧覆盖选择也只能发布独立业务版本。
                }
            } else if (existingId != null) {
                addSuffix(configuration, sourceKey.type(), options.normalizedSuffix());
                existingId = null;
            }
            Map<Long, Long> importedFieldIds = sourceKey.type() == TransferResourceType.DATA_OBJECT && existingId != null
                    ? prepareObjectOverwrite(configuration, existing.configuration()) : Map.of();
            if (existingId == null) configuration.remove("id");
            else configuration.put("id", existingId);
            if (existingId != null && !generatedHere && fixed == null)
                fixed = new TransferFixedVersionPlan.Choice(null,null);
            boolean deferredExperiment = (preserveSourceScope || verifyAfterImport) && sourceKey.type() == TransferResourceType.EXPERIMENT
                    && (existingId == null || updatingProject) && resource.references().stream()
                    .anyMatch(ref -> ref.targetKey().startsWith("RULE:") && newRuleDrafts.contains(idMap.get(ref.targetKey())));
            boolean approves = decision!=null ? "PUBLISH".equals(decision.delivery())
                    : sourceKey.type()==TransferResourceType.RULE ? publishImmediately : !deferredExperiment;
            boolean submits = approves || decision!=null && "SUBMIT".equals(decision.delivery());
            boolean python = sourceKey.type() == TransferResourceType.MODEL && TransferPythonModel.applies(configuration);
            if (python) {
                if (existingId != null || options.fixedImport(resource))
                    throw new IllegalArgumentException("Python 模型迁移需新建目标模型草稿。已有模型请选择复用或使用新编码");
                approves = false;
                submits = false;
            }
            boolean changesModelFile = sourceKey.type() == TransferResourceType.MODEL && (originalModel != null
                    ? existing == null || !TransferProjectUpdate.sameModelFile(existing.configuration(), originalModel)
                    : configuration.get("modelContent") instanceof String content && (existing == null
                    || !(existing.configuration().get("modelContent") instanceof String before)
                    || !ModelFileStore.contentDigest(content).equals(ModelFileStore.contentDigest(before))));
            requireImportWrite(sourceKey.type(), existingId, configuration, resourceTargetProjectId, submits, approves,
                    changesModelFile && fixed == null);
            var attachment = decoded.sftpFiles().get(resource.key());
            if (attachment != null) sftpFiles.restore(resourceTargetProjectId, attachment, restoredFiles);
            if (sourceKey.type() == TransferResourceType.MODEL && modelFiles != null) {
                if (python) {
                    if (originalModel == null) throw new IllegalArgumentException("Python 迁移包缺少模型原件，请重新导出");
                    var staged = decoded.scanned().get(originalModel.digest());
                    if (staged == null) staged = pythonModels.scan(originalModel);
                    if (!staged.digest().equals(originalModel.digest()) || staged.size() != originalModel.size())
                        throw new IllegalArgumentException("迁移模型与已扫描原件不匹配");
                    pythonModels.stage(configuration, resourceTargetProjectId, staged.digest(),
                            decision == null ? null : decision.pythonEnvironmentVersionId());
                    try {
                        String filename = (String) configuration.get("modelFileName");
                        configuration.put("modelContent", modelFiles.acceptPython(resourceTargetProjectId, filename, staged));
                        configuration.put("modelFileSize", staged.size());
                    } catch (java.io.IOException error) {
                        throw new java.io.UncheckedIOException("不能保存 Python 迁移原件", error);
                    }
                } else if (originalModel == null) modelFiles.ingestConfiguration(configuration, resourceTargetProjectId);
                else {
                    modelFiles.requireInMemorySize(originalModel.size());
                    modelFiles.ingestConfiguration(configuration, resourceTargetProjectId, originalModel.getContent());
                }
            }
            if (sourceKey.type() == TransferResourceType.MODEL) {
                TransferModelFields.prepare(configuration, existingId == null ? null : existing.configuration());
            }
            if (sourceKey.type() == TransferResourceType.EXTERNAL_API) {
                // API ownership is stored on the datasource. Keep routing metadata out of the approved API payload.
                configuration.remove("scope");
                configuration.remove("projectId");
            }
            ResourceSnapshot snapshot = ResourceSnapshot.ofJson(CanonicalJson.write(configuration));
            if (deferredExperiment) {
                var draft = new GovernanceDraftRequest();
                draft.setResourceType("EXPERIMENT"); draft.setProjectId(resourceTargetProjectId); draft.setResourceId(existingId);
                draft.setAction(existingId == null ? "CREATE" : "UPDATE");
                configureFixedDraft(draft, fixed);
                draft.setSnapshotJson(snapshot.snapshotJson()); draft.setEffectiveStatus("ACTIVE");
                draft.setChangeSummary("离线迁移实验，组内规则发布后提交审批");
                var workspace = approvalService.createImportedExperimentWorkspace(draft, actor, newRuleDrafts);
                if (workspace == null && existingId != null) {
                    idMap.put(resource.key(),existingId);
                    result.add(row(resource,existingId,"REUSED",null));
                    continue;
                }
                if (workspace == null || workspace.getResourceId() == null) throw new IllegalStateException("实验草稿未创建");
                idMap.put(resource.key(), workspace.getResourceId());
                var pending = row(resource, workspace.getResourceId(), "DRAFT", "发布组内规则后提交实验审批");
                pending.put("approvalRequestId", workspace.getId());
                pending.put("snapshotDigest", workspace.getSnapshotDigest());
                result.add(pending);
                continue;
            }
            Long targetId;
            if (sourceKey.type() == TransferResourceType.RULE) {
                if (existingId == null && ruleDefinitionMapper != null && ruleDefinitionMapper.selectOne(new LambdaQueryWrapper<RuleDefinition>()
                        .eq(RuleDefinition::getRuleCode, configuration.get("ruleCode"))) != null) {
                    throw new IllegalArgumentException("目标规则编码已被占用，请修改新建后缀: " + configuration.get("ruleCode"));
                }
                // 已批准的发布项在上游完成后立即发布，后续固定引用只能读取本次真实绑定。
                var rule = importRuleDraft(configuration, existingId, options, resourceTargetProjectId, actor, newRuleDrafts, approves, fixed,
                        options.fixedImport(resource), decision);
                if (rule.bindingId() != null) importedHeads.put(resource.key(),rule.bindingId());
                targetId = rule.definitionId();
                idMap.put(resource.key(),targetId);
                if (!approves && rule.revisionId() != null) newRuleDrafts.add(targetId);
                String status = rule.revisionId() == null ? "REUSED" : existingId == null ? "CREATED" : "FIXED_CREATED";
                var appliedRule = row(resource,targetId,status,null);
                appliedRule.put("revisionId",rule.revisionId());
                appliedRule.put("newResource",existingId==null);
                if (approves && decision != null && rule.revisionId()!=null) {
                    var revision = lifecycleService.getRevision(targetId,rule.revisionId());
                    var head = fixedVersions.applied(revision.getGovernanceRequestId());
                    importedHeads.put(resource.key(),versionTransfers.ruleBinding(targetId,head.getDisplayVersion()));
                    appliedRule.put("status","PUBLISHED");
                    appliedRule.put("appliedSnapshotId",head.getId());
                    appliedRule.put("businessVersion",head.getDisplayVersion());
                }
                result.add(appliedRule);
                continue;
            } else {
                Map<Long, Long> appliedFields = new HashMap<>();
                targetId = approveResource(sourceKey.type(), existingId, options, resourceTargetProjectId, snapshot, actor, appliedFields, fixed, resource.key(), importedHeads, resourceApprovals);
                if (sourceKey.type() == TransferResourceType.VARIABLE && targetId != null) {
                    snapshots.variableWritten(resourceTargetProjectId, String.valueOf(configuration.get(sourceKey.type().codeField)), existingId);
                }
                if (targetId == null) {
                    idMap.put(resource.key(), existingId);
                    if (sourceKey.type() == TransferResourceType.DATA_OBJECT) childMap.put(resource.key(), importedFieldIds);
                    if (sourceKey.type() == TransferResourceType.MODEL) childMap.put(resource.key(),
                            TransferModelFields.outputMapping(resource.configuration(), existing.configuration()));
                    result.add(row(resource, existingId, "REUSED", null));
                    continue;
                }
                // 未发布的草稿没有生效字段 ID，不能读取原生产字段来填充本次导入映射。
                if (!approves && decision!=null && (sourceKey.type()==TransferResourceType.DATA_OBJECT
                        || sourceKey.type()==TransferResourceType.MODEL)) {
                    idMap.put(resource.key(),targetId);
                    var held = row(resource,targetId,submits ? "PENDING" : "DRAFT","等待资源审核发布");
                    held.put("newResource",existingId==null);
                    result.add(held);
                    continue;
                }
                if (sourceKey.type() == TransferResourceType.MODEL) {
                    var applied = importedHeads.containsKey(resource.key())
                            ? ResourceVersionLines.snapshot(governedResourceVersionMapper.selectById(importedHeads.get(resource.key())))
                            : adapterRegistry.require("MODEL").loadEffective(targetId);
                    childMap.put(resource.key(), TransferModelFields.outputMapping(resource.configuration(),
                            CanonicalJson.readMap(applied.snapshotJson())));
                }
                if (sourceKey.type() == TransferResourceType.DATA_OBJECT) {
                    if (importedFieldIds.isEmpty()) {
                        // 草稿物化与最终审批可能分别分配子字段，按实际生效层级补齐源 ID 映射。
                        Map<Long,Long> finalIds = appliedFields;
                        if (existingId == null && adapterRegistry != null && !list(resource.configuration().get("fields")).isEmpty()) {
                            var applied = adapterRegistry.require("DATA_OBJECT").loadEffective(targetId);
                            Map<String,Object> actual = applied == null ? null : CanonicalJson.readMap(applied.snapshotJson());
                            // 最终审批的映射以草稿字段为键。不同库恰好使用相同数字时也必须核对完整字段层级。
                            if (actual != null && actual.get("fields") instanceof List<?>)
                                finalIds = reusedFieldMap(resource.configuration(), actual);
                        }
                        childMap.put(resource.key(), finalIds);
                    }
                    else {
                        Map<Long, Long> sourceToApplied = new HashMap<>();
                        importedFieldIds.forEach((sourceId, draftId) -> {
                            Long appliedId = appliedFields.get(draftId);
                            if (appliedId == null) throw new IllegalStateException("覆盖数据对象未返回实际字段 ID: " + sourceId);
                            sourceToApplied.put(sourceId, appliedId);
                        });
                        childMap.put(resource.key(), sourceToApplied);
                    }
                }
            }
            idMap.put(resource.key(), targetId);
            if (sourceKey.type() == TransferResourceType.EXTERNAL_API && existingId == null) newApis.add(targetId);
            if (python) {
                var pending = row(resource, targetId, "DRAFT", "Python 模型已在目标环境完成预热，发布需模型审批");
                pending.put("approvalRequestId", resourceApprovals.get(resource.key()));
                result.add(pending);
            } else {
                var appliedRow = row(resource,targetId,decision!=null && !approves ? submits ? "PENDING" : "DRAFT"
                        : existingId==null || generatedHere ? "CREATED" : "FIXED_CREATED",null);
                if (!approves && existingId==null) appliedRow.put("newResource",true);
                result.add(appliedRow);
            }
            } catch (IllegalArgumentException | IllegalStateException error) {
                var choice=options.decision(resource.key());
                if (choice==null || error instanceof TransferPlanIssue) throw error;
                String reason=java.util.Objects.toString(error.getMessage(),"导入配置无效");
                String field=reason.contains("版本") ? "targetVersion" : reason.contains("编码") ? "targetCode" : "action";
                throw TransferPlanIssue.resource(choice,Map.of("resourceCode",String.valueOf(resource.configuration()
                        .get(TransferKey.parse(resource.key()).type().codeField))),field,reason);
            }
        }
        var rowsBySource = new LinkedHashMap<String,Map<String,Object>>();
        for (var row : result) rowsBySource.put((String)row.get("sourceKey"), row);
        for (var resource : ordered) {
            if (skippedKeys.contains(resource.key()) || resource.pageSettings().isEmpty()) continue;
            com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler.beginTransferResource();
            var type = TransferKey.parse(resource.key()).type();
            var outcome = rowsBySource.get(resource.key());
            if (!"CREATED".equals(outcome.get("status")) && !Boolean.TRUE.equals(outcome.get("newResource"))) continue;
            if (type == TransferResourceType.PROJECT && global)
                throw new IllegalArgumentException("带项目鉴权的配置包必须选择项目范围");
            progress.report(92, "写入附属配置 · " + resource.key());
            pageSettings.apply(resource, idMap, false, bindings, true);
        }
        // 保留包外绑定的确切快照，切换前再次验证，不把字段、凭据或源配置写进回执。
        var externalVersions = new LinkedHashMap<String,List<Map<String,Object>>>();
        for (var entry : versionMapping.entrySet()) {
            if (!(entry.getValue() instanceof Map<?,?> target) || !target.containsKey("externalVersionType")) continue;
            var pin = new LinkedHashMap<String,Object>();
            for (String field : List.of("externalVersionType","resourceId","versionId","snapshotId","digest"))
                if (target.get(field)!=null) pin.put(field,target.get(field));
            String source = entry.getKey().split("[|]",2)[0];
            externalVersions.computeIfAbsent(source,ignored -> new ArrayList<>()).add(pin);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        for (var row : result) {
            String key=String.valueOf(row.get("sourceKey"));
            row.put("requiresOverwrite", false);
            if (externalVersions.containsKey(key)) row.put("externalVersions",externalVersions.get(key));
            var choice=options.decision(key);
            if(choice!=null) {
                row.put("delivery",choice.delivery());
                if(resourceApprovals.containsKey(key)) {
                    row.put("approvalRequestId",resourceApprovals.get(key));
                    if(key.startsWith("EXPERIMENT:") && !"REUSED".equals(row.get("status"))) {
                        var detail=approvalService.detail(resourceApprovals.get(key));
                        row.put("status","DRAFT"); row.put("snapshotDigest",detail.request().snapshotDigest());
                    }
                }
                if(importedHeads.containsKey(key)) {
                    Long head=importedHeads.get(key); row.put("targetVersionId",head);
                    if(!key.startsWith("RULE:")) {
                        var version=com.hengshucredit.rule.server.security.PublishedDependencyRead.readPublished(
                                ()->governedResourceVersionMapper.selectById(head));
                        if(version!=null) {
                            row.put("businessVersion",version.getDisplayVersion());
                            row.put("appliedSnapshotId",version.getId());
                        }
                    }
                }
            }
        }
        response.put("status", "APPLIED");
        response.put("roots", bundle.roots());
        response.put("resourceIdMapping", idMap);
        response.put("versionIdMapping", versionMapping);
        response.put("resources", result);
        response.put("listDataIncluded", false);
        response.put("targetProjectId", effectiveTargetProjectId);
        response.put("projectCreated", createdProject);
        return response;
    }

    /**
     * 对照预检目标键和令牌再次确认覆盖授权，目标漂移时拒绝写入。
     *
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param reviewed 按源键索引的覆盖候选
     * @param resource 当前迁移资源及引用描述
     * @param target 实际匹配到的目标资源主键
     */
    private void requireReviewedTarget(TransferImportOptions options, Map<String,TransferOverwriteCandidate> reviewed,
                                       TransferBundle.Resource resource, long target) {
        if (options.overwriteSelection() == null) return;
        var candidate = reviewed.get(resource.key());
        if (candidate == null || !candidate.targetKey().equals(TransferKey.parse(resource.key()).type() + ":" + target)
                || !candidate.token().equals(options.overwriteSelection().get(resource.key())))
            throw new IllegalArgumentException("覆盖目标已变化，请重新预检：" + resource.key());
    }

    /**
     * 迁移时确认字段身份；源环境数字 ID 绝不能直接作为目标环境 UPDATE 的依据。
     *
     * @param configuration 原地重写字段及父字段 ID 的导入配置
     * @param existing 目标对象当前字段结构
     * @return 源字段到保留主键或负数临时主键的映射
     */
    private Map<Long, Long> prepareObjectOverwrite(Map<String, Object> configuration, Map<String, Object> existing) {
        Map<Long, Long> ids = new LinkedHashMap<>(TransferObjectFieldIndex.of(configuration)
                .matchingIds(TransferObjectFieldIndex.of(existing)));
        Set<Long> occupied = new HashSet<>();
        for (Object value : list(existing.get("fields"))) occupied.add(number(object(value).get("id")));
        long temporary = -1;
        for (Object value : list(configuration.get("fields"))) {
            Long sourceId = number(object(value).get("id"));
            if (!ids.containsKey(sourceId)) {
                while (occupied.contains(temporary)) temporary--;
                ids.put(sourceId, temporary--);
            }
        }
        for (Object value : list(configuration.get("fields"))) {
            Map<String, Object> field = object(value);
            Long parent = number(field.get("parentFieldId"));
            field.put("id", ids.get(number(field.get("id"))));
            if (parent != null) field.put("parentFieldId", ids.get(parent));
        }
        return ids;
    }

    /**
     * 为迁移配置建立审批申请，按交付方式保留草稿、提交或审批，并收集真实字段和版本身份。
     *
     * @param type 迁移资源类型
     * @param existingId 已匹配的目标主键，新建时为空
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param targetProjectId 目标项目主键
     * @param snapshot 本次操作的资源快照
     * @param actor 当前操作人标识
     * @param appliedFields 接收审批后子字段 ID 映射的容器
     * @param fixed 固定业务版本的比较和覆盖选择
     * @param key 包含资源类型与源主键的迁移键
     * @param importedHeads 按包内键收集的目标快照或规则绑定主键
     * @param resourceApprovals 按源键收集的审批申请主键
     * @return 目标主键，内容无变化时为 null
     */
    private Long approveResource(TransferResourceType type, Long existingId, TransferImportOptions options,
                                 Long targetProjectId, ResourceSnapshot snapshot, String actor, Map<Long, Long> appliedFields,
                                 TransferFixedVersionPlan.Choice fixed, String key, Map<String,Long> importedHeads, Map<String,Long> resourceApprovals) {
        GovernanceDraftRequest draft = new GovernanceDraftRequest();
        draft.setResourceType(type.name());
        draft.setResourceId(existingId);
        draft.setProjectId(projectId(type, options, targetProjectId));
        draft.setAction(existingId == null ? "CREATE" : "UPDATE");
        draft.setSnapshotJson(snapshot.snapshotJson());
        draft.setEffectiveStatus("ACTIVE");
        draft.setChangeSummary("离线配置迁移");
        configureFixedDraft(draft, fixed);
        var imported = approvalService.createImportDraft(draft, actor);
        if (imported.isEmpty()) return null;
        var request = imported.orElseThrow();
        resourceApprovals.put(key,request.getId());
        if (type == TransferResourceType.MODEL && TransferPythonModel.applies(CanonicalJson.readMap(snapshot.snapshotJson())))
            return request.getResourceId();
        var choice=options.decision(key);
        if (choice!=null && (!"PUBLISH".equals(choice.delivery()) || type==TransferResourceType.EXPERIMENT)) {
            if ("SUBMIT".equals(choice.delivery()) && type!=TransferResourceType.EXPERIMENT) {
                var submit=new GovernanceSubmitRequest(); submit.setComment("执行迁移方案，提交资源审核");
                approvalService.submit(request.getId(),submit,actor);
            }
            if(request.getResourceId()==null) throw new IllegalArgumentException("该资源以草稿导入时尚无可绑定的稳定 ID：" + key);
            return request.getResourceId();
        }
        approvalService.submit(request.getId(), new GovernanceSubmitRequest() {{ setComment("离线配置迁移自动提交"); }}, actor);
        var approved = approvalService.approve(request.getId(), new GovernanceReviewRequest() {{ setComment("离线配置迁移自动审批"); }}, actor,
                applied -> appliedFields.putAll(applied.fieldIdMapping()));
        if (!"APPROVED".equals(approved.getStatus()))
            throw new IllegalStateException("离线资源审批未生效: " + type + "，状态: " + approved.getStatus() + (approved.getReviewComment()==null ? "" : "，原因：" + approved.getReviewComment()));
        if (approved.getResourceId() == null || approved.getResourceId() <= 0)
            throw new IllegalStateException("离线资源审批未返回目标资源 ID: " + type);
        if (choice!=null || fixed!=null && fixed.numbered()!=null) importedHeads.put(key,fixedVersions.applied(request.getId()).getId());
        return approved.getResourceId();
    }

    /**
     * 已有资源只发布独立版本，禁止通过导入更新原业务版本。
     *
     * @param draft 接收版本策略的审批草稿
     * @param fixed 固定业务版本的比较和覆盖选择
     */
    private static void configureFixedDraft(GovernanceDraftRequest draft, TransferFixedVersionPlan.Choice fixed) {
        if (fixed == null) return;
        draft.setPublishMode("NEW_FIXED");
    }

    /**
     * 在目标环境创建或复用规则后的身份信息，用于后续关联、审批和版本固定。
     *
     * @param definitionId 目标规则定义主键
     * @param revisionId 本次写入的修订主键，复用时可为空
     * @param bindingId 预留的业务版本绑定主键，未要求固定时为空
     */
    record ImportedRule(long definitionId, Long revisionId, Long bindingId) {
        /**
         * 保存未预留固定版本绑定的规则迁移结果。
         *
         * @param definitionId 规则定义主键
         * @param revisionId 新建的目标修订主键，复用时可为空
         */
        ImportedRule(long definitionId, Long revisionId) { this(definitionId,revisionId,null); }
    }

    /**
     * 以普通版本方式导入规则设计内容并按选项决定是否发布。
     *
     * @param configuration 待迁移的业务配置
     * @param existingId 已匹配的目标主键，新建时为空
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param targetProjectId 目标项目主键
     * @param actor 当前操作人标识
     * @param newRuleDrafts 已建立但尚未发布的规则定义主键集合
     * @param publishImmediately 是否同步提交并审批发布
     * @return 写入后的定义和修订身份
     */
    private ImportedRule importRuleDraft(Map<String, Object> configuration, Long existingId,
                                 TransferImportOptions options, Long targetProjectId, String actor, Set<Long> newRuleDrafts, boolean publishImmediately) {
        return importRuleDraft(configuration,existingId,options,targetProjectId,actor,newRuleDrafts,publishImmediately,null,false,null);
    }

    /**
     * 按目标定义创建并保存独立修订，处理固定版本预留、无变更复用和显式发布审批。
     *
     * @param configuration 待迁移的业务配置
     * @param existingId 已匹配的目标主键，新建时为空
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param targetProjectId 目标项目主键
     * @param actor 当前操作人标识
     * @param newRuleDrafts 已建立但尚未发布的规则定义主键集合
     * @param publishImmediately 是否同步提交并审批发布
     * @param fixed 固定业务版本的比较和覆盖选择
     * @param selectedFixed 是否需要预留导入版本绑定
     * @param decision 本规则的独立迁移选择
     * @return 目标定义、修订及可选的预留绑定主键
     */
    private ImportedRule importRuleDraft(Map<String,Object> configuration, Long existingId, TransferImportOptions options,
                                         Long targetProjectId, String actor, Set<Long> newRuleDrafts, boolean publishImmediately,
                                         TransferFixedVersionPlan.Choice fixed, boolean selectedFixed, TransferImportDecisions.Row decision) {
        if (existingId != null && !options.updatingSetProject() && options.overwriteSelection() == null && fixed == null) throw new IllegalArgumentException("规则覆盖必须通过规则审批流程选择目标修订");
        RuleDefinition definition = JSON.parseObject(CanonicalJson.write(configuration), RuleDefinition.class);
        definition.setId(null);
        definition.setProjectId(projectId(TransferResourceType.RULE, options, targetProjectId));
        definition.setScope("GLOBAL".equals(configuration.get("scope")) || "GLOBAL".equals(options.normalizedScope()) ? "GLOBAL" : "PROJECT");
        Long target = existingId == null ? definitionService.createWithContent(definition).getId() : existingId;
        RuleRevision revision = lifecycleService.createDraft(target, null);
        lifecycleService.preserveImportedFieldLabels(revision,configuration);
        if (fixed != null) lifecycleService.configureIndependentVersion(revision);
        Map<String, Object> content = object(configuration.get("content"));
        RuleDraftSaveRequest save = new RuleDraftSaveRequest();
        save.setDefinitionId(target);
        save.setRevisionId(revision.getId());
        save.setLockVersion(revision.getLockVersion() == null ? 0 : revision.getLockVersion());
        Object design = content.getOrDefault("modelJson", "{}");
        save.setModelJson(design instanceof String text ? text : CanonicalJson.write(design));
        Object api = content.get("openApiConfigJson");
        save.setOpenApiConfigJson(api == null || api instanceof String ? (String) api : CanonicalJson.write(api));
        save.setUpdateOpenApiConfig(true);
        var saved = existingId != null ? draftService.saveProjectUpdate(save, newRuleDrafts)
                : newRuleDrafts.isEmpty() ? draftService.save(save) : draftService.saveImportedDraft(save, newRuleDrafts);
        if (saved == null && existingId != null) {
            lifecycleService.deleteDraft(target, revision.getId(), save.getLockVersion());
            return new ImportedRule(target,null);
        }
        if ((decision!=null || options.updatingSetProject() || existingId != null) && !saved.isCompileSuccess())
            throw new IllegalArgumentException("导入规则编译失败：" + definition.getRuleCode() + " " + saved.getCompileMessage());
        Long bindingId = null;
        if (selectedFixed) {
            var authored = saved.getRevision();
            bindingId = lifecycleService.reserveImportedVersion(authored);
        }
        if (publishImmediately) {
            RuleRevision savedRevision = saved.getRevision();
            RuleLifecycleActionRequest action = new RuleLifecycleActionRequest();
            action.setComment("离线配置迁移按显式选项发布规则");
            RuleRevision submitted = ruleGovernanceSubmissionService.submit(savedRevision.getId(), action);
            GovernanceReviewRequest review = new GovernanceReviewRequest(); review.setComment(action.getComment());
            var approved = approvalService.approve(submitted.getGovernanceRequestId(), review, actor);
            if (!"APPROVED".equals(approved.getStatus())) throw new IllegalStateException("迁移规则发布审批未通过，请重新预检：" + approved.getStatus());
        }
        return new ImportedRule(target,revision.getId(),bindingId);
    }

    /**
     * 按包内普通依赖、历史所属资源及固定版本关系排序，拒绝无法消解的环路。
     *
     * @param resources 本次选择的迁移资源
     * @return 上游先于引用方的写入顺序
     */
    static List<TransferBundle.Resource> topologicalOrder(List<TransferBundle.Resource> resources) {
        Map<String, TransferBundle.Resource> byKey = resources.stream().collect(java.util.stream.Collectors.toMap(
                TransferBundle.Resource::key, value -> value, (left, right) -> left, LinkedHashMap::new));
        List<TransferBundle.Resource> ordered = new ArrayList<>();
        Set<String> done = new LinkedHashSet<>();
        while (ordered.size() < resources.size()) {
            boolean progressed = false;
            for (TransferBundle.Resource resource : resources) {
                if (done.contains(resource.key())) continue;
                boolean ready = resource.references().stream().allMatch(reference ->
                        reference.external() || !byKey.containsKey(reference.targetKey())
                                || done.contains(reference.targetKey()));
                if (ready && resource.latestResourceKey() != null && byKey.containsKey(resource.latestResourceKey()))
                    ready = done.contains(resource.latestResourceKey());
                if (ready) ready = resource.versionReferences().stream()
                        .map(TransferVersionService::ownerKey)
                        .allMatch(key -> !byKey.containsKey(key) || done.contains(key));
                if (ready) { ordered.add(resource); done.add(resource.key()); progressed = true; }
            }
            if (!progressed) throw new IllegalArgumentException("离线资源依赖形成循环，无法安全导入");
        }
        return ordered;
    }

    /**
     * 原地替换包内及外部引用主键，跳过由固定版本处理器负责的路径，必要时补齐规则变量类型。
     *
     * @param configuration 待迁移的业务配置
     * @param resource 当前迁移资源及引用描述
     * @param byKey 按源资源键建立的包内索引
     * @param idMap 源资源键到目标业务主键的映射
     * @param childMap 按源资源键保存的子字段主键映射
     * @param fieldBindings 外部字段引用到目标字段主键的绑定
     */
    private void rewriteReferences(Map<String, Object> configuration, TransferBundle.Resource resource,
                                   Map<String, TransferBundle.Resource> byKey, Map<String, Long> idMap,
                                   Map<String, Map<Long, Long>> childMap,
                                   Map<String, Long> fieldBindings) {
        Map<Long, String> variableTypes = new HashMap<>();
        Set<String> versionPaths = new HashSet<>();
        for (var version : TransferVersionReferences.scan(resource.configuration())) {
            versionPaths.add(version.path());
            versionPaths.addAll(version.ownedPaths());
        }
        for (TransferBundle.Reference reference : resource.references()) {
            // Old format-1 manifests sometimes recorded the operand itself as the binding path.
            // The version mapper owns that node and all of its resource/version identity fields.
            if (versionPaths.contains(reference.path())) continue;
            Long target = idMap.get(reference.targetKey());
            if (target == null) throw new IllegalArgumentException("上游资源尚未导入: " + reference.targetKey());
            if (reference.childPath() != null) {
                String referenceKey = TransferSelection.referenceKey(resource.key(), reference);
                Long mapped = reference.external() ? fieldBindings.get(referenceKey) : null;
                if (mapped == null && !reference.external()) {
                    Object sourceChild = TransferJsonPath.read(byKey.get(reference.targetKey()).configuration(), reference.childPath());
                    mapped = childMap.getOrDefault(reference.targetKey(), Map.of()).get(number(sourceChild));
                }
                if (mapped == null) throw new IllegalArgumentException("源资源子字段无法映射: " + reference.targetKey());
                target = mapped;
            }
            if (resource.key().startsWith("RULE:") && reference.childPath() == null && reference.targetKey().startsWith("VARIABLE:")) {
                Long variableId = target;
                TransferJsonPath.replace(configuration, reference.path(), target, owner ->
                        completeVariableType(owner, reference.path(), () -> variableTypes.computeIfAbsent(variableId, this::targetVariableType)));
            } else {
                TransferJsonPath.replace(configuration, reference.path(), target);
            }
        }
    }

    /**
     * 根据已绑定目标变量的生效定义读取字段类型。
     *
     * @param variableId 目标环境变量主键
     * @return 已声明类型，无法确定时为空串
     */
    private String targetVariableType(Long variableId) {
        ResourceSnapshot snapshot = adapterRegistry.require("VARIABLE").loadEffective(variableId);
        if (snapshot != null && CanonicalJson.readMap(snapshot.snapshotJson()).get("varType") instanceof String type) return type;
        return "";
    }

    /**
     * 仅在规则契约或设计器缺失有效变量类型时读取并补写，跳过固定版本节点。
     *
     * @param owner 接收类型的引用节点
     * @param path 配置字段路径
     * @param declaration 按需读取目标变量类型的函数
     */
    static void completeVariableType(Map<String, Object> owner, String path, java.util.function.Supplier<String> declaration) {
        if ("FIXED".equals(owner.get("versionMode"))) return;
        String key;
        if (path.endsWith("/varId") && (path.startsWith("/inputFieldsJson/") || path.startsWith("/outputFieldsJson/"))) {
            key = "fieldType";
        } else if (path.startsWith("/content/modelJson/") && path.endsWith("/refId") && "REFERENCE".equals(owner.get("kind"))) {
            key = "valueType";
        } else if (path.startsWith("/content/modelJson/") && path.endsWith("/_varId")) {
            key = "varType";
        } else return;
        Object type = owner.get(key);
        if (type == null || type instanceof String text && (text.isBlank() || "?".equals(text.trim()))) {
            String resolved = declaration.get();
            if (resolved != null && !resolved.isBlank() && !"?".equals(resolved.trim())) owner.put(key, resolved);
        }
    }

    /**
     * 检查未打包的上游是否有明确资源和字段绑定，固定版本引用单独处理。
     *
     * @param resources 本次选择的迁移资源
     * @param idMap 源资源键到目标业务主键的映射
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     */
    private void validateExternalReferences(List<TransferBundle.Resource> resources,
                                            Map<String, Long> idMap,
                                            TransferImportOptions options) {
        for (TransferBundle.Resource resource : resources) {
            for (TransferBundle.Reference reference : resource.references()) {
                if (TransferVersionReferences.scan(resource.configuration()).stream().anyMatch(version ->
                        version.path().equals(reference.path()) || version.ownedPaths().contains(reference.path()))) continue;
                if (!reference.external()) continue;
                Long targetId = idMap.get(reference.targetKey());
                if (targetId == null) {
                    throw new IllegalArgumentException("请为外部关联选择目标资源: " + reference.targetKey());
                }
                if (reference.childPath() != null
                        && options.normalizedFieldBindings().get(
                        TransferSelection.referenceKey(resource.key(), reference)) == null) {
                    throw new IllegalArgumentException("请为外部数据对象关联选择目标字段: " + reference.targetKey());
                }
                if (reference.childPath() != null) {
                    Long fieldId = options.normalizedFieldBindings().get(
                            TransferSelection.referenceKey(resource.key(), reference));
                    validateExternalField(TransferKey.parse(reference.targetKey()), targetId, fieldId);
                }
            }
        }
    }

    /**
     * 确认外部子字段确属所选数据对象或模型输出。
     *
     * @param target 外部上游的资源类型及源标识
     * @param targetId 目标资源主键
     * @param fieldId 业务字段主键
     */
    private void validateExternalField(TransferKey target, Long targetId, Long fieldId) {
        boolean model = target.type() == TransferResourceType.MODEL;
        if ((!model && target.type() != TransferResourceType.DATA_OBJECT) || fieldId == null) {
            throw new IllegalArgumentException("外部字段关联必须指向数据对象字段或模型输出字段: " + target.value());
        }
        Map<String, Object> configuration = CanonicalJson.readMap(
                adapterRegistry.require(target.type().name()).loadEffective(targetId).snapshotJson());
        Object fields = configuration.get(model ? "outputFields" : "fields");
        if (!(fields instanceof List<?> list) || list.stream().noneMatch(value ->
                value instanceof Map<?, ?> map && String.valueOf(map.get("id")).equals(String.valueOf(fieldId)))) {
            throw new IllegalArgumentException("目标资源不包含所选字段: " + fieldId);
        }
    }

    /**
     * 校验外部绑定目标的查看权限、存在性及项目归属，规则版本还须检查启用状态。
     *
     * @param target 源端声明的上游身份
     * @param targetId 目标资源主键
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     */
    private void validateExternalTarget(TransferKey target, Long targetId,
                                        TransferImportOptions options) {
        if (consoleResources != null) consoleResources.require(target.type().name(), targetId, "view");
        if (target.type() == TransferResourceType.RULE_VERSION) {
            var binding = ruleVersionBindingMapper.selectById(targetId);
            if (binding == null || !Integer.valueOf(1).equals(binding.getStatus())) {
                throw new IllegalArgumentException("目标规则版本不存在或已下线: " + target.value());
            }
            return;
        }
        if (target.type() == TransferResourceType.PROJECT) {
            if (projectService.getById(targetId) == null) {
                throw new IllegalArgumentException("目标项目不存在: " + target.value());
            }
            return;
        }
        GovernedResourceAdapter adapter = adapterRegistry.require(target.type().name());
        ResourceSnapshot snapshot = adapter.loadEffective(targetId);
        if (snapshot == null) throw new IllegalArgumentException("目标资源不存在: " + target.value());
        if (!"GLOBAL".equals(options.normalizedScope())) {
            Map<String, Object> config = CanonicalJson.readMap(snapshot.snapshotJson());
            Long projectId = number(config.get("projectId"));
            if (projectId != null && options.targetProjectId() != null
                    && projectId > 0 && !projectId.equals(options.targetProjectId())) {
                throw new IllegalArgumentException("目标资源不属于所选项目: " + target.value());
            }
        }
    }

    /**
     * 按完整父子结构产生 ID 映射，字段查询顺序变化不能改变引用关系。
     *
     * @param source 源资源配置
     * @param target 目标资源配置
     * @return 源字段主键到结构一致的目标字段主键的映射
     */
    private Map<Long, Long> reusedFieldMap(Map<String, Object> source, Map<String, Object> target) {
        return TransferObjectFieldIndex.of(source).matchingIds(TransferObjectFieldIndex.of(target));
    }

    /**
     * 在目标范围查找同编码的生效配置，外数 API 还要核对已绑定的数据源。
     *
     * @param type 迁移资源类型
     * @param config 资源业务配置
     * @param projectId 所属项目主键
     * @param references 源配置中的引用关系
     * @return 已有业务记录及可比配置，未匹配时为空
     */
    private ExistingResource findExisting(TransferResourceType type, Map<String, Object> config, Long projectId,
                                          List<TransferBundle.Reference> references, TransferSnapshots snapshots) {
        String code = String.valueOf(config.get(type.codeField));
        if (code == null || "null".equals(code) || governedResourceMapper == null) return null;
        if (projectId == null || projectId < 0) return null;
        if (type == TransferResourceType.VARIABLE && projectId > 0) {
            var candidate = snapshots.variable(projectId, code);
            if (candidate == null) return null;
            var version = candidate.version();
            var row = candidate.resource();
            return new ExistingResource(row.getResourceId(), CanonicalJson.readMap(version.getSnapshotJson()),
                    row.getEffectiveStatus(), new ResourceSnapshot(version.getSnapshotJson(), row.getEffectiveStatus(),
                    version.getSecretPayloadCiphertext(), version.getSecretDigest()));
        }
        for (GovernedResource row : governedResourceMapper.selectList(new LambdaQueryWrapper<GovernedResource>()
                .eq(GovernedResource::getResourceType, type.name()).eq(GovernedResource::getProjectId, projectId))) {
            if (row.getEffectiveVersionId() == null) continue;
            GovernedResourceVersion version = governedResourceVersionMapper.selectById(row.getEffectiveVersionId());
            if (version == null) continue;
            Map<String, Object> current = CanonicalJson.readMap(version.getSnapshotJson());
            if (type == TransferResourceType.DATA_OBJECT) {
                current = CanonicalJson.readMap(adapterRegistry.require(type.name()).loadEffective(row.getResourceId()).snapshotJson());
            }
            if (!code.equals(String.valueOf(current.get(type.codeField)))) continue;
            if (type == TransferResourceType.EXTERNAL_API && references.stream().anyMatch(ref -> "/datasourceId".equals(ref.path()))
                    && !java.util.Objects.equals(number(config.get("datasourceId")),number(current.get("datasourceId")))) continue;
            if (type == TransferResourceType.MODEL && secretCodec != null) {
                current = secretCodec.restore(new ResourceSnapshot(version.getSnapshotJson(), row.getEffectiveStatus(),
                        version.getSecretPayloadCiphertext(), version.getSecretDigest()));
            }
            return new ExistingResource(row.getResourceId(), current, row.getEffectiveStatus(), new ResourceSnapshot(version.getSnapshotJson(),
                    row.getEffectiveStatus(), version.getSecretPayloadCiphertext(), version.getSecretDigest()));
        }
        return null;
    }

    /**
     * 为已有全局共享资源建立治理基线，遇到多个同码候选时中止。
     *
     * @param type 迁移资源类型
     * @param config 资源业务配置
     */
    private void bootstrapShared(TransferResourceType type, Map<String,Object> config) {
        if (!Set.of(TransferResourceType.VARIABLE, TransferResourceType.DATA_OBJECT, TransferResourceType.FUNCTION,
                TransferResourceType.MODEL, TransferResourceType.LIST_LIBRARY, TransferResourceType.EXTERNAL_DATASOURCE,
                TransferResourceType.DATABASE, TransferResourceType.SFTP, TransferResourceType.BILLING_CONFIG,
                TransferResourceType.FIELD_VALIDATION).contains(type)) return;
        String column = com.baomidou.mybatisplus.core.toolkit.StringUtils.camelToUnderline(type.codeField);
        var ids = jdbc.queryForList("SELECT id FROM " + type.table + " WHERE scope='GLOBAL' AND project_id=0 AND "
                + column + "=? AND status<>-1", Long.class, config.get(type.codeField));
        if (ids.size() > 1) throw new IllegalArgumentException("目标环境全局资源编码不唯一");
        if (!ids.isEmpty()) {
            if (consoleResources != null) consoleResources.require(type.name(), ids.get(0), "view");
            governanceBootstrapService.ensure(type.name(), ids.get(0));
        }
    }

    /**
     * 按实际操作核对上传、创建或编辑权限，并逐项检查提交、审批和模型文件替换授权。
     *
     * @param type 迁移资源类型
     * @param existingId 已匹配的目标主键，新建时为空
     * @param configuration 待迁移的业务配置
     * @param projectId 所属项目主键
     * @param submits 是否会提交审批
     * @param approves 是否会执行审批
     * @param hasFile 是否写入需要替换权限的模型文件
     */
    private void requireImportWrite(TransferResourceType type, Long existingId, Map<String,Object> configuration,
                                    Long projectId, boolean submits, boolean approves, boolean hasFile) {
        if (consoleResources == null) return;
        var snapshot = new com.alibaba.fastjson.JSONObject(configuration);
        if (existingId != null) consoleResources.require(type.name(), existingId, "edit");
        consoleResources.checkModules(type.name(), existingId, snapshot, "upload", projectId);
        if (submits) {
            consoleProjects.requirePermission("approval:submit", projectId);
            consoleResources.checkModules(type.name(),existingId,snapshot,"submit",projectId);
        }
        if (approves) {
            consoleProjects.requirePermission("approval:approve", projectId);
            consoleResources.checkModules(type.name(),existingId,snapshot,"approve",projectId);
        }
        if (type == TransferResourceType.MODEL && hasFile && existingId != null)
            consoleProjects.requirePermission("model:replace", projectId);
        consoleResources.checkModules(type.name(), existingId, snapshot, existingId == null ? "create" : "edit", projectId);
    }

    /**
     * 迁移过程中可供比较、复用或覆盖的目标资源，保留其生效证据以复核配置差异。
     *
     * @param id 目标业务资源主键
     * @param configuration 实际读取的目标配置
     * @param status 现有生效状态
     * @param snapshot 可选的受保护治理快照
     */
    private record ExistingResource(Long id, Map<String, Object> configuration, String status, ResourceSnapshot snapshot) { }

    /**
     * 先验证整包归属，禁止写入一部分后才发现目标项目无效。
     *
     * @param resources 本次选择的迁移资源
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param createProject 是否新建目标项目
     */
    private void validateProjectTargets(List<TransferBundle.Resource> resources, TransferImportOptions options,
                                        boolean createProject) {
        if ("GLOBAL".equals(options.normalizedScope())) return;
        if (createProject) {
            if (options.targetProjectId() != null || (options.projectBindings() != null && !options.projectBindings().isEmpty())) {
                throw new IllegalArgumentException("新建项目不能同时指定已有项目绑定");
            }
            long projectCount = resources.stream().filter(resource -> TransferKey.parse(resource.key()).type() == TransferResourceType.PROJECT).count();
            if (projectCount > 1) {
                throw new IllegalArgumentException("包含多个源项目时请显式配置项目绑定，不能同时新建单一目标项目");
            }
            if (projectCount == 0 && (options.projectCode() == null || options.projectCode().isBlank())) {
                throw new IllegalArgumentException("新建项目必须填写项目编码");
            }
            return;
        }
        Set<Long> targets = new LinkedHashSet<>();
        for (TransferBundle.Resource resource : resources) {
            TransferKey source = TransferKey.parse(resource.key());
            if (source.type() == TransferResourceType.RULE_VERSION || source.type() == TransferResourceType.FUNCTION
                    && TransferFunctionTargets.reserved(resource.configuration())) continue;
            Map<String, Object> config = source.type() == TransferResourceType.PROJECT
                    ? Map.of("projectId", source.id()) : resource.configuration();
            targets.add(resolveTargetProjectId(config, options, options.targetProjectId()));
        }
        for (Long id : targets) {
            RuleProject target = projectService.getById(id);
            if (target == null || Integer.valueOf(-1).equals(target.getStatus())) {
                throw new IllegalArgumentException("目标项目不存在或已删除，ID=" + id);
            }
        }
    }

    /**
     * 将非项目资源的归属改写为全局或已绑定的目标项目。
     *
     * @param config 资源业务配置
     * @param type 迁移资源类型
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param targetProjectId 目标项目主键
     */
    private void applyTargetScope(Map<String, Object> config, TransferResourceType type, TransferImportOptions options,
                                  Long targetProjectId) {
        if (type == TransferResourceType.PROJECT) return;
        config.put("scope", options.normalizedScope());
        config.put("projectId", "GLOBAL".equals(options.normalizedScope())
                ? 0L : resolveTargetProjectId(config, options, targetProjectId));
    }
    /**
     * 计算传给审批申请的项目归属。
     *
     * @param type 迁移资源类型
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param targetProjectId 目标项目主键
     * @return 项目本身为空，全局资源为零，其他资源使用目标项目主键
     */
    private Long projectId(TransferResourceType type, TransferImportOptions options, Long targetProjectId) {
        return type == TransferResourceType.PROJECT ? null : "GLOBAL".equals(options.normalizedScope()) ? 0L : targetProjectId;
    }

    /**
     * 为独立全局资源另建指定的接收项目。
     *
     * @param dest 确认的新项目编码与名称
     * @param actor 当前操作人标识
     * @return 已创建的项目主键
     */
    Long createGlobalDestination(TransferImportDecisions.Destination dest,String actor) {
        var options=new TransferImportOptions(null,"PROJECT","REUSE","REUSE","",true,dest.code(),dest.name(),Map.of());
        return importProject(Map.of(),options,actor);
    }

    /**
     * 去除源端凭据和追踪编码，使用目标环境生成的身份及令牌创建项目并登记基准。
     *
     * @param configuration 待迁移的业务配置
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param actor 当前操作人标识
     * @return 目标库生成的实际项目主键
     */
    private Long importProject(Map<String, Object> configuration, TransferImportOptions options, String actor) {
        String projectCode = firstText(options.projectCode(), configuration.get("projectCode"));
        String projectName = firstText(options.projectName(), configuration.get("projectName"), projectCode);
        if (projectCode == null || projectCode.isBlank()) throw new IllegalArgumentException("新建项目必须填写项目编码");
        RuleProject project = JSON.parseObject(CanonicalJson.write(configuration), RuleProject.class);
        project.setId(null);
        project.setProjectCode(projectCode);
        project.setProjectName(projectName);
        project.setStatus(1);
        project.setAccessToken(null);
        project.setTraceScopeCode(null);
        project.setCreateBy(actor);
        project.setUpdateBy(actor);
        // 生成项目 ID 后还要写入追踪标识，这两次写入同属本次新增项目。
        com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler.withTransferActions(() -> {
            if (consoleResources != null) consoleResources.authorizeProjectCreation();
            return projectService.createProjectWithToken(project);
        });
        if (project.getId() == null) throw new IllegalStateException("新建项目未返回目标 ID");
        if (consoleProjects != null) {
            for (var permission : List.of("transfer:import", "project:upload", "project:create", "project:submit", "project:approve", "approval:submit", "approval:approve"))
                consoleProjects.requirePermission(permission, project.getId());
        }
        if (governanceBootstrapService != null) governanceBootstrapService.ensure(GovernanceResourceTypes.PROJECT, project.getId());
        return project.getId();
    }

    /**
     * 按优先级选择已填写的项目文本配置。
     *
     * @param values 候选文本
     * @return 首个去除首尾空白的文本，没有时为空
     */
    private String firstText(String... values) {
        for (String value : values) if (value != null && !value.isBlank()) return value.trim();
        return null;
    }
    /**
     * 将不同来源的项目配置转为文本后按顺序选择。
     *
     * @param values 选项和原配置中的候选值
     * @return 首个非空白的裁剪结果，没有时为 null
     */
    private String firstText(Object... values) {
        for (Object value : values) if (value != null && !String.valueOf(value).isBlank()) return String.valueOf(value).trim();
        return null;
    }
    /**
     * 全局资源归零，项目资源优先使用显式项目映射，缺少有效目标时拒绝导入。
     *
     * @param configuration 待迁移的业务配置
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param fallback 未单独绑定源项目时使用的目标主键
     * @return 实际的目标项目主键
     */
    private Long resolveTargetProjectId(Map<String, Object> configuration, TransferImportOptions options,
                                        Long fallback) {
        if ("GLOBAL".equals(options.normalizedScope())) return 0L;
        Object sourceProject = configuration.get("projectId");
        if (options.projectBindings() != null && sourceProject != null) {
            Long mapped = options.projectBindings().get(String.valueOf(sourceProject));
            if (mapped != null && mapped > 0) return mapped;
        }
        if (fallback != null && fallback > 0) return fallback;
        throw new IllegalArgumentException("项目级资源缺少目标项目绑定");
    }
    /**
     * 按资源类型对名称和编码追加导入后缀，同一属性只修改一次。
     *
     * @param config 资源业务配置
     * @param type 迁移资源类型
     * @param suffix 新建副本时追加的后缀
     */
    private void addSuffix(Map<String, Object> config, TransferResourceType type, String suffix) {
        if (config.get(type.codeField) != null) config.put(type.codeField, config.get(type.codeField) + suffix);
        if (config.get(type.nameField) != null && !type.nameField.equals(type.codeField)) config.put(type.nameField, config.get(type.nameField) + suffix);
    }
    /**
     * 在修改项目模板或配置前通过 JSON 复制嵌套内容。
     *
     * @param config 资源业务配置
     * @return 可独立编辑的配置副本
     */
    @SuppressWarnings("unchecked") private Map<String, Object> copy(Map<String, Object> config) { return JSON.parseObject(JSON.toJSONString(config), Map.class); }
    /**
     * 以映射读取迁移配置的对象节点。
     *
     * @param value 待检查的字段值
     * @return 原映射，非映射时为空
     */
    @SuppressWarnings("unchecked") private Map<String, Object> object(Object value) { return value instanceof Map<?, ?> ? (Map<String, Object>) value : Map.of(); }
    /**
     * 读取配置中的子项数组，方便逐项替换引用。
     *
     * @param value 待检查的字段值
     * @return 原列表，非列表时为空
     */
    private List<?> list(Object value) { return value instanceof List<?> list ? list : List.of(); }
    /**
     * 从迁移配置解析可选主键。
     *
     * @param value 待检查的字段值
     * @return 长整型值，格式错误时为 null
     */
    private Long number(Object value) { try { return value == null ? null : Long.valueOf(String.valueOf(value)); } catch (RuntimeException ignored) { return null; } }
    /**
     * 从迁移配置读取可选状态或版本号。
     *
     * @param value 待检查的字段值
     * @return 整数值，格式错误时为 null
     */
    private Integer integer(Object value) { try { return value == null ? null : Integer.valueOf(String.valueOf(value)); } catch (RuntimeException ignored) { return null; } }
    /**
     * 汇总单项迁移的源身份和实际处理情况。
     *
     * @param resource 当前迁移资源及引用描述
     * @param id 实际写入或复用的目标主键
     * @param status 单项导入结果状态
     * @param message 本次处理的提示信息
     * @return 含源键、目标主键、状态和提示的回执
     */
    private Map<String, Object> row(TransferBundle.Resource resource, Long id, String status, String message) {
        Map<String, Object> value = new LinkedHashMap<>(); value.put("sourceKey", resource.key()); value.put("targetId", id); value.put("status", status); value.put("message", message); return value;
    }
}
