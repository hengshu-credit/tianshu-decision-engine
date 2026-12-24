package com.hengshucredit.rule.server.governance;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.*;
import com.hengshucredit.rule.server.mapper.*;
import com.hengshucredit.rule.server.service.ResourceVersionService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 删除某个业务版本前检查指向其历史修订、原生绑定或字段的固定引用，避免将只跟随最新版的消费者误判为阻断项。
 */
@Service
public class ResourceVersionImpactService {
    @Resource private ResourceVersionConsumerMapper consumers;
    @Resource private com.hengshucredit.rule.server.auth.StoredCredentialCodec storedCredentials;
    @Resource private RuleVersionBindingMapper ruleBindings;
    @Resource private RuleModelVersionMapper modelVersions;
    @Resource private RuleFunctionVersionMapper functionVersions;
    @Resource private ResourceVersionService resourceVersions;

    /**
     * 以同一业务版本的所有修订、原生版本和字段为范围，检查删除时仍有效的固定引用。
     *
     * @param head 目标业务版本的当前记录
     * @param history 同一资源的完整历史
     * @return 预检问题列表，通过时为空
     */
    public List<GovernanceIssue> analyze(GovernedResourceVersion head, List<GovernedResourceVersion> history) {
        List<GovernedResourceVersion> line = history.stream().filter(row -> head.getResourceType().equals(row.getResourceType())
                && Objects.equals(head.getResourceId(), row.getResourceId()) && Objects.equals(head.getDisplayVersion(), row.getDisplayVersion())).toList();
        Set<Long> revisions = new HashSet<>(), nativeIds = nativeIds(head, line), fields = new HashSet<>();
        for (var revision : line) {
            revisions.add(revision.getId());
            JSONObject value = JSON.parseObject(revision.getSnapshotJson());
            String collection = "MODEL".equals(head.getResourceType()) ? "outputFields" : "fields";
            if (value.getJSONArray(collection) != null) for (var field : value.getJSONArray(collection)) {
                Long id = ((JSONObject) JSON.toJSON(field)).getLong("id"); if (id != null) fields.add(id);
            }
        }
        List<GovernanceIssue> issues = new ArrayList<>();
        Set<ConsumerLine> reported = new HashSet<>();
        inspect(consumers.currentSnapshots(), head, revisions, nativeIds, fields, issues, reported);
        inspect(consumers.governedSnapshots(), head, revisions, nativeIds, fields, issues, reported);
        inspect(consumers.nativeSnapshots(), head, revisions, nativeIds, fields, issues, reported);
        return issues;
    }

    private record ConsumerLine(String type, Long id, Integer businessVersion) {}

    /**
     * 检查生效配置和历史消费者，按需还原加密鉴权配置，最多收集五个阻断引用。
     *
     * @param snapshots 待扫描的消费者快照
     * @param head 待删除的业务版本
     * @param revisions 该业务版本各修订的主键
     * @param nativeIds 关联的原生版本主键集合
     * @param fields 版本内允许匹配的字段主键
     * @param reported 已报告的业务版本，同一版在治理历史和原生绑定中只显示一次
     * @param issues 接收校验问题的列表
     */
    private void inspect(List<Map<String, Object>> snapshots, GovernedResourceVersion head, Set<Long> revisions,
                         Set<Long> nativeIds, Set<Long> fields, List<GovernanceIssue> issues, Set<ConsumerLine> reported) {
        for (var source : snapshots) {
            if (issues.size() >= 5) return;
            String json = (String) source.get("snapshotJson");
            if (json == null || json.isBlank()) continue;
            String type = (String) source.get("resourceType"); Long ownerId = number(source.get("resourceId"));
            Integer business = source.get("businessVersion") == null ? null : number(source.get("businessVersion")).intValue();
            Long nativeId = number(source.get("nativeId"));
            if (head.getResourceType().equals(type) && Objects.equals(head.getResourceId(), ownerId)
                    && (Objects.equals(head.getDisplayVersion(), business) || !"RULE".equals(type) && nativeId != null && nativeIds.contains(nativeId))) continue;
            if (nativeId != null && Set.of("MODEL", "FUNCTION").contains(type)) {
                try { resourceVersions.assertNativeVersionAvailable(type, ownerId, business, nativeId); }
                catch (IllegalArgumentException deleted) { continue; }
                if ("FUNCTION".equals(type) && !Integer.valueOf(1).equals(JSON.parseObject(json).getInteger("status"))) continue;
            }
            if (storedCredentials != null && Set.of("EXTERNAL_API", "EXTERNAL_DATASOURCE").contains(type)) {
                JSONObject snapshot = JSON.parseObject(json);
                for (String field : List.of("authConfig", "authApiConfig", "asyncCallbackConfig")) {
                    Object raw = snapshot.get(field);
                    String text = raw instanceof String value ? value : JSON.toJSONString(raw);
                    if (storedCredentials.isEncryptedJson(text)) snapshot.put(field, storedCredentials.decryptJson(text));
                }
                json = snapshot.toJSONString();
            }
            for (var dependency : SimpleEntityGovernedResourceAdapter.dependenciesIn(json)) {
                DependencyVersionSelection selected = dependency.versionSelection();
                if (selected == null || !matches(selected, head, revisions, nativeIds, fields)) continue;
                if (business!=null && !reported.add(new ConsumerLine(type, ownerId, business))) break;
                issues.add(GovernanceIssue.error("VERSION_DEPENDENCY_ACTIVE", "业务 v" + head.getDisplayVersion()
                        + " 仍被 " + type + " #" + ownerId + "（" + source.get("sourceLabel") + "）引用，请先调整该版本依赖",
                        head.getResourceType(), head.getResourceId(), dependency.referencePath()));
                break;
            }
        }
    }

