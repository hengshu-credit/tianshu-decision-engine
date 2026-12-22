package com.hengshucredit.rule.server.ai;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.dto.GovernanceReviewRequest;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import com.hengshucredit.rule.server.governance.GovernanceRequestDetail;
import com.hengshucredit.rule.server.governance.GovernanceRequestView;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/** 单次审批始终使用当前账户，在原生审批事务内复核提交快照和资源权限。 */
@RestController
@RequestMapping("/api/rule/ai/review")
@RequirePermission(AiController.USE)
@RequiredArgsConstructor
public class AiApprovalController {
    private final GovernanceApprovalService approvals;
    private final ConsoleResourceAccess resources;
    private final ConsoleOperatorResolver operators;
    private final AiFiles files;
    private final AiTransferEvidence transfers;

    public record Decision(long id,String stamp,String decision,String comment) {}
    public record Outcome(String id,String type,String state,String message) {}
    private static void check(boolean valid,String message) {
        if(!valid)throw new IllegalArgumentException(message);
    }
    static String stamp(GovernanceRequestView r) {
        check("PENDING".equals(r.status()) && r.submitTime()!=null && r.snapshotDigest()!=null && !r.snapshotDigest().isBlank(),
                "审批单已变化或没有提交快照");
        return Sha256Digests.text(Arrays.asList(r.id(),r.requestNo(),r.projectId(),r.resourceType(),r.resourceId(),
                r.action(),r.submitTime(),r.snapshotDigest(),r.dependencyDigest(),r.publishMode(),r.baseVersionId(),
                r.targetVersionId(),r.expectedTargetSnapshotId(),r.applicant()).toString());
    }

    private GovernanceRequestDetail detail(long id){
        files.owner();
        resources.requireGovernancePermission(id,"approval:view");
        resources.requireGovernancePermission(id,"approval:approve");
        return approvals.detail(id);
    }
    @GetMapping("/{id}")
    @RequirePermission("approval:approve")
    public ApiResponse<Map<String,Object>> review(@PathVariable long id) {
        var detail=detail(id);
        var r=detail.request();
        var data=new LinkedHashMap<String,Object>();
        if ("TRANSFER_PLAN".equals(r.resourceType()))
            data.put("transfer",EngineEvidence.clean(transfers.forApproval(r,EngineGuide.JSON.createObjectNode())));
        data.put("id",Long.toString(id));
        data.put("stamp",stamp(r));
        data.put("type",r.resourceType());
        data.put("baseVersionId",Objects.toString(r.baseVersionId(),""));
        data.put("snapshotDigest",r.snapshotDigest());
        data.put("projectId",Objects.toString(r.projectId(),"0"));
        data.put("resourceId",Objects.toString(r.resourceId(),""));
        data.put("applicant",r.applicant());
        data.put("operation",r.action());
        data.put("publishMode",r.publishMode());
        data.put("protectedFieldsChanged",detail.credentialChanged());
        data.put("submittedAt",r.submitTime());
        data.put("summary",r.changeSummary());
        data.put("preflight",EngineEvidence.clean(r.validationReportJson()));
        data.put("diff",EngineEvidence.clean(detail.diff()));
        data.put("dependencies",EngineEvidence.clean(detail.dependencies()));
        return ApiResponse.ok(data);
    }

    @PostMapping("/decide")
    @RequirePermission("approval:approve")
    public ApiResponse<Outcome> decide(@RequestBody Decision command) {
        files.owner();
        String actor=operators.resolve();
        check(command!=null && command.id()>0 && ("APPROVE".equals(command.decision()) || "REJECT".equals(command.decision())),
                "请选择通过或驳回");
        check(command.comment()!=null && !command.comment().isBlank() && command.comment().length()<=500,"请填写 1 到 500 字审批意见");
        var review=new GovernanceReviewRequest();
        review.setComment("[助手复核] "+command.comment().strip());
        var changed=approvals.reviewBound(command.id(),review,actor,"APPROVE".equals(command.decision()),locked->{
            check(stamp(GovernanceRequestView.from(locked)).equals(command.stamp()),"审批快照已变化，请重新预览");
            var current=detail(command.id()).request();
            if ("TRANSFER_PLAN".equals(current.resourceType()) && "APPROVE".equals(command.decision()))
                check(Boolean.TRUE.equals(transfers.forApproval(current,EngineGuide.JSON.createObjectNode()).get("reviewable")),
                        "无法完整核对迁移清单");
        });
        String status=changed.getStatus();
        return ApiResponse.ok(new Outcome(String.valueOf(command.id()),changed.getResourceType(),status,switch(status){
            case "APPROVED" -> "TRANSFER_PLAN".equals(changed.getResourceType())
                    ? "迁移已获批，异步执行中。按原审批号查 transfer_plan，APPLIED 才算完成" : "审批已通过，按天枢原流程生效";
            case "REJECTED" -> "已驳回";
            case "CONFLICT" -> "基线、依赖或预检发生冲突，未发布";
            case "PENDING" -> "仍待处理，请核对候选节点预热及验分进度";
            default -> "请核对审批单状态";
        }));
    }
}
