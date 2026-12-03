package com.hengshucredit.rule.server.controller.sync;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.dto.ClientLogReceipt;

import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.service.ClientExecutionLogIngestionService;
import com.hengshucredit.rule.server.service.ClientLogValidationException;
import org.springframework.web.bind.annotation.*;

import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;

@RestController
@RequestMapping("/api/rule/log")
public class LogReportController {
    @Resource
    private ClientExecutionLogIngestionService ingestionService;

    @PostMapping(value = "/report", headers = ClientLogReceipt.HEADER + "=1")
    public ApiResponse<ClientLogReceipt> reportWithReceipt(@RequestBody List<RuleExecutionLog> logs, HttpServletRequest request) {
        ProjectAuthContext auth = ProjectAuthContext.from(request);
        if (auth == null) return ApiResponse.fail(PlatformCode.TOKEN_INVALID, "Unauthorized project token");
        // 接收回执丢失时 SDK 会重投原批次，只有具备入口 traceId 的记录才支持分批提交。
        if (logs.stream().anyMatch(log -> log == null || log.getTraceId() == null || log.getTraceId().isBlank())) {
            return ApiResponse.fail(PlatformCode.fromHttpStatus(400), "逐条回执要求每条日志携带 traceId");
        }
        var rejected = new ArrayList<ClientLogReceipt.Rejection>();
        try {
            ingestPart(logs, 0, auth, rejected);
            return ApiResponse.ok(new ClientLogReceipt(logs.size(), rejected));
        } catch (ClientLogValidationException e) {
            return ApiResponse.fail(PlatformCode.fromHttpStatus(e.getStatusCode()), e.getMessage());
        }
    }

    private void ingestPart(List<RuleExecutionLog> logs, int offset, ProjectAuthContext auth,
                            List<ClientLogReceipt.Rejection> rejected) {
        try {
            ingestionService.ingestHttp(logs, auth);
        } catch (ClientLogValidationException e) {
            int status = e.getStatusCode();
            if (status != 400 && status != 403 && status != 409) throw e;
            // 服务代理已回滚本批事务。仅对永久的记录校验错误拆批，数据库故障留给 SDK 幂等重投。
            if (logs.size() == 1) {
                rejected.add(new ClientLogReceipt.Rejection(offset, PlatformCode.fromHttpStatus(status).code()));
            } else {
                int middle = logs.size() / 2;
                ingestPart(logs.subList(0, middle), offset, auth, rejected);
                ingestPart(logs.subList(middle, logs.size()), offset + middle, auth, rejected);
            }
        }
    }

    @PostMapping("/report")
    public ApiResponse<Void> report(@RequestBody List<RuleExecutionLog> logs, HttpServletRequest request) {
        try {
            ingestionService.ingestHttp(logs, ProjectAuthContext.from(request));
            return ApiResponse.ok();
        } catch (ClientLogValidationException e) {
            // 服务事务回滚后再转换响应，避免部分 trace 被提前提交。
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.fromHttpStatus(e.getStatusCode()), e.getMessage());
        }
    }
}
