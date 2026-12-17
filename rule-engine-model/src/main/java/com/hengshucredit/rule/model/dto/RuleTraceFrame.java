package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 一次规则或子规则执行的追踪节点。按事件顺序和子节点还原调用过程，使用实际修订与制品摘要核对版本。 */
@Data
public class RuleTraceFrame {

    /** 追踪树数据格式版本，当前默认值为 2。 */
    private int schemaVersion = 2;
    /** 本次规则调用的追踪号。 */
    private String traceId;
    /** 当前节点的追踪类型，默认 RULE。 */
    private String traceKind = "RULE";
    /** 该节点执行的规则定义主键。 */
    private Long ruleId;
    /** 实际执行的规则业务版本号。 */
    private Integer ruleVersion;
    /** 当次调用使用的修订主键。 */
    private Long revisionId;
    /** 业务版本到发布快照的绑定主键。 */
    private Long versionBindingId;
    /** 被选中快照在版本绑定中的代次。 */
    private Long bindingGeneration;
    /** 当次调用执行制品的内容摘要。 */
    private String artifactDigest;
    /** 执行时记录的规则编码。 */
    private String ruleCode;
    /** 执行时记录的规则名称。 */
    private String ruleName;
    /** 决定如何展示本节点的规则模型类型。 */
    private String modelType;
    /** 用于还原当次设计内容的模型 JSON。 */
    private String modelJson;
    /** 该规则属于全局还是项目范围。 */
    private String scope;
    /** 本次调用的运行状态。 */
    private String status;
    /** 当前节点的执行耗时，单位为毫秒。 */
    private long durationMs;
    /** 按执行过程记录的运行事件。 */
    private List<Object> events = new ArrayList<>();
    /** 表达式引擎采集的求值轨迹。 */
    private List<Object> expressionTrace = new ArrayList<>();
    /** 由当前规则触发的下级规则追踪节点。 */
    private List<RuleTraceFrame> children = new ArrayList<>();
}
