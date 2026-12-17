package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;
import java.util.List;

/** 规则的基本信息和当前设计、发布版本。按主键读取工作区内容和字段，历史执行归属另取修订与制品快照。 */
@Data
@TableName("rule_definition")
public class RuleDefinition {
    /** 规则定义主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 所属项目 ID。 */
    private Long projectId;
    /** 所属项目编码。 */
    private String projectCode;
    /** 所属项目名称。 */
    private String projectName;
    /** 规则编码（客户端调用标识）。 */
    private String ruleCode;
    /** 规则名称。 */
    private String ruleName;
    /** 规则的设计器类型，用于选择对应的编译器和展示方式。 */
    private String modelType;
    /** 规则描述。 */
    private String description;
    /** 作用范围，GLOBAL=全局，PROJECT=项目级。 */
    private String scope;
    /** 当前设计版本号。 */
    private Integer currentVersion;
    /** 当前发布的业务版本号，具体快照需按版本绑定查询。 */
    private Integer publishedVersion;
    /** 规则状态，-1=已逻辑删除，0=草稿，1=已发布，2=已下线。 */
    private Integer status;
    /** JSON 字符串（旧格式，迁移后可忽略）；优先读取 inputFieldsJson / outputFieldsJson */
    private String inputFields;
    /** 历史输出字段 JSON，当前字段配置见 outputFieldsJson。 */
    private String outputFields;
    /** 创建规则定义的操作人。 */
    private String createBy;
    /** 规则定义的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 最近更新规则定义的操作人。 */
    private String updateBy;
    /** 规则定义最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;

    // ===== 以下为非数据库字段 =====

    /** 输入字段列表（从 rule_definition_input_field 表读取） */
    @TableField(exist = false)
    private List<RuleDefinitionInputField> inputFieldsJson;

    /** 输出字段列表（从 rule_definition_output_field 表读取） */
    @TableField(exist = false)
    private List<RuleDefinitionOutputField> outputFieldsJson;

    /** 当前项目与全局规则的关联记录 ID；项目自有规则为空。 */
    @TableField(exist = false)
    private Long projectBindingId;

    /** 当前一次运行的根 Trace，仅在运行时传递给计费，不落规则定义表。 */
    @TableField(exist = false)
    private String executionTraceId;
    /** 传给计费模块的本次执行尝试序号。 */
    @TableField(exist = false)
    private Integer executionAttemptNo;
    /** 本次实际执行的业务版本号，供计费归因。 */
    @TableField(exist = false)
    private Integer executionVersion;
    /** 本次计费对应的规则修订主键。 */
    @TableField(exist = false)
    private Long executionRevisionId;
    /** 本次计费对应的决策制品摘要。 */
    @TableField(exist = false)
    private String executionArtifactDigest;
}
