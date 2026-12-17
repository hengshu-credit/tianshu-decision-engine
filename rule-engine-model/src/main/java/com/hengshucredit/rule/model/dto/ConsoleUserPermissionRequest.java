package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.util.List;
import java.util.Map;

/** 单独调整账户授权。先指定角色和账户默认权限，再限定项目范围及各项目的业务权限。 */
@Data
public class ConsoleUserPermissionRequest {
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
    /** 账户获分配的角色主键列表。 */
    private List<Long> roleIds;
    /** 按权限编码覆盖角色授权，取值为 ALLOW 或 DENY。 */
    private Map<String, String> permissionOverrides;
}
