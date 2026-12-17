package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.model.dto.RuleDesignerCompileRequest;
import com.hengshucredit.rule.model.dto.RuleDesignerCompileTaskResponse;
import com.hengshucredit.rule.model.dto.RuleDesignerDraftRequest;
import com.hengshucredit.rule.model.dto.RuleDraftSaveResponse;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.RuleDesignerService;
import com.hengshucredit.rule.server.service.RuleLifecycleService;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.DeferredResult;

/**
 * 控制台设计器的任务与草稿接口。提交发布审批由 {@link RuleVersionController} 处理。
 * 所有路径中的 id 都是规则定义主键，任务和修订须归属该规则。
 */
@RestController
@RequestMapping("/api/rule/definition")
@RequirePermission("rule:edit")
public class RuleDesignerController {
    @Resource private RuleDesignerService designerService;
    @Resource private RuleLifecycleService lifecycleService;
    @Resource private com.hengshucredit.rule.server.service.RuleCompileCompletionNotifier completionNotifier;

    /**
     * 不带等待偏好时直接返回任务快照。调用方按 status 决定是否继续查询。
     *
     * @param id 所属规则主键
     * @param request 本次画布和可选的基础来源
     * @return 带任务标识的提交响应
     */
    @PostMapping("/{id}/designer/compile")
    public ApiResponse<RuleDesignerCompileTaskResponse> compile(@PathVariable Long id,
                                                      @RequestBody RuleDesignerCompileRequest request) {
        return ApiResponse.ok(designerService.submitCompile(id, request));
    }

    /**
     * 支持请求头 {@code Prefer: wait=1}。容器异步等待至多一秒，后台编译可继续运行。
     *
     * @param id 规则定义主键
     * @param request 当前画布快照，格式与不等待的提交接口一致
     * @return 一秒内完成时返回终态，否则返回提交时快照。两种响应都带 taskId
     */
    @PostMapping(value = "/{id}/designer/compile", headers = "Prefer=wait=1")
    public DeferredResult<ApiResponse<RuleDesignerCompileTaskResponse>> compileAndWait(
            @PathVariable Long id, @RequestBody RuleDesignerCompileRequest request) {
        var response = new DeferredResult<ApiResponse<RuleDesignerCompileTaskResponse>>(1000L);
        var submitted = designerService.submitCompile(id, request, task -> response.setResult(ApiResponse.ok(task)));
        response.onTimeout(() -> response.setResult(ApiResponse.ok(submitted)));
        return response;
    }

    /**
     * 读取编译任务，先校验该规则的编辑权限。
     *
     * @param id 提交时的规则定义主键
     * @param taskId 服务端返回的编译任务标识
     * @return 任务状态及可用的结果或错误信息
     */
    @GetMapping("/{id}/designer/compile/{taskId}")
    public ApiResponse<RuleDesignerCompileTaskResponse> compileStatus(@PathVariable Long id,
                                                             @PathVariable String taskId) {
        return ApiResponse.ok(designerService.getCompileTask(id, taskId));
    }

    /**
     * 等待完成提示。先鉴权再订阅，订阅后复查终态，防止恰好错过通知。
     *
     * @param id 原提交的规则定义主键
     * @param taskId 原提交返回的任务标识
     * @return true 表示被唤醒，false 表示等待超时或订阅受限。两种情况都需重新查询任务
     */
    @GetMapping("/{id}/designer/compile/{taskId}/completion")
    public org.springframework.web.context.request.async.DeferredResult<ApiResponse<Boolean>> completion(
            @PathVariable Long id, @PathVariable String taskId) {
        designerService.getCompileTask(id, taskId); // Resource authorization precedes subscription.
        var result = completionNotifier.await(taskId);
        try {
            var status = designerService.getCompileTask(id, taskId).getStatus();
            if ("SUCCEEDED".equals(status) || "FAILED".equals(status)) completionNotifier.completed(taskId);
        } catch (RuntimeException error) {
            result.setErrorResult(error);
        }
        return result;
    }

    /**
     * 显式保存当前设计。返回的 revision.id 和 lockVersion 是下次覆盖或提交审批的依据。
     *
     * @param id 要保存的规则定义主键
     * @param request 附带保存方式、请求标识和模型文本的写入请求
     * @return 本次保存的草稿与诊断信息
     */
    @PostMapping("/{id}/designer/drafts")
    public ApiResponse<RuleDraftSaveResponse> save(@PathVariable Long id,
                                        @RequestBody RuleDesignerDraftRequest request) {
        return ApiResponse.ok(designerService.save(id, request));
    }

    /**
     * 按锁版本删除指定草稿，保留其他修订与发布历史。
     *
     * @param id 所属规则定义主键
     * @param revisionId 选中草稿的主键
     * @param lockVersion 查询参数中的非负整数，缺失或过期时拒绝删除
     * @return 成功时不带业务数据的响应
     */
    @DeleteMapping("/{id}/revisions/{revisionId}")
    public ApiResponse<Void> delete(@PathVariable Long id, @PathVariable Long revisionId,
                           @RequestParam(required = false) Integer lockVersion) {
        lifecycleService.deleteDraft(id, revisionId, lockVersion);
        return ApiResponse.ok();
    }
}
