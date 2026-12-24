package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.server.service.BuiltinFunctionCatalog;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hengshucredit.rule.model.dto.GovernanceApprovalQuery;
import com.hengshucredit.rule.model.dto.GovernanceDraftRequest;
import com.hengshucredit.rule.model.dto.GovernanceReviewRequest;
import com.hengshucredit.rule.model.dto.GovernanceSubmitRequest;
import com.hengshucredit.rule.model.entity.GovernanceApprovalEvent;
import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;
import com.hengshucredit.rule.model.entity.GovernedResource;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import com.hengshucredit.rule.model.enums.GovernanceAction;
import com.hengshucredit.rule.model.enums.GovernanceRequestStatus;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.mapper.GovernanceApprovalEventMapper;
import com.hengshucredit.rule.server.mapper.GovernanceApprovalRequestMapper;
import com.hengshucredit.rule.server.mapper.GovernedResourceMapper;
import com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 统一审批流程入口，管理草稿归属、提交快照和预检依赖。审批时重新核对版本与授权，再委托具体资源适配器生效。
 */
@Service
public class GovernanceApprovalService {
    @jakarta.annotation.Resource @org.springframework.context.annotation.Lazy private PythonModelRollouts pythonRollouts;
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.service.ConsoleOperatorResolver operatorResolver;
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.security.ConsoleResourceAccess consoleResources;
    @Autowired(required = false)
    private GovernanceDependencyDisplayService dependencyDisplay;

    @Autowired
    private com.hengshucredit.rule.server.security.ConsoleAccessGuard accessGuard;

    @Autowired(required = false)
    private GovernanceApprovalRequestMapper requestMapper;
    @Autowired(required = false)
    private GovernanceApprovalEventMapper eventMapper;
    @Autowired(required = false)
    private GovernedResourceMapper resourceMapper;
    @Autowired(required = false)
    private GovernedResourceVersionMapper versionMapper;
    @Autowired(required = false)
    private GovernedResourceAdapterRegistry adapterRegistry;
    @Autowired(required = false)
    private GovernanceDependencyService dependencyService;
    @Autowired(required = false)
    private GovernanceResourceBootstrapService bootstrapService;
    @Autowired(required = false)
    private GovernanceImpactService impactService;
    @jakarta.annotation.Resource private LatestDependencyService latestDependencies;
    @Autowired(required = false)
    private RuleDraftDeletionService ruleDraftDeletionService;
    @Autowired(required = false)
    private com.hengshucredit.rule.server.mapper.RuleRevisionMapper ruleRevisionMapper;

    /**
     * 查询操作人可用于识别历史申请归属的名称。
     *
     * @param actor 当前操作人标识
     * @return 当前及可识别的历史名称，空身份返回空集合
     */
    public Set<String> actorNames(String actor) {
        if (actor == null || actor.isBlank()) return Set.of();
        return operatorResolver == null ? Set.of(actor) : operatorResolver.namesFor(actor);
    }

    /**
     * 核对申请人是否属于当前操作人。
     *
     * @param actor 当前操作人标识
     * @param applicant 申请人的身份标识
     * @return 申请人匹配操作人身份时为 true
     */
    public boolean ownsRequest(String actor, String applicant) {
        return applicant != null && actorNames(actor).contains(applicant);
    }

    /**
     * 按权限批量汇总生效版本、活动申请和规则草稿，区分待发布修订与当前生产版本。
     *
     * @param type 治理资源类型
     * @param ids 不超过一百个正数资源 ID
     * @param actor 当前操作人标识
     * @return 按首次请求顺序去重的状态列表
     */
    public List<GovernanceResourceState> resourceStates(String type, List<Long> ids, String actor) {
        String resourceType = normalizeType(type);
        requireResourcePermission(resourceType, "view");
        if (ids == null || ids.isEmpty()) return List.of();
        if (ids.size() > 100 || ids.stream().anyMatch(id -> id == null || id <= 0)) {
            throw new IllegalArgumentException("单次最多查询100个有效资源ID");
        }
        List<Long> uniqueIds = ids.stream().distinct().toList();
        Map<Long, GovernedResource> resources = new LinkedHashMap<>();
        resourceMapper.selectList(new LambdaQueryWrapper<GovernedResource>()
                .eq(GovernedResource::getResourceType, resourceType).in(GovernedResource::getResourceId, uniqueIds))
                .forEach(resource -> resources.put(resource.getResourceId(), resource));
        Map<Long, GovernanceApprovalRequest> requests = new LinkedHashMap<>();
        requestMapper.selectLatestResourceRequests(resourceType, uniqueIds)
                .forEach(request -> requests.put(request.getResourceId(), request));
        Set<Long> ruleDrafts = new java.util.HashSet<>();
        Set<Long> approvedRules = new java.util.HashSet<>();
        if ("RULE".equals(resourceType)) {
            ruleRevisionMapper.selectList(new LambdaQueryWrapper<com.hengshucredit.rule.model.entity.RuleRevision>()
                    .select(com.hengshucredit.rule.model.entity.RuleRevision::getDefinitionId,
                            com.hengshucredit.rule.model.entity.RuleRevision::getState)
                    .in(com.hengshucredit.rule.model.entity.RuleRevision::getDefinitionId, uniqueIds)
                    .in(com.hengshucredit.rule.model.entity.RuleRevision::getState, "DRAFT", "APPROVED")
                    .groupBy(com.hengshucredit.rule.model.entity.RuleRevision::getDefinitionId,
                            com.hengshucredit.rule.model.entity.RuleRevision::getState))
                    .forEach(revision -> {
                        if ("DRAFT".equals(revision.getState())) ruleDrafts.add(revision.getDefinitionId());
                        if ("APPROVED".equals(revision.getState())) approvedRules.add(revision.getDefinitionId());
                    });
        }
        Set<String> actors = actorNames(actor);
        return uniqueIds.stream().map(id -> {
            GovernedResource resource = resources.get(id);
            GovernanceApprovalRequest request = requests.get(id);
            return new GovernanceResourceState(id, resource == null ? null : resource.getEffectiveStatus(),
                    resource != null && resource.getEffectiveVersionId() != null,
                    request == null ? null : request.getId(), request == null ? null : request.getStatus(),
                    request == null ? null : request.getAction(), request == null ? null : request.getApplicant(),
                    request != null && request.getApplicant() != null && actors.contains(request.getApplicant()), ruleDrafts.contains(id), approvedRules.contains(id),
                    resource != null ? resource.getProjectId() : request == null ? null : request.getProjectId());
        }).toList();
    }

    /**
     * 筛选已预留业务主键但从未生效的资源。
     *
     * @param type 治理资源类型
     * @param ids 待查询的资源主键集合
     * @return 处于 DRAFT 且无生效版本的资源 ID
     */
    public List<Long> draftResourceIds(String type, List<Long> ids) {
        String resourceType = normalizeType(type);
        requireResourcePermission(resourceType, "view");
        if (ids == null || ids.isEmpty()) return List.of();
        if (ids.size() > 100) throw new IllegalArgumentException("单次最多查询 100 个资源状态");
        return resourceMapper.selectList(new LambdaQueryWrapper<GovernedResource>()
                .eq(GovernedResource::getResourceType, resourceType)
                .eq(GovernedResource::getEffectiveStatus, "DRAFT")
                .isNull(GovernedResource::getEffectiveVersionId)
                .in(GovernedResource::getResourceId, ids)).stream().map(GovernedResource::getResourceId).toList();
    }

    /**
     * 按资源查找本人仍有权继续编辑的工作区。
     *
     * @param type 治理资源类型
     * @param id 业务资源主键
     * @param actor 当前操作人标识
     * @return 可编辑申请的公开视图，无匹配时为 null
     */
    public GovernanceRequestView editableWorkspace(String type, Long id, String actor) {
        String resourceType = normalizeType(type);
        requireResourcePermission(resourceType, "view");
        GovernanceApprovalRequest request = findActiveRequest(resourceType + ":" + id);
        if (request == null || isTerminalRequest(request)) return null;
        if (!ownsRequest(actor, request.getApplicant()) || !GovernanceRequestStatus.EDITING.name().equals(request.getStatus())) return null;
        requireRequestAction(request, draftPermission(request.getAction()));
        return GovernanceRequestView.from(request);
    }

    /**
     * 为模型试用读取已校验的本人草稿。
     *
     * @param modelId 模型主键
     * @param requestId 审批申请主键
     * @param actor 当前操作人标识
     * @return 不含受保护模型文件的申请视图
     */
    public GovernanceRequestView editableModelDraft(Long modelId, Long requestId, String actor) {
        return GovernanceRequestView.from(requireModelTrialDraft(modelId, requestId, actor));
    }

    /**
     * 单次读取同一申请的公开配置及受保护文件；调用者不得将申请实体返回给控制台。
     *
     * @param modelId 模型主键
     * @param requestId 审批申请主键
     * @param actor 当前操作人标识
     * @return 仅供服务内部试用的模型申请实体
     */
    public GovernanceApprovalRequest requireModelTrialDraft(Long modelId, Long requestId, String actor) {
        GovernanceApprovalRequest request = requireRequest(requestId);
        if (!"MODEL".equals(request.getResourceType()) || modelId == null || modelId <= 0
                || !modelId.equals(request.getResourceId()) || !"EDITING".equals(request.getStatus())
                || !ownsRequest(actor, request.getApplicant())
                || !Set.of("CREATE", "UPDATE", "RESTORE", "ENABLE").contains(request.getAction())) {
            throw new IllegalArgumentException("请选择当前账户可编辑的模型配置草稿");
        }
        requireRequestAction(request, draftPermission(request.getAction()));
        if ("CREATE".equals(request.getAction()) && !draftResourceIds("MODEL", List.of(modelId)).contains(modelId)) {
            throw new IllegalArgumentException("新增模型草稿已变化，请刷新后重新测试");
        }
        return request;
    }

    /**
     * 内部试用时再次核对申请、摘要、状态和归属，返回的受保护内容不得透传到控制器响应。
     *
     * @param type 治理资源类型
     * @param id 业务资源主键
     * @param actor 当前操作人标识
     * @return 含密文的草稿快照，无可编辑工作区时为 null
     */
    public ResourceSnapshot editableCredentialSnapshot(String type, Long id, String actor) {
        GovernanceRequestView view = editableWorkspace(type, id, actor);
        if (view == null) return null;
        GovernanceApprovalRequest request = findActiveRequest(normalizeType(type) + ":" + id);
        if (request == null || !Objects.equals(request.getId(), view.id())
                || !Objects.equals(request.getSnapshotDigest(), view.snapshotDigest())
                || !Objects.equals(request.getStatus(), view.status())
                || !ownsRequest(actor, request.getApplicant())) {
            throw new IllegalArgumentException("草稿已变化，请刷新后重新测试");
        }
        return new ResourceSnapshot(request.getDraftSnapshotJson(), null,
                request.getSecretPayloadCiphertext(), request.getSecretDigest());
    }

    /**
     * 删除前检查权限和下游引用，未生效工作区直接清理，已有生效版本的资源发起删除审批。
     *
     * @param type 治理资源类型
     * @param id 业务资源主键
     * @param actor 当前操作人标识
     * @return 是否已直接删除以及可能新建的申请主键
     */
    @Transactional
    public GovernanceDeletionResult deleteResource(String type, Long id, String actor) {
        String resourceType = normalizeType(type);
        if (GovernanceResourceTypes.RULE.equals(resourceType)) return deleteRule(id, actor);
        String operator = requireActor(actor);
        if (consoleResources != null) consoleResources.require(resourceType, id, "delete");
        else requireResourcePermission(resourceType, "delete");
        GovernedResource resource = findResource(resourceType, id);
        if (resource == null || "DELETED".equals(resource.getEffectiveStatus())) throw new IllegalArgumentException("资源不存在或已删除");
        var adapter = requireAdapter(resourceType);
        ResourceSnapshot snapshot = adapter.loadEffective(id);
        var issues = impactService.analyze(resourceType, id, "DELETE", snapshot);
        if (!issues.isEmpty()) throw new GovernanceStateException("GOVERNANCE_PREFLIGHT_FAILED", issues.get(0).message());
        if (isWorkspace(resource)) {
            if (requestMapper!=null && requestMapper.selectCount(new LambdaQueryWrapper<GovernanceApprovalRequest>()
                    .eq(GovernanceApprovalRequest::getResourceType,resourceType)
                    .eq(GovernanceApprovalRequest::getResourceId,id)
                    .eq(GovernanceApprovalRequest::getPublishMode,"NEW_FIXED")
                    .in(GovernanceApprovalRequest::getStatus,"EDITING","PENDING"))>0)
                throw new IllegalArgumentException("还有其他独立草稿，请先处理后再删除未发布资源");
            GovernanceApprovalRequest active = findActiveRequest(resourceType + ":" + id);
            if (active != null && !isTerminalRequest(active)) cancelForDeletion(active, operator);
            adapter.apply(new ApprovalApplyContext(null, id, 0, "DRAFT_DELETE", snapshot, operator, null));
            resource.setEffectiveStatus("DELETED");
            persistResource(resource);
            return new GovernanceDeletionResult(true, null);
        }
        if (accessGuard != null) accessGuard.require("approval:submit");
        GovernanceDraftRequest draft = new GovernanceDraftRequest();
        draft.setResourceType(resourceType); draft.setResourceId(id); draft.setProjectId(resource.getProjectId());
        draft.setAction("DELETE"); draft.setChangeSummary("删除资源");
        return new GovernanceDeletionResult(false, createDraft(draft, operator).getId());
    }

    /**
     * 删除本人未发布工作区时撤销可取消的关联申请，释放活动键并记审计事件。
     *
     * @param active 拟撤销的活动申请
     * @param actor 当前操作人标识
     */
    private void cancelForDeletion(GovernanceApprovalRequest active, String actor) {
        requireApplicant(active, actor);
        requireNotPendingNewContent(active);
        requireTransition(active, GovernanceRequestStatus.CANCELLED);
        String from = active.getStatus();
        active.setStatus(GovernanceRequestStatus.CANCELLED.name());
        active.setActiveResourceKey(null);
        active.setReviewComment("删除未发布草稿，撤回关联申请");
        active.setReviewTime(LocalDateTime.now());
        persistRequest(active);
        appendEvent(active, "CANCEL", from, actor, active.getReviewComment(), null);
    }

    /**
     * 锁定规则后区分未审批草稿与有历史发布记录的规则，前者检查下游后丢弃，后者走删除审批。
     *
     * @param definitionId 规则定义主键
     * @param actor 当前操作人标识
     * @return 直接删除结果或待处理申请标识
     */
    @Transactional
    public GovernanceDeletionResult deleteRule(Long definitionId, String actor) {
        if (consoleResources != null) consoleResources.require("RULE", definitionId, "delete");
        else requireResourcePermission("RULE", "delete");
        String operator = requireActor(actor);
        var definition = ruleDraftDeletionService.lock(definitionId);
        if (!ruleDraftDeletionService.isUnapproved(definition)) {
            if (accessGuard != null) accessGuard.require("approval:submit");
            GovernanceDraftRequest draft = new GovernanceDraftRequest();
            draft.setResourceType(GovernanceResourceTypes.RULE);
            draft.setResourceId(definitionId);
            draft.setProjectId(definition.getProjectId());
            draft.setAction("DELETE");
            draft.setChangeSummary("删除规则");
            return new GovernanceDeletionResult(false, createDraft(draft, operator).getId());
        }
        ResourceSnapshot snapshot = requireAdapter(GovernanceResourceTypes.RULE).loadEffective(definitionId);
        // Discarding unfinished content does not require it to compile or have valid outbound references.
        List<GovernanceIssue> issues = impactService.analyze("RULE", definitionId, "DELETE", snapshot);
        if (!issues.isEmpty()) throw new GovernanceStateException("GOVERNANCE_PREFLIGHT_FAILED", issues.get(0).message());
        GovernanceApprovalRequest active = findActiveRequest("RULE:" + definitionId);
        if (active != null && !isTerminalRequest(active)) {
            requireApplicant(active, operator);
            requireNotPendingNewContent(active);
            requireTransition(active, GovernanceRequestStatus.CANCELLED);
            String from = active.getStatus();
            active.setStatus(GovernanceRequestStatus.CANCELLED.name());
            active.setActiveResourceKey(null);
            active.setReviewComment("新增规则未生效，删除时撤回申请");
            active.setReviewTime(LocalDateTime.now());
            persistRequest(active);
            appendEvent(active, "CANCEL", from, operator, active.getReviewComment(), null);
        }
        ruleDraftDeletionService.discard(definition, operator);
        GovernedResource resource = resourceMapper.selectOne(new LambdaQueryWrapper<GovernedResource>()
                .eq(GovernedResource::getResourceType, "RULE").eq(GovernedResource::getResourceId, definitionId));
        if (resource != null) {
            resource.setEffectiveStatus("DELETED");
            persistResource(resource);
        }
        return new GovernanceDeletionResult(true, null);
    }

    /**
     * 为控制台操作创建审批草稿，或继续保存本人同动作的编辑中申请。
     *
     * @param draft 申请动作、资源身份与待保存配置
     * @param actor 当前操作人标识
     * @return 本次操作后的审批申请记录
     */
    @Transactional
    public GovernanceApprovalRequest createDraft(GovernanceDraftRequest draft,
                                                 String actor) {
        return createDraft(draft, actor, false);
    }

    /**
     * 批量导入中仅为发生变化的配置建草稿，允许其余条目继续处理。
     *
     * @param draft 申请动作、资源身份与待保存配置
     * @param actor 当前操作人标识
     * @return 新建的申请，与目标生产配置一致时为空
     */
    @Transactional
    public Optional<GovernanceApprovalRequest> createImportDraft(GovernanceDraftRequest draft, String actor) {
        return Optional.ofNullable(createDraft(draft, actor, true));
    }

