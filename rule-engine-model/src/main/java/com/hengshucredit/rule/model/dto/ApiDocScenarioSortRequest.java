package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.util.List;

/** 更新同一规则下的场景顺序。服务端按传入列表的位置从零开始写入排序值。 */
@Data
public class ApiDocScenarioSortRequest {
    /** 按目标顺序排列的场景主键，禁止重复、空值或跨规则引用。 */
    private List<Long> scenarioIds;
}
