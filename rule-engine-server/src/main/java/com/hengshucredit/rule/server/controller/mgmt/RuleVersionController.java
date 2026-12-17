package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.model.dto.RuleDesignerPublishRequest;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.RuleGovernanceSubmissionService;
import com.hengshucredit.rule.server.service.RuleVersionBindingService;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.*;
import java.util.*;

/** 提供设计器的发布版本列表和送审入口。读取版本与申请发布使用不同权限。 */
@RestController
@RequestMapping("/api/rule/definition")
public class RuleVersionController {
    @Resource private RuleVersionBindingService versionService;
    @Resource private RuleGovernanceSubmissionService submissionService;
    /**
     * 列出可选的业务版本。仅构造版本选择器时可传 includeFields=false 省去字段详情。
     *
     * @param id 规则定义主键
     * @param includeFields 是否解析制品字段，省略时为 true
     * @return 带快照主键、绑定主键和代次的版本列表
     */
    @GetMapping("/{id}/published-versions")
    @RequirePermission("rule:view")
    public ApiResponse<List<Map<String, Object>>> versions(@PathVariable Long id,
            @RequestParam(defaultValue = "true") boolean includeFields) {
        return ApiResponse.ok(versionService.publishedVersions(id, includeFields));
    }
    /**
     * 提交选中草稿的发布申请。前端凭审批单查询进展，不能据此切换线上版本。
     *
     * @param id 规则定义主键
     * @param request 已保存的修订及锁版本，覆盖发布时还需指定目标绑定和代次
     * @return revision 为送审修订，approvalRequestId 为统一审批单主键
     */
    @PostMapping("/{id}/designer/publish")
    @RequirePermission("rule:submit")
    public ApiResponse<Map<String, Object>> publish(@PathVariable Long id, @RequestBody RuleDesignerPublishRequest request) {
        RuleRevision revision = submissionService.submitDesigner(id, request);
        return ApiResponse.ok(Map.of("revision", revision, "approvalRequestId", revision.getGovernanceRequestId()));
    }
}
