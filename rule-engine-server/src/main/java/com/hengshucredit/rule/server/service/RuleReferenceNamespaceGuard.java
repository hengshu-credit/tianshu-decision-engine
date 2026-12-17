package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.model.entity.RuleDefinitionVersion;
import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import com.hengshucredit.rule.model.entity.DecisionArtifact;
import com.hengshucredit.rule.model.entity.ArtifactDeployment;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.server.artifact.PublishedRuleFieldSnapshotResolver;
import com.hengshucredit.rule.server.common.RuleGovernanceException;
import com.hengshucredit.rule.model.dto.RuleValidationIssue;
import com.hengshucredit.rule.server.mapper.*;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 追溯修订、版本与制品来源，防止把导入制品中的外部主键当作当前环境资源重新编译或保存。 */
@Service
public class RuleReferenceNamespaceGuard {
    @Resource private RuleRevisionMapper revisionMapper;
    @Resource private RuleDefinitionVersionMapper versionMapper;
    @Resource private DecisionArtifactMapper artifactMapper;
    @Resource private RuleDefinitionContentMapper contentMapper;
    @Resource private ArtifactDeploymentMapper deploymentMapper;
    @Resource private PublishedRuleFieldSnapshotResolver snapshotResolver;

    /**
     * 供引用目录选择本地解析或冻结展示方式的来源结论。
     *
     * @param imported 是否发现导入来源
     * @param frozenSource 经核对的导入修订，纯本地时为空
     */
    public record NamespaceProof(boolean imported, RuleRevision frozenSource) { }

    /** 跟踪访问中的修订、已完成的分支和经过验证的制品摘要，避免循环及重复校验。 */
    private static final class Traversal {
        final Set<Long> path = new HashSet<>();
        final Set<Long> completed = new HashSet<>();
        final Map<Long, String> verifiedDigests = new HashMap<>();
        RuleRevision frozenSource;
        /**
         * 遍历完成后将发现的外部来源转换为可交付结论。
         *
         * @return 当前规则引用所属环境的核验结果
         */
        NamespaceProof proof() { return new NamespaceProof(frozenSource != null, frozenSource); }
    }

    /**
     * 对直接提供的修订强制要求本地引用，发现外部来源时要求先迁移资源。
     *
     * @param definition 规则定义及其项目归属
     * @param revision 待核验归属的规则修订
     */
    public void requireLocalNamespace(RuleDefinition definition, RuleRevision revision) {
        requireLocal(inspectNamespace(definition, revision));
    }

    /**
     * 沿当前修订的来源链追踪所引用的定义和制品。
     *
     * @param definition 规则定义及其项目归属
     * @param revision 待核验归属的规则修订
     * @return 本次来源核验结论
     */
    public NamespaceProof inspectNamespace(RuleDefinition definition, RuleRevision revision) {
        requireDefinition(definition);
        Traversal traversal = new Traversal();
        visitRevision(definition.getId(), revision, traversal);
        return traversal.proof();
    }

    /**
     * 按来源类别与主键检查是否允许在当前环境编辑和编译。
     *
     * @param definition 规则定义及其项目归属
     * @param sourceType 修订或版本等来源类型
     * @param sourceId 来源记录的稳定主键
     */
    public void requireLocalNamespace(RuleDefinition definition, String sourceType, Long sourceId) {
        requireLocal(inspectNamespace(definition, sourceType, sourceId));
    }

    /**
     * 为历史引用目录只读核对来源，保留外部主键的原始含义，禁止用当前同号资源替换。
     *
     * @param definition 规则定义及其项目归属
     * @param sourceType 修订或版本等来源类型
     * @param sourceId 来源记录的稳定主键
     * @return 所选来源及其上游的归属证明
     */
    public NamespaceProof inspectNamespace(RuleDefinition definition, String sourceType, Long sourceId) {
        requireDefinition(definition);
        if (sourceId == null || sourceId <= 0) throw unverifiable();
        Traversal traversal = new Traversal();
        switch (sourceType == null ? "" : sourceType) {
            case "REVISION" -> visitRevision(definition.getId(), loadRevision(sourceId), traversal);
            case "VERSION" -> visitVersion(definition.getId(), sourceId, traversal);
            case "WORKSPACE" -> {
                if (!definition.getId().equals(sourceId)) throw unverifiable();
                return inspectWorkspace(definition, loadContent(definition.getId()));
            }
            default -> throw unverifiable();
        }
        return traversal.proof();
    }

