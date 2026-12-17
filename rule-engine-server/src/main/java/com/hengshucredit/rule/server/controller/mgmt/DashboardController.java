package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.server.dashboard.DashboardAccessContext;
import com.hengshucredit.rule.server.dashboard.DashboardAccessService;
import com.hengshucredit.rule.server.dashboard.DashboardApplicationService;
import com.hengshucredit.rule.server.dashboard.DashboardCriteria;
import com.hengshucredit.rule.server.dashboard.DashboardCriteriaService;
import com.hengshucredit.rule.server.dashboard.DashboardGovernanceService;
import com.hengshucredit.rule.server.dashboard.DashboardMapping;
import com.hengshucredit.rule.server.dashboard.DashboardMappingService;
import com.hengshucredit.rule.server.dashboard.DashboardMetricField;
import com.hengshucredit.rule.server.dashboard.DashboardOperationsService;
import com.hengshucredit.rule.server.dashboard.DashboardResponses;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.Map;

/** 在当前用户的项目范围内分析进件、运行和治理数据，区分个人指标字段映射和系统默认映射。 */
@RestController
@RequestMapping("/api/rule/dashboard")
public class DashboardController {
    @jakarta.annotation.Resource
    private com.hengshucredit.rule.server.system.SystemSettingsAccess systemSettingsAccess;

    private final DashboardAccessService accessService;
    private final DashboardCriteriaService criteriaService;
    private final DashboardMappingService mappingService;
    private final DashboardApplicationService applicationService;
    private final DashboardOperationsService operationsService;
    private final DashboardGovernanceService governanceService;

    /**
     * 为看板绑定访问控制、查询条件、字段映射和三个分析服务。
     *
     * @param accessService 解析账户与数据权限
     * @param criteriaService 校验查询范围和时间窗口
     * @param mappingService 读取和维护指标字段映射
     * @param applicationService 分析进件分布
     * @param operationsService 统计运行情况
     * @param governanceService 分析资源治理情况
     */
    public DashboardController(
            DashboardAccessService accessService,
            DashboardCriteriaService criteriaService,
            DashboardMappingService mappingService,
            DashboardApplicationService applicationService,
            DashboardOperationsService operationsService,
            DashboardGovernanceService governanceService) {
        this.accessService = accessService;
        this.criteriaService = criteriaService;
        this.mappingService = mappingService;
        this.applicationService = applicationService;
        this.operationsService = operationsService;
        this.governanceService = governanceService;
    }

    /**
     * 解析个人和项目指标映射后统计进件分布。
     *
     * @param projectId 可选的项目主键，指定时校验项目范围
     * @param ruleCode 规则编码筛选值
     * @param ruleName 规则名称筛选值
     * @param startTime 查询起始时刻
     * @param endTime 查询结束时刻
     * @param request 用于解析当前账户和权限范围的请求
     * @return 所选规则、项目和时间窗口内的进件指标
     */
    @GetMapping("/applications")
    public ApiResponse<DashboardResponses.Applications> applications(
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String ruleCode,
            @RequestParam(required = false) String ruleName,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
            LocalDateTime startTime,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
            LocalDateTime endTime,
            HttpServletRequest request) {
        DashboardAccessContext access = accessService.resolve(request);
        DashboardCriteria criteria = criteriaService.resolve(projectId,
                ruleCode, ruleName, startTime, endTime);
        DashboardMapping.ResolvedMappings mappings = mappingService.resolve(
                access.userId(), projectId);
        return ApiResponse.ok(applicationService.analyze(criteria, access, mappings));
    }

    /**
     * 按已授权的项目和规则条件汇总运行数据。
     *
     * @param projectId 可选的项目主键，指定时校验项目范围
     * @param ruleCode 规则编码筛选值
     * @param ruleName 规则名称筛选值
     * @param startTime 查询起始时刻
     * @param endTime 查询结束时刻
     * @param request 用于解析当前账户和权限范围的请求
     * @return 所选范围内的执行表现与运行统计
     */
    @GetMapping("/operations")
    public ApiResponse<DashboardResponses.Operations> operations(
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String ruleCode,
            @RequestParam(required = false) String ruleName,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
            LocalDateTime startTime,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
            LocalDateTime endTime,
            HttpServletRequest request) {
        DashboardAccessContext access = accessService.resolve(request);
        DashboardCriteria criteria = criteriaService.resolve(projectId,
                ruleCode, ruleName, startTime, endTime);
        return ApiResponse.ok(operationsService.analyze(criteria, access));
    }

    /**
     * 按当前权限汇总规则和资源的治理情况。
     *
     * @param projectId 可选的项目主键，指定时校验项目范围
     * @param ruleCode 规则编码筛选值
     * @param ruleName 规则名称筛选值
     * @param startTime 查询起始时刻
     * @param endTime 查询结束时刻
     * @param request 用于解析当前账户和权限范围的请求
     * @return 所选范围内的治理指标
     */
    @GetMapping("/governance")
    public ApiResponse<DashboardResponses.Governance> governance(
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String ruleCode,
            @RequestParam(required = false) String ruleName,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
            LocalDateTime startTime,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
            LocalDateTime endTime,
            HttpServletRequest request) {
        DashboardAccessContext access = accessService.resolve(request);
        DashboardCriteria criteria = criteriaService.resolve(projectId,
                ruleCode, ruleName, startTime, endTime);
        return ApiResponse.ok(governanceService.analyze(criteria, access));
    }

