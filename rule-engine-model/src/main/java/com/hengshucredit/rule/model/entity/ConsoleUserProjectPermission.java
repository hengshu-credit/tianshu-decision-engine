package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/** 账户在特定项目内对一项业务权限的覆盖。只在对应项目内生效，账户及角色管理权限由全局授权决定。 */
@Data
@TableName("console_user_project_permission")
public class ConsoleUserProjectPermission {
    /** 项目权限覆盖记录主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 控制台账户标识。 */
    private Long userId;
    /** 仅对该项目生效的授权范围。 */
    private Long projectId;
    /** 功能权限标识，关联 console_permission.id。 */
    private Long permissionId;
    /** 项目权限效果，ALLOW=允许，DENY=拒绝，无记录时继承账户默认权限。 */
    private String effect;
}
