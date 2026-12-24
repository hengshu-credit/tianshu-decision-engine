package com.hengshucredit.rule.server.transfer;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.dto.GovernanceReviewRequest;
import com.hengshucredit.rule.model.entity.GovernedResource;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import com.hengshucredit.rule.server.governance.ResourceVersionLines;
import com.hengshucredit.rule.server.mapper.GovernedResourceMapper;
import com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import jakarta.annotation.Resource;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

/** 切换清单只从已批准方案和实际落库结果生成。客户端不能提供生产指针或回滚目标。 */
@Service
final class TransferProduction {
    @Resource private GovernedResourceMapper resources;
    @Resource private GovernedResourceVersionMapper versions;
    @Resource private ConsoleResourceAccess access;
    @Resource private com.hengshucredit.rule.server.mapper.RuleVersionBindingMapper ruleBindings;
    @Resource private com.hengshucredit.rule.server.service.RuleVersionBindingService rules;
    @Resource @Lazy private GovernanceApprovalService approvals;

    private static String key(Map<?,?> row, String name) {
        return Objects.toString(row.get("member"), "") + "|" + row.get(name);
    }

    static void prepare(List<?> choices, Map<String,Object> result) {
        var requested = new HashMap<String,Map<?,?>>();
        for (Object entry : choices) {
            if (entry instanceof Map<?,?> row && Boolean.TRUE.equals(row.get("latestRequested"))
                    && row.get("productionSnapshotId") != null)
                requested.put(key(row, "key"), row);
        }
        if (requested.isEmpty()) return;
        var items = new LinkedHashMap<String,Map<String,Object>>();
        for (Object entry : (List<?>) result.getOrDefault("resources", List.of())) {
            if (!(entry instanceof Map<?,?> actual)) continue;
            var choice = requested.remove(key(actual, "sourceKey"));
            if (choice == null) continue;
            long id = number(actual, "targetId");
            if (id != number(choice, "targetId")) throw new IllegalArgumentException("切换目标与审批不一致");
            long previous = number(choice, "productionSnapshotId");
            long next = number(actual, "appliedSnapshotId");
            if (previous == next) continue;
            String type = choice.get("resourceType").toString();
            if (!ResourceVersionLines.canSelectLatest(type)) throw new IllegalArgumentException("该资源不能切换最新版：" + type);
            var item = new LinkedHashMap<String,Object>();
            item.put("resourceType", type);
            item.put("resourceCode", choice.get("resourceCode"));
            item.put("targetId", id);
            item.put("projectId",choice.get("destinationProjectId"));
            item.put("previousVersion", number(choice, "productionVersion"));
            item.put("businessVersion", number(actual, "businessVersion"));
            item.put("previousSnapshotId", previous);
            item.put("snapshotId", next);
            if (items.putIfAbsent(type + ":" + id, item) != null)
                throw new IllegalArgumentException("同一资源只能选择一个待切换版本");
        }
        if (!requested.isEmpty()) throw new IllegalArgumentException("待切换的资源尚未完成发布");
        if (!items.isEmpty()) result.put("production", Map.of("state","PENDING","count",items.size(),"items",List.copyOf(items.values())));
    }

    private static long number(Map<?,?> row, String field) {
        if (row.get(field) == null) throw new IllegalArgumentException("缺少已发布版本信息：" + field);
        return TransferVersionReferences.positive(row.get(field));
    }

    /** 验证与切换之间即使上游被同号覆盖也需停止，不能仅检查入口规则。 */
    private void checkImportedHeads(Map<String,Object> result) {
        for (Object entry : (List<?>) result.getOrDefault("resources",List.of())) {
            if (!(entry instanceof Map<?,?> row)) continue;
            if (row.get("externalVersions") instanceof List<?> external) for (Object value : external) {
                var ref = (Map<?,?>) value;
                String type = ref.get("externalVersionType").toString();
                long target = number(ref,"resourceId"), snapshot = number(ref,"snapshotId");
                if ("RULE".equals(type)) {
                    access.require(type,target,"view");
                    long binding = number(ref,"versionId");
                    var lock = ruleBindings.selectOne(new LambdaQueryWrapper<com.hengshucredit.rule.model.entity.RuleVersionBinding>()
                            .eq(com.hengshucredit.rule.model.entity.RuleVersionBinding::getId,binding)
                            .eq(com.hengshucredit.rule.model.entity.RuleVersionBinding::getDefinitionId,target).last("FOR UPDATE"));
                    if (lock==null || !Objects.equals(snapshot,lock.getSnapshotId())
                            || !Objects.equals(ref.get("digest"),rules.resolveSnapshot(target,binding).getArtifactDigest()))
                        throw new IllegalStateException("包外子规则已变化，请重新核对 #" + target);
                } else checkHead(type,target,snapshot);
            }
            if (row.get("appliedSnapshotId")!=null)
                checkHead(TransferKey.parse(row.get("sourceKey").toString()).type().name(),number(row,"targetId"),number(row,"appliedSnapshotId"));
        }
    }

