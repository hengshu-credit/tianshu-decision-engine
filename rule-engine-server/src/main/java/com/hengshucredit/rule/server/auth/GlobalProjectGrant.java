package com.hengshucredit.rule.server.auth;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/** Scope of one managed caller credential. The deployment signing key has a separate identity. */
public record GlobalProjectGrant(Mode mode, Set<Long> projectIds) {
    public enum Mode { GLOBAL_ONLY, SELECTED, ALL }
    public static final GlobalProjectGrant GLOBAL_ONLY = new GlobalProjectGrant(Mode.GLOBAL_ONLY, Set.of());

    public GlobalProjectGrant {
        if (mode == null || projectIds == null || projectIds.stream().anyMatch(id -> id == null || id <= 0))
            throw new IllegalArgumentException("项目授权范围或项目 ID 无效");
        if (mode != Mode.SELECTED && !projectIds.isEmpty())
            throw new IllegalArgumentException("仅指定项目模式可以填写项目 ID");
        projectIds = Set.copyOf(projectIds);
    }

    public static Mode parse(String value) {
        if (value == null) return Mode.GLOBAL_ONLY;
        try {
            return Mode.valueOf(value);
        } catch (IllegalArgumentException unknown) {
            throw new IllegalArgumentException("项目访问范围无效");
        }
    }

    public static GlobalProjectGrant requested(String value, Collection<Long> ids) {
        Mode mode = parse(value);
        var result = new GlobalProjectGrant(mode, ids == null ? Set.of() : new HashSet<>(ids));
        if (mode == Mode.SELECTED && result.projectIds.isEmpty())
            throw new IllegalArgumentException("指定项目模式至少需要一个项目");
        return result;
    }

    public boolean allows(Long ownerId) {
        return ownerId == null || ownerId == 0 || (ownerId > 0 && (mode == Mode.ALL || projectIds.contains(ownerId)));
    }
}
