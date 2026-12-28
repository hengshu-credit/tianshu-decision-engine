package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;
import java.util.List;

/** 规则当前对外提供的执行内容。同步给客户端时补齐版本绑定、冻结函数和本地执行限制，历史定位依赖修订和制品摘要。 */
@Data
@TableName("rule_published")
public class RulePublished {
    /** 规则上线记录主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 规则编码。 */
    private String ruleCode;
    /** 规则定义 ID。 */
    private Long definitionId;
    /** 规则修订标识。 */
    private Long revisionId;
    /** 决策制品标识。 */
    private Long artifactId;
    /** 决策制品的 SHA-256 摘要。 */
    private String artifactDigest;
    /** 规则所属项目编码 */
    private String projectCode;
    /** 规则所属项目 ID，仅用于同步给全局客户端生成项目级 trace。 */
    @TableField(exist = false)
    private Long projectId;
    /** 上线的规则业务版本号。 */
    private Integer version;
    /** 本次同步选中的规则业务版本绑定主键。 */
    @TableField(exist = false)
    private Long versionBindingId;
    /** 绑定指向当前快照时的代次，覆盖发布后递增。 */
    @TableField(exist = false)
    private Long bindingGeneration;
    /** 是否从外部导入的制品解析执行内容。 */
    @TableField(exist = false)
    private boolean imported;
    /** 从导入制品组件标识到目标环境资源主键的显式绑定。 */
    @TableField(exist = false)
    private java.util.Map<String, Long> importBindings;
    /** 规则的设计器类型，用于选择对应的编译器和展示方式。 */
    private String modelType;
    /** 编译后脚本。 */
    private String compiledScript;
    /** 编译产物类型，QLEXPRESS=规则表达式脚本。 */
    private String compiledType;
    /** 随已发布脚本冻结的模型设计 JSON。 */
    private String modelJson;
    /** 已发布的规则契约快照，包含开放接口和幂等配置。 */
    private String openApiConfigJson;
    /** 已核对的执行输入及校验项，旧同步协议未提供时为空。 */
    @TableField(exist = false)
    private List<com.hengshucredit.rule.model.dto.SdkInputField> inputFields;
    /** 同步给客户端的输出脚本名列表，用于提取规则返回字段。 */
    @TableField(exist = false)
    private List<String> outputScriptNames;
    /** 客户端本地执行使用的制品函数定义；空集合表示已验证无外部函数，null表示旧同步协议。 */
    @TableField(exist = false)
    private List<RuleFunction> frozenFunctions;
    /** 本地执行条件不满足时标记该规则需要服务端执行。 */
    @TableField(exist = false)
    private boolean requiresServerExecution;
    /** 客户端无法本地执行时可展示的原因。 */
    @TableField(exist = false)
    private String serverExecutionReason;
    /** 状态，0-已下线，1-已上线。 */
    private Integer status;
    /** 执行本次规则发布的操作人。 */
    private String publishBy;
    /** 发布时间。 */
    private LocalDateTime publishTime;
    /** 下线时间。 */
    private LocalDateTime offlineTime;
}
