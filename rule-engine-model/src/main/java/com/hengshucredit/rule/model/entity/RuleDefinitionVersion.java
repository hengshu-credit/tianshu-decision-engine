package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

/** 一次发布生成的不可变规则快照。覆盖业务版本时生成新快照，原快照仍可用于历史查询和恢复。 */
@Data
@TableName("rule_definition_version")
public class RuleDefinitionVersion implements AccountOwnedRecord {
    /** 服务端记录的控制台账户 ID，历史归属不明时可为空。 */
    @com.baomidou.mybatisplus.annotation.TableField(fill = com.baomidou.mybatisplus.annotation.FieldFill.INSERT, updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER)
    private Long actorUserId;
    /** 规则发布快照主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 规则定义 ID。 */
    private Long definitionId;
    /** 同一规则内递增且不可变的发布快照序号。 */
    private Integer version;
    /** 快照发布时对应的业务版本号，覆盖发布可复用此号。 */
    private Integer businessVersion;
    /** 业务版本绑定 ID。 */
    private Long versionBindingId;
    /** 发布当时的绑定代次，用于识别同号业务版本的不同快照。 */
    private Long bindingGeneration;
    /** 关联规则修订 ID。 */
    private Long revisionId;
    /** 关联决策制品 ID。 */
    private Long artifactId;
    /** 关联决策制品摘要。 */
    private String artifactDigest;
    /** 发布时冻结的规则模型 JSON。 */
    private String modelJson;
    /** 冻结在本次发布快照中的可执行脚本。 */
    private String compiledScript;
    /** 编译产物类型，QLEXPRESS=规则表达式脚本。 */
    private String compiledType;
    /** 发布时的对外规则接口不可变快照 */
    private String openApiConfigJson;
    /** 变更说明。 */
    private String changeLog;
    /** 执行本次规则发布的操作人。 */
    private String publishBy;
    /** 发布时间。 */
    private LocalDateTime publishTime;
}
