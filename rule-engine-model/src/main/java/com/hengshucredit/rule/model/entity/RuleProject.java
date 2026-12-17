package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

/** 项目基本信息。内部资源按项目主键关联，客户端同步按项目编码路由，执行追踪使用独立的作用域码。 */
@Data
@TableName("rule_project")
public class RuleProject {
    /** 项目主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 项目编码。 */
    private String projectCode;
    /** 四位三十六进制项目追踪作用域码，由项目标识生成。 */
    private String traceScopeCode;
    /** 项目名称。 */
    private String projectName;
    /** 项目描述。 */
    private String description;
    /** 资源状态，-1 表示已逻辑删除，0 表示停用，1 表示启用。 */
    private Integer status;
    
    /** 兼容旧项目访问令牌的字段，现行鉴权按独立凭据配置处理。 */
    private String accessToken;
    
    /** 创建项目的操作人。 */
    private String createBy;
    /** 项目的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 最近更新项目的操作人。 */
    private String updateBy;
    /** 项目最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
