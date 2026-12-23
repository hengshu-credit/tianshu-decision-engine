package com.hengshucredit.rule.server.governance;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.dto.RuleDraftSourceRequest;
import com.hengshucredit.rule.model.dto.RuleLifecycleActionRequest;
import com.hengshucredit.rule.model.dto.RuleDraftSaveRequest;
import com.hengshucredit.rule.model.dto.RulePreflightReport;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import com.hengshucredit.rule.model.entity.RuleDataObjectField;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.model.enums.RuleRevisionState;
import com.hengshucredit.rule.model.enums.RuleDraftSourceType;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.mapper.RuleDefinitionContentMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionInputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionOutputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper;
import com.hengshucredit.rule.server.service.RuleLifecycleService;
import com.hengshucredit.rule.server.service.RuleDraftService;
import jakarta.annotation.Resource;

import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Set;

/**
 * 将规则审批与原生修订流程衔接，协调模型内容、输入输出契约、依赖摘要和发布制品的一致性。
 */
public class RuleGovernedResourceAdapter
        extends AggregateEntityGovernedResourceAdapter<RuleDefinition> {

    private final RuleLifecycleService lifecycleService;
    private final RuleDefinitionContentMapper contentMapper;
    private final RuleDefinitionInputFieldMapper inputMapper;
    private final RuleDefinitionOutputFieldMapper outputMapper;
    private final RuleDraftService draftService;
    private final RuleDataObjectFieldMapper dataObjectFieldMapper;
    @Resource private com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper governanceVersions;

    /**
     * 装配规则审批和生命周期服务，兼容未提供对象字段查询接口的调用方。
     *
     * @param store 业务实体读写接口
     * @param secretCodec 快照凭据加解密组件
     * @param lifecycleService 规则生命周期服务
     * @param draftService 规则草稿管理服务
     * @param contentMapper 规则设计内容读写接口
     * @param inputMapper 输入字段读写接口
     * @param outputMapper 输出字段读写接口
     */
    public RuleGovernedResourceAdapter(
            SimpleEntityGovernedResourceAdapter.EntityStore<RuleDefinition>
                    store,
            GovernanceSecretCodec secretCodec,
            RuleLifecycleService lifecycleService,
            RuleDraftService draftService,
            RuleDefinitionContentMapper contentMapper,
            RuleDefinitionInputFieldMapper inputMapper,
            RuleDefinitionOutputFieldMapper outputMapper) {
        this(store, secretCodec, lifecycleService, draftService,
                contentMapper, inputMapper, outputMapper, null);
    }

    /**
     * 将定义、设计内容、输入输出契约和对象字段依赖接入同一规则审批流程。
     *
     * @param store 业务实体读写接口
     * @param secretCodec 快照凭据加解密组件
     * @param lifecycleService 规则生命周期服务
     * @param draftService 规则草稿管理服务
     * @param contentMapper 规则设计内容读写接口
     * @param inputMapper 输入字段读写接口
     * @param outputMapper 输出字段读写接口
     * @param dataObjectFieldMapper 数据对象字段查询接口
     */
    public RuleGovernedResourceAdapter(
            SimpleEntityGovernedResourceAdapter.EntityStore<RuleDefinition>
                    store,
            GovernanceSecretCodec secretCodec,
            RuleLifecycleService lifecycleService,
            RuleDraftService draftService,
            RuleDefinitionContentMapper contentMapper,
            RuleDefinitionInputFieldMapper inputMapper,
            RuleDefinitionOutputFieldMapper outputMapper,
            RuleDataObjectFieldMapper dataObjectFieldMapper) {
        super(new SimpleEntityGovernedResourceAdapter<>(
                GovernanceResourceTypes.RULE,
                RuleDefinition.class,
                store,
                RuleDefinition::getId,
                RuleDefinition::setId,
                RuleDefinition::getStatus,
                RuleDefinition::setStatus,
                Set.of("ruleCode", "ruleName", "modelType"),
                Set.of(),
                secretCodec));
        this.lifecycleService = lifecycleService;
        this.draftService = draftService;
        this.contentMapper = contentMapper;
        this.inputMapper = inputMapper;
        this.outputMapper = outputMapper;
        this.dataObjectFieldMapper = dataObjectFieldMapper;
    }

    /**
     * 记录实际发布的业务版本，在生产指针保持原版本时仍能准确保存本次发布身份。
     *
     * @param applied 主记录的实际写入结果
     * @return 供审批比对和应用的配置快照
     */
    @Override
    public ResourceSnapshot loadApplied(AppliedResource applied) {
        ResourceSnapshot snapshot = loadEffective(applied.resourceId());
        if (!"ACTIVE".equals(applied.effectiveStatus()) || applied.artifactId() == null) return snapshot;
        Map<String, Object> value = CanonicalJson.readMap(snapshot.snapshotJson());
        // The native publisher preserves the latest production row when another business line is covered.
        value.put("publishedVersion", applied.versionNo());
        return new ResourceSnapshot(CanonicalJson.write(value), snapshot.effectiveStatus(), snapshot.secretPayloadCiphertext(), snapshot.secretDigest());
    }

    /**
     * 汇总规则配置依赖，并将普通对象字段引用定位到所属治理对象。
     *
     * @param draft 待处理的资源草稿快照
     * @return 带引用路径和目标主键的依赖列表
     */
    @Override
    public List<ResourceDependencyRef> collectDependencies(
            ResourceSnapshot draft) {
        List<ResourceDependencyRef> resolved = new ArrayList<>();
        for (ResourceDependencyRef dependency
                : super.collectDependencies(draft)) {
            resolved.add(resolveGovernedRoot(dependency));
        }
        return resolved;
    }

    /**
     * 按审批动作检查规则快照，默认重新核验待审修订。
     *
     * @param draft 待处理的资源草稿快照
     * @param action 本次申请的生命周期动作
     * @return 预检问题列表，通过时为空
     */
    @Override
    public List<GovernanceIssue> validate(ResourceSnapshot draft,
                                          String action) {
        return validateSubmitted(draft, action, null);
    }

    /**
     * 校验规则及评审摘要。锁内已检查的同一修订可复用，删除和停用跳过发布预检。
     *
     * @param draft 待处理的资源草稿快照
     * @param action 本次申请的生命周期动作
     * @param justReviewed 刚执行过预检的规则修订，可为空
     * @return 预检问题列表，通过时为空
     */
    List<GovernanceIssue> validateSubmitted(ResourceSnapshot draft, String action, RuleRevision justReviewed) {
        List<GovernanceIssue> issues = new ArrayList<>(super.validate(draft));
        if ("DELETE".equals(action) || "DISABLE".equals(action)) {
            return issues;
        }
        Map<String, Object> snapshot = CanonicalJson.readMap(
                draft.snapshotJson());
        Long definitionId = longValue(snapshot.get("id"));
        Long revisionId = longValue(snapshot.get("_ruleRevisionId"));
        if (definitionId == null || revisionId == null) {
            return issues;
        }
        if (justReviewed != null && definitionId.equals(justReviewed.getDefinitionId())
                && revisionId.equals(justReviewed.getId()) && RuleRevisionState.REVIEW.name().equals(justReviewed.getState())
                && justReviewed.getContentDigest() != null) {
            return issues;
        }
        RuleRevision review = lifecycleService.listRevisions(definitionId)
                .stream()
                .filter(revision -> RuleRevisionState.REVIEW.name()
                        .equals(revision.getState()) && revisionId.equals(revision.getId()))
                .findFirst()
                .orElse(null);
        if (review == null) {
            return issues;
        }
        RulePreflightReport report = lifecycleService.preflightReport(
                definitionId, review.getId());
        if (report == null || !report.isValid()
                || !Objects.equals(review.getContentDigest(),
                report.getContentDigest())) {
            issues.add(GovernanceIssue.error(
                    "RULE_REVIEW_PREFLIGHT_CHANGED",
                    "REVIEW 内容或依赖已变化，审批将转为冲突并生成新的 DRAFT",
                    GovernanceResourceTypes.RULE, definitionId,
                    "$.revision"));
        }
        return issues;
    }

    /**
     * 读取规则定义或修订的快照主键。
     *
     * @param value 待检查的字段值
     * @return 长整型主键，无法解析时为 null
     */
    private Long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            return null;
        }
        try {
            return Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * 区分对象根、普通字段与固定版本依赖，避免主键重号造成错误归属。
     *
     * @param dependency 待判断的资源引用
     * @return 已归到对象主键的依赖或原始引用
     */
    private ResourceDependencyRef resolveGovernedRoot(
            ResourceDependencyRef dependency) {
        if (dependency.versionSelection() != null || "DATA_OBJECT_ROOT".equals(dependency.refType()) || dataObjectFieldMapper == null
                || !GovernanceResourceTypes.DATA_OBJECT.equals(
                dependency.targetResourceType())
                || !DataObjectGovernanceReferences.isFieldReferencePath(dependency.referencePath())) {
            return dependency;
        }
        RuleDataObjectField field = dataObjectFieldMapper.selectById(
                dependency.targetResourceId());
        if (field == null || field.getObjectId() == null) {
            return dependency;
        }
        return new ResourceDependencyRef(
                GovernanceResourceTypes.DATA_OBJECT,
                field.getObjectId(), GovernanceResourceTypes.DATA_OBJECT,
                dependency.referencePath(), dependency.relationType(),
                dependency.required());
    }

    /**
     * 补入规则设计内容和按排序号及主键排列的输入输出字段。
     *
     * @param resourceId 业务资源主键
     * @param snapshot 本次操作的资源快照
     */
    @Override
    protected void enrichSnapshot(Long resourceId,
                                  Map<String, Object> snapshot) {
        RuleDefinitionContent content = contentMapper.selectOne(
                new LambdaQueryWrapper<RuleDefinitionContent>()
                        .eq(RuleDefinitionContent::getDefinitionId,
                                resourceId)
                        .last("LIMIT 1"));
        snapshot.put("content", content);
        snapshot.put("inputFieldsJson", inputMapper.selectList(
                new LambdaQueryWrapper<RuleDefinitionInputField>()
                        .eq(RuleDefinitionInputField::getDefinitionId,
                                resourceId)
                        .orderByAsc(
                                RuleDefinitionInputField::getSortOrder)
                        .orderByAsc(RuleDefinitionInputField::getId)));
        snapshot.put("outputFieldsJson", outputMapper.selectList(
                new LambdaQueryWrapper<RuleDefinitionOutputField>()
                        .eq(RuleDefinitionOutputField::getDefinitionId,
                                resourceId)
                        .orderByAsc(
                                RuleDefinitionOutputField::getSortOrder)
                        .orderByAsc(RuleDefinitionOutputField::getId)));
    }

    /**
     * 排除规则正文和输入输出字段对所属定义的内部关联。
     *
     * @param dependency 待判断的资源引用
     * @return 路径指向本定义的归属主键时为 true
     */
    @Override
    protected boolean isOwnershipReference(
            ResourceDependencyRef dependency) {
        String path = dependency.referencePath();
        return "$.content.definitionId".equals(path)
                || isCollectionOwnershipReference(
                dependency, "inputFieldsJson", "definitionId")
                || isCollectionOwnershipReference(
                dependency, "outputFieldsJson", "definitionId");
    }

    /**
     * 按当前定义主键保存设计内容，按快照顺序重建输入和输出字段。
     *
     * @param resourceId 业务资源主键
     * @param snapshot 本次操作的资源快照
     */
    @Override
    protected void applyAggregate(Long resourceId,
                                  Map<String, Object> snapshot) {
        RuleDefinitionContent content = JSON.parseObject(
                JSON.toJSONString(snapshot.get("content")),
                RuleDefinitionContent.class);
        if (content != null) {
            RuleDefinitionContent current = contentMapper.selectOne(
                    new LambdaQueryWrapper<RuleDefinitionContent>()
                            .eq(RuleDefinitionContent::getDefinitionId,
                                    resourceId)
                            .last("LIMIT 1"));
            content.setDefinitionId(resourceId);
            if (current == null) {
                content.setId(null);
                contentMapper.insert(content);
            } else {
                content.setId(current.getId());
                contentMapper.updateById(content);
            }
        }
        inputMapper.delete(new LambdaQueryWrapper<
                        RuleDefinitionInputField>()
                .eq(RuleDefinitionInputField::getDefinitionId,
                        resourceId));
        outputMapper.delete(new LambdaQueryWrapper<
                        RuleDefinitionOutputField>()
                .eq(RuleDefinitionOutputField::getDefinitionId,
                        resourceId));
        List<RuleDefinitionInputField> inputs = JSON.parseArray(
                JSON.toJSONString(snapshot.get("inputFieldsJson")),
                RuleDefinitionInputField.class);
        if (inputs != null) {
            for (int index = 0; index < inputs.size(); index++) {
                RuleDefinitionInputField input = inputs.get(index);
                input.setId(null);
                input.setDefinitionId(resourceId);
                input.setSortOrder(index);
                inputMapper.insert(input);
            }
        }
        List<RuleDefinitionOutputField> outputs = JSON.parseArray(
                JSON.toJSONString(snapshot.get("outputFieldsJson")),
                RuleDefinitionOutputField.class);
        if (outputs != null) {
            for (int index = 0; index < outputs.size(); index++) {
                RuleDefinitionOutputField output = outputs.get(index);
                output.setId(null);
                output.setDefinitionId(resourceId);
                output.setSortOrder(index);
                outputMapper.insert(output);
            }
        }
    }

    /**
     * 删除时先下线发布记录再软删除，避免下线状态覆盖删除标记。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    public AppliedResource apply(ApprovalApplyContext context) {
        if (!"DELETE".equals(context.action())) return super.apply(context);
        // 下线先于删除投影，避免下线把 status=-1 重写成 status=2。
        RuleRevision retired = lifecycleService.offlineForDeletion(context.resourceId(),
                lifecycleAction(context.actor()));
        AppliedResource deleted = super.apply(context);
        return new AppliedResource(deleted.resourceId(), deleted.versionNo(),
                deleted.effectiveStatus(), retired == null ? null : retired.getArtifactId());
    }

    /**
     * 停用时下线已发布修订，其他可发布动作执行审核发布并记录制品身份。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @param applied 主记录的实际写入结果
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    protected AppliedResource afterAggregateApplied(
            ApprovalApplyContext context, AppliedResource applied) {
        if ("DELETE".equals(context.action())) return applied;
        if ("DISABLE".equals(context.action())) {
            Long artifactId = offlinePublished(applied.resourceId());
            return new AppliedResource(applied.resourceId(),
                    applied.versionNo(), applied.effectiveStatus(),
                    artifactId);
        }
        RuleRevision published = approveAndPublish(
                applied.resourceId(), context.snapshot(),
                context.actor(), context.requestId(), context);
        String effectiveStatus = published != null
                && RuleRevisionState.PUBLISHED.name()
                .equals(published.getState())
                ? "ACTIVE" : applied.effectiveStatus();
        return new AppliedResource(applied.resourceId(),
                published == null ? applied.versionNo() : lifecycleService.publishedBusinessVersion(applied.resourceId(), published.getId()), effectiveStatus,
                published == null ? null : published.getArtifactId());
    }

    /**
     * 兼容没有统一申请主键的历史评审终止回调。
     *
     * @param resourceId 业务资源主键
     * @param effectiveSnapshot 原有生效快照
     * @param actor 当前操作人标识
     * @param comment 本次操作说明
     * @param terminalStatus 申请最终状态
     */
    @Override
    public void onApprovalTerminated(Long resourceId,
                                     ResourceSnapshot effectiveSnapshot,
                                     String actor,
                                     String comment,
                                     String terminalStatus) {
        onApprovalTerminated(resourceId, effectiveSnapshot, actor, comment, terminalStatus, null);
    }

    /**
     * 终止对应申请的评审并基于其修订重建可编辑草稿，旧申请无对应评审时恢复生效投影。
     *
     * @param resourceId 业务资源主键
     * @param effectiveSnapshot 原有生效快照
     * @param actor 当前操作人标识
     * @param comment 本次操作说明
     * @param terminalStatus 申请最终状态
     * @param requestId 审批申请主键
     */
    @Override
    public void onApprovalTerminated(Long resourceId, ResourceSnapshot effectiveSnapshot,
                                     String actor, String comment, String terminalStatus, Long requestId) {
        RuleRevision review = lifecycleService.listRevisions(resourceId)
                .stream()
                .filter(revision -> RuleRevisionState.REVIEW.name()
                        .equals(revision.getState()) && (requestId == null || requestId.equals(revision.getGovernanceRequestId())))
                .findFirst()
                .orElse(null);
        if (review != null) {
            RuleLifecycleActionRequest action =
                    new RuleLifecycleActionRequest();
            action.setComment(comment == null || comment.isBlank()
                    ? "统一审批已终止：" + terminalStatus
                    : comment);
            RuleRevision rejected = lifecycleService.returnToDraft(
                    review.getId(), action);
            RuleDraftSourceRequest source = new RuleDraftSourceRequest();
            source.setSourceType(RuleDraftSourceType.REVISION);
            source.setSourceId(rejected.getId());
            lifecycleService.createDraftFromSource(resourceId, source);
            return;
        }
        if (requestId == null) restoreProjection(resourceId, effectiveSnapshot);
    }

    /**
     * 根据申请定位修订，必要时从稳定版本新建草稿，并依次完成尚未进行的提交、审批和发布。
     *
     * @param definitionId 规则定义主键
     * @param snapshot 本次操作的资源快照
     * @param actor 当前操作人标识
     * @param requestId 审批申请主键
     * @param context 审批动作、目标版本和待应用快照
     * @return 完成生命周期操作后的规则修订
     */
    private RuleRevision approveAndPublish(
                                           Long definitionId,
                                           ResourceSnapshot snapshot,
                                           String actor, Long requestId, ApprovalApplyContext context) {
        RuleLifecycleActionRequest action =
                lifecycleAction(actor);
        List<RuleRevision> revisions =
                lifecycleService.listRevisions(definitionId);
        RuleRevision revision = requestId == null ? null : revisions.stream()
                .filter(item -> requestId.equals(item.getGovernanceRequestId()))
                .findFirst().orElse(null);
        if (revision == null && context.sourceVersionId() == null) revision = latestTransient(revisions);
        if (revision == null) {
            RuleRevision base = latestStable(revisions);
            revision = lifecycleService.createDraft(
                    definitionId, base == null ? null : base.getId());
        }
        if (RuleRevisionState.DRAFT.name()
                .equals(revision.getState())) {
            revision = synchronizeDraft(
                    definitionId, revision, snapshot);
            if (context.reuseVersion()) {
                var source = governanceVersions.selectById(context.sourceVersionId());
                if (source == null || !"RULE".equals(source.getResourceType()) || !definitionId.equals(source.getResourceId()))
                    throw new IllegalArgumentException("规则恢复来源不匹配");
                lifecycleService.configureRestoreBusinessVersion(revision, context.nextVersionNo());
            } else if (context.isolatedPublication()) {
                // 从统一版本管理创建的规则草稿也须让原生发布绑定保留生产指针。
                lifecycleService.configureIndependentVersion(revision);
            }
        }
        if (RuleRevisionState.DRAFT.name()
                .equals(revision.getState())) {
            revision = lifecycleService.submit(
                    revision.getId(), action);
        }
        if (RuleRevisionState.REVIEW.name()
                .equals(revision.getState())) {
            revision = lifecycleService.approve(
                    revision.getId(), action);
        }
        if (RuleRevisionState.APPROVED.name()
                .equals(revision.getState())) {
            revision = lifecycleService.publish(
                    revision.getId(), action);
        }
        return revision;
    }

    /**
     * 按修订乐观锁同步设计器模型与 OpenAPI 配置。
     *
     * @param definitionId 规则定义主键
     * @param revision 本次审批定位到的草稿修订
     * @param snapshot 本次操作的资源快照
     * @return 保存后的修订，缺少可同步内容时返回原修订
     */
    private RuleRevision synchronizeDraft(
            Long definitionId,
            RuleRevision revision,
            ResourceSnapshot snapshot) {
        if (draftService == null || snapshot == null) {
            return revision;
        }
        Map<String, Object> aggregate =
                com.hengshucredit.rule.server.artifact.CanonicalJson
                        .readMap(snapshot.snapshotJson());
        RuleDefinitionContent content = JSON.parseObject(
                JSON.toJSONString(aggregate.get("content")),
                RuleDefinitionContent.class);
        if (content == null || content.getModelJson() == null) {
            return revision;
        }
        RuleDraftSaveRequest save =
                new RuleDraftSaveRequest();
        save.setDefinitionId(definitionId);
        save.setRevisionId(revision.getId());
        save.setLockVersion(revision.getLockVersion() == null
                ? 0 : revision.getLockVersion());
        save.setModelJson(content.getModelJson());
        save.setOpenApiConfigJson(
                content.getOpenApiConfigJson());
        save.setUpdateOpenApiConfig(true);
        return draftService.save(save).getRevision();
    }

    /**
     * 通知原生生命周期服务下线当前发布规则。
     *
     * @param definitionId 规则定义主键
     * @return 被下线的制品 ID，未找到时为空
     */
    private Long offlinePublished(Long definitionId) {
        RuleRevision offline = lifecycleService.offlinePublished(definitionId,
                lifecycleAction("统一生命周期审批"));
        return offline == null ? null : offline.getArtifactId();
    }

    /**
     * 为历史申请查找唯一可推进的候选，优先保留已提交的修订，候选含糊时拒绝猜测。
     *
     * @param revisions 当前定义的修订列表
     * @return 可推进的修订，没有时为空
     */
    private RuleRevision latestTransient(
            List<RuleRevision> revisions) {
        List<RuleRevision> candidates = revisions.stream()
                .filter(revision ->
                        RuleRevisionState.DRAFT.name()
                                .equals(revision.getState())
                                || RuleRevisionState.REVIEW.name()
                                .equals(revision.getState())
                                || RuleRevisionState.APPROVED.name()
                                .equals(revision.getState()))
                .toList();
        // Legacy approvals may predate governanceRequestId. Never pick a newer unrelated draft.
        List<RuleRevision> frozen = candidates.stream()
                .filter(item -> !RuleRevisionState.DRAFT.name().equals(item.getState())).toList();
        if (frozen.size() == 1) return frozen.get(0);
        if (candidates.size() > 1) throw new IllegalStateException("存在多个候选草稿，审批必须绑定明确的规则修订");
        return candidates.isEmpty() ? null : candidates.get(0);
    }

    /**
     * 在既有次序中选取可作为新草稿基础的稳定记录。
     *
     * @param revisions 按新旧顺序提供的修订列表
     * @return 首个已批准、已发布或已下线的修订，未找到时为空
     */
    private RuleRevision latestStable(
            List<RuleRevision> revisions) {
        return revisions.stream()
                .filter(revision ->
                        RuleRevisionState.APPROVED.name()
                                .equals(revision.getState())
                                || RuleRevisionState.PUBLISHED.name()
                                .equals(revision.getState())
                                || RuleRevisionState.OFFLINE.name()
                                .equals(revision.getState()))
                .findFirst()
                .orElse(null);
    }

    /**
     * 将统一审批结论和影响确认说明传给原生生命周期操作。
     *
     * @param actor 当前操作人标识
     * @return 附审批人及发布说明的操作请求
     */
    private RuleLifecycleActionRequest lifecycleAction(String actor) {
        RuleLifecycleActionRequest request =
                new RuleLifecycleActionRequest();
        request.setComment("统一生命周期审批通过：" + actor);
        request.setForcePublishReason(
                "统一审批已确认本次 Schema 与依赖影响");
        return request;
    }
}