    /**
     * 创建待发布实验工作区，允许同一迁移事务中新建的规则草稿作为暂未发布的上游。
     *
     * @param draft 申请动作、资源身份与待保存配置
     * @param actor 当前操作人标识
     * @param ruleDrafts 同一事务中可作为临时上游的规则草稿主键
     * @return 迁移产生的实验草稿申请，相同配置可返回 null
     */
    @Transactional
    public GovernanceApprovalRequest createImportedExperimentWorkspace(GovernanceDraftRequest draft, String actor, Set<Long> ruleDrafts) {
        if (!"EXPERIMENT".equals(draft.getResourceType()) || !(draft.getResourceId() == null ? "CREATE" : "UPDATE").equals(draft.getAction()))
            throw new IllegalArgumentException("实验迁移的草稿目标与操作不符");
        return createDraft(draft, actor, true, Set.copyOf(ruleDrafts));
    }

    /**
     * 选择交互或导入模式创建草稿，默认不接受未发布规则作为依赖。
     *
     * @param draft 申请动作、资源身份与待保存配置
     * @param actor 当前操作人标识
     * @param importing 是否由批量导入触发
     * @return 对应的草稿申请，导入无变化时为 null
     */
    private GovernanceApprovalRequest createDraft(GovernanceDraftRequest draft, String actor, boolean importing) {
        return createDraft(draft, actor, importing, Set.of());
    }

    /**
     * 使用给定的同批规则草稿集合校验依赖并创建普通编辑草稿。
     *
     * @param draft 申请动作、资源身份与待保存配置
     * @param actor 当前操作人标识
     * @param importing 是否由批量导入触发
     * @param ruleDrafts 同一事务中可作为临时上游的规则草稿主键
     * @return 对应的申请，导入无变化时为 null
     */
    private GovernanceApprovalRequest createDraft(GovernanceDraftRequest draft, String actor, boolean importing, Set<Long> ruleDrafts) {
        return createDraft(draft, actor, importing, ruleDrafts, false);
    }

    /**
     * 以服务端的生效快照打开文件编辑会话。提交和发布仍须存在实际变更。
     *
     * @param modelId 模型主键
     * @param actor 当前操作人标识
     * @return 当前账户的 Python 模型编辑申请视图
     */
    @Transactional
    public GovernanceRequestView openPythonFileWorkspace(Long modelId, String actor) {
        var existing = editableWorkspace("MODEL", modelId, actor);
        if (existing != null) return editableModelDraft(modelId, existing.id(), actor);
        ResourceSnapshot base = requireAdapter("MODEL").loadEffective(modelId);
        if (base == null || !"PYTHON_PACKAGE".equals(com.alibaba.fastjson.JSON.parseObject(base.snapshotJson()).getString("modelFormat")))
            throw new IllegalArgumentException("只有 Python 模型支持文件编辑");
        var request = new GovernanceDraftRequest();
        request.setResourceType("MODEL");
        request.setResourceId(modelId);
        request.setAction("UPDATE");
        request.setSnapshotJson(base.snapshotJson());
        request.setChangeSummary("编辑 Python 模型包");
        return GovernanceRequestView.from(createDraft(request, actor, false, Set.of(), true));
    }

    /** 编辑指定文件版本时从不可变快照建立独立草稿，不复用或覆盖当前工作区。 */
    @Transactional
    public GovernanceRequestView openPythonVersionWorkspace(Long modelId, Long sourceVersionId, String actor) {
        requireResourcePermission("MODEL", "edit");
        var source = requireRestoreVersion("MODEL", modelId, sourceVersionId);
        if (!"PYTHON_PACKAGE".equals(CanonicalJson.readMap(source.getSnapshotJson()).get("modelFormat")))
            throw new IllegalArgumentException("所选版本不是 Python 模型包");
        var request = new GovernanceDraftRequest();
        request.setResourceType("MODEL");
        request.setResourceId(modelId);
        request.setSourceVersionId(source.getId());
        request.setAction("RESTORE");
        request.setRestoreMode("NEW");
        request.setPublishMode("NEW");
        request.setSnapshotJson(source.getSnapshotJson());
        request.setSecretPayloadCiphertext(source.getSecretPayloadCiphertext());
        request.setSecretDigest(source.getSecretDigest());
        request.setChangeSummary("基于模型版本 v" + source.getDisplayVersion() + " 编辑 Python 模型包");
        // 只在实际编辑文件时允许初始草稿与生产相同，提交审批仍会核对配置差异。
        return GovernanceRequestView.from(createDraft(request, actor, false, Set.of(), true));
    }

    /**
     * 核对权限、资源归属和目标版本，合并保留凭据并按活动键锁定草稿。支持工作区的新增资源先预留实际 ID。
     *
     * @param draft 申请动作、资源身份与待保存配置
     * @param actor 当前操作人标识
     * @param importing 是否由批量导入触发
     * @param ruleDrafts 同一事务中可作为临时上游的规则草稿主键
     * @param allowSameContent 为文件编辑、草稿复制或生产指针切换保留相同内容，发布时仍需复核
     * @return 编辑中的申请，导入内容无变化时返回 null
     */
    private GovernanceApprovalRequest createDraft(GovernanceDraftRequest draft, String actor, boolean importing,
                                                   Set<Long> ruleDrafts, boolean allowSameContent) {
        if (draft == null) {
            throw new IllegalArgumentException("审批草稿不能为空");
        }
        String applicant = requireActor(actor);
        String resourceType = normalizeType(draft.getResourceType());
        GovernanceAction action = normalizeAction(draft.getAction());
        requireResourcePermission(resourceType, "view");
        if (action == GovernanceAction.CREATE || action == GovernanceAction.DELETE) {
            requireResourcePermission(resourceType, draftPermission(action.name()));
        }
        lockRule(resourceType, draft.getResourceId());
        String restoreMode = normalizeRestoreMode(draft.getRestoreMode());
        if ("REUSE".equals(restoreMode) && action != GovernanceAction.RESTORE) {
            throw new IllegalArgumentException("复用历史版本仅适用于恢复操作");
        }
        if ("REUSE".equals(restoreMode)) {
            GovernedResourceVersion source = requireRestoreVersion(resourceType, draft.getResourceId(), draft.getSourceVersionId());
            // 来源必须由服务端读取，不能接受调用者篡改的历史内容。
            draft.setSnapshotJson(source.getSnapshotJson());
            draft.setSecretPayloadCiphertext(source.getSecretPayloadCiphertext());
            draft.setSecretDigest(source.getSecretDigest());
            draft.setEffectiveStatus(source.getEffectiveStatus());
        }
        GovernedResourceAdapter adapter = requireAdapter(resourceType);
        GovernedResource resource = draft.getResourceId() == null
                ? null : findResource(resourceType, draft.getResourceId());
        // 同码未首发的资源可持有多份独立申请。附加草稿不能写回首份草稿的业务表投影。
        boolean parallelDraft = importing && isWorkspace(resource) && action==GovernanceAction.UPDATE
                && "NEW_FIXED".equals(draft.getPublishMode()) && ResourceVersionLines.canPublishIndependent(resourceType);
        if (!parallelDraft && isWorkspace(resource) && (action == GovernanceAction.UPDATE || action == GovernanceAction.ENABLE)) {
            action = GovernanceAction.CREATE;
        }
        if (!parallelDraft) validateDraftTarget(action, draft.getResourceId(), resource);
        String publishMode = draft.getPublishMode();
        if (publishMode != null && !Set.of("NEW", "OVERWRITE", "NEW_FIXED").contains(publishMode))
            throw new IllegalArgumentException("发布方式无效");
        if (!parallelDraft && publishMode != null && (resource == null || resource.getEffectiveVersionId() == null))
            throw new IllegalArgumentException("请先完成资源首次发布，再创建并行版本草稿");
        if (publishMode != null && !Set.of(GovernanceAction.UPDATE, GovernanceAction.RESTORE).contains(action))
            throw new IllegalArgumentException("并行版本草稿只支持配置编辑");
        if ("NEW_FIXED".equals(publishMode) && !importing) {
            requireExistingLatest(resource);
            if (draft.getTargetVersionId() != null || draft.getExpectedTargetSnapshotId() != null || "REUSE".equals(restoreMode))
                throw new IllegalArgumentException("新增独立版本不能指定覆盖目标");
        }
        if ("OVERWRITE".equals(publishMode)) {
            GovernedResourceVersion target = versionHead(resourceType, draft.getResourceId(), draft.getTargetVersionId());
            if (!ResourceVersionLines.published(target)) throw new IllegalArgumentException("只能覆盖已发布的业务版本");
            if (!Objects.equals(target.getId(), draft.getExpectedTargetSnapshotId()))
                throw new GovernanceStateException("VERSION_TARGET_CHANGED", "覆盖目标已变化，请刷新后重试");
        }

        String activeResourceKey = resource == null
                ? null : resourceType + ":" + resource.getResourceId();
        if (publishMode != null) activeResourceKey += ":VERSION:" + UUID.randomUUID();
        GovernanceApprovalRequest active = activeResourceKey == null
                ? null : findActiveRequest(activeResourceKey);
        ResourceSnapshot effective = resource == null
                ? null : adapter.loadEffective(draft.getResourceId());
        String snapshotJson = draft.getSnapshotJson();
        if ((snapshotJson == null || snapshotJson.isBlank())
                && effective != null) {
            snapshotJson = effective.snapshotJson();
        }
        ResourceSnapshot normalized = adapter.normalizeDraft(
                new ResourceSnapshot(snapshotJson,
                        draft.getEffectiveStatus(),
                        firstNotBlank(
                                draft.getSecretPayloadCiphertext(),
                                firstNotBlank(active == null ? null
                                                : active
                                                .getSecretPayloadCiphertext(),
                                        effective == null ? null
                                                : effective
                                                .secretPayloadCiphertext())),
                        firstNotBlank(draft.getSecretDigest(),
                                firstNotBlank(active == null ? null
                                                : active.getSecretDigest(),
                                        effective == null ? null
                                                : effective
                                                .secretDigest()))));
        if (consoleResources != null) {
            draft.setProjectId(consoleResources.draftProject(resourceType, draft.getResourceId(), normalized.snapshotJson(), draftPermission(action.name())));
            if ("MODEL".equals(resourceType) && action == GovernanceAction.CREATE) {
                consoleResources.checkModules(resourceType, draft.getResourceId(), null, "upload", draft.getProjectId());
            }
        } else {
            requireResourcePermission(resourceType, draftPermission(action.name()));
        }
        if (resource == null) {
            activeResourceKey = createActiveResourceKey(
                    resourceType, draft.getProjectId(), normalized);
            active = findActiveRequest(activeResourceKey);
            if (active != null) {
                normalized = new ResourceSnapshot(
                        normalized.snapshotJson(),
                        normalized.effectiveStatus(),
                        firstNotBlank(
                                normalized.secretPayloadCiphertext(),
                                active.getSecretPayloadCiphertext()),
                        firstNotBlank(normalized.secretDigest(),
                                active.getSecretDigest()));
            }
        }
        if (active!=null) normalized = ConnectionRequirements.inherit(resourceType,active.getDraftSnapshotJson(),normalized);
        if (active != null && importing && !isTerminalRequest(active))
            throw new GovernanceStateException("IMPORT_DRAFT_EXISTS", "目标配置已有编辑或审批中的草稿，请先处理现有草稿");
        if (active != null && isTerminalRequest(active)) {
            active.setActiveResourceKey(null);
            persistRequest(active);
            active = null;
        }
        if (active != null
                && !GovernanceRequestStatus.EDITING.name()
                .equals(active.getStatus())) {
            throw new GovernanceStateException(
                    "GOVERNANCE_REQUEST_ALREADY_PENDING",
                    "当前资源已有待审批申请，请先完成现有审批");
        }
        if (active != null) {
            requireApplicant(active, applicant);
            // 模块编辑页继续保存历史恢复草稿，保留其来源和发布方式。
            if (action == GovernanceAction.UPDATE && "RESTORE".equals(active.getAction())) action = GovernanceAction.RESTORE;
            if (draft.getRestoreMode() != null && ("RESTORE".equals(active.getAction()) || action == GovernanceAction.RESTORE)) {
                throw new GovernanceStateException("RESTORE_DRAFT_EXISTS", "当前资源已有草稿，请继续编辑，或取消后重新恢复历史版本");
            }
        }
        if (active != null
                && !action.name().equals(active.getAction())) {
            throw new GovernanceStateException(
                    "GOVERNANCE_ACTION_CONFLICT",
                    "当前资源已有其他生命周期动作的编辑中申请，请先取消该申请");
        }
        if (active != null) {
            if (importing && matchesProduction(active, normalized, resource)) return null;
            if (unchangedDraft(active, normalized, draft.getChangeSummary())) return active;
            normalized = saveWorkspace(active, normalized, applicant, ruleDrafts);
            active.setDraftSnapshotJson(normalized.snapshotJson());
            active.setSnapshotDigest(
                    Sha256Digests.text(normalized.snapshotJson()));
            active.setSecretPayloadCiphertext(
                    normalized.secretPayloadCiphertext());
            active.setSecretDigest(normalized.secretDigest());
            active.setChangeSummary(draft.getChangeSummary());
            invalidateDraftPreflight(active);
            persistRequest(active);
            saveDraftDependencies(active, normalized, ruleDrafts);
            appendEvent(active, "SAVE_DRAFT", active.getStatus(),
                    actor, draft.getChangeSummary(), null);
            return active;
        }
        GovernanceApprovalRequest request = new GovernanceApprovalRequest();
        request.setRequestNo(newRequestNo());
        request.setResourceType(resourceType);
        request.setResourceId(draft.getResourceId() == null
                ? 0L : draft.getResourceId());
        request.setProjectId(draft.getProjectId());
        request.setAction(action.name());
        request.setStatus(GovernanceRequestStatus.EDITING.name());
        request.setActiveResourceKey(activeResourceKey);
        request.setBaseVersionId(resource == null
                ? null : resource.getEffectiveVersionId());
        request.setBaseVersionNo(resource == null
                ? null : resource.getEffectiveVersionNo());
        request.setSourceVersionId(draft.getSourceVersionId());
        request.setPublishMode(publishMode);
        request.setTargetVersionId(draft.getTargetVersionId());
        request.setExpectedTargetSnapshotId(draft.getExpectedTargetSnapshotId());
        if ("OVERWRITE".equals(publishMode)) {
            var target = versionHead(resourceType, draft.getResourceId(), draft.getTargetVersionId());
            request.setBaseVersionId(target.getId()); request.setBaseVersionNo(target.getDisplayVersion());
        }
        if ("REUSE".equals(restoreMode)) {
            var head = versionHead(resourceType, draft.getResourceId(), draft.getSourceVersionId());
            request.setExpectedTargetSnapshotId(head.getId());
        }
        request.setRestoreMode(action == GovernanceAction.RESTORE ? restoreMode : null);
        request.setDraftSnapshotJson(normalized.snapshotJson());
        request.setSnapshotDigest(
                Sha256Digests.text(normalized.snapshotJson()));
        request.setSecretPayloadCiphertext(
                normalized.secretPayloadCiphertext());
        request.setSecretDigest(normalized.secretDigest());
        request.setChangeSummary(draft.getChangeSummary());
        request.setApplicant(applicant);
        // Explicit historical reuse opens an editable workspace for the selected business line.
        if (!"REUSE".equals(request.getRestoreMode()) || Objects.equals(request.getSourceVersionId(), resource.getEffectiveVersionId())) {
            if (!allowSameContent && matchesProduction(request, normalized, resource)) {
                if (importing) return null;
                throw noProductionChange();
            }
        }
        normalized = saveWorkspace(request, normalized, applicant, ruleDrafts);
        request.setDraftSnapshotJson(normalized.snapshotJson());
        request.setSnapshotDigest(Sha256Digests.text(normalized.snapshotJson()));
        request.setSecretPayloadCiphertext(normalized.secretPayloadCiphertext());
        request.setSecretDigest(normalized.secretDigest());
        insertRequest(request);
        saveDraftDependencies(request, normalized, ruleDrafts);
        appendEvent(request, "CREATE_DRAFT", null, actor,
                draft.getChangeSummary(), null);
        return request;
    }

    /** 申请只移动生产指向。复用送审和审批复核，既不改写旧修订，也不分配新版本号。 */
    @Transactional
    public GovernanceApprovalRequest submitLatest(String resourceType, Long id, Long versionId, Long expectedLatestId, String actor) {
        String type = normalizeType(resourceType);
        if (!ResourceVersionLines.canSelectLatest(type)) throw new IllegalArgumentException("该资源不支持切换生产版本");
        requireResourcePermission(type, "edit");
        lockRule(type, id);
        var resource = findResource(type, id);
        if (resource == null || expectedLatestId == null || !expectedLatestId.equals(resource.getEffectiveVersionId())
                || !ResourceVersionLines.published(findVersion(expectedLatestId)))
            throw new GovernanceStateException("VERSION_TARGET_CHANGED", "当前生产版本已变化，请刷新后重试");
        var source = requireRestoreVersion(type, id, versionId);
        if (expectedLatestId.equals(versionId) || !versionId.equals(versionHead(type, id, versionId).getId()))
            throw new IllegalArgumentException("请选择其他已发布业务版本的当前修订");
        var draft = new GovernanceDraftRequest();
        draft.setResourceType(type);
        draft.setResourceId(id);
        draft.setProjectId(resource.getProjectId());
        draft.setAction("RESTORE");
        draft.setRestoreMode("NEW");
        draft.setPublishMode("NEW");
        draft.setSourceVersionId(versionId);
        draft.setEffectiveStatus(source.getEffectiveStatus());
        draft.setSnapshotJson(source.getSnapshotJson());
        draft.setSecretPayloadCiphertext(source.getSecretPayloadCiphertext());
        draft.setSecretDigest(source.getSecretDigest());
        draft.setChangeSummary("切换最新版 v" + resource.getEffectiveVersionNo() + " → v" + source.getDisplayVersion());
        var request = requireMutableRequest(createDraft(draft, actor, false, Set.of(), true).getId());
        request.setPublishMode("SET_LATEST");
        persistRequest(request);
        var submit = new GovernanceSubmitRequest();
        submit.setComment(draft.getChangeSummary());
        submit.setExpectedSnapshotDigest(request.getSnapshotDigest());
        return submit(request.getId(), submit, actor);
    }

