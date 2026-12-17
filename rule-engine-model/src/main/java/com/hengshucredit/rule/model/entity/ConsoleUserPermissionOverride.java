package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 当前账户对单项默认权限的覆盖。按账户和权限主键读取，未配置的权限沿用角色授权。 */
@Data
@TableName("console_user_permission_override")
public class ConsoleUserPermissionOverride {
    /** 账户授权覆盖记录主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 账户 ID。 */
    private Long userId;
    /** 权限 ID。 */
    private Long permissionId;
    /** 账户权限覆盖效果，ALLOW=允许，DENY=拒绝。 */
    private String effect;
    /** 创建账户授权覆盖记录的操作人。 */
    private String createBy;
    /** 账户授权覆盖记录的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 最近更新账户授权覆盖记录的操作人。 */
    private String updateBy;
    /** 账户授权覆盖记录最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
