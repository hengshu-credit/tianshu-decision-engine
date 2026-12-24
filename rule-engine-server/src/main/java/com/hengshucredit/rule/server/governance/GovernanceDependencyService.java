package com.hengshucredit.rule.server.governance;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;
import com.hengshucredit.rule.model.entity.GovernanceDependencySnapshot;
import com.hengshucredit.rule.model.entity.GovernedResource;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.mapper.GovernanceDependencySnapshotMapper;
import com.hengshucredit.rule.server.mapper.GovernedResourceMapper;
import com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 管理审批依赖的解析、冻结和再次核查。按资源类型、所属主键、版本来源及摘要确认提交证据仍有效。
 */
@Service
public class GovernanceDependencyService {
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.security.ConsoleProjectAccess consoleProjects;

    @Autowired @org.springframework.context.annotation.Lazy
    private com.hengshucredit.rule.server.service.ResourceVersionService resourceVersions;
    @Autowired private com.hengshucredit.rule.server.service.RuleVersionBindingService ruleVersions;

    private static final Set<String> EFFECTIVE_STATUSES = Set.of(
            "ACTIVE", "ENABLED", "PUBLISHED", "1");

    @Autowired(required = false)
    private GovernedResourceMapper resourceMapper;
    @Autowired(required = false)
    private GovernedResourceVersionMapper versionMapper;
    @Autowired(required = false)
    private GovernanceDependencySnapshotMapper dependencySnapshotMapper;
    @Autowired(required = false)
    private GovernanceResourceBootstrapService bootstrapService;
    @Autowired(required = false)
    private com.hengshucredit.rule.server.mapper.RuleDefinitionMapper definitionMapper;
    @Autowired(required = false)
    private com.hengshucredit.rule.server.mapper.RuleModelMapper modelMapper;
    @Autowired(required = false)
    private com.hengshucredit.rule.server.mapper.RuleModelOutputFieldMapper modelOutputFieldMapper;

    /**
     * 合并资源自身校验与依赖解析结果，按类型、主键、路径排序后计算稳定摘要。
     *
     * @param sourceResourceType 发起引用的资源类型
     * @param sourceResourceId 发起引用的业务资源主键
     * @param dependencies 上游依赖集合
     * @param validationIssues 资源适配器已经收集的问题
     * @return 含校验问题、依赖清单及摘要的预检报告
     */
    public GovernancePreflightReport preflight(
            String sourceResourceType,
            Long sourceResourceId,
            List<ResourceDependencyRef> dependencies,
            List<GovernanceIssue> validationIssues) {
        List<GovernanceIssue> errors = new ArrayList<>();
        List<GovernanceIssue> warnings = new ArrayList<>();
        splitIssues(validationIssues, errors, warnings);

        List<GovernancePreflightReport.ResolvedDependency> resolved =
                new ArrayList<>();
        for (ResourceDependencyRef dependency : safe(dependencies)) {
            resolved.add(resolve(sourceResourceType, sourceResourceId,
                    dependency, errors, warnings));
        }
        resolved.sort(Comparator
                .comparing(GovernancePreflightReport.ResolvedDependency
                        ::targetResourceType)
                .thenComparing(
                        GovernancePreflightReport.ResolvedDependency
                                ::targetResourceId)
                .thenComparing(value -> value.referencePath() == null
                        ? "" : value.referencePath()));
        return report(errors, warnings, resolved);
    }

