package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.*;
import com.hengshucredit.rule.server.mapper.RuleVersionBindingMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionVersionMapper;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import com.hengshucredit.rule.server.artifact.RuleSchemaCompatibilityService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import java.util.*;

/** 在候选版本替换或新增后的有效引用图上检查循环与调用方契约，未发布的其他草稿不参与。 */
@Service
public class RulePublicationValidator {
    @Resource private RuleVersionBindingMapper bindings;
    @Resource private com.hengshucredit.rule.server.mapper.GovernanceDependencySnapshotMapper dependencies;
    @Resource private com.hengshucredit.rule.server.mapper.RulePublishedMapper published;
    @Resource private RuleDefinitionVersionMapper snapshots;
    @Resource private RuleRevisionMapper revisions;
    @Resource private RuleRegressionEvidenceService regressionEvidence;

    /**
     * 设计器预览时模拟新增发布版本并检查可达引用链，不写入版本记录。
     *
     * @param definitionId 规则定义主键
     * @param modelJson 规则设计内容JSON
     * @return 可展示的阻断原因，无环且引用有效时为空
     */
    public String previewCycle(Long definitionId, String modelJson) {
        try {
            if (OperandDependencyCollector.collectReferences(JSON.parse(modelJson)).stream()
                    .noneMatch(ref -> "RULE".equals(ref.getRefType()) && ref.getRefId() != null)) return null;
        } catch (RuntimeException invalid) {
            return "被引用规则版本不存在或缺少有效配置";
        }
        RuleRevision candidate = new RuleRevision(); candidate.setDefinitionId(definitionId);
        candidate.setPublishMode("NEW"); candidate.setModelJson(modelJson);
        List<RuleVersionBinding> active = bindings.selectList(new LambdaQueryWrapper<RuleVersionBinding>().eq(RuleVersionBinding::getStatus, 1));
        Map<Long, RuleDefinitionVersion> history = loadSnapshots(active, false);
        try { validateGraph(candidate, active, history); return null; }
        catch (IllegalStateException invalid) { return invalid.getMessage(); }
    }

    /**
     * 正式发布前核验配置、冻结制品和候选版本的有效调用图。
     *
     * @param candidate 待发布的候选修订
     */
    public void validate(RuleRevision candidate) {
        regressionEvidence.requirePublication(candidate);
        validateVersionGraph(candidate);
    }

    /**
     * 核对新增或覆盖后的版本引用与受影响调用方，旧契约缺失或接口不兼容时阻止发布。
     *
     * @param candidate 待发布的候选修订
     */
    void validateVersionGraph(RuleRevision candidate) {
        // Current reads serialize activation checks, so simultaneous publications cannot introduce a cycle.
        List<RuleVersionBinding> active = bindings.selectList(new LambdaQueryWrapper<RuleVersionBinding>()
                .eq(RuleVersionBinding::getStatus, 1).orderByAsc(RuleVersionBinding::getId).last("FOR UPDATE"));
        Map<Long, RuleDefinitionVersion> history = loadSnapshots(active, true);
        var latest = productionBindings(active);
        Set<Long> affected = validateGraph(candidate, active, history, latest);
        boolean overwrite = "OVERWRITE".equals(candidate.getPublishMode());
        RuleVersionBinding production = latest.get(candidate.getDefinitionId());
        RuleVersionBinding prior = overwrite
                ? active.stream().filter(b -> Objects.equals(b.getId(), candidate.getTargetVersionId())
                        && Objects.equals(b.getDefinitionId(), candidate.getDefinitionId())).findFirst().orElse(null)
                : production;
        // 规则图以外还有实验分组等消费者，同样需要核对被覆盖版本的输入输出契约。
        boolean hasConsumers = overwrite && prior != null && dependencies != null
                && !dependencies.consumers("RULE", candidate.getDefinitionId(), prior.getVersionNo(),
                        production != null && production.getId().equals(prior.getId())).isEmpty();
        if (!affected.isEmpty() || hasConsumers) {
            RuleDefinitionVersion old = prior == null ? null : history.get(prior.getSnapshotId());
            RuleRevision previous = old == null || old.getRevisionId() == null ? null : revisions.selectById(old.getRevisionId());
            if (previous == null || previous.getInputSchemaJson() == null || previous.getOutputSchemaJson() == null)
                throw new IllegalStateException("存在调用方，但旧版本缺少可验证的字段契约，请先补全历史版本制品");
            if (new RuleSchemaCompatibilityService().compare(previous.getInputSchemaJson(), previous.getOutputSchemaJson(),
                    candidate.getInputSchemaJson(), candidate.getOutputSchemaJson()).hasBreakingChanges())
                throw new IllegalStateException("发布会破坏调用方字段契约，请先调整下游引用" + (affected.isEmpty() ? "" : "，受影响规则：" + affected));
        }
    }

