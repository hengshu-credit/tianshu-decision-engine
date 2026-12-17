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

/** 接收业务 SDK 上报的执行日志。按请求头区分整批提交和逐条回执，账户归属来自可信上下文。 */
@RestController
@RequestMapping("/api/rule/log")
public class LogReportController {
    @Resource
    private ClientExecutionLogIngestionService ingestionService;

    /**
     * 选择逐条回执时要求每条日志都有追踪号，按原始下标报告拒收项。
     *
     * @param logs 按原提交顺序排列的客户端执行日志
     * @param request 带项目鉴权上下文的上报请求
     * @return 批次总条数和拒收明细，身份或追踪号缺失时拒绝受理
     */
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

    /**
     * 批次回滚后仅对 400、403 或 409 校验错误递归拆批，单条失败追加到拒收列表，其他错误继续抛出。
     *
     * @param logs 按原提交顺序排列的客户端执行日志
     * @param offset 子批次在原请求中的零起始偏移
     * @param auth 已验证的项目调用身份
     * @param rejected 累积拒收下标和标准码的列表
     */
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

    /**
     * 兼容未请求逐条回执的客户端，在整批事务完成后统一转换响应。
     *
     * @param logs 按原提交顺序排列的客户端执行日志
     * @param request 带项目鉴权上下文的上报请求
     * @return 接收成功的空响应或批次校验错误
     */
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
