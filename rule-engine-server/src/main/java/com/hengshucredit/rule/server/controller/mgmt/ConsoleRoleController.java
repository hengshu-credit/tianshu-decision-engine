package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.model.dto.ConsoleRoleSaveRequest;
import com.hengshucredit.rule.model.entity.ConsolePermission;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.ConsoleAccountManagementService;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 提供控制台角色目录与权限选项。修改角色需角色管理权限，分配到用户由账户授权接口处理。 */
@RestController
@RequestMapping("/api/rule/console")
public class ConsoleRoleController {

    @Resource
    private ConsoleAccountManagementService accountService;
    @Resource
    private ConsoleOperatorResolver operatorResolver;

    /**
     * 为角色管理或账户授权读取可选角色。
     *
     * @return 角色及其权限信息
     */
    @GetMapping("/roles")
    @RequirePermission(value = "role:view", anyOf = {"account:manage", "role:manage", "account:role-assign"})
    public ApiResponse<List<ConsoleAccountManagementService.ConsoleRoleDetail>> roles() {
        return ApiResponse.ok(accountService.listRoles());
    }

    /**
     * 按当前操作人创建或更新角色与授权关系。需 {@code role:manage} 权限。
     *
     * @param request 角色编码、状态和权限编码清单
     * @return 保存后的角色详情
     */
    @PostMapping("/roles")
    @RequirePermission("role:manage")
    public ApiResponse<ConsoleAccountManagementService.ConsoleRoleDetail> saveRole(
            @RequestBody ConsoleRoleSaveRequest request) {
        return ApiResponse.ok(accountService.saveRole(
                request, operatorResolver.resolve()));
    }

    /**
     * 修改指定角色的可用状态。需 {@code role:manage} 权限。
     *
     * @param id 待调整的角色主键
     * @param status 1 启用，0 停用
     * @return 处理成功的空响应
     */
    @PutMapping("/roles/{id}/status")
    @RequirePermission("role:manage")
    public ApiResponse<Void> roleStatus(@PathVariable Long id,
                                   @RequestParam Integer status) {
        accountService.changeRoleStatus(id, status, operatorResolver.resolve());
        return ApiResponse.ok();
    }

    /**
     * 为角色和个人授权表单加载权限目录。
     *
     * @return 按功能分组使用的权限定义
     */
    @GetMapping("/permissions")
    @RequirePermission(value = "role:view", anyOf = {"account:manage", "role:manage", "account:role-assign"})
    public ApiResponse<List<ConsolePermission>> permissions() {
        return ApiResponse.ok(accountService.listPermissions());
    }
}
