package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;
import com.hengshucredit.rule.model.entity.GovernedResource;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.mapper.GovernanceDependencySnapshotMapper;
import com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper;
import com.hengshucredit.rule.server.service.RuleLifecycleService;
import jakarta.annotation.Resource;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.*;

/** 只沿生产版本的动态引用传播。所有校验、运行制品和推送登记与生产指针共用审批事务。 */
@Service
public class LatestDependencyService {
    @Resource private GovernanceDependencySnapshotMapper dependencies;
    @Resource private GovernedResourceVersionMapper versions;
    @Resource @Lazy private GovernedResourceAdapterRegistry adapters;
    @Resource @Lazy private GovernanceDependencyService preflight;
    @Resource @Lazy private RuleLifecycleService rules;

    private record Key(String type, Long id) {
        static Key of(GovernedResource resource) { return new Key(resource.getResourceType(), resource.getResourceId()); }
    }

    /** 送审和审批均验证目标的上游不会回指任一下游，并检查现有调用方契约。 */
    public void validateSelection(GovernanceApprovalRequest request, ResourceSnapshot snapshot) {
        var source = versions.selectById(request.getSourceVersionId());
        String type = request.getResourceType();
        Long id = request.getResourceId();
        if (!ResourceVersionLines.published(source) || !type.equals(source.getResourceType()) || !id.equals(source.getResourceId()))
            throw new IllegalArgumentException("所选生产版本已失效");
        if ("RULE".equals(type)) rules.checkLatestSelection(id, source.getDisplayVersion());
        var consumers = orderedConsumers(type, id);
        if (consumers.isEmpty()) return;
        var keys = new HashSet<Key>();
        consumers.forEach(row -> keys.add(Key.of(row)));
        var adapter = adapters.require(type);
        var report = preflight.preflight(type, id, adapter.collectDependencies(snapshot), List.of());
        for (var ref : report.dependencies()) {
            if (ref.versionSelection() == null && keys.contains(new Key(ref.targetResourceType(), ref.targetResourceId())))
                throw new IllegalArgumentException("切换最新版将形成循环引用，请先调整上下游配置");
        }
        var current = CanonicalJson.readMap(adapter.loadEffective(id).snapshotJson());
        var candidate = CanonicalJson.readMap(snapshot.snapshotJson());
        var contract = switch (type) {
            case "VARIABLE" -> List.of("varType", "refObjectId");
            case "FUNCTION" -> List.of("returnType", "paramsJson");
            default -> List.<String>of();
        };
        for (String field : contract) {
            if (!Objects.equals(current.get(field), candidate.get(field)))
                throw new IllegalArgumentException("所选版本会改变下游引用的字段类型或函数签名，请先调整依赖");
        }
    }

    /** 落库后按上游到下游的顺序复核真实配置，失败时整个审批事务回滚。 */
    public void refresh(GovernedResource resource, String actor, boolean switching) {
        String type = resource.getResourceType();
        if (switching && "RULE".equals(type))
            rules.refreshLatest(resource.getResourceId(), resource.getEffectiveVersionNo(), actor, true);
        for (var consumer : orderedConsumers(type, resource.getResourceId())) {
            String owner = consumer.getResourceType();
            Long id = consumer.getResourceId();
            var adapter = adapters.require(owner);
            var version = versions.selectById(consumer.getEffectiveVersionId());
            if (!ResourceVersionLines.published(version) || !owner.equals(version.getResourceType()) || !id.equals(version.getResourceId()))
                throw new IllegalStateException("下游生产版本已变化，请刷新后重试");
            var snapshot = ResourceVersionLines.snapshot(version);
            var report = preflight.preflight(owner, id, adapter.collectDependencies(snapshot), adapter.validate(snapshot, "UPDATE"));
            if (!report.valid()) throw new IllegalArgumentException("下游 " + owner + " #" + id + " 校验失败：" + report.errors().get(0).message());
            if ("RULE".equals(owner)) rules.refreshLatest(id, consumer.getEffectiveVersionNo(), actor, false);
        }
    }

    /** 拓扑排序保证多条路径汇合时下游只刷新一次，且所有直接上游都已刷新。 */
    List<GovernedResource> orderedConsumers(String type, Long id) {
        Key root = new Key(type, id);
        Map<Key, GovernedResource> resources = new LinkedHashMap<>();
        Map<Key, Set<Key>> edges = new LinkedHashMap<>();
        Map<Key, Integer> pending = new HashMap<>();
        var queue = new ArrayDeque<Key>();
        queue.add(root);
        while (!queue.isEmpty()) {
            var key = queue.remove();
            var children = new LinkedHashSet<Key>();
            edges.put(key, children);
            for (var consumer : dependencies.latestConsumers(key.type(), key.id())) {
                var child = Key.of(consumer);
                if (child.equals(root)) throw new IllegalArgumentException("最新版存在循环引用");
                if (children.add(child)) pending.merge(child, 1, Integer::sum);
                if (resources.putIfAbsent(child, consumer) == null) queue.add(child);
            }
        }
        var ordered = new ArrayList<GovernedResource>();
        queue.add(root);
        while (!queue.isEmpty()) {
            for (var child : edges.get(queue.remove())) {
                if (pending.merge(child, -1, Integer::sum) == 0) {
                    queue.add(child);
                    ordered.add(resources.get(child));
                }
            }
        }
        if (ordered.size() != resources.size()) throw new IllegalArgumentException("下游最新版存在循环引用");
        return ordered;
    }
}
