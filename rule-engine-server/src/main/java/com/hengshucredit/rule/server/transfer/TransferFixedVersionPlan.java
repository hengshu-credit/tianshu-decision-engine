package com.hengshucredit.rule.server.transfer;

import static com.hengshucredit.rule.server.security.PublishedDependencyRead.readPublished;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.GovernedResource;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import com.hengshucredit.rule.server.mapper.GovernedResourceMapper;
import com.hengshucredit.rule.server.governance.GovernanceResourceBootstrapService;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.DecisionArtifactPackage;
import com.hengshucredit.rule.server.governance.ResourceVersionLines;
import com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper;

import jakarta.annotation.Resource;

import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 上游引用映射完成后，在目标资源所有已发布业务版本中查找内容相同的配置。
 */
@Service
final class TransferFixedVersionPlan {
    @Resource private GovernedResourceVersionMapper versions;
    @Resource private TransferPythonModel pythonModels;
    @Resource private com.hengshucredit.rule.server.governance.GovernedResourceAdapterRegistry adapters;
    @Resource private com.hengshucredit.rule.server.governance.GovernanceSecretCodec secrets;

    /** 环境配置使用显式选定的本机版本。禁止以源端同号主键推测凭据或本机路径。 */
    private void preserveSelectedConnection(TransferResourceType type, Map<String,Object> incoming,
                                            GovernedResourceVersion selected) {
        if (selected==null || !Set.of(TransferResourceType.DATABASE,TransferResourceType.SFTP,
                TransferResourceType.EXTERNAL_DATASOURCE,TransferResourceType.EXTERNAL_API).contains(type)) return;
        var config = secrets.restore(ResourceVersionLines.snapshot(selected));
        TransferProjectUpdate.preserveConnection(type,incoming,config);
    }

    private boolean sameConfiguration(TransferResourceType type, Map<String,Object> incoming, Map<String,Object> existing,
            GovernedResourceVersion head, GovernedResourceVersion local, DecisionArtifactPackage.Component file) {
        if (type==TransferResourceType.MODEL && TransferPythonModel.applies(incoming)) {
            if (!TransferPythonModel.applies(existing) || !TransferProjectUpdate.sameModelFile(existing,file)) return false;
            var left = TransferBundle.copyConfiguration(incoming);
            var right = TransferBundle.copyConfiguration(existing);
            pythonModels.export(right,head.getResourceId());
            TransferPythonModel.normalizeForComparison(left);
            TransferPythonModel.normalizeForComparison(right);
            return "IDENTICAL".equals(TransferResourceComparison.conflict(type,left,right,head.getEffectiveStatus(),file));
        }
        if (local!=null && Set.of(TransferResourceType.DATABASE,TransferResourceType.SFTP,
                TransferResourceType.EXTERNAL_DATASOURCE,TransferResourceType.EXTERNAL_API).contains(type)) {
            if (!Objects.equals(local.getSecretDigest(),head.getSecretDigest())) return false;
            var normalized = adapters.require(type.name()).normalizeDraft(new com.hengshucredit.rule.server.governance.ResourceSnapshot(
                    CanonicalJson.write(incoming),local.getEffectiveStatus(),local.getSecretPayloadCiphertext(),local.getSecretDigest()));
            if (com.hengshucredit.rule.server.governance.ResourceSnapshot.sameConfiguration(type.name(),
                    ResourceVersionLines.snapshot(head),normalized)) return true;
            var left = TransferBundle.copyConfiguration(incoming);
            TransferProjectUpdate.preserveConnection(type,left,CanonicalJson.readMap(local.getSnapshotJson()));
            left.remove("_secretConfigured");
            existing.remove("_secretConfigured");
            return "IDENTICAL".equals(TransferResourceComparison.conflict(type,left,existing,head.getEffectiveStatus(),file));
        }
        return "IDENTICAL".equals(TransferResourceComparison.conflict(type,incoming,existing,head.getEffectiveStatus(),file));
    }

