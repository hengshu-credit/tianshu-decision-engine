package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 控制台权限目录项。鉴权按权限编码判断，角色和账户授权按权限主键关联。 */
@Data
@TableName("console_permission")
public class ConsolePermission {
    /** 控制台权限主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 权限编码。 */
    private String permissionCode;
    /** 权限目录计算的项目授权资格，决定能否在单个项目内覆盖此权限。 */
    @TableField(exist = false)
    private Boolean projectAssignable;
    /** 权限名称。 */
    private String permissionName;
    /** 权限分组。 */
    private String permissionGroup;
    /** 权限类型，MENU=菜单访问，ACTION=业务操作。 */
    private String permissionType;
    /** 菜单路径。 */
    private String menuPath;
    /** 权限在分组中的展示顺序。 */
    private Integer sortOrder;
    /** 控制台权限状态，0 表示停用，1 表示启用。 */
    private Integer status;
    /** 控制台权限的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 控制台权限最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
