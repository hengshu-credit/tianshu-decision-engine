package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.compiler.CompileResult;
import com.hengshucredit.rule.model.dto.RuleTestExecutionIdentity;
import com.hengshucredit.rule.model.dto.RuleTestExecutionSource;
import com.hengshucredit.rule.model.entity.*;
import com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService;
import com.hengshucredit.rule.server.artifact.PublishedRuleFieldSnapshotResolver;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.common.RuleGovernanceException;
import com.hengshucredit.rule.server.mapper.DecisionArtifactMapper;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

/** 在一次解析中共同确定测试脚本、字段、执行身份和冻结依赖，指定来源失效时禁止改用其他修订代替。 */
@Service
public class RuleTestTargetResolver {
    @Resource private RuleDefinitionService definitionService;
    @Resource private RuleRevisionMapper revisionMapper;
    @Resource private DecisionArtifactMapper artifactMapper;
    @Resource private RuleCompileService compileService;
    @Resource private RuleFieldAnalyzer fieldAnalyzer;
    @Resource private PublishedRuleFieldSnapshotResolver fieldSnapshotResolver;
    @Resource private ArtifactRuntimeSnapshotService runtimeSnapshots;
    @Resource private RuleReferenceNamespaceGuard namespaceGuard;
    @Resource private RuleVersionBindingService versionBindings;
    @Resource private com.hengshucredit.rule.server.mapper.RulePublishedMapper publishedMapper;

    /**
     * 汇集测试所需的全套版本材料，生成测试表单、实际试算与预期校验时共用同一目标。
     *
     * @param definition 规则定义及其项目归属
     * @param projectId 实际执行项目主键
     * @param modelJson 规则设计内容JSON
     * @param modelType 对应来源的规则模型类型
     * @param compiledScript 该来源对应的可执行脚本
     * @param fields 同一来源解析的输入输出定义
     * @param published 可选的冻结发布记录
     * @param snapshot 可选的不可变执行依赖
     * @param identity 本次执行对应的版本归属记录
     */
    public record Target(RuleDefinition definition, Long projectId, String modelJson, String modelType,
                         String compiledScript, RuleFieldAnalyzer.ResolvedFields fields,
                         RulePublished published, ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot,
                         RuleTestExecutionIdentity identity) { }

    /**
     * 按调用者选择的工作区、草稿、修订或发布版本解析可执行目标。
     *
     * @param definitionId 规则定义主键
     * @param source 用户选定的测试来源与版本信息
     * @param modelJson 规则设计内容JSON
     * @param modelType 对应来源的规则模型类型
     * @param executionProjectId 用户指定的执行项目主键，缺省时沿用定义归属
     * @return 含真实脚本和字段的测试目标
     */
    public Target resolve(Long definitionId, RuleTestExecutionSource source, String modelJson,
                          String modelType, Long executionProjectId) {
        return resolve(definitionId, source, modelJson, modelType, executionProjectId, false);
    }

    /**
     * 为引用展示选择只需模型描述的制品读取方式。
     *
     * @param definitionId 规则定义主键
     * @param source 用户选定的测试来源与版本信息
     * @return 可用于生成字段引用目录的目标
     */
    Target resolveReferenceCatalog(Long definitionId, RuleTestExecutionSource source) {
        return resolve(definitionId, source, null, null, null, true);
    }

    /**
     * 先确认项目与来源归属，再按来源复核草稿锁版本、发布快照及制品摘要。校验不一致时要求重新选择。
     *
     * @param definitionId 规则定义主键
     * @param source 用户选定的测试来源与版本信息
     * @param modelJson 规则设计内容JSON
     * @param modelType 对应来源的规则模型类型
     * @param executionProjectId 用户指定的执行项目主键，缺省时沿用定义归属
     * @param catalog 是否仅请求引用目录
     * @return 核验通过的唯一目标
     */
    private Target resolve(Long definitionId, RuleTestExecutionSource source, String modelJson,
                           String modelType, Long executionProjectId, boolean catalog) {
        if (source == null) throw new IllegalArgumentException("请明确选择测试来源");
        source.validate(modelJson);
        RuleDefinition definition = definitionService.getById(definitionId);
        if (definition == null || Integer.valueOf(-1).equals(definition.getStatus()))
            throw new IllegalArgumentException("规则不存在或已删除，无法执行测试");
        if (executionProjectId != null && (executionProjectId <= 0
                || !definitionService.isDefinitionAvailableInProject(definitionId, executionProjectId)))
            throw new IllegalArgumentException("当前规则未关联到所选项目，无法按该项目执行测试");
        Long projectId = executionProjectId == null ? definition.getProjectId() : executionProjectId;
        RuleDefinitionVersion version = null;
        RulePublished refreshed = null;
        if ("LATEST".equals(source.getSourceType()) || "BUSINESS_VERSION".equals(source.getSourceType())) {
            RulePublished latest = publishedMapper.selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<RulePublished>()
                    .eq(RulePublished::getDefinitionId, definitionId).eq(RulePublished::getStatus, 1).last("LIMIT 1"));
            if (latest == null) throw new IllegalArgumentException("规则没有可执行的生产版本");
            Long bindingId = "LATEST".equals(source.getSourceType())
                    ? versionBindings.requireBusinessVersion(definitionId, latest.getVersion()).getId() : Long.valueOf(source.getSourceId());
            version = versionBindings.resolveSnapshot(definitionId, bindingId);
            if (!definitionId.equals(version.getDefinitionId())) throw new IllegalArgumentException("规则业务版本归属不匹配");
            if (RuleVersionBindingService.usesProductionArtifact(latest, version)) refreshed = latest;
        }
        RuleTestExecutionIdentity identity = new RuleTestExecutionIdentity();
        identity.setDefinitionId(String.valueOf(definitionId));
        identity.setSourceType(source.getSourceType());
        identity.setSourceId(source.getSourceId() == null ? null : String.valueOf(source.getSourceId()));
        identity.setBaseSourceType(source.getBaseSourceType()); identity.setBaseSourceId(source.getBaseSourceId());

