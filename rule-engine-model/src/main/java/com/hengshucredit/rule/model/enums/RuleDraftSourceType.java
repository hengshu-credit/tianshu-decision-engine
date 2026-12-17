package com.hengshucredit.rule.model.enums;

/** 新建或恢复规则草稿时指定内容来源。与来源主键一起传递，按类型选择对应记录。 */
public enum RuleDraftSourceType {
    /** 从指定规则修订复制内容，传入修订主键。 */
    REVISION,
    /** 从不可变发布快照复制内容，传入快照主键。 */
    VERSION
}