    /**
     * 同时核对资源类型、归属或子字段身份及版本来源。
     *
     * @param selected 引用中的固定版本选择
     * @param head 待删除版本
     * @param revisions 治理修订主键集合
     * @param nativeIds 原生版本主键集合
     * @param fields 实际子字段主键集合
     * @return 固定引用确实指向目标业务版本时为 true
     */
    private boolean matches(DependencyVersionSelection selected, GovernedResourceVersion head,
                            Set<Long> revisions, Set<Long> nativeIds, Set<Long> fields) {
        String type = switch (selected.refType()) { case "CONSTANT" -> "VARIABLE"; case "MODEL_OUTPUT" -> "MODEL"; default -> selected.refType(); };
        if (!head.getResourceType().equals(type)) return false;
        boolean field = "MODEL_OUTPUT".equals(selected.refType()) || "DATA_OBJECT".equals(selected.refType());
        if (field ? !fields.contains(selected.refId()) : !Objects.equals(head.getResourceId(), selected.refId())) return false;
        boolean nativeVersion = "RULE_BINDING".equals(selected.versionSource()) || "FUNCTION_HISTORY".equals(selected.versionSource())
                || "MODEL".equals(type) && !"BUSINESS_VERSION".equals(selected.versionSource());
        return (nativeVersion ? nativeIds : revisions).contains(selected.versionId());
    }

    /**
     * 收集规则绑定、模型文件历史和函数历史中与该业务版本对应的主键。
     *
     * @param head 目标业务版本的当前记录
     * @param line 同一业务版本的全部修订
     * @return 相关原生版本或绑定主键集合
     */
    private Set<Long> nativeIds(GovernedResourceVersion head, List<GovernedResourceVersion> line) {
        Set<Long> ids = new HashSet<>();
        if ("RULE".equals(head.getResourceType())) {
            ruleBindings.selectList(new LambdaQueryWrapper<RuleVersionBinding>().eq(RuleVersionBinding::getDefinitionId, head.getResourceId())
                    .eq(RuleVersionBinding::getVersionNo, head.getDisplayVersion())).stream()
                    .filter(binding -> Objects.equals(head.getResourceId(), binding.getDefinitionId()) && Objects.equals(head.getDisplayVersion(), binding.getVersionNo()))
                    .forEach(binding -> ids.add(binding.getId()));
        } else if ("MODEL".equals(head.getResourceType())) {
            Set<Integer> fileVersions = new HashSet<>();
            for (var revision : line) {
                JSONObject value = JSON.parseObject(revision.getSnapshotJson());
                if (value.getLong("_modelContentVersionId") != null) ids.add(value.getLong("_modelContentVersionId"));
                if (value.getInteger("publishedVersion") != null) fileVersions.add(value.getInteger("publishedVersion"));
            }
            modelVersions.selectList(new LambdaQueryWrapper<RuleModelVersion>()
                    .select(RuleModelVersion::getId, RuleModelVersion::getModelId, RuleModelVersion::getVersion, RuleModelVersion::getBusinessVersion)
                    .eq(RuleModelVersion::getModelId, head.getResourceId())).stream()
                    .filter(version -> Objects.equals(head.getResourceId(), version.getModelId()))
                    .filter(version -> Objects.equals(head.getDisplayVersion(), version.getBusinessVersion()) || fileVersions.contains(version.getVersion()))
                    .forEach(version -> ids.add(version.getId()));
        } else if ("FUNCTION".equals(head.getResourceType())) {
            functionVersions.selectList(new LambdaQueryWrapper<RuleFunctionVersion>()
                    .select(RuleFunctionVersion::getId, RuleFunctionVersion::getFunctionId, RuleFunctionVersion::getBusinessVersion)
                    .eq(RuleFunctionVersion::getFunctionId, head.getResourceId())).stream()
                    .filter(version -> Objects.equals(head.getResourceId(), version.getFunctionId()) && Objects.equals(head.getDisplayVersion(), version.getBusinessVersion()))
                    .forEach(version -> ids.add(version.getId()));
        }
        for (var revision : line) if (!"RULE".equals(head.getResourceType()) && (head.getResourceType() + "_VERSION").equals(revision.getLegacySourceType()) && revision.getLegacySourceId() != null)
            ids.add(revision.getLegacySourceId());
        return ids;
    }

    /**
     * 将消费者快照中的可选标识读取为长整数。
     *
     * @param value 待检查的字段值
     * @return 主键数值，缺失时为 null
     */
    private static Long number(Object value) { return value == null ? null : Long.valueOf(String.valueOf(value)); }
}
