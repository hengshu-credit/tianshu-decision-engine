package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.hengshucredit.rule.model.entity.RuleBillingConfig;
import com.hengshucredit.rule.model.entity.RuleBillingRecord;
import com.hengshucredit.rule.model.entity.RuleBillingSummary;
import com.hengshucredit.rule.model.entity.RuleBillingSummaryTask;
import com.hengshucredit.rule.server.governance.GovernedProjectionMutation;
import com.hengshucredit.rule.server.service.RuleBillingService;
import com.hengshucredit.rule.server.service.BillingSummaryTaskService;
import org.springframework.web.bind.annotation.*;

import jakarta.annotation.Resource;
import java.time.LocalDate;
import java.util.Map;

/** 查询计费配置、明细和日汇总，受理账单发送与刷新任务。读取任务详情时按账户和项目权限控制统计范围。 */
@RestController
@RequestMapping("/api/rule/billing")
public class BillingController {
    @Resource private com.hengshucredit.rule.server.security.ConsoleProjectAccess consoleProjects;

    @Resource
    private RuleBillingService billingService;

    @Resource
    private BillingSummaryTaskService summaryTasks;

    @Resource private com.hengshucredit.rule.server.service.RuleBillingVersionSummaryService versionSummaries;

    /**
     * 按项目、作用域、计费对象及启停状态查询计费项。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param projectId 所属项目主键
     * @param projectCode 项目编码筛选值
     * @param projectName 项目名称筛选值
     * @param billingTarget 计费对象类型，区分引擎、接口和数据库
     * @param billingCode 计费项编码
     * @param status 要筛选的状态
     * @return 当前可见的计费配置页
     */
    @GetMapping("/config/list")
    public ApiResponse<IPage<RuleBillingConfig>> listConfigs(
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) String projectName,
            @RequestParam(required = false) String billingTarget,
            @RequestParam(required = false) String billingCode,
            @RequestParam(required = false) Integer status) {
        return ApiResponse.ok(billingService.pageConfigs(pageNum, pageSize, scope, projectId, projectCode, projectName,
                billingTarget, billingCode, status));
    }

    /**
     * 查询指定外数接口实际采用的计费策略。需 {@code billing:view} 权限。
     *
     * @param apiId 外数接口主键
     * @return 接口的生效收费条件和计费信息
     */
    @GetMapping("/config/api/{apiId:\\d+}/policy")
    @com.hengshucredit.rule.server.security.RequirePermission("billing:view")
    public ApiResponse<RuleBillingService.ApiBillingPolicy> apiPolicy(@PathVariable long apiId) {
        return ApiResponse.ok(billingService.getApiBillingPolicy(apiId));
    }

    /**
     * 旧入口用于补齐默认配置并新增计费项。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param config 计费目标、价格、时效及收件配置
     * @return 通过 HTTP 访问时返回 409，方法本身返回计费项创建结果
     */
    @PostMapping("/config")
    @com.hengshucredit.rule.server.security.RequirePermission("billing:create")
    @GovernedProjectionMutation
    public ApiResponse<Void> createConfig(@RequestBody RuleBillingConfig config) {
        billingService.saveConfigWithDefaults(config);
        return ApiResponse.ok();
    }

    /**
     * 旧入口用于保存已有计费项的价格、范围和通知设置。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param config 计费目标、价格、时效及收件配置
     * @return 通过 HTTP 访问时返回 409，方法本身返回计费项更新结果
     */
    @PutMapping("/config")
    @GovernedProjectionMutation
    public ApiResponse<Void> updateConfig(@RequestBody RuleBillingConfig config) {
        billingService.updateConfigWithDefaults(config);
        return ApiResponse.ok();
    }

    /**
     * 旧入口用于按主键移除计费配置。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 计费配置主键
     * @return 通过 HTTP 访问时返回 409，方法本身返回删除请求的处理结果
     */
    @DeleteMapping("/config/{id:\\d+}")
    @GovernedProjectionMutation
    public ApiResponse<Void> deleteConfig(@PathVariable Long id) {
        billingService.removeById(id);
        return ApiResponse.ok();
    }

    /**
     * 按发生时间、鉴权信息和执行版本检索计费明细。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param billingTarget 计费对象类型，区分引擎、接口和数据库
     * @param billingCode 计费项编码
     * @param projectCode 项目编码筛选值
     * @param projectName 项目名称筛选值
     * @param authType 调用时使用的鉴权方式
     * @param authCode 鉴权配置编码
     * @param tokenCode 临时令牌展示编码
     * @param beginTime 查询起始时间
     * @param endTime 查询结束时刻
     * @param versionQuery 按规则、业务版本或修订限定记录的筛选条件
     * @return 当前可见范围内的逐笔计费记录
     */
    @GetMapping("/record/list")
    public ApiResponse<IPage<RuleBillingRecord>> listRecords(
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
            @RequestParam(required = false) String billingTarget,
            @RequestParam(required = false) String billingCode,
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) String projectName,
            @RequestParam(required = false) String authType,
            @RequestParam(required = false) String authCode,
            @RequestParam(required = false) String tokenCode,
            @RequestParam(required = false) String beginTime,
            @RequestParam(required = false) String endTime, @ModelAttribute com.hengshucredit.rule.model.dto.ExecutionVersionQuery versionQuery) {
        return ApiResponse.ok(billingService.pageRecords(pageNum, pageSize, billingTarget, billingCode, projectCode, projectName,
                authType, authCode, tokenCode, beginTime, endTime, versionQuery));
    }

    /**
     * 按规则根追踪号核对关联费用。
     *
     * @param rootTraceId 关联同一次逻辑执行的追踪号
     * @param projectId 所属项目主键
     * @param pageNum 页码，从 1 开始
     * @return 当前请求的费用明细页和按币种的合计
     */
    @GetMapping("/record/by-trace")
    public ApiResponse<RuleBillingService.TraceCharges> recordsByTrace(@RequestParam String rootTraceId,
            @RequestParam(required = false) Long projectId, @RequestParam(defaultValue = "1") int pageNum) {
        return ApiResponse.ok(billingService.recordsByTrace(rootTraceId, projectId, pageNum));
    }

    /**
     * 查询日汇总。指定版本时从可归属的明细即时统计，保留原有日汇总。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param billingTarget 计费对象类型，区分引擎、接口和数据库
     * @param billingCode 计费项编码
     * @param projectCode 项目编码筛选值
     * @param projectName 项目名称筛选值
     * @param authType 调用时使用的鉴权方式
     * @param authCode 鉴权配置编码
     * @param beginDate 查询起始日期
     * @param endDate 查询结束日期
     * @param versionQuery 按规则、业务版本或修订限定记录的筛选条件
     * @return 按日期和计费维度汇总的分页结果
     */
    @GetMapping("/summary/list")
    public ApiResponse<IPage<RuleBillingSummary>> listSummaries(
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
            @RequestParam(required = false) String billingTarget,
            @RequestParam(required = false) String billingCode,
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) String projectName,
            @RequestParam(required = false) String authType,
            @RequestParam(required = false) String authCode,
            @RequestParam(required = false) String beginDate,
            @RequestParam(required = false) String endDate, @ModelAttribute com.hengshucredit.rule.model.dto.ExecutionVersionQuery versionQuery) {
        if (com.hengshucredit.rule.server.service.RuleBillingVersionSummaryService.selected(versionQuery))
            return ApiResponse.ok(versionSummaries.page(pageNum, pageSize, billingTarget, billingCode, projectCode, projectName,
                    authType, authCode, beginDate, endDate, versionQuery));
        return ApiResponse.ok(billingService.pageSummaries(pageNum, pageSize, billingTarget, billingCode, projectCode, projectName,
                authType, authCode, beginDate, endDate));
    }

    @Resource private com.hengshucredit.rule.server.service.BillingStatementService statements;

    /**
     * 根据所选汇总记录和期间向已配置的收件人发送账单。需 {@code billing:send} 权限。
     *
     * @param id 账单日汇总记录主键
     * @param period 可选的账单起止日期
     * @return 发送请求处理成功的空响应
     */
    @PostMapping("/summary/{id:\\d+}/send")
    @com.hengshucredit.rule.server.security.RequirePermission("billing:send")
    public ApiResponse<Void> sendStatement(@PathVariable long id, @RequestBody(required = false) StatementPeriod period) {
        statements.send(id, period == null ? null : period.beginDate(), period == null ? null : period.endDate());
        return ApiResponse.ok();
    }

    /**
     * 发送账单时指定的统计期间。
     *
     * @param beginDate 账单开始日期
     * @param endDate 账单结束日期
     */
    public record StatementPeriod(LocalDate beginDate, LocalDate endDate) {}

    /**
     * 提交指定日期的刷新任务，日期缺省时使用服务端当天。
     *
     * @param body 可含 summaryDate 的请求，日期格式为 yyyy-MM-dd
     * @return 可用于后续轮询的任务信息
     */
    @PostMapping("/summary/refresh")
    public ApiResponse<RuleBillingSummaryTask> refreshSummary(@RequestBody(required = false) Map<String, String> body) {
        String dateText = body == null ? null : body.get("summaryDate");
        LocalDate date = dateText == null || dateText.trim().isEmpty() ? LocalDate.now() : LocalDate.parse(dateText);
        return ApiResponse.ok(visibleTask(summaryTasks.submit(date)));
    }

    /**
     * 按任务标识查询日汇总刷新进度。
     *
     * @param taskId 日汇总刷新任务标识
     * @return 经权限裁剪的任务状态
     */
    @GetMapping("/summary/refresh/{taskId}")
    public ApiResponse<RuleBillingSummaryTask> getSummaryTask(@PathVariable String taskId) {
        return ApiResponse.ok(visibleTask(summaryTasks.get(taskId)));
    }

    /**
     * 查看指定日期最近一次汇总任务，省略日期时查询当天。
     *
     * @param summaryDate 可选的汇总日期，格式为 yyyy-MM-dd
     * @return 当日最新任务，无记录时数据为空
     */
    @GetMapping("/summary/refresh")
    public ApiResponse<RuleBillingSummaryTask> latestSummaryTask(@RequestParam(required = false) String summaryDate) {
        LocalDate date = summaryDate == null || summaryDate.isBlank() ? LocalDate.now() : LocalDate.parse(summaryDate);
        return ApiResponse.ok(visibleTask(summaryTasks.latest(date)));
    }

    /**
     * 核对跨账户及全项目账单查看权限，不满足时复制任务并隐藏申请人和全库统计。
     *
     * @param task 后台共享的汇总刷新记录
     * @return 调用方可见的任务，输入为空时返回 null
     */
    private RuleBillingSummaryTask visibleTask(RuleBillingSummaryTask task) {
        if (task == null) return null;
        var scope = consoleProjects == null ? null : consoleProjects.current();
        if (scope != null && scope.globalCan("account:cross-record-view") && scope.globalCan("billing:view")
                && scope.allProjectPermission("billing:view")) return task;
        // 日期合并的后台维护任务可以展示进度，不能附带别人的身份和全库计数。
        var visible = new RuleBillingSummaryTask();
        org.springframework.beans.BeanUtils.copyProperties(task, visible);
        visible.setApplicant(null); visible.setSummaryCount(null); visible.setRecordCount(null);
        visible.setErrorMessage("FAILED".equals(task.getStatus()) ? "汇总处理失败，请联系有权限的管理员查看" : null);
        return visible;
    }
}
