package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 请求指定资源的测试字段结构。规则测试可选修订或画布来源，实验测试可选配置版本。 */
@Data
public class RuleTestSchemaRequest {
    /** 测试目标类型，支持 RULE、MODEL、VARIABLE 或 EXPERIMENT。 */
    private String targetType;
    /** 当前测试目标在对应资源表中的主键。 */
    private Long targetId;
    /** 解析测试字段时的项目上下文。 */
    private Long projectId;
    /** 解析画布时使用的规则模型类型。 */
    private String modelType;
    /** 试算或预览时提供的模型原文，不能混入指定快照的测试。 */
    private String modelJson;
    /** 指定规则测试的修订、版本或画布来源。 */
    private RuleTestExecutionSource executionSource;
    /** 规则测试页需要与输入及执行身份同一次解析的设计内容。 */
    private boolean includeDesign;
    /** 实验配置选择方式，LATEST 使用最新配置，FIXED 指定历史版本。 */
    private String versionMode;
    /** FIXED 模式下指定的实验配置版本主键。 */
    private Long versionId;
}
