package com.hengshucredit.rule.client.cache;

import lombok.Data;

import java.util.List;

/**
 * SDK 内存中的规则发布快照，包含稳定身份、版本绑定、脚本与冻结函数。解析句柄只在本机使用。
 */
@Data
public class CachedRule {
    @com.alibaba.fastjson.annotation.JSONField(serialize = false, deserialize = false)
    private transient com.hengshucredit.rule.core.engine.QLExpressEngine.PreparedScript preparedScript;
    @com.alibaba.fastjson.annotation.JSONField(serialize = false, deserialize = false)
    private transient java.util.Map<String, com.alibaba.qlexpress4.runtime.function.CustomFunction> preparedFunctions;
    private List<com.alibaba.fastjson.JSONObject> frozenFunctions;
    private String ruleCode;
    private Long definitionId;
    private Long versionBindingId;
    private Long bindingGeneration;
    private boolean fixedVersion;
    /** 来自服务端的当前生产选择，允许显式切换到较小的业务版本号。 */
    private boolean productionSelection;
    private boolean imported;
    private java.util.Map<String, Long> importBindings;
    /** 规则所属项目编码 */
    private String projectCode;
    /** 规则所属项目 ID，用于全局客户端生成项目级 trace。 */
    private Long projectId;
    /** 服务端标记该规则需要变量来源解析/恢复状态时，本地纯计算模式不得静默执行。 */
    private boolean requiresServerExecution;
    private String serverExecutionReason;
    private int version;
    private Long revisionId;
    private String artifactDigest;
    private String modelType;
    private String compiledScript;
    private String compiledType;
    private String modelJson;
    /** 已选定版本的入参声明和校验项，旧服务端可为空。 */
    private List<com.hengshucredit.rule.model.dto.SdkInputField> inputFields;
    /** 根规则提前终止时需要返回的输出字段脚本名（顺序与规则定义一致） */
    private List<String> outputScriptNames;
    private long lastUpdateTime;

    /**
     * 保存准备当时的输入，兼容无摘要的历史发布以及调用方重复使用的可变规则对象。
     *
     * @return 用于判断脚本和冻结函数能否复用的不可变快照
     */
    PreparationKey preparationKey() {
        return new PreparationKey(artifactDigest, definitionId, revisionId, version, fixedVersion,
                versionBindingId, bindingGeneration, requiresServerExecution, compiledScript,
                frozenFunctions == null ? null : com.alibaba.fastjson.JSON.toJSONString(frozenFunctions));
    }

    /**
     * 比较两次规则准备所需的实际输入，只有全部一致时才复用已解析脚本及函数。
     *
     * @param digest 制品内容摘要
     * @param definitionId 规则定义主键
     * @param revisionId 不可变修订主键
     * @param version 业务版本号
     * @param fixed 是否指定固定版本
     * @param bindingId 业务版本绑定主键
     * @param generation 当前绑定的发布代次
     * @param serverOnly 是否必须交由服务端执行
     * @param script 已编译的脚本原文
     * @param functions 冻结函数定义的序列化快照
     */
    record PreparationKey(String digest, Long definitionId, Long revisionId, int version, boolean fixed,
                          Long bindingId, Long generation, boolean serverOnly, String script, String functions) { }
}
