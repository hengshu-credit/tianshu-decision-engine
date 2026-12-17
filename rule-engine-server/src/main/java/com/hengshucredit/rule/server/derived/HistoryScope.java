package com.hengshucredit.rule.server.derived;

import java.util.Collections;
import java.util.List;

/**
 * 统一限定执行项目与根规则集合，机构访问还需保留发起调用时的凭据身份。
 *
 * @param type 当前规则、所选规则、项目或全局范围类型
 * @param projectId 根请求实际执行的项目主键
 * @param ruleIds 指定的根规则定义主键集合
 * @param excludedTrace 需从历史中排除的当前请求追踪号
 * @param credentialId 原始机构访问凭据主键，普通请求为空
 */
record HistoryScope(String type, Long projectId, List<Long> ruleIds, String excludedTrace, Long credentialId) {
    /**
     * 构建无需按机构凭据隔离但需排除当前请求的范围。
     *
     * @param type 当前规则、所选规则、项目或全局范围类型
     * @param projectId 根请求实际执行的项目主键
     * @param ruleIds 指定的根规则定义主键集合
     * @param excludedTrace 需从历史中排除的当前请求追踪号
     */
    HistoryScope(String type, Long projectId, List<Long> ruleIds, String excludedTrace) {
        this(type, projectId, ruleIds, excludedTrace, null);
    }
    /**
     * 在无当前追踪号时构建普通规则或项目查询范围。
     *
     * @param type 当前规则、所选规则、项目或全局范围类型
     * @param projectId 根请求实际执行的项目主键
     * @param ruleIds 指定的根规则定义主键集合
     */
    HistoryScope(String type, Long projectId, List<Long> ruleIds) { this(type, projectId, ruleIds, null); }
    /**
     * 按范围类型校验项目、规则及凭据的组合。
     *
     * @param type 当前规则、所选规则、项目或全局范围类型
     * @param projectId 根请求实际执行的项目主键
     * @param ruleIds 指定的根规则定义主键集合
     * @param excludedTrace 需从历史中排除的当前请求追踪号
     * @param credentialId 原始机构访问凭据主键，普通请求为空
     */
    HistoryScope {
        if (credentialId != null) {
            if (projectId == null) projectId = 0L;
        } else if (!"GLOBAL".equals(type)) {
            DerivedVariableConfig.require(projectId != null && projectId > 0, "当前项目范围需要明确执行项目");
        } else {
            projectId = null;
        }
        ruleIds = switch (type) {
            case "RULE", "SELECTED_RULES" -> {
                DerivedVariableConfig.require(!ruleIds.isEmpty(), "规则统计范围需要根规则标识");
                yield ruleIds.stream().distinct().sorted().toList();
            }
            case "PROJECT", "GLOBAL" -> List.of();
            default -> throw new IllegalArgumentException("历史统计范围无效");
        };
    }

    /**
     * 由当前根规则推导统计范围，多选规则场景须改用完整集合。
     *
     * @param type 当前规则、所选规则、项目或全局范围类型
     * @param projectId 根请求实际执行的项目主键
     * @param rootRuleId 根规则定义主键
     * @return 当前调用所属的历史范围
     */
    static HistoryScope current(String type, Long projectId, Long rootRuleId) {
        DerivedVariableConfig.require(!"SELECTED_RULES".equals(type), "请提供所选统计规则");
        return new HistoryScope(type, projectId, rootRuleId == null ? List.of() : List.of(rootRuleId));
    }

    /**
     * 生成查询条件前判断是否还需限制根规则。
     *
     * @return 是否存在需要匹配的规则主键
     */
    boolean filtersRules() {
        return !ruleIds.isEmpty();
    }

    /**
     * 重放统计时排除同一追踪号，保留没有追踪号的历史记录。
     *
     * @param sql 待补充过滤条件的查询缓冲区
     * @param parameters 按SQL顺序追加的绑定参数
     * @param traceColumn 查询中的追踪号列名
     */
    void excludeCurrent(StringBuilder sql, List<Object> parameters, String traceColumn) {
        if (excludedTrace != null) {
            sql.append(" AND (").append(traceColumn).append(" IS NULL OR ").append(traceColumn).append(" <> ?)");
            parameters.add(excludedTrace);
        }
    }

    /**
     * 按规则数量追加单值匹配或集合条件，项目与全局范围无需追加。
     *
     * @param sql 待补充过滤条件的查询缓冲区
     * @param parameters 按SQL顺序追加的绑定参数
     * @param column 根规则主键列名
     */
    void appendRuleFilter(StringBuilder sql, List<Object> parameters, String column) {
        if (!filtersRules()) return;
        sql.append(" AND ").append(column);
        if (ruleIds.size() == 1) sql.append(" = ?");
        else sql.append(" IN (").append(String.join(",", Collections.nCopies(ruleIds.size(), "?"))).append(')');
        parameters.addAll(ruleIds);
    }
}
