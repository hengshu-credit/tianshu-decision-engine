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

@RestController
@RequestMapping("/api/rule/billing")
public class BillingController {
    @Resource private com.hengshucredit.rule.server.security.ConsoleProjectAccess consoleProjects;

    @Resource
    private RuleBillingService billingService;

    @Resource
    private BillingSummaryTaskService summaryTasks;

    @Resource private com.hengshucredit.rule.server.service.RuleBillingVersionSummaryService versionSummaries;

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

    @GetMapping("/config/api/{apiId:\\d+}/policy")
    @com.hengshucredit.rule.server.security.RequirePermission("billing:view")
    public ApiResponse<RuleBillingService.ApiBillingPolicy> apiPolicy(@PathVariable long apiId) {
        return ApiResponse.ok(billingService.getApiBillingPolicy(apiId));
    }

    @PostMapping("/config")
    @com.hengshucredit.rule.server.security.RequirePermission("billing:create")
    @GovernedProjectionMutation
    public ApiResponse<Void> createConfig(@RequestBody RuleBillingConfig config) {
        billingService.saveConfigWithDefaults(config);
        return ApiResponse.ok();
    }

    @PutMapping("/config")
    @GovernedProjectionMutation
    public ApiResponse<Void> updateConfig(@RequestBody RuleBillingConfig config) {
        billingService.updateConfigWithDefaults(config);
        return ApiResponse.ok();
    }

    @DeleteMapping("/config/{id:\\d+}")
    @GovernedProjectionMutation
    public ApiResponse<Void> deleteConfig(@PathVariable Long id) {
        billingService.removeById(id);
        return ApiResponse.ok();
    }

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

    @GetMapping("/record/by-trace")
    public ApiResponse<RuleBillingService.TraceCharges> recordsByTrace(@RequestParam String rootTraceId,
            @RequestParam(required = false) Long projectId, @RequestParam(defaultValue = "1") int pageNum) {
        return ApiResponse.ok(billingService.recordsByTrace(rootTraceId, projectId, pageNum));
    }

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

    @PostMapping("/summary/{id:\\d+}/send")
    @com.hengshucredit.rule.server.security.RequirePermission("billing:send")
    public ApiResponse<Void> sendStatement(@PathVariable long id, @RequestBody(required = false) StatementPeriod period) {
        statements.send(id, period == null ? null : period.beginDate(), period == null ? null : period.endDate());
        return ApiResponse.ok();
    }

    public record StatementPeriod(LocalDate beginDate, LocalDate endDate) {}

    @PostMapping("/summary/refresh")
    public ApiResponse<RuleBillingSummaryTask> refreshSummary(@RequestBody(required = false) Map<String, String> body) {
        String dateText = body == null ? null : body.get("summaryDate");
        LocalDate date = dateText == null || dateText.trim().isEmpty() ? LocalDate.now() : LocalDate.parse(dateText);
        return ApiResponse.ok(visibleTask(summaryTasks.submit(date)));
    }

    @GetMapping("/summary/refresh/{taskId}")
    public ApiResponse<RuleBillingSummaryTask> getSummaryTask(@PathVariable String taskId) {
        return ApiResponse.ok(visibleTask(summaryTasks.get(taskId)));
    }

    @GetMapping("/summary/refresh")
    public ApiResponse<RuleBillingSummaryTask> latestSummaryTask(@RequestParam(required = false) String summaryDate) {
        LocalDate date = summaryDate == null || summaryDate.isBlank() ? LocalDate.now() : LocalDate.parse(summaryDate);
        return ApiResponse.ok(visibleTask(summaryTasks.latest(date)));
    }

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
