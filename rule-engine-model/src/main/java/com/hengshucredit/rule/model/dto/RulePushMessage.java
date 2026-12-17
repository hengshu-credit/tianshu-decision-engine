package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.util.List;

/** Redis 推送的规则或函数变更。客户端按作用域和动作选择更新或移除的内容，按操作标识去重。 */
@Data
public class RulePushMessage {
    /** 发布操作唯一 ID；客户端用于幂等去重重复 Redis 投递。 */
    private String operationId;
    /** 客户端需要更新或移除的规则编码。 */
    private String ruleCode;
    /** 推送携带的规则版本号，发布时取业务版本号。 */
    private Integer version;
    /** 本次规则变更对应的修订主键。 */
    private Long revisionId;
    /** 发生变更的规则定义主键。 */
    private Long definitionId;
    /** 所选业务版本的绑定主键。 */
    private Long versionBindingId;
    /** 该绑定当前指向的快照代次。 */
    private Long bindingGeneration;
    /** 用于核对发布内容的制品摘要。 */
    private String artifactDigest;
    /** 规则使用的设计器类型。 */
    private String modelType;
    /** 编译器基于当前模型生成的可执行脚本。 */
    private String compiledScript;
    /** 标识应由哪个引擎解释编译产物。 */
    private String compiledType;
    /** 发布时对应的规则设计模型 JSON。 */
    private String modelJson;
    /** 本地执行后应从脚本上下文读取的输出字段名。 */
    private List<String> outputScriptNames;
    /** 发出此次变更的 Unix 毫秒时间戳。 */
    private Long publishTime;
    /** 动作类型：PUBLISH / UNPUBLISH / DELETE / FUNC_UPDATE / FUNC_DELETE */
    private String action;
    /** 规则所属项目编码 */
    private String projectCode;
    /** 推送资源作用域：GLOBAL / PROJECT */
    private String scope;

    // ── 函数推送字段（action = FUNC_UPDATE / FUNC_DELETE 时使用） ──
    /** 客户端注册或移除目标函数时使用的编码。 */
    private String funcCode;
    /** 随函数更新下发的展示名称。 */
    private String funcName;
    /** 实现类型：SCRIPT / JAVA / BEAN */
    private String funcImplType;
    /** SCRIPT 类型的脚本内容 */
    private String funcImplScript;
    /** JAVA 类型的全限定类名 */
    private String funcImplClass;
    /** 方法名（JAVA/BEAN） */
    private String funcImplMethod;
    /** Spring Bean 名称（BEAN） */
    private String funcImplBeanName;
    /** 函数参数 JSON */
    private String funcParamsJson;
}
