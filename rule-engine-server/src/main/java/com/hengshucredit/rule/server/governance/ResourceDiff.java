package com.hengshucredit.rule.server.governance;

import java.util.Collections;
import java.util.List;

/**
 * 供审批人比较两份配置的汇总和字段明细。
 *
 * @param summary 变化项数量或摘要说明
 * @param fields 按字段路径组织的比对结果
 * @param semanticJson 保留左右两侧公开结构的 JSON
 */
public record ResourceDiff(String summary,
                           List<FieldDiff> fields,
                           String semanticJson) {
    /**
     * 固化差异字段列表，避免展示期间被修改。
     *
     * @param summary 变更数量或差异摘要
     * @param fields 逐项对比结果
     * @param semanticJson 用于进一步对比的公开配置 JSON
     */
    public ResourceDiff {
        fields = fields == null
                ? Collections.emptyList() : List.copyOf(fields);
    }

    /**
     * 一处配置属性或凭据状态的对比结果。
     *
     * @param key 字段的定位路径
     * @param label 界面展示名称
     * @param leftValue 原配置的公开值或受保护提示
     * @param rightValue 候选配置的公开值或受保护提示
     * @param changeType 新增、删除、修改或未变标记
     * @param sensitive 是否属于敏感字段
     * @param changed 是否实际发生改变
     */
    public record FieldDiff(String key,
                            String label,
                            Object leftValue,
                            Object rightValue,
                            String changeType,
                            boolean sensitive,
                            boolean changed) {
    }
}