    /** 在同一资源锁内复制所选版本或本人草稿，目标由申请 ID 和摘要共同限定。 */
    @Transactional
    public GovernanceApprovalRequest copyDetailDraft(GovernedResource resource, GovernanceDraftRequest draft, String actor) {
        String type = resource.getResourceType();
        Long id = resource.getResourceId();
        if (!Set.of("MODEL", "EXPERIMENT").contains(type) || resource.getEffectiveVersionId() == null)
            throw new IllegalArgumentException("仅已发布的模型和分流实验支持复制版本草稿");
        requireResourcePermission(type, "edit");
        if (draft.getSourceDraftId() != null) {
            var source = editableDetailDraft(type, id, draft.getSourceDraftId(), draft.getSourceDraftDigest(), actor);
            draft.setSourceVersionId(source.getSourceVersionId() == null ? source.getBaseVersionId() : source.getSourceVersionId());
            draft.setSecretPayloadCiphertext(source.getSecretPayloadCiphertext());
            draft.setSecretDigest(source.getSecretDigest());
        } else {
            var source = requireRestoreVersion(type, id, draft.getSourceVersionId());
            draft.setSecretPayloadCiphertext(source.getSecretPayloadCiphertext());
            draft.setSecretDigest(source.getSecretDigest());
        }
        if (!hasText(draft.getSnapshotJson())) throw new IllegalArgumentException("待保存内容不能为空");
        if (draft.getTargetDraftId() != null) {
            var target = editableDetailDraft(type, id, draft.getTargetDraftId(), draft.getExpectedSnapshotDigest(), actor);
            return saveDraft(target.getId(), draft, actor, true);
        }
        draft.setResourceType(type);
        draft.setResourceId(id);
        draft.setProjectId(resource.getProjectId());
        draft.setAction("RESTORE");
        draft.setRestoreMode("NEW");
        draft.setPublishMode("NEW");
        draft.setTargetVersionId(null);
        draft.setExpectedTargetSnapshotId(null);
        return createDraft(draft, actor, false, Set.of(), true);
    }

    private GovernanceApprovalRequest editableDetailDraft(String type, Long id, Long draftId, String digest, String actor) {
        var request = requireMutableRequest(draftId);
        requireApplicant(request, actor);
        requireStatus(request, GovernanceRequestStatus.EDITING);
        if (!type.equals(request.getResourceType()) || !id.equals(request.getResourceId())
                || !Set.of("UPDATE", "RESTORE").contains(request.getAction()) || "REUSE".equals(request.getRestoreMode())
                || "NEW_FIXED".equals(request.getPublishMode()) && !"RESTORE".equals(request.getAction()))
            throw new IllegalArgumentException("请选择当前资源可编辑的配置草稿");
        if (!hasText(digest) || !digest.equals(request.getSnapshotDigest()))
            throw new GovernanceStateException("GOVERNANCE_DRAFT_CHANGED", "草稿已被修改，请刷新后重新保存");
        return request;
    }

    /** 按预期摘要保存本人草稿，变更后重新登记依赖。 */
    @Transactional
    public GovernanceApprovalRequest saveDraft(Long requestId,
                                               GovernanceDraftRequest draft,
                                               String actor) {
        return saveDraft(requestId, draft, actor, false);
    }

    private GovernanceApprovalRequest saveDraft(Long requestId, GovernanceDraftRequest draft, String actor, boolean copying) {
        GovernanceApprovalRequest request = requireMutableRequest(requestId);
        requireStatus(request, GovernanceRequestStatus.EDITING);
        requireApplicant(request, actor);
        requireRequestAction(request, draftPermission(request.getAction()));
        if (copying) {
            request.setSourceVersionId(draft.getSourceVersionId());
            request.setSecretPayloadCiphertext(draft.getSecretPayloadCiphertext());
            request.setSecretDigest(draft.getSecretDigest());
        }
        String snapshotJson = draft.getSnapshotJson();
        if (draft.getExpectedSnapshotDigest() != null && !Objects.equals(draft.getExpectedSnapshotDigest(), request.getSnapshotDigest()))
            throw new GovernanceStateException("GOVERNANCE_DRAFT_CHANGED", "草稿已被修改，请刷新后重新保存");
        if (snapshotJson == null || snapshotJson.isBlank()) {
            snapshotJson = request.getDraftSnapshotJson();
        }
        ResourceSnapshot normalized = requireAdapter(
                request.getResourceType()).normalizeDraft(
                new ResourceSnapshot(snapshotJson,
                        draft.getEffectiveStatus(),
                        firstNotBlank(
                                draft.getSecretPayloadCiphertext(),
                                request.getSecretPayloadCiphertext()),
                        firstNotBlank(draft.getSecretDigest(),
                                request.getSecretDigest())));
        if (consoleResources != null) request.setProjectId(consoleResources.draftProject(request.getResourceType(), request.getResourceId(), normalized.snapshotJson(), draftPermission(request.getAction())));
        normalized = ConnectionRequirements.inherit(request.getResourceType(),request.getDraftSnapshotJson(),normalized);
        if (!copying && unchangedDraft(request, normalized, draft.getChangeSummary())) return request;
        normalized = saveWorkspace(request, normalized, actor);
        request.setDraftSnapshotJson(normalized.snapshotJson());
        request.setSnapshotDigest(
                Sha256Digests.text(normalized.snapshotJson()));
        request.setSecretPayloadCiphertext(
                normalized.secretPayloadCiphertext());
        request.setSecretDigest(normalized.secretDigest());
        request.setChangeSummary(draft.getChangeSummary());
        invalidateDraftPreflight(request);
        persistRequest(request);
        saveDraftDependencies(request, normalized);
        appendEvent(request, "SAVE_DRAFT", request.getStatus(), actor,
                draft.getChangeSummary(), null);
        return request;
    }

    /**
     * 仅替换本人编辑中的快照并保留原变更说明，内容改变时更新摘要和依赖。
     *
     * @param requestId 审批申请主键
     * @param snapshotJson 资源配置的快照文本
     * @param actor 当前操作人标识
     * @return 本次操作后的审批申请记录
     */
    @Transactional
    public GovernanceApprovalRequest saveDraftSnapshot(Long requestId,
                                                       String snapshotJson,
                                                       String actor) {
        GovernanceApprovalRequest request = requireMutableRequest(requestId);
        requireStatus(request, GovernanceRequestStatus.EDITING);
        requireApplicant(request, actor);
        requireRequestAction(request, draftPermission(request.getAction()));
        ResourceSnapshot normalized = normalize(request, snapshotJson);
        if (consoleResources != null) request.setProjectId(consoleResources.draftProject(request.getResourceType(), request.getResourceId(), normalized.snapshotJson(), draftPermission(request.getAction())));
        if (unchangedDraft(request, normalized, request.getChangeSummary())) return request;
        normalized = saveWorkspace(request, normalized, actor);
        request.setDraftSnapshotJson(normalized.snapshotJson());
        request.setSecretPayloadCiphertext(
                normalized.secretPayloadCiphertext());
        request.setSecretDigest(normalized.secretDigest());
        request.setSnapshotDigest(
                Sha256Digests.text(normalized.snapshotJson()));
        invalidateDraftPreflight(request);
        persistRequest(request);
        saveDraftDependencies(request, normalized);
        appendEvent(request, "SAVE_DRAFT", request.getStatus(), actor,
                null, null);
        return request;
    }

    /**
     * 锁定本人编辑中的申请，保存本次预检报告、依赖清单及摘要。
     *
     * @param requestId 审批申请主键
     * @param actor 当前操作人标识
     * @return 含校验问题、依赖清单及摘要的预检报告
     */
    @Transactional
    public GovernancePreflightReport preflight(Long requestId,
                                               String actor) {
        GovernanceApprovalRequest request = requireMutableRequest(requestId);
        requireStatus(request, GovernanceRequestStatus.EDITING);
        requireApplicant(request, actor);
        requireRequestAction(request, draftPermission(request.getAction()));
        ResourceSnapshot snapshot = requestSnapshot(request);
        GovernancePreflightReport report = evaluate(request, snapshot);
        request.setValidationReportJson(reportJson(report));
        request.setDependencyDigest(report.dependencyDigest());
        persistRequest(request);
        persistDependencies(request, report, null);
        return report;
    }

    /**
     * 从编辑状态提交审批，按当前草稿重新执行预检。
     *
     * @param requestId 审批申请主键
     * @param submit 提交备注与预期快照摘要
     * @param actor 当前操作人标识
     * @return 本次操作后的审批申请记录
     */
    @Transactional
    public GovernanceApprovalRequest submit(Long requestId,
                                            GovernanceSubmitRequest submit,
                                            String actor) {
        return submit(requestId, submit, actor, null);
    }

    /**
     * 供规则原生提交流程在锁内预检后直接提交同一份修订。
     *
     * @param requestId 审批申请主键
     * @param submit 提交备注与预期快照摘要
     * @param actor 当前操作人标识
     * @param reviewed 已在锁内完成预检的规则修订
     * @return 本次操作后的审批申请记录
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public GovernanceApprovalRequest submitReviewedRule(Long requestId, GovernanceSubmitRequest submit, String actor,
                                                         RuleRevision reviewed) {
        return submit(requestId, submit, actor, java.util.Objects.requireNonNull(reviewed));
    }

    /**
     * 复核提交人、预期摘要和生产差异，预检通过后冻结提交内容、凭据及依赖证据并进入待审批状态。
     *
     * @param requestId 审批申请主键
     * @param submit 提交备注与预期快照摘要
     * @param actor 当前操作人标识
     * @param reviewed 规则入口已检查的修订，普通提交传 null
     * @return 本次操作后的审批申请记录
     */
    private GovernanceApprovalRequest submit(Long requestId, GovernanceSubmitRequest submit, String actor, RuleRevision reviewed) {
        GovernanceApprovalRequest request = requireMutableRequest(requestId);
        requireRequestAction(request, "submit");
        requireStatus(request, GovernanceRequestStatus.EDITING);
        requireApplicant(request, actor);
        requireRequestAction(request, draftPermission(request.getAction()));
        if (submit != null && submit.getExpectedSnapshotDigest() != null
                && !submit.getExpectedSnapshotDigest().equals(request.getSnapshotDigest())) {
            throw new GovernanceStateException("GOVERNANCE_DRAFT_CHANGED", "草稿已更新，请刷新并确认内容后重新提交发布");
        }
        ResourceSnapshot normalized = normalize(request,
                request.getDraftSnapshotJson());
        if ("CREATE".equals(request.getAction()) && (request.getResourceId() == null || request.getResourceId() <= 0)) {
            normalized = saveWorkspace(request, normalized, actor);
        }
        requireModelFileChange(request, normalized);
        var resource = findResource(request.getResourceType(), request.getResourceId());
        if (submit != null && submit.getPublishMode() != null) selectPublishTarget(request, submit, resource);
        requireProductionChange(request, normalized, resource);
        GovernancePreflightReport report = reviewed == null ? evaluate(request, normalized) : evaluate(request, normalized, reviewed);
        if (!report.valid()) {
            throw new GovernanceStateException(
                    "GOVERNANCE_PREFLIGHT_FAILED",
                    firstErrorMessage(report));
        }

        String fromStatus = request.getStatus();
        request.setStatus(GovernanceRequestStatus.PENDING.name());
        request.setDraftSnapshotJson(normalized.snapshotJson());
        request.setSubmittedSnapshotJson(normalized.snapshotJson());
        request.setSnapshotDigest(
                Sha256Digests.text(normalized.snapshotJson()));
        request.setSecretPayloadCiphertext(
                normalized.secretPayloadCiphertext());
        request.setSecretDigest(normalized.secretDigest());
        request.setDependencyDigest(report.dependencyDigest());
        request.setValidationReportJson(reportJson(report));
        request.setSubmitComment(submit == null
                ? null : submit.getComment());
        request.setSubmitTime(LocalDateTime.now());
        persistRequest(request);
        persistDependencies(request, report, null);
        appendEvent(request, "SUBMIT", fromStatus, actor,
                request.getSubmitComment(), reportJson(report));
        return request;
    }

    /**
     * 发起审批通过流程。Python 模型可能先进入预热，返回后需检查实际状态。
     *
     * @param requestId 审批申请主键
     * @param review 审批意见
     * @param actor 当前操作人标识
     * @return 已审批、冲突或仍等待预热的申请
     */
    @Transactional
    public GovernanceApprovalRequest approve(Long requestId,
                                             GovernanceReviewRequest review,
                                             String actor) {
        return approveChecked(requestId, review, actor, null, false);
    }

    /** 在原有规则及申请锁内复核助手预览所绑定的提交快照。后续校验、应用、预热及事件与手动审批一致。 */
    @Transactional
    public GovernanceApprovalRequest reviewBound(Long requestId, GovernanceReviewRequest review,
            String actor, boolean approve, java.util.function.Consumer<GovernanceApprovalRequest> verify) {
        GovernanceApprovalRequest locked = requireMutableRequest(requestId);
        requireStatus(locked, GovernanceRequestStatus.PENDING);
        requireRequestAction(locked, "approve");
        if (accessGuard != null) accessGuard.require("approval:approve");
        verify.accept(locked);
        return approve ? approveChecked(requestId, review, actor, null, false) : reject(requestId, review, actor);
    }

    /**
     * 供同一事务中的迁移流程接收落库时的准确 ID 映射，不通过编码反查。
     *
     * @param requestId 审批申请主键
     * @param review 审批意见
     * @param actor 当前操作人标识
     * @param appliedConsumer 接收实际落库身份的事务内回调
     * @return 完成审批检查后的申请，需核对审批状态
     */
    @Transactional
    public GovernanceApprovalRequest approve(Long requestId,
                                             GovernanceReviewRequest review,
                                             String actor,
                                             java.util.function.Consumer<AppliedResource> appliedConsumer) {
        return approveChecked(requestId, review, actor, appliedConsumer, false);
    }

    /**
     * 调度器只携带数据库领取代号，审批身份、摘要及评论全部取自原始审核决定。
     *
     * @param requestId 审批申请主键
     * @param claimToken 本次预热任务在数据库中的领取标识
     */
    @Transactional
    public void finishPythonRollout(long requestId, String claimToken) {
        GovernanceApprovalRequest request = requireMutableRequest(requestId);
        var original = pythonRollouts.lockReady(request, claimToken);
        GovernanceReviewRequest review = new GovernanceReviewRequest();
        review.setComment(original.comment());
        var result = pythonRollouts.complete(original, () -> approveChecked(requestId, review, original.reviewer(), null, true));
        pythonRollouts.finished(requestId, "APPROVED".equals(result.getStatus()));
    }

