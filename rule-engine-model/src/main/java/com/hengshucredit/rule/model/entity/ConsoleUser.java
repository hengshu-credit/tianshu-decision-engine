package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 控制台登录身份与授权范围。按账户主键关联授权及历史操作，登录名可随账户恢复而改变。 */
@Data
@TableName("console_user")
public class ConsoleUser {
    /** 控制台账户主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 登录用户名。 */
    private String username;
    /** 不随恢复改名变化的业务归属标识，兼容历史 applicant/operator。 */
    private String operatorName;
    /** 历史重复超管合并归档后指向保留账户；归档账户不可重新登录或启用。 */
    private Long mergedIntoUserId;
    /** 合并前登录名，保留给主账户恢复使用。 */
    private String mergedUsername;
    /** 显示名称。 */
    private String displayName;
    /** 校验控制台登录密码的 BCrypt 摘要。 */
    private String passwordHash;
    /** 注册及找回密码邮箱。 */
    private String email;
    /** 邮箱验证时间。 */
    private LocalDateTime emailVerifiedAt;
    /** 注册状态，PENDING=待邮箱验证，ACTIVE=已激活，MERGED=已合并归档不可登录。 */
    private String registrationStatus;
    /** 账户来源，ADMIN=管理员创建，SELF_REGISTER=用户自主注册。 */
    private String registrationSource;
    /** 控制台账户状态，0 表示停用，1 表示启用。 */
    private Integer status;
    /** 账户授权版本，权限变更后用于判定旧会话是否失效。 */
    private Long permissionVersion;
    /** 项目访问模式，ALL=默认不限制项目，SELECTED=仅授权项目。 */
    private String projectAccessMode;
    /** 是否允许访问全局业务内容，仍需对应功能权限。 */
    private Boolean globalAccessible;
    /** 是否允许编辑全局内容，0=只读，1=可编辑，仍需对应模块权限。 */
    private Boolean globalEditable;
    /** 最后登录时间。 */
    private LocalDateTime lastLoginTime;
    /** 创建控制台账户的操作人。 */
    private String createBy;
    /** 控制台账户的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 最近更新控制台账户的操作人。 */
    private String updateBy;
    /** 控制台账户最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
