package com.hengshucredit.rule.server.governance;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

/** 只读目录保留业务实体的现有 JSON 字段，并附带当前生产版本号。 */
public record VersionedCatalogEntry<T>(@JsonUnwrapped T resource, Integer displayVersion) { }