        if ("WORKSPACE".equals(source.getSourceType())) {
            RuleDefinitionContent content = definitionService.getContent(definitionId);
            if (content == null || !Integer.valueOf(1).equals(content.getCompileStatus()))
                throw new IllegalArgumentException("当前已保存内容尚未编译成功，请先编译");
            namespaceGuard.requireLocalWorkspace(definition, content);
            RuleFieldAnalyzer.ResolvedFields fields = new RuleFieldAnalyzer.ResolvedFields(
                    definitionService.listInputFields(definitionId), definitionService.listOutputFields(definitionId));
            return target(definition, projectId, content.getModelJson(), definition.getModelType(), content.getCompiledScript(), fields, null, null, identity);
        }
        if ("PREVIEW".equals(source.getSourceType())) {
            namespaceGuard.requireLocalNamespace(definition, source.getBaseSourceType(), Long.valueOf(source.getBaseSourceId()));
            return draftTarget(definition, projectId,
                    modelJson, modelType == null || modelType.isBlank() ? definition.getModelType() : modelType, identity,null);
        }

        Long sourceId = version == null ? Long.valueOf(source.getSourceId()) : version.getId();
        Long revisionId = version == null ? sourceId : version.getRevisionId();
        if ("VERSION".equals(source.getSourceType())) {
            version = definitionService.getDesignerVersion(definitionId, sourceId);
            if (version == null) throw new IllegalArgumentException("指定版本快照不存在或不属于当前规则");
            revisionId = version.getRevisionId();
        }
        Long selectedRevision=revisionId;
        RuleRevision revision = selectedRevision==null ? null : version==null ? revisionMapper.selectById(selectedRevision)
                : com.hengshucredit.rule.server.security.PublishedDependencyRead.readPublished(()->revisionMapper.selectById(selectedRevision));
        if (revision == null || !definitionId.equals(revision.getDefinitionId()) || "DELETED".equals(revision.getState()))
            throw new IllegalArgumentException("指定修订不存在、已删除或不属于当前规则");
        identity.setRevisionId(String.valueOf(revision.getId()));
        identity.setRevisionState(revision.getState());
        identity.setRevisionNo(revision.getRevisionNo());
        if ("DRAFT".equals(revision.getState())) {
            if (version != null) throw new IllegalArgumentException("已发布快照不能绑定可变草稿");
            if (source.getLockVersion() == null || !source.getLockVersion().equals(String.valueOf(revision.getLockVersion())))
                throw new RuleGovernanceException(409, "TEST_DRAFT_LOCK_CONFLICT", "草稿已变化，请重新加载测试字段后重试", List.of());
            namespaceGuard.requireLocalNamespace(definition, revision);
            identity.setLockVersion(revision.getLockVersion());
            return draftTarget(definition, projectId, revision.getModelJson(), definition.getModelType(), identity,revision.getImportFieldLabelsJson());
        }
        if (source.getLockVersion() != null)
            throw new RuleGovernanceException(409, "TEST_DRAFT_STATE_CHANGED", "草稿状态已变化，请重新选择测试来源", List.of());
        if (refreshed == null && version != null && ("BUSINESS_VERSION".equals(source.getSourceType())
                || "LATEST".equals(source.getSourceType())) && !Objects.equals(version.getArtifactId(), revision.getArtifactId())) {
            refreshed = new RulePublished();
            refreshed.setDefinitionId(definitionId);
            refreshed.setRevisionId(revisionId);
            refreshed.setArtifactId(version.getArtifactId());
            refreshed.setArtifactDigest(version.getArtifactDigest());
            refreshed.setVersion(RuleVersionBindingService.businessVersion(version));
        }
        Long artifactId = refreshed == null ? revision.getArtifactId() : refreshed.getArtifactId();
        DecisionArtifact artifact = artifactId == null ? null : artifactMapper.selectById(artifactId);
        if (refreshed != null && (artifact == null || !Objects.equals(refreshed.getArtifactDigest(), artifact.getArtifactDigest())
                || !Objects.equals(artifact.getRevisionId(), revisionId) || !Objects.equals(artifact.getDefinitionId(), definitionId)))
            throw new IllegalArgumentException("重建的生产制品与所选规则版本不一致");
        if (refreshed == null && version != null && (!Objects.equals(version.getArtifactId(), artifactId)
                || artifact == null || !Objects.equals(version.getArtifactDigest(), artifact.getArtifactDigest())))
            throw new IllegalArgumentException("历史版本快照与修订制品不一致，不能改用当前规则执行");
        RuleFieldAnalyzer.ResolvedFields fields = refreshed == null ? fieldSnapshotResolver.resolveRevision(revision, artifact)
                : fieldSnapshotResolver.resolvePublication(refreshed, artifact);
        var error = fields.getDiagnostics().stream().filter(issue -> "ERROR".equals(issue.getSeverity())).findFirst();
        if (error.isPresent()) throw new IllegalArgumentException("所选修订无法执行：" + error.get().getMessage());
        ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot = catalog ? runtimeSnapshots.loadVerifiedMetadata(artifact, definitionId, projectId)
                : runtimeSnapshots.loadFromArtifact(artifact, definitionId, projectId);
        if (snapshot.getCompiledScript() == null || snapshot.getCompiledScript().isBlank()
                || snapshot.getModelJson() == null || snapshot.getModelJson().isBlank())
            throw new IllegalArgumentException("所选修订的制品缺少完整执行内容，不能改用当前规则执行");
        identity.setArtifactId(String.valueOf(artifactId));
        identity.setArtifactDigest(artifact.getArtifactDigest());
        RulePublished published = new RulePublished();
        published.setDefinitionId(definitionId); published.setRuleCode(definition.getRuleCode());
        published.setRevisionId(revision.getId()); published.setArtifactId(artifactId); published.setArtifactDigest(artifact.getArtifactDigest());
        published.setModelJson(snapshot.getModelJson()); published.setModelType(snapshot.getModelType()); published.setCompiledScript(snapshot.getCompiledScript());
        published.setOpenApiConfigJson(version == null ? revision.getOpenApiConfigJson() : version.getOpenApiConfigJson());
        if (version != null) {
            published.setVersion(RuleVersionBindingService.businessVersion(version));
            identity.setVersionNo(published.getVersion());
            published.setVersionBindingId(version.getVersionBindingId()); published.setBindingGeneration(version.getBindingGeneration());
        }
        return target(definition, projectId, snapshot.getModelJson(), snapshot.getModelType(), snapshot.getCompiledScript(), fields, published, snapshot, identity);
    }

    /**
     * 对本地草稿进行预编译与字段分析，应用导入标签，遇到阻断诊断时停止试算。
     *
     * @param definition 规则定义及其项目归属
     * @param projectId 业务所属项目主键，空值表示全局
     * @param modelJson 规则设计内容JSON
     * @param modelType 对应来源的规则模型类型
     * @param identity 本次执行对应的版本归属记录
     * @param importLabels 导入时保留的字段显示标签
     * @return 携带草稿身份的测试目标
     */
    private Target draftTarget(RuleDefinition definition, Long projectId, String modelJson, String modelType,
                               RuleTestExecutionIdentity identity, String importLabels) {
        modelType = modelType == null ? definition.getModelType() : modelType.trim().toUpperCase(java.util.Locale.ROOT);
        CompileResult compiled = compileService.compilePreview(definition.getId(), modelJson, modelType);
        if (!compiled.isSuccess()) throw new IllegalArgumentException(compiled.getErrorMessage());
        RuleFieldAnalyzer.ResolvedFields fields = ImportedRuleFieldLabels.apply(importLabels,
                fieldAnalyzer.resolveFields(definition.getId(), modelJson, modelType, projectId));
        var error = fields.getDiagnostics().stream().filter(issue -> "ERROR".equals(issue.getSeverity())).findFirst();
        if (error.isPresent()) throw new IllegalArgumentException(error.get().getMessage());
        return target(definition, projectId, modelJson, modelType, compiled.getCompiledScript(), fields, null, null, identity);
    }

    /**
     * 为已选内容补充模型类型和原文摘要，将脚本、字段与版本归属固定在一次解析结果中。
     *
     * @param definition 规则定义及其项目归属
     * @param projectId 业务所属项目主键，空值表示全局
     * @param modelJson 规则设计内容JSON
     * @param modelType 对应来源的规则模型类型
     * @param compiledScript 该来源对应的可执行脚本
     * @param fields 同一来源解析的输入输出定义
     * @param published 生效的规则发布记录
     * @param snapshot 当前版本的冻结执行快照
     * @param identity 本次执行对应的版本归属记录
     * @return 可交给执行器或字段服务的目标
     */
    private Target target(RuleDefinition definition, Long projectId, String modelJson, String modelType, String compiledScript,
                          RuleFieldAnalyzer.ResolvedFields fields, RulePublished published,
                          ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot, RuleTestExecutionIdentity identity) {
        identity.setModelType(modelType);
        identity.setModelDigest(modelJson == null ? null : Sha256Digests.bytes(modelJson.getBytes(StandardCharsets.UTF_8)));
        return new Target(definition, projectId, modelJson, modelType, compiledScript, fields, published, snapshot, identity);
    }
}
