package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.util.MissingValueSemantics;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 统一执行“多个查询值 × 多个名单库”的命中矩阵。 */
@Service
public class ListMatchMatrix {

    public static final String ANY_FIELD_ANY_LIST = "ANY_FIELD_ANY_LIST";
    public static final String ALL_FIELDS_ANY_LIST = "ALL_FIELDS_ANY_LIST";
    public static final String ANY_FIELD_ALL_LISTS = "ANY_FIELD_ALL_LISTS";
    public static final String ALL_FIELDS_ALL_LISTS = "ALL_FIELDS_ALL_LISTS";

    private final RuleListService ruleListService;

    /**
     * 初始化列表匹配矩阵所需的协作组件。
     *
     * @param ruleListService 名单业务服务
     */
    public ListMatchMatrix(RuleListService ruleListService) {
        this.ruleListService = ruleListService;
    }

    /**
     * 按匹配矩阵计算名单命中结论。调用入口见 {@code RuleExpressionTestService.executeListQuery}。
     *
     * @param listIds 列表主键集合
     * @param values 输入值集合
     * @param combinationMode 组合模式
     * @param matchMode 匹配模式
     * @param itemTypes 条目类型
     * @param matchTime 匹配时间
     * @return 本次操作是否成功
     */
    public boolean match(List<Long> listIds, List<Object> values, String combinationMode,
                         String matchMode, List<String> itemTypes, LocalDateTime matchTime) {
        return matchDetailed(listIds, values, combinationMode, matchMode, itemTypes, matchTime).hit();
    }

    /**
     * 同一次查询的逐项判断，行对应查询内容，列对应名单；不为日志重新执行匹配。
     *
     * @param hit 是否命中
     * @param matrix 矩阵
     */
    public record MatchResult(boolean hit, List<List<Boolean>> matrix) {}

    /**
     * 返回逐名单和逐字段的匹配明细。调用入口见 {@code match}。
     *
     * @param listIds 列表主键集合
     * @param values 输入值集合
     * @param combinationMode 组合模式
     * @param matchMode 匹配模式
     * @param itemTypes 条目类型
     * @param matchTime 匹配时间
     * @return 匹配结果
     * @throws IllegalStateException 名单匹配服务未初始化
     */
    public MatchResult matchDetailed(List<Long> listIds, List<Object> values, String combinationMode,
                                     String matchMode, List<String> itemTypes, LocalDateTime matchTime) {
        return matchSelected(listIds, values, combinationMode, matchMode, itemTypes, matchTime, Map.of());
    }

    public MatchResult matchSelected(List<Long> listIds, List<Object> values, String combinationMode,
            String matchMode, List<String> itemTypes, LocalDateTime matchTime,
            Map<Long, com.hengshucredit.rule.model.entity.RuleListLibrary> versions) {
        validateCombinationMode(combinationMode);
        if (listIds == null || listIds.isEmpty() || values == null || values.isEmpty()) {
            return new MatchResult(false, List.of());
        }
        if (ruleListService == null) {
            throw new IllegalStateException("名单匹配服务未初始化");
        }
        Map<String, Boolean> cells;
        try {
            cells = versions.isEmpty() ? ruleListService.matchCells(listIds, values, itemTypes, matchMode, matchTime)
                    : ruleListService.matchCells(listIds, values, itemTypes, matchMode, matchTime, versions);
        } catch (com.baomidou.mybatisplus.core.exceptions.MybatisPlusException uninitializedStore) {
            cells = new java.util.LinkedHashMap<>();
            for (Long listId : listIds) {
                for (Object value : values) {
                    cells.put(String.valueOf(listId) + '\u0000' + String.valueOf(value),
                            ruleListService.match(listId, value, itemTypes, matchMode));
                }
            }
        }
        List<List<Boolean>> matrix = new ArrayList<>();
        for (Object value : values) {
            List<Boolean> row = new ArrayList<>();
            for (Long listId : listIds) row.add(cell(cells, listId, value));
            matrix.add(List.copyOf(row));
        }
        return new MatchResult(combine(cells, listIds, values, combinationMode), List.copyOf(matrix));
    }

    /**
     * 按配置的组合方式合并命中结果。供 {@code matchDetailed} 使用。
     *
     * @param cells 单元格
     * @param listIds 列表主键集合
     * @param values 输入值集合
     * @param combinationMode 组合模式
     * @return 本次操作是否成功
     */
    private boolean combine(Map<String, Boolean> cells, List<Long> listIds, List<Object> values, String combinationMode) {
        if (ANY_FIELD_ANY_LIST.equals(combinationMode)) {
            for (Object value : values) {
                for (Long listId : listIds) {
                    if (cell(cells, listId, value)) return true;
                }
            }
            return false;
        }
        if (ALL_FIELDS_ANY_LIST.equals(combinationMode)) {
            for (Object value : values) {
                boolean fieldMatched = false;
                for (Long listId : listIds) {
                    if (cell(cells, listId, value)) {
                        fieldMatched = true;
                        break;
                    }
                }
                if (!fieldMatched) return false;
            }
            return true;
        }
        if (ANY_FIELD_ALL_LISTS.equals(combinationMode)) {
            for (Object value : values) {
                boolean fieldMatched = true;
                for (Long listId : listIds) {
                    if (!cell(cells, listId, value)) {
                        fieldMatched = false;
                        break;
                    }
                }
                if (fieldMatched) return true;
            }
            return false;
        }
        for (Object value : values) {
            for (Long listId : listIds) {
                if (!cell(cells, listId, value)) return false;
            }
        }
        return true;
    }

    /**
     * 取出指定名单与字段交点的匹配结果。供 {@code combine} 使用。
     *
     * @param cells 单元格
     * @param listId 名单库主键
     * @param value 待处理的原值
     * @return 本次操作是否成功
     */
    private boolean cell(Map<String, Boolean> cells, Long listId, Object value) {
        if (MissingValueSemantics.isMissing(value)) return false;
        return Boolean.TRUE.equals(cells.get(cellKey(listId, value)));
    }

    /**
     * 构造定位矩阵单元格的键。供 {@code cell} 使用。
     *
     * @param listId 名单库主键
     * @param value 待处理的原值
     * @return 定位矩阵单元格的键
     */
    private String cellKey(Long listId, Object value) {
        return String.valueOf(listId) + '\u0000' + String.valueOf(value);
    }

    /**
     * 检查名单组合逻辑是否属于支持的模式。供 {@code matchDetailed} 使用。
     *
     * @param mode 处理模式
     * @throws IllegalArgumentException 不支持的名单组合模式
     */
    private static void validateCombinationMode(String mode) {
        if (!ANY_FIELD_ANY_LIST.equals(mode) && !ALL_FIELDS_ANY_LIST.equals(mode)
                && !ANY_FIELD_ALL_LISTS.equals(mode) && !ALL_FIELDS_ALL_LISTS.equals(mode)) {
            throw new IllegalArgumentException("不支持的名单组合模式: " + mode);
        }
    }
}