    /**
     * 审批落库前重新解析冻结依赖，检查资源可用性、固定版本覆盖和摘要变化。
     *
     * @param submitted 提交时冻结的依赖清单
     * @return 含校验问题、依赖清单及摘要的预检报告
     */
    public GovernancePreflightReport revalidate(
            List<GovernancePreflightReport.ResolvedDependency> submitted) {
        List<GovernanceIssue> errors = new ArrayList<>();
        List<GovernanceIssue> warnings = new ArrayList<>();
        List<GovernancePreflightReport.ResolvedDependency> resolved =
                new ArrayList<>();
        for (GovernancePreflightReport.ResolvedDependency previous
                : safeResolved(submitted)) {
            if (previous.versionSelection() != null) {
                List<GovernanceIssue> selectedErrors = new ArrayList<>();
                var selected = resolveFixed(new ResourceDependencyRef(previous.targetResourceType(), previous.targetResourceId(),
                        previous.targetResourceType(), previous.referencePath(), previous.relationType(), previous.required(),
                        previous.versionSelection()), selectedErrors);
                errors.addAll(selectedErrors);
                if (selectedErrors.isEmpty()) {
                    if (!safeEquals(previous.targetVersionId(), selected.targetVersionId())
                            || !safeEquals(previous.targetResourceType(), selected.targetResourceType())
                            || !safeEquals(previous.targetResourceId(), selected.targetResourceId())) {
                        errors.add(issue("DEPENDENCY_VERSION_CHANGED", "指定版本在提交后已被覆盖，请重新提交审批", previous));
                        selected = selectedIssue(selected, "VERSION_CHANGED", "DEPENDENCY_VERSION_CHANGED", "指定版本在提交后已被覆盖，请重新提交审批");
                    } else if (!safeEquals(previous.targetDigest(), selected.targetDigest())) {
                        errors.add(issue("DEPENDENCY_DIGEST_CHANGED", "指定版本摘要已变化，请重新提交审批", previous));
                        selected = selectedIssue(selected, "DIGEST_CHANGED", "DEPENDENCY_DIGEST_CHANGED", "指定版本摘要已变化，请重新提交审批");
                    }
                }
                resolved.add(selected);
                continue;
            }
            GovernedResource target = findTarget(
                    previous.targetResourceType(),
                    previous.targetResourceId());
            if (target == null) {
                errors.add(issue("DEPENDENCY_MISSING",
                        "依赖资源不存在", previous));
                resolved.add(withIssue(previous, "MISSING",
                        "DEPENDENCY_MISSING", "依赖资源不存在"));
                continue;
            }
            if (!isEffective(target)) {
                errors.add(issue("DEPENDENCY_INACTIVE",
                        "依赖资源当前未生效", previous));
                resolved.add(current(previous, target, "INACTIVE",
                        null, "DEPENDENCY_INACTIVE", "依赖资源当前未生效"));
                continue;
            }
            if (!target.getEffectiveVersionId()
                    .equals(previous.targetVersionId())) {
                errors.add(issue("DEPENDENCY_VERSION_CHANGED",
                        "依赖资源在提交后已变更版本，请重新提交审批", previous));
                GovernedResourceVersion current =
                        findVersion(target.getEffectiveVersionId());
                resolved.add(current(previous, target,
                        "VERSION_CHANGED", current,
                        "DEPENDENCY_VERSION_CHANGED",
                        "依赖资源在提交后已变更版本，请重新提交审批"));
                continue;
            }
            GovernedResourceVersion version =
                    findVersion(target.getEffectiveVersionId());
            if (version == null) {
                errors.add(issue("DEPENDENCY_VERSION_MISSING",
                        "依赖资源的生效版本不存在", previous));
                resolved.add(current(previous, target,
                        "VERSION_MISSING", null,
                        "DEPENDENCY_VERSION_MISSING",
                        "依赖资源的生效版本不存在"));
                continue;
            }
            if (!safeEquals(previous.targetDigest(),
                    version.getSnapshotDigest())) {
                errors.add(issue("DEPENDENCY_DIGEST_CHANGED",
                        "依赖资源版本摘要已变化，请重新提交审批", previous));
                resolved.add(current(previous, target,
                        "DIGEST_CHANGED", version,
                        "DEPENDENCY_DIGEST_CHANGED",
                        "依赖资源版本摘要已变化，请重新提交审批"));
                continue;
            }
            resolved.add(current(previous, target, "RESOLVED",
                    version, null, null));
        }
        resolved.sort(Comparator
                .comparing(GovernancePreflightReport.ResolvedDependency
                        ::targetResourceType)
                .thenComparing(
                        GovernancePreflightReport.ResolvedDependency
                                ::targetResourceId));
        return report(errors, warnings, resolved);
    }

