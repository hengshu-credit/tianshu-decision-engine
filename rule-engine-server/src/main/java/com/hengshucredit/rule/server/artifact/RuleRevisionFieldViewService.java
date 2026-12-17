package com.hengshucredit.rule.server.artifact;

import com.hengshucredit.rule.model.dto.RuleRevisionFieldView;
import com.hengshucredit.rule.model.dto.RuleValidationIssue;
import com.hengshucredit.rule.model.entity.DecisionArtifact;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.server.mapper.DecisionArtifactMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionMapper;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import com.hengshucredit.rule.server.service.RuleFieldAnalyzer;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Locale;

/** 为规则修订详情生成字段视图。草稿按当前配置分析，其他修订只展示通过归属与摘要校验的冻结快照。 */
@Service
public class RuleRevisionFieldViewService {
    @Resource private RuleDefinitionMapper definitionMapper;
    @Resource private RuleRevisionMapper revisionMapper;
    @Resource private DecisionArtifactMapper artifactMapper;
    @Resource private RuleFieldAnalyzer fieldAnalyzer;
    @Resource private PublishedRuleFieldSnapshotResolver snapshotResolver;
    @Resource private com.hengshucredit.rule.server.service.RuleReferenceNamespaceGuard namespaceGuard;

    /**
     * 先确认修订属于当前定义，再根据状态选择字段来源。引用空间未迁移或快照无效时返回可展示的诊断。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @return 带来源、字段、属性约束和可用性的修订视图
     */
    public RuleRevisionFieldView getFields(Long definitionId, Long revisionId) {
        if (definitionId == null || revisionId == null || definitionId <= 0 || revisionId <= 0) {
            throw new IllegalArgumentException("规则 ID 和修订 ID 必须为正整数");
        }
        RuleDefinition definition = loadDefinition(definitionId);
        RuleRevision revision = loadRevision(revisionId);
        if (definition == null || revision == null || !definitionId.equals(revision.getDefinitionId())) {
            throw new IllegalArgumentException("规则修订不存在或不属于当前规则");
        }
        RuleRevisionFieldView view = new RuleRevisionFieldView();
        view.setDefinitionId(String.valueOf(definitionId));
        view.setRevisionId(String.valueOf(revisionId));
        view.setRevisionNo(revision.getRevisionNo());
        view.setRevisionState(revision.getState());
        view.setStatus("AVAILABLE");
        RuleFieldAnalyzer.ResolvedFields fields;
        if ("DRAFT".equals(revision.getState())) {
            view.setSource("DRAFT_ANALYSIS");
            view.setReferenceNamespace("CURRENT_ENVIRONMENT");
            view.setValidationSource("CURRENT_CONFIGURATION");
            view.setModelType(definition.getModelType());
            try {
                var proof = namespaceGuard.inspectNamespace(definition, "REVISION", revision.getId());
                if (proof.imported()) {
                    view.setReferenceNamespace("ARTIFACT_SOURCE");
                    return unavailable(view, "UNAVAILABLE", "DRAFT_REFERENCE_NAMESPACE_UNAVAILABLE",
                            "该草稿包含尚未迁移的来源环境引用，不能用当前同号字段解析。请先通过离线迁移完成明确资源绑定。");
                }
            } catch (com.hengshucredit.rule.server.common.RuleGovernanceException unavailableOrigin) {
                return unavailable(view, "UNAVAILABLE", "DRAFT_REFERENCE_NAMESPACE_UNAVAILABLE", unavailableOrigin.getMessage());
            }
            try {
                if (revision.getModelJson() == null || revision.getModelJson().isBlank()
                        || CanonicalJson.readMap(revision.getModelJson()) == null) {
                    throw new IllegalArgumentException("草稿尚未保存有效的规则 JSON 对象");
                }
                fields = analyzeDraft(definition, revision);
            } catch (IllegalArgumentException invalidDraft) {
                return unavailable(view, "INVALID", "DRAFT_FIELD_ANALYSIS_INVALID", "草稿字段解析失败：" + invalidDraft.getMessage());
            }
        } else {
            view.setSource("FROZEN_ARTIFACT");
            view.setReferenceNamespace("ARTIFACT_SOURCE");
            view.setValidationSource("FROZEN_REFERENCE_IDS");
            view.setArtifactId(revision.getArtifactId() == null ? null : String.valueOf(revision.getArtifactId()));
            if (revision.getArtifactId() == null) {
                return unavailable(view, "UNAVAILABLE", "FROZEN_REVISION_FIELD_SNAPSHOT_MISSING",
                        "该修订未保存字段快照制品，无法展示其冻结字段；当前工作区字段不能替代此修订。");
            }
            DecisionArtifact artifact = loadArtifact(revision.getArtifactId());
            fields = snapshotResolver.resolveRevision(revision, artifact);
            view.setModelType(fields.getSnapshotModelType());
            if (artifact != null) view.setArtifactDigest(artifact.getArtifactDigest());
        }
        view.setInputFields(rows(fields.getInputFields()));
        view.setOutputFields(rows(fields.getOutputFields()));
        view.setInputPropertySchemas(fields.getInputPropertySchemas());
        view.setOutputPropertySchemas(fields.getOutputPropertySchemas());
        view.setLocalOutputNames(fields.getLocalOutputNames());
        view.setDiagnostics(diagnostics(fields.getDiagnostics(), revisionId));
        if (fields.getDiagnostics().stream().anyMatch(issue -> "ERROR".equals(issue.getSeverity()))) {
            boolean missing = fields.getDiagnostics().stream().anyMatch(issue -> "FROZEN_REVISION_FIELD_SNAPSHOT_MISSING".equals(issue.getCode()));
            view.setStatus(missing ? "UNAVAILABLE" : "INVALID");
            if (missing) view.setSource("UNAVAILABLE");
        }
        return view;
    }