    /**
     * 以调用方已经加载的具体内容检查工作区，避免二次读取较新的投影。
     *
     * @param definition 规则定义及其项目归属
     * @param content 调用方实际读取的工作区内容
     */
    public void requireLocalWorkspace(RuleDefinition definition, RuleDefinitionContent content) {
        requireLocal(inspectWorkspace(definition, content));
    }

    /**
     * 逐个核对文本相同的候选修订，不能用内容相同证明本地归属。存在导入历史但缺少依据时拒绝判断。
     *
     * @param definition 规则定义及其项目归属
     * @param content 调用方实际读取的工作区内容
     * @return 当前工作区的引用来源
     */
    private NamespaceProof inspectWorkspace(RuleDefinition definition, RuleDefinitionContent content) {
        requireDefinition(definition);
        if (content != null && !definition.getId().equals(content.getDefinitionId())) throw unverifiable();
        List<RuleRevision> candidates = content == null || content.getModelJson() == null
                ? List.of() : matchingWorkspaceRevisions(definition.getId(), content.getModelJson());
        Traversal traversal = new Traversal();
        for (RuleRevision candidate : candidates) {
            // Matching text is only a way to find possible provenance, never proof of a local namespace.
            // All matches must be safe, including imported twins with identical numeric IDs and JSON.
            visitRevision(definition.getId(), candidate, traversal);
        }
        if (candidates.isEmpty() && hasImportedDeployment(definition.getId())) throw unverifiable();
        return traversal.proof();
    }

    /**
     * 沿修订来源、基础修订和基础制品递归核对归属，来源链成环、超限或不完整时阻止重新编译。
     *
     * @param definitionId 规则定义主键
     * @param revision 待核验归属的规则修订
     * @param traversal 当前遍历路径和已核验来源的共享状态
     */
    private void visitRevision(Long definitionId, RuleRevision revision, Traversal traversal) {
        if (revision == null || !definitionId.equals(revision.getDefinitionId())) throw unverifiable();
        if (revision.getArtifactId() == null && revision.getSourceType() == null && revision.getSourceId() == null
                && revision.getBaseRevisionId() == null && revision.getBaseArtifactId() == null
                && hasImportedDeployment(definitionId)) throw unverifiable();
        Long revisionId = revision.getId();
        if (revisionId != null && traversal.completed.contains(revisionId)) return;
        if (traversal.path.size() >= 256 || revisionId != null && (!positive(revisionId) || !traversal.path.add(revisionId))) throw unverifiable();
        if (revision.getArtifactId() != null) verifyArtifact(definitionId, revision, traversal);
        String sourceType = revision.getSourceType();
        Long sourceId = revision.getSourceId();
        if (sourceType != null || sourceId != null) {
            if (!positive(sourceId)) throw unverifiable();
            if ("REVISION".equals(sourceType)) visitRevision(definitionId, loadRevision(sourceId), traversal);
            else if ("VERSION".equals(sourceType)) visitVersion(definitionId, sourceId, traversal);
            else throw unverifiable();
        }
        RuleRevision base = null;
        if (revision.getBaseRevisionId() != null) {
            if (!positive(revision.getBaseRevisionId())) throw unverifiable();
            base = loadRevision(revision.getBaseRevisionId());
            visitRevision(definitionId, base, traversal);
        }
        if (revision.getBaseArtifactId() != null) {
            if (!positive(revision.getBaseArtifactId())) throw unverifiable();
            if (base == null) base = findArtifactRevision(definitionId, revision.getBaseArtifactId());
            if (base == null || !revision.getBaseArtifactId().equals(base.getArtifactId())) throw unverifiable();
            visitRevision(definitionId, base, traversal);
        }
        if (revisionId != null) { traversal.path.remove(revisionId); traversal.completed.add(revisionId); }
    }

    @jakarta.annotation.Resource private RuleVersionBindingService publishedBindings;

    /**
     * 根据版本读取方式选择普通修订查询或受控的发布依赖读取。
     *
     * @param id 目标修订主键
     * @param published 是否通过已发布版本绑定读取
     * @return 对应的原始修订
     */
    private RuleRevision loadVersionRevision(Long id,boolean published) {
        return published ? com.hengshucredit.rule.server.security.PublishedDependencyRead.readPublished(()->loadRevision(id)) : loadRevision(id);
    }