    /**
     * 在已锁定申请的事务内替换依赖快照。先插入新记录，再以首条新 ID 为界分批清理旧记录。
     *
     * @param request 当前审批申请
     * @param report 包含依赖及校验结论的预检报告
     * @param versionId 依赖所属版本主键，草稿阶段为空
     */
    public void persist(GovernanceApprovalRequest request,
                        GovernancePreflightReport report,
                        Long versionId) {
        if (dependencySnapshotMapper == null) {
            return;
        }
        if (report.dependencies().isEmpty()) {
            dependencySnapshotMapper.delete(new LambdaUpdateWrapper<GovernanceDependencySnapshot>()
                    .eq(GovernanceDependencySnapshot::getRequestId, request.getId()));
            return;
        }
        // 外层事务已锁定或新建审批请求。先写新行，让按 request_id 清理旧行的范围止于本事务自己的记录。
        // 空区间先 DELETE 再 INSERT 会让不同请求同时持有相同间隙锁，又相互等待插入意向。
        Long firstNewId = null;
        for (GovernancePreflightReport.ResolvedDependency dependency
                : report.dependencies()) {
            GovernanceDependencySnapshot row =
                    new GovernanceDependencySnapshot();
            row.setRequestId(request.getId());
            row.setVersionId(versionId);
            row.setSourceResourceType(request.getResourceType());
            row.setSourceResourceId(request.getResourceId());
            row.setTargetResourceType(
                    dependency.targetResourceType());
            row.setTargetResourceId(dependency.targetResourceId());
            row.setTargetVersionId(dependency.targetVersionId());
            row.setTargetVersionNo(dependency.targetVersionNo());
            row.setVersionSelectionJson(dependency.versionSelection() == null ? null
                    : com.hengshucredit.rule.server.artifact.CanonicalJson.write(dependency.versionSelection()));
            row.setReferencePath(dependency.referencePath());
            row.setRelationType(dependency.relationType());
            row.setRequired(dependency.required() ? 1 : 0);
            row.setResolutionStatus(dependency.resolutionStatus());
            row.setTargetDigest(dependency.targetDigest());
            row.setIssueCode(dependency.issueCode());
            row.setIssueMessage(dependency.issueMessage());
            if (dependencySnapshotMapper.insert(row) != 1 || row.getId() == null) {
                throw new IllegalStateException("审批依赖快照未成功写入");
            }
            if (firstNewId == null) firstNewId = row.getId();
        }
        List<Long> preceding;
        int batchSize = 500;
        do {
            preceding = dependencySnapshotMapper.lockPreceding(request.getId(), firstNewId, batchSize);
            if (!preceding.isEmpty() && dependencySnapshotMapper.deleteByIds(preceding) != preceding.size()) {
                throw new IllegalStateException("审批依赖旧快照清理不完整");
            }
        } while (preceding.size() == batchSize);
    }

    /**
     * 按保存顺序恢复依赖的目标版本、摘要和指定版本策略。
     *
     * @param requestId 审批申请主键
     * @return 申请关联的依赖快照
     */
    public List<GovernancePreflightReport.ResolvedDependency> load(
            Long requestId) {
        if (dependencySnapshotMapper == null) {
            return List.of();
        }
        return dependencySnapshotMapper.selectList(new LambdaQueryWrapper<
                        GovernanceDependencySnapshot>()
                        .eq(GovernanceDependencySnapshot::getRequestId,
                                requestId)
                        .orderByAsc(GovernanceDependencySnapshot::getId))
                .stream()
                .map(row -> new GovernancePreflightReport
                        .ResolvedDependency(
                        row.getTargetResourceType(),
                        row.getTargetResourceId(),
                        row.getTargetVersionId(),
                        row.getTargetVersionNo(),
                        row.getReferencePath(),
                        row.getRelationType(),
                        Integer.valueOf(1).equals(row.getRequired()),
                        row.getResolutionStatus(),
                        row.getTargetDigest(),
                        row.getIssueCode(),
                        row.getIssueMessage(), DependencyVersionSelection.read(row.getVersionSelectionJson())))
                .toList();
    }

    /**
     * 将申请依赖记录绑定到本次实际生成的版本。
     *
     * @param requestId 审批申请主键
     * @param versionId 版本记录主键
     */
    public void bindVersion(Long requestId, Long versionId) {
        if (dependencySnapshotMapper == null) {
            return;
        }
        GovernanceDependencySnapshot update =
                new GovernanceDependencySnapshot();
        update.setVersionId(versionId);
        dependencySnapshotMapper.update(update, new LambdaUpdateWrapper<
                GovernanceDependencySnapshot>()
                .eq(GovernanceDependencySnapshot::getRequestId,
                        requestId));
    }