    /**
     * 复核权限、基线及冻结依赖后执行资源写入。独立版本保留原生产投影，生效快照以实际落库身份为准。
     *
     * @param requestId 审批申请主键
     * @param review 审批意见
     * @param actor 当前操作人标识
     * @param appliedConsumer 接收实际落库身份的事务内回调
     * @param completingPython 是否正完成已预热的 Python 候选，防止重复入队
     * @return 按检查和预热结果更新的审批申请
     */
    private GovernanceApprovalRequest approveChecked(Long requestId, GovernanceReviewRequest review, String actor,
            java.util.function.Consumer<AppliedResource> appliedConsumer, boolean completingPython) {
        GovernanceApprovalRequest request = requireMutableRequest(requestId);
        requireRequestAction(request, "approve");
        if (accessGuard != null) accessGuard.require("approval:approve");
        requireTransition(request, GovernanceRequestStatus.APPROVED);
        if (!canReview(request, actor)) {
            throw new GovernanceStateException(
                    "APPROVAL_REVIEW_FORBIDDEN", "当前用户不能审批该申请");
        }
        GovernedResource resource = findResource(
                request.getResourceType(), request.getResourceId());
        if (hasBaseConflict(request, resource)) {
            return markConflict(request, actor, review,
                    "BASE_VERSION_CHANGED", "当前生效版本已变化，请重新发起审批");
        }

        boolean deleting = GovernanceAction.DELETE == normalizeAction(request.getAction());
        // 删除不再使用自身的出站引用；旧版待审批删除也不能被上游停用或改版锁住。
        List<GovernancePreflightReport.ResolvedDependency> submitted =
                deleting ? List.of() : loadDependencies(requestId);
        GovernancePreflightReport dependencyReport =
                revalidateDependencies(submitted);
        if (!dependencyReport.valid()) {
            return markConflict(request, actor, review,
                    "DEPENDENCY_CHANGED", firstErrorMessage(dependencyReport));
        }

        ResourceSnapshot snapshot = normalize(request,
                request.getSubmittedSnapshotJson());
        requireProductionChange(request, snapshot, resource);
        GovernancePreflightReport currentReport = evaluate(request, snapshot);
        if (!currentReport.valid()
                || (!deleting && !safeEquals(request.getDependencyDigest(),
                currentReport.dependencyDigest()))) {
            return markConflict(request, actor, review,
                    "PREFLIGHT_CHANGED",
                    currentReport.valid()
                            ? "依赖快照摘要已变化，请重新发起审批"
                            : firstErrorMessage(currentReport));
        }

        if (!completingPython && PythonModelRollouts.candidate(request, snapshot)) {
            if (pythonRollouts == null || appliedConsumer != null)
                throw new IllegalArgumentException("Python 模型需要独立的发布审批与运行环境预热");
            if (pythonRollouts.enqueue(request, actor, review == null ? null : review.getComment(), snapshot)) {
                appendEvent(request, "PYTHON_ROLLOUT", request.getStatus(), actor, "已批准候选，等待 Python Runtime 就绪", null);
            }
            return request;
        }
        if ("SET_LATEST".equals(request.getPublishMode())) {
            var source = requireRestoreVersion(request.getResourceType(), request.getResourceId(), request.getSourceVersionId());
            AppliedResource selected = requireAdapter(request.getResourceType()).apply(new ApprovalApplyContext(
                    requestId, request.getResourceId(), source.getDisplayVersion(), "SET_LATEST",
                    ResourceVersionLines.snapshot(source), actor, source.getId()));
            if (!request.getResourceId().equals(requireAppliedResourceId(selected)))
                throw new IllegalStateException("切换结果与目标资源不一致");
            resource.setEffectiveVersionId(source.getId());
            resource.setEffectiveVersionNo(source.getDisplayVersion());
            resource.setEffectiveStatus(source.getEffectiveStatus());
            persistResource(resource);
            latestDependencies.refresh(resource, actor, true);
            return completeApproval(request, review, actor, source, selected, appliedConsumer);
        }
        GovernedResourceVersion reusedVersion = "OVERWRITE".equals(request.getPublishMode())
                ? versionHead(request.getResourceType(), request.getResourceId(), request.getTargetVersionId()) : "REUSE".equals(request.getRestoreMode())
                ? requireRestoreVersion(request.getResourceType(), request.getResourceId(), request.getSourceVersionId()) : null;
        int nextVersionNo = nextVersionNumber(request.getResourceType(), request.getResourceId(), resource);
        int businessVersion = reusedVersion != null ? reusedVersion.getDisplayVersion()
                : nextBusinessVersion(request.getResourceType(), request.getResourceId(), resource);
        boolean firstIndependent = isWorkspace(resource) && "NEW_FIXED".equals(request.getPublishMode())
                && request.getBaseVersionId()==null;
        if (firstIndependent) {
            // 先发布后导入的完整草稿时，将原创建草稿保留为独立申请，不能让后续审批覆盖首发版本。
            var original = findActiveRequest(request.getResourceType()+":"+request.getResourceId());
            if (original!=null && !isTerminalRequest(original)) {
                if (!"EDITING".equals(original.getStatus()) || !"CREATE".equals(original.getAction()))
                    throw new IllegalArgumentException("原草稿已进入审批，请先处理");
                original.setAction("UPDATE");
                original.setPublishMode("NEW_FIXED");
                original.setActiveResourceKey(original.getActiveResourceKey()+":VERSION:"+UUID.randomUUID());
                persistRequest(original);
                appendEvent(original,"SAVE_DRAFT","EDITING",actor,"另一草稿已首次发布，本草稿保留为独立版本",null);
            }
        }
        boolean keepLatest = !firstIndependent && resource != null && ("NEW_FIXED".equals(request.getPublishMode())
                || reusedVersion != null && businessVersion != defaultVersionNo(resource));
        // 计价独立版本只登记审批快照，不能先写生产账单再回退。
        boolean billingSnapshotOnly = keepLatest && GovernanceResourceTypes.BILLING_POLICY.equals(request.getResourceType());
        ResourceSnapshot previousLatest = keepLatest && !billingSnapshotOnly ? requireAdapter(request.getResourceType()).loadEffective(request.getResourceId()) : null;
        AppliedResource applied;
        try {
            applied = requireAdapter(
                    request.getResourceType()).apply(
                    new ApprovalApplyContext(
                            request.getId(),
                            isCreateRequest(request)
                                    ? null : request.getResourceId(),
                            businessVersion,
                            reusedVersion != null ? "RESTORE" : request.getAction(),
                            snapshot,
                            actor,
                            reusedVersion != null ? reusedVersion.getId() : request.getSourceVersionId(),
                            reusedVersion != null ? "REUSE" : request.getRestoreMode(), keepLatest));
        } catch (DuplicateKeyException collision) {
            // A participating resource transaction may already be rollback-only.
            // Preserve the original failure and roll back the entire approval atomically.
            throw collision;
        }
        Long appliedResourceId = requireAppliedResourceId(applied);
        if (applied.versionNo() != null) businessVersion = applied.versionNo();

        if (resource == null) {
            resource = new GovernedResource();
            resource.setResourceType(request.getResourceType());
            resource.setResourceId(appliedResourceId);
            resource.setProjectId(
                    GovernanceResourceTypes.PROJECT.equals(
                            request.getResourceType())
                            ? appliedResourceId
                            : request.getProjectId());
            resource.setEffectiveVersionNo(0);
            resource.setEffectiveStatus("ACTIVE");
            insertResource(resource);
            request.setResourceId(appliedResourceId);
        } else if (!resource.getResourceId().equals(appliedResourceId)) {
            throw new GovernanceStateException(
                    "GOVERNANCE_APPLY_RESOURCE_MISMATCH",
                    "适配器返回的资源 ID 与审批目标不一致");
        }

        // 审批申请保留提交内容；生效版本必须使用目标环境实际落库的字段及父子 ID。
        // 解除全局规则关联会物理删除绑定行。仅此类已验证的删除沿用送审快照记录审计，不能再回读该行。
        boolean removedBinding = GovernanceResourceTypes.RULE_PROJECT_BINDING.equals(request.getResourceType())
                && "DELETE".equals(request.getAction()) && "DELETED".equals(applied.effectiveStatus());
        ResourceSnapshot effectiveSnapshot = billingSnapshotOnly || removedBinding ? snapshot
                : requireAdapter(request.getResourceType()).loadApplied(applied);
        GovernedResourceVersion version = new GovernedResourceVersion();
        version.setGovernedResourceId(resource.getId());
        version.setResourceType(request.getResourceType());
        version.setResourceId(appliedResourceId);
        version.setVersionNo(nextVersionNo);
        version.setBusinessVersion(businessVersion);
        version.setSourceVersionId(request.getSourceVersionId());
        version.setApprovalRequestId(request.getId());
        version.setSnapshotJson(effectiveSnapshot.snapshotJson());
        version.setSnapshotDigest(effectiveSnapshot == snapshot ? request.getSnapshotDigest()
                : Sha256Digests.text(effectiveSnapshot.snapshotJson()));
        version.setSecretPayloadCiphertext(
                effectiveSnapshot.secretPayloadCiphertext());
        version.setSecretDigest(effectiveSnapshot.secretDigest());
        version.setEffectiveStatus(applied.effectiveStatus() == null
                ? snapshot.effectiveStatus() : applied.effectiveStatus());
        version.setChangeSummary(request.getChangeSummary());
        version.setCreateBy(actor);
        persistVersion(version);

        if (keepLatest) {
            if (!billingSnapshotOnly) requireAdapter(request.getResourceType()).restoreLatest(appliedResourceId, previousLatest, actor);
        } else {
            resource.setEffectiveVersionId(version.getId());
            resource.setEffectiveVersionNo(businessVersion);
            resource.setEffectiveStatus(version.getEffectiveStatus());
            persistResource(resource);
        }
        bindDependencyVersion(requestId, version.getId());
        // 下游模型必须核验刚发布的外数审批证据。先在本事务内完成审批，任何联动失败均整体回滚。
        var completed = completeApproval(request, review, actor, version, applied, null);
        if (latestDependencies != null && ResourceVersionLines.published(version)
                && request.getBaseVersionId() != null && ResourceVersionLines.canSelectLatest(request.getResourceType())) {
            if (reusedVersion != null) latestDependencies.refreshOverwrite(version, !keepLatest, actor);
            else if (!keepLatest) latestDependencies.refresh(resource, actor, false);
        }
        if (appliedConsumer != null) appliedConsumer.accept(applied);
        return completed;
    }

    private GovernanceApprovalRequest completeApproval(GovernanceApprovalRequest request, GovernanceReviewRequest review,
            String actor, GovernedResourceVersion version, AppliedResource applied, java.util.function.Consumer<AppliedResource> appliedConsumer) {
        String fromStatus = request.getStatus();
        request.setStatus(GovernanceRequestStatus.APPROVED.name());
        request.setActiveResourceKey(null);
        request.setReviewer(requireActor(actor));
        request.setReviewComment(review == null
                ? null : review.getComment());
        request.setReviewTime(LocalDateTime.now());
        persistRequest(request);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("versionId", version.getId());
        details.put("versionNo", version.getDisplayVersion());
        details.put("revisionNo", version.getVersionNo());
        details.put("sourceVersionId", request.getSourceVersionId());
        details.put("publishMode", request.getPublishMode());
        details.put("restoreMode", request.getRestoreMode());
        details.put("restoredVersionId", request.getSourceVersionId());
        details.put("artifactId", applied.artifactId());
        appendEvent(request, "APPROVE", fromStatus, actor,
                request.getReviewComment(), JSON.toJSONString(details));
        if (appliedConsumer != null) appliedConsumer.accept(applied);
        return request;
    }

    /**
     * 驳回待审批申请，关闭资源暂存流程并取消关联模型预热，保留生效版本。
     *
     * @param requestId 审批申请主键
     * @param review 审批意见
     * @param actor 当前操作人标识
     * @return 本次操作后的审批申请记录
     */
    @Transactional
    public GovernanceApprovalRequest reject(Long requestId,
                                            GovernanceReviewRequest review,
                                            String actor) {
        GovernanceApprovalRequest request = requireMutableRequest(requestId);
        requireRequestAction(request, "approve");
        if (accessGuard != null) accessGuard.require("approval:approve");
        requireTransition(request, GovernanceRequestStatus.REJECTED);
        if (!canReview(request, actor)) {
            throw new GovernanceStateException(
                    "APPROVAL_REVIEW_FORBIDDEN", "当前用户不能审批该申请");
        }
        terminateAdapterWorkflow(request, actor,
                review == null ? null : review.getComment(),
                GovernanceRequestStatus.REJECTED.name());
        if (pythonRollouts != null && "MODEL".equals(request.getResourceType())) pythonRollouts.invalidate(requestId);
        String fromStatus = request.getStatus();
        request.setStatus(GovernanceRequestStatus.REJECTED.name());
        request.setActiveResourceKey(null);
        request.setReviewer(requireActor(actor));
        request.setReviewComment(review == null
                ? null : review.getComment());
        request.setReviewTime(LocalDateTime.now());
        persistRequest(request);
        appendEvent(request, "REJECT", fromStatus, actor,
                request.getReviewComment(), null);
        return request;
    }

    /**
     * 由申请人撤回申请并清理相应暂存状态，首次发布的待审内容须先驳回。
     *
     * @param requestId 审批申请主键
     * @param reason 撤回原因与备注
     * @param actor 当前操作人标识
     * @return 本次操作后的审批申请记录
     */
    @Transactional
    public GovernanceApprovalRequest cancel(Long requestId,
                                            GovernanceReviewRequest reason,
                                            String actor) {
        GovernanceApprovalRequest request = requireMutableRequest(requestId);
        requireTransition(request, GovernanceRequestStatus.CANCELLED);
        requireApplicant(request, actor);
        requireRequestAction(request, draftPermission(request.getAction()));
        if (pythonRollouts != null && "MODEL".equals(request.getResourceType())) pythonRollouts.invalidate(requestId);
        if (GovernanceRequestStatus.PENDING.name().equals(request.getStatus()) && isUnapprovedNewContent(request)) {
            requireNotPendingNewContent(request);
        }
        if (GovernanceRequestStatus.EDITING.name().equals(request.getStatus())
                && "CREATE".equals(request.getAction()) && request.getResourceId() != null && request.getResourceId() > 0
                && !GovernanceResourceTypes.PYTHON_ENVIRONMENT.equals(request.getResourceType())
                && isWorkspace(findResource(request.getResourceType(), request.getResourceId()))) {
            deleteResource(request.getResourceType(), request.getResourceId(), actor);
            return requireRequest(requestId);
        }
        terminateAdapterWorkflow(request, actor,
                reason == null ? null : reason.getComment(),
                GovernanceRequestStatus.CANCELLED.name());
        String fromStatus = request.getStatus();
        request.setStatus(GovernanceRequestStatus.CANCELLED.name());
        request.setActiveResourceKey(null);
        request.setReviewComment(reason == null
                ? null : reason.getComment());
        request.setReviewTime(LocalDateTime.now());
        persistRequest(request);
        appendEvent(request, "CANCEL", fromStatus,
                requireActor(actor), request.getReviewComment(), null);
        return request;
    }

    /**
     * 禁止通过撤回或直接删除跳过新增内容的待审流程。
     *
     * @param request 当前审批申请
     */
    private void requireNotPendingNewContent(GovernanceApprovalRequest request) {
        if (GovernanceRequestStatus.PENDING.name().equals(request.getStatus())) throw new GovernanceStateException(
                "NEW_CONTENT_REJECTION_REQUIRED", "新增内容正在待审批，请先由审批人驳回，再删除草稿");
    }

    /**
     * 核对业务主键、规则历史和工作区状态。
     *
     * @param request 当前审批申请
     * @return 属于尚未批准的新内容时为 true
     */
    private boolean isUnapprovedNewContent(GovernanceApprovalRequest request) {
        if (isCreateRequest(request)) return true;
        if ("RULE".equals(request.getResourceType()) && ruleDraftDeletionService != null)
            return ruleDraftDeletionService.isUnapproved(ruleDraftDeletionService.lock(request.getResourceId()));
        return isWorkspace(findResource(request.getResourceType(), request.getResourceId()));
    }

    /** 在原申请和业务资源锁内核对回执。复原生效配置仅建立反向草稿，仍走原审批流程。 */
    @Transactional
    public Map<String,String> reverseChange(Long requestId, String status, String digest, String actor) {
        var request = requireMutableRequest(requestId);
        String type = request.getResourceType();
        Long id = request.getResourceId();
        if (!Objects.equals(status, request.getStatus()) || digest == null || digest.isBlank()
                || !digest.equals(request.getSnapshotDigest())) {
            throw new IllegalArgumentException("审批状态或内容已变化，未覆盖后续修改");
        }
        if ("APPROVED".equals(status)) {
            if (!ownsRequest(actor, request.getReviewer())) throw new IllegalArgumentException("仅原审批人可发起复原");
            if (consoleResources != null) consoleResources.requireGovernancePermission(requestId,"approval:view");
            var resource = findResource(type,id);
            var version = resource == null || resource.getEffectiveVersionId() == null ? null : findVersion(resource.getEffectiveVersionId());
            if (version == null || !requestId.equals(version.getApprovalRequestId()) || "OVERWRITE".equals(request.getPublishMode()))
                throw new IllegalArgumentException("版本已变化或涉及覆盖发布，请在版本页核对");
            if (findActiveRequest(type + ":" + id) != null) throw new IllegalArgumentException("已有其他草稿或审批，不能覆盖");
            Long reverse;
            if (request.getBaseVersionId() != null) {
                if (consoleResources != null) consoleResources.require(type, id, "edit");
                reverse = createRestoreDraft(type,id,request.getBaseVersionId(),actor).getId();
            } else {
                if (!"CREATE".equals(request.getAction())) throw new IllegalArgumentException("缺少可恢复的基线版本");
                reverse = deleteResource(type,id,actor).approvalRequestId();
            }
            if (reverse == null) throw new IllegalStateException("未建立复原草稿");
            return Map.of("requestId",reverse.toString(),"message","已建立复原草稿，需送审后生效");
        }
        if ("PENDING".equals(status)) {
            try {
                if (consoleResources != null) consoleResources.requireGovernancePermission(requestId, "approval:approve");
                var review = new GovernanceReviewRequest();
                review.setComment("复原助手变更，驳回本次待审内容");
                reject(requestId, review, actor);
                return Map.of("message", "已驳回待审变更");
            } catch (RuntimeException ignored) {
                // 没有审批权时继续按申请人撤回规则处理，新增待审内容仍由审批流程保护。
            }
        }
        requireApplicant(request,actor);
        if (!"EDITING".equals(status) && !"PENDING".equals(status)) throw new IllegalArgumentException("该申请已结束");
        var reason = new GovernanceReviewRequest();
        reason.setComment("复原助手变更，撤回本次操作");
        cancel(requestId,reason,actor);
        return Map.of("message","EDITING".equals(status) ? "已撤销草稿" : "已撤回送审");
    }

    /**
     * 复制历史内容发起恢复草稿，默认新增业务版本。
     *
     * @param resourceType 治理资源类型
     * @param resourceId 业务资源主键
     * @param sourceVersionId 恢复来源的版本记录主键
     * @param actor 当前操作人标识
     * @return 本次操作后的审批申请记录
     */
    @Transactional
    public GovernanceApprovalRequest createRestoreDraft(
            String resourceType,
            Long resourceId,
            Long sourceVersionId,
            String actor) {
        return createRestoreDraft(resourceType, resourceId, sourceVersionId, "NEW", actor);
    }

    /**
     * 核对来源版本归属与删除状态，保留历史凭据并按恢复策略创建可编辑申请。
     *
     * @param resourceType 治理资源类型
     * @param resourceId 业务资源主键
     * @param sourceVersionId 恢复来源的版本记录主键
     * @param restoreMode 新建或复用业务版本的恢复方式
     * @param actor 当前操作人标识
     * @return 本次操作后的审批申请记录
     */
    @Transactional
    public GovernanceApprovalRequest createRestoreDraft(String resourceType, Long resourceId, Long sourceVersionId,
                                                         String restoreMode, String actor) {
        requireResourcePermission(resourceType, "edit");
        GovernedResource resource = findResource(
                normalizeType(resourceType), resourceId);
        if (resource == null || resource.getEffectiveVersionId() == null) {
            throw new IllegalArgumentException("待恢复资源不存在或尚无生效版本");
        }
        GovernedResourceVersion source = findVersion(sourceVersionId);
        if (source == null
                || !normalizeType(resourceType)
                .equals(source.getResourceType())
                || !resourceId.equals(source.getResourceId())) {
            throw new IllegalArgumentException("待恢复的历史版本不存在");
        }
        if (Boolean.TRUE.equals(source.getDeleted())) throw new IllegalArgumentException("已删除版本不能恢复，请选择有效版本");
        GovernanceDraftRequest draft = new GovernanceDraftRequest();
        draft.setResourceType(resourceType);
        draft.setResourceId(resourceId);
        draft.setProjectId(resource.getProjectId());
        draft.setAction(GovernanceAction.RESTORE.name());
        draft.setSnapshotJson(source.getSnapshotJson());
        draft.setEffectiveStatus(source.getEffectiveStatus());
        draft.setSecretPayloadCiphertext(
                source.getSecretPayloadCiphertext());
        draft.setSecretDigest(source.getSecretDigest());
        draft.setSourceVersionId(sourceVersionId);
        draft.setRestoreMode(normalizeRestoreMode(restoreMode));
        draft.setChangeSummary(("REUSE".equals(draft.getRestoreMode()) ? "恢复内容并复用版本号 V" : "从历史版本新增 V") + source.getDisplayVersion());
        return createDraft(draft, actor);
    }