    /**
     * 按生效绑定批量加载精确版本并验证规则归属，正式发布时可锁定。
     *
     * @param active 当前生效的规则版本绑定
     * @param lock 是否在事务内锁定版本记录
     * @return 按快照主键索引的历史版本
     */
    private Map<Long, RuleDefinitionVersion> loadSnapshots(List<RuleVersionBinding> active, boolean lock) {
        List<Long> ids = active.stream().map(RuleVersionBinding::getSnapshotId).filter(Objects::nonNull).distinct().sorted().toList();
        Map<Long, RuleDefinitionVersion> history = new HashMap<>();
        for (int offset = 0; offset < ids.size(); offset += 500) {
            var query = new LambdaQueryWrapper<RuleDefinitionVersion>()
                    .select(RuleDefinitionVersion::getId, RuleDefinitionVersion::getDefinitionId,
                            RuleDefinitionVersion::getRevisionId, RuleDefinitionVersion::getModelJson)
                    .in(RuleDefinitionVersion::getId, ids.subList(offset, Math.min(offset + 500, ids.size())))
                    .orderByAsc(RuleDefinitionVersion::getId);
            if (lock) query.last("FOR UPDATE");
            for (RuleDefinitionVersion snapshot : snapshots.selectList(query)) history.put(snapshot.getId(), snapshot);
        }
        // A snapshot ID alone must never establish ownership of a version binding.
        for (RuleVersionBinding binding : active) {
            RuleDefinitionVersion snapshot = history.get(binding.getSnapshotId());
            if (snapshot != null && !Objects.equals(binding.getDefinitionId(), snapshot.getDefinitionId()))
                throw new IllegalStateException("规则版本快照归属不匹配");
        }
        return history;
    }

    /**
     * 模拟发布后分别解析固定与最新版本调用，检测缺失和递归依赖，收集受影响的直接调用方。
     *
     * @param candidate 待发布的候选修订
     * @param active 当前生效的规则版本绑定
     * @param history 按主键索引的已发布版本快照
     * @return 直接引用候选版本的规则主键集合
     */
    Set<Long> validateGraph(RuleRevision candidate, List<RuleVersionBinding> active, Map<Long, RuleDefinitionVersion> history) {
        return validateGraph(candidate, active, history, productionBindings(active));
    }

    /** 显式生产指针优先。没有发布记录的旧数据才取有效业务版本号最大者。 */
    private Map<Long, RuleVersionBinding> productionBindings(List<RuleVersionBinding> active) {
        Map<Long, Integer> selected = new HashMap<>();
        if (published != null && !active.isEmpty()) {
            for (var row : published.selectList(new LambdaQueryWrapper<RulePublished>()
                    .select(RulePublished::getDefinitionId, RulePublished::getVersion).eq(RulePublished::getStatus, 1)))
                selected.put(row.getDefinitionId(), row.getVersion());
        }
        Map<Long, RuleVersionBinding> result = new HashMap<>();
        for (var binding : active) {
            Integer version = selected.get(binding.getDefinitionId());
            if (version == null || Objects.equals(version, binding.getVersionNo()))
                result.merge(binding.getDefinitionId(), binding, (a, b) -> a.getVersionNo() > b.getVersionNo() ? a : b);
        }
        return result;
    }

