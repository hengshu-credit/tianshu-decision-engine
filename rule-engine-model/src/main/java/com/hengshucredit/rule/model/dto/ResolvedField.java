package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 一条已解析的字段引用。使用引用类型与主键定位定义，根据脚本路径和取值约束构建测试输入。 */
@Data
public class ResolvedField {
    /** 字段所引用资源的主键，按 refType 确定所属资源。 */
    private Long refId;
    /** 变量、对象字段或模型等引用类型。 */
    private String refType;
    /** 来源字段的原始编码。 */
    private String code;
    /** 测试表单中使用的字段说明。 */
    private String label;
    /** 脚本读取字段的名称或嵌套路径。 */
    private String scriptName;
    /** 字段值类型，供解析和生成测试输入。 */
    private String valueType;
    /** 外部输入、计算或其他取值来源。 */
    private String sourceType;
    /** 调用方未提供时可用的缺省值。 */
    private String defaultValue;
    /** 字段元数据携带的测试示例值。 */
    private String exampleValue;
    /** 允许输入的候选值列表文本。 */
    private String validValues;
    /** 解析该字段前依赖的其他字段标识。 */
    private List<String> dependencies = new ArrayList<>();
}
