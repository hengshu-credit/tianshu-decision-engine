package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.hengshucredit.rule.model.dto.GovernanceApprovalQuery;
import com.hengshucredit.rule.model.dto.GovernanceDraftRequest;
import com.hengshucredit.rule.model.dto.GovernanceRestoreRequest;
import com.hengshucredit.rule.model.dto.GovernanceReviewRequest;
import com.hengshucredit.rule.model.dto.GovernanceSubmitRequest;
import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import com.hengshucredit.rule.server.governance.GovernanceApprovalSummary;
import com.hengshucredit.rule.server.governance.GovernancePreflightReport;
import com.hengshucredit.rule.server.governance.GovernanceRequestDetail;
import com.hengshucredit.rule.server.governance.GovernanceRequestView;
import com.hengshucredit.rule.server.governance.GovernanceVersionView;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 管理资源草稿、送审、复核与历史恢复。操作人从控制台会话取得，实际变更由治理服务按权限和资源状态应用。 */
@RestController
@RequestMapping("/api/rule/governance")
public class GovernanceApprovalController {

    @Resource
    private GovernanceApprovalService approvalService;
    @Resource
    private ConsoleOperatorResolver operatorResolver;

    /**
     * 按当前规则状态决定直接处理删除还是创建删除申请。需 {@code rule:delete} 权限。
     *
     * @param id 规则定义主键
     * @return 是否已删除以及可能生成的审批单标识
     */
    @PostMapping("/rules/{id}/delete")
    @RequirePermission("rule:delete")
    public ApiResponse<com.hengshucredit.rule.server.governance.GovernanceDeletionResult> deleteRule(@PathVariable Long id) {
        return ApiResponse.ok(approvalService.deleteRule(id, operatorResolver.resolve()));
    }

    /**
     * 按资源类型校验删除资格并交给对应治理流程。
     *
     * @param type 治理资源类型
     * @param id 要删除的业务资源主键
     * @return 删除结果及可能需要继续处理的申请
     */
    @PostMapping("/resources/{type}/{id}/delete")
    @RequirePermission("")
    public ApiResponse<com.hengshucredit.rule.server.governance.GovernanceDeletionResult> deleteResource(
            @PathVariable String type, @PathVariable Long id) {
        return ApiResponse.ok(approvalService.deleteResource(type, id, operatorResolver.resolve()));
    }

    /**
     * 按任务视角、资源类型和项目查询当前账户可见的审批单。需 {@code approval:view} 权限。
     *
     * @param query 分页、申请人、状态及关键词等条件
     * @return 审批摘要页，详情按申请主键另取
     */
    @GetMapping("/requests")
    @RequirePermission("approval:view")
    public ApiResponse<IPage<GovernanceRequestView>> requests(
            @ModelAttribute GovernanceApprovalQuery query) {
        return ApiResponse.ok(approvalService.page(
                query, operatorResolver.resolve()));
    }

    /**
     * 汇总当前账户在选定项目范围内的审批任务。需 {@code approval:view} 权限。
     *
     * @param projectId 所属项目主键
     * @return 分状态或视角的申请统计
     */
    @GetMapping("/requests/summary")
    @RequirePermission("approval:view")
    public ApiResponse<GovernanceApprovalSummary> summary(
            @RequestParam(required = false) Long projectId) {
        return ApiResponse.ok(approvalService.summary(
                projectId, operatorResolver.resolve()));
    }

    /**
     * 查看审批单及对应的审核材料。需 {@code approval:view} 权限。
     *
     * @param id 治理申请主键
     * @return 当前有权读取的申请详情
     */
    @GetMapping("/requests/{id}")
    @RequirePermission("approval:view")
    public ApiResponse<GovernanceRequestDetail> detail(
            @PathVariable Long id) {
        return ApiResponse.ok(approvalService.detail(id));
    }