    @Resource private GovernedResourceMapper owners;
    @Resource private GovernanceResourceBootstrapService bootstrap;

    /** 内置资源只绑定目标库真实生效版本。首次接管旧数据只在导入事务中补齐治理记录。 */
    GovernedResourceVersion builtin(TransferBundle.Resource source, long target, boolean lock) {
        var type = TransferKey.parse(source.key()).type();
        if (lock) bootstrap.ensure(type.name(),target);
        var owner = owners.selectOne(new LambdaQueryWrapper<GovernedResource>()
                .eq(GovernedResource::getResourceType,type.name())
                .eq(GovernedResource::getResourceId,target).last(lock,"FOR UPDATE"));
        if (owner==null && !lock) return null;
        var head = owner==null ? null : versions.selectById(owner.getEffectiveVersionId());
        if (!ResourceVersionLines.published(head) || !type.name().equals(head.getResourceType())
                || head.getResourceId()!=target)
            throw new IllegalArgumentException("内置资源缺少有效版本：" + source.key());
        var current = CanonicalJson.readMap(head.getSnapshotJson());
        if (!Objects.equals(source.configuration().get(type.codeField),current.get(type.codeField)))
            throw new IllegalArgumentException("内置资源编码不匹配：" + source.key());
        if (type==TransferResourceType.VARIABLE && (!TransferResourceComparison.sameVariableType(source.configuration(),current)
                || !Objects.equals(source.configuration().get("defaultValue"),current.get("defaultValue"))))
            throw new IllegalArgumentException("内置变量的类型或取值不同，不能复用：" + source.key());
        return head;
    }

    /**
     * 固定版本导入的内容比较结果，同号版本与同内容版本可能不同。
     *
     * @param same 可以直接复用的已发布快照
     * @param numbered 与来源业务版本号一致的目标快照
     */
    record Choice(
            GovernedResourceVersion same, GovernedResourceVersion numbered) {}

    GovernedResourceVersion requirePublished(TransferResourceType type, long target, int business, boolean lock) {
        var rows = readPublished(() -> versions.selectList(new LambdaQueryWrapper<GovernedResourceVersion>()
                .eq(GovernedResourceVersion::getResourceType,type.name())
                .eq(GovernedResourceVersion::getResourceId,target)
                .orderByDesc(GovernedResourceVersion::getVersionNo).last(lock,"FOR UPDATE")));
        return ResourceVersionLines.heads(rows).stream().filter(ResourceVersionLines::published)
                .filter(v -> Objects.equals(v.getDisplayVersion(),business)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("所选目标业务版本已不可用，请重新预检"));
    }