    /**
     * 查询上游治理状态，项目引用受限时只读必要元数据，未接入的业务资源尝试建立基准。
     *
     * @param resourceType 治理资源类型
     * @param resourceId 业务资源主键
     * @return 上游治理记录，未找到时为 null
     */
    protected GovernedResource findTarget(String resourceType,
                                          Long resourceId) {
        if (resourceMapper == null) {
            return null;
        }
        if (projectReferenceOnly(resourceType, resourceId)) return resourceMapper.selectProjectReferenceMetadata(resourceId);
        GovernedResource resource = resourceMapper.selectOne(
                new LambdaQueryWrapper<
                GovernedResource>()
                .eq(GovernedResource::getResourceType,
                        normalizeType(resourceType))
                .eq(GovernedResource::getResourceId, resourceId)
                .last("LIMIT 1"));
        if (resource == null && bootstrapService != null
                && resourceId != null && resourceId > 0) {
            try {
                return bootstrapService.ensure(
                        resourceType, resourceId);
            } catch (IllegalArgumentException notFound) {
                return null;
            }
        }
        return resource;
    }

    /**
     * 仅读取版本主键与快照摘要进行依赖复核。
     *
     * @param versionId 版本记录主键
     * @return 版本摘要记录，不存在时为 null
     */
    protected GovernedResourceVersion findVersion(Long versionId) {
        return versionMapper == null || versionId == null
                ? null : versionMapper.selectOne(new LambdaQueryWrapper<GovernedResourceVersion>()
                        .select(GovernedResourceVersion::getId, GovernedResourceVersion::getSnapshotDigest)
                        .eq(GovernedResourceVersion::getId, versionId));
    }

    /**
     * 将字段引用归到正确资源，检测类型冲突、自引用、缺失和未生效状态，固定版本走独立解析。
     *
     * @param sourceResourceType 发起引用的资源类型
     * @param sourceResourceId 发起引用的业务资源主键
     * @param dependency 待判断的资源引用
     * @param errors 阻止审批的错误列表
     * @param warnings 供审核参考的警告列表
     * @return 包含解析状态、目标版本和诊断的依赖记录
     */
    private GovernancePreflightReport.ResolvedDependency resolve(
            String sourceResourceType,
            Long sourceResourceId,
            ResourceDependencyRef dependency,
            List<GovernanceIssue> errors,
            List<GovernanceIssue> warnings) {
        if (dependency.versionSelection() != null) {
            var selected = resolveFixed(dependency, errors);
            if (selected.targetResourceType().equals(normalizeType(sourceResourceType))
                    && selected.targetResourceId().equals(sourceResourceId)) {
                var issue = issue("DEPENDENCY_SELF_REFERENCE", "资源不能依赖自身", selected);
                errors.add(issue);
                return selectedIssue(selected, "SELF_REFERENCE", issue.code(), issue.message());
            }
            return selected;
        }
        if ("MODEL_OUTPUT".equals(normalizeType(dependency.targetResourceType()))
                && (dependency.refType() == null || "MODEL_OUTPUT".equalsIgnoreCase(dependency.refType()))
                && modelOutputFieldMapper != null) {
            var field = modelOutputFieldMapper.selectById(dependency.targetResourceId());
            if (field != null && field.getModelId() != null) {
                dependency = new ResourceDependencyRef("MODEL", field.getModelId(), "MODEL", dependency.referencePath(),
                        dependency.relationType(), dependency.required());
            }
        }
        String targetType = normalizeType(
                dependency.targetResourceType());
        // 根引用使用对象自身的 ID，发布状态和版本归属于 DATA_OBJECT。
        String ownerType = "DATA_OBJECT_ROOT".equalsIgnoreCase(dependency.refType())
                ? GovernanceResourceTypes.DATA_OBJECT : dependency.refType();
        if (ownerType != null && !ownerType.isBlank() && !targetType.equals(normalizeType(ownerType))) {
            GovernanceIssue issue = GovernanceIssue.error(
                    "DEPENDENCY_TYPE_MISMATCH",
                    "依赖引用类型与目标资源类型不一致",
                    targetType, dependency.targetResourceId(),
                    dependency.referencePath());
            errors.add(issue);
            return unresolved(dependency, "TYPE_MISMATCH", issue);
        }
        if (targetType.equals(normalizeType(sourceResourceType))
                && dependency.targetResourceId().equals(sourceResourceId)) {
            GovernanceIssue issue = GovernanceIssue.error(
                    "DEPENDENCY_SELF_REFERENCE",
                    "资源不能依赖自身", targetType,
                    dependency.targetResourceId(),
                    dependency.referencePath());
            errors.add(issue);
            return unresolved(dependency, "SELF_REFERENCE", issue);
        }
        GovernedResource target = findTarget(
                targetType, dependency.targetResourceId());
        if (target == null) {
            GovernanceIssue issue = GovernanceIssue.error("DEPENDENCY_MISSING",
                    "依赖资源不存在", targetType,
                    dependency.targetResourceId(),
                    dependency.referencePath());
            add(issue, errors, warnings);
            return unresolved(dependency, "MISSING", issue);
        }
        if (!isEffective(target)) {
            GovernanceIssue issue = GovernanceIssue.error("DEPENDENCY_INACTIVE",
                    "上游资源尚未发布或已停用，请先发布上游资源", targetType,
                    dependency.targetResourceId(),
                    dependency.referencePath());
            add(issue, errors, warnings);
            return current(dependency, target, "INACTIVE",
                    null, issue.code(), issue.message());
        }
        GovernedResourceVersion version = projectReferenceOnly(targetType, dependency.targetResourceId())
                ? versionMapper.selectProjectReferenceMetadata(target.getEffectiveVersionId()) : findVersion(target.getEffectiveVersionId());
        if (version == null) {
            GovernanceIssue issue = GovernanceIssue.error(
                    "DEPENDENCY_VERSION_MISSING",
                    "依赖资源的生效版本不存在", targetType,
                    dependency.targetResourceId(),
                    dependency.referencePath());
            errors.add(issue);
            return current(dependency, target, "VERSION_MISSING",
                    null, issue.code(), issue.message());
        }
        return current(dependency, target, "RESOLVED",
                version, null, null);
    }

