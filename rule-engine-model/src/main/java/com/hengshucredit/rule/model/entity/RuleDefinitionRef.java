package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

/** 项目对全局规则的引用。项目规则列表据此合并可用的全局规则，解除引用时只操作关联记录。 */
@Data
@TableName("rule_definition_ref")
public class RuleDefinitionRef {
    /** 全局规则与项目的关联记录主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 全局规则定义 ID。 */
    private Long definitionId;
    /** 关联项目 ID。 */
    private Long projectId;
    /** 全局规则与项目的关联记录的创建时间。 */
    private LocalDateTime createTime;
}