package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.hengshucredit.rule.model.dto.RuleLifecycleActionRequest;
import com.hengshucredit.rule.model.dto.RulePreflightReport;
import com.hengshucredit.rule.model.dto.RulePushMessage;
import com.hengshucredit.rule.model.dto.RuleValidationIssue;
import com.hengshucredit.rule.model.dto.RuleDraftSaveRequest;
import com.hengshucredit.rule.model.dto.RuleDraftSaveResponse;
import com.hengshucredit.rule.model.dto.RuleDraftSourceRequest;
import com.hengshucredit.rule.model.entity.DecisionArtifact;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import com.hengshucredit.rule.model.entity.RuleDefinitionVersion;
import com.hengshucredit.rule.model.entity.RuleLifecycleEvent;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.model.entity.RulePublishOutbox;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.model.enums.RuleRevisionState;
import com.hengshucredit.rule.model.enums.RuleDraftSourceType;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.DecisionArtifactService;
import com.hengshucredit.rule.server.artifact.PublishedRuleFieldSnapshotResolver;
import com.hengshucredit.rule.server.artifact.RulePreflightValidationService;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.common.RuleGovernanceException;
import com.hengshucredit.rule.server.governance.GovernanceResourceBootstrapService;
import com.hengshucredit.rule.server.governance.GovernanceResourceTypes;
import com.hengshucredit.rule.server.mapper.RuleDefinitionVersionMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionMapper;
import com.hengshucredit.rule.server.mapper.RuleLifecycleEventMapper;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import com.hengshucredit.rule.server.mapper.RulePublishOutboxMapper;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import com.hengshucredit.rule.server.publish.RulePushService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.context.annotation.Lazy;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Objects;
import java.util.stream.Collectors;

/** 管理规则从草稿到下线的状态变化。送审核验配置与依赖，审批生成制品，发布才更新线上绑定并登记推送。 */
@Service
public class RuleLifecycleService {
    @Resource
    private RuleScriptPreparationService scriptPreparationService;
    @Resource
    private RuleRevisionMapper revisionMapper;
    @Resource
    private RuleDefinitionMapper definitionMapper;
    @Resource
    private RuleLifecycleEventMapper eventMapper;
    @Resource
    private RulePublishedMapper publishedMapper;
    @Resource
    private RulePublishOutboxMapper outboxMapper;
    @Resource
    private RulePushService pushService;
    @Resource
    private RuleDefinitionVersionMapper versionMapper;
    @Resource
    private RuleVersionBindingService versionBindingService;
    @Resource private RuleRegressionEvidenceService regressionEvidence;
    @Resource private PublishedRuleFieldSnapshotResolver publishedFields;
    @Resource private RulePublicationValidator publicationValidator;
    @Resource private RuleReferenceNamespaceGuard referenceNamespaceGuard;
    @Resource
    private RuleDefinitionService definitionService;
    @Resource
    private RuleProjectService projectService;
    @Resource
    private RulePreflightValidationService preflightService;
    @Resource
    private DecisionArtifactService artifactService;
    @Resource
    private ConsoleOperatorResolver operatorResolver;
    @Resource
    @Lazy
    private RuleDraftService ruleDraftService;
    @Resource
    @Lazy
    private GovernanceResourceBootstrapService
            governanceBootstrapService;

    /**
     * 不指定基准修订，按规则当前工作区进入新建草稿流程。
     *
     * @param definitionId 规则定义主键
     * @return 可供后续编辑的修订
     */
    @Transactional
    public RuleRevision ensureDraft(Long definitionId) {
        return createDraft(definitionId, null);
    }

    /**
     * 仅读取指定来源并复制内存快照，供纯编译或显式新增保存使用。
     *
     * @param definitionId 规则定义主键
     * @param sourceType 设计器选择的修订或版本快照来源
     * @param sourceId 与来源类别对应的修订或快照主键
     * @return 尚未写入数据库的候选草稿
     */
    public RuleRevision prepareDesignerDraft(Long definitionId, RuleDraftSourceType sourceType, Long sourceId) {
        RuleDefinition definition = loadDefinition(definitionId);
        if (definition == null) {
            throw governance(400, "DEFINITION_NOT_FOUND", "规则定义不存在");
        }
        if ((sourceType == null) != (sourceId == null)) {
            throw governance(400, "SOURCE_NOT_FOUND", "来源类型和来源 ID 必须同时提供");
        }
        RuleRevision draft = new RuleRevision();
        draft.setDefinitionId(definitionId);
        draft.setState(RuleRevisionState.DRAFT.name());
        draft.setLockVersion(0);
        draft.setSourceType(sourceType == null ? null : sourceType.name());
        draft.setSourceId(sourceId);
        if (sourceType == RuleDraftSourceType.REVISION) {
            copyRevisionSource(definitionId, sourceId, draft);
        } else if (sourceType == RuleDraftSourceType.VERSION) {
            copyVersionSource(definitionId, sourceId, draft);
        } else {
            RuleDefinitionContent content = loadContent(definitionId);
            requireLocalWorkspace(definition, content);
            if (content != null) {
                draft.setModelJson(content.getModelJson());
                draft.setOpenApiConfigJson(content.getOpenApiConfigJson());
            }
        }
        requireLocalNamespace(definition, draft);
        return draft;
    }

    /**
     * 为准备好的画布分配修订信息并保存独立设计器草稿。
     *
     * @param draft 拟写入或校验的草稿修订
     */
    void insertDesignerDraft(RuleRevision draft) {
        draft.setRevisionNo(nextRevisionNo(draft.getDefinitionId()));
        draft.setCreateBy(actor());
        draft.setCreateTime(LocalDateTime.now());
        draft.setUpdateBy(actor());
        draft.setUpdateTime(LocalDateTime.now());
        insertRevision(draft);
    }

    /**
     * 记录新建或覆盖草稿事件，保留编辑来源和派生关系。
     *
     * @param revision 操作所针对的规则修订
     * @param mode NEW 表示新建，覆盖时记录原草稿的变更
     */
    void recordDesignerSave(RuleRevision revision, String mode) {
        RuleLifecycleEvent saved = event(revision,
                "NEW".equals(mode) ? "CREATE_DRAFT" : "OVERWRITE_DRAFT",
                "NEW".equals(mode) ? null : "DRAFT", "DRAFT", null);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("sourceType", revision.getSourceType());
        details.put("sourceId", revision.getSourceId());
        details.put("baseRevisionId", revision.getBaseRevisionId());
        details.put("lockVersion", revision.getLockVersion());
        saved.setDetailsJson(JSON.toJSONString(details));
        insertEvent(saved);
    }

    /**
     * 按定义、草稿身份和乐观锁版本删除指定修订，必要时清理已无来源的设计器内容。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @param lockVersion 删除前最后读取的锁版本
     */
    @Transactional
    public void deleteDraft(Long definitionId, Long revisionId, Integer lockVersion) {
        if (lockVersion == null || lockVersion < 0) {
            throw governance(400, "DRAFT_SAVE_CONTRACT_INVALID", "删除草稿必须提供锁版本");
        }
        if (lockDefinition(definitionId) == null) {
            throw governance(400, "DEFINITION_NOT_FOUND", "规则定义不存在");
        }
        RuleRevision draft = requireEditableDraft(definitionId, revisionId);
        if (!lockVersion.equals(draft.getLockVersion())
                || !compareAndSetState(draft, RuleRevisionState.DRAFT.name(), RuleRevisionState.DELETED.name())) {
            throw governance(409, "DRAFT_LOCK_CONFLICT", "草稿已修改或提交，请刷新后重试");
        }
        draft.setState(RuleRevisionState.DELETED.name());
        insertEvent(event(draft, "DELETE_DRAFT", "DRAFT", "DELETED", null));
        clearDesignerProjectionIfUnused(definitionId);
    }

    /**
     * 根据当前设计或选定基准创建新修订，检查来源归属并登记生命周期事件。
     *
     * @param definitionId 规则定义主键
     * @param baseRevisionId 作为本次修订基础的来源主键
     * @return 新增的规则草稿
     */
    @Transactional
    public RuleRevision createDraft(Long definitionId, Long baseRevisionId) {
        RuleDefinition definition = lockDefinition(definitionId);
        if (definition == null) {
            throw new IllegalArgumentException("规则定义不存在");
        }
        if (baseRevisionId == null) requireLocalWorkspace(definition, loadContent(definitionId));
        else {
            RuleRevision explicitBase = loadRevision(baseRevisionId);
            validateDraftBase(definitionId, baseRevisionId, explicitBase);
            requireLocalNamespace(definition, explicitBase);
        }
        ensureGovernanceBaseline(definitionId);
        RuleDefinitionContent content = loadContent(definitionId);
        RuleRevision base = baseRevisionId == null
                ? findLatestRevision(definitionId, RuleRevisionState.APPROVED)
                : loadRevision(baseRevisionId);
        if (baseRevisionId == null && base == null) {
            base = findPublishedRevision(definitionId);
        }
        if (baseRevisionId != null) {
            validateDraftBase(definitionId, baseRevisionId, base);
        }
        RuleRevision draft = new RuleRevision();
        draft.setDefinitionId(definitionId);
        draft.setRevisionNo(nextRevisionNo(definitionId));
        draft.setState(RuleRevisionState.DRAFT.name());
        draft.setBaseRevisionId(base == null ? null : base.getId());
        draft.setBaseArtifactId(base == null ? null : base.getArtifactId());
        draft.setModelJson(base != null ? base.getModelJson() : content == null ? "{}" : content.getModelJson());
        draft.setCompiledScript(base != null ? base.getCompiledScript()
                : content == null ? null : content.getCompiledScript());
        draft.setCompiledType(base != null ? base.getCompiledType()
                : content == null ? null : content.getCompiledType());
        draft.setOpenApiConfigJson(base != null ? base.getOpenApiConfigJson()
                : content == null ? null : content.getOpenApiConfigJson());
        draft.setInputSchemaJson(base == null ? null : base.getInputSchemaJson());
        draft.setOutputSchemaJson(base == null ? null : base.getOutputSchemaJson());
        draft.setLockVersion(0);
        requireLocalNamespace(definition, draft);
        draft.setCreateBy(actor());
        draft.setCreateTime(LocalDateTime.now());
        draft.setUpdateBy(actor());
        draft.setUpdateTime(LocalDateTime.now());
        try {
            insertRevision(draft);
        } catch (DuplicateKeyException conflict) {
            throw governance(409, "DRAFT_LOCK_CONFLICT", "修订编号冲突，请重试创建");
        }
        RuleLifecycleEvent created =
                event(draft, "CREATE_DRAFT", null, "DRAFT", null);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("baseRevisionId", draft.getBaseRevisionId());
        created.setDetailsJson(JSON.toJSONString(details));
        insertEvent(created);
        return draft;
    }

    /**
     * 校验页面模型非空并按来源暂存，显式来源和工作区来源分别处理。
     *
     * @param definitionId 规则定义主键
     * @param request 当前画布、可选编辑来源和开放接口配置
     * @return 暂存后的新修订与编译信息
     */
    @Transactional
    public RuleDraftSaveResponse saveTemporaryDraft(Long definitionId, RuleDraftSourceRequest request) {
        if (request == null || request.getModelJson() == null || request.getModelJson().isBlank()) {
            throw governance(400, "DRAFT_SAVE_CONTRACT_INVALID", "暂存必须提供当前设计内容");
        }
        if (request.getSourceType() != null) return createDraftFromSource(definitionId, request);
        if (request.getSourceId() != null) throw governance(400, "SOURCE_NOT_FOUND", "暂存来源类型缺失");
        if (lockDefinition(definitionId) == null) throw governance(400, "DEFINITION_NOT_FOUND", "规则定义不存在");
        RuleRevision draft = createDraft(definitionId, null);
        RuleDraftSaveRequest saveRequest = new RuleDraftSaveRequest();
        saveRequest.setDefinitionId(definitionId);
        saveRequest.setRevisionId(draft.getId());
        saveRequest.setLockVersion(draft.getLockVersion());
        saveRequest.setModelJson(request.getModelJson());
        saveRequest.setOpenApiConfigJson(request.getOpenApiConfigJson());
        saveRequest.setUpdateOpenApiConfig(request.getUpdateOpenApiConfig());
        return saveDraft(saveRequest);
    }

    /**
     * 仅当既无未删除修订也无任何发布快照时清除工作区，避免重新打开已删除内容。
     *
     * @param definitionId 规则定义主键
     */
    protected void clearDesignerProjectionIfUnused(Long definitionId) {
        if (revisionMapper.selectCount(new LambdaQueryWrapper<RuleRevision>()
                .eq(RuleRevision::getDefinitionId, definitionId).ne(RuleRevision::getState, "DELETED")) == 0
                && versionMapper.selectCount(new LambdaQueryWrapper<RuleDefinitionVersion>()
                .eq(RuleDefinitionVersion::getDefinitionId, definitionId)) == 0) {
            ruleDraftService.clearDesignerProjection(definitionId);
        }
    }

    /**
     * 按来源类型读取指定修订或发布快照，复制后走完整草稿保存流程。
     *
     * @param definitionId 规则定义主键
     * @param request 来源类型、主键及可选的当前画布副本
     * @return 从来源派生的可编辑修订与校验反馈
     */
    @Transactional
    public RuleDraftSaveResponse createDraftFromSource(
            Long definitionId, RuleDraftSourceRequest request) {
        RuleDefinition definition = lockDefinition(definitionId);
        if (definition == null) {
            throw governance(400, "DEFINITION_NOT_FOUND", "规则定义不存在");
        }
        if (request == null || request.getSourceType() == null
                || request.getSourceId() == null) {
            throw governance(400, "SOURCE_NOT_FOUND", "来源不存在或不属于当前规则");
        }
        validateSourceTransientState(definitionId, request);

        RuleRevision draft = new RuleRevision();
        draft.setDefinitionId(definitionId);
        draft.setState(RuleRevisionState.DRAFT.name());
        draft.setLockVersion(0);
        draft.setSourceType(request.getSourceType().name());
        draft.setSourceId(request.getSourceId());
        draft.setCreateBy(actor());
        draft.setCreateTime(LocalDateTime.now());
        draft.setUpdateBy(actor());
        draft.setUpdateTime(LocalDateTime.now());

        if (RuleDraftSourceType.REVISION == request.getSourceType()) {
            copyRevisionSource(definitionId, request.getSourceId(), draft);
        } else if (RuleDraftSourceType.VERSION == request.getSourceType()) {
            copyVersionSource(definitionId, request.getSourceId(), draft);
        } else {
            throw governance(400, "SOURCE_NOT_FOUND", "来源不存在或不属于当前规则");
        }

        if (request.getModelJson() != null) draft.setModelJson(request.getModelJson());
        requireLocalNamespace(definition, draft);
        ensureGovernanceBaseline(definitionId);
        draft.setRevisionNo(nextRevisionNo(definitionId));

        try {
            insertRevision(draft);
        } catch (DuplicateKeyException conflict) {
            throw governance(409, "DRAFT_LOCK_CONFLICT", "修订编号冲突，请重试创建");
        }

        RuleDraftSaveRequest saveRequest = new RuleDraftSaveRequest();
        saveRequest.setDefinitionId(definitionId);
        saveRequest.setRevisionId(draft.getId());
        saveRequest.setLockVersion(0);
        saveRequest.setModelJson(request.getModelJson() == null ? draft.getModelJson() : request.getModelJson());
        saveRequest.setOpenApiConfigJson(Boolean.TRUE.equals(request.getUpdateOpenApiConfig())
                ? request.getOpenApiConfigJson() : draft.getOpenApiConfigJson());
        saveRequest.setUpdateOpenApiConfig(true);
        RuleDraftSaveResponse response = saveDraft(saveRequest);

        RuleLifecycleEvent created = event(draft, "CREATE_DRAFT", null,
                RuleRevisionState.DRAFT.name(), null);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("sourceType", request.getSourceType().name());
        details.put("sourceId", request.getSourceId());
        details.put("baseRevisionId", draft.getBaseRevisionId());
        created.setDetailsJson(JSON.toJSONString(details));
        insertEvent(created);
        return response;
    }

    /**
     * 确认设计或依赖相对目标版本确有变化，完全一致时阻止重复创建与发布。
     *
     * @param draft 拟写入或校验的草稿修订
     * @param dependencyDigest 参与本次执行的依赖内容摘要
     * @param fieldDigest 输入和输出字段快照的摘要
     */
    void requirePublicationChange(RuleRevision draft, String dependencyDigest, String fieldDigest) {
        if (samePublication(draft, dependencyDigest, fieldDigest))
            throw governance(409, "GOVERNANCE_NO_CHANGES", "规则配置与目标生效版本一致，无需生成草稿或发布新版本");
    }

    /**
     * 按设计内容、依赖和字段结构核对目标生效版本。
     *
     * @param draft 拟写入或校验的草稿修订
     * @param dependencyDigest 参与本次执行的依赖内容摘要
     * @param fieldDigest 输入和输出字段快照的摘要
     * @return 未检测到发布差异时为 true
     */
    boolean samePublication(RuleRevision draft, String dependencyDigest, String fieldDigest) {
        return publicationDifferences(draft, dependencyDigest, fieldDigest).isEmpty();
    }

    /**
     * 比较草稿和拟替换版本，分别检查规则设计、依赖及字段变化。
     *
     * @param draft 拟写入或校验的草稿修订
     * @param dependencyDigest 参与本次执行的依赖内容摘要
     * @param fieldDigest 输入和输出字段快照的摘要
     * @return 可供审批核对的变更项，没有差异时列表为空
     */
    List<String> publicationDifferences(RuleRevision draft, String dependencyDigest, String fieldDigest) {
        RuleRevision production;
        if ("OVERWRITE".equals(draft.getPublishMode())) {
            var version = versionBindingService.resolveSnapshot(draft.getDefinitionId(), draft.getTargetVersionId());
            production = version.getRevisionId() == null ? null : loadRevision(version.getRevisionId());
        } else {
            production = findPublishedRevision(draft.getDefinitionId());
        }
        if (production == null || production.getModelJson() == null) return List.of("目标规则尚无已发布设计");
        var differences = new java.util.ArrayList<String>();
        if (!CanonicalJson.sameDocument(production.getModelJson(), draft.getModelJson())) differences.add("规则设计");
        if (!CanonicalJson.sameDocument(production.getOpenApiConfigJson(), draft.getOpenApiConfigJson())) differences.add("OpenAPI 配置");
        if (!Objects.equals(production.getCompiledScript(), draft.getCompiledScript())
                || !Objects.equals(production.getCompiledType(), draft.getCompiledType())) differences.add("编译脚本");
        if (!CanonicalJson.sameDocument(production.getInputSchemaJson(), draft.getInputSchemaJson())) differences.add("入参结构");
        if (!CanonicalJson.sameDocument(production.getOutputSchemaJson(), draft.getOutputSchemaJson())) differences.add("出参结构");
        if (!differences.isEmpty()) return differences;
        var frozen = regressionEvidence.currentStamp(draft.getDefinitionId(), production.getId());
        if (frozen == null || !Objects.equals(frozen.dependencyDigest(),dependencyDigest) || dependencyDigest == null)
            differences.add("依赖版本");
        var fields = publishedFields.resolve(draft.getDefinitionId(), "OVERWRITE".equals(draft.getPublishMode()) ? draft.getTargetVersionId() : null);
        if (!fields.getDiagnostics().isEmpty() || !RulePreflightValidationService.fieldDigest(fields).equals(fieldDigest))
            differences.add("发布字段契约");
        return differences;
    }

    /**
     * 核对草稿状态和预检结果后送审，写入冻结校验信息与状态事件。
     *
     * @param revisionId 规则修订主键
     * @param request 修订操作携带的意见及并发校验信息
     * @return 进入审核阶段的修订
     */
    @Transactional
    public RuleRevision submit(Long revisionId, RuleLifecycleActionRequest request) {
        RuleRevision revision = requireState(revisionId, RuleRevisionState.DRAFT);
        lockDefinition(revision.getDefinitionId());
        revision = requireState(revisionId, RuleRevisionState.DRAFT);
        if (request != null && ((request.getExpectedContentDigest() != null && !Objects.equals(request.getExpectedContentDigest(), revision.getContentDigest()))
                || (request.getExpectedLockVersion() != null && !Objects.equals(request.getExpectedLockVersion(), revision.getLockVersion()))))
            throw governance(409, "DRAFT_LOCK_CONFLICT", "规则草稿在预检后已变更，请重新核对");
        requireLocalNamespace(loadDefinition(revision.getDefinitionId()), revision);
        RuleRevision pending = findPendingRevision(revision.getDefinitionId());
        if (pending != null) {
            throw governance(409, "REVIEW_ALREADY_EXISTS", "规则已有待审批修订，请等待审批结束");
        }
        RulePreflightReport report = preflight(revisionId);
        assertPreflightValid(report);
        applyPreflight(revision, report);
        requirePublicationChange(revision, report.getDependencyDigest(), report.getFieldDigest());
        revision.setSubmitBy(actor());
        revision.setSubmitTime(LocalDateTime.now());
        return transition(revision, RuleRevisionState.DRAFT, RuleRevisionState.REVIEW,
                "SUBMIT", comment(request));
    }

    /**
     * 要求填写驳回原因，将审核中的修订标记为已驳回，再恢复生效内容的工作区投影。
     *
     * @param revisionId 规则修订主键
     * @param request 修订操作携带的意见及并发校验信息
     * @return 状态为 REJECTED 的原修订，不直接改写为草稿
     */
    @Transactional
    public RuleRevision returnToDraft(Long revisionId, RuleLifecycleActionRequest request) {
        String comment = comment(request);
        if (comment == null) {
            throw new IllegalArgumentException("驳回申请必须填写原因");
        }
        RuleRevision initial = loadRevision(revisionId);
        if (initial == null) throw new IllegalArgumentException("规则修订不存在");
        RuleDefinition definition = lockDefinition(initial.getDefinitionId());
        if (definition == null) throw new IllegalArgumentException("规则定义不存在");
        RuleRevision revision = requireState(revisionId, RuleRevisionState.REVIEW);
        RuleRevision rejected = transition(revision, RuleRevisionState.REVIEW,
                RuleRevisionState.REJECTED, "REJECT", comment);
        restoreEffectiveProjection(rejected);
        return rejected;
    }

    /**
     * 在规则锁内重新核查待审状态及依赖，按本次审批分析生成不可变制品。
     *
     * @param revisionId 规则修订主键
     * @param request 修订操作携带的意见及并发校验信息
     * @return 已批准并绑定制品的修订
     */
    @Transactional
    public RuleRevision approve(Long revisionId, RuleLifecycleActionRequest request) {
        RuleRevision revision = requireState(revisionId, RuleRevisionState.REVIEW);
        if (lockDefinition(revision.getDefinitionId()) == null) throw new IllegalArgumentException("规则不存在或已删除");
        revision = requireState(revisionId, RuleRevisionState.REVIEW);
        requireLocalNamespace(loadDefinition(revision.getDefinitionId()), revision);
        RulePreflightValidationService.Analysis analysis = analyzeApproval(revisionId);
        RulePreflightReport report = analysis.report();
        assertPreflightValid(report);
        if (revision.getContentDigest() == null
                || !revision.getContentDigest().equals(report.getContentDigest())) {
            throw new IllegalStateException("REVIEW 内容或依赖已变化，请退回 DRAFT 后重新提交");
        }
        String forceReason = request == null ? null : trim(request.getForcePublishReason());
        if (report.isBreakingSchemaChange() && forceReason == null) {
            throw new IllegalArgumentException("破坏性 Schema 变更必须填写批准原因");
        }
        if (forceReason != null) {
            revision.setForcePublishReason(forceReason);
            report.setBreakingChangeReasonRequired(false);
        }
        applyPreflight(revision, report);
        requirePublicationChange(revision, report.getDependencyDigest(), report.getFieldDigest());
        persistRevisionSnapshot(revision);
        DecisionArtifact artifact = buildArtifact(revisionId, actor(), analysis);
        revision.setArtifactId(artifact.getId());
        revision.setApproveBy(actor());
        revision.setApproveTime(LocalDateTime.now());
        return transition(revision, RuleRevisionState.REVIEW, RuleRevisionState.APPROVED,
                "APPROVE", comment(request), artifact.getArtifactDigest());
    }

    /**
     * 在规则锁内校验批准状态和冻结制品，通过发布约束后激活版本并登记事件。
     *
     * @param revisionId 规则修订主键
     * @param request 修订操作携带的意见及并发校验信息
     * @return 实际上线的规则修订
     */
    @Transactional
    public RuleRevision publish(Long revisionId, RuleLifecycleActionRequest request) {
        RuleRevision revision = requireState(revisionId, RuleRevisionState.APPROVED);
        lockDefinition(revision.getDefinitionId());
        revision = requireState(revisionId, RuleRevisionState.APPROVED);
        if (revision.getArtifactId() == null) {
            throw new IllegalStateException("APPROVED 修订缺少不可变制品");
        }
        if (publicationValidator != null) publicationValidator.validate(revision);
        RuleRevision prior = findPublishedRevision(revision.getDefinitionId());
        if (prior != null && !prior.getId().equals(revision.getId()) && !"OVERWRITE".equals(revision.getPublishMode()) && !"NEW_FIXED".equals(revision.getPublishMode())) {
            transition(prior, RuleRevisionState.PUBLISHED, RuleRevisionState.OFFLINE,
                    "AUTO_OFFLINE", "发布新修订自动下线旧修订");
        }
        RuleRevision published = transition(revision, RuleRevisionState.APPROVED,
                RuleRevisionState.PUBLISHED, "PUBLISH", comment(request));
        published.setPublishBy(actor());
        published.setPublishTime(LocalDateTime.now());
        persistRevisionSnapshot(published);
        activateArtifact(published, actor());
        return published;
    }

    /**
     * 将已发布修订转为下线状态，更新运行记录并安排缓存更新。
     *
     * @param revisionId 规则修订主键
     * @param request 修订操作携带的意见及并发校验信息
     * @return 完成下线的修订
     */
    @Transactional
    public RuleRevision offline(Long revisionId, RuleLifecycleActionRequest request) {
        RuleRevision revision = requireState(revisionId, RuleRevisionState.PUBLISHED);
        lockDefinition(revision.getDefinitionId());
        revision = requireState(revisionId, RuleRevisionState.PUBLISHED);
        RuleRevision current = findPublishedRevision(revision.getDefinitionId());
        if (current == null || !revisionId.equals(current.getId())) {
            throw new IllegalStateException("当前修订不是生产最新版，请刷新后从当前生产版本执行下线");
        }
        RuleRevision offline = transition(revision, RuleRevisionState.PUBLISHED,
                RuleRevisionState.OFFLINE, "OFFLINE", comment(request));
        offline.setOfflineBy(actor());
        offline.setOfflineTime(LocalDateTime.now());
        persistRevisionSnapshot(offline);
        deactivateArtifact(offline, actor());
        return offline;
    }

    /**
     * 为规则详情读取按事件记录的状态变化。
     *
     * @param definitionId 规则定义主键
     * @return 本规则的完整生命周期事件列表
     */
    public List<RuleLifecycleEvent> timeline(Long definitionId) {
        return eventMapper.selectList(new LambdaQueryWrapper<RuleLifecycleEvent>()
                .eq(RuleLifecycleEvent::getDefinitionId, definitionId)
                .orderByAsc(RuleLifecycleEvent::getCreateTime)
                .orderByAsc(RuleLifecycleEvent::getId));
    }

    /**
     * 列出规则下的修订，供工作区定位草稿及查阅历史。
     *
     * @param definitionId 规则定义主键
     * @return 该定义关联的修订记录
     */
    public List<RuleRevision> listRevisions(Long definitionId) {
        return revisionMapper.selectList(new LambdaQueryWrapper<RuleRevision>()
                .eq(RuleRevision::getDefinitionId, definitionId)
                .ne(RuleRevision::getState, RuleRevisionState.DELETED.name())
                .orderByDesc(RuleRevision::getRevisionNo));
    }

    /**
     * 根据修订定位发布时使用的业务号，区分修订序号与展示版本。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @return 匹配的业务版本号，未发布时可为空
     */
    public Integer publishedBusinessVersion(Long definitionId, Long revisionId) {
        RuleDefinitionVersion snapshot = versionMapper.selectOne(new LambdaQueryWrapper<RuleDefinitionVersion>()
                .eq(RuleDefinitionVersion::getDefinitionId, definitionId).eq(RuleDefinitionVersion::getRevisionId, revisionId)
                .orderByDesc(RuleDefinitionVersion::getVersion).last("LIMIT 1"));
        if (snapshot == null) throw new IllegalStateException("已发布修订缺少业务版本快照");
        return RuleVersionBindingService.businessVersion(snapshot);
    }

    /**
     * 按修订主键读取并校验所属规则，拒绝跨定义访问。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @return 指定规则下的修订记录
     */
    public RuleRevision getRevision(Long definitionId, Long revisionId) {
        RuleRevision revision = loadRevision(revisionId);
        if (revision == null || !definitionId.equals(revision.getDefinitionId())) {
            throw new IllegalArgumentException("规则修订不存在");
        }
        return revision;
    }

    /**
     * 获取当前规则已有的草稿，无需为查询另建修订。
     *
     * @param definitionId 规则定义主键
     * @return 当前草稿，没有时为空
     */
    public RuleRevision currentDraft(Long definitionId) {
        return findDraft(definitionId);
    }

    /**
     * 校验当前规则是否存在可编辑的工作修订，缺少可写目标时报告治理错误。
     *
     * @param definitionId 规则定义主键
     * @return 供继续编辑的草稿
     */
    public RuleRevision requireEditableDraft(Long definitionId) {
        if (revisionMapper != null && revisionMapper.selectCount(
                new LambdaQueryWrapper<RuleRevision>()
                        .eq(RuleRevision::getDefinitionId, definitionId)
                        .eq(RuleRevision::getState, RuleRevisionState.DRAFT.name())) > 1) {
            throw governance(409, "DRAFT_ID_REQUIRED", "存在多份草稿，请指定要修改的草稿 ID");
        }
        RuleRevision draft = findDraft(definitionId);
        if (draft == null) {
            throw governance(409, "FROZEN_REVISION_WRITE_REJECTED",
                    "规则没有可编辑的 DRAFT 修订");
        }
        return requireEditableDraft(definitionId, draft.getId());
    }

    /**
     * 核对明确选择的草稿属于该规则且状态仍允许编辑。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @return 指定的可写草稿，状态改变时拒绝写入
     */
    public RuleRevision requireEditableDraft(Long definitionId, Long revisionId) {
        RuleRevision revision = loadRevision(revisionId);
        if (revision == null) {
            throw governance(409, "FROZEN_REVISION_WRITE_REJECTED",
                    "指定修订不存在或已冻结");
        }
        if (!definitionId.equals(revision.getDefinitionId())) {
            throw governance(400, "REVISION_DEFINITION_MISMATCH",
                    "修订不属于指定规则");
        }
        if (!RuleRevisionState.DRAFT.name().equals(revision.getState())) {
            throw governance(409, "FROZEN_REVISION_WRITE_REJECTED",
                    "只能修改 DRAFT 状态的规则修订");
        }
        return revision;
    }

    /**
     * 核对修订归属后执行规则预检，供控制台查看问题。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @return 包含字段、依赖和回归判断的检查结果
     */
    public RulePreflightReport preflightReport(Long definitionId, Long revisionId) {
        RuleRevision revision = getRevision(definitionId, revisionId);
        requireLocalNamespace(loadDefinition(definitionId), revision);
        return preflight(revisionId);
    }

    /**
     * 查找最近已批准的修订并发起发布，找不到时拒绝隐式创建新修订。
     *
     * @param definitionId 规则定义主键
     * @param request 修订操作携带的意见及并发校验信息
     * @return 成功激活的修订
     */
    @Transactional
    public RuleRevision publishApproved(Long definitionId, RuleLifecycleActionRequest request) {
        RuleRevision approved = findLatestRevision(definitionId, RuleRevisionState.APPROVED);
        if (approved == null) {
            throw governance(409, "FROZEN_REVISION_WRITE_REJECTED",
                    "规则没有可发布的 APPROVED 修订");
        }
        return publish(approved.getId(), request);
    }

    /**
     * 定位当前发布修订，按本次下线请求停止上线。
     *
     * @param definitionId 规则定义主键
     * @param request 修订操作携带的意见及并发校验信息
     * @return 下线后的修订及其记录信息
     */
    @Transactional
    public RuleRevision offlinePublished(Long definitionId, RuleLifecycleActionRequest request) {
        RuleRevision published = findPublishedRevision(definitionId);
        if (published == null) {
            throw governance(409, "FROZEN_REVISION_WRITE_REJECTED",
                    "规则没有 PUBLISHED 修订");
        }
        return offline(published.getId(), request);
    }

