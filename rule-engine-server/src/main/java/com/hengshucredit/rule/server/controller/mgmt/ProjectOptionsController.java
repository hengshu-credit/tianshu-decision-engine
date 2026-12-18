package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.RuleProjectService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.util.LinkedHashMap;
import java.util.Map;

/** 为具备相关模块权限的选择器提供非敏感项目目录，仅读取标识、名称、编码和状态。 */
@RestController
@RequestMapping("/api/rule/project/options")
@RequirePermission(value = "project:view", anyOf = {"rule:view", "variable:view","object:view","constant:view","validation:view","mock:view","sftp:view", "builtin-sftp:download", "list:view", "datasource:view", "database:view", "model:view", "function:view", "experiment:view", "log:view", "billing:view", "approval:view", "transfer:view", "lineage:view"})
@RequiredArgsConstructor
public class ProjectOptionsController {
    private final com.hengshucredit.rule.server.mapper.ConsoleUserProjectMapper projects;

    /**
     * 分页筛选未删除的项目选项。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param keyword 用于匹配资源编码或名称的关键词
     * @param projectCode 项目编码筛选值
     * @param projectName 项目名称筛选值
     * @param status 要筛选的状态
     * @return 按主键倒序的项目选项页
     */
    @GetMapping
    public ApiResponse<IPage<com.hengshucredit.rule.server.mapper.ConsoleUserProjectMapper.ProjectOption>> list(@RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "20") int pageSize, @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String projectCode, @RequestParam(required = false) String projectName,
            @RequestParam(required = false) Integer status) {
        return ApiResponse.ok(projects.browseOptions(new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(Math.max(1, pageNum), Math.min(1000, Math.max(1, pageSize))),
                keyword, projectCode, projectName, status));
    }

    /**
     * 按已选主键回显项目选项。
     *
     * @param id 待回显的项目主键
     * @return 项目基本信息，已删除或缺失时返回资源错误
     */
    @GetMapping("/{id}")
    public ApiResponse<com.hengshucredit.rule.server.mapper.ConsoleUserProjectMapper.ProjectOption> detail(@PathVariable Long id) {
        var project = projects.browseOption(id);
        if (project == null) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "项目不存在");
        return ApiResponse.ok(project);
    }
}
