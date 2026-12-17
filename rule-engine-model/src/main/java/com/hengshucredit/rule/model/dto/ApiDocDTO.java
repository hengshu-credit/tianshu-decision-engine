package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 项目接口文档的导出数据。按项目汇集规则、实验及关联字段，用发布快照生成调用契约和场景，鉴权部分只提供接入说明。 */
@Data
public class ApiDocDTO {
    /** 导出时的对外结果码映射快照，供离线文档与 OpenAPI 示例使用。 */
    private com.hengshucredit.rule.model.ExternalCodeMapping codeMapping;
    /** 项目基本信息 */
    private ProjectInfo project;
    /** 项目接口文档收录的规则及其已发布字段契约。 */
    private java.util.List<RuleInfo> rules;
    /** 当前项目可调用的分流实验。 */
    private java.util.List<ExperimentInfo> experiments;
    /** 项目已启用鉴权方式的安全摘要，不包含任何凭据 */
    private java.util.List<AuthenticationInfo> authentications;
    /** 文档中的变量定义及其取值约束。 */
    private java.util.List<VariableInfo> variables;
    /** 数据对象列表 */
    private java.util.List<DataObjectInfo> dataObjects;
    /** 自定义函数列表 */
    private java.util.List<FunctionInfo> functions;

    /** 接口文档中的项目概况。调用方可据项目编码识别所属项目，内部关联保留项目主键。 */
    @Data
    public static class ProjectInfo {
        /** 项目主键，用于关联同一项目下的资源。 */
        private Long id;
        /** 项目对外使用的编码。 */
        private String projectCode;
        /** 控制台显示的项目名称。 */
        private String projectName;
        /** 项目用途说明。 */
        private String description;
        /** 项目启用状态，1 表示启用，0 表示停用。 */
        private Integer status;
    }

    /** 单条规则的接口说明。以实际生效的修订和制品为准，使用字段结构前先核对可信状态和诊断。 */
    @Data
    public static class RuleInfo {
        /** 规则定义主键。 */
        private Long id;
        /** 调用规则时使用的原始编码。 */
        private String ruleCode;
        /** 文档展示的规则名称。 */
        private String ruleName;
        /** 规则使用的决策模型类型。 */
        private String modelType;
        /** 模型类型的中文名称。 */
        private String modelTypeLabel;
        /** 规则用途说明。 */
        private String description;
        /** 当前设计版本号。 */
        private Integer currentVersion;
        /** 对外生效的业务版本号。 */
        private Integer publishedVersion;
        /** 实际对外生效制品的修订和摘要；不包含任何密钥或完整契约秘密。 */
        private Long publishedRevisionId;
        /** 与已发布修订对应的制品摘要。 */
        private String publishedArtifactDigest;
        /** 该规则是否启用了开放接口契约。 */
        private Boolean openApiEnabled;
        /** 已发布开放接口契约投影；不包含响应 Header 的具体值。 */
        private java.util.Map<String, Object> openApiContract;
        /** 字段契约可信状态：VERIFIED/UNVERIFIED。 */
        private String schemaTrust;
        /** 字段快照校验诊断；不返回工作稿内容。 */
        private java.util.List<String> schemaDiagnostics;
        /** 由已发布字段快照生成的请求/响应 JSON Schema。 */
        private java.util.Map<String, Object> inputSchema;
        /** 已发布输出字段生成的响应 JSON Schema。 */
        private java.util.Map<String, Object> outputSchema;
        /** 规则当前发布状态。 */
        private Integer status;
        /** 发布状态的展示文本。 */
        private String statusLabel;
        /** 该规则的输入变量（完整定义） */
        private java.util.List<VariableInfo> inputVariables;
        /** 该规则的输出变量（完整定义） */
        private java.util.List<VariableInfo> outputVariables;
        /** 该规则的输入数据对象 */
        private java.util.List<DataObjectInfo> inputDataObjects;
        /** 该规则的输出数据对象 */
        private java.util.List<DataObjectInfo> outputDataObjects;
        /** 用户明确选择且与已发布版本匹配的 API 测试场景 */
        private java.util.List<ScenarioInfo> scenarios;
    }

    /** 可供项目调用的分流实验。生成调用参数时先检查是否已解析出完整输入字段。 */
    @Data
    public static class ExperimentInfo {
        /** 调用实验时使用的原始编码。 */
        private String experimentCode;
        /** 实验名称。 */
        private String experimentName;
        /** 实验分流的业务说明。 */
        private String description;
        /** 生产流量按权重或条件分组的方式。 */
        private String routingMode;
        /** 生产路由异常时执行兜底组或暂停的策略。 */
        private String routingErrorPolicy;
        /** 实验调用所需的输入字段定义。 */
        private java.util.List<VariableInfo> inputVariables;
        /** 输入字段是否可用，解析失败时不可将空列表理解为无参。 */
        private boolean inputFieldsAvailable;
    }

