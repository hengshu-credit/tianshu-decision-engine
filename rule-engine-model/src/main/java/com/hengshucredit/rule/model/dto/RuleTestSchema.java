package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 测试页所需的输入、输出与示例数据。按输入字段创建表单，运行时节点单独展示，执行前核对来源身份。 */
@Data
public class RuleTestSchema {
    /** 测试调用方应填写的外部字段。 */
    private List<ResolvedField> inputs = new ArrayList<>();
    /** 由引擎解析的中间字段及其取值来源。 */
    private List<ResolvedField> runtimeNodes = new ArrayList<>();
    /** 按子规则主键和业务版本绑定冻结本次测试允许调用的制品身份。 */
    private Map<String, String> ruleBindings = new LinkedHashMap<>();
    /** 供展示结果和配置断言的输出字段。 */
    private List<ResolvedField> outputs = new ArrayList<>();
    /** 按字段路径组装的测试输入，可来自已存默认值或自动生成。 */
    private Map<String, Object> sampleParams = new LinkedHashMap<>();
    /** 字段解析和样本路径冲突等说明。 */
    private List<String> diagnostics = new ArrayList<>();
    /** 与本次字段结构同时解析的测试来源及制品身份。 */
    private RuleTestExecutionIdentity executionIdentity;
    /** 请求 includeDesign 时可一并返回的设计模型 JSON。 */
    private String modelJson;
    /** 服务端是否已准备测试示例，加载已保存默认值时也为 true。 */
    private boolean generatedExamples;
    /** 示例参数是否取自用户已保存的默认输入。 */
    private boolean savedDefault;
}
