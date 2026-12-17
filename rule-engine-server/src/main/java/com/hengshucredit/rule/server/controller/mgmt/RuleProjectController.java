package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.model.dto.ApiDocDTO;
import com.hengshucredit.rule.model.dto.ProjectWorkbenchDTO;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.server.governance.GovernedProjectionMutation;
import com.hengshucredit.rule.server.service.RuleProjectService;
import com.hengshucredit.rule.server.service.ProjectAuthService;
import com.hengshucredit.rule.server.service.ProjectWorkbenchService;
import com.baomidou.mybatisplus.core.metadata.IPage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.HashMap;
import java.util.Map;

/** 查询项目和工作台概况，提供项目访问令牌管理与接口文档导出。凭据查看和轮换均单独鉴权。 */
@Slf4j
@RestController
@RequestMapping("/api/rule/project")
public class RuleProjectController {

    @Resource
    private RuleProjectService projectService;

    @Resource
    private ProjectAuthService projectAuthService;

    @Resource
    private ProjectWorkbenchService projectWorkbenchService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hengshucredit.rule.server.system.SystemResponseMapping responseMapping;

    /**
     * 按项目属性、状态和创建日期查询。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param keyword 用于匹配资源编码或名称的关键词
     * @param projectCode 项目编码筛选值
     * @param projectName 项目名称筛选值
     * @param status 要筛选的状态
     * @param createBeginTime 创建日期下限
     * @param createEndTime 创建日期上限
     * @return 当前账户可见的项目页
     */
    @GetMapping("/list")
    public ApiResponse<IPage<RuleProject>> list(
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) String projectName,
            @RequestParam(required = false) Integer status,
            @RequestParam(required = false) String createBeginTime,
            @RequestParam(required = false) String createEndTime) {
        return ApiResponse.ok(projectService.pageList(pageNum, pageSize, keyword, projectCode, projectName, status, createBeginTime, createEndTime));
    }

    /**
     * 查看项目的基本资料。
     *
     * @param id 项目主键
     * @return 指定主键的项目配置
     */
    @GetMapping("/{id}")
    public ApiResponse<RuleProject> get(@PathVariable Long id) {
        return ApiResponse.ok(projectService.getById(id));
    }

    /**
     * 汇集项目资源、场景覆盖、审批和近期运行情况。
     *
     * @param id 项目主键
     * @return 按访问权限裁剪的工作台快照
     */
    @GetMapping("/{id}/workbench")
    public ApiResponse<ProjectWorkbenchDTO> workbench(@PathVariable Long id) {
        return ApiResponse.ok(projectWorkbenchService.getWorkbench(id));
    }

    /**
     * 旧入口用于创建项目并处理初始访问令牌与访问记录。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param project 项目编码、名称和启停信息
     * @param request 用于记录令牌管理访问的当前请求
     * @param response 写入防缓存头的 HTTP 响应
     * @return 通过 HTTP 访问时返回 409，方法本身返回项目和令牌相关信息
     */
    @PostMapping
    @GovernedProjectionMutation
    public ApiResponse<Map<String, Object>> create(@RequestBody RuleProject project,
                                         HttpServletRequest request,
                                         HttpServletResponse response) {
        noStore(response);
        String token = projectService.createProjectWithToken(project);
        projectAuthService.recordLegacyManagementAccess(request, project.getId());
        Map<String, Object> result = new HashMap<>();
        result.put("project", project);
        result.put("accessToken", token);
        return ApiResponse.ok(result);
    }

    /**
     * 旧入口用于按项目主键修改基本资料。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param project 项目编码、名称和启停信息
     * @return 通过 HTTP 访问时返回 409，方法本身返回项目更新结果
     */
    @PutMapping
    @GovernedProjectionMutation
    public ApiResponse<Void> update(@RequestBody RuleProject project) {
        projectService.updateById(project);
        return ApiResponse.ok();
    }

    /**
     * 旧入口用于按主键移除项目。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 项目主键
     * @return 通过 HTTP 访问时返回 409，方法本身返回删除处理结果
     */
    @DeleteMapping("/{id}")
    @GovernedProjectionMutation
    public ApiResponse<Void> delete(@PathVariable Long id) {
        projectService.removeById(id);
        return ApiResponse.ok();
    }
    
    /**
     * 为项目界面读取脱敏访问令牌。需 {@code project-auth:view} 权限。
     *
     * @param id 项目主键
     * @return 掩码处理的令牌文本
     */
    @GetMapping("/{id}/token/masked")
    @com.hengshucredit.rule.server.security.RequirePermission("project-auth:view")
    public ApiResponse<String> getMaskedToken(@PathVariable Long id) {
        String maskedToken = projectService.getMaskedToken(id);
        return ApiResponse.ok(maskedToken);
    }

    /**
     * 经查看权限校验后读取完整访问令牌，记录访问并禁止缓存。需 {@code project-auth:reveal} 权限。
     *
     * @param id 项目主键
     * @param request 用于记录令牌管理访问的当前请求
     * @param response 写入防缓存头的 HTTP 响应
     * @return 敏感的项目令牌原文
     */
    @GetMapping("/{id}/token/full")
    @com.hengshucredit.rule.server.security.RequirePermission("project-auth:reveal")
    public ApiResponse<String> getFullToken(@PathVariable Long id,
                                  HttpServletRequest request,
                                  HttpServletResponse response) {
        noStore(response);
        String token = projectService.getFullToken(id);
        projectAuthService.recordLegacyManagementAccess(request, id);
        return ApiResponse.ok(token);
    }

    /**
     * 轮换项目令牌，支持旧令牌停用后的重新签发，记录操作并禁止缓存。需 {@code project-auth:rotate} 权限。
     *
     * @param id 项目主键
     * @param request 用于记录令牌管理访问的当前请求
     * @param response 写入防缓存头的 HTTP 响应
     * @return 此次签发的完整令牌
     */
    @PostMapping("/{id}/token/regenerate")
    @com.hengshucredit.rule.server.security.RequirePermission("project-auth:rotate")
    public ApiResponse<String> regenerateToken(@PathVariable Long id,
                                     HttpServletRequest request,
                                     HttpServletResponse response) {
        noStore(response);
        String token = projectService.regenerateToken(id);
        projectAuthService.recordLegacyManagementAccess(request, id);
        return ApiResponse.ok(token);
    }

    /**
     * 为当前项目导出接口资料，按可用配置附上对外结果码映射。
     *
     * @param id 项目主键
     * @return 供生成接口文档的项目、规则、实验与字段信息
     */
    @GetMapping("/{id}/api-doc")
    public ApiResponse<ApiDocDTO> exportApiDoc(@PathVariable Long id) {
        ApiDocDTO doc = projectService.exportApiDoc(id);
        if (responseMapping != null) doc.setCodeMapping(responseMapping.current());
        return ApiResponse.ok(doc);
    }

    /**
     * 在令牌响应中写入禁止存储和缓存的响应头。
     *
     * @param response 写入防缓存头的 HTTP 响应
     */
    private void noStore(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Pragma", "no-cache");
    }
}