    private Set<Long> validateGraph(RuleRevision candidate, List<RuleVersionBinding> active,
            Map<Long, RuleDefinitionVersion> history, Map<Long, RuleVersionBinding> latest) {
        Map<Long, RuleVersionBinding> byId = new HashMap<>();
        Map<String, String> models = new LinkedHashMap<>();
        Map<String, Long> definitions = new HashMap<>();
        for (RuleVersionBinding binding : active) {
            byId.put(binding.getId(), binding);
            RuleDefinitionVersion snapshot = history.get(binding.getSnapshotId());
            if (snapshot != null) { models.put(binding.getId().toString(), snapshot.getModelJson()); definitions.put(binding.getId().toString(), binding.getDefinitionId()); }
        }
        String candidateKey = "OVERWRITE".equals(candidate.getPublishMode()) ? String.valueOf(candidate.getTargetVersionId()) : "candidate";
        models.put(candidateKey, candidate.getModelJson()); definitions.put(candidateKey, candidate.getDefinitionId());
        Map<String, Set<String>> graph = new LinkedHashMap<>();
        Set<Long> affected = new LinkedHashSet<>();
        for (Map.Entry<String, String> node : models.entrySet()) {
            Set<String> edges = new LinkedHashSet<>();
            List<OperandDependencyCollector.Reference> references;
            try { references = OperandDependencyCollector.collectReferences(JSON.parse(node.getValue())); }
            catch (RuntimeException error) { graph.put(node.getKey(), Set.of("missing:model")); continue; }
            for (OperandDependencyCollector.Reference ref : references) {
                if (!"RULE".equals(ref.getRefType()) || ref.getRefId() == null) continue;
                String target;
                if ("FIXED".equals(ref.getVersionMode())) {
                    RuleVersionBinding binding = byId.get(ref.getVersionBindingId());
                    if (binding == null || !binding.getDefinitionId().equals(ref.getRefId())) { edges.add("missing:fixed"); continue; }
                    target = binding.getId().toString();
                } else if (candidate.getDefinitionId().equals(ref.getRefId()) && !"OVERWRITE".equals(candidate.getPublishMode())
                        && !"NEW_FIXED".equals(candidate.getPublishMode())) {
                    target = candidateKey;
                } else {
                    RuleVersionBinding binding = latest.get(ref.getRefId());
                    if (binding == null) { edges.add("missing:latest"); continue; }
                    target = binding.getId().toString();
                }
                edges.add(target);
                if (target.equals(candidateKey) && !node.getKey().equals(candidateKey)) affected.add(definitions.get(node.getKey()));
            }
            graph.put(node.getKey(), edges);
        }
        visit(candidateKey, graph, new HashSet<>(), new HashSet<>());
        return affected;
    }
    /**
     * 从候选节点深度遍历可达版本，遇到未解析节点或当前路径中的重复节点则拒绝发布。
     *
     * @param node 当前版本节点标识
     * @param graph 版本节点及其目标集合
     * @param visiting 递归路径中的节点
     * @param visited 已完成检查的节点
     */
    private void visit(String node, Map<String, Set<String>> graph, Set<String> visiting, Set<String> visited) {
        if (!graph.containsKey(node)) throw new IllegalStateException("被引用规则版本不存在或缺少有效配置");
        if (visiting.contains(node)) throw new IllegalStateException("发布后的版本引用形成循环");
        if (visited.contains(node)) return;
        visiting.add(node);
        for (String next : graph.getOrDefault(node, Collections.emptySet())) visit(next, graph, visiting, visited);
        visiting.remove(node); visited.add(node);
    }
}