    /**
     * 删除前撤销当前修订和历史编码残留的上线记录。未发布规则也允许删除，不能为删除创建或发布修订。
     *
     * @param definitionId 规则定义主键
     * @param request 修订操作携带的意见及并发校验信息
     * @return 本次下线的发布修订，从未发布时可为空
     */
    @Transactional
    public RuleRevision offlineForDeletion(Long definitionId, RuleLifecycleActionRequest request) {
        RuleDefinition definition = lockDefinition(definitionId);
        if (definition == null) throw governance(400, "DEFINITION_NOT_FOUND", "规则定义不存在");
        RuleRevision revision = findPublishedRevision(definitionId);
        RuleRevision retired = revision == null ? null : offline(revision.getId(), request);

        // 旧版按 ruleCode 发布，规则改码后可能留下同一 definitionId 的多个运行时投影。
        // 当前正式修订下线后也要继续清理，不能遗留仍生效的旧编码别名。
        List<RulePublished> remaining = publishedMapper.selectList(new LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getDefinitionId, definitionId)
                .eq(RulePublished::getStatus, 1).orderByAsc(RulePublished::getId).last("FOR UPDATE"));
        for (RulePublished publication : remaining) {
            RuleRevision linked = publication.getRevisionId() == null ? null : loadRevision(publication.getRevisionId());
            if (publication.getRevisionId() != null && (linked == null
                    || !definitionId.equals(linked.getDefinitionId()) || linked.getArtifactId() == null)) {
                throw governance(409, "FROZEN_REVISION_WRITE_REJECTED", "运行时发布关联的修订或制品不存在，无法安全删除规则");
            }
            publication.setStatus(0);
            publication.setOfflineTime(LocalDateTime.now());
            if (publishedMapper.updateById(publication) != 1) throw new IllegalStateException("规则发布投影下线未生效");
            RulePushMessage message = new RulePushMessage();
            message.setRuleCode(publication.getRuleCode());
            message.setDefinitionId(definitionId);
            message.setProjectCode(publication.getProjectCode());
            message.setRevisionId(publication.getRevisionId());
            message.setArtifactDigest(publication.getArtifactDigest());
            message.setAction("UNPUBLISH");
            message.setPublishTime(System.currentTimeMillis());
            if (linked != null) insertOutbox(definition, linked, null, message);
            else pushLegacyAfterCommit(message);
        }
        return retired;
    }

    /**
     * 无制品身份的旧版发布通过兼容通道通知，事务有效时仅在成功提交后推送。
     *
     * @param message 待推送的规则变更消息
     */
    private void pushLegacyAfterCommit(RulePushMessage message) {
        // 旧发布没有修订/制品 ID，保持兼容推送通道，不伪造发布 outbox 所需的关联 ID。
        // 推送必须等整个删除审批提交后发生；回滚时不得让客户端提前删除缓存。
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                /** 删除审批事务提交成功后再通知客户端移除旧发布缓存，回滚时不发送。 */
                @Override public void afterCommit() { pushService.push(message); }
            });
        } else {
            pushService.push(message);
        }
    }

    /**
     * 读取导入制品的批准快照并激活到目标规则，使用制品自身执行内容，避免沿用旧目标配置。
     *
     * @param artifactId 待部署的本地制品主键
     * @param definitionId 规则定义主键
     * @param importActor 本次导入部署的操作人
     * @return 绑定导入制品的生效修订
     */
    @Transactional
    public RuleRevision activateImportedArtifact(Long artifactId, Long definitionId, String importActor) {
        DecisionArtifact artifact = artifactService.getById(artifactId);
        if (artifact == null) throw new IllegalArgumentException("导入制品不存在");
        DecisionArtifactService.RuntimeProjection projection =
                artifactService.loadRuntimeProjection(artifactId);
        // Imported packages execute their approved snapshot. Never copy an older target's foreign
        // configuration into a local draft or recompile source-environment IDs during deployment.
        if (lockDefinition(definitionId) == null) throw new IllegalArgumentException("规则定义不存在");
        ensureGovernanceBaseline(definitionId);
        RuleRevision draft = new RuleRevision();
        draft.setDefinitionId(definitionId);
        draft.setState(RuleRevisionState.DRAFT.name());
        draft.setLockVersion(0);
        draft.setModelJson(projection.getModelJson());
        draft.setCompiledScript(projection.getCompiledScript());
        draft.setCompiledType("QLEXPRESS");
        draft.setOpenApiConfigJson(projection.getOpenApiConfigJson());
        draft.setInputSchemaJson(projection.getInputSchemaJson());
        draft.setOutputSchemaJson(projection.getOutputSchemaJson());
        draft.setContentDigest(artifact.getArtifactDigest());
        draft.setArtifactId(artifactId);
        draft.setApproveBy(importActor);
        draft.setApproveTime(LocalDateTime.now());
        draft.setForcePublishReason("跨环境导入已批准决策制品");
        insertDesignerDraft(draft);
        if (!compareAndSetState(draft, RuleRevisionState.DRAFT.name(),
                RuleRevisionState.APPROVED.name())) {
            throw new IllegalStateException("目标规则草稿已被其他会话修改");
        }
        draft.setState(RuleRevisionState.APPROVED.name());
        persistRevisionSnapshot(draft);
        RuleLifecycleEvent imported = event(draft, "IMPORT_APPROVED_ARTIFACT",
                RuleRevisionState.DRAFT.name(), RuleRevisionState.APPROVED.name(),
                "导入不可变制品 " + artifact.getArtifactDigest());
        imported.setArtifactDigest(artifact.getArtifactDigest());
        insertEvent(imported);
        RuleLifecycleActionRequest request = new RuleLifecycleActionRequest();
        request.setComment("跨环境部署");
        return publish(draft.getId(), request);
    }

    /**
     * 按预期和目标状态执行一次流转，未额外提供制品摘要。
     *
     * @param revision 操作所针对的规则修订
     * @param expected 变更前期望的修订状态
     * @param target 准备写入的目标状态
     * @param action 本次生命周期操作编码
     * @param comment 本次生命周期操作的说明
     * @return 写入新状态后的修订对象
     */
    private RuleRevision transition(RuleRevision revision, RuleRevisionState expected,
                                    RuleRevisionState target, String action, String comment) {
        return transition(revision, expected, target, action, comment, null);
    }

    /**
     * 校验状态转换规则和并发版本，写入新状态并保存对应事件及可选制品摘要。
     *
     * @param revision 操作所针对的规则修订
     * @param expected 变更前期望的修订状态
     * @param target 准备写入的目标状态
     * @param action 本次生命周期操作编码
     * @param comment 本次生命周期操作的说明
     * @param artifactDigest 执行制品的内容摘要
     * @return 状态和锁版本更新后的修订
     */
    private RuleRevision transition(RuleRevision revision, RuleRevisionState expected,
                                    RuleRevisionState target, String action, String comment,
                                    String artifactDigest) {
        if (!expected.canTransitionTo(target)) {
            throw new IllegalStateException("不允许的生命周期变更: " + expected + " -> " + target);
        }
        if (!compareAndSetState(revision, expected.name(), target.name())) {
            throw new IllegalStateException("规则修订已被其他会话修改，请刷新后重试");
        }
        revision.setState(target.name());
        revision.setUpdateBy(actor());
        revision.setUpdateTime(LocalDateTime.now());
        if (target == RuleRevisionState.OFFLINE) {
            revision.setOfflineBy(actor());
            revision.setOfflineTime(LocalDateTime.now());
        }
        persistRevisionSnapshot(revision);
        RuleLifecycleEvent event = event(revision, action, expected.name(), target.name(), comment);
        event.setArtifactDigest(artifactDigest);
        insertEvent(event);
        return revision;
    }

    /**
     * 将预检生成的脚本、字段结构、内容摘要和报告摘要写入当前修订对象。
     *
     * @param revision 操作所针对的规则修订
     * @param report 当前修订的发布前检查报告
     */
    private void applyPreflight(RuleRevision revision, RulePreflightReport report) {
        revision.setCompiledScript(report.getCompiledScript());
        revision.setCompiledType(report.getCompiledType());
        revision.setInputSchemaJson(report.getInputSchemaJson());
        revision.setOutputSchemaJson(report.getOutputSchemaJson());
        revision.setContentDigest(report.getContentDigest());
        revision.setValidationReportDigest(Sha256Digests.text(CanonicalJson.write(report)));
    }

    /**
     * 若预检存在阻断项则终止当前操作并回传对应诊断。
     *
     * @param report 当前修订的发布前检查报告
     */
    private void assertPreflightValid(RulePreflightReport report) {
        if (!report.isValid()) {
            throw new IllegalStateException("发布前验证未通过: "
                    + (report.getErrors().isEmpty() ? "未知错误" : report.getErrors().get(0).getMessage()));
        }
    }

    /**
     * 加载目标修订并要求其仍处于给定状态。
     *
     * @param revisionId 规则修订主键
     * @param state 要查找或要求的修订状态
     * @return 满足前置状态的修订
     */
    private RuleRevision requireState(Long revisionId, RuleRevisionState state) {
        RuleRevision revision = loadRevision(revisionId);
        if (revision == null) throw new IllegalArgumentException("规则修订不存在");
        if (!state.name().equals(revision.getState())) {
            throw new IllegalStateException("当前操作要求修订状态为 " + state
                    + "，实际为 " + revision.getState());
        }
        return revision;
    }

    /**
     * 组装一次状态事件，记录修订、操作人、原因及校验身份。
     *
     * @param revision 操作所针对的规则修订
     * @param action 本次生命周期操作编码
     * @param from 流转前状态，初次创建可为空
     * @param to 流转完成后的状态
     * @param comment 本次生命周期操作的说明
     * @return 尚待写入的生命周期事件
     */
    private RuleLifecycleEvent event(RuleRevision revision, String action, String from,
                                     String to, String comment) {
        RuleLifecycleEvent event = new RuleLifecycleEvent();
        event.setDefinitionId(revision.getDefinitionId());
        event.setRevisionId(revision.getId());
        event.setAction(action);
        event.setFromState(from);
        event.setToState(to);
        event.setActor(actor());
        event.setComment(comment);
        event.setContentDigest(revision.getContentDigest());
        event.setValidationReportDigest(revision.getValidationReportDigest());
        event.setRequestSource("CONSOLE");
        event.setCreateTime(LocalDateTime.now());
        return event;
    }

    /**
     * 获取请求中的操作说明，忽略只包含空白的意见。
     *
     * @param request 修订操作携带的意见及并发校验信息
     * @return 规范化说明，未提交时可为空
     */
    private String comment(RuleLifecycleActionRequest request) {
        return request == null ? null : trim(request.getComment());
    }

    /**
     * 核对来源修订归属并把模型、接口及基准信息复制到目标草稿。
     *
     * @param definitionId 规则定义主键
     * @param sourceId 与来源类别对应的修订或快照主键
     * @param draft 拟写入或校验的草稿修订
     */
    private void copyRevisionSource(Long definitionId, Long sourceId,
                                    RuleRevision draft) {
        RuleRevision source = loadRevision(sourceId);
        if (source == null || !definitionId.equals(source.getDefinitionId())) {
            throw governance(400, "SOURCE_NOT_FOUND", "来源不存在或不属于当前规则");
        }
        if (RuleRevisionState.REVIEW.name().equals(source.getState())) {
            throw governance(409, "SOURCE_REVIEW_REQUIRES_RETURN",
                    "REVIEW 修订需先退回 DRAFT");
        }
        boolean rejected = RuleRevisionState.REJECTED.name()
                .equals(source.getState());
        if (!rejected
                && !RuleRevisionState.DRAFT.name().equals(source.getState())
                && !RuleRevisionState.APPROVED.name().equals(source.getState())
                && !RuleRevisionState.PUBLISHED.name().equals(source.getState())
                && !RuleRevisionState.OFFLINE.name().equals(source.getState())) {
            throw governance(400, "SOURCE_NOT_FOUND", "来源不存在或不属于当前规则");
        }
        boolean draftSource = RuleRevisionState.DRAFT.name().equals(source.getState());
        draft.setBaseRevisionId(rejected || draftSource
                ? source.getBaseRevisionId() : source.getId());
        draft.setBaseArtifactId(rejected || draftSource
                ? source.getBaseArtifactId() : source.getArtifactId());
        draft.setImportFieldLabelsJson(source.getImportFieldLabelsJson());
        draft.setModelJson(source.getModelJson());
        draft.setCompiledScript(source.getCompiledScript());
        draft.setCompiledType(source.getCompiledType());
        draft.setOpenApiConfigJson(source.getOpenApiConfigJson());
        draft.setInputSchemaJson(source.getInputSchemaJson());
        draft.setOutputSchemaJson(source.getOutputSchemaJson());
    }

    /**
     * 校验派生草稿时暂存画布和来源选择的组合，拒绝不一致的来源。
     *
     * @param definitionId 规则定义主键
     * @param request 创建草稿时指定的来源和临时内容
     */
    private void validateSourceTransientState(Long definitionId,
                                              RuleDraftSourceRequest request) {
        if (RuleDraftSourceType.REVISION != request.getSourceType()) {
            return;
        }
        RuleRevision source = loadRevision(request.getSourceId());
        if (source == null || !definitionId.equals(source.getDefinitionId())) {
            return;
        }
        if (RuleRevisionState.REVIEW.name().equals(source.getState())) {
            throw governance(409, "SOURCE_REVIEW_REQUIRES_RETURN",
                    "REVIEW 修订需先退回 DRAFT");
        }
    }

    /**
     * 从选定的历史发布快照复制规则内容与基准关联，保留原快照不变。
     *
     * @param definitionId 规则定义主键
     * @param sourceId 与来源类别对应的修订或快照主键
     * @param draft 拟写入或校验的草稿修订
     */
    private void copyVersionSource(Long definitionId, Long sourceId,
                                   RuleRevision draft) {
        RuleDefinitionVersion source = loadVersion(definitionId, sourceId);
        if (source == null) {
            throw governance(400, "SOURCE_NOT_FOUND", "来源不存在或不属于当前规则");
        }
        draft.setBaseRevisionId(null);
        draft.setBaseArtifactId(null);
        draft.setModelJson(source.getModelJson());
        draft.setCompiledScript(source.getCompiledScript());
        draft.setCompiledType(source.getCompiledType());
        draft.setOpenApiConfigJson(source.getOpenApiConfigJson());
    }

    /**
     * 清理审批说明等可选文本两端的空白。
     *
     * @param value 待检查的原始字段值
     * @return 清理后的文字，未提供时为空
     */
    private String trim(String value) {
        return value == null || value.trim().isEmpty() ? null : value.trim();
    }

    /**
     * 校验创建新草稿所用的基准修订与目标规则和来源选择相符。
     *
     * @param definitionId 规则定义主键
     * @param baseRevisionId 作为本次修订基础的来源主键
     * @param base 已读取的候选基准修订
     */
    private void validateDraftBase(Long definitionId, Long baseRevisionId,
                                   RuleRevision base) {
        if (base == null || !definitionId.equals(base.getDefinitionId())) {
            throw governance(400, "BASE_REVISION_INVALID",
                    "基线修订不存在或不属于当前规则");
        }
        if (!RuleRevisionState.APPROVED.name().equals(base.getState())
                && !RuleRevisionState.PUBLISHED.name().equals(base.getState())
                && !RuleRevisionState.OFFLINE.name().equals(base.getState())) {
            throw governance(400, "BASE_REVISION_INVALID",
                    "基线修订必须为 APPROVED、PUBLISHED 或 OFFLINE");
        }
        if (!baseRevisionId.equals(base.getId())) {
            throw governance(400, "BASE_REVISION_INVALID",
                    "基线修订身份不匹配");
        }
    }

    /**
     * 为修订操作构造带业务问题编码与定位信息的异常。
     *
     * @param httpStatus 需要对外返回的 HTTP 状态码
     * @param code 生命周期问题编码
     * @param message 操作失败的具体原因
     * @return 当前操作失败时可直接抛出的治理异常
     */
    private RuleGovernanceException governance(int httpStatus, String code,
                                               String message) {
        return new RuleGovernanceException(httpStatus, code, message,
                Collections.singletonList(
                        RuleValidationIssue.error(code, "$", message)));
    }

    /**
     * 解析本次修订变更应记录的责任人。
     *
     * @return 当前控制台操作人标识
     */
    protected String actor() {
        return operatorResolver.resolve();
    }

    /**
     * 按主键读取修订所属的规则定义。
     *
     * @param definitionId 规则定义主键
     * @return 对应规则定义，未找到时为空
     */
    protected RuleDefinition loadDefinition(Long definitionId) {
        RuleDefinition definition = definitionService.getById(definitionId);
        return definition != null && Integer.valueOf(-1).equals(definition.getStatus()) ? null : definition;
    }

    /**
     * 确认目标修订的引用可以使用当前环境中的资源主键解释。
     *
     * @param definition 目标规则定义及其项目归属
     * @param revision 操作所针对的规则修订
     */
    protected void requireLocalNamespace(RuleDefinition definition, RuleRevision revision) {
        referenceNamespaceGuard.requireLocalNamespace(definition, revision);
    }

    /**
     * 核对当前工作区设计是否已具备本地编辑所需的引用来源。
     *
     * @param definition 目标规则定义及其项目归属
     * @param content 当前工作区的设计和编译内容
     */
    protected void requireLocalWorkspace(RuleDefinition definition, RuleDefinitionContent content) {
        referenceNamespaceGuard.requireLocalWorkspace(definition, content);
    }

    /**
     * 在事务中锁定规则定义，保护修订分配及状态切换。
     *
     * @param definitionId 规则定义主键
     * @return 持锁的规则定义，不存在时为空
     */
    protected RuleDefinition lockDefinition(Long definitionId) {
        return definitionMapper.selectOne(
                new LambdaQueryWrapper<RuleDefinition>()
                        .eq(RuleDefinition::getId, definitionId)
                        .ne(RuleDefinition::getStatus, -1)
                        .last("FOR UPDATE"));
    }

    /**
     * 获取当前设计投影作为无显式来源时的内容依据。
     *
     * @param definitionId 规则定义主键
     * @return 规则工作区记录，没有内容时为空
     */
    protected RuleDefinitionContent loadContent(Long definitionId) {
        return definitionService.getContent(definitionId);
    }

    /**
     * 按主键读取指定修订，供上层进一步校验归属和状态。
     *
     * @param revisionId 规则修订主键
     * @return 持久化修订，不存在时为空
     */
    protected RuleRevision loadRevision(Long revisionId) {
        return revisionMapper.selectById(revisionId);
    }

    /**
     * 以定义和快照主键查找历史内容，必要时通过业务版本绑定校验设计快照。
     *
     * @param definitionId 规则定义主键
     * @param versionId 不可变快照主键
     * @return 可用于派生草稿的历史版本
     */
    protected RuleDefinitionVersion loadVersion(
            Long definitionId, Long versionId) {
        var version=definitionService.getVersionById(definitionId,versionId);
        return version==null && versionBindingService!=null ? versionBindingService.designSnapshot(definitionId,versionId) : version;
    }

    /**
     * 验证历史版本属于当前定义，按其业务号设置恢复草稿的覆盖目标。
     *
     * @param draft 拟写入或校验的草稿修订
     * @param sourceVersionId 将要复用业务号的原快照主键
     */
    public void configureRestoreVersion(RuleRevision draft, Long sourceVersionId) {
        RuleDefinitionVersion source = loadVersion(draft.getDefinitionId(), sourceVersionId);
        if (source == null) throw new IllegalArgumentException("恢复来源版本不属于当前规则");
        configureRestoreBusinessVersion(draft, RuleVersionBindingService.businessVersion(source));
    }

    /**
     * 从导入配置中保存原字段标签，后续在本地重算引用时沿用这些显示名称。
     *
     * @param revision 操作所针对的规则修订
     * @param configuration 已明确绑定资源的导入规则快照
     */
    public void preserveImportedFieldLabels(RuleRevision revision, Map<String,Object> configuration) {
        String labels=ImportedRuleFieldLabels.capture(configuration);
        if(labels==null) return;
        revision.setImportFieldLabelsJson(labels);
        persistRevisionSnapshot(revision);
    }

    /**
     * 只为迁移草稿预留版本绑定，在规则锁内记录绑定信息。
     *
     * @param draft 拟写入或校验的草稿修订
     * @return 本次预留的业务版本绑定主键
     */
    public Long reserveImportedVersion(RuleRevision draft) {
        if (!RuleRevisionState.DRAFT.name().equals(draft.getState())) throw new IllegalArgumentException("只能为迁移草稿预留版本");
        lockDefinition(draft.getDefinitionId());
        var binding = versionBindingService.reserve(draft);
        persistRevisionSnapshot(draft);
        return binding.getId();
    }

    /**
     * 标记草稿按独立固定版本发布并持久化选择。
     *
     * @param draft 拟写入或校验的草稿修订
     */
    public void configureIndependentVersion(RuleRevision draft) {
        if (!RuleRevisionState.DRAFT.name().equals(draft.getState())) throw new IllegalArgumentException("独立版本必须从草稿创建");
        draft.setPublishMode("NEW_FIXED");
        persistRevisionSnapshot(draft);
    }

    /**
     * 按选定业务号取得绑定主键及当前代次，将草稿设为覆盖恢复模式。
     *
     * @param draft 拟写入或校验的草稿修订
     * @param businessVersion 期望恢复并复用的业务版本号
     */
    public void configureRestoreBusinessVersion(RuleRevision draft, Integer businessVersion) {
        if (!RuleRevisionState.DRAFT.name().equals(draft.getState())) throw new IllegalArgumentException("只有草稿可以选择恢复版本号");
        versionBindingService.ensureLegacyBindings(draft.getDefinitionId());
        var binding = versionBindingService.requireBusinessVersion(draft.getDefinitionId(), businessVersion);
        draft.setPublishMode("OVERWRITE"); draft.setTargetVersionId(binding.getId()); draft.setTargetGeneration(binding.getGeneration());
        if (draft.getId() != null) persistRevisionSnapshot(draft);
    }

    /**
     * 调用统一草稿服务完成模型、编译和字段的同步保存。
     *
     * @param request 完整草稿写入契约
     * @return 已保存的修订和诊断
     */
    protected RuleDraftSaveResponse saveDraft(
            RuleDraftSaveRequest request) {
        return ruleDraftService.save(request);
    }

    /**
     * 按修订序号倒序查找可编辑草稿。
     *
     * @param definitionId 规则定义主键
     * @return 最近一份 DRAFT 修订，没有时为空
     */
    protected RuleRevision findDraft(Long definitionId) {
        return revisionMapper.selectOne(new LambdaQueryWrapper<RuleRevision>()
                .eq(RuleRevision::getDefinitionId, definitionId)
                .eq(RuleRevision::getState, RuleRevisionState.DRAFT.name())
                .orderByDesc(RuleRevision::getRevisionNo).last("LIMIT 1"));
    }

    /**
     * 优先按上线记录的真实修订主键定位当前发布，兼容旧版记录。
     *
     * @param definitionId 规则定义主键
     * @return 当前生效的修订，没有发布时为空
     */
    protected RuleRevision findPublishedRevision(Long definitionId) {
        if (publishedMapper != null) {
            RulePublished active = publishedMapper.selectOne(new LambdaQueryWrapper<RulePublished>()
                    .eq(RulePublished::getDefinitionId, definitionId).eq(RulePublished::getStatus, 1).last("LIMIT 1"));
            if (active != null && active.getRevisionId() != null) return loadRevision(active.getRevisionId());
        }
        return revisionMapper.selectOne(new LambdaQueryWrapper<RuleRevision>()
                .eq(RuleRevision::getDefinitionId, definitionId)
                .eq(RuleRevision::getState, RuleRevisionState.PUBLISHED.name())
                .orderByDesc(RuleRevision::getRevisionNo).last("LIMIT 1"));
    }

    /**
     * 选择最新一条仍处于审核中的修订。
     *
     * @param definitionId 规则定义主键
     * @return 正在等待处理的修订，没有时为空
     */
    protected RuleRevision findPendingRevision(Long definitionId) {
        if (revisionMapper == null) return null;
        return revisionMapper.selectOne(new LambdaQueryWrapper<RuleRevision>()
                .eq(RuleRevision::getDefinitionId, definitionId)
                .eq(RuleRevision::getState, RuleRevisionState.REVIEW.name())
                .orderByDesc(RuleRevision::getRevisionNo).last("LIMIT 1 FOR UPDATE"));
    }

    /**
     * 按规则和生命周期阶段定位最近修订。
     *
     * @param definitionId 规则定义主键
     * @param state 要查找或要求的修订状态
     * @return 符合指定阶段的最新修订
     */
    protected RuleRevision findLatestRevision(Long definitionId, RuleRevisionState state) {
        return revisionMapper.selectOne(new LambdaQueryWrapper<RuleRevision>()
                .eq(RuleRevision::getDefinitionId, definitionId)
                .eq(RuleRevision::getState, state.name())
                .orderByDesc(RuleRevision::getRevisionNo).last("LIMIT 1"));
    }

    /**
     * 跨状态查询本规则的最新修订，供基准检查使用。
     *
     * @param definitionId 规则定义主键
     * @return 现有最新修订，没有记录时为空
     */
    protected RuleRevision findLatestAnyRevision(Long definitionId) {
        if (revisionMapper == null) return null;
        return revisionMapper.selectOne(new LambdaQueryWrapper<RuleRevision>()
                .eq(RuleRevision::getDefinitionId, definitionId)
                .orderByDesc(RuleRevision::getRevisionNo).last("LIMIT 1"));
    }

    /**
     * 按规则已有的最高修订序号分配下一个值。
     *
     * @param definitionId 规则定义主键
     * @return 新修订的序号，首份从 1 开始
     */
    protected int nextRevisionNo(Long definitionId) {
        RuleRevision latest = revisionMapper.selectOne(new LambdaQueryWrapper<RuleRevision>()
                .eq(RuleRevision::getDefinitionId, definitionId)
                .orderByDesc(RuleRevision::getRevisionNo).last("LIMIT 1"));
        return latest == null || latest.getRevisionNo() == null ? 1 : latest.getRevisionNo() + 1;
    }

    /**
     * 保存新修订并核对写入是否成功。
     *
     * @param revision 操作所针对的规则修订
     */
    protected void insertRevision(RuleRevision revision) {
        if (revisionMapper.insert(revision) != 1) {
            throw new IllegalStateException("创建规则草稿失败");
        }
    }

    /**
     * 持久化修订内容与关联快照状态，供后续审批和恢复使用。
     *
     * @param revision 操作所针对的规则修订
     */
    protected void persistRevisionSnapshot(RuleRevision revision) {
        revisionMapper.updateById(revision);
    }

    /**
     * 将当前状态和锁版本同时作为条件，命中后增加锁版本并同步到修订对象。
     *
     * @param revision 操作所针对的规则修订
     * @param expected 变更前期望的修订状态
     * @param target 准备写入的目标状态
     * @return 数据库恰好更新一条记录时为 true
     */
    protected boolean compareAndSetState(RuleRevision revision, String expected, String target) {
        int lockVersion = revision.getLockVersion() == null ? 0 : revision.getLockVersion();
        int updated = revisionMapper.update(null, new LambdaUpdateWrapper<RuleRevision>()
                .eq(RuleRevision::getId, revision.getId())
                .eq(RuleRevision::getState, expected)
                .eq(RuleRevision::getLockVersion, lockVersion)
                .set(RuleRevision::getState, target)
                .set("PUBLISHED".equals(target), RuleRevision::getOfflineBy, null)
                .set("PUBLISHED".equals(target), RuleRevision::getOfflineTime, null)
                .set(RuleRevision::getLockVersion, lockVersion + 1)
                .set(RuleRevision::getUpdateBy, actor())
                .set(RuleRevision::getUpdateTime, LocalDateTime.now()));
        if (updated == 1) revision.setLockVersion(lockVersion + 1);
        return updated == 1;
    }

    /**
     * 对目标修订执行发布前校验。
     *
     * @param revisionId 规则修订主键
     * @return 规则、字段、引用和回归报告
     */
    protected RulePreflightReport preflight(Long revisionId) {
        return preflightService.validate(revisionId);
    }

    /**
     * 为批准操作统一解析规则、字段与依赖，便于复用同一轮检查材料。
     *
     * @param revisionId 规则修订主键
     * @return 制品构建所需的完整分析与预检结果
     */
    protected RulePreflightValidationService.Analysis analyzeApproval(Long revisionId) {
        return preflightService.analyzeForPublication(revisionId);
    }

    /**
     * 使用已经核验的审批分析生成不可变制品。
     *
     * @param revisionId 规则修订主键
     * @param actor 已确认的控制台操作人标识
     * @param analysis 本次批准前已完成的依赖和结构分析
     * @return 对应修订的批准制品
     */
    protected DecisionArtifact buildArtifact(Long revisionId, String actor, RulePreflightValidationService.Analysis analysis) {
        return artifactService.buildApprovedArtifact(revisionId, actor, analysis, false);
    }

    /**
     * 在激活前准备执行脚本，生成不可变快照、维护业务版本绑定与线上投影，再登记发布通知。
     *
     * @param revision 操作所针对的规则修订
     * @param actor 已确认的控制台操作人标识
     */
    protected void activateArtifact(RuleRevision revision, String actor) {
        RuleDefinition definition = loadDefinition(revision.getDefinitionId());
        DecisionArtifact artifact = artifactService.getById(revision.getArtifactId());
        if (definition == null || artifact == null) {
            throw new IllegalStateException("发布激活所需的规则或制品不存在");
        }
        var prepared = scriptPreparationService.prepareForActivation(artifact, definition.getId(), definition.getProjectId());
        var projection = new DecisionArtifactService.RuntimeProjection(prepared.getModelJson(), prepared.getCompiledScript(),
                prepared.getOpenApiConfigJson(), revision.getInputSchemaJson(), revision.getOutputSchemaJson());
        RuleDefinitionVersion version = new RuleDefinitionVersion();
        version.setModelJson(projection.getModelJson());
        version.setCompiledScript(projection.getCompiledScript());
        version.setCompiledType(revision.getCompiledType());
        version.setArtifactDigest(artifact.getArtifactDigest());
        version.setOpenApiConfigJson(projection.getOpenApiConfigJson());
        version.setChangeLog(revision.getForcePublishReason());
        version.setPublishBy(actor);
        version.setPublishTime(LocalDateTime.now());
        com.hengshucredit.rule.model.entity.RuleVersionBinding binding = versionBindingService.activate(revision, version);
        writePublication(definition, revision, artifact, projection, binding, actor, null);
    }

    /** 复查指定生产版本的调用图及契约，固定引用仍解析原绑定。 */
    public void checkLatestSelection(Long definitionId, Integer businessVersion) {
        var binding = versionBindingService.requireBusinessVersion(definitionId, businessVersion);
        var target = versionBindingService.originalVersion(binding);
        RuleRevision revision = getRevision(definitionId, target.getRevisionId());
        if (!("PUBLISHED".equals(revision.getState()) || "OFFLINE".equals(revision.getState()))
                || target.getArtifactId() == null || !target.getArtifactId().equals(revision.getArtifactId()))
            throw new IllegalStateException("目标规则版本没有可核验的发布制品");
        var candidate = new RuleRevision();
        candidate.setDefinitionId(definitionId);
        candidate.setModelJson(revision.getModelJson());
        candidate.setInputSchemaJson(revision.getInputSchemaJson());
        candidate.setOutputSchemaJson(revision.getOutputSchemaJson());
        candidate.setPublishMode("SET_LATEST");
        publicationValidator.validateVersionGraph(candidate);
    }

    /** 非生产规则仍可按绑定调用。用新上游重编译核对契约，不改写历史制品或切换生产指针。 */
    public void validateBoundDependencies(Long definitionId, Integer businessVersion) {
        var binding = versionBindingService.requireBusinessVersion(definitionId, businessVersion);
        var target = versionBindingService.resolveSnapshot(definitionId, binding.getId());
        RuleRevision revision = getRevision(definitionId, target.getRevisionId());
        var report = preflightReport(definitionId, revision.getId());
        if (!report.isValid()) throw new IllegalArgumentException("下游规则 #" + definitionId + " v" + businessVersion
                + " 依赖校验失败" + (report.getErrors().isEmpty() ? "" : "：" + report.getErrors().get(0).getMessage()));
        if (new com.hengshucredit.rule.server.artifact.RuleSchemaCompatibilityService().compare(
                revision.getInputSchemaJson(), revision.getOutputSchemaJson(),
                report.getInputSchemaJson(), report.getOutputSchemaJson()).hasBreakingChanges())
            throw new IllegalArgumentException("上游变更会破坏下游规则 #" + definitionId + " v" + businessVersion + " 的字段契约");
    }

    /** 联动更新非生产业务号。必须仍由同一个有效绑定指向这份不可变的审批修订。 */
    @Transactional
    public void refreshBoundDependencies(Long definitionId, Integer number, String actor) {
        lockDefinition(definitionId);
        var binding = versionBindingService.requireBusinessVersion(definitionId, number);
        if (!Integer.valueOf(1).equals(binding.getStatus())) throw new IllegalArgumentException("下游规则业务版本已停用");
        var original = versionBindingService.originalVersion(binding);
        var revision = getRevision(definitionId, original.getRevisionId());
        if (!Objects.equals(original.getArtifactId(), revision.getArtifactId()) || original.getArtifactId() == null)
            throw new IllegalArgumentException("下游规则缺少原始审批制品");
        validateBoundDependencies(definitionId, number);
        rebuildRuntime(loadDefinition(definitionId), revision, binding, actor, false);
    }

    /** 在治理事务内更新当前运行制品及 SDK 推送，不为固定绑定生成新代次。 */
    @Transactional
    public void refreshLatest(Long definitionId, Integer businessVersion, String actor, boolean switching) {
        lockDefinition(definitionId);
        var binding = versionBindingService.requireBusinessVersion(definitionId, businessVersion);
        var target = versionBindingService.resolveSnapshot(definitionId, binding.getId());
        RuleRevision revision = getRevision(definitionId, target.getRevisionId());
        RuleRevision previous = findPublishedRevision(definitionId);
        if (previous == null || !switching && !Objects.equals(previous.getId(), revision.getId()))
            throw new IllegalStateException("规则生产版本已变化，请重新检查");
        if (switching && !Objects.equals(previous.getId(), revision.getId())) {
            transition(previous, RuleRevisionState.PUBLISHED, RuleRevisionState.OFFLINE, "AUTO_OFFLINE", "切换生产最新版");
            if ("OFFLINE".equals(revision.getState())) {
                if (!compareAndSetState(revision, "OFFLINE", "PUBLISHED"))
                    throw new IllegalStateException("目标修订已被其他会话修改");
                revision.setState("PUBLISHED");
                revision.setOfflineBy(null);
                revision.setOfflineTime(null);
                insertEvent(event(revision, "SET_LATEST", "OFFLINE", "PUBLISHED", "切换生产最新版"));
            }
        }
        if (switching && !Objects.equals(previous.getId(), revision.getId())) {
            // 兼容升级前只将重建制品写入生产表的版本。移动指针前保留该业务号的有效制品。
            var old = publishedMapper.selectOne(new LambdaQueryWrapper<RulePublished>()
                    .eq(RulePublished::getDefinitionId, definitionId).eq(RulePublished::getStatus, 1));
            if (old != null && old.getArtifactId() != null && !Objects.equals(previous.getArtifactId(), old.getArtifactId())) {
                var previousBinding = versionBindingService.requireBusinessVersion(definitionId, old.getVersion());
                if (Objects.equals(versionBindingService.originalVersion(previousBinding).getRevisionId(), old.getRevisionId()))
                    versionBindingService.installRuntime(previousBinding, old.getArtifactId(), old.getArtifactDigest(), old.getCompiledScript());
            }
        }
        rebuildRuntime(loadDefinition(definitionId), revision, binding, actor, true);
    }

    private void rebuildRuntime(RuleDefinition definition, RuleRevision revision,
            com.hengshucredit.rule.model.entity.RuleVersionBinding binding, String actor, boolean production) {
        Long definitionId = definition.getId();
        DecisionArtifact artifact = artifactService.rebuildPublished(revision.getId(), actor);
        var prepared = scriptPreparationService.prepareForActivation(artifact, definitionId, definition.getProjectId());
        var projection = new DecisionArtifactService.RuntimeProjection(prepared.getModelJson(), prepared.getCompiledScript(),
                prepared.getOpenApiConfigJson(), revision.getInputSchemaJson(), revision.getOutputSchemaJson());
        versionBindingService.installRuntime(binding, artifact.getId(), artifact.getArtifactDigest(), prepared.getCompiledScript());
        writePublication(definition, revision, artifact, projection, binding, actor, production);
    }

    private void writePublication(RuleDefinition definition, RuleRevision revision, DecisionArtifact artifact,
            DecisionArtifactService.RuntimeProjection projection, com.hengshucredit.rule.model.entity.RuleVersionBinding binding,
            String actor, Boolean production) {
        String projectCode = definition.getProjectCode();
        if ((projectCode == null || projectCode.isBlank()) && definition.getProjectId() != null) {
            RuleProject project = projectService.getById(definition.getProjectId());
            projectCode = project == null ? null : project.getProjectCode();
        }
        RulePublished published = publishedMapper.selectOne(new LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getDefinitionId, definition.getId()).last("LIMIT 1"));
        boolean insert = published == null;
        boolean latest = production != null ? production : insert || (!"NEW_FIXED".equals(revision.getPublishMode()) && (!"OVERWRITE".equals(revision.getPublishMode())
                || Objects.equals(published.getVersion(), binding.getVersionNo())));
        if (insert) published = new RulePublished();
        if (latest) {
            published.setRuleCode(definition.getRuleCode());
            published.setDefinitionId(definition.getId());
            published.setRevisionId(revision.getId());
            published.setArtifactId(artifact.getId());
            published.setArtifactDigest(artifact.getArtifactDigest());
            published.setProjectCode(projectCode);
            published.setVersion(binding.getVersionNo());
            published.setModelType(definition.getModelType());
            published.setCompiledScript(projection.getCompiledScript());
            published.setCompiledType(revision.getCompiledType());
            published.setModelJson(projection.getModelJson());
            published.setStatus(1);
            published.setPublishBy(actor);
            published.setPublishTime(LocalDateTime.now());
            published.setOfflineTime(null);
            if (insert) publishedMapper.insert(published); else publishedMapper.updateById(published);
            publishedMapper.updateOpenApiConfigByDefinitionId(definition.getId(),
                    projection.getOpenApiConfigJson());

            definition.setPublishedVersion(binding.getVersionNo());
            definition.setStatus(1);
            definitionService.updateById(definition);
        }

        RulePushMessage message = pushMessage(definition, revision, artifact, projection,
                projectCode, latest ? "PUBLISH" : "VERSION_UPDATE");
        message.setVersion(binding.getVersionNo());
        message.setDefinitionId(definition.getId());
        message.setVersionBindingId(binding.getId());
        message.setBindingGeneration(binding.getGeneration());
        insertOutbox(definition, revision, artifact, message);
    }

    /**
     * 仅在上线记录仍指向指定修订时更新下线状态，登记相应的客户端通知。
     *
     * @param revision 操作所针对的规则修订
     * @param actor 已确认的控制台操作人标识
     */
    protected void deactivateArtifact(RuleRevision revision, String actor) {
        RuleDefinition definition = loadDefinition(revision.getDefinitionId());
        RulePublished published = publishedMapper.selectOne(new LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getDefinitionId, revision.getDefinitionId()).last("LIMIT 1"));
        if (published != null && revision.getId().equals(published.getRevisionId())) {
            published.setStatus(0);
            published.setOfflineTime(LocalDateTime.now());
            publishedMapper.updateById(published);
        }
        if (definition != null) {
            definition.setStatus(2);
            definitionService.updateById(definition);
            RulePushMessage message = new RulePushMessage();
            message.setRuleCode(definition.getRuleCode());
            message.setDefinitionId(definition.getId());
            message.setRevisionId(revision.getId());
            message.setArtifactDigest(published == null ? null : published.getArtifactDigest());
            message.setProjectCode(published == null ? definition.getProjectCode() : published.getProjectCode());
            message.setAction("UNPUBLISH");
            message.setPublishTime(System.currentTimeMillis());
            insertOutbox(definition, revision, null, message);
        }
    }

    /**
     * 驳回后优先按当前发布修订恢复工作区，无线上版本时尝试原基准修订。
     *
     * @param rejected 本次被驳回的规则修订
     */
    protected void restoreEffectiveProjection(RuleRevision rejected) {
        RuleRevision effective =
                findPublishedRevision(rejected.getDefinitionId());
        if (effective == null && rejected.getBaseRevisionId() != null) {
            effective = loadRevision(rejected.getBaseRevisionId());
        }
        if (effective != null) {
            ruleDraftService.restoreEffectiveProjection(effective);
        }
    }

    /**
     * 为已存在的规则确保有可追溯的治理基准，便于统一管理后续版本。
     *
     * @param definitionId 规则定义主键
     */
    protected void ensureGovernanceBaseline(Long definitionId) {
        if (governanceBootstrapService != null) {
            governanceBootstrapService.ensure(
                    GovernanceResourceTypes.RULE, definitionId);
        }
    }

    /**
     * 从制品执行投影与字段定义组装客户端通知，保留修订身份及作用范围。
     *
     * @param definition 目标规则定义及其项目归属
     * @param revision 操作所针对的规则修订
     * @param artifact 待检查或加载的决策制品
     * @param projection 从不可变制品提取的运行时内容
     * @param projectCode 项目编码
     * @param action 本次生命周期操作编码
     * @return 待附加操作标识并投递的推送消息
     */
    private RulePushMessage pushMessage(RuleDefinition definition, RuleRevision revision,
                                        DecisionArtifact artifact,
                                        DecisionArtifactService.RuntimeProjection projection,
                                        String projectCode, String action) {
        RulePushMessage message = new RulePushMessage();
        message.setRuleCode(definition.getRuleCode());
        message.setVersion(revision.getRevisionNo());
        message.setRevisionId(revision.getId());
        message.setArtifactDigest(artifact.getArtifactDigest());
        message.setModelType(definition.getModelType());
        message.setCompiledScript(projection.getCompiledScript());
        message.setCompiledType(revision.getCompiledType());
        message.setModelJson(projection.getModelJson());
        List<RuleDefinitionOutputField> fields = definitionService.listOutputFields(definition.getId());
        if (fields != null) {
            message.setOutputScriptNames(fields.stream().map(RuleDefinitionOutputField::getScriptName)
                    .filter(name -> name != null && !name.isBlank()).collect(Collectors.toList()));
        }
        message.setProjectCode(projectCode);
        message.setPublishTime(System.currentTimeMillis());
        message.setAction(action);
        return message;
    }

    /**
     * 分配唯一发布操作标识并写回消息，在当前事务中保存待投递通知。
     *
     * @param definition 目标规则定义及其项目归属
     * @param revision 操作所针对的规则修订
     * @param artifact 待检查或加载的决策制品
     * @param message 待推送的规则变更消息
     */
    private void insertOutbox(RuleDefinition definition, RuleRevision revision,
                              DecisionArtifact artifact, RulePushMessage message) {
        RulePublishOutbox outbox = new RulePublishOutbox();
        outbox.setOperationId(UUID.randomUUID().toString());
        message.setOperationId(outbox.getOperationId());
        outbox.setDefinitionId(definition.getId());
        outbox.setRevisionId(revision.getId());
        outbox.setArtifactId(artifact == null ? revision.getArtifactId() : artifact.getId());
        outbox.setMessageJson(JSON.toJSONString(message));
        outbox.setDeliveryStatus("PENDING");
        outbox.setRetryCount(0);
        outbox.setCreateTime(LocalDateTime.now());
        outbox.setUpdateTime(LocalDateTime.now());
        outboxMapper.insert(outbox);
    }

    /**
     * 写入修订生命周期事件，供时间线和历史归属查询。
     *
     * @param event 已组装的状态变化事件
     */
    protected void insertEvent(RuleLifecycleEvent event) {
        eventMapper.insert(event);
    }
}
