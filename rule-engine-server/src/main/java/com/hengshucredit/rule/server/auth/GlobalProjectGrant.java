package com.hengshucredit.rule.server.auth;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * 单项机构凭据的可执行项目范围，部署级全局签名由另一种身份表示。
 *
 * @param mode 机构访问模式
 * @param projectIds SELECTED 模式下显式授权的项目主键集合
 */
public record GlobalProjectGrant(Mode mode, Set<Long> projectIds) {
    /** GLOBAL_ONLY 仅全局，SELECTED 附加指定项目，ALL 包含所有项目，实际启用状态另行核验。 */
    public enum Mode { GLOBAL_ONLY, SELECTED, ALL }
    public static final GlobalProjectGrant GLOBAL_ONLY = new GlobalProjectGrant(Mode.GLOBAL_ONLY, Set.of());

    /**
     * 校验模式与项目集合匹配、主键均为正数后复制不可变集合，避免调用方修改授权快照。
     *
     * @param mode 机构访问模式
     * @param projectIds SELECTED 模式下显式授权的项目主键集合
     */
    public GlobalProjectGrant {
        if (mode == null || projectIds == null || projectIds.stream().anyMatch(id -> id == null || id <= 0))
            throw new IllegalArgumentException("项目授权范围或项目 ID 无效");
        if (mode != Mode.SELECTED && !projectIds.isEmpty())
            throw new IllegalArgumentException("仅指定项目模式可以填写项目 ID");
        projectIds = Set.copyOf(projectIds);
    }

    /**
     * 解析持久化的访问模式，未知取值拒绝处理。
     *
     * @param value 访问模式原文
     * @return 对应模式，null 默认仅允许全局资源
     */
    public static Mode parse(String value) {
        if (value == null) return Mode.GLOBAL_ONLY;
        try {
            return Mode.valueOf(value);
        } catch (IllegalArgumentException unknown) {
            throw new IllegalArgumentException("项目访问范围无效");
        }
    }

    /**
     * 校验新提交的授权范围并对项目去重，指定项目模式至少选择一项。
     *
     * @param value 请求中的访问模式
     * @param ids 调用方显式选择的项目主键
     * @return 可供后续授权检查的不可变范围
     */
    public static GlobalProjectGrant requested(String value, Collection<Long> ids) {
        Mode mode = parse(value);
        var result = new GlobalProjectGrant(mode, ids == null ? Set.of() : new HashSet<>(ids));
        if (mode == Mode.SELECTED && result.projectIds.isEmpty())
            throw new IllegalArgumentException("指定项目模式至少需要一个项目");
        return result;
    }

    /**
     * 按资源真实归属检查该凭据允许的项目范围。
     *
     * @param ownerId 资源归属项目主键，null 或 0 表示全局
     * @return 全局资源允许，项目资源须在清单内或使用 ALL
     */
    public boolean allows(Long ownerId) {
        return ownerId == null || ownerId == 0 || (ownerId > 0 && (mode == Mode.ALL || projectIds.contains(ownerId)));
    }
}
