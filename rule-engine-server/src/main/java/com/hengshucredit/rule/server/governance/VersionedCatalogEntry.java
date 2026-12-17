package com.hengshucredit.rule.server.governance;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

/**
 * 只读目录保留业务实体的现有 JSON 字段，并附带当前生产版本号。
 *
 * @param <T> 可在目录中展示的业务实体类型
 * @param resource 保留原有 JSON 结构的实体
 * @param displayVersion 当前已发布的业务版本号
 */
public record VersionedCatalogEntry<T>(@JsonUnwrapped T resource, Integer displayVersion) { }
