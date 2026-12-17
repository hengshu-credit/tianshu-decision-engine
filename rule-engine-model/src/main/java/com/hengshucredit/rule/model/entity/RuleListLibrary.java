package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 名单库的业务分类和作用域。匹配时按库主键读取记录，黑白灰类型用于分类与筛选。 */
@Data
@TableName("rule_list_library")
public class RuleListLibrary {
    /** 名单库主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属项目 ID，0 表示全局。 */
    private Long projectId;
    /** 作用范围，GLOBAL=全局，PROJECT=项目级。 */
    private String scope;
    /** 名单库编码。 */
    private String listCode;
    /** 名单库名称。 */
    private String listName;
    /** BLACK/GREY/WHITE/OTHER，仅用于业务标识和筛选。 */
    private String listType;
    /** 名单库的业务说明。 */
    private String description;
    /** 资源状态，-1 表示已逻辑删除，0 表示停用，1 表示启用。 */
    private Integer status;

    /** 查询时补充的所属项目名称，展示用，不写入本表。 */
    @TableField(exist = false)
    private String projectName;

    /** 列表查询时汇总的库内记录数。 */
    @TableField(exist = false)
    private Long recordCount;

    /** 名单库的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    /** 名单库最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
