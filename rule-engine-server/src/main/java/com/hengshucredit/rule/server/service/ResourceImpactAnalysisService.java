package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.hengshucredit.rule.model.entity.DecisionArtifactComponent;
import com.hengshucredit.rule.model.entity.ResourceImpactAnalysis;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.mapper.DecisionArtifactComponentMapper;
import com.hengshucredit.rule.server.mapper.ResourceImpactAnalysisMapper;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** 从资源引用关系评估配置变更影响，供审批或删除前核对。 */
@Service
public class ResourceImpactAnalysisService {
    @Resource private com.hengshucredit.rule.server.mapper.RuleModelOutputFieldMapper modelOutputs;
    @Resource private com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper modelHistory;

    /** 既有规则可固定引用历史版本中已离开当前投影的输出字段。 */
    private java.util.Set<Long> modelOutputIds(Long modelId) {
        var ids = new java.util.LinkedHashSet<Long>();
        if (modelOutputs!=null) {
            var query = new LambdaQueryWrapper<com.hengshucredit.rule.model.entity.RuleModelOutputField>()
                    .eq(com.hengshucredit.rule.model.entity.RuleModelOutputField::getModelId,modelId);
            for (var field : modelOutputs.selectList(query)) ids.add(field.getId());
        }
        if (modelHistory!=null) {
            var query = new LambdaQueryWrapper<com.hengshucredit.rule.model.entity.GovernedResourceVersion>()
                    .eq(com.hengshucredit.rule.model.entity.GovernedResourceVersion::getResourceType,"MODEL")
                    .eq(com.hengshucredit.rule.model.entity.GovernedResourceVersion::getResourceId,modelId);
            for (var version : modelHistory.selectList(query)) {
                var fields = CanonicalJson.readModelSnapshot(version.getSnapshotJson()).get("outputFields");
                if (fields instanceof List<?> values) for (var value : values)
                    if (value instanceof Map<?,?> field && field.get("id")!=null) ids.add(Long.valueOf(field.get("id").toString()));
            }
        }
        return ids;
    }

    private static final int TOKEN_TTL_MINUTES = 10;

    @Resource
    private ResourceImpactAnalysisMapper analysisMapper;
    @Resource
    private RuleLineageService lineageService;
    @Resource
    private RuleRevisionMapper revisionMapper;
    @Resource
    private DecisionArtifactComponentMapper artifactComponentMapper;
    @Resource
    private ConsoleOperatorResolver operatorResolver;

    /**
     * 收集变更资源的引用方和可能受到影响的执行路径。
     *
     * @param resourceType 资源类型编码
     * @param resourceId 资源在所属类型下的主键
     * @param action 本次操作类型
     * @param actor 操作人标识
     * @return 资源影响分析
     */
    public ResourceImpactAnalysis analyze(String resourceType, Long resourceId,
                                          String action, String actor) {
        String normalizedType = requiredText(resourceType, "resourceType");
        String normalizedAction = requiredText(action, "action");
        if (resourceId == null) {
            throw new IllegalArgumentException("resourceId must not be null");
        }

        Map<String, Object> report = currentImpactReport(normalizedType, resourceId, normalizedAction);
        String reportJson = CanonicalJson.write(report);
        LocalDateTime now = LocalDateTime.now();

        ResourceImpactAnalysis analysis = new ResourceImpactAnalysis();
        analysis.setAnalysisToken(UUID.randomUUID().toString());
        analysis.setResourceType(normalizedType);
        analysis.setResourceId(resourceId);
        analysis.setAction(normalizedAction);
        analysis.setImpactDigest(Sha256Digests.text(reportJson));
        analysis.setReportJson(reportJson);
        analysis.setStatus("PENDING");
        analysis.setExpiresAt(now.plusMinutes(TOKEN_TTL_MINUTES));
        analysis.setCreateBy(actor == null || actor.isBlank()
                ? ConsoleOperatorResolver.SYSTEM_CONSOLE : actor);
        analysis.setCreateTime(now);
        insertAnalysis(analysis);
        return analysis;
    }