    /**
     * 解析历史恢复模式并拒绝未知值。
     *
     * @param mode 历史版本恢复策略
     * @return NEW 或 REUSE，未指定时为 NEW
     */
    private String normalizeRestoreMode(String mode) {
        if (mode == null || mode.isBlank()) return "NEW";
        if (!"NEW".equals(mode) && !"REUSE".equals(mode)) throw new IllegalArgumentException("恢复方式必须为 NEW 或 REUSE");
        return mode;
    }

    /**
     * 接入旧模块历史时保留明确的表类型与快照 ID，业务版本号和不可变记录序号分开。
     *
     * @param type 治理资源类型
     * @param resourceId 业务资源主键
     * @param legacyType 旧模块版本记录的来源类型
     * @param legacyId 旧表中的不可变记录主键
     * @param businessVersion 原业务版本号
     * @param snapshot 本次操作的资源快照
     * @param mode 历史版本恢复策略
     * @param actor 当前操作人标识
     * @return 本次操作后的审批申请记录
     */
    @Transactional
    public GovernanceApprovalRequest createLegacyRestoreDraft(String type, Long resourceId, String legacyType, Long legacyId,
                                                               Integer businessVersion, ResourceSnapshot snapshot, String mode, String actor) {
        requireResourcePermission(type, "edit");
        lockRule(type, resourceId);
        GovernedResource resource = findResource(type, resourceId);
        if (resource == null) throw new IllegalArgumentException("待恢复资源不存在");
        if (ResourceVersionLines.heads(versions(type, resourceId)).stream().anyMatch(version -> Objects.equals(businessVersion, version.getDisplayVersion()) && Boolean.TRUE.equals(version.getDeleted())))
            throw new IllegalArgumentException("所属业务版本已删除，不能从早期历史入口重新接入");
        GovernedResourceVersion source = versionMapper.selectOne(new LambdaQueryWrapper<GovernedResourceVersion>()
                .eq(GovernedResourceVersion::getLegacySourceType, legacyType).eq(GovernedResourceVersion::getLegacySourceId, legacyId));
        if (source == null) {
            ResourceSnapshot normalized = requireAdapter(type).normalizeDraft(snapshot);
            source = new GovernedResourceVersion();
            source.setGovernedResourceId(resource.getId()); source.setResourceType(type); source.setResourceId(resourceId);
            source.setVersionNo(nextVersionNumber(type, resourceId, resource)); source.setBusinessVersion(businessVersion);
            source.setLegacySourceType(legacyType); source.setLegacySourceId(legacyId);
            source.setSnapshotJson(normalized.snapshotJson()); source.setSnapshotDigest(Sha256Digests.text(normalized.snapshotJson()));
            source.setSecretPayloadCiphertext(normalized.secretPayloadCiphertext()); source.setSecretDigest(normalized.secretDigest());
            source.setEffectiveStatus(normalized.effectiveStatus()); source.setCreateBy(actor);
            source.setChangeSummary("接入历史版本 V" + businessVersion);
            persistVersion(source);
        }
        return createRestoreDraft(type, resourceId, source.getId(), mode, actor);
    }

    /**
     * 复用旧版本号前核实来源属于当前资源且仍已发布。
     *
     * @param type 治理资源类型
     * @param resourceId 业务资源主键
     * @param versionId 版本记录主键
     * @return 允许复用的历史版本
     */
    private GovernedResourceVersion requireRestoreVersion(String type, Long resourceId, Long versionId) {
        GovernedResourceVersion source = findVersion(versionId);
        if (source == null || !normalizeType(type).equals(source.getResourceType()) || !java.util.Objects.equals(resourceId, source.getResourceId()))
            throw new IllegalArgumentException("待恢复的历史版本不存在或不属于当前资源");
        if (!ResourceVersionLines.published(source))
            throw new IllegalArgumentException("仅已发布的历史版本可以复用原版本号");
        return source;
    }

    /**
     * 从生效号及历史记录最大序号中计算下一条不可变版本记录的序号。
     *
     * @param type 治理资源类型
     * @param resourceId 业务资源主键
     * @param resource 受治理的资源记录
     * @return 递增后的记录序号
     */
    protected int nextVersionNumber(String type, Long resourceId, GovernedResource resource) {
        int maximum = resource == null ? 0 : defaultVersionNo(resource);
        if (versionMapper != null && resourceId != null && resourceId > 0) {
            GovernedResourceVersion latest = versionMapper.selectOne(new LambdaQueryWrapper<GovernedResourceVersion>()
                    .eq(GovernedResourceVersion::getResourceType, type).eq(GovernedResourceVersion::getResourceId, resourceId)
                    .orderByDesc(GovernedResourceVersion::getVersionNo).last("LIMIT 1"));
            if (latest != null) maximum = Math.max(maximum, latest.getVersionNo());
        }
        return Math.addExact(maximum, 1);
    }

    /**
     * 新建业务版本时在最大业务版本号上递增，不按修订次数分配。
     *
     * @param type 治理资源类型
     * @param resourceId 业务资源主键
     * @param resource 受治理的资源记录
     * @return 下一业务版本号
     */
    protected int nextBusinessVersion(String type, Long resourceId, GovernedResource resource) {
        Integer maximum = versionMapper == null ? null : versionMapper.maxBusinessVersion(type, resourceId);
        return Math.addExact(maximum == null ? (resource == null ? 0 : defaultVersionNo(resource)) : maximum, 1);
    }

    /**
     * 仅检查待审状态与操作人是否存在，模块和项目授权由审批入口另行核对。
     *
     * @param request 当前审批申请
     * @param actor 当前操作人标识
     * @return 申请待审且已提供操作人时为 true
     */
    public boolean canReview(GovernanceApprovalRequest request, String actor) {
        return request != null
                && GovernanceRequestStatus.PENDING.name()
                .equals(request.getStatus())
                && actor != null
                && !actor.isBlank();
    }

    /**
     * 校验查看权限后按修订序号倒序加载历史，查询时排除凭据密文。
     *
     * @param resourceType 治理资源类型
     * @param resourceId 业务资源主键
     * @return 当前资源可见的历史版本
     */
    public List<GovernedResourceVersion> versions(String resourceType,
                                                  Long resourceId) {
        requireResourcePermission(resourceType, "view");
        if (versionMapper == null) {
            return List.of();
        }
        return versionMapper.selectList(new LambdaQueryWrapper<
                        GovernedResourceVersion>()
                        .select(GovernedResourceVersion.class, field -> !"secretPayloadCiphertext".equals(field.getProperty()))
                        .eq(GovernedResourceVersion::getResourceType,
                                normalizeType(resourceType))
                        .eq(GovernedResourceVersion::getResourceId,
                                resourceId)
                        .orderByDesc(
                                GovernedResourceVersion::getVersionNo));
    }

    /**
     * 不指定操作人时按公共任务视角分页查询。
     *
     * @param query 审批任务视角、筛选及分页条件
     * @return 审批申请公开视图分页
     */
    public IPage<GovernanceRequestView> page(
            GovernanceApprovalQuery query) {
        return page(query, null);
    }

    /**
     * 按可见资源、任务视角、页签和业务条件筛选，个人视角使用服务端解析的申请人。
     *
     * @param query 审批任务视角、筛选及分页条件
     * @param actor 当前操作人标识
     * @return 按创建时间和主键倒序的申请列表，每页至多一百条
     */
    public IPage<GovernanceRequestView> page(
            GovernanceApprovalQuery query, String actor) {
        GovernanceApprovalQuery safeQuery = query == null
                ? new GovernanceApprovalQuery() : query;
        int pageNum = Math.max(1, safeQuery.getPageNum());
        int pageSize = Math.min(100,
                Math.max(1, safeQuery.getPageSize()));
        LambdaQueryWrapper<GovernanceApprovalRequest> wrapper =
                new LambdaQueryWrapper<>();
        restrictVisibleResources(wrapper);
        String taskScope = hasText(safeQuery.getTaskScope())
                ? safeQuery.getTaskScope().trim()
                .toUpperCase(Locale.ROOT) : "ALL";
        boolean pendingScope = "PENDING".equals(taskScope);
        if (pendingScope) {
            wrapper.eq(GovernanceApprovalRequest::getStatus,
                    GovernanceRequestStatus.PENDING.name());
        } else if ("MINE".equals(taskScope)) {
            wrapper.in(GovernanceApprovalRequest::getApplicant,
                    actorNames(requireActor(actor)));
        } else if ("COMPLETED".equals(taskScope)) {
            wrapper.in(GovernanceApprovalRequest::getStatus,
                    GovernanceRequestStatus.APPROVED.name(),
                    GovernanceRequestStatus.REJECTED.name(),
                    GovernanceRequestStatus.CONFLICT.name(),
                    GovernanceRequestStatus.CANCELLED.name());
        } else if (!"ALL".equals(taskScope)) {
            throw new IllegalArgumentException(
                    "不支持的审批任务视角: " + taskScope);
        }
        List<String> tabTypes = GovernanceResourceTypes.forTab(
                safeQuery.getTab());
        if (!tabTypes.isEmpty()) {
            wrapper.in(GovernanceApprovalRequest::getResourceType,
                    tabTypes);
        } else if (hasText(safeQuery.getResourceType())) {
            wrapper.eq(GovernanceApprovalRequest::getResourceType,
                    normalizeType(safeQuery.getResourceType()));
        }
        if (!pendingScope && hasText(safeQuery.getStatus())) {
            wrapper.eq(GovernanceApprovalRequest::getStatus,
                    safeQuery.getStatus().toUpperCase(Locale.ROOT));
        }
        if (hasText(safeQuery.getAction())) {
            wrapper.eq(GovernanceApprovalRequest::getAction,
                    safeQuery.getAction().toUpperCase(Locale.ROOT));
        }
        if (safeQuery.getProjectId() != null) {
            wrapper.eq(GovernanceApprovalRequest::getProjectId,
                    safeQuery.getProjectId());
        }
        if (hasText(safeQuery.getApplicant())) {
            wrapper.like(GovernanceApprovalRequest::getApplicant,
                    safeQuery.getApplicant().trim());
        }
        if (hasText(safeQuery.getKeyword())) {
            String keyword = safeQuery.getKeyword().trim();
            wrapper.and(value -> value
                    .like(GovernanceApprovalRequest::getRequestNo,
                            keyword)
                    .or()
                    .like(GovernanceApprovalRequest::getChangeSummary,
                            keyword));
        }
        wrapper.orderByDesc(GovernanceApprovalRequest::getCreateTime)
                .orderByDesc(GovernanceApprovalRequest::getId);
        IPage<GovernanceApprovalRequest> source =
                requestMapper.selectPage(
                        new Page<>(pageNum, pageSize), wrapper);
        Page<GovernanceRequestView> result =
                new Page<>(pageNum, pageSize, source.getTotal());
        result.setRecords(source.getRecords().stream()
                .map(GovernanceRequestView::from)
                .toList());
        return result;
    }

    /**
     * 按当前操作人与可见项目汇总审批任务。
     *
     * @param projectId 所属项目主键
     * @param actor 当前操作人标识
     * @return 待审、本人草稿、本人申请和已结束申请的数量
     */
    public GovernanceApprovalSummary summary(
            Long projectId, String actor) {
        String applicant = requireActor(actor);
        LambdaQueryWrapper<GovernanceApprovalRequest> pending =
                projectScoped(projectId)
                        .eq(GovernanceApprovalRequest::getStatus,
                                GovernanceRequestStatus.PENDING.name());
        LambdaQueryWrapper<GovernanceApprovalRequest> myDrafts =
                projectScoped(projectId)
                        .in(GovernanceApprovalRequest::getApplicant,
                                actorNames(applicant))
                        .eq(GovernanceApprovalRequest::getStatus,
                                GovernanceRequestStatus.EDITING.name());
        LambdaQueryWrapper<GovernanceApprovalRequest> myRequests =
                projectScoped(projectId)
                        .in(GovernanceApprovalRequest::getApplicant,
                                actorNames(applicant));
        LambdaQueryWrapper<GovernanceApprovalRequest> completed =
                projectScoped(projectId)
                        .in(GovernanceApprovalRequest::getStatus,
                                GovernanceRequestStatus.APPROVED.name(),
                                GovernanceRequestStatus.REJECTED.name(),
                                GovernanceRequestStatus.CONFLICT.name(),
                                GovernanceRequestStatus.CANCELLED.name());
        return new GovernanceApprovalSummary(
                safeCount(pending),
                safeCount(myDrafts),
                safeCount(myRequests),
                safeCount(completed));
    }

    /**
     * 为各类任务计数叠加项目和资源可见性条件。
     *
     * @param projectId 可选项目主键，指定时须为正数
     * @return 适用于申请表的筛选条件
     */
    private LambdaQueryWrapper<GovernanceApprovalRequest> projectScoped(
            Long projectId) {
        LambdaQueryWrapper<GovernanceApprovalRequest> wrapper =
                new LambdaQueryWrapper<>();
        if (projectId != null) {
            if (projectId <= 0) {
                throw new IllegalArgumentException("项目 ID 必须为正整数");
            }
            wrapper.eq(GovernanceApprovalRequest::getProjectId, projectId);
        }
        restrictVisibleResources(wrapper);
        return wrapper;
    }

    /**
     * 将生命周期动作换算为草稿操作所需权限。
     *
     * @param action 本次申请的生命周期动作
     * @return 创建用 create，删除用 delete，其余用 edit
     */
    private static String draftPermission(String action) {
        if ("CREATE".equals(action)) return "create";
        if ("DELETE".equals(action)) return "delete";
        return "edit";
    }

    /**
     * 根据申请资源、项目及草稿内容检查相关模块权限。
     *
     * @param request 当前审批申请
     * @param action 要检查的权限动作
     */
    private void requireRequestAction(GovernanceApprovalRequest request, String action) {
        if (consoleResources == null) {
            requireResourcePermission(request.getResourceType(), action);
            return;
        }
        consoleResources.checkModules(request.getResourceType(), request.getResourceId(),
                com.alibaba.fastjson.JSON.parseObject(request.getDraftSnapshotJson()), action, request.getProjectId());
    }

    /**
     * 先核对资源查看权限，再检查具体业务动作授权。
     *
     * @param type 治理资源类型
     * @param action 目标权限动作
     */
    private void requireResourcePermission(String type, String action) {
        if (accessGuard != null) {
            accessGuard.requireResource(type, "view");
            if (!"view".equals(action)) accessGuard.requireResource(type, action);
        }
    }

    /**
     * 在查询中限定当前身份可查看的资源类型，无权限时令查询无匹配项。
     *
     * @param query 原地追加可见性条件的申请查询
     */
    private void restrictVisibleResources(LambdaQueryWrapper<GovernanceApprovalRequest> query) {
        if (accessGuard == null) return;
        List<String> types = List.of("VARIABLE", "DATA_OBJECT", "FIELD_VALIDATION", "MODEL", GovernanceResourceTypes.PYTHON_ENVIRONMENT, "EXTERNAL_DATASOURCE", "EXTERNAL_API", "DATABASE", "SFTP", "FUNCTION", "RULE", "RULE_PROJECT_BINDING", "LIST_LIBRARY", "LIST_RECORD_BATCH", "BILLING_CONFIG", "BILLING_POLICY", "EXPERIMENT", "PROJECT", "SYSTEM_SETTING", "TRANSFER_PLAN");
        List<String> visible = types.stream().filter(type -> accessGuard.canResource(type, "view")).toList();
        if (visible.isEmpty()) query.eq(GovernanceApprovalRequest::getId, -1L);
        else query.in(GovernanceApprovalRequest::getResourceType, visible);
    }

    /**
     * 在汇总页面按条件统计申请数量。
     *
     * @param wrapper 已限定可见范围及任务类型的查询条件
     * @return 匹配记录数，空计数按零处理
     */
    private long safeCount(
            LambdaQueryWrapper<GovernanceApprovalRequest> wrapper) {
        Long value = requestMapper.selectCount(wrapper);
        return value == null ? 0L : value;
    }

    @jakarta.annotation.Resource @org.springframework.context.annotation.Lazy
    private com.hengshucredit.rule.server.transfer.TransferImportPlanService importPlans;

    /**
     * 组装可见的申请差异、依赖、版本与操作事件。迁移方案另行校验附件权限。
     *
     * @param requestId 审批申请主键
     * @return 供审批详情页展示的公开信息
     */
    public GovernanceRequestDetail detail(Long requestId) {
        GovernanceApprovalRequest request =
                requireRequest(requestId);
        requireResourcePermission(request.getResourceType(), "view");
        if ("TRANSFER_PLAN".equals(request.getResourceType())) {
            importPlans.requireReviewVisibility(request.getId(),request.getDraftSnapshotJson());
            var view = GovernanceRequestView.from(request);
            return new GovernanceRequestDetail(view,new ResourceDiff("迁移方案见原始包附件清单",List.of(),null),
                    events(requestId),List.of(),List.of(),false);
        }
        GovernedResourceVersion base =
                findVersion(request.getBaseVersionId());
        ResourceSnapshot left = base == null
                ? ResourceSnapshot.ofJson("{}")
                : new ResourceSnapshot(base.getSnapshotJson(),
                base.getEffectiveStatus(),
                base.getSecretPayloadCiphertext(),
                base.getSecretDigest());
        String rightJson =
                GovernanceRequestStatus.EDITING.name()
                        .equals(request.getStatus())
                        ? request.getDraftSnapshotJson()
                        : request.getSubmittedSnapshotJson();
        ResourceSnapshot right = new ResourceSnapshot(
                rightJson == null ? request.getDraftSnapshotJson()
                        : rightJson,
                requestedEffectiveStatus(request),
                request.getSecretPayloadCiphertext(),
                request.getSecretDigest());
        ResourceDiff diff = requireAdapter(
                request.getResourceType()).diff(left, right);
        return new GovernanceRequestDetail(
                GovernanceRequestView.from(request),
                diff,
                events(requestId),
                loadDependencies(requestId).stream().map(dependency -> dependencyDisplay == null
                        ? CanonicalJson.readMap(CanonicalJson.write(dependency)) : dependencyDisplay.describe(dependency)).toList(),
                versions(request.getResourceType(),
                        request.getResourceId()).stream()
                        .map(GovernanceVersionView::from)
                        .toList(),
                !safeEquals(base == null
                                ? null : base.getSecretDigest(),
                        request.getSecretDigest()));
    }