    /**
     * 核对治理生效指针，规则和模型还需检查业务启用状态及已发布版本。
     *
     * @param resource 受治理的资源记录
     * @return 目标当前可用于依赖时为 true
     */
    private boolean isEffective(GovernedResource resource) {
        if ("RULE".equals(resource.getResourceType()) && definitionMapper != null) {
            var rule = definitionMapper.selectById(resource.getResourceId());
            if (rule == null || !Integer.valueOf(1).equals(rule.getStatus())
                    || rule.getPublishedVersion() == null || rule.getPublishedVersion() <= 0) return false;
        }
        if ("MODEL".equals(resource.getResourceType()) && modelMapper != null) {
            var model = modelMapper.selectOne(new LambdaQueryWrapper<com.hengshucredit.rule.model.entity.RuleModel>()
                    .select(com.hengshucredit.rule.model.entity.RuleModel::getId,
                            com.hengshucredit.rule.model.entity.RuleModel::getStatus,
                            com.hengshucredit.rule.model.entity.RuleModel::getPublishedVersion)
                    .eq(com.hengshucredit.rule.model.entity.RuleModel::getId, resource.getResourceId()));
            if (model == null || !Integer.valueOf(1).equals(model.getStatus())
                    || model.getPublishedVersion() == null || model.getPublishedVersion() <= 0) return false;
        }
        return resource.getEffectiveVersionId() != null
                && resource.getEffectiveStatus() != null
                && EFFECTIVE_STATUSES.contains(
                resource.getEffectiveStatus().toUpperCase(Locale.ROOT));
    }

    /**
     * 判断项目依赖是否只能读取有限的引用元数据。
     *
     * @param type 治理资源类型
     * @param id 业务资源主键
     * @return 当前项目缺少查看权限且目标是项目时为 true
     */
    private boolean projectReferenceOnly(String type, Long id) {
        var scope = consoleProjects == null ? null : consoleProjects.current();
        return "PROJECT".equals(normalizeType(type)) && scope != null && !scope.can("project:view", id);
    }

