package com.hengshucredit.rule.server.governance;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.core.function.FunctionParameterContract;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.service.ModelExternalBindings;
import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;
import com.hengshucredit.rule.model.entity.GovernedResource;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.mapper.GovernanceDependencySnapshotMapper;
import com.hengshucredit.rule.server.mapper.GovernanceDependencySnapshotMapper.ConsumerVersion;
import com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper;
import com.hengshucredit.rule.server.service.RuleLifecycleService;
import jakarta.annotation.Resource;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.*;

/** 沿业务版本引用传播变更。校验、运行制品和推送登记与发布共用审批事务。 */
@Service
public class LatestDependencyService {
    @Resource private GovernanceDependencySnapshotMapper dependencies;
    @Resource private GovernedResourceVersionMapper versions;
    @Resource @Lazy private GovernedResourceAdapterRegistry adapters;
    @Resource @Lazy private GovernanceDependencyService preflight;
    @Resource @Lazy private RuleLifecycleService rules;
    @Resource @Lazy private ModelExternalBindings modelApis;
    @Resource @Lazy private com.hengshucredit.rule.server.service.ModelVersionTestService modelVersions;

    private record Key(String type, Long id, Integer number) {
        static Key of(ConsumerVersion version) { return new Key(version.type(), version.id(), version.number()); }

        boolean matches(GovernancePreflightReport.ResolvedDependency ref, boolean latest) {
            if (!type.equals(ref.targetResourceType()) || !id.equals(ref.targetResourceId())) return false;
            if (ref.versionSelection() == null) return latest;
            String source = ref.versionSelection().versionSource();
            return ("BUSINESS_VERSION".equals(source) || "RULE_BINDING".equals(source))
                    && Objects.equals(number, ref.targetVersionNo());
        }
    }

    /** 手动切换不改变任何业务版本的内容，第一层只影响 LATEST。 */
    public void validateSelection(GovernanceApprovalRequest request, ResourceSnapshot snapshot) {
        var source = versions.selectById(request.getSourceVersionId());
        String type = request.getResourceType();
        Long id = request.getResourceId();
        if (!ResourceVersionLines.published(source) || !type.equals(source.getResourceType()) || !id.equals(source.getResourceId()))
            throw new IllegalArgumentException("所选生产版本已失效");
        if ("RULE".equals(type)) rules.checkLatestSelection(id, source.getDisplayVersion());
        var consumers = orderedConsumers(type, id, null, true);
        if (consumers.isEmpty()) return;
        var adapter = adapters.require(type);
        var report = preflight.preflight(type, id, adapter.collectDependencies(snapshot), List.of());
        checkCycles(consumers, report);
        checkContract(type, adapter.loadEffective(id), snapshot);
        consumers.forEach(this::validateConsumer);
        if ("EXTERNAL_API".equals(type)) checkModelApis(consumers, id, null, true, snapshot);
    }

    /** 送审和审批时均以被覆盖业务版本为基准。覆盖生产版本还会影响跟随最新版的引用。 */
    public void validateOverwrite(GovernedResourceVersion target, boolean latest, ResourceSnapshot candidate,
                                  GovernancePreflightReport upstream) {
        String type = target.getResourceType();
        var consumers = orderedConsumers(type, target.getResourceId(), target.getDisplayVersion(), latest);
        if (consumers.isEmpty()) return;
        checkCycles(consumers, upstream);
        checkContract(type, ResourceVersionLines.snapshot(target), candidate);
        if ("EXTERNAL_API".equals(type)) checkModelApis(consumers, target.getResourceId(), target.getId(), latest, candidate);
        var affected = new Key(type, target.getResourceId(), target.getDisplayVersion());
        var references = new ArrayList<DependencyVersionSelection>();
        for (var consumer : consumers) {
            for (var ref : validateConsumer(consumer).dependencies()) {
                if (ref.versionSelection() != null && affected.matches(ref, latest))
                    references.add(ref.versionSelection());
            }
        }
        checkReferencedFields(type, ResourceVersionLines.snapshot(target), candidate, references);
    }