    /** 文档中的鉴权方式摘要。说明凭据位置及令牌时限，省略凭据值。 */
    @Data
    public static class AuthenticationInfo {
        /** 鉴权配置的展示名称。 */
        private String authName;
        /** 长期凭据的鉴权方式。 */
        private String authType;
        /** API Key 的传递位置，HEADER 为请求头，QUERY 为查询参数。 */
        private String placement;
        /** 携带 API Key 的请求头名或查询参数名。 */
        private String parameterName;
        /** 临时令牌自签发起的正常有效秒数。 */
        private Integer tokenTtlSeconds;
        /** 正常到期后仍可使用临时令牌的宽限秒数。 */
        private Integer tokenGraceSeconds;
    }

    /** 与已发布规则匹配的文档场景。分别展示请求、响应以及从响应路径提取的业务码。 */
    @Data
    public static class ScenarioInfo {
        /** 已保存场景的主键。 */
        private Long id;
        /** 同一规则下唯一的场景名称。 */
        private String scenarioName;
        /** 本场景覆盖的业务条件和预期行为。 */
        private String description;
        /** 完整请求对象的 JSON 原文。 */
        private String requestJson;
        /** 完整响应对象的 JSON 原文。 */
        private String responseJson;
        /** 从响应外层 code 读取的平台码数值。 */
        private Integer outerCode;
        /** 从响应中提取业务码的字段路径。 */
        private String businessCodePath;
        /** 在业务码路径取得的展示值。 */
        private String businessCode;
        /** 场景在规则下的展示顺序。 */
        private Integer sortOrder;
        /** 场景对应的规则修订主键。 */
        private Long revisionId;
        /** 场景所对应的发布制品摘要。 */
        private String artifactDigest;
    }

    /** 接口字段的说明和取值限制。构造报文时使用原始编码，展示名称和脚本名分别保留。 */
    @Data
    public static class VariableInfo {
        /** 字段在所属资源中的主键。 */
        private Long id;
        /** 报文使用的原始字段编码。 */
        private String varCode;
        /** 便于阅读的字段名称。 */
        private String varLabel;
        /** 字段值的数据类型编码。 */
        private String varType;
        /** 字段类型的中文说明。 */
        private String varTypeLabel;
        /** 字段的取值来源类型。 */
        private String varSource;
        /** 来源类型的展示名称。 */
        private String varSourceLabel;
        /** 未提供输入时可采用的默认值。 */
        private String defaultValue;
        /** 允许的取值范围说明。 */
        private String valueRange;
        /** 供文档展示的示例输入。 */
        private String exampleValue;
        /** 字段业务含义和填写说明。 */
        private String description;
        /** 规则脚本引用该字段时使用的名称。 */
        private String scriptName;
        /** 输入字段没有默认值时为必填；输出字段始终为必填。 */
        private Boolean required;
    }

    /** 结构化字段所属的数据对象。按字段列表及嵌套关系展示对象结构。 */
    @Data
    public static class DataObjectInfo {
        /** 数据对象主键。 */
        private Long id;
        /** 原始对象编码。 */
        private String objectCode;
        /** 文档展示的对象名称。 */
        private String objectLabel;
        /** 对象的结构类型编码。 */
        private String objectType;
        /** 对象结构类型说明。 */
        private String objectTypeLabel;
        /** 对象的来源类型。 */
        private String sourceType;
        /** 来源的展示名称。 */
        private String sourceTypeLabel;
        /** 在脚本中引用该对象的名称。 */
        private String scriptName;
        /** 组成该对象的字段定义。 */
        private java.util.List<FieldInfo> fields;
    }

    /** 对象中的一个字段。父字段编码和引用对象编码供文档展示，持久化关联另用主键。 */
    @Data
    public static class FieldInfo {
        /** 数据对象字段主键。 */
        private Long id;
        /** 报文使用的原始字段编码。 */
        private String varCode;
        /** 便于阅读的字段名称。 */
        private String varLabel;
        /** 字段值的数据类型编码。 */
        private String varType;
        /** 字段类型的中文说明。 */
        private String varTypeLabel;
        /** 规则脚本引用该字段时使用的名称。 */
        private String scriptName;
        /** 该字段所引用对象的展示编码。 */
        private String refObjectCode;
        /** 嵌套字段的父字段编码，顶层可为空。 */
        private String parentVarCode;
    }

    /** 项目接口文档中的函数签名。列出参数和返回类型，省略实际脚本及原生实现内容。 */
    @Data
    public static class FunctionInfo {
        /** 函数定义主键。 */
        private Long id;
        /** 脚本调用时使用的函数编码。 */
        private String funcCode;
        /** 函数展示名称。 */
        private String funcName;
        /** 函数用途说明。 */
        private String description;
        /** 有序参数定义的 JSON 文本。 */
        private String paramsJson;
        /** 函数声明的返回值类型。 */
        private String returnType;
        /** 脚本、Java 类或 Spring Bean 等实现类型。 */
        private String implType;
        /** 实现类型的展示名称。 */
        private String implTypeLabel;
    }
}