    /**
     * 按明确版本选择解析规则绑定或资源快照，核实所属资源，并将凭据摘要纳入内容证据。
     *
     * @param dependency 待判断的资源引用
     * @param errors 阻止审批的错误列表
     * @return 包含解析状态、目标版本和诊断的依赖记录
     */
    private GovernancePreflightReport.ResolvedDependency resolveFixed(ResourceDependencyRef dependency, List<GovernanceIssue> errors) {
        DependencyVersionSelection selection = dependency.versionSelection();
        try {
            String type;
            Long ownerId, versionId;
            Integer number;
            String digest;
            if ("RULE_BINDING".equals(selection.versionSource())) {
                if (!"RULE".equals(selection.refType())) throw new IllegalArgumentException("规则版本引用类型不匹配");
                var version = ruleVersions.resolveSnapshot(selection.refId(), selection.versionId());
                if (version.getArtifactId() == null || version.getArtifactDigest() == null)
                    throw new IllegalArgumentException("指定规则版本缺少可验证制品");
                type = "RULE"; ownerId = selection.refId(); versionId = version.getId();
                number = com.hengshucredit.rule.server.service.RuleVersionBindingService.businessVersion(version);
                digest = version.getArtifactDigest();
            } else if (SourceVersions.supports(selection.refType()) && "BUSINESS_VERSION".equals(selection.versionSource())) {
                type = selection.refType();
                ownerId = selection.refId();
                var selected = resourceVersions.configurationVersion(type, ownerId, selection.versionId());
                versionId = selected.getId();
                number = selected.getDisplayVersion();
                digest = Sha256Digests.text(selected.getSnapshotDigest() + ":" + java.util.Objects.toString(selected.getSecretDigest(), ""));
            } else {
                var stored = resourceVersions.snapshot(new com.hengshucredit.rule.core.engine.ResourceVersionCall(selection.refType(),
                        selection.refId(), selection.versionId(), "", List.of(), null, null,
                        "SNAPSHOT".equals(selection.versionSource()) ? null : selection.versionSource()), null);
                type = switch (selection.refType()) { case "CONSTANT" -> "VARIABLE"; case "MODEL_OUTPUT" -> "MODEL"; case "DATA_OBJECT_ROOT" -> GovernanceResourceTypes.DATA_OBJECT; default -> selection.refType(); };
                ownerId = stored.getLong("ownerId");
                versionId = stored.getLong("resolvedVersionId") == null ? selection.versionId() : stored.getLong("resolvedVersionId");
                number = stored.getInteger("displayVersion");
                digest = stored.getString("digest");
                if (digest == null) digest = Sha256Digests.text(com.hengshucredit.rule.server.artifact.CanonicalJson.write(stored.get("payload")));
                if (stored.getString("secretDigest") != null) digest = Sha256Digests.text(digest + ":" + stored.getString("secretDigest"));
            }
            GovernedResource owner = findTarget(type, ownerId);
            if (owner == null || "DELETED".equals(owner.getEffectiveStatus()) || "RULE".equals(type) && !isEffective(owner))
                throw new IllegalArgumentException("指定版本所属资源不存在或不可用");
            return new GovernancePreflightReport.ResolvedDependency(type, ownerId, versionId, number,
                    dependency.referencePath(), dependency.relationType(), dependency.required(), "RESOLVED", digest, null, null, selection);
        } catch (IllegalArgumentException | IllegalStateException unavailable) {
            var issue = GovernanceIssue.error("DEPENDENCY_VERSION_UNAVAILABLE", unavailable.getMessage(),
                    dependency.targetResourceType(), dependency.targetResourceId(), dependency.referencePath());
            errors.add(issue);
            return unresolved(dependency, "VERSION_UNAVAILABLE", issue);
        }
    }

    /**
     * 为已选择的版本追加冲突诊断，保留原版本身份及摘要。
     *
     * @param dependency 待判断的资源引用
     * @param status 依赖解析状态
     * @param code 问题编码
     * @param message 问题说明
     * @return 包含解析状态、目标版本和诊断的依赖记录
     */
    private GovernancePreflightReport.ResolvedDependency selectedIssue(GovernancePreflightReport.ResolvedDependency dependency,
                                                                       String status, String code, String message) {
        return new GovernancePreflightReport.ResolvedDependency(dependency.targetResourceType(), dependency.targetResourceId(),
                dependency.targetVersionId(), dependency.targetVersionNo(), dependency.referencePath(), dependency.relationType(),
                dependency.required(), status, dependency.targetDigest(), code, message, dependency.versionSelection());
    }