    /** 新增并设为最新版时，只有跟随生产指针的外数引用使用候选配置。 */
    public void validateNewApi(Long id, ResourceSnapshot candidate, GovernancePreflightReport upstream) {
        var consumers = orderedConsumers("EXTERNAL_API", id, null, true);
        checkCycles(consumers, upstream);
        checkModelApis(consumers, id, null, true, candidate);
    }

    private void checkModelApis(List<ConsumerVersion> consumers, Long apiId, Long overwriteId, boolean latest,
                                ResourceSnapshot candidate) {
        for (var consumer : consumers) {
            if (!"MODEL".equals(consumer.type())) continue;
            var version = consumerVersion(consumer);
            var model = JSON.parseObject(version.getSnapshotJson(), RuleModel.class);
            modelApis.validateReplacement(model, apiId, overwriteId, latest, candidate);
        }
    }

    private void checkCycles(List<ConsumerVersion> consumers, GovernancePreflightReport upstream) {
        for (var consumer : consumers) {
            var key = Key.of(consumer);
            if (upstream.dependencies().stream().anyMatch(ref -> key.matches(ref, consumer.latest())))
                throw new IllegalArgumentException("发布将形成循环引用，请先调整上下游配置：" + label(consumer));
        }
    }

    static void checkContract(String type, ResourceSnapshot previous, ResourceSnapshot replacement) {
        var fields = switch (type) {
            case "VARIABLE" -> List.of("varType", "refObjectId");
            case "FUNCTION" -> List.of("returnType", "paramsJson");
            default -> List.<String>of();
        };
        if (fields.isEmpty()) return;
        var current = CanonicalJson.readMap(previous.snapshotJson());
        var candidate = CanonicalJson.readMap(replacement.snapshotJson());
        for (String field : fields) {
            boolean compatible = "paramsJson".equals(field)
                    ? FunctionParameterContract.parse(parameters(current.get(field))).equals(FunctionParameterContract.parse(parameters(candidate.get(field))))
                    : Objects.equals(current.get(field), candidate.get(field));
            if (!compatible)
                throw new IllegalArgumentException("发布会改变下游引用的字段类型或函数签名，请先调整依赖");
        }
    }

    private static String parameters(Object value) {
        return value == null || value instanceof String ? (String) value : CanonicalJson.write(value);
    }

    public void refresh(GovernedResource resource, String actor, boolean switching) {
        if (switching && "RULE".equals(resource.getResourceType()))
            rules.refreshLatest(resource.getResourceId(), resource.getEffectiveVersionNo(), actor, true);
        refreshConsumers(resource.getResourceType(), resource.getResourceId(), null, true, actor);
    }

    /** 重新解析刚写入的业务版本。后续失败会回滚快照、生产指针和推送登记。 */
    public void refreshOverwrite(GovernedResourceVersion version, boolean latest, String actor) {
        refreshConsumers(version.getResourceType(), version.getResourceId(), version.getDisplayVersion(), latest, actor);
    }

    private void refreshConsumers(String type, Long id, Integer number, boolean latest, String actor) {
        for (var consumer : orderedConsumers(type, id, number, latest)) {
            validateConsumer(consumer);
            if ("MODEL".equals(consumer.type())) {
                var model = JSON.parseObject(consumerVersion(consumer).getSnapshotJson(), RuleModel.class);
                modelVersions.refreshDependencies(consumer.id(), consumer.number(), model.getPublishedVersion());
            }
            if ("RULE".equals(consumer.type())) {
                if (consumer.latest()) rules.refreshLatest(consumer.id(), consumer.number(), actor, false);
                else rules.refreshBoundDependencies(consumer.id(), consumer.number(), actor);
            }
        }
    }