    /**
     * 操作执行前重新核对影响分析是否仍有效。调用入口见 {@code RuleModelService.delete}。
     *
     * @param token 用于核验访问身份的令牌
     * @param resourceType 资源类型编码
     * @param resourceId 资源在所属类型下的主键
     * @param action 本次操作类型
     * @return 资源影响分析
     */
    @Transactional
    public ResourceImpactAnalysis assertCurrent(String token, String resourceType,
                                                Long resourceId, String action) {
        String normalizedToken = requiredToken(token);
        String normalizedType = requiredText(resourceType, "resourceType");
        String normalizedAction = requiredText(action, "action");
        ResourceImpactAnalysis analysis = loadAnalysis(normalizedToken);
        if (analysis == null
                || !"PENDING".equals(analysis.getStatus())
                || !normalizedType.equals(analysis.getResourceType())
                || !normalizedAction.equals(analysis.getAction())
                || resourceId == null
                || !resourceId.equals(analysis.getResourceId())) {
            throw new IllegalStateException("Impact analysis token is invalid or already used");
        }
        if (analysis.getExpiresAt() == null || !analysis.getExpiresAt().isAfter(LocalDateTime.now())) {
            throw new IllegalStateException("Impact analysis token has expired");
        }

        String currentDigest = Sha256Digests.text(CanonicalJson.write(
                currentImpactReport(normalizedType, resourceId, normalizedAction)));
        if (!currentDigest.equals(analysis.getImpactDigest())) {
            throw new IllegalStateException("Resource references changed; run impact analysis again");
        }

        analysis.setStatus("CONFIRMED");
        analysis.setConfirmBy(confirmingActor());
        analysis.setConfirmTime(LocalDateTime.now());
        updateAnalysis(analysis);
        return analysis;
    }