    /**
     * 检查历史版本所属规则、对应修订及制品摘要，旧版无制品记录只允许在可证实的本地来源下使用。
     *
     * @param definitionId 规则定义主键
     * @param versionId 选定的历史版本主键
     * @param traversal 当前遍历路径和已核验来源的共享状态
     */
    private void visitVersion(Long definitionId, Long versionId, Traversal traversal) {
        RuleDefinitionVersion version = positive(versionId) ? loadVersion(versionId) : null;
        boolean bound=false;
        if(version==null && positive(versionId) && publishedBindings!=null) {
            version=publishedBindings.designSnapshot(definitionId,versionId);
            bound=version!=null;
        }
        if (version == null || !versionId.equals(version.getId()) || !definitionId.equals(version.getDefinitionId())) throw unverifiable();
        if (version.getRevisionId() == null) {
            // Pre-artifact local snapshots are supported, but cannot establish provenance in an imported workspace.
            if (version.getArtifactId() != null || version.getArtifactDigest() != null || hasImportedDeployment(definitionId)) throw unverifiable();
            return;
        }
        RuleRevision revision = loadVersionRevision(version.getRevisionId(),bound);
        if (revision == null || !Objects.equals(version.getArtifactId(), revision.getArtifactId())) throw unverifiable();
        if (version.getArtifactId() == null && version.getArtifactDigest() != null) throw unverifiable();
        visitRevision(definitionId, revision, traversal);
        if (version.getArtifactId() != null && (!traversal.verifiedDigests.containsKey(version.getArtifactId())
                || !Objects.equals(version.getArtifactDigest(), traversal.verifiedDigests.get(version.getArtifactId())))) throw unverifiable();
    }

    /**
     * 通过字段快照校验制品来源并缓存已核对的摘要，同一来源链不能混合多份导入制品。
     *
     * @param definitionId 规则定义主键
     * @param revision 待核验归属的规则修订
     * @param traversal 当前遍历路径和已核验来源的共享状态
     */
    private void verifyArtifact(Long definitionId, RuleRevision revision, Traversal traversal) {
        if (!positive(revision.getArtifactId()) || !positive(revision.getId())) throw unverifiable();
        DecisionArtifact artifact = loadArtifact(revision.getArtifactId());
        if (artifact == null) throw unverifiable();
        RuleFieldAnalyzer.ResolvedFields fields = verifyRevision(revision, artifact);
        if (fields == null || fields.getDiagnostics().stream().anyMatch(issue -> "ERROR".equals(issue.getSeverity()))) throw unverifiable();
        traversal.verifiedDigests.put(artifact.getId(), artifact.getArtifactDigest());
        // Package verification above validates source metadata and (for imports) the target deployment.
        // Equal numbers in a foreign manifest are not a local ownership proof.
        if (!definitionId.equals(artifact.getDefinitionId()) || !revision.getId().equals(artifact.getRevisionId())) {
            if (traversal.frozenSource != null && !artifact.getId().equals(traversal.frozenSource.getArtifactId())) throw unverifiable();
            traversal.frozenSource = revision;
        }
    }

    /**
     * 在保存前检查核验结论，检测到导入引用时抛出要求迁移的治理错误。
     *
     * @param proof 已完成检查的来源结论
     */
    private void requireLocal(NamespaceProof proof) {
        if (proof.imported()) throw failure("REFERENCE_NAMESPACE_MIGRATION_REQUIRED",
                "该配置沿用导入制品的源环境引用 ID，不能按当前环境编译或保存。请先使用离线配置迁移完成引用映射；如需恢复运行，请重新部署原制品。");
    }

