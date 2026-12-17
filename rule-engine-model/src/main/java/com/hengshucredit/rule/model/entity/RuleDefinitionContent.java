package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

/** 规则工作区的设计内容与最近编译结果。编辑器按规则定义主键读取，正式执行使用已发布的冻结配置。 */
@Data
@TableName("rule_definition_content")
public class RuleDefinitionContent {
    /** 规则设计内容主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 规则定义 ID。 */
    private Long definitionId;
    /** 模型设计数据（JSON）。 */
    private String modelJson;
    /** 编译后脚本。 */
    private String compiledScript;
    /** 编译产物类型，QLEXPRESS=规则表达式脚本。 */
    private String compiledType;
    /** 编译状态，0-未编译，1-成功，2-失败。 */
    private Integer compileStatus;
    /** 编译信息。 */
    private String compileMessage;
    /** 最近编译时间。 */
    private LocalDateTime compileTime;
    /** 编辑模式：visual-可视化，script-脚本模式 */
    private String scriptMode;
    /** 对外规则接口草稿配置（请求映射与统一响应模板） */
    private String openApiConfigJson;
    /** 规则设计内容最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
