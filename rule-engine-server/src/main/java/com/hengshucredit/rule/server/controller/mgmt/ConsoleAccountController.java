package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.model.dto.ConsolePasswordResetRequest;
import com.hengshucredit.rule.model.dto.ConsoleUserPermissionRequest;
import com.hengshucredit.rule.model.dto.ConsoleUserSaveRequest;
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

/** 管理控制台账户。保存资料、调整角色及项目授权、重置密码分别校验相应权限。 */
@RestController
@RequestMapping("/api/rule/console/accounts")
public class ConsoleAccountController {

    @Resource
    private ConsoleAccountManagementService accountService;
    @Resource
    private ConsoleOperatorResolver operatorResolver;

    /**
     * 为账户授权表单提供非敏感的项目目录。
     *
     * @return 可用于分配范围的项目选项
     */
    @GetMapping("/project-options")
    @RequirePermission(value = "account:role-assign", anyOf = {"account:manage"})
    public ApiResponse<List<com.hengshucredit.rule.server.mapper.ConsoleUserProjectMapper.ProjectOption>> projectOptions() {
        return ApiResponse.ok(accountService.projectOptions());
    }

    /**
     * 为账户管理、分配角色和重置密码读取账户列表。
     *
     * @return 当前可见的账户详情列表
     */
    @GetMapping
    @RequirePermission(value = "account:view",
            anyOf = {"account:manage", "account:role-assign",
                    "account:password-reset"})
    public ApiResponse<List<ConsoleAccountManagementService.ConsoleUserDetail>> list() {
        return ApiResponse.ok(accountService.listUsers());
    }

    /**
     * 按主键读取待管理的账户和授权信息。
     *
     * @param id 目标控制台账户主键
     * @return 指定账户的详情
     */
    @GetMapping("/{id}")
    @RequirePermission(value = "account:view",
            anyOf = {"account:manage", "account:role-assign",
                    "account:password-reset"})
    public ApiResponse<ConsoleAccountManagementService.ConsoleUserDetail> detail(
            @PathVariable Long id) {
        return ApiResponse.ok(accountService.getUser(id));
    }

    /**
     * 创建账户或更新资料。角色、密码及 SFTP 配置变更由服务端另外校验。需 {@code account:manage} 权限。
     *
     * @param request 基本资料及可选授权和登录配置
     * @return 保存后的账户详情
     */
    @PostMapping
    @RequirePermission("account:manage")
    public ApiResponse<ConsoleAccountManagementService.ConsoleUserDetail> save(
            @RequestBody ConsoleUserSaveRequest request) {
        return ApiResponse.ok(accountService.saveUser(
                request, operatorResolver.resolve()));
    }

    /**
     * 单独调整角色、默认权限和项目范围，操作人取自当前会话。需 {@code account:role-assign} 权限。
     *
     * @param id 目标控制台账户主键
     * @param request 角色主键、项目范围及账户和项目权限覆盖
     * @return 更新后的账户授权详情
     */
    @PutMapping("/{id}/permissions")
    @RequirePermission("account:role-assign")
    public ApiResponse<ConsoleAccountManagementService.ConsoleUserDetail> permissions(
            @PathVariable Long id,
            @RequestBody ConsoleUserPermissionRequest request) {
        return ApiResponse.ok(accountService.saveUserPermissions(
                id, request, operatorResolver.resolve()));
    }

    /**
     * 修改账户启停状态，唯一超管受账户保护约束。需 {@code account:manage} 权限。
     *
     * @param id 目标控制台账户主键
     * @param status 目标状态，1 启用，0 停用
     * @return 已处理的空响应
     */
    @PutMapping("/{id}/status")
    @RequirePermission("account:manage")
    public ApiResponse<Void> status(@PathVariable Long id,
                               @RequestParam Integer status) {
        accountService.changeUserStatus(id, status, operatorResolver.resolve());
        return ApiResponse.ok();
    }

    /**
     * 由获准重置密码的管理员设置新登录密码，按显式选项处理关联 SFTP 密码。需 {@code account:password-reset} 权限。
     *
     * @param id 目标控制台账户主键
     * @param request 新登录密码及可选的 SFTP 密码处理意图
     * @return 重置成功的空响应
     */
    @PutMapping("/{id}/password")
    @RequirePermission("account:password-reset")
    public ApiResponse<Void> resetPassword(
            @PathVariable Long id,
            @RequestBody ConsolePasswordResetRequest request) {
        accountService.resetPassword(id,
                request == null ? null : request.getPassword(),
                request == null ? null : request.getSftpPasswordAction(),
                request == null ? null : request.getSftpPassword(),
                operatorResolver.resolve());
        return ApiResponse.ok();
    }
}
