package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

/** 项目对全局模型的关联。按项目主键查询可用模型，模型定义及其版本仍由原模型主键定位。 */
@Data
@TableName("rule_model_ref")
public class RuleModelRef {
    /** 全局模型与项目的关联记录主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 全局模型 ID。 */
    private Long modelId;
    /** 关联项目 ID。 */
    private Long projectId;

    /** 全局模型与项目的关联记录的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}