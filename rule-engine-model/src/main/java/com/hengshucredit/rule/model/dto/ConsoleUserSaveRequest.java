package com.hengshucredit.rule.model.dto;

import lombok.Data;
import lombok.ToString;

import java.util.List;
import java.util.Map;

/** 控制台账户编辑表单。账户属性、密码重置、角色授权和 SFTP 配置各自受权限校验。 */
@Data
public class ConsoleUserSaveRequest {
    /** SELECTED 模式下可访问的项目主键列表。 */
    private java.util.List<Long> projectIds;
    /** 项目范围，ALL 不限制项目，SELECTED 仅允许指定项目。 */
    private String projectAccessMode;
    /** 是否可访问全局业务内容，仍需对应模块权限。 */
    private Boolean globalAccessible;
    /** 是否可编辑全局内容，关闭后全局资源只读。 */
    private Boolean globalEditable;
    /** 按项目主键和功能权限编码指定 ALLOW 或 DENY，未覆盖项继承账户默认权限。 */
    private java.util.Map<Long, java.util.Map<String, String>> projectPermissionOverrides;
    /** 待编辑的控制台账户主键，新建时可为空。 */
    private Long id;
    /** 用于控制台登录的用户名。 */
    private String username;
    /** 界面展示的账户名称。 */
    private String displayName;
    /** 账户验证与邮件找回使用的邮箱。 */
    private String email;
    /** 创建账户或获准重置时提供的新登录密码。 */
    @ToString.Exclude
    private String password;
    /** 公钥认证方式使用的 SSH 公钥。 */
    private String sftpPublicKey;
    /** SFTP 认证方式，选择控制台密码、独立密码或公钥。 */
    private String sftpAuthMode;
    /** 重置登录密码时的 SFTP 处理方式，KEEP 保留原密码，FOLLOW 跟随，INDEPENDENT 另设密码。 */
    private String sftpPasswordAction;
    /** 独立密码模式使用的 SFTP 新密码，排除在对象文本输出之外。 */
    @ToString.Exclude
    private String sftpPassword;
    /** 显式撤销该账户的 SFTP 访问权限。 */
    private Boolean disableSftp;
    /** 登录账户启用状态，1 启用，0 停用。 */
    private Integer status;
    /** 账户获分配的角色主键列表。 */
    private List<Long> roleIds;
    /** 按权限编码覆盖角色授权，取值为 ALLOW 或 DENY。 */
    private Map<String, String> permissionOverrides;
}
