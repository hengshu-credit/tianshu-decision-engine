package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.hengshucredit.rule.model.dto.ProjectAuthDTO;
import com.hengshucredit.rule.model.dto.ProjectAuthSaveRequest;
import com.hengshucredit.rule.model.dto.ProjectAuthTokenDTO;
import com.hengshucredit.rule.model.entity.RuleAuthAccessLog;
import com.hengshucredit.rule.server.service.ProjectAuthService;
import com.hengshucredit.rule.server.security.RequirePermission;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.function.Supplier;

/** 在路径指定的项目下管理长期凭据及临时令牌。读取原文、轮换和签发分别校验权限，并对敏感响应禁用缓存。 */
@RestController
@RequestMapping("/api/rule/project/{projectId:\\d+}/auth")
public class ProjectAuthController {

    @Resource
    private ProjectAuthService projectAuthService;

    /**
     * 读取当前项目的鉴权方式和访问策略。需 {@code project-auth:view} 权限。
     *
     * @param projectId 所属项目主键
     * @return 供列表使用的脱敏凭据视图
     */
    @GetMapping
    @RequirePermission("project-auth:view")
    public ApiResponse<List<ProjectAuthDTO>> list(@PathVariable Long projectId) {
        return execute(() -> projectAuthService.listAuths(projectId));
    }

    /**
     * 新建项目凭据并按创建结果记录管理操作。需 {@code project-auth:create} 权限。
     *
     * @param projectId 所属项目主键
     * @param request 鉴权类型、标识、凭据及访问策略
     * @param httpRequest 携带当前会话和调用信息的 HTTP 请求
     * @return 已创建的鉴权配置
     */
    @PostMapping
    @RequirePermission("project-auth:create")
    public ApiResponse<ProjectAuthDTO> create(@PathVariable Long projectId,
                                    @RequestBody ProjectAuthSaveRequest request,
                                    HttpServletRequest httpRequest) {
        return execute(() -> {
            ProjectAuthDTO result = projectAuthService.createAuth(projectId, request);
            projectAuthService.recordManagementAccess(httpRequest, projectId, result.getId(), null);
            return result;
        });
    }

    /**
     * 修改指定凭据并记录管理访问，未更换的秘密沿用已保存值。需 {@code project-auth:edit} 权限。
     *
     * @param projectId 所属项目主键
     * @param authId 当前项目所属的鉴权配置主键
     * @param request 待更新的凭据和策略
     * @param httpRequest 携带当前会话和调用信息的 HTTP 请求
     * @return 调整后的鉴权配置
     */
    @PutMapping("/{authId:\\d+}")
    @RequirePermission("project-auth:edit")
    public ApiResponse<ProjectAuthDTO> update(@PathVariable Long projectId,
                                    @PathVariable Long authId,
                                    @RequestBody ProjectAuthSaveRequest request,
                                    HttpServletRequest httpRequest) {
        return execute(() -> {
            ProjectAuthDTO result = projectAuthService.updateAuth(projectId, authId, request);
            projectAuthService.recordManagementAccess(httpRequest, projectId, authId, null);
            return result;
        });
    }

    /**
     * 启用或停用指定凭据并记录此次管理操作。需 {@code project-auth:status} 权限。
     *
     * @param projectId 所属项目主键
     * @param authId 当前项目所属的鉴权配置主键
     * @param status 1 启用，0 停用
     * @param httpRequest 携带当前会话和调用信息的 HTTP 请求
     * @return 新的凭据状态
     */
    @PutMapping("/{authId:\\d+}/status")
    @RequirePermission("project-auth:status")
    public ApiResponse<ProjectAuthDTO> updateStatus(@PathVariable Long projectId,
                                          @PathVariable Long authId,
                                          @RequestParam Integer status,
                                          HttpServletRequest httpRequest) {
        return execute(() -> {
            ProjectAuthDTO result = projectAuthService.setAuthStatus(projectId, authId, status);
            projectAuthService.recordManagementAccess(httpRequest, projectId, authId, null);
            return result;
        });
    }