    /**
     * 开始追溯前确认规则存在且具有有效主键。
     *
     * @param definition 规则定义及其项目归属
     */
    private void requireDefinition(RuleDefinition definition) {
        if (definition == null || !positive(definition.getId())) throw unverifiable();
    }
    /**
     * 对照来源关系前判断标识能否作为数据库主键。
     *
     * @param id 待核验的来源标识
     * @return 非空正整数时为真
     */
    private boolean positive(Long id) { return id != null && id > 0; }
    /**
     * 无法完整追溯来源时构造阻断错误，避免按本地资源猜测解析。
     *
     * @return 要求核对来源或执行迁移的治理异常
     */
    private RuleGovernanceException unverifiable() {
        return failure("REFERENCE_NAMESPACE_UNVERIFIABLE",
                "无法完整验证该配置的引用来源，不能按当前环境编译或保存。请核对来源修订，或使用离线配置迁移完成引用映射。");
    }
    /**
     * 以统一来源位置包装引用空间冲突。
     *
     * @param code 来源校验错误码
     * @param message 面向调用方的问题说明
     * @return 携带冲突状态和来源诊断的异常
     */
    private RuleGovernanceException failure(String code, String message) {
        return new RuleGovernanceException(409, code, message, List.of(RuleValidationIssue.error(code, "$.source", message)));
    }

    /**
     * 沿修订链读取精确来源。
     *
     * @param id 来源修订主键
     * @return 指定修订记录
     */
    protected RuleRevision loadRevision(Long id) { return revisionMapper.selectById(id); }
    /**
     * 获取历史版本中用于证明来源的必要身份字段。
     *
     * @param id 历史快照主键
     * @return 版本及其原修订和制品信息
     */
    protected RuleDefinitionVersion loadVersion(Long id) {
        return versionMapper.selectOne(new LambdaQueryWrapper<RuleDefinitionVersion>()
                .select(RuleDefinitionVersion::getId, RuleDefinitionVersion::getDefinitionId, RuleDefinitionVersion::getRevisionId,
                        RuleDefinitionVersion::getArtifactId, RuleDefinitionVersion::getArtifactDigest)
                .eq(RuleDefinitionVersion::getId, id));
    }
    /**
     * 根据修订中的绑定取得需要验证的制品。
     *
     * @param id 制品主键
     * @return 对应制品记录
     */
    protected DecisionArtifact loadArtifact(Long id) { return artifactMapper.selectById(id); }
    /**
     * 为未提供已加载内容的调用者查询当前工作区。
     *
     * @param id 规则定义主键
     * @return 当前保存的规则内容
     */
    protected RuleDefinitionContent loadContent(Long id) {
        return contentMapper.selectOne(new LambdaQueryWrapper<RuleDefinitionContent>()
                .eq(RuleDefinitionContent::getDefinitionId, id));
    }
    /**
     * 查找设计文本相同的全部候选修订，供逐项追溯来源。
     *
     * @param definitionId 规则定义主键
     * @param modelJson 规则设计内容JSON
     * @return 同一定义下内容匹配的修订
     */
    protected List<RuleRevision> matchingWorkspaceRevisions(Long definitionId, String modelJson) {
        return revisionMapper.selectList(new LambdaQueryWrapper<RuleRevision>()
                .eq(RuleRevision::getDefinitionId, definitionId).eq(RuleRevision::getModelJson, modelJson));
    }
    /**
     * 仅提供基础制品时追溯对应修订。
     *
     * @param definitionId 规则定义主键
     * @param artifactId 基础制品主键
     * @return 匹配该制品与定义的修订
     */
    protected RuleRevision findArtifactRevision(Long definitionId, Long artifactId) {
        return revisionMapper.selectOne(new LambdaQueryWrapper<RuleRevision>()
                .eq(RuleRevision::getDefinitionId, definitionId).eq(RuleRevision::getArtifactId, artifactId)
                .orderByDesc(RuleRevision::getId).last("LIMIT 1"));
    }
    /**
     * 检查规则是否存在成功的跨环境部署，以判断能否接受缺少历史来源的旧内容。
     *
     * @param definitionId 规则定义主键
     * @return 发现导入部署时为真
     */
    protected boolean hasImportedDeployment(Long definitionId) {
        return deploymentMapper.selectCount(new LambdaQueryWrapper<ArtifactDeployment>()
                .eq(ArtifactDeployment::getTargetDefinitionId, definitionId)
                .eq(ArtifactDeployment::getStatus, "DEPLOYED")) > 0;
    }
    /**
     * 复用冻结字段读取流程核验修订、制品和实际归档内容。
     *
     * @param revision 待核验归属的规则修订
     * @param artifact 修订指向的原始制品
     * @return 含一致性诊断的字段解析结果
     */
    protected RuleFieldAnalyzer.ResolvedFields verifyRevision(RuleRevision revision, DecisionArtifact artifact) {
        return snapshotResolver.resolveRevision(revision, artifact);
    }
}
