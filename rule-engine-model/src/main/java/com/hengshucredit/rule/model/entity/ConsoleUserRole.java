package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 账户和角色的分配关系。按账户主键汇集已分配角色，再通过角色权限表取得默认权限。 */
@Data
@TableName("console_user_role")
public class ConsoleUserRole {
    /** 用户角色关系主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 账户 ID。 */
    private Long userId;
    /** 角色 ID。 */
    private Long roleId;
    /** 创建用户角色关系的操作人。 */
    private String createBy;
    /** 用户角色关系的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
