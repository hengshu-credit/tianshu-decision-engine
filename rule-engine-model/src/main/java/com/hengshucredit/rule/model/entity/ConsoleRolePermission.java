package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 角色授予的一项权限。按角色主键汇总授权后，还需应用账户与项目的权限覆盖。 */
@Data
@TableName("console_role_permission")
public class ConsoleRolePermission {
    /** 角色授权关系主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 角色 ID。 */
    private Long roleId;
    /** 权限 ID。 */
    private Long permissionId;
    /** 创建角色授权关系的操作人。 */
    private String createBy;
    /** 角色授权关系的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
