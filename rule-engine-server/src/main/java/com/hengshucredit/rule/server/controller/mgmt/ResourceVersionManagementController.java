package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.model.dto.GovernanceDraftRequest;
import com.hengshucredit.rule.server.governance.*;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.*;

/** 在类型与资源主键限定的范围内维护业务版本，工作区和写操作均以当前会话的操作者为准。 */
@RestController
@RequestMapping("/api/rule/resource-versions/{type}/{id}")
public class ResourceVersionManagementController {
    @Resource private ResourceVersionManagementService service;
    @Resource private GovernanceApprovalService approvals;
    @Resource private ConsoleOperatorResolver operators;

    /** 仅接受已发布版本主键和用户所见的生产基准，切换内容完全从服务端读取。 */
    @PostMapping("/{versionId}/latest") @RequirePermission("approval:submit")
    public ApiResponse<GovernanceRequestView> selectLatest(@PathVariable String type, @PathVariable Long id,
            @PathVariable Long versionId, @RequestParam Long expectedLatestId) {
        return ApiResponse.ok(GovernanceRequestView.from(approvals.submitLatest(type, id, versionId, expectedLatestId, operators.resolve())));
    }

    /**
     * 汇总资源的版本与当前操作人的草稿信息。
     *
     * @param type 治理资源类型
     * @param id 该资源类型对应的业务主键
     * @return 可见的版本管理工作区
     */
    @GetMapping @RequirePermission("")
    public ApiResponse<?> workspace(@PathVariable String type, @PathVariable Long id) {
        return ApiResponse.ok(service.workspace(type, id, operators.resolve()));
    }
    /**
     * 查询当前资源的历史变更事件。
     *
     * @param type 治理资源类型
     * @param id 该资源类型对应的业务主键
     * @return 该资源的版本变更历史
     */
    @GetMapping("/events") @RequirePermission("")
    public ApiResponse<?> events(@PathVariable String type, @PathVariable Long id) { return ApiResponse.ok(service.history(type, id)); }

    /**
     * 从所选资源创建待审批的版本草稿。
     *
     * @param type 治理资源类型
     * @param id 该资源类型对应的业务主键
     * @param request 目标版本、来源及变更快照
     * @return 新草稿及后续编辑所需的信息
     */
    @PostMapping("/drafts") @RequirePermission("")
    public ApiResponse<?> create(@PathVariable String type, @PathVariable Long id, @RequestBody GovernanceDraftRequest request) {
        return ApiResponse.ok(service.create(type, id, request, operators.resolve()));
    }
    /**
     * 按预期快照执行版本删除，防止误删并发覆盖后的内容。
     *
     * @param type 治理资源类型
     * @param id 该资源类型对应的业务主键
     * @param versionId 所选业务版本记录主键
     * @param expectedSnapshotId 确认删除时所见的目标快照主键
     * @return 处理完成的空响应
     */
    @DeleteMapping("/{versionId}") @RequirePermission("")
    public ApiResponse<?> delete(@PathVariable String type, @PathVariable Long id, @PathVariable Long versionId,
                            @RequestParam Long expectedSnapshotId) {
        service.deleteVersion(type, id, versionId, expectedSnapshotId, operators.resolve());
        return ApiResponse.ok();
    }
    /**
     * 删除版本前查询仍依赖该版本的配置。
     *
     * @param type 治理资源类型
     * @param id 该资源类型对应的业务主键
     * @param versionId 所选业务版本记录主键
     * @return 本次删除的引用影响信息
     */
    @GetMapping("/{versionId}/deletion-impact") @RequirePermission("")
    public ApiResponse<?> deletionImpact(@PathVariable String type, @PathVariable Long id, @PathVariable Long versionId) {
        return ApiResponse.ok(service.deletionImpact(type, id, versionId));
    }
}
