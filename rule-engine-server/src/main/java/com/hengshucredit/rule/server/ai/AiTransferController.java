package com.hengshucredit.rule.server.ai;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import com.hengshucredit.rule.server.transfer.TransferImportPlanService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** 恢复操作只从登录控制台发起，使用原计划、原审批和当前操作人。 */
@RestController
@RequestMapping("/api/rule/ai/transfers")
@RequirePermission(AiController.USE)
@RequiredArgsConstructor
public class AiTransferController {
    private final AiFiles files;
    private final ConsoleOperatorResolver operators;
    private final TransferImportPlanService plans;

    public record Recovery(long planId, String failureStamp, String reason) {}

    @PostMapping("/resume")
    @RequirePermission("transfer:import")
    public ApiResponse<Map<String,Object>> resume(@RequestBody Recovery input) {
        files.owner();
        return ApiResponse.ok(plans.resumeFailure(input.planId(),input.failureStamp(),operators.resolve(),input.reason()));
    }
}