    /**
     * 经原文查看授权读取完整长期凭据，写入访问日志并禁止缓存。需 {@code project-auth:reveal} 权限。
     *
     * @param projectId 所属项目主键
     * @param authId 当前项目所属的鉴权配置主键
     * @param request 供管理访问审计取用的 HTTP 请求
     * @param response 用于禁止缓存敏感内容的 HTTP 响应
     * @return 含原始标识及秘密的敏感响应
     */
    @GetMapping("/{authId:\\d+}/full")
    @RequirePermission("project-auth:reveal")
    public ApiResponse<ProjectAuthDTO> getFull(@PathVariable Long projectId,
                                     @PathVariable Long authId,
                                     HttpServletRequest request,
                                     HttpServletResponse response) {
        noStore(response);
        return execute(() -> {
            ProjectAuthDTO result = projectAuthService.getFullAuth(projectId, authId);
            projectAuthService.recordManagementAccess(request, projectId, authId, null);
            return result;
        });
    }

    /**
     * 重新生成长期凭据的秘密并记录轮换操作。需 {@code project-auth:rotate} 权限。
     *
     * @param projectId 所属项目主键
     * @param authId 当前项目所属的鉴权配置主键
     * @param request 供管理访问审计取用的 HTTP 请求
     * @param response 用于禁止缓存敏感内容的 HTTP 响应
     * @return 禁止缓存的轮换结果，含新凭据信息
     */
    @PostMapping("/{authId:\\d+}/regenerate")
    @RequirePermission("project-auth:rotate")
    public ApiResponse<ProjectAuthDTO> regenerate(@PathVariable Long projectId,
                                        @PathVariable Long authId,
                                        HttpServletRequest request,
                                        HttpServletResponse response) {
        noStore(response);
        return execute(() -> {
            ProjectAuthDTO result = projectAuthService.regenerateAuthSecret(projectId, authId);
            projectAuthService.recordManagementAccess(request, projectId, authId, null);
            return result;
        });
    }

    /**
     * 按签发来源分页查看临时令牌。需 {@code project-auth:view} 权限。
     *
     * @param projectId 所属项目主键
     * @param authId 当前项目所属的鉴权配置主键
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @return 含到期和撤销状态的脱敏令牌页
     */
    @GetMapping("/{authId:\\d+}/tokens")
    @RequirePermission("project-auth:view")
    public ApiResponse<IPage<ProjectAuthTokenDTO>> listTokens(
            @PathVariable Long projectId,
            @PathVariable Long authId,
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize) {
        return execute(() -> projectAuthService.pageTokens(projectId, authId, pageNum, pageSize));
    }

    /**
     * 由当前项目凭据签发临时令牌，记录管理操作并禁止缓存。需 {@code project-auth:issue} 权限。
     *
     * @param projectId 所属项目主键
     * @param authId 当前项目所属的鉴权配置主键
     * @param request 供管理访问审计取用的 HTTP 请求
     * @param response 用于禁止缓存敏感内容的 HTTP 响应
     * @return 新签发的临时令牌和有效期
     */
    @PostMapping("/{authId:\\d+}/tokens")
    @RequirePermission("project-auth:issue")
    public ApiResponse<ProjectAuthTokenDTO> issueToken(@PathVariable Long projectId,
                                                      @PathVariable Long authId,
                                                      HttpServletRequest request,
                                                      HttpServletResponse response) {
        noStore(response);
        return execute(() -> {
            ProjectAuthTokenDTO token = projectAuthService.issueManagementToken(projectId, authId);
            projectAuthService.recordManagementAccess(request, projectId, authId, token.getId());
            return token;
        });
    }

    /**
     * 核对令牌和签发凭据归属后读取完整令牌并留痕。需 {@code project-auth:reveal} 权限。
     *
     * @param projectId 所属项目主键
     * @param authId 当前项目所属的鉴权配置主键
     * @param tokenId 该凭据签发的临时令牌主键
     * @param request 供管理访问审计取用的 HTTP 请求
     * @param response 用于禁止缓存敏感内容的 HTTP 响应
     * @return 包含原始令牌的禁止缓存响应
     */
    @GetMapping("/{authId:\\d+}/tokens/{tokenId:\\d+}/full")
    @RequirePermission("project-auth:reveal")
    public ApiResponse<ProjectAuthTokenDTO> getFullToken(@PathVariable Long projectId,
                                               @PathVariable Long authId,
                                               @PathVariable Long tokenId,
                                               HttpServletRequest request,
                                               HttpServletResponse response) {
        noStore(response);
        return execute(() -> {
            ProjectAuthTokenDTO result = projectAuthService.getFullToken(projectId, authId, tokenId);
            projectAuthService.recordManagementAccess(request, projectId, authId, tokenId);
            return result;
        });
    }

