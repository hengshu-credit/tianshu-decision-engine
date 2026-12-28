package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 规则的接口测试场景。固定输入和预期用于回归，导出文档时再核对场景与发布修订及制品是否匹配。 */
@Data
@TableName("rule_api_doc_scenario")
public class RuleApiDocScenario {
    /** 规则接口测试场景主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 规则定义 ID。 */
    private Long definitionId;
    /** 场景名称。 */
    private String scenarioName;
    /** 场景说明。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String description;
    /** 完整请求报文。 */
    private String requestJson;
    /** 完整响应报文。 */
    private String responseJson;
    /** 版本化测试预期，NULL 保留历史 JSON 快照模式。 */
    private String expectationJson;
    /** 响应来源，MANUAL=手工填写，EXECUTED=实际执行采集。 */
    private String responseSource;
    /** 平台外层响应码。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Integer outerCode;
    /** 内层业务码路径。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String businessCodePath;
    /** 内层业务码展示值。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String businessCode;
    /** 保存时规则版本。 */
    private Integer ruleVersion;
    /** 测试场景绑定的规则修订 ID。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long revisionId;
    /** 测试场景绑定的不可变制品摘要。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String artifactDigest;
    /** 是否纳入接口文档，0=否，1=是。 */
    private Integer includeInDoc;
    /** 展示顺序。 */
    private Integer sortOrder;
    /** 规则接口测试场景状态，0 表示停用，1 表示启用。 */
    private Integer status;
    /** 规则接口测试场景的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 规则接口测试场景最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