    /**
     * 将依赖目标、版本、摘要、版本选择和引用位置合并为审批校验摘要。
     *
     * @param errors 阻止审批的错误列表
     * @param warnings 供审核参考的警告列表
     * @param resolved 按稳定顺序排列的已解析依赖
     * @return 含校验问题、依赖清单及摘要的预检报告
     */
    private GovernancePreflightReport report(
            List<GovernanceIssue> errors,
            List<GovernanceIssue> warnings,
            List<GovernancePreflightReport.ResolvedDependency> resolved) {
        StringBuilder digestInput = new StringBuilder();
        for (GovernancePreflightReport.ResolvedDependency dependency
                : resolved) {
            digestInput.append(dependency.targetResourceType()).append(':')
                    .append(dependency.targetResourceId()).append(':')
                    .append(dependency.targetVersionId()).append(':')
                    .append(dependency.targetDigest()).append(':')
                    .append(dependency.versionSelection() == null ? "" : com.hengshucredit.rule.server.artifact.CanonicalJson.write(dependency.versionSelection()) + ':')
                    .append(dependency.referencePath()).append('|');
        }
        return new GovernancePreflightReport(errors.isEmpty(),
                errors, warnings, resolved,
                Sha256Digests.text(digestInput.toString()));
    }

    /**
     * 将未解析依赖与问题位置关联，版本与摘要留空。
     *
     * @param dependency 待判断的资源引用
     * @param status 依赖解析状态
     * @param issue 当前依赖的诊断
     * @return 包含解析状态、目标版本和诊断的依赖记录
     */
    private GovernancePreflightReport.ResolvedDependency unresolved(
            ResourceDependencyRef dependency,
            String status,
            GovernanceIssue issue) {
        return new GovernancePreflightReport.ResolvedDependency(
                normalizeType(dependency.targetResourceType()),
                dependency.targetResourceId(), null, null,
                dependency.referencePath(), dependency.relationType(),
                dependency.required(), status, null,
                issue.code(), issue.message(), dependency.versionSelection());
    }

    /**
     * 从首次解析到的目标资源中提取生效指针和摘要。
     *
     * @param dependency 待判断的资源引用
     * @param target 依赖目标资源
     * @param status 依赖解析状态
     * @param version 待检查的版本记录
     * @param issueCode 依赖问题编码
     * @param issueMessage 依赖问题详情
     * @return 包含解析状态、目标版本和诊断的依赖记录
     */
    private GovernancePreflightReport.ResolvedDependency current(
            ResourceDependencyRef dependency,
            GovernedResource target,
            String status,
            GovernedResourceVersion version,
            String issueCode,
            String issueMessage) {
        return new GovernancePreflightReport.ResolvedDependency(
                normalizeType(dependency.targetResourceType()),
                dependency.targetResourceId(),
                target.getEffectiveVersionId(),
                target.getEffectiveVersionNo(),
                dependency.referencePath(), dependency.relationType(),
                dependency.required(), status,
                version == null ? null : version.getSnapshotDigest(),
                issueCode, issueMessage);
    }

    /**
     * 复核时保留原引用位置，并替换成当前上游的版本信息。
     *
     * @param previous 上次预检中冻结的依赖信息
     * @param target 依赖目标资源
     * @param status 依赖解析状态
     * @param version 待检查的版本记录
     * @param issueCode 依赖问题编码
     * @param issueMessage 依赖问题详情
     * @return 包含解析状态、目标版本和诊断的依赖记录
     */
    private GovernancePreflightReport.ResolvedDependency current(
            GovernancePreflightReport.ResolvedDependency previous,
            GovernedResource target,
            String status,
            GovernedResourceVersion version,
            String issueCode,
            String issueMessage) {
        return new GovernancePreflightReport.ResolvedDependency(
                previous.targetResourceType(),
                previous.targetResourceId(),
                target.getEffectiveVersionId(),
                target.getEffectiveVersionNo(),
                previous.referencePath(), previous.relationType(),
                previous.required(), status,
                version == null ? null : version.getSnapshotDigest(),
                issueCode, issueMessage);
    }