    /**
     * 查询用户在当前范围内的看板字段映射，无用户身份时只显示系统配置。
     *
     * @param projectId 可选的项目主键，指定时校验项目范围
     * @param request 用于解析当前账户和权限范围的请求
     * @return 映射配置与可编辑状态
     */
    @GetMapping("/settings")
    public ApiResponse<DashboardResponses.Settings> settings(
            @RequestParam(required = false) Long projectId,
            HttpServletRequest request) {
        DashboardAccessContext access = accessService.resolve(request);
        validateProject(projectId);
        return ApiResponse.ok(mappingService.settings(access.userId(), projectId,
                access.userId() != null));
    }

    /**
     * 核对系统编辑权限后读取全局默认指标映射。需 {@code system:edit} 权限。
     *
     * @param request 用于解析当前账户和权限范围的请求
     * @return 系统默认映射及版本
     */
    @GetMapping("/settings/defaults")
    @com.hengshucredit.rule.server.security.RequirePermission("system:edit")
    public ApiResponse<DashboardResponses.Settings> systemSettings(HttpServletRequest request) {
        systemSettingsAccess.require(request, "system:edit");
        return ApiResponse.ok(mappingService.systemSettings());
    }

    /**
     * 在系统编辑权限和登录身份均有效时按版本更新全局默认映射。需 {@code system:edit} 权限。
     *
     * @param body 上次读取的版本和本次完整映射
     * @param request 用于解析当前账户和权限范围的请求
     * @return 更新后的系统映射，未登录时返回权限错误
     */
    @PutMapping("/settings/defaults")
    @com.hengshucredit.rule.server.security.RequirePermission("system:edit")
    public ApiResponse<DashboardResponses.Settings> saveSystemSettings(
            @RequestBody SystemSettingsUpdateRequest body, HttpServletRequest request) {
        systemSettingsAccess.require(request, "system:edit");
        DashboardAccessContext access = accessService.resolve(request);
        if (access.userId() == null || access.username() == null) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PERMISSION_DENIED, "请先登录控制台");
        }
        return ApiResponse.ok(mappingService.saveSystemDefaults(access.username(),
                body == null ? null : body.version(), body == null ? null : body.mappings()));
    }

    /**
     * 更新系统默认看板配置时用于检测并发修改的请求。
     *
     * @param version 读取配置时的版本号
     * @param mappings 指标字段与数据来源映射
     */
    public record SystemSettingsUpdateRequest(Long version,
            Map<DashboardMetricField, DashboardMapping.StoredMapping> mappings) { }

    /**
     * 保存当前账户的字段映射并重新加载有效设置。
     *
     * @param projectId 可选的项目主键，指定时校验项目范围
     * @param body 当前范围内的指标字段绑定
     * @param request 用于解析当前账户和权限范围的请求
     * @return 保存后的映射配置，无账户身份时返回权限错误
     */
    @PutMapping("/settings")
    public ApiResponse<DashboardResponses.Settings> saveSettings(
            @RequestParam(required = false) Long projectId,
            @RequestBody SettingsUpdateRequest body,
            HttpServletRequest request) {
        DashboardAccessContext access = accessService.resolve(request);
        if (access.userId() == null) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PERMISSION_DENIED, "当前模式仅支持查看系统默认映射");
        }
        validateProject(projectId);
        mappingService.saveScope(access.userId(), access.username(), projectId,
                body == null ? null : body.mappings());
        return ApiResponse.ok(mappingService.settings(access.userId(), projectId, true));
    }

    /**
     * 删除当前账户对单项指标的覆盖，再读取回退后的设置。
     *
     * @param projectId 可选的项目主键，指定时校验项目范围
     * @param metricField 要恢复默认值的指标字段
     * @param request 用于解析当前账户和权限范围的请求
     * @return 移除覆盖后的实际映射
     */
    @DeleteMapping("/settings/{metricField}")
    public ApiResponse<DashboardResponses.Settings> deleteSetting(
            @RequestParam(required = false) Long projectId,
            @PathVariable DashboardMetricField metricField,
            HttpServletRequest request) {
        DashboardAccessContext access = accessService.resolve(request);
        if (access.userId() == null) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PERMISSION_DENIED, "当前模式仅支持查看系统默认映射");
        }
        validateProject(projectId);
        mappingService.deleteField(access.userId(), access.username(),
                projectId, metricField);
        return ApiResponse.ok(mappingService.settings(access.userId(), projectId, true));
    }

    /**
     * 提供项目主键时复用查询条件解析逻辑校验该项目。
     *
     * @param projectId 可选的项目主键，指定时校验项目范围
     */
    private void validateProject(Long projectId) {
        if (projectId != null) criteriaService.resolve(projectId, null, null);
    }

    /**
     * 个人看板指标映射的写入内容，范围由查询中的项目参数决定。
     *
     * @param mappings 按指标字段组织的来源配置
     */
    public record SettingsUpdateRequest(
            Map<DashboardMetricField,
                    DashboardMapping.StoredMapping> mappings) {
    }
}
