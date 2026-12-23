package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.dto.GovernanceDraftRequest;
import com.hengshucredit.rule.model.dto.GovernanceSubmitRequest;
import com.hengshucredit.rule.model.dto.RuleLifecycleActionRequest;
import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import com.hengshucredit.rule.server.governance.GovernanceResourceTypes;
import com.hengshucredit.rule.server.governance.GovernedResourceAdapterRegistry;
import com.hengshucredit.rule.server.governance.ResourceSnapshot;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import com.hengshucredit.rule.model.dto.RuleDesignerPublishRequest;
import com.hengshucredit.rule.model.entity.RuleVersionBinding;
import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import jakarta.annotation.Resource;
import java.util.Objects;

/** 将规则修订与统一审批单绑定到同一事务。若审批申请创建或绑定失败，修订送审也回滚。 */
@Service
public class RuleGovernanceSubmissionService {

    private final RuleLifecycleService lifecycleService;
    private final GovernanceApprovalService approvalService;
    private final GovernedResourceAdapterRegistry adapterRegistry;
    private final ConsoleOperatorResolver operatorResolver;
    private final RuleRevisionMapper revisionMapper;
    @Resource private RuleVersionBindingService versionService;
    @Resource private RuleFieldAnalyzer fieldAnalyzer;
    @Resource private RuleDefinitionService definitionService;
    @Resource private RulePublicationValidator publicationValidator;

    /**
     * 在规则锁内核对两处并发变化。lockVersion 保护待送审的草稿，
     * targetGeneration 保护将被覆盖的正式版本。预检和版本图校验通过后才建单。
     *
     * @param definitionId 规则定义主键
     * @param request NEW 和 NEW_FIXED 不指定目标，OVERWRITE 使用版本列表中的绑定 ID 和代次
     * @return 送审修订，含关联审批单 ID
     * @throws IllegalStateException 草稿或目标代次已变化时要求调用方重新读取
     */
    @Transactional
    public RuleRevision submitDesigner(Long definitionId, RuleDesignerPublishRequest request) {
        if (request == null || request.getRevisionId() == null || request.getLockVersion() == null
                || !("NEW".equals(request.getPublishMode()) || "NEW_FIXED".equals(request.getPublishMode())
                || "OVERWRITE".equals(request.getPublishMode())))
            throw new IllegalArgumentException("请选择有效草稿和发布方式");
        lifecycleService.lockDefinition(definitionId);
        RuleRevision revision = lifecycleService.requireEditableDraft(definitionId, request.getRevisionId());
        if (!Objects.equals(revision.getLockVersion(), request.getLockVersion()))
            throw new IllegalStateException("草稿已变化，请重新保存并提交");
        if ("OVERWRITE".equals(request.getPublishMode())) {
            RuleVersionBinding target = versionService.requireBinding(definitionId, request.getTargetVersionId());
            if (!Objects.equals(target.getGeneration(), request.getTargetGeneration()))
                throw new IllegalStateException("覆盖目标已变化，请重新选择版本");
        } else if (request.getTargetVersionId() != null || request.getTargetGeneration() != null) {
            throw new IllegalArgumentException("新增版本不能指定覆盖目标");
        }
        boolean reserved = revision.getTargetVersionId() != null && Long.valueOf(0).equals(revision.getTargetGeneration());
        if (reserved && !java.util.Objects.equals(revision.getPublishMode(), request.getPublishMode())
                && !"NEW".equals(request.getPublishMode()))
            throw new IllegalArgumentException("此迁移草稿已被固定引用，请发布到导入时预留的版本");
        if (!reserved && !("NEW_FIXED".equals(revision.getPublishMode()) && "NEW".equals(request.getPublishMode()))) {
            revision.setPublishMode(request.getPublishMode());
            revision.setTargetVersionId(request.getTargetVersionId()); revision.setTargetGeneration(request.getTargetGeneration());
        }
        lifecycleService.persistRevisionSnapshot(revision);
        RuleLifecycleActionRequest action = new RuleLifecycleActionRequest(); action.setComment(request.getComment());
        // submit 在规则锁内完成当前修订的预检和固定用例门禁，并回填本次字段契约。
        RuleRevision review = lifecycleService.submit(revision.getId(), action);
        publicationValidator.validateVersionGraph(review);
        return createApproval(review, action);
    }

    /**
     * 由 Spring 组装规则侧和统一审批侧的协作对象。
     *
     * @param lifecycleService 校验和变更修订状态
     * @param approvalService 创建并提交审批单
     * @param adapterRegistry 提供规则的生效快照
     * @param operatorResolver 解析提交人身份
     * @param revisionMapper 将审批单主键写回修订
     */
    public RuleGovernanceSubmissionService(
            RuleLifecycleService lifecycleService,
            GovernanceApprovalService approvalService,
            GovernedResourceAdapterRegistry adapterRegistry,
            ConsoleOperatorResolver operatorResolver,
            RuleRevisionMapper revisionMapper) {
        this.lifecycleService = lifecycleService;
        this.approvalService = approvalService;
        this.adapterRegistry = adapterRegistry;
        this.operatorResolver = operatorResolver;
        this.revisionMapper = revisionMapper;
    }

