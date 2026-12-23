package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.model.entity.GovernedResourceVersion;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 按业务版本号组织不可变历史记录。同一业务版本再次发布时使用新修订作为当前版本，原记录继续保留。
 */
public final class ResourceVersionLines {
    /**
     * 限制实例化，历史列表和版本操作共用业务版本选择逻辑。
     */
    private ResourceVersionLines() { }

    /** 计价配置只允许新增审批版本，不直接改动已生效的计价指向。 */
    public static boolean canPublishIndependent(String type) {
        return canSelectLatest(type) || GovernanceResourceTypes.BILLING_POLICY.equals(type);
    }

    /** 仅配置型资源可以切换，计费流水、批量操作和独立环境仍走各自的发布流程。 */
    public static boolean canSelectLatest(String type) {
        return java.util.Set.of("PROJECT", "VARIABLE", "DATA_OBJECT", "MODEL", "RULE", "EXPERIMENT", "FUNCTION",
                "LIST_LIBRARY", "EXTERNAL_DATASOURCE", "EXTERNAL_API", "DATABASE", "SFTP", "FIELD_VALIDATION",
                "BILLING_CONFIG").contains(type);
    }

    /**
     * 按业务版本分组，每组仅保留修订序号最大的记录。
     *
     * @param history 同一资源的版本历史
     * @return 按业务版本号降序排列的最新记录
     */
    public static List<GovernedResourceVersion> heads(List<GovernedResourceVersion> history) {
        Map<Integer, GovernedResourceVersion> result = new LinkedHashMap<>();
        history.stream().sorted(Comparator.comparing(GovernedResourceVersion::getVersionNo).reversed())
                .forEach(version -> result.putIfAbsent(version.getDisplayVersion(), version));
        return result.values().stream().sorted(Comparator.comparing(GovernedResourceVersion::getDisplayVersion).reversed()).toList();
    }

    /**
     * 通过任一历史记录定位同业务版本的当前修订，已删除时拒绝回退到旧记录。
     *
     * @param history 资源完整历史
     * @param anchor 用于确定业务版本的原记录
     * @return 未删除的当前修订
     */
    public static GovernedResourceVersion head(List<GovernedResourceVersion> history, GovernedResourceVersion anchor) {
        return heads(history).stream().filter(version -> Objects.equals(version.getDisplayVersion(), anchor.getDisplayVersion()))
                .filter(version -> !Boolean.TRUE.equals(version.getDeleted())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("指定业务版本已删除或不存在"));
    }

    /**
     * 核对删除标记和可发布状态。
     *
     * @param version 待检查的版本记录
     * @return 版本存在、未删除且处于有效发布状态时为 true
     */
    public static boolean published(GovernedResourceVersion version) {
        return version != null && !Boolean.TRUE.equals(version.getDeleted())
                && java.util.Set.of("ACTIVE", "ENABLED", "PUBLISHED", "1").contains(String.valueOf(version.getEffectiveStatus()));
    }

    /**
     * 将治理版本还原为含状态和受保护凭据的资源快照。
     *
     * @param version 待检查的版本记录
     * @return 供审批比对和应用的配置快照
     */
    public static ResourceSnapshot snapshot(GovernedResourceVersion version) {
        return new ResourceSnapshot(version.getSnapshotJson(), version.getEffectiveStatus(),
                version.getSecretPayloadCiphertext(), version.getSecretDigest());
    }
}
