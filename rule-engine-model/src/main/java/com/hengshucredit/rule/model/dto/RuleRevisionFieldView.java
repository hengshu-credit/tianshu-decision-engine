package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 精确修订的只读字段视图；ID以字符串传输，避免浏览器丢失大整数精度。 */
@Data
public class RuleRevisionFieldView {
    /** 所属规则定义主键的字符串形式。 */
    private String definitionId;
    /** 本次查询的精确修订主键。 */
    private String revisionId;
    /** 同一规则内递增的修订序号。 */
    private Integer revisionNo;
    /** 读取视图时修订所处的生命周期状态。 */
    private String revisionState;
    /** 字段结构的可用状态，区分 AVAILABLE、INVALID 和 UNAVAILABLE。 */
    private String status;
    /** 字段来自草稿分析或冻结制品，无法取得时为 UNAVAILABLE。 */
    private String source;
    /** 字段视图只供查看，默认禁止编辑。 */
    private boolean readOnly = true;
    /** 引用主键按当前环境或原制品环境解释。 */
    private String referenceNamespace;
    /** 标明校验配置来自当前设置还是冻结的引用标识。 */
    private String validationSource;
    /** 规则所属决策模型类型。 */
    private String modelType;
    /** 冻结内容对应的制品主键，草稿可为空。 */
    private String artifactId;
    /** 用于核对精确修订的制品摘要。 */
    private String artifactDigest;
    /** 按本修订解析出的输入字段及引用。 */
    private List<Map<String, Object>> inputFields = new ArrayList<>();
    /** 按本修订解析出的输出字段及引用。 */
    private List<Map<String, Object>> outputFields = new ArrayList<>();
    /** 字段缺失、引用失效等诊断及位置。 */
    private List<Map<String, Object>> diagnostics = new ArrayList<>();
    /** 按输入属性名索引的结构及类型约束。 */
    private Map<String, Object> inputPropertySchemas = new LinkedHashMap<>();
    /** 按输出属性名索引的结构及类型约束。 */
    private Map<String, Object> outputPropertySchemas = new LinkedHashMap<>();
    /** 由模型分析识别出的局部输出名称集合。 */
    private Set<String> localOutputNames = new LinkedHashSet<>();
}
