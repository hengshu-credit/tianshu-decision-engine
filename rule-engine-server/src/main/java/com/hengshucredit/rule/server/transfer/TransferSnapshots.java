package com.hengshucredit.rule.server.transfer;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.GovernedResource;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.mapper.GovernedResourceMapper;
import com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 一次迁移内的快照读取。权限仍由原 Mapper 执行，版本只按真实主键匹配。 */
final class TransferSnapshots {
    static final int BATCH_SIZE = 256;

    private final GovernedResourceMapper resources;
    private final GovernedResourceVersionMapper versions;

    TransferSnapshots(GovernedResourceMapper resources, GovernedResourceVersionMapper versions) {
        this.resources = resources;
        this.versions = versions;
    }

    /** 分批读取，避免依赖数据库返回顺序。单条查询仍走原来的主键入口。 */
    Map<Long, GovernedResourceVersion> load(Collection<Long> versionIds) {
        var result = new HashMap<Long, GovernedResourceVersion>();
        var ids = versionIds.stream().filter(Objects::nonNull).distinct().toList();
        for (int start = 0; start < ids.size(); start += BATCH_SIZE) {
            var chunk = ids.subList(start, Math.min(start + BATCH_SIZE, ids.size()));
            if (chunk.size() == 1) {
                var version = versions.selectById(chunk.get(0));
                if (version != null) result.put(version.getId(), version);
            } else {
                for (var version : versions.selectByIds(chunk)) result.put(version.getId(), version);
            }
        }
        return result;
    }

    /** 导出只保留当前窗口。指定历史版本跳过生产指针，模型原件仍按需读取。 */
    Map<TransferKey, GovernedResourceVersion> exportBatch(Collection<TransferKey> keys,
                                                          Map<String, TransferRootRequest> selections) {
        var grouped = new EnumMap<TransferResourceType, List<Long>>(TransferResourceType.class);
        var ids = new LinkedHashMap<TransferKey, Long>();
        for (var key : keys) {
            if (key.type() == TransferResourceType.RULE_VERSION || key.type() == TransferResourceType.MODEL) continue;
            var selection = selections.get(key.value());
            boolean fixed = selection != null && "FIXED".equals(selection.versionMode());
            ids.put(key, fixed ? selection.versionId() : null);
            if (!fixed) grouped.computeIfAbsent(key.type(), ignored -> new ArrayList<>()).add(key.id());
        }
        grouped.forEach((type, owners) -> {
            var rows = resources.selectList(new LambdaQueryWrapper<GovernedResource>()
                    .eq(GovernedResource::getResourceType, type.name()).in(GovernedResource::getResourceId, owners));
            for (var row : rows) {
                var key = new TransferKey(type, row.getResourceId());
                if (ids.containsKey(key)) ids.put(key, row.getEffectiveVersionId());
            }
        });
        var loaded = load(ids.values());
        var batch = new HashMap<TransferKey, GovernedResourceVersion>();
        ids.forEach((key, id) -> batch.put(key, loaded.get(id)));
        return batch;
    }

    record Candidate(GovernedResource resource, GovernedResourceVersion version) { }

    // 变量最密集。仅索引本项目生效快照，不缓存全局补基线、自动计费或连接凭据。
    private final Map<Long, Map<String, Candidate>> variables = new HashMap<>();

    Candidate variable(long projectId, String code) {
        var index = variables.computeIfAbsent(projectId, this::variableIndex);
        // 本事务刚写过同码变量时重新读取，不能用写入前的未命中或旧版本判断复用。
        if (index.containsKey(code) && index.get(code) == null) {
            index = variableIndex(projectId);
            variables.put(projectId, index);
        }
        return index.get(code);
    }

    void variableWritten(Long projectId, String code, Long previousId) {
        var index = variables.get(projectId);
        if (index == null) return;
        if (previousId != null) {
            var old = index.get(code);
            if (old == null || !previousId.equals(old.resource().getResourceId())) {
                variables.remove(projectId);
                return;
            }
        }
        index.put(code, null);
    }

    private Map<String, Candidate> variableIndex(long projectId) {
        var rows = resources.selectList(new LambdaQueryWrapper<GovernedResource>()
                .eq(GovernedResource::getResourceType, TransferResourceType.VARIABLE.name())
                .eq(GovernedResource::getProjectId, projectId));
        var index = new HashMap<String, Candidate>();
        var heads = load(rows.stream().map(GovernedResource::getEffectiveVersionId).toList());
        for (var row : rows) {
            var version = heads.get(row.getEffectiveVersionId());
            if (version == null) continue;
            var code = CanonicalJson.readMap(version.getSnapshotJson()).get(TransferResourceType.VARIABLE.codeField);
            if (code != null) index.putIfAbsent(code.toString(), new Candidate(row, version));
        }
        return index;
    }
}