    /** 按引用的稳定字段 ID 校验，不能用同名字段替代，或将另一个版本的字段误作阻断项。 */
    static void checkReferencedFields(String type, ResourceSnapshot before, ResourceSnapshot after,
                                      List<DependencyVersionSelection> references) {
        boolean model = "MODEL".equals(type);
        if ((!model && !"DATA_OBJECT".equals(type)) || references.isEmpty()) return;
        String collection = model ? "outputFields" : "fields";
        var previous = fieldsById(before, collection);
        var candidate = fieldsById(after, collection);
        var required = new HashSet<Long>();
        for (var reference : references) {
            if ((model ? "MODEL" : "DATA_OBJECT_ROOT").equals(reference.refType())) required.addAll(previous.keySet());
            else required.add(reference.refId());
        }
        if (!model) {
            var children = new HashMap<Long, List<Long>>();
            previous.forEach((id, field) -> {
                if (field.get("parentFieldId") != null)
                    children.computeIfAbsent(Long.valueOf(field.get("parentFieldId").toString()), ignored -> new ArrayList<>()).add(id);
            });
            var queue = new ArrayDeque<>(required);
            while (!queue.isEmpty()) {
                for (var id : children.getOrDefault(queue.remove(), List.of())) if (required.add(id)) queue.add(id);
            }
        }
        var contract = model ? List.of("fieldType") : List.of("varType", "genericType", "parentFieldId", "refObjectId");
        for (var id : required) {
            var original = previous.get(id);
            var replacement = candidate.get(id);
            if (model && original!=null && replacement==null)
                replacement = matchedOutput(before, after, id);
            var resolved = replacement;
            if (original == null || resolved == null || contract.stream().anyMatch(field ->
                    !Objects.equals(Objects.toString(original.get(field), null), Objects.toString(resolved.get(field), null))))
                throw new IllegalArgumentException("不能移除或改变下游指定版本所引用的字段契约，字段 ID：" + id);
        }
    }

    /** 替换原件时新解析的字段尚无 ID，仅允许同一稳定业务关联及相同字段契约的一对一恢复。 */
    private static Map<?,?> matchedOutput(ResourceSnapshot before, ResourceSnapshot after, Long id) {
        var original = fieldsById(before,"outputFields").get(id);
        if (original == null || original.get("varId")==null || original.get("refType")==null) return null;
        if (!(CanonicalJson.readModelSnapshot(after.snapshotJson()).get("outputFields") instanceof List<?> outputs)) return null;
        Map<?,?> found = null;
        for (var value : outputs) if (value instanceof Map<?,?> row && row.get("id")==null
                && List.of("varId","refType","fieldName","fieldType","featureName").stream()
                    .allMatch(k -> Objects.equals(Objects.toString(row.get(k),null), Objects.toString(original.get(k),null)))) {
            if (found!=null) return null;
            found = row;
        }
        return found;
    }

    private static Map<Long, Map<?, ?>> fieldsById(ResourceSnapshot snapshot, String collection) {
        Map<Long, Map<?, ?>> result = new HashMap<>();
        if (CanonicalJson.readMap(snapshot.snapshotJson()).get(collection) instanceof List<?> fields) {
            for (var value : fields) {
                if (value instanceof Map<?, ?> field && field.get("id") != null)
                    result.put(Long.valueOf(field.get("id").toString()), field);
            }
        }
        return result;
    }

    private GovernedResourceVersion consumerVersion(ConsumerVersion consumer) {
        var version = versions.selectById(consumer.snapshotId());
        if (!ResourceVersionLines.published(version) || !consumer.type().equals(version.getResourceType())
                || !consumer.id().equals(version.getResourceId()) || !consumer.number().equals(version.getDisplayVersion()))
            throw new IllegalStateException("下游业务版本已变化，请刷新后重试");
        return version;
    }

    private GovernancePreflightReport validateConsumer(ConsumerVersion consumer) {
        var adapter = adapters.require(consumer.type());
        var snapshot = ResourceVersionLines.snapshot(consumerVersion(consumer));
        var report = preflight.preflight(consumer.type(), consumer.id(), BusinessReferencePolicy.check(adapter.collectDependencies(snapshot)), adapter.validate(snapshot, "UPDATE"));
        if (!report.valid()) throw new IllegalArgumentException("下游 " + label(consumer) + " 校验失败：" + report.errors().get(0).message());
        return report;
    }

