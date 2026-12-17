package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 在同一规则下复制已有测试场景。原场景由路径指定，副本使用新名称，默认不加入接口文档。 */
@Data
public class ApiDocScenarioCopyRequest {
    /** 副本的新名称，在当前规则下须唯一。 */
    private String scenarioName;
}