    /**
     * 为目标已失效的历史依赖记录诊断并清除无效版本信息。
     *
     * @param previous 上次预检中冻结的依赖信息
     * @param status 依赖解析状态
     * @param issueCode 依赖问题编码
     * @param issueMessage 依赖问题详情
     * @return 包含解析状态、目标版本和诊断的依赖记录
     */
    private GovernancePreflightReport.ResolvedDependency withIssue(
            GovernancePreflightReport.ResolvedDependency previous,
            String status,
            String issueCode,
            String issueMessage) {
        return new GovernancePreflightReport.ResolvedDependency(
                previous.targetResourceType(),
                previous.targetResourceId(), null, null,
                previous.referencePath(), previous.relationType(),
                previous.required(), status, null,
                issueCode, issueMessage);
    }

    /**
     * 把依赖错误定位到具体上游资源及配置中的引用位置。
     *
     * @param code 问题编码
     * @param message 问题说明
     * @param dependency 待判断的资源引用
     * @return 包含资源及字段位置的校验问题
     */
    private GovernanceIssue issue(
            String code,
            String message,
            GovernancePreflightReport.ResolvedDependency dependency) {
        return GovernanceIssue.error(code, message,
                dependency.targetResourceType(),
                dependency.targetResourceId(),
                dependency.referencePath());
    }

    /**
     * 根据严重程度把单个诊断追加到错误或警告列表。
     *
     * @param issue 当前依赖的诊断
     * @param errors 阻止审批的错误列表
     * @param warnings 供审核参考的警告列表
     */
    private void add(GovernanceIssue issue,
                     List<GovernanceIssue> errors,
                     List<GovernanceIssue> warnings) {
        (issue.isError() ? errors : warnings).add(issue);
    }

    /**
     * 分离资源自身的阻断错误与审核警告。
     *
     * @param issues 已有预检问题
     * @param errors 阻止审批的错误列表
     * @param warnings 供审核参考的警告列表
     */
    private void splitIssues(List<GovernanceIssue> issues,
                             List<GovernanceIssue> errors,
                             List<GovernanceIssue> warnings) {
        for (GovernanceIssue issue : safeIssues(issues)) {
            add(issue, errors, warnings);
        }
    }

    /**
     * 校验依赖类型非空，统一为治理登记使用的大写标识。
     *
     * @param resourceType 治理资源类型
     * @return 规范的资源类型码
     */
    private String normalizeType(String resourceType) {
        if (resourceType == null || resourceType.isBlank()) {
            throw new IllegalArgumentException("资源类型不能为空");
        }
        return resourceType.trim().toUpperCase(Locale.ROOT);
    }

    /**
     * 比较可空的依赖身份或摘要。
     *
     * @param left 提交时的值
     * @param right 重新读取的值
     * @return 值相同或均为空时为 true
     */
    private boolean safeEquals(Object left, Object right) {
        return left == null ? right == null : left.equals(right);
    }

    /**
     * 为依赖遍历补齐缺省集合。
     *
     * @param dependencies 上游依赖集合
     * @return 原依赖列表，null 时为空列表
     */
    private List<ResourceDependencyRef> safe(
            List<ResourceDependencyRef> dependencies) {
        return dependencies == null ? List.of() : dependencies;
    }

    /**
     * 为诊断分类提供可直接遍历的列表。
     *
     * @param issues 可为空的校验问题列表
     * @return 原问题列表，null 时为空列表
     */
    private List<GovernanceIssue> safeIssues(
            List<GovernanceIssue> issues) {
        return issues == null ? List.of() : issues;
    }

    /**
     * 为审批复核补齐缺失的历史依赖集合。
     *
     * @param dependencies 上游依赖集合
     * @return 原解析列表，null 时为空列表
     */
    private List<GovernancePreflightReport.ResolvedDependency> safeResolved(
            List<GovernancePreflightReport.ResolvedDependency> dependencies) {
        return dependencies == null ? List.of() : dependencies;
    }
}