    private String label(ConsumerVersion row) { return row.type() + " #" + row.id() + " v" + row.number(); }

    /** 为没有审批单的接入基准补充反向依赖，尤其是接口自动生成的计费配置。 */
    private Map<Key, List<ConsumerVersion>> baselineConsumers() {
        var result = new LinkedHashMap<Key, List<ConsumerVersion>>();
        if (versions == null || adapters == null) return result;
        for (var baseline : versions.baselineHeads()) {
            if (!ResourceVersionLines.canSelectLatest(baseline.type())) continue;
            var adapter = adapters.require(baseline.type());
            var snapshot = ResourceVersionLines.snapshot(consumerVersion(baseline));
            for (var ref : adapter.collectDependencies(snapshot)) {
                Integer number = null;
                var selected = ref.versionSelection();
                if (selected != null) {
                    if (!"RULE_BINDING".equals(selected.versionSource()) && !"BUSINESS_VERSION".equals(selected.versionSource())) continue;
                    var report = preflight.preflight(baseline.type(), baseline.id(), List.of(ref), List.of());
                    if (!report.valid() || report.dependencies().isEmpty()) continue;
                    var actual = report.dependencies().get(0);
                    result.computeIfAbsent(new Key(actual.targetResourceType(), actual.targetResourceId(), actual.targetVersionNo()),
                            unused -> new ArrayList<>()).add(baseline);
                } else {
                    result.computeIfAbsent(new Key(ref.targetResourceType(), ref.targetResourceId(), number),
                            unused -> new ArrayList<>()).add(baseline);
                }
            }
        }
        return result;
    }

    /** 按资源类型、主键和业务号去重，汇合路径只刷新一次。根节点业务号为空表示只移动最新版指针。 */
    List<ConsumerVersion> orderedConsumers(String type, Long id, Integer number, boolean latest) {
        Key root = new Key(type, id, number);
        var baselines = baselineConsumers();
        Map<Key, ConsumerVersion> resources = new LinkedHashMap<>();
        Map<Key, Set<Key>> edges = new LinkedHashMap<>();
        Map<Key, Integer> pending = new HashMap<>();
        var queue = new ArrayDeque<Key>();
        queue.add(root);
        while (!queue.isEmpty()) {
            var key = queue.remove();
            var children = new LinkedHashSet<Key>();
            edges.put(key, children);
            boolean includeLatest = key.equals(root) ? latest : resources.get(key).latest();
            var dependents = new ArrayList<>(dependencies.consumers(key.type(), key.id(), key.number(), includeLatest));
            if (includeLatest) dependents.addAll(baselines.getOrDefault(new Key(key.type(), key.id(), null), List.of()));
            if (key.number() != null) dependents.addAll(baselines.getOrDefault(key, List.of()));
            for (var consumer : dependents) {
                // 已应用批次只保留审计关系，不能在名单库切换时重新执行或重新验证一次性批次。
                if (GovernanceResourceTypes.LIST_RECORD_BATCH.equals(consumer.type())) continue;
                var child = Key.of(consumer);
                if (child.equals(root) || number == null && consumer.latest() && type.equals(child.type()) && id.equals(child.id()))
                    throw new IllegalArgumentException("业务版本存在循环引用：" + label(consumer));
                if (children.add(child)) pending.merge(child, 1, Integer::sum);
                if (resources.putIfAbsent(child, consumer) == null) queue.add(child);
            }
        }
        var ordered = new ArrayList<ConsumerVersion>();
        queue.add(root);
        while (!queue.isEmpty()) {
            for (var child : edges.get(queue.remove())) {
                if (pending.merge(child, -1, Integer::sum) == 0) {
                    queue.add(child);
                    ordered.add(resources.get(child));
                }
            }
        }
        if (ordered.size() != resources.size()) throw new IllegalArgumentException("下游业务版本存在循环引用");
        return ordered;
    }
}
