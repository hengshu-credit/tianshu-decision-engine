package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.util.List;

/** 创建或编辑控制台角色。角色信息和权限编码列表一并提交，由服务端按目录解析实际授权。 */
@Data
public class ConsoleRoleSaveRequest {
    /** 编辑时指定的角色主键，新增时可为空。 */
    private Long id;
    /** 标识角色的唯一编码。 */
    private String roleCode;
    /** 账户授权页面显示的角色名称。 */
    private String roleName;
    /** 该角色的职责说明。 */
    private String description;
    /** 角色状态，1 启用，0 停用。 */
    private Integer status;
    /** 授予角色的功能权限编码集合。 */
    private List<String> permissionCodes;
}