    /**
     * 在有效修订中优先匹配指定业务版本。版本号相同不能替代内容核对。
     *
     * @param source 带来源版本号的迁移资源
     * @param target 目标业务资源主键
     * @param incoming 按目标身份改写后的导入配置
     * @param file 模型文件原件，供比较二进制差异
     * @param lock 是否为后续写入锁定目标记录
     * @return 可复用版本和优先比对的业务版本
     */
    Choice compare(
            TransferBundle.Resource source,
            long target,
            Map<String, Object> incoming,
            DecisionArtifactPackage.Component file,
            boolean lock) {
        var type = TransferKey.parse(source.key()).type();
        var history =
                readPublished(
                        () ->
                                versions.selectList(
                                        new LambdaQueryWrapper<GovernedResourceVersion>()
                                                .eq(
                                                        GovernedResourceVersion::getResourceType,
                                                        type.name())
                                                .eq(GovernedResourceVersion::getResourceId, target)
                                                .orderByDesc(GovernedResourceVersion::getVersionNo)
                                                .last(lock, "FOR UPDATE")));
        GovernedResourceVersion numbered = null, same = null;
        var heads = ResourceVersionLines.heads(history);
        GovernedResourceVersion local = null;
        if (Set.of(TransferResourceType.DATABASE,TransferResourceType.SFTP,
                TransferResourceType.EXTERNAL_DATASOURCE,TransferResourceType.EXTERNAL_API).contains(type)) {
            var owner = owners.selectOne(new LambdaQueryWrapper<GovernedResource>()
                    .eq(GovernedResource::getResourceType,type.name()).eq(GovernedResource::getResourceId,target).last(lock,"FOR UPDATE"));
            local = heads.stream().filter(ResourceVersionLines::published)
                    .filter(h -> source.fixedBusinessVersion()==null ? owner!=null && Objects.equals(h.getId(),owner.getEffectiveVersionId())
                            : Objects.equals(source.fixedBusinessVersion(),h.getDisplayVersion())).findFirst().orElse(null);
            if (local==null) throw new IllegalArgumentException("缺少已核对的连接版本：" + source.key());
            preserveSelectedConnection(type,incoming,local);
            incoming.put("id",target);
            if (type==TransferResourceType.EXTERNAL_API) {
                incoming.remove("projectId");
                incoming.remove("scope");
            }
        }
        for (var head : heads) {
            if (!ResourceVersionLines.published(head)) continue;
            boolean sameNumber =
                    Objects.equals(source.fixedBusinessVersion(), head.getDisplayVersion());
            if (sameNumber) numbered = head;
            var existing = CanonicalJson.readMap(head.getSnapshotJson());
            boolean equal;
            if (type == TransferResourceType.RULE) {
                equal =
                        Objects.equals(incoming.get("modelType"), existing.get("modelType"))
                                && sameRuleContent(incoming.get("content"), existing.get("content"))
                                && sameFieldLabels(incoming, existing);
            } else {
                equal = sameConfiguration(type,incoming,existing,head,local,file);
            }
            if (equal && !Boolean.TRUE.equals(incoming.get("_unresolvedTransferVersion"))
                    && (same == null || sameNumber)) same = head;
        }
        return new Choice(same, numbered);
    }

    /**
     * 检查来源明确保留的规则字段标签是否与目标一致。
     *
     * @param source 源资源配置
     * @param target 目标资源配置
     * @return 来源无需指定标签或标签相同时为 true
     */
    private static boolean sameFieldLabels(Map<String, Object> source, Map<String, Object> target) {
        String requested =
                com.hengshucredit.rule.server.service.ImportedRuleFieldLabels.capture(source);
        return requested == null
                || requested.equals(
                        com.hengshucredit.rule.server.service.ImportedRuleFieldLabels.capture(
                                target));
    }

    /**
     * 按文档内容比较模型 JSON 和 OpenAPI 配置，忽略序列化格式差异。
     *
     * @param incoming 按目标身份改写后的导入配置
     * @param target 目标资源配置
     * @return 两项配置均匹配时为 true
     */
    private static boolean sameRuleContent(Object incoming, Object target) {
        if (!(incoming instanceof Map<?, ?> left) || !(target instanceof Map<?, ?> right))
            return false;
        for (String key : List.of("modelJson", "openApiConfigJson")) {
            Object a = left.get(key), b = right.get(key);
            if (a == null || b == null) {
                if (!Objects.equals(a, b)) return false;
            } else if (!CanonicalJson.sameDocument(
                    a instanceof String s ? s : CanonicalJson.write(a),
                    b instanceof String s ? s : CanonicalJson.write(b))) return false;
        }
        return true;
    }

    /**
     * 按审批申请查找本次实际发布的版本，避免使用未变化的生产指针。
     *
     * @param requestId 审批申请主键
     * @return 已发布的目标版本
     */
    GovernedResourceVersion applied(long requestId) {
        var result =
                versions.selectOne(
                        new LambdaQueryWrapper<GovernedResourceVersion>()
                                .eq(GovernedResourceVersion::getApprovalRequestId, requestId));
        if (!ResourceVersionLines.published(result))
            throw new IllegalStateException("迁移审批缺少生效业务版本：" + requestId);
        return result;
    }
}