    /**
     * 按事件主键升序还原申请操作历程。
     *
     * @param requestId 审批申请主键
     * @return 申请审计事件，尚无记录时为空
     */
    public List<GovernanceApprovalEvent> events(Long requestId) {
        if (eventMapper == null) {
            return List.of();
        }
        return eventMapper.selectList(new LambdaQueryWrapper<
                        GovernanceApprovalEvent>()
                        .eq(GovernanceApprovalEvent::getRequestId,
                                requestId)
                        .orderByAsc(GovernanceApprovalEvent::getId));
    }

    /**
     * 根据必填主键读取审批申请，未找到时中止后续操作。
     *
     * @param requestId 审批申请主键
     * @return 对应申请实体
     */
    protected GovernanceApprovalRequest requireRequest(Long requestId) {
        if (requestId == null) {
            throw new IllegalArgumentException("审批申请 ID 不能为空");
        }
        GovernanceApprovalRequest request = requestMapper == null
                ? null : requestMapper.selectById(requestId);
        if (request == null) {
            throw new IllegalArgumentException("审批申请不存在: " + requestId);
        }
        return request;
    }

    /**
     * 修改规则申请前锁定对应定义，其他资源或无主键创建时跳过。
     *
     * @param type 治理资源类型
     * @param id 已存在的规则定义主键
     */
    private void lockRule(String type, Long id) {
        if (ruleDraftDeletionService != null && GovernanceResourceTypes.RULE.equals(type) && id != null && id > 0) {
            ruleDraftDeletionService.lock(id);
        }
    }

    /**
     * 依次锁定规则与治理资源后重新锁读申请，确保看到等待期间提交的新状态。
     *
     * @param requestId 审批申请主键
     * @return 供事务内变更的当前申请
     */
    private GovernanceApprovalRequest requireMutableRequest(Long requestId) {
        GovernanceApprovalRequest request = requireRequest(requestId);
        lockRule(request.getResourceType(), request.getResourceId());
        if (request.getResourceId() != null && request.getResourceId() > 0) findResource(request.getResourceType(), request.getResourceId());
        // A current read after the rule lock observes a deletion/approval that committed while waiting.
        return requestMapper == null ? request : requestMapper.selectOne(new LambdaQueryWrapper<GovernanceApprovalRequest>()
                .eq(GovernanceApprovalRequest::getId, requestId).last("FOR UPDATE"));
    }

    /**
     * 插入草稿并将活动键唯一约束冲突转为明确的重复申请提示。
     *
     * @param request 当前审批申请
     * @return 已写入申请表的对象
     */
    protected GovernanceApprovalRequest insertRequest(
            GovernanceApprovalRequest request) {
        try {
            if (requestMapper == null
                    || requestMapper.insert(request) != 1) {
                throw new GovernanceStateException(
                        "GOVERNANCE_DRAFT_CREATE_FAILED",
                        "审批草稿创建失败");
            }
        } catch (DuplicateKeyException collision) {
            throw new GovernanceStateException(
                    "GOVERNANCE_REQUEST_ALREADY_ACTIVE",
                    "同一资源已有活动审批申请，请刷新后重试");
        }
        return request;
    }

    /**
     * 按主键更新申请，受影响行数异常时报告并发变更。
     *
     * @param request 当前审批申请
     */
    protected void persistRequest(GovernanceApprovalRequest request) {
        if (requestMapper == null || requestMapper.updateById(request) != 1) {
            throw new GovernanceStateException(
                    "APPROVAL_CONCURRENT_MODIFICATION",
                    "审批申请已发生变化，请刷新后重试");
        }
    }

    /**
     * 记录申请流转前后状态、实际操作人和可选详情。
     *
     * @param request 当前审批申请
     * @param action 本次申请的生命周期动作
     * @param fromStatus 变更前的申请状态
     * @param actor 当前操作人标识
     * @param comment 本次操作说明
     * @param detailsJson 预检或版本信息等事件详情
     */
    protected void appendEvent(GovernanceApprovalRequest request,
                               String action,
                               String fromStatus,
                               String actor,
                               String comment,
                               String detailsJson) {
        if (eventMapper == null) {
            return;
        }
        GovernanceApprovalEvent event = new GovernanceApprovalEvent();
        event.setRequestId(request.getId());
        event.setAction(action);
        event.setFromStatus(fromStatus);
        event.setToStatus(request.getStatus());
        event.setActor(requireActor(actor));
        event.setComment(comment);
        event.setDetailsJson(detailsJson);
        eventMapper.insert(event);
    }

    /**
     * 结合目标生效状态和申请已有凭据，委托资源适配器整理配置。
     *
     * @param request 当前审批申请
     * @param snapshotJson 资源配置的快照文本
     * @return 供审批比对和应用的配置快照
     */
    protected ResourceSnapshot normalize(GovernanceApprovalRequest request,
                                         String snapshotJson) {
        return requireAdapter(request.getResourceType()).normalizeDraft(
                new ResourceSnapshot(snapshotJson,
                        requestedEffectiveStatus(request),
                        request.getSecretPayloadCiphertext(),
                        request.getSecretDigest()));
    }

    /**
     * 不复用原生规则预检时，按当前快照完整检查申请。
     *
     * @param request 当前审批申请
     * @param snapshot 本次操作的资源快照
     * @return 含校验问题、依赖清单及摘要的预检报告
     */
    protected GovernancePreflightReport evaluate(
            GovernanceApprovalRequest request,
            ResourceSnapshot snapshot) {
        return evaluate(request, snapshot, null);
    }

    /**
     * 合并资源校验、保留编码、下游影响及上游依赖检查，删除时跳过自身出站依赖。
     *
     * @param request 当前审批申请
     * @param snapshot 本次操作的资源快照
     * @param reviewed 已在锁内完成预检的规则修订
     * @return 含校验问题、依赖清单及摘要的预检报告
     */
    private GovernancePreflightReport evaluate(GovernanceApprovalRequest request, ResourceSnapshot snapshot,
                                                RuleRevision reviewed) {
        GovernedResourceAdapter adapter = requireAdapter(request.getResourceType());
        List<GovernanceIssue> issues = new ArrayList<>(reviewed != null && adapter instanceof RuleGovernedResourceAdapter rules
                ? rules.validateSubmitted(snapshot, request.getAction(), reviewed)
                : adapter.validate(snapshot, request.getAction()));
        if (ConnectionRequirements.supports(request.getResourceType()) && !Set.of("DELETE","DISABLE").contains(request.getAction())) {
            var missing = ConnectionRequirements.missing(request.getResourceType(), CanonicalJson.readMap(snapshot.snapshotJson()));
            if (!missing.isEmpty()) issues.add(GovernanceIssue.error("CONNECTION_CREDENTIALS_REQUIRED",
                    "缺少"+String.join("、",missing)+"，只能保存草稿，请补齐后再发布",request.getResourceType(),request.getResourceId(),"$"));
        }
        for (var issue : codeIssues(request, snapshot))
            issues.add(GovernanceIssue.error("RESERVED_CONTENT_CODE", issue.message(), request.getResourceType(),
                    request.getResourceId(), issue.path()));
        boolean overwrite = "OVERWRITE".equals(request.getPublishMode()) || "REUSE".equals(request.getRestoreMode());
        var target = overwrite ? versionHead(request.getResourceType(), request.getResourceId(),
                "OVERWRITE".equals(request.getPublishMode()) ? request.getTargetVersionId() : request.getSourceVersionId()) : null;
        var owner = overwrite ? findResource(request.getResourceType(), request.getResourceId()) : null;
        boolean updatesLatest = target != null && owner != null && Objects.equals(target.getId(), owner.getEffectiveVersionId());
        if (overwrite && (owner == null || !ResourceVersionLines.published(target)
                || !Objects.equals(target.getId(), expectedOverwriteSnapshot(request))))
            issues.add(GovernanceIssue.error("VERSION_TARGET_CHANGED", "覆盖目标已变化，请刷新后重新选择版本",
                    request.getResourceType(), request.getResourceId(), "$"));
        // 非生产版本应对照自身契约校验，不能拿生产投影的对象字段当作该版本的原字段。
        if (impactService != null && (!overwrite || updatesLatest)) {
            issues.addAll(impactService.analyze(
                    request.getResourceType(),
                    request.getResourceId(),
                    "RESTORE".equals(request.getAction()) ? "UPDATE" : request.getAction(),
                    snapshot));
        }
        if ("SET_LATEST".equals(request.getPublishMode())) {
            latestDependencies.validateSelection(request, snapshot);
        }
        var report = requireDependencyService().preflight(
                request.getResourceType(), request.getResourceId(),
                GovernanceAction.DELETE == normalizeAction(request.getAction())
                        ? List.of() : BusinessReferencePolicy.check(adapter.collectDependencies(snapshot)),
                issues);
        boolean newLatestApi = "EXTERNAL_API".equals(request.getResourceType()) && request.getResourceId() != null
                && request.getBaseVersionId() != null && !"NEW_FIXED".equals(request.getPublishMode())
                && !"SET_LATEST".equals(request.getPublishMode()) && "ACTIVE".equals(snapshot.effectiveStatus());
        if (report.valid() && (overwrite || newLatestApi) && latestDependencies != null) {
            try {
                if (overwrite) latestDependencies.validateOverwrite(target, updatesLatest, snapshot, report);
                else latestDependencies.validateNewApi(request.getResourceId(), snapshot, report);
            } catch (IllegalArgumentException | IllegalStateException incompatible) {
                var error = GovernanceIssue.error("VERSION_DOWNSTREAM_INVALID", incompatible.getMessage(),
                        request.getResourceType(), request.getResourceId(), "$");
                return new GovernancePreflightReport(false, List.of(error), report.warnings(), report.dependencies(), report.dependencyDigest());
            }
        }
        return report;
    }

    /**
     * 查询申请已持久化的依赖证据。
     *
     * @param requestId 审批申请主键
     * @return 该次预检解析的上游版本和状态
     */
    protected List<GovernancePreflightReport.ResolvedDependency>
    loadDependencies(Long requestId) {
        return requireDependencyService().load(requestId);
    }