    /**
     * 将字段或诊断对象转换为展示映射，并保留大整数主键的精确值。
     *
     * @param fields 待展示的字段或诊断集合
     * @return 按原顺序排列的展示记录
     */
    private List<Map<String, Object>> rows(List<?> fields) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Object field : fields) rows.add(exactIdentity(CanonicalJson.readMap(CanonicalJson.write(field))));
        return rows;
    }

    /**
     * 为诊断补充缺失的修订主键并递归处理明细中的标识。
     *
     * @param issues 字段分析产生的问题列表
     * @param revisionId 规则修订主键
     * @return 可安全传给前端的诊断列表
     */
    private List<Map<String, Object>> diagnostics(List<RuleValidationIssue> issues, Long revisionId) {
        List<Map<String, Object>> result = rows(issues);
        for (Map<String, Object> issue : result) {
            if (issue.get("revisionId") == null) issue.put("revisionId", String.valueOf(revisionId));
            stringifyDetailIds(issue.get("details"));
        }
        return result;
    }

    /**
     * 递归将明细中以 ID 或 IDs 结尾的数值标识转为字符串，避免浏览器丢失精度。
     *
     * @param value 待就地处理的对象或数组
     */
    @SuppressWarnings("unchecked")
    private void stringifyDetailIds(Object value) {
        if (value instanceof Map<?, ?> raw) {
            Map<String, Object> details = (Map<String, Object>) raw;
            details.replaceAll((key, item) -> {
                String name = key.toLowerCase(Locale.ROOT);
                if (name.endsWith("id") && item instanceof Number) return String.valueOf(item);
                if (name.endsWith("ids") && item instanceof List<?> ids) {
                    return ids.stream().map(id -> id instanceof Number ? String.valueOf(id) : id).toList();
                }
                stringifyDetailIds(item);
                return item;
            });
        } else if (value instanceof List<?> items) {
            items.forEach(this::stringifyDetailIds);
        }
    }

    /**
     * 将视图顶层的业务主键统一写成字符串，保留其他字段原值。
     *
     * @param values 字段或诊断的属性映射
     * @return 原地更新后的展示记录
     */
    private Map<String, Object> exactIdentity(Map<String, Object> values) {
        for (String key : Set.of("id", "definitionId", "varId", "resourceId", "revisionId")) {
            if (values.get(key) != null) values.put(key, String.valueOf(values.get(key)));
        }
        return values;
    }

    /**
     * 无法可靠展示字段时标注状态与来源，并附加修订级错误。
     *
     * @param view 已填写修订身份的视图
     * @param status 不可用或无效的状态码
     * @param code 诊断编码
     * @param message 供使用者查看的原因
     * @return 补充诊断后的原视图
     */
    private RuleRevisionFieldView unavailable(RuleRevisionFieldView view, String status, String code, String message) {
        view.setStatus(status);
        if ("UNAVAILABLE".equals(status)) view.setSource("UNAVAILABLE");
        view.setDiagnostics(diagnostics(List.of(RuleValidationIssue.error(code, "$.ruleFields", "RULE",
                Long.valueOf(view.getDefinitionId()), message)), Long.valueOf(view.getRevisionId())));
        return view;
    }

    /**
     * 查询修订所属规则，用于验证归属和获取草稿设计器类型。
     *
     * @param id 规则定义主键
     * @return 规则定义记录
     */
    protected RuleDefinition loadDefinition(Long id) { return definitionMapper.selectById(id); }
    /**
     * 取得指定修订的状态和制品引用。
     *
     * @param id 修订主键
     * @return 规则修订记录
     */
    protected RuleRevision loadRevision(Long id) { return revisionMapper.selectById(id); }
    /**
     * 查询历史字段来源，供冻结快照解析器校验。
     *
     * @param id 修订记录中的制品主键
     * @return 对应制品实体
     */
    protected DecisionArtifact loadArtifact(Long id) { return artifactMapper.selectById(id); }
    /**
     * 按当前项目与设计器类型分析草稿，再补充导入时保留的字段标签。
     *
     * @param definition 规则定义及所属项目字段
     * @param revision 待分析的规则修订
     * @return 草稿自身配置对应的字段分析结果
     */
    protected RuleFieldAnalyzer.ResolvedFields analyzeDraft(RuleDefinition definition, RuleRevision revision) {
        return com.hengshucredit.rule.server.service.ImportedRuleFieldLabels.apply(revision.getImportFieldLabelsJson(),
                fieldAnalyzer.resolveFields(definition.getId(),revision.getModelJson(),definition.getModelType(),definition.getProjectId()));
    }
}
