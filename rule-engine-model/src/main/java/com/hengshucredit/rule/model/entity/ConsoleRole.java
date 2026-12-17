package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 控制台角色定义。通过 {@link ConsoleRolePermission} 分配权限，再由 {@link ConsoleUserRole} 关联账户。 */
@Data
@TableName("console_role")
public class ConsoleRole {
    /** 控制台角色主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 角色编码。 */
    private String roleCode;
    /** 角色名称。 */
    private String roleName;
    /** 角色说明。 */
    private String description;
    /** 控制台角色状态，0 表示停用，1 表示启用。 */
    private Integer status;
    /** 是否系统内置角色，0=否，1=是。 */
    private Integer systemRole;
    /** 创建控制台角色的操作人。 */
    private String createBy;
    /** 控制台角色的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 最近更新控制台角色的操作人。 */
    private String updateBy;
    /** 控制台角色最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