    private void checkHead(String type, long target, long snapshot) {
        access.require(type,target,"view");
        var heads = ResourceVersionLines.heads(versions.selectList(new LambdaQueryWrapper<GovernedResourceVersion>()
                .eq(GovernedResourceVersion::getResourceType,type).eq(GovernedResourceVersion::getResourceId,target)
                .last("FOR UPDATE")));
        if (heads.stream().noneMatch(v -> v.getId()==snapshot && ResourceVersionLines.published(v)))
            throw new IllegalStateException("迁移后上游版本已变化，请重新核对 " + type + " #" + target);
    }

    static String nextState(String state, String action) {
        if ("verify".equals(action) && "PENDING".equals(state)) return "VERIFIED";
        if ("activate".equals(action) && "VERIFIED".equals(state)) return "ACTIVE";
        if ("rollback".equals(action) && "ACTIVE".equals(state)) return "ROLLED_BACK";
        throw new IllegalStateException("当前状态不允许执行该操作，请刷新并核对验证记录");
    }

    /** 由方案行锁和同一数据库事务保护，所有资源连同下游刷新、推送登记一起提交或回滚。 */
    Map<String,Object> transition(Map<String,Object> result, String action, String comment, String actor) {
        if (!(result.get("production") instanceof Map<?,?> raw))
            throw new IllegalArgumentException("该方案没有待切换的生产版本");
        if (comment == null || comment.isBlank() || comment.length() > 500)
            throw new IllegalArgumentException("请填写不超过 500 字的验证结果或操作说明");
        var next = nextState(String.valueOf(raw.get("state")), action);
        boolean rollback = "rollback".equals(action);
        var ordered = new ArrayList<>((List<?>)raw.get("items"));
        if (rollback) Collections.reverse(ordered);
        if (!rollback) checkImportedHeads(result);
        for (Object entry : ordered) {
            var item = (Map<?,?>)entry;
            String type = item.get("resourceType").toString();
            long id = number(item,"targetId");
            access.requirePermission(type,id,"transfer:import");
            access.requirePermission(type,id,"transfer:overwrite");
            access.require(type,id,"edit");
            access.require(type,id,"submit");
            access.require(type,id,"approve");
            access.requirePermission(type,id,"approval:submit");
            access.requirePermission(type,id,"approval:approve");
            long from = number(item,rollback ? "snapshotId" : "previousSnapshotId");
            long to = number(item,rollback ? "previousSnapshotId" : "snapshotId");
            var owner = resources.selectOne(new LambdaQueryWrapper<GovernedResource>()
                    .eq(GovernedResource::getResourceType,type).eq(GovernedResource::getResourceId,id).last("FOR UPDATE"));
            if (owner == null || !Objects.equals(from,owner.getEffectiveVersionId()))
                throw new IllegalStateException("生产指向已变化，请重新核对 " + type + " #" + id);
            var heads = ResourceVersionLines.heads(versions.selectList(new LambdaQueryWrapper<GovernedResourceVersion>()
                    .eq(GovernedResourceVersion::getResourceType,type).eq(GovernedResourceVersion::getResourceId,id).last("FOR UPDATE")));
            if (heads.stream().filter(ResourceVersionLines::published)
                    .filter(v -> v.getId() == from || v.getId() == to).count() != 2)
                throw new IllegalStateException("目标版本或原生产版本已变化，请重新核对 " + type + " #" + id);
            if ("verify".equals(action)) continue;
            var request = approvals.submitLatest(type,id,to,from,actor);
            var review = new GovernanceReviewRequest();
            review.setComment((rollback ? "迁移回滚 " : "迁移切换 ") + comment);
            var approved = approvals.approve(request.getId(),review,actor);
            if (!"APPROVED".equals(approved.getStatus())) throw new IllegalStateException("生产版本切换审批未生效：" + type + " #" + id);
        }
        var update = new LinkedHashMap<String,Object>();
        raw.forEach((key,value) -> update.put(key.toString(),value));
        update.put("state",next);
        update.put("comment",comment);
        update.put(action,Map.of("actor",actor,"time",Instant.now().toString(),"comment",comment));
        return update;
    }
}