    /**
     * 创建资源变更草稿，清除客户端提交的密文及秘密摘要，由服务端处理凭据。
     *
     * @param request 资源类型、动作和公开快照，敏感载荷字段会被重置
     * @return 新建的申请视图
     */
    @PostMapping("/drafts")
    @RequirePermission("")
    public ApiResponse<GovernanceRequestView> createDraft(
            @RequestBody GovernanceDraftRequest request) {
        request.setSecretPayloadCiphertext(null);
        request.setSecretDigest(null);
        return ApiResponse.ok(GovernanceRequestView.from(
                approvalService.createDraft(
                        request, operatorResolver.resolve())));
    }

    /**
     * 更新已有草稿，忽略调用方自报的密文及敏感摘要。
     *
     * @param id 治理申请主键
     * @param request 待保存的配置及预期摘要，敏感载荷字段会被重置
     * @return 保存后的申请及最新快照信息
     */
    @PutMapping("/requests/{id}/draft")
    @RequirePermission("")
    public ApiResponse<GovernanceRequestView> saveDraft(
            @PathVariable Long id,
            @RequestBody GovernanceDraftRequest request) {
        request.setSecretPayloadCiphertext(null);
        request.setSecretDigest(null);
        return ApiResponse.ok(GovernanceRequestView.from(
                approvalService.saveDraft(
                        id, request, operatorResolver.resolve())));
    }

    /**
     * 送审前检查指定草稿的配置和依赖。
     *
     * @param id 治理申请主键
     * @return 当前预检报告和问题明细
     */
    @PostMapping("/requests/{id}/preflight")
    @RequirePermission("")
    public ApiResponse<GovernancePreflightReport> preflight(
            @PathVariable Long id) {
        return ApiResponse.ok(approvalService.preflight(
                id, operatorResolver.resolve()));
    }

    /**
     * 校验申请人的草稿摘要并提交审核。需 {@code approval:submit} 权限。
     *
     * @param id 治理申请主键
     * @param request 所见快照摘要及送审说明
     * @return 提交后的申请状态
     */
    @PostMapping("/requests/{id}/submit")
    @RequirePermission("approval:submit")
    public ApiResponse<GovernanceRequestView> submit(
            @PathVariable Long id,
            @RequestBody(required = false)
            GovernanceSubmitRequest request) {
        return view(approvalService.submit(
                id, request, operatorResolver.resolve()));
    }

    /**
     * 对待审申请复核版本和依赖后执行批准流程。需 {@code approval:approve} 权限。
     *
     * @param id 治理申请主键
     * @param request 审核意见，可按操作说明通过或退回的原因
     * @return 申请的实际处理状态，调用方应检查是否出现冲突
     */
    @PostMapping("/requests/{id}/approve")
    @RequirePermission("approval:approve")
    public ApiResponse<GovernanceRequestView> approve(
            @PathVariable Long id,
            @RequestBody(required = false)
            GovernanceReviewRequest request) {
        return view(approvalService.approve(
                id, request, operatorResolver.resolve()));
    }

    /**
     * 将待审申请退回并记录审核意见。需 {@code approval:approve} 权限。
     *
     * @param id 治理申请主键
     * @param request 审核意见，可按操作说明通过或退回的原因
     * @return 驳回后的申请视图
     */
    @PostMapping("/requests/{id}/reject")
    @RequirePermission("approval:approve")
    public ApiResponse<GovernanceRequestView> reject(
            @PathVariable Long id,
            @RequestBody(required = false)
            GovernanceReviewRequest request) {
        return view(approvalService.reject(
                id, request, operatorResolver.resolve()));
    }

    /**
     * 按当前操作人的撤销资格结束申请。
     *
     * @param id 治理申请主键
     * @param request 本次撤销的补充说明
     * @return 撤销后的申请视图
     */
    @PostMapping("/requests/{id}/cancel")
    @RequirePermission("")
    public ApiResponse<GovernanceRequestView> cancel(
            @PathVariable Long id,
            @RequestBody(required = false)
            GovernanceReviewRequest request) {
        return view(approvalService.cancel(
                id, request, operatorResolver.resolve()));
    }

