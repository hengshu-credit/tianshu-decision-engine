package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 控制台测试实际使用的规则来源。将修订和制品信息随结果返回，主键使用字符串以免浏览器丢失大整数精度。 */
@Data
public class RuleTestExecutionIdentity {
    /** 选择工作区、画布预览、修订、快照、最新发布或指定业务版本。 */
    private String sourceType;
    /** REVISION 传修订主键，VERSION 传发布快照主键，BUSINESS_VERSION 传业务版本绑定主键。 */
    private String sourceId;
    /** 画布预览基于 WORKSPACE、REVISION 或 VERSION 中的一种来源。 */
    private String baseSourceType;
    /** 本次画布预览的编辑来源主键，与 baseSourceType 配对。 */
    private String baseSourceId;
    /** 实际执行的规则定义主键。 */
    private String definitionId;
    /** 解析后的修订主键，工作区预览可为空。 */
    private String revisionId;
    /** 对草稿执行时已校验的锁版本。 */
    private Integer lockVersion;
    /** 执行时修订的生命周期状态。 */
    private String revisionState;
    /** 规则内的修订序号。 */
    private Integer revisionNo;
    /** 所选发布快照对应的业务版本号。 */
    private Integer versionNo;
    /** 实际运行的决策制品主键。 */
    private String artifactId;
    /** 核对执行制品与所选快照一致性的摘要。 */
    private String artifactDigest;
    /** 实际运行模型 JSON 原文的 UTF-8 字节摘要。 */
    private String modelDigest;
    /** 本次解析并执行的规则模型类型。 */
    private String modelType;
}