    /**
     * 锁读治理资源，尚未接入时尝试从原业务记录建立初始版本。
     *
     * @param resourceType 治理资源类型
     * @param resourceId 业务资源主键
     * @return 当前治理记录，业务资源不存在时为 null
     */
    protected GovernedResource findResource(String resourceType,
                                            Long resourceId) {
        if (resourceMapper == null || resourceId == null) {
            return null;
        }
        GovernedResource resource = resourceMapper.selectOne(
                new LambdaQueryWrapper<
                        GovernedResource>()
                        .eq(GovernedResource::getResourceType,
                                normalizeType(resourceType))
                        .eq(GovernedResource::getResourceId, resourceId)
                        .last("LIMIT 1 FOR UPDATE"));
        if (resource == null && bootstrapService != null
                && resourceId > 0) {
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
     * 按不可变记录主键读取版本快照。
     *
     * @param versionId 版本记录主键
     * @return 版本实体，未指定或不存在时为 null
     */
    protected GovernedResourceVersion findVersion(Long versionId) {
        return versionMapper == null || versionId == null
                ? null : versionMapper.selectById(versionId);
    }

    /**
     * 按活动键锁定同一资源尚未释放的申请。
     *
     * @param activeResourceKey 资源或新建业务身份对应的唯一活动键
     * @return 当前持有活动键的申请，无匹配时为空
     */
    protected GovernanceApprovalRequest findActiveRequest(
            String activeResourceKey) {
        if (requestMapper == null || activeResourceKey == null) {
            return null;
        }
        return requestMapper.selectOne(new LambdaQueryWrapper<
                        GovernanceApprovalRequest>()
                .eq(GovernanceApprovalRequest::getActiveResourceKey,
                        activeResourceKey)
                .last("LIMIT 1 FOR UPDATE"));
    }

    /**
     * 追加一条不可变的治理版本，写入失败时终止审批。
     *
     * @param version 待检查的版本记录
     * @return 已取得版本主键的记录
     */
    protected GovernedResourceVersion persistVersion(
            GovernedResourceVersion version) {
        if (versionMapper == null || versionMapper.insert(version) != 1) {
            throw new GovernanceStateException(
                    "GOVERNANCE_VERSION_CREATE_FAILED",
                    "生效版本创建失败");
        }
        return version;
    }

    /**
     * 为首次纳入治理的业务记录登记资源状态。
     *
     * @param resource 受治理的资源记录
     */
    protected void insertResource(GovernedResource resource) {
        if (resourceMapper == null || resourceMapper.insert(resource) != 1) {
            throw new GovernanceStateException(
                    "GOVERNANCE_RESOURCE_CREATE_FAILED",
                    "治理资源创建失败");
        }
    }

    /**
     * 更新生效版本指针和状态，未精确更新一行时报告并发冲突。
     *
     * @param resource 受治理的资源记录
     */
    protected void persistResource(GovernedResource resource) {
        if (resourceMapper == null || resourceMapper.updateById(resource) != 1) {
            throw new GovernanceStateException(
                    "GOVERNANCE_RESOURCE_CONCURRENT_MODIFICATION",
                    "资源生效版本已发生变化，请刷新后重试");
        }
    }

    /**
     * 按类型取得处理当前资源生命周期的适配器。
     *
     * @param resourceType 治理资源类型
     * @return 供统一审批按资源类型定位的适配器
     */
    protected GovernedResourceAdapter requireAdapter(String resourceType) {
        if (adapterRegistry == null) {
            throw new IllegalStateException("治理资源适配器尚未初始化");
        }
        return adapterRegistry.require(resourceType);
    }

    /**
     * 保存本次预检的依赖明细，可在正式发布后再补绑版本。
     *
     * @param request 当前审批申请
     * @param report 包含依赖及校验结论的预检报告
     * @param versionId 所属治理版本主键，草稿阶段可为空
     */
    protected void persistDependencies(GovernanceApprovalRequest request,
                                       GovernancePreflightReport report,
                                       Long versionId) {
        requireDependencyService().persist(request, report, versionId);
    }

    /**
     * 对提交时冻结的上游身份、有效版本与摘要执行复核。
     *
     * @param submitted 提交时冻结的依赖清单
     * @return 含校验问题、依赖清单及摘要的预检报告
     */
    protected GovernancePreflightReport revalidateDependencies(
            List<GovernancePreflightReport.ResolvedDependency> submitted) {
        return requireDependencyService().revalidate(submitted);
    }

    /**
     * 将申请阶段保存的依赖关联到新落库的版本。
     *
     * @param requestId 审批申请主键
     * @param versionId 版本记录主键
     */
    protected void bindDependencyVersion(Long requestId, Long versionId) {
        requireDependencyService().bindVersion(requestId, versionId);
    }

    /**
     * 在执行依赖检查或写入之前确认依赖服务已就绪。
     *
     * @return 已配置的治理依赖服务
     */
    private GovernanceDependencyService requireDependencyService() {
        if (dependencyService == null) {
            throw new IllegalStateException("治理依赖服务尚未初始化");
        }
        return dependencyService;
    }

    /**
     * 审批证据变化时终止暂存流程并登记冲突，释放活动键，单独保存原审核意见。
     *
     * @param request 当前审批申请
     * @param actor 当前操作人标识
     * @param review 审批意见
     * @param conflictCode 冲突分类
     * @param conflictMessage 本次审批中断原因
     * @return 本次操作后的审批申请记录
     */
    private GovernanceApprovalRequest markConflict(
            GovernanceApprovalRequest request,
            String actor,
            GovernanceReviewRequest review,
            String conflictCode,
            String conflictMessage) {
        terminateAdapterWorkflow(request, actor, conflictMessage,
                GovernanceRequestStatus.CONFLICT.name());
        String fromStatus = request.getStatus();
        request.setStatus(GovernanceRequestStatus.CONFLICT.name());
        request.setActiveResourceKey(null);
        request.setReviewer(requireActor(actor));
        request.setReviewComment(conflictMessage);
        request.setReviewTime(LocalDateTime.now());
        persistRequest(request);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("conflictCode", conflictCode);
        details.put("requestedComment",
                review == null ? null : review.getComment());
        appendEvent(request, "CONFLICT", fromStatus, actor,
                conflictMessage, JSON.toJSONString(details));
        return request;
    }

    /**
     * 驳回、撤回或冲突时通知资源适配器。新增申请按请求快照清理，已有资源优先恢复当前生效内容。
     *
     * @param request 当前审批申请
     * @param actor 当前操作人标识
     * @param comment 本次操作说明
     * @param terminalStatus 申请最终状态
     */
    private void terminateAdapterWorkflow(
            GovernanceApprovalRequest request,
            String actor,
            String comment,
            String terminalStatus) {
        if (request == null || "SET_LATEST".equals(request.getPublishMode())
                || request.getPublishMode() != null && !"RULE".equals(request.getResourceType())) {
            return;
        }
        if (isCreateRequest(request)) {
            String snapshotJson = firstNotBlank(
                    request.getSubmittedSnapshotJson(),
                    request.getDraftSnapshotJson());
            if (snapshotJson == null) return;
            requireAdapter(request.getResourceType())
                    .onCreateApprovalTerminated(
                            new ResourceSnapshot(snapshotJson,
                                    requestedEffectiveStatus(request),
                                    request.getSecretPayloadCiphertext(),
                                    request.getSecretDigest()),
                            requireActor(actor), comment,
                            terminalStatus,request.getId());
            return;
        }
        GovernedResource current = findResource(
                request.getResourceType(), request.getResourceId());
        Long effectiveVersionId = current == null
                || current.getEffectiveVersionId() == null
                ? request.getBaseVersionId()
                : current.getEffectiveVersionId();
        GovernedResourceVersion effective =
                findVersion(effectiveVersionId);
        ResourceSnapshot effectiveSnapshot = effective == null
                ? null : new ResourceSnapshot(
                effective.getSnapshotJson(),
                effective.getEffectiveStatus(),
                effective.getSecretPayloadCiphertext(),
                effective.getSecretDigest());
        requireAdapter(request.getResourceType())
                .onApprovalTerminated(request.getResourceId(),
                        effectiveSnapshot,
                        requireActor(actor), comment, terminalStatus, request.getId());
    }

    /**
     * 核对提交基线。覆盖时比较目标版本的当前快照，新建独立版本允许其他版本同时变动。
     *
     * @param request 当前审批申请
     * @param resource 受治理的资源记录
     * @return 资源或目标基线已失效时为 true
     */
    private boolean hasBaseConflict(GovernanceApprovalRequest request,
                                    GovernedResource resource) {
        if (request.getPublishMode() != null) {
            if (resource == null || "DELETED".equals(resource.getEffectiveStatus())) return true;
            if ("NEW".equals(request.getPublishMode())) return false;
            if ("NEW_FIXED".equals(request.getPublishMode())) {
                if (isWorkspace(resource) && request.getBaseVersionId()==null) return false;
                // 审批期间允许另一版本成为最新版，但不允许悄悄将已下线的资源重新上线。
                return resource.getEffectiveVersionId() == null || "DISABLED".equals(resource.getEffectiveStatus());
            }
            try {
                if ("SET_LATEST".equals(request.getPublishMode())) {
                    var head = versionHead(request.getResourceType(), request.getResourceId(), request.getSourceVersionId());
                    return !Objects.equals(request.getBaseVersionId(), resource.getEffectiveVersionId())
                            || !ResourceVersionLines.published(head) || !head.getId().equals(request.getSourceVersionId());
                }
                return !Objects.equals(request.getExpectedTargetSnapshotId(),
                        versionHead(request.getResourceType(), request.getResourceId(), request.getTargetVersionId()).getId());
            } catch (IllegalArgumentException deleted) { return true; }
        }
        if ("REUSE".equals(request.getRestoreMode())) {
            try {
                var head = versionHead(request.getResourceType(), request.getResourceId(), request.getSourceVersionId());
                if (!Objects.equals(head.getId(), expectedOverwriteSnapshot(request))) return true;
            } catch (IllegalArgumentException deleted) { return true; }
        }
        if (isCreateRequest(request)) {
            return resource != null;
        }
        return resource == null
                || !safeEquals(request.getBaseVersionId(),
                resource.getEffectiveVersionId());
    }

    /**
     * 区分尚未预留主键的创建请求和已有工作区的创建申请。
     *
     * @param request 当前审批申请
     * @return 动作为 CREATE 且资源主键为零时为 true
     */
    private boolean isCreateRequest(GovernanceApprovalRequest request) {
        return GovernanceAction.CREATE.name().equals(request.getAction())
                && Long.valueOf(0L).equals(request.getResourceId());
    }

    /**
     * 校验锚点版本归属后锁读资源历史，定位同一业务版本的当前记录。
     *
     * @param type 治理资源类型
     * @param resourceId 业务资源主键
     * @param anchorId 用于定位业务版本的历史记录主键
     * @return 该业务版本的最新快照
     */
    public GovernedResourceVersion versionHead(String type, Long resourceId, Long anchorId) {
        GovernedResourceVersion anchor = findVersion(anchorId);
        if (anchor == null || !normalizeType(type).equals(anchor.getResourceType()) || !Objects.equals(resourceId, anchor.getResourceId()))
            throw new IllegalArgumentException("指定版本不存在或不属于当前资源");
        List<GovernedResourceVersion> history = versionMapper == null ? versions(type, resourceId)
                : versionMapper.selectList(new LambdaQueryWrapper<GovernedResourceVersion>()
                        .select(GovernedResourceVersion.class, field -> !"secretPayloadCiphertext".equals(field.getProperty()))
                        .eq(GovernedResourceVersion::getResourceType, normalizeType(type))
                        .eq(GovernedResourceVersion::getResourceId, resourceId).last("FOR UPDATE"));
        return ResourceVersionLines.head(history, anchor);
    }

    /**
     * 判断申请是否可释放活动资源键。
     *
     * @param request 当前审批申请
     * @return 处于已知终态时为 true，无效状态返回 false
     */
    private boolean isTerminalRequest(GovernanceApprovalRequest request) {
        try {
            return request != null
                    && GovernanceRequestStatus.valueOf(
                    request.getStatus()).isTerminal();
        } catch (RuntimeException invalidStatus) {
            return false;
        }
    }

    /**
     * 推导申请应用后的资源状态，更新时优先读取冻结配置中的状态。
     *
     * @param request 当前审批申请
     * @return 生效、停用或删除状态
     */
    protected String requestedEffectiveStatus(
            GovernanceApprovalRequest request) {
        GovernanceAction action = normalizeAction(request.getAction());
        return switch (action) {
            case ENABLE, CREATE, RESTORE -> "ACTIVE";
            case DISABLE -> "DISABLED";
            case DELETE -> "DELETED";
            case UPDATE -> {
                String snapshotJson =
                        GovernanceRequestStatus.PENDING.name()
                                .equals(request.getStatus())
                                ? request.getSubmittedSnapshotJson()
                                : request.getDraftSnapshotJson();
                String snapshotStatus = effectiveStatusFromSnapshot(
                        snapshotJson);
                if (snapshotStatus != null) {
                    yield snapshotStatus;
                }
                GovernedResource current = findResource(
                        request.getResourceType(), request.getResourceId());
                yield current == null
                        || current.getEffectiveStatus() == null
                        ? "ACTIVE" : current.getEffectiveStatus();
            }
        };
    }

    /**
     * 兼容业务快照中以数值或文本保存的启停标记。
     *
     * @param snapshotJson 资源配置的快照文本
     * @return 统一治理状态，未识别时为 null
     */
    private String effectiveStatusFromSnapshot(String snapshotJson) {
        if (snapshotJson == null || snapshotJson.isBlank()) {
            return null;
        }
        Object status = CanonicalJson.readMap(snapshotJson).get("status");
        if (status instanceof Number number) {
            return number.intValue() == 0 ? "DISABLED" : "ACTIVE";
        }
        if (status == null) {
            return null;
        }
        String text = String.valueOf(status).trim()
                .toUpperCase(Locale.ROOT);
        return switch (text) {
            case "0", "FALSE", "DISABLED", "OFFLINE" -> "DISABLED";
            case "1", "TRUE", "ACTIVE", "ENABLED", "PUBLISHED" ->
                    "ACTIVE";
            default -> null;
        };
    }

    /**
     * 待审时选择冻结的提交快照，其他阶段使用草稿，再统一整理。
     *
     * @param request 当前审批申请
     * @return 供审批比对和应用的配置快照
     */
    private ResourceSnapshot requestSnapshot(
            GovernanceApprovalRequest request) {
        String snapshotJson =
                GovernanceRequestStatus.PENDING.name()
                        .equals(request.getStatus())
                        ? request.getSubmittedSnapshotJson()
                        : request.getDraftSnapshotJson();
        return normalize(request, snapshotJson);
    }

    /**
     * 检查再次保存是否会改变草稿、凭据或变更说明。
     *
     * @param request 当前审批申请
     * @param snapshot 本次操作的资源快照
     * @param summary 本次提交的变更说明
     * @return 三者均相同时为 true
     */
    private boolean unchangedDraft(GovernanceApprovalRequest request, ResourceSnapshot snapshot, String summary) {
        return Objects.equals(request.getChangeSummary(), summary)
                && Objects.equals(request.getSecretDigest(), snapshot.secretDigest())
                && CanonicalJson.sameDocument(request.getDraftSnapshotJson(), snapshot.snapshotJson());
    }

    /**
     * 阻止向目标业务版本提交配置和状态均无变化的申请。
     *
     * @param request 当前审批申请
     * @param candidate 待提交的候选快照
     * @param resource 受治理的资源记录
     */
    private void requireProductionChange(GovernanceApprovalRequest request, ResourceSnapshot candidate, GovernedResource resource) {
        if (!"SET_LATEST".equals(request.getPublishMode()) && matchesProduction(request, candidate, resource)) throw noProductionChange();
    }

    /** 旧恢复单只记录来源修订，仅在它仍是业务版本头时继续审批。 */
    private Long expectedOverwriteSnapshot(GovernanceApprovalRequest request) {
        if ("REUSE".equals(request.getRestoreMode()) && request.getExpectedTargetSnapshotId() == null)
            return request.getSourceVersionId();
        return request.getExpectedTargetSnapshotId();
    }

    private void requireExistingLatest(GovernedResource resource) {
        if (resource == null || !ResourceVersionLines.canPublishIndependent(resource.getResourceType())
                || resource.getEffectiveVersionId() == null || !ResourceVersionLines.published(findVersion(resource.getEffectiveVersionId())))
            throw new IllegalArgumentException("没有可保留的生产最新版，请勾选设为最新版");
    }

    /** 只在送审事务中确定目标。业务版本锚点不可代替用户看到的当前修订。 */
    private void selectPublishTarget(GovernanceApprovalRequest request, GovernanceSubmitRequest submit, GovernedResource resource) {
        boolean detail = Set.of("MODEL", "EXPERIMENT").contains(request.getResourceType());
        if (!ResourceVersionLines.canPublishIndependent(request.getResourceType())
                || !Set.of("UPDATE", "RESTORE").contains(request.getAction()) || resource == null
                || resource.getEffectiveVersionId() == null || "DELETED".equals(resource.getEffectiveStatus())
                || "REUSE".equals(request.getRestoreMode())
                || "NEW_FIXED".equals(request.getPublishMode()) && !"RESTORE".equals(request.getAction())
                || !detail && "OVERWRITE".equals(request.getPublishMode())
                || !hasText(submit.getExpectedSnapshotDigest()))
            throw new IllegalArgumentException("仅已发布资源的可编辑配置草稿可选择发布方式");
        if (detail && "OVERWRITE".equals(submit.getPublishMode())) {
            var head = versionHead(request.getResourceType(), request.getResourceId(), submit.getTargetVersionId());
            if (!ResourceVersionLines.published(head) || !head.getId().equals(submit.getExpectedTargetSnapshotId()))
                throw new GovernanceStateException("VERSION_TARGET_CHANGED", "覆盖目标已变化，请重新选择版本");
            request.setBaseVersionId(head.getId());
            request.setBaseVersionNo(head.getDisplayVersion());
        } else if (("NEW".equals(submit.getPublishMode()) || "NEW_FIXED".equals(submit.getPublishMode()))
                && submit.getTargetVersionId() == null && submit.getExpectedTargetSnapshotId() == null) {
            if ("NEW_FIXED".equals(submit.getPublishMode())) requireExistingLatest(resource);
            request.setBaseVersionId(resource.getEffectiveVersionId());
            request.setBaseVersionNo(resource.getEffectiveVersionNo());
        } else throw new IllegalArgumentException("发布方式或覆盖目标无效");
        request.setPublishMode(submit.getPublishMode());
        request.setTargetVersionId(submit.getTargetVersionId());
        request.setExpectedTargetSnapshotId(submit.getExpectedTargetSnapshotId());
    }

    /**
     * 构造申请内容未变化时的统一提示。
     *
     * @return 携带 GOVERNANCE_NO_CHANGES 的状态异常
     */
    private GovernanceStateException noProductionChange() {
        return new GovernanceStateException("GOVERNANCE_NO_CHANGES", "配置与目标生效版本一致，无需生成草稿或发布新版本");
    }

    /**
     * 依据发布策略选择当前生效、覆盖目标或复用版本的快照，再比较状态与实际配置。
     *
     * @param request 当前审批申请
     * @param candidate 待提交的候选快照
     * @param resource 受治理的资源记录
     * @return 已有目标且配置和状态相同时为 true
     */
    private boolean matchesProduction(GovernanceApprovalRequest request, ResourceSnapshot candidate, GovernedResource resource) {
        if (resource == null || resource.getEffectiveVersionId() == null || "CREATE".equals(request.getAction())) return false;
        Long baselineId = resource.getEffectiveVersionId();
        if ("OVERWRITE".equals(request.getPublishMode())) baselineId = request.getExpectedTargetSnapshotId();
        else if ("REUSE".equals(request.getRestoreMode())) {
            baselineId = versionHead(request.getResourceType(), request.getResourceId(), request.getSourceVersionId()).getId();
        }
        GovernedResourceVersion baseline = findVersion(baselineId);
        if (baseline == null || baseline.getSnapshotJson() == null) return false;
        String targetStatus = effectiveStatusFromSnapshot(candidate.snapshotJson());
        if (!"UPDATE".equals(request.getAction()) || targetStatus == null) targetStatus = requestedEffectiveStatus(request);
        return Objects.equals(baseline.getEffectiveStatus(), targetStatus)
                && ResourceSnapshot.sameConfiguration(request.getResourceType(), ResourceVersionLines.snapshot(baseline), candidate);
    }

    /**
     * 校验创建动作只能面向新资源或未发布工作区，其他动作要求已有生效版本。
     *
     * @param action 本次申请的生命周期动作
     * @param resourceId 业务资源主键
     * @param resource 受治理的资源记录
     */
    private void validateDraftTarget(GovernanceAction action,
                                     Long resourceId,
                                     GovernedResource resource) {
        if (action == GovernanceAction.CREATE) {
            if (resource != null && !isWorkspace(resource)) {
                throw new IllegalArgumentException("待创建资源已存在");
            }
            return;
        }
        if (resourceId == null || resource == null
                || resource.getEffectiveVersionId() == null) {
            throw new IllegalArgumentException(
                    "生命周期操作要求资源存在且已有生效版本");
        }
    }

    /**
     * 判断业务记录是否仅用于保存未发布的草稿。
     *
     * @param resource 受治理的资源记录
     * @return 状态为 DRAFT 且没有生效版本时为 true
     */
    private boolean isWorkspace(GovernedResource resource) {
        return resource != null && resource.getEffectiveVersionId() == null && "DRAFT".equals(resource.getEffectiveStatus());
    }

    /**
     * 检查候选配置中的保留编码，删除时跳过，内置函数更新须核实既有身份。
     *
     * @param request 当前审批申请
     * @param snapshot 本次操作的资源快照
     * @return 包含具体配置路径的编码问题列表
     */
    private List<ResourceCodeValidation.Issue> codeIssues(GovernanceApprovalRequest request, ResourceSnapshot snapshot) {
        // Deletion never introduces a new code. Other actions can apply a submitted snapshot.
        if ("DELETE".equals(request.getAction())) return List.of();
        boolean ownBuiltin = false;
        if (GovernanceResourceTypes.FUNCTION.equals(request.getResourceType()) && !"CREATE".equals(request.getAction())
                && request.getResourceId() != null && request.getResourceId() > 0) {
            Map<String, Object> draft = CanonicalJson.readMap(snapshot.snapshotJson());
            Object code = draft.get("funcCode");
            if (code instanceof String name && BuiltinFunctionCatalog.contains(name) && "GLOBAL".equals(draft.get("scope"))
                    && "0".equals(String.valueOf(draft.get("projectId")))) {
                ResourceSnapshot stored = requireAdapter(GovernanceResourceTypes.FUNCTION).loadEffective(request.getResourceId());
                Map<String, Object> original = CanonicalJson.readMap(stored.snapshotJson());
                ownBuiltin = name.equals(original.get("funcCode")) && "GLOBAL".equals(original.get("scope"))
                        && "0".equals(String.valueOf(original.get("projectId")));
            }
        }
        return ResourceCodeValidation.inspect(request.getResourceType(), snapshot, ownBuiltin);
    }

    /**
     * 模型文件内容、版本引用或恢复摘要变化时额外核验替换权限。
     *
     * @param request 当前审批申请
     * @param candidate 待提交的候选快照
     */
    private void requireModelFileChange(GovernanceApprovalRequest request, ResourceSnapshot candidate) {
        Long id = request.getResourceId();
        if (consoleResources == null || !"MODEL".equals(request.getResourceType()) || id == null || id <= 0
                || "CREATE".equals(request.getAction()) && isWorkspace(findResource("MODEL", id))) return;
        ResourceSnapshot effective = requireAdapter("MODEL").loadEffective(id);
        var next = CanonicalJson.readMap(candidate.snapshotJson());
        var previous = CanonicalJson.readMap(effective.snapshotJson());
        Object fileVersion = next.get("_modelContentVersionId");
        if (candidate.secretPayloadCiphertext() != null && !Objects.equals(candidate.secretDigest(), effective.secretDigest())
                || fileVersion != null && !Objects.equals(fileVersion, previous.get("_modelContentVersionId"))
                || "RESTORE".equals(request.getAction()) && !Objects.equals(next.get("modelDigest"), previous.get("modelDigest"))) {
            consoleResources.require("MODEL", id, "replace");
        }
    }

    /**
     * 在常规编辑中保存未生效资源，依赖必须满足正常发布要求。
     *
     * @param request 当前审批申请
     * @param snapshot 本次操作的资源快照
     * @param actor 当前操作人标识
     * @return 供审批比对和应用的配置快照
     */
    private ResourceSnapshot saveWorkspace(GovernanceApprovalRequest request, ResourceSnapshot snapshot, String actor) {
        return saveWorkspace(request, snapshot, actor, Set.of());
    }

    /**
     * 新增工作区先以非生效状态写入主记录，再按真实主键回读字段和凭据，保留申请期望的状态。
     *
     * @param request 当前审批申请
     * @param snapshot 本次操作的资源快照
     * @param actor 当前操作人标识
     * @param ruleDrafts 同一事务中可作为临时上游的规则草稿主键
     * @return 供审批比对和应用的配置快照
     */
    private ResourceSnapshot saveWorkspace(GovernanceApprovalRequest request, ResourceSnapshot snapshot, String actor, Set<Long> ruleDrafts) {
        requireModelFileChange(request, snapshot);
        ResourceCodeValidation.requireValid(codeIssues(request, snapshot));
        GovernedResourceAdapter adapter = requireAdapter(request.getResourceType());
        if (!"CREATE".equals(request.getAction()) || !adapter.supportsDraftWorkspace()) return snapshot;
        Long id = request.getResourceId();
        boolean create = id == null || id <= 0;
        GovernedResource resource = create ? null : findResource(request.getResourceType(), id);
        if (!create && !isWorkspace(resource)) return snapshot;
        checkDraftDependencies(request, snapshot, ruleDrafts);
        AppliedResource applied = adapter.apply(new ApprovalApplyContext(request.getId(), create ? null : id, 0,
                create ? "DRAFT_CREATE" : "DRAFT_UPDATE", snapshot, actor, null));
        if (create) {
            resource = new GovernedResource();
            resource.setResourceType(request.getResourceType());
            resource.setResourceId(requireAppliedResourceId(applied));
            resource.setProjectId("PROJECT".equals(request.getResourceType()) ? applied.resourceId() : request.getProjectId());
            resource.setEffectiveStatus("DRAFT");
            resource.setEffectiveVersionNo(0);
            insertResource(resource);
            request.setResourceId(applied.resourceId());
            if ("PROJECT".equals(request.getResourceType())) request.setProjectId(applied.resourceId());
            request.setActiveResourceKey(request.getResourceType() + ":" + applied.resourceId());
        }
        ResourceSnapshot stored = adapter.loadEffective(applied.resourceId());
        Map<String, Object> saved = CanonicalJson.readMap(stored.snapshotJson());
        Map<String, Object> submitted = CanonicalJson.readMap(snapshot.snapshotJson());
        // status=0 isolates the workspace projection; the approval must still show the requested configuration.
        if (submitted.containsKey("status")) saved.put("status", submitted.get("status"));
        return ConnectionRequirements.inherit(request.getResourceType(), snapshot.snapshotJson(),
                new ResourceSnapshot(CanonicalJson.write(saved), snapshot.effectiveStatus(),
                        stored.secretPayloadCiphertext(), stored.secretDigest()));
    }

    /**
     * 按普通草稿规则检查上游是否已发布。
     *
     * @param request 当前审批申请
     * @param snapshot 本次操作的资源快照
     * @return 依赖报告，停用、删除或缺少依赖服务时为空
     */
    private GovernancePreflightReport checkDraftDependencies(GovernanceApprovalRequest request, ResourceSnapshot snapshot) {
        return checkDraftDependencies(request, snapshot, Set.of());
    }

    /**
     * 校验草稿依赖，迁移中的实验只容许指定同批规则暂时缺少可用版本。
     *
     * @param request 当前审批申请
     * @param snapshot 本次操作的资源快照
     * @param ruleDrafts 同一事务中可作为临时上游的规则草稿主键
     * @return 本轮依赖报告，无需检查时为 null
     */
    private GovernancePreflightReport checkDraftDependencies(GovernanceApprovalRequest request, ResourceSnapshot snapshot, Set<Long> ruleDrafts) {
        if (dependencyService == null || Set.of("DELETE", "DISABLE").contains(request.getAction())) return null;
        GovernancePreflightReport report = dependencyService.preflight(request.getResourceType(), request.getResourceId(),
                BusinessReferencePolicy.check(requireAdapter(request.getResourceType()).collectDependencies(snapshot)), List.of());
        boolean onlyPendingRules = !ruleDrafts.isEmpty() && !report.errors().isEmpty() && report.errors().stream().allMatch(error ->
                "RULE".equals(error.resourceType()) && error.resourceId() != null && ruleDrafts.contains(error.resourceId())
                        && Set.of("DEPENDENCY_MISSING", "DEPENDENCY_INACTIVE", "DEPENDENCY_VERSION_MISSING").contains(error.code()));
        if (!report.valid() && !onlyPendingRules) throw new GovernanceStateException("GOVERNANCE_DEPENDENCY_NOT_PUBLISHED", firstErrorMessage(report));
        return report;
    }

    /**
     * 清除草稿旧预检报告和依赖摘要，调用方随后持久化申请。
     *
     * @param request 当前审批申请
     */
    private void invalidateDraftPreflight(GovernanceApprovalRequest request) {
        request.setValidationReportJson(null);
        request.setDependencyDigest(null);
    }

    /**
     * 按常规依赖校验结果刷新草稿的上游明细。
     *
     * @param request 当前审批申请
     * @param snapshot 本次操作的资源快照
     */
    private void saveDraftDependencies(GovernanceApprovalRequest request, ResourceSnapshot snapshot) {
        saveDraftDependencies(request, snapshot, Set.of());
    }

    /**
     * 先检查含同批规则的草稿依赖，再保存尚未绑定生效版本的明细。
     *
     * @param request 当前审批申请
     * @param snapshot 本次操作的资源快照
     * @param ruleDrafts 同一事务中可作为临时上游的规则草稿主键
     */
    private void saveDraftDependencies(GovernanceApprovalRequest request, ResourceSnapshot snapshot, Set<Long> ruleDrafts) {
        GovernancePreflightReport report = checkDraftDependencies(request, snapshot, ruleDrafts);
        if (report != null) persistDependencies(request, report, null);
    }

    /**
     * 读取治理资源当前使用的业务版本号。
     *
     * @param resource 受治理的资源记录
     * @return 生效版本号，未设置时为零
     */
    private int defaultVersionNo(GovernedResource resource) {
        return resource.getEffectiveVersionNo() == null
                ? 0 : resource.getEffectiveVersionNo();
    }

    /**
     * 校验资源适配器返回了可登记的真实业务主键。
     *
     * @param applied 主记录的实际写入结果
     * @return 落库后的业务资源 ID
     */
    private Long requireAppliedResourceId(AppliedResource applied) {
        if (applied == null || applied.resourceId() == null) {
            throw new GovernanceStateException(
                    "GOVERNANCE_APPLY_FAILED",
                    "适配器没有返回业务资源 ID");
        }
        return applied.resourceId();
    }

    /**
     * 序列化预检结论及其证据，供申请和审批事件留存。
     *
     * @param report 包含依赖及校验结论的预检报告
     * @return 含问题、已解析依赖和摘要的 JSON
     */
    private String reportJson(GovernancePreflightReport report) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("valid", report.valid());
        value.put("errors", report.errors());
        value.put("warnings", report.warnings());
        value.put("dependencies", report.dependencies());
        value.put("dependencyDigest", report.dependencyDigest());
        return JSON.toJSONString(value);
    }

    /**
     * 为提交失败或审批冲突选取最先出现的阻断原因。
     *
     * @param report 包含依赖及校验结论的预检报告
     * @return 首条错误文本或依赖预检失败提示
     */
    private String firstErrorMessage(GovernancePreflightReport report) {
        return report.errors().isEmpty()
                ? "依赖预检未通过"
                : report.errors().get(0).message();
    }

    /**
     * 在修改申请前确认其仍处于指定状态。
     *
     * @param request 当前审批申请
     * @param expected 本操作要求的前置状态
     */
    private void requireStatus(GovernanceApprovalRequest request,
                               GovernanceRequestStatus expected) {
        if (!expected.name().equals(request.getStatus())) {
            throw stateConflict(request, "执行此操作");
        }
    }

    /**
     * 根据审批状态机校验当前状态能否进入指定目标。
     *
     * @param request 当前审批申请
     * @param target 申请即将进入的状态
     */
    private void requireTransition(GovernanceApprovalRequest request,
                                   GovernanceRequestStatus target) {
        GovernanceRequestStatus current;
        try {
            current = GovernanceRequestStatus.valueOf(request.getStatus());
        } catch (RuntimeException e) {
            throw new GovernanceStateException(
                    "APPROVAL_STATE_CONFLICT", "审批申请状态无效");
        }
        if (!current.canTransitionTo(target)) {
            throw stateConflict(request, "变更为 " + target.name());
        }
    }

    /**
     * 为不允许的状态操作生成含当前状态的错误。
     *
     * @param request 当前审批申请
     * @param action 被阻止的动作说明
     * @return 审批状态冲突异常
     */
    private GovernanceStateException stateConflict(
            GovernanceApprovalRequest request, String action) {
        return new GovernanceStateException(
                "APPROVAL_STATE_CONFLICT",
                "审批申请当前状态为 " + request.getStatus()
                        + "，不能" + action);
    }

    /**
     * 确认操作人标识存在后再写入申请或审计记录。
     *
     * @param actor 当前操作人标识
     * @return 原始非空操作人标识
     */
    private String requireActor(String actor) {
        if (actor == null || actor.isBlank()) {
            throw new GovernanceStateException(
                    "APPROVAL_OPERATOR_REQUIRED", "操作人不能为空");
        }
        return actor;
    }

    /**
     * 限定本人修改、提交和撤回申请，兼容操作人历史名称。
     *
     * @param request 当前审批申请
     * @param actor 当前操作人标识
     */
    private void requireApplicant(GovernanceApprovalRequest request,
                                  String actor) {
        String operator = requireActor(actor);
        if (!ownsRequest(operator, request.getApplicant())) {
            String requestReference = request.getRequestNo() == null
                    || request.getRequestNo().isBlank()
                    ? "#" + request.getId()
                    : request.getRequestNo();
            throw new GovernanceStateException(
                    "GOVERNANCE_DRAFT_OWNED_BY_ANOTHER",
                    "审批申请 " + requestReference + " 由用户 "
                            + request.getApplicant()
                            + " 创建，请由申请人本人修改、提交或撤回");
        }
    }

    /**
     * 为尚无主键的新资源生成活动申请唯一键。项目规则绑定使用两个真实 ID，其他类型按指定业务字段计算摘要。
     *
     * @param resourceType 治理资源类型
     * @param projectId 所属项目主键
     * @param snapshot 本次操作的资源快照
     * @return 创建申请去重键
     */
    private String createActiveResourceKey(
            String resourceType,
            Long projectId,
            ResourceSnapshot snapshot) {
        Map<String, Object> value =
                CanonicalJson.readMap(snapshot.snapshotJson());
        if (GovernanceResourceTypes.RULE_PROJECT_BINDING.equals(
                resourceType)) {
            Long definitionId = requirePositiveId(
                    value.get("definitionId"), "全局规则 ID");
            Long bindingProjectId = requirePositiveId(
                    value.get("projectId"), "项目 ID");
            return resourceType + ":CREATE:"
                    + definitionId + ":" + bindingProjectId;
        }
        Map<String, Object> identity = new LinkedHashMap<>();
        switch (resourceType) {
            case GovernanceResourceTypes.VARIABLE ->
                    addScopedIdentity(identity, value, projectId,
                            "varCode");
            case GovernanceResourceTypes.DATA_OBJECT ->
                    addScopedIdentity(identity, value, projectId,
                            "objectCode");
            case GovernanceResourceTypes.EXTERNAL_DATASOURCE,
                 GovernanceResourceTypes.DATABASE,
                 GovernanceResourceTypes.SFTP ->
                    addScopedIdentity(identity, value, projectId,
                            "datasourceCode");
            case GovernanceResourceTypes.FUNCTION ->
                    addScopedIdentity(identity, value, projectId,
                            "funcCode");
            case GovernanceResourceTypes.LIST_LIBRARY ->
                    addScopedIdentity(identity, value, projectId,
                            "listCode");
            case GovernanceResourceTypes.FIELD_VALIDATION ->
                    addScopedIdentity(identity, value, projectId,
                            "validationCode");
            case GovernanceResourceTypes.BILLING_POLICY -> {
                addIdentity(identity, "kind", value.get("kind"));
                addIdentity(identity, "code", value.get("code"));
            }
            case GovernanceResourceTypes.BILLING_CONFIG ->
                    addScopedIdentity(identity, value, projectId,
                            "billingCode");
            case GovernanceResourceTypes.EXTERNAL_API -> {
                addIdentity(identity, "datasourceId",
                        value.get("datasourceId"));
                addIdentity(identity, "apiCode", value.get("apiCode"));
            }
            case GovernanceResourceTypes.MODEL ->
                    addIdentity(identity, "modelCode",
                            value.get("modelCode"));
            case GovernanceResourceTypes.RULE ->
                    addIdentity(identity, "ruleCode",
                            value.get("ruleCode"));
            case GovernanceResourceTypes.EXPERIMENT ->
                    addIdentity(identity, "experimentCode",
                            value.get("experimentCode"));
            case GovernanceResourceTypes.PROJECT ->
                    addIdentity(identity, "projectCode",
                            value.get("projectCode"));
            default -> identity.put(
                    "snapshotDigest",
                    Sha256Digests.text(snapshot.snapshotJson()));
        }
        return resourceType + ":CREATE:"
                + Sha256Digests.text(CanonicalJson.write(identity));
    }

    /**
     * 将作用范围、项目和编码加入创建草稿的去重输入。
     *
     * @param identity 收集新建申请去重字段的映射
     * @param snapshot 本次操作的资源快照
     * @param projectId 所属项目主键
     * @param codeField 当前类型的编码字段名
     */
    private void addScopedIdentity(Map<String, Object> identity,
                                   Map<String, Object> snapshot,
                                   Long projectId,
                                   String codeField) {
        Object snapshotProjectId = snapshot.get("projectId");
        addIdentity(identity, "scope",
                firstNotBlank(stringValue(snapshot.get("scope")),
                        "PROJECT"));
        addIdentity(identity, "projectId",
                snapshotProjectId == null ? projectId : snapshotProjectId);
        addIdentity(identity, codeField, snapshot.get(codeField));
    }

    /**
     * 将单项值裁剪并转小写后仅用于活动申请去重。
     *
     * @param identity 收集新建申请去重字段的映射
     * @param key 配置字段名
     * @param value 业务身份字段的原始值
     */
    private void addIdentity(Map<String, Object> identity,
                             String key,
                             Object value) {
        identity.put(key, stringValue(value).trim()
                .toLowerCase(Locale.ROOT));
    }

    /**
     * 从规则绑定申请中读取必要的正数主键。
     *
     * @param value 待检查的字段值
     * @param label 错误提示中的字段名
     * @return 校验后的长整型主键
     */
    private Long requirePositiveId(Object value, String label) {
        try {
            Long id = value instanceof Number number
                    ? number.longValue()
                    : Long.valueOf(String.valueOf(value));
            if (id > 0) {
                return id;
            }
        } catch (RuntimeException invalid) {
            // Fall through to the stable validation error below.
        }
        throw new IllegalArgumentException(label + "必须是大于零的数值 ID");
    }

    /**
     * 提取创建申请的身份文本，统一缺失值。
     *
     * @param value 待检查的字段值
     * @return 文本表示，null 转为空串
     */
    private String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * 校验资源类型非空并统一成注册表使用的大写形式。
     *
     * @param resourceType 治理资源类型
     * @return 规范化的资源类型码
     */
    private String normalizeType(String resourceType) {
        if (resourceType == null || resourceType.isBlank()) {
            throw new IllegalArgumentException("资源类型不能为空");
        }
        return resourceType.trim().toUpperCase(Locale.ROOT);
    }

    /**
     * 将输入动作解析为治理枚举，拒绝空白及不支持的动作。
     *
     * @param action 本次申请的生命周期动作
     * @return 校验后的治理动作
     */
    private GovernanceAction normalizeAction(String action) {
        if (action == null || action.isBlank()) {
            throw new IllegalArgumentException("生命周期动作不能为空");
        }
        try {
            return GovernanceAction.valueOf(
                    action.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "不支持的生命周期动作: " + action);
        }
    }

    /**
     * 用当前时间与随机后缀生成审批单号。
     *
     * @return 带 GOV 前缀的申请编号
     */
    private String newRequestNo() {
        return "GOV-"
                + LocalDateTime.now().format(
                DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
                + "-" + UUID.randomUUID().toString()
                .substring(0, 8).toUpperCase(Locale.ROOT);
    }

    /**
     * 比较可能缺失的版本 ID 或摘要。
     *
     * @param left 基准值
     * @param right 待核对值
     * @return 两者相等或均为空时为 true
     */
    private boolean safeEquals(Object left, Object right) {
        return left == null ? right == null : left.equals(right);
    }

    /**
     * 为快照及凭据选择首个非空白内容。
     *
     * @param preferred 优先使用的内容
     * @param fallback 未提供值时使用的默认值
     * @return 首选原值或备用值
     */
    private String firstNotBlank(String preferred,
                                 String fallback) {
        return preferred == null || preferred.isBlank()
                ? fallback : preferred;
    }

    /**
     * 判断查询或审批属性是否提供了有效文本。
     *
     * @param value 待检查的字段值
     * @return 非空且非空白时为 true
     */
    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * 统一审批中的业务状态冲突，携带稳定错误码，供控制台区分草稿过期、身份冲突和不允许的流转。
     */
    public static class GovernanceStateException
            extends IllegalStateException {
        private final String code;

        /**
         * 保留审批状态冲突的稳定错误编码及可读提示。
         *
         * @param code 问题编码
         * @param message 问题说明
         */
        public GovernanceStateException(String code, String message) {
            super(message);
            this.code = code;
        }

        /**
         * 读取审批异常的稳定分类。
         *
         * @return 可供调用方识别的错误编码
         */
        public String getCode() {
            return code;
        }
    }
}
