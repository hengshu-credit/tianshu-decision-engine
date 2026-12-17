package com.hengshucredit.rule.server.governance;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.GovernedResource;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.mapper.GovernedResourceMapper;
import com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper;
import jakarta.annotation.Resource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.util.Map;

/**
 * 为已有业务记录建立首个治理版本并关联生效指针，遇到并发接入时复用已登记的同一资源。
 */
@Service
public class GovernanceResourceBootstrapService {

    @Resource
    private GovernedResourceMapper resourceMapper;
    @Resource
    private GovernedResourceVersionMapper versionMapper;
    @Resource
    private GovernedResourceAdapterRegistry adapterRegistry;

    /**
     * 对尚未纳入审批的资源建立基准版本并绑定生效指针，遇到并发接入时复用已创建的记录。
     *
     * @param resourceType 治理资源类型
     * @param resourceId 业务资源主键
     * @return 已有或刚完成接入的治理资源
     */
    @Transactional
    public GovernedResource ensure(String resourceType,
                                   Long resourceId) {
        String type = normalizeType(resourceType);
        GovernedResource existing = find(type, resourceId);
        if (existing != null) {
            return existing;
        }
        ResourceSnapshot snapshot = adapterRegistry.require(type)
                .loadEffective(resourceId);
        GovernedResource resource = new GovernedResource();
        resource.setResourceType(type);
        resource.setResourceId(resourceId);
        resource.setProjectId(projectId(type, resourceId,
                snapshot.snapshotJson()));
        resource.setEffectiveVersionNo(0);
        resource.setEffectiveStatus(snapshot.effectiveStatus());
        try {
            resourceMapper.insert(resource);
        } catch (DuplicateKeyException conflict) {
            GovernedResource concurrent = find(type, resourceId);
            if (concurrent != null) {
                return concurrent;
            }
            throw conflict;
        }

        GovernedResourceVersion version =
                new GovernedResourceVersion();
        version.setGovernedResourceId(resource.getId());
        version.setResourceType(type);
        version.setResourceId(resourceId);
        version.setVersionNo(1);
        Object businessVersion = CanonicalJson.readMap(snapshot.snapshotJson()).get("businessVersion");
        if (businessVersion instanceof Number number && number.intValue() > 0) version.setBusinessVersion(number.intValue());
        version.setSnapshotJson(snapshot.snapshotJson());
        version.setSnapshotDigest(
                Sha256Digests.text(snapshot.snapshotJson()));
        version.setSecretPayloadCiphertext(
                snapshot.secretPayloadCiphertext());
        version.setSecretDigest(snapshot.secretDigest());
        version.setEffectiveStatus(snapshot.effectiveStatus());
        version.setChangeSummary("接入统一生命周期时建立基准版本");
        version.setLegacySourceType(type);
        version.setLegacySourceId(resourceId);
        version.setCreateBy("SYSTEM_MIGRATION");
        versionMapper.insert(version);

        resource.setEffectiveVersionId(version.getId());
        resource.setEffectiveVersionNo(version.getDisplayVersion());
        if (resourceMapper.linkBaselineVersion(resource.getId(), version.getId(), version.getDisplayVersion()) != 1) {
            throw new IllegalStateException("资源基准版本已变化，请重新读取");
        }
        return resource;
    }

    /**
     * 按类型和业务主键检查是否已经完成治理接入。
     *
     * @param resourceType 治理资源类型
     * @param resourceId 业务资源主键
     * @return 匹配的治理记录，未接入时为 null
     */
    private GovernedResource find(String resourceType,
                                  Long resourceId) {
        return resourceMapper.selectOne(new LambdaQueryWrapper<
                        GovernedResource>()
                        .eq(GovernedResource::getResourceType,
                                resourceType)
                        .eq(GovernedResource::getResourceId, resourceId)
                        .last("LIMIT 1"));
    }

    /**
     * 识别治理资源归属，项目自身直接使用业务主键。
     *
     * @param resourceType 治理资源类型
     * @param resourceId 业务资源主键
     * @param snapshotJson 资源配置的快照文本
     * @return 归属项目 ID，无可用数值时为 null
     */
    private Long projectId(String resourceType,
                           Long resourceId,
                           String snapshotJson) {
        if (GovernanceResourceTypes.PROJECT.equals(resourceType)) {
            return resourceId;
        }
        Map<String, Object> value =
                CanonicalJson.readMap(snapshotJson);
        Object projectId = value.get("projectId");
        if (projectId instanceof Number number) {
            return number.longValue();
        }
        return null;
    }

    /**
     * 为基准版本登记校验并统一资源类型。
     *
     * @param resourceType 治理资源类型
     * @return 去除两端空白的大写资源类型
     */
    private String normalizeType(String resourceType) {
        if (resourceType == null || resourceType.isBlank()) {
            throw new IllegalArgumentException("资源类型不能为空");
        }
        return resourceType.trim().toUpperCase(Locale.ROOT);
    }
}
