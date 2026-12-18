package com.hengshucredit.rule.server.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.model.dto.ConsoleUserPermissionRequest;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import com.hengshucredit.rule.server.governance.RuleDraftDeletionService;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import com.hengshucredit.rule.server.service.RuleLifecycleService;
import com.hengshucredit.rule.server.service.ConsoleAccountManagementService;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.Objects;

/** 回执只用于并发校验，复原操作仍由原业务服务鉴权并记录审计。 */
@RestController
@RequestMapping("/api/rule/ai/restore")
@RequirePermission(AiController.USE)
@RequiredArgsConstructor
public class AiRestoreController {
    private final GovernanceApprovalService approvals;
    private final ConsoleOperatorResolver operators;
    private final AiFiles files;
    private final RuleDraftDeletionService rules;
    private final RuleRevisionMapper revisions;
    private final RuleLifecycleService lifecycle;
    private final ConsoleAccountManagementService accounts;
    private final ConsoleResourceAccess resources;

    public record Expected(String status, String snapshotDigest) {}

    @PostMapping("/request/{id}")
    public ApiResponse<Map<String,String>> request(@PathVariable Long id, @RequestBody Expected expected) {
        files.owner();
        return ApiResponse.ok(approvals.reverseChange(id,expected.status(),expected.snapshotDigest(),operators.resolve()));
    }

    public record NewRule(String ruleCode, String ruleName, String modelType, Long projectId, String description) {}

    public record RuleDraftExpected(Integer lockVersion, String contentDigest) {}

    @PostMapping("/rule-draft/{definitionId}/{revisionId}")
    public ApiResponse<Void> ruleDraft(@PathVariable Long definitionId, @PathVariable Long revisionId,
                                       @RequestBody RuleDraftExpected expected) {
        files.owner();
        resources.require("RULE", definitionId, "edit");
        var revision = revisions.selectById(revisionId);
        if (revision == null || !Objects.equals(definitionId, revision.getDefinitionId())
                || !Objects.equals(expected.lockVersion(), revision.getLockVersion())
                || expected.contentDigest() == null || !Objects.equals(expected.contentDigest(), revision.getContentDigest())
                || !"DRAFT".equals(revision.getState()))
            throw new IllegalArgumentException("规则草稿已变化或不再可复原，请刷新后核对");
        lifecycle.deleteDraft(definitionId, revisionId, expected.lockVersion());
        return ApiResponse.ok();
    }

    @PostMapping("/permissions/{id}")
    public ApiResponse<Void> permissions(@PathVariable Long id, @RequestBody ConsoleUserPermissionRequest request) {
        files.owner();
        accounts.saveUserPermissions(id, request, operators.resolve());
        return ApiResponse.ok();
    }

    @Transactional
    @PostMapping("/rule/{id}")
    public ApiResponse<Void> rule(@PathVariable Long id, @RequestBody NewRule expected) {
        files.owner();
        resources.require("RULE",id,"delete");
        var rule=rules.lock(id);
        if (!rules.isUnapproved(rule) || !Objects.equals(rule.getRuleCode(),expected.ruleCode())
                || !Objects.equals(rule.getRuleName(),expected.ruleName()) || !Objects.equals(rule.getProjectId(),expected.projectId())
                || !Objects.equals(rule.getDescription(),expected.description()) || !Objects.equals(rule.getModelType(),expected.modelType())
                || revisions.selectCount(new LambdaQueryWrapper<RuleRevision>().eq(RuleRevision::getDefinitionId,id)
                    .ne(RuleRevision::getState,"DELETED"))>0)
            throw new IllegalArgumentException("规则已修改或存在后续修订，不能直接删除");
        if (!approvals.deleteRule(id,operators.resolve()).deleted()) throw new IllegalArgumentException("该规则已发布");
        return ApiResponse.ok();
    }
}
