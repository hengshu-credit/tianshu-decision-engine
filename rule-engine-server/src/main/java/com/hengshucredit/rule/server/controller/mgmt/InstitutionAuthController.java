package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.dto.ProjectAuthDTO;
import com.hengshucredit.rule.model.dto.ProjectAuthSaveRequest;
import com.hengshucredit.rule.server.auth.ProjectAccessPolicy;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.ProjectAuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 管理全局机构调用凭据。写入、查看原文和轮换均需全局可编辑，成功操作记录管理阶段审计。 */
@RestController
@RequestMapping("/api/rule/institution-auth")
public class InstitutionAuthController {
    private final ProjectAuthService auth;
    private final ConsoleProjectAccess access;

    /**
     * 绑定机构凭据服务和控制台项目权限校验。
     *
     * @param auth 提供机构凭据操作与审计的服务
     * @param access 负责全局可编辑和管理项目权限的校验器
     */
    public InstitutionAuthController(ProjectAuthService auth, ConsoleProjectAccess access) {
        this.auth = auth;
        this.access = access;
    }

    /**
     * 查询机构持有的鉴权配置。需 {@code institution-auth:view} 权限。
     *
     * @return 供列表使用的机构凭据摘要
     */
    @GetMapping
    @RequirePermission("institution-auth:view")
    public ApiResponse<List<ProjectAuthDTO>> list() {
        return ApiResponse.ok(auth.listInstitutionAuths());
    }

    /**
     * 检查全局可编辑以及可选管理项目的访问范围，创建机构凭据并留痕。需 {@code institution-auth:create} 权限。
     *
     * @param body 机构、鉴权方式、访问范围及策略
     * @param request 供管理访问审计取用的当前请求
     * @return 新建的机构鉴权配置
     */
    @PostMapping
    @RequirePermission("institution-auth:create")
    public ApiResponse<ProjectAuthDTO> create(@RequestBody ProjectAuthSaveRequest body, HttpServletRequest request) {
        access.requireGlobalEditable();
        if (body.getManagementProjectId() != null) access.requireProject(body.getManagementProjectId());
        return audited(auth.createInstitutionAuth(body), request);
    }

    /**
     * 在机构范围更新长期凭据配置并记录访问。需 {@code institution-auth:edit} 权限。
     *
     * @param id 机构鉴权配置主键
     * @param body 待修改的凭据属性、策略和项目范围
     * @param request 供管理访问审计取用的当前请求
     * @return 更新后的凭据视图
     */
    @PutMapping("/{id:\\d+}")
    @RequirePermission("institution-auth:edit")
    public ApiResponse<ProjectAuthDTO> update(@PathVariable Long id, @RequestBody ProjectAuthSaveRequest body,
                                               HttpServletRequest request) {
        access.requireGlobalEditable();
        return audited(auth.updateAuth(null, id, body), request);
    }

    /**
     * 切换机构凭据的启停状态并记录管理操作。需 {@code institution-auth:status} 权限。
     *
     * @param id 机构鉴权配置主键
     * @param status 1 启用，0 停用
     * @param request 供管理访问审计取用的当前请求
     * @return 更新后的凭据状态
     */
    @PutMapping("/{id:\\d+}/status")
    @RequirePermission("institution-auth:status")
    public ApiResponse<ProjectAuthDTO> status(@PathVariable Long id, @RequestParam Integer status, HttpServletRequest request) {
        access.requireGlobalEditable();
        return audited(auth.setAuthStatus(null, id, status), request);
    }

    /**
     * 授权后读取完整机构凭据并禁止响应缓存。需 {@code institution-auth:reveal} 权限。
     *
     * @param id 机构鉴权配置主键
     * @param request 供管理访问审计取用的当前请求
     * @param response 用于设置禁止缓存标记的响应
     * @return 包含原始凭据的敏感响应
     */
    @GetMapping("/{id:\\d+}/full")
    @RequirePermission("institution-auth:reveal")
    public ApiResponse<ProjectAuthDTO> full(@PathVariable Long id, HttpServletRequest request, HttpServletResponse response) {
        access.requireGlobalEditable();
        response.setHeader("Cache-Control", "no-store");
        return audited(auth.getFullAuth(null, id), request);
    }

    /**
     * 轮换机构凭据并设置禁止缓存，随后记录访问。需 {@code institution-auth:rotate} 权限。
     *
     * @param id 机构鉴权配置主键
     * @param request 供管理访问审计取用的当前请求
     * @param response 用于设置禁止缓存标记的响应
     * @return 轮换后可交付的凭据信息
     */
    @PostMapping("/{id:\\d+}/regenerate")
    @RequirePermission("institution-auth:rotate")
    public ApiResponse<ProjectAuthDTO> regenerate(@PathVariable Long id, HttpServletRequest request, HttpServletResponse response) {
        access.requireGlobalEditable();
        response.setHeader("Cache-Control", "no-store");
        return audited(auth.regenerateAuthSecret(null, id), request);
    }

    /**
     * 经全局写入检查后删除机构凭据，传入当前请求留痕。需 {@code institution-auth:delete} 权限。
     *
     * @param id 机构鉴权配置主键
     * @param request 供管理访问审计取用的当前请求
     * @return 处理成功的空响应
     */
    @DeleteMapping("/{id:\\d+}")
    @RequirePermission("institution-auth:delete")
    public ApiResponse<Void> delete(@PathVariable Long id, HttpServletRequest request) {
        access.requireGlobalEditable();
        auth.deleteAuth(null, id, request);
        return ApiResponse.ok();
    }

    /**
     * 用机构和鉴权主键构建管理访问上下文，记录成功操作。
     *
     * @param dto 操作完成后的凭据视图
     * @param request 供管理访问审计取用的当前请求
     * @return 保留原凭据视图的统一响应
     */
    private ApiResponse<ProjectAuthDTO> audited(ProjectAuthDTO dto, HttpServletRequest request) {
        ProjectAuthContext subject = ProjectAuthContext.institution(dto.getInstitutionId(), dto.getId(),
                dto.getAuthCode(), dto.getAuthType(), new ProjectAccessPolicy(), false);
        auth.recordAccess(request, subject.withToken(null, null, "MANAGEMENT"), true, null);
        return ApiResponse.ok(dto);
    }
}