    /**
     * 仅查询当前操作人发起的申请，未选状态时使用编辑中。
     *
     * @param query 查询条件，方法会覆盖任务视角并补齐默认状态
     * @return 个人工作区中的申请页
     */
    @GetMapping("/workspaces")
    @RequirePermission("")
    public ApiResponse<IPage<GovernanceRequestView>> workspaces(@ModelAttribute GovernanceApprovalQuery query) {
        query.setTaskScope("MINE");
        String status = query.getStatus();
        query.setStatus(status == null ? "EDITING" : "ALL".equals(status) ? null
                : com.hengshucredit.rule.model.enums.GovernanceRequestStatus.valueOf(status).name());
        return ApiResponse.ok(approvalService.page(query, operatorResolver.resolve()));
    }

    /**
     * 按资源定位当前操作人可编辑的工作区。
     *
     * @param type 治理资源类型
     * @param id 业务资源主键
     * @return 可编辑草稿，尚无对应草稿时为空
     */
    @GetMapping("/workspaces/{type}/{id}")
    @RequirePermission("")
    public ApiResponse<GovernanceRequestView> workspace(@PathVariable String type, @PathVariable Long id) {
        return ApiResponse.ok(approvalService.editableWorkspace(type, id, operatorResolver.resolve()));
    }

    /**
     * 批量检查资源是否已存在草稿，供列表标记。
     *
     * @param type 治理资源类型
     * @param ids 待查询的同类资源主键列表
     * @return 已有草稿的资源主键集合
     */
    @GetMapping("/workspaces/draft-ids")
    @RequirePermission("")
    public ApiResponse<List<Long>> draftIds(@RequestParam String type, @RequestParam List<Long> ids) {
        return ApiResponse.ok(approvalService.draftResourceIds(type, ids));
    }

    /**
     * 按当前账户读取资源的生效、草稿与审批情况。
     *
     * @param type 治理资源类型
     * @param ids 待查询的同类资源主键列表
     * @return 所选资源的治理状态列表
     */
    @GetMapping("/workspaces/states")
    @RequirePermission("")
    public ApiResponse<List<com.hengshucredit.rule.server.governance.GovernanceResourceState>> states(
            @RequestParam String type, @RequestParam List<Long> ids) {
        return ApiResponse.ok(approvalService.resourceStates(type, ids, operatorResolver.resolve()));
    }

    /**
     * 查询指定资源的治理历史并转换为可展示的版本信息。需 {@code approval:view} 权限。
     *
     * @param type 治理资源类型
     * @param id 待查看的业务资源主键
     * @return 可查看的治理版本清单
     */
    @GetMapping("/resources/{type}/{id}/versions")
    @RequirePermission("approval:view")
    public ApiResponse<List<GovernanceVersionView>> versions(
            @PathVariable String type,
            @PathVariable Long id) {
        return ApiResponse.ok(approvalService.versions(type, id)
                .stream()
                .map(GovernanceVersionView::from)
                .toList());
    }

    /**
     * 指定历史版本主键，按选择的恢复方式生成草稿。
     *
     * @param type 治理资源类型
     * @param id 目标业务资源主键
     * @param request 必填来源版本主键及恢复方式
     * @return 恢复申请，缺少来源版本时拒绝处理
     */
    @PostMapping("/resources/{type}/{id}/restore")
    @RequirePermission("")
    public ApiResponse<GovernanceRequestView> restore(
            @PathVariable String type,
            @PathVariable Long id,
            @RequestBody GovernanceRestoreRequest request) {
        if (request == null || request.getSourceVersionId() == null) {
            throw new IllegalArgumentException("历史版本 ID 不能为空");
        }
        return view(approvalService.createRestoreDraft(
                type, id, request.getSourceVersionId(), request.getRestoreMode(),
                operatorResolver.resolve()));
    }

    /**
     * 将审批单持久化记录转换为控制台视图。
     *
     * @param request 治理操作产生的审批单
     * @return 包装后的申请视图
     */
    private ApiResponse<GovernanceRequestView> view(
            GovernanceApprovalRequest request) {
        return ApiResponse.ok(GovernanceRequestView.from(request));
    }
}
