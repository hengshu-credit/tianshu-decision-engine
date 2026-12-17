package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 规则从草稿、审核到发布的单份修订。编辑时校验乐观锁，审批和发布时核对内容摘要与目标版本绑定代次。 */
@Data
@TableName("rule_revision")
public class RuleRevision implements AccountOwnedRecord {
    /** 服务端记录的控制台账户 ID，历史归属不明时可为空。 */
    @com.baomidou.mybatisplus.annotation.TableField(fill = com.baomidou.mybatisplus.annotation.FieldFill.INSERT, updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER)
    private Long actorUserId;
    /** 规则修订主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 规则定义标识。 */
    private Long definitionId;
    /** 规则内递增的修订序号。 */
    private Integer revisionNo;
    /** 修订所处的生命周期阶段，取值见 {@link com.hengshucredit.rule.model.enums.RuleRevisionState}。 */
    private String state;
    /** 派生本修订的基准修订标识。 */
    private Long baseRevisionId;
    /** 派生本修订的基准决策制品标识。 */
    private Long baseArtifactId;
    /** 草稿来源类型，REVISION=其他规则修订，VERSION=历史版本快照，空值表示未指定来源。 */
    private String sourceType;
    /** 来源修订或不可变版本快照的主键，与 sourceType 配对。 */
    private Long sourceId;
    /** 规则设计模型快照 JSON。 */
    private String modelJson;
    /** 编译后的可执行规则脚本。 */
    private String compiledScript;
    /** 编译产物类型，QLEXPRESS=规则表达式脚本。 */
    private String compiledType;
    /** 规则开放接口契约快照 JSON。 */
    private String openApiConfigJson;
    /** 精确输入字段结构及类型约束 JSON。 */
    private String inputSchemaJson;
    /** 精确输出字段结构及类型约束 JSON。 */
    private String outputSchemaJson;
    /** 从制品导入并绑定到目标字段的入出参显示名称，用于重新校验本修订时保留原标签。 */
    private String importFieldLabelsJson;
    /** 内容规范快照的 SHA-256 摘要。 */
    private String contentDigest;
    /** 发布前校验报告的 SHA-256 摘要。 */
    private String validationReportDigest;
    /** 决策制品标识。 */
    private Long artifactId;
    /** 关联的统一审批单标识。 */
    private Long governanceRequestId;
    /** 发布方式，NEW=新建业务版本，OVERWRITE=覆盖指定业务版本。 */
    private String publishMode;
    /** 目标规则业务版本绑定标识，关联 rule_version_binding.id。 */
    private Long targetVersionId;
    /** 覆盖发布时预期的绑定代次，用于拒绝并发覆盖。 */
    private Long targetGeneration;
    /** 强制发布的原因说明。 */
    private String forcePublishReason;
    /** 乐观锁版本号，每次变更递增。 */
    private Integer lockVersion;
    /** 创建人标识。 */
    private String createBy;
    /** 记录创建时间。 */
    private LocalDateTime createTime;
    /** 最后更新人标识。 */
    private String updateBy;
    /** 记录最后更新时间。 */
    private LocalDateTime updateTime;
    /** 提交审核人标识。 */
    private String submitBy;
    /** 提交审核时间。 */
    private LocalDateTime submitTime;
    /** 审核通过人标识。 */
    private String approveBy;
    /** 审核通过时间。 */
    private LocalDateTime approveTime;
    /** 发布人标识。 */
    private String publishBy;
    /** 发布时间。 */
    private LocalDateTime publishTime;
    /** 下线操作人标识。 */
    private String offlineBy;
    /** 下线时间。 */
    private LocalDateTime offlineTime;
}