    /**
     * 从修订生命周期入口送审，沿用修订已保存的发布设置。
     *
     * @param revisionId 待送审的草稿主键
     * @param action 送审说明等操作信息
     * @return 已绑定统一审批单的修订
     */
    @Transactional
    public RuleRevision submit(
            Long revisionId,
            RuleLifecycleActionRequest action) {
        return createApproval(lifecycleService.submit(revisionId, action), action);
    }

    /**
     * 冻结所选修订的脚本、接口配置和字段，避免误用另一份草稿最后写入的工作区投影。
     * 覆盖时把业务版本绑定转换为审批系统的当前已发布快照，供生效时检查并发变化。
     *
     * @param revision 已完成规则侧送审检查的修订
     * @param action 申请说明，空白时使用修订号构造默认说明
     * @return 已回填治理申请 ID 的同一修订
     */
    private RuleRevision createApproval(RuleRevision revision, RuleLifecycleActionRequest action) {
        String actor = operatorResolver.resolve();
        ResourceSnapshot snapshot = adapterRegistry
                .require(GovernanceResourceTypes.RULE)
                .loadEffective(revision.getDefinitionId());
        Map<String, Object> value =
                CanonicalJson.readMap(snapshot.snapshotJson());
        // A different draft may own the compatibility projection; freeze the selected revision instead.
        if (fieldAnalyzer != null && definitionService != null) {
            var definition = definitionService.getById(revision.getDefinitionId());
            var fields = ImportedRuleFieldLabels.apply(revision.getImportFieldLabelsJson(), fieldAnalyzer.resolveFields(
                    definition.getId(),revision.getModelJson(),definition.getModelType(),definition.getProjectId()));
            RuleDefinitionContent content = new RuleDefinitionContent();
            content.setDefinitionId(revision.getDefinitionId()); content.setModelJson(revision.getModelJson());
            content.setCompiledScript(revision.getCompiledScript()); content.setCompiledType(revision.getCompiledType());
            content.setOpenApiConfigJson(revision.getOpenApiConfigJson()); content.setCompileStatus(1);
            value.put("content", content); value.put("inputFieldsJson", fields.getInputFields()); value.put("outputFieldsJson", fields.getOutputFields());
        }
        value.put("_ruleRevisionId", revision.getId());
        snapshot = new ResourceSnapshot(CanonicalJson.write(value), snapshot.effectiveStatus(), snapshot.secretPayloadCiphertext(), snapshot.secretDigest());

        GovernanceDraftRequest draft =
                new GovernanceDraftRequest();
        draft.setResourceType(GovernanceResourceTypes.RULE);
        draft.setResourceId(revision.getDefinitionId());
        draft.setProjectId(longValue(value.get("projectId")));
        draft.setAction("UPDATE");
        draft.setPublishMode(revision.getPublishMode() == null ? "NEW" : revision.getPublishMode());
        if ("OVERWRITE".equals(draft.getPublishMode())) {
            RuleVersionBinding target = versionService.requireBinding(revision.getDefinitionId(), revision.getTargetVersionId());
            var head = com.hengshucredit.rule.server.governance.ResourceVersionLines.heads(
                    approvalService.versions("RULE", revision.getDefinitionId())).stream()
                    .filter(item -> Objects.equals(item.getDisplayVersion(), target.getVersionNo())
                            && com.hengshucredit.rule.server.governance.ResourceVersionLines.published(item))
                    .findFirst().orElseThrow(() -> new IllegalStateException("目标规则版本缺少公共版本快照，请刷新后重试"));
            draft.setTargetVersionId(head.getId()); draft.setExpectedTargetSnapshotId(head.getId());
        }
        draft.setSnapshotJson(snapshot.snapshotJson());
        draft.setEffectiveStatus(snapshot.effectiveStatus());
        draft.setSecretPayloadCiphertext(
                snapshot.secretPayloadCiphertext());
        draft.setSecretDigest(snapshot.secretDigest());
        draft.setChangeSummary(comment(action,
                "提交规则修订 v" + revision.getRevisionNo()));

        GovernanceApprovalRequest request =
                approvalService.createDraft(draft, actor);
        GovernanceSubmitRequest submit =
                new GovernanceSubmitRequest();
        submit.setComment(comment(action, "提交规则审批"));
        request = approvalService.submitReviewedRule(
                request.getId(), submit, actor, revision);
        revision.setGovernanceRequestId(request.getId());
        if (revisionMapper.updateById(revision) != 1) {
            throw new IllegalStateException(
                    "规则修订绑定统一审批申请失败");
        }
        return revision;
    }

    /**
     * 选择本次修订操作说明，用户未填写时使用默认摘要。
     *
     * @param action 包含提交意见的生命周期请求
     * @param fallback 缺省变更摘要
     * @return 去除首尾空白的说明或备用文本
     */
    private String comment(RuleLifecycleActionRequest action,
                           String fallback) {
        return action == null || action.getComment() == null
                || action.getComment().isBlank()
                ? fallback : action.getComment().trim();
    }

    /**
     * 从审批快照中读取兼容数值和字符串形式的标识。
     *
     * @param value 待检查的原始字段值
     * @return 转换后的长整数，无法取得有效主键时可为空
     */
    private Long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