    /**
     * 读取当前操作对应的影响分析报告。供 {@code analyze} 使用。
     *
     * @param resourceType 资源类型编码，分支判断包括{@code MODEL}
     * @param resourceId 资源在所属类型下的主键
     * @param action 本次操作类型
     * @return 包含{@code resourceType}、{@code resourceId}、{@code action}、{@code lineage}等字段的映射
     */
    protected Map<String, Object> currentImpactReport(String resourceType, Long resourceId,
                                                      String action) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("resourceType", resourceType);
        report.put("resourceId", resourceId);
        report.put("action", action);
        report.put("lineage", lineageService.graph(resourceType, resourceId, "DOWNSTREAM", null));
        if ("MODEL".equals(resourceType)) {
            var outputs = modelOutputIds(resourceId);
            report.put("revisionReferences", modelRevisionReferences(resourceId,outputs));
            report.put("frozenArtifactReferences", modelArtifactReferences(resourceId,outputs));
        }
        return report;
    }

    /**
     * 查找引用模型修订的资源。供 {@code currentImpactReport} 使用。
     *
     * @param modelId 模型主键
     * @return 模型修订引用列表
     */
    private List<Map<String, Object>> modelRevisionReferences(Long modelId, java.util.Set<Long> outputs) {
        if (revisionMapper == null) {
            return List.of();
        }
        List<RuleRevision> revisions = revisionMapper.selectList(
                new LambdaQueryWrapper<RuleRevision>()
                        .in(RuleRevision::getState, "DRAFT", "REVIEW", "APPROVED", "PUBLISHED")
                        .orderByAsc(RuleRevision::getDefinitionId)
                        .orderByAsc(RuleRevision::getRevisionNo));
        List<Map<String, Object>> references = new ArrayList<>();
        for (RuleRevision revision : revisions) {
            if (revision.getModelJson() == null || revision.getModelJson().isBlank()) {
                continue;
            }
            Object modelJson;
            try {
                modelJson = JSON.parse(revision.getModelJson());
            } catch (RuntimeException ignored) {
                continue;
            }
            List<String> paths = OperandDependencyCollector.collectReferences(modelJson).stream()
                    .filter(reference -> "MODEL".equalsIgnoreCase(reference.getRefType()) && modelId.equals(reference.getRefId())
                            || "MODEL_OUTPUT".equalsIgnoreCase(reference.getRefType()) && outputs.contains(reference.getRefId()))
                    .map(OperandDependencyCollector.Reference::getPath)
                    .distinct()
                    .sorted()
                    .toList();
            if (!paths.isEmpty()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("definitionId", revision.getDefinitionId());
                item.put("revisionId", revision.getId());
                item.put("revisionNo", revision.getRevisionNo());
                item.put("state", revision.getState());
                item.put("paths", paths);
                references.add(item);
            }
        }
        return references;
    }

    /**
     * 识别制品内冻结的模型依赖。供 {@code currentImpactReport} 使用。
     *
     * @param modelId 模型主键
     * @return 制品内冻结的模型依赖列表
     */
    private List<Map<String, Object>> modelArtifactReferences(Long modelId, java.util.Set<Long> outputs) {
        if (artifactComponentMapper == null) {
            return List.of();
        }
        List<DecisionArtifactComponent> components = artifactComponentMapper.selectList(
                new LambdaQueryWrapper<DecisionArtifactComponent>()
                        .and(q -> {
                            q.eq(DecisionArtifactComponent::getSourceType, "MODEL")
                                    .eq(DecisionArtifactComponent::getSourceId,modelId)
                                    .or(f -> f.eq(DecisionArtifactComponent::getSourceType,"RESOURCE_VERSION")
                                            .eq(DecisionArtifactComponent::getSourceId,modelId)
                                            .likeRight(DecisionArtifactComponent::getComponentId,"RESOURCE_VERSION:MODEL:"));
                            if (!outputs.isEmpty()) q.or(f -> f.eq(DecisionArtifactComponent::getSourceType,"RESOURCE_VERSION")
                                    .in(DecisionArtifactComponent::getSourceId,outputs)
                                    .likeRight(DecisionArtifactComponent::getComponentId,"RESOURCE_VERSION:MODEL_OUTPUT:"));
                        })
                        .orderByAsc(DecisionArtifactComponent::getArtifactId)
                        .orderByAsc(DecisionArtifactComponent::getComponentId));
        return components.stream()
                .sorted(Comparator.comparing(DecisionArtifactComponent::getArtifactId)
                        .thenComparing(DecisionArtifactComponent::getComponentId))
                .map(component -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("artifactId", component.getArtifactId());
                    item.put("componentId", component.getComponentId());
                    item.put("sourceVersion", component.getSourceVersion());
                    item.put("contentDigest", component.getContentDigest());
                    item.put("immutable", true);
                    return item;
                })
                .toList();
    }

    /**
     * 保存本次影响分析。供 {@code analyze} 使用。
     *
     * @param analysis 分析
     */
    protected void insertAnalysis(ResourceImpactAnalysis analysis) {
        analysisMapper.insert(analysis);
    }

    /**
     * 读取已生成的分析结果。供 {@code assertCurrent} 使用。
     *
     * @param token 用于核验访问身份的令牌
     * @return 资源影响分析
     */
    protected ResourceImpactAnalysis loadAnalysis(String token) {
        return analysisMapper.selectOne(new LambdaQueryWrapper<ResourceImpactAnalysis>()
                .eq(ResourceImpactAnalysis::getAnalysisToken, token)
                .last("LIMIT 1"));
    }

    /**
     * 更新影响分析的确认状态。供 {@code assertCurrent} 使用。
     *
     * @param analysis 分析
     */
    protected void updateAnalysis(ResourceImpactAnalysis analysis) {
        int updated = analysisMapper.update(null,
                new LambdaUpdateWrapper<ResourceImpactAnalysis>()
                        .eq(ResourceImpactAnalysis::getId, analysis.getId())
                        .eq(ResourceImpactAnalysis::getStatus, "PENDING")
                        .set(ResourceImpactAnalysis::getStatus, analysis.getStatus())
                        .set(ResourceImpactAnalysis::getConfirmBy, analysis.getConfirmBy())
                        .set(ResourceImpactAnalysis::getConfirmTime, analysis.getConfirmTime()));
        if (updated != 1) {
            throw new IllegalStateException("Impact analysis token was already confirmed");
        }
    }

    /**
     * 取得实际确认影响的操作人。供 {@code assertCurrent} 使用。
     *
     * @return 确认中操作人
     */
    protected String confirmingActor() {
        return operatorResolver == null
                ? ConsoleOperatorResolver.SYSTEM_CONSOLE : operatorResolver.resolve();
    }

    /**
     * 校验用于确认变更的必填说明。供 {@code analyze} 使用。
     *
     * @param value 待处理的原值
     * @param field 当前处理的字段
     * @return 必填文本
     */
    private String requiredText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value.trim().toUpperCase(Locale.ROOT);
    }

    /**
     * 要求调用方提交可核对的影响分析标识。供 {@code assertCurrent} 使用。
     *
     * @param value 待处理的原值
     * @return 必填令牌
     */
    private String requiredToken(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("token must not be blank");
        }
        return value.trim();
    }
}
