package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 审批预检时的一条资源依赖。用引用路径定位配置，按目标主键、版本和摘要复核审批期间的变化。 */
@Data
@TableName("governance_dependency_snapshot")
public class GovernanceDependencySnapshot {
    /** 依赖快照主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 审批单 ID。 */
    private Long requestId;
    /** 生效版本 ID。 */
    private Long versionId;
    /** 发起引用的资源类型。 */
    private String sourceResourceType;
    /** 来源资源 ID。 */
    private Long sourceResourceId;
    /** 被引用资源的类型，配合目标主键解析依赖。 */
    private String targetResourceType;
    /** 依赖资源 ID。 */
    private Long targetResourceId;
    /** 解析时实际选中的依赖版本主键。 */
    private Long targetVersionId;
    /** 解析时记录的依赖版本号。 */
    private Integer targetVersionNo;
    /** 固定版本原始引用，NULL 为最新版。 */
    private String versionSelectionJson;
    /** 引用路径。 */
    private String referencePath;
    /** 依赖关系，REFERENCES=配置引用，BELONGS_TO=归属关系，规则依赖还记录实际字段或调用关系编码。 */
    private String relationType;
    /** 是否必需依赖，0=否，1=是。 */
    private Integer required;
    /** 依赖解析结论，失败时结合问题编码和说明定位缺失或变更的引用。 */
    private String resolutionStatus;
    /** 依赖版本摘要。 */
    private String targetDigest;
    /** 问题编码。 */
    private String issueCode;
    /** 问题说明。 */
    private String issueMessage;
    /** 依赖快照的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