    /**
     * 撤销选定的临时令牌并记录此次管理操作。需 {@code project-auth:revoke} 权限。
     *
     * @param projectId 所属项目主键
     * @param authId 当前项目所属的鉴权配置主键
     * @param tokenId 该凭据签发的临时令牌主键
     * @param request 供管理访问审计取用的 HTTP 请求
     * @return 撤销后的令牌信息
     */
    @PostMapping("/{authId:\\d+}/tokens/{tokenId:\\d+}/revoke")
    @RequirePermission("project-auth:revoke")
    public ApiResponse<ProjectAuthTokenDTO> revokeToken(@PathVariable Long projectId,
                                              @PathVariable Long authId,
                                              @PathVariable Long tokenId,
                                              HttpServletRequest request) {
        return execute(() -> {
            ProjectAuthTokenDTO result = projectAuthService.revokeToken(projectId, authId, tokenId);
            projectAuthService.recordManagementAccess(request, projectId, authId, tokenId);
            return result;
        });
    }

    /**
     * 按认证方式、令牌和访问结果检查项目鉴权历史。需 {@code project-auth:logs} 权限。
     *
     * @param projectId 所属项目主键
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param authType 调用时使用的鉴权方式
     * @param authCode 鉴权配置编码
     * @param tokenCode 临时令牌展示编码
     * @param success 鉴权是否通过，1 通过，0 失败
     * @param beginTime 查询起始时间
     * @param endTime 查询结束时刻
     * @return 满足条件的鉴权日志页
     */
    @GetMapping("/access-logs")
    @RequirePermission("project-auth:logs")
    public ApiResponse<IPage<RuleAuthAccessLog>> listAccessLogs(
            @PathVariable Long projectId,
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
            @RequestParam(required = false) String authType,
            @RequestParam(required = false) String authCode,
            @RequestParam(required = false) String tokenCode,
            @RequestParam(required = false) Integer success,
            @RequestParam(required = false) String beginTime,
            @RequestParam(required = false) String endTime) {
        return execute(() -> projectAuthService.pageAccessLogs(
                projectId, pageNum, pageSize, authType, authCode, tokenCode, success, beginTime, endTime));
    }

    /**
     * 删除项目下的指定凭据，向服务传入当前管理请求以便记录访问。需 {@code project-auth:delete} 权限。
     *
     * @param projectId 所属项目主键
     * @param authId 当前项目所属的鉴权配置主键
     * @param request 供管理访问审计取用的 HTTP 请求
     * @return 删除完成的空响应
     */
    @DeleteMapping("/{authId:\\d+}")
    @RequirePermission("project-auth:delete")
    public ApiResponse<Void> delete(@PathVariable Long projectId, @PathVariable Long authId, HttpServletRequest request) {
        projectAuthService.deleteAuth(projectId, authId, request);
        return ApiResponse.ok();
    }

    /**
     * 调用项目鉴权服务，将参数校验异常统一映射为无效参数响应。
     *
     * @param <T> 项目凭据操作返回的数据类型
     * @param action 已绑定项目和目标主键的服务调用
     * @return 保留业务数据或参数错误原因的统一响应
     */
    private <T> ApiResponse<T> execute(Supplier<T> action) {
        try {
            return ApiResponse.ok(action.get());
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PARAMETER_INVALID, e.getMessage());
        }
    }

    /**
     * 为读取凭据原文等敏感操作设置禁止存储和复用的缓存响应头。
     *
     * @param response 用于禁止缓存敏感内容的 HTTP 响应
     */
    private void noStore(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Pragma", "no-cache");
    }
}
