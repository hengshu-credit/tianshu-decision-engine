package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;
import com.hengshucredit.rule.server.service.RuleRuntimeCallLogService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.Map;

/** 查询运行中各业务模块的调用记录。列表和受控报文查询分离，按项目归属和逻辑调用标识核对原始请求。 */
@RestController
@RequestMapping("/api/rule/runtime-log")
public class RuntimeCallLogController {

    @Resource
    private RuleRuntimeCallLogService logService;

    /**
     * 组合调用模块、动作、执行项目和追踪信息检索日志。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param moduleType 外数、数据库、模型、名单或文件等调用分类
     * @param actionType 具体调用或单次重试等操作类型
     * @param targetCode 目标资源编码
     * @param traceId 逻辑执行的根追踪号
     * @param callId 同一逻辑外数调用及其重试共享的标识
     * @param projectId 所属项目主键
     * @param projectCode 项目编码筛选值
     * @param success 执行是否成功
     * @param startTime 查询起始时刻
     * @param endTime 查询结束时刻
     * @param modelFormat 模型调用时使用的文件格式
     * @return 可见的模块调用记录页
     */
    @GetMapping("/list")
    public ApiResponse<IPage<RuleRuntimeCallLog>> list(
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
            @RequestParam(required = false) String moduleType,
            @RequestParam(required = false) String actionType,
            @RequestParam(required = false) String targetCode,
            @RequestParam(required = false) String traceId,
            @RequestParam(required = false) String callId,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) Integer success,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime,
            @RequestParam(required = false) String modelFormat) {
        IPage<RuleRuntimeCallLog> page = logService.pageList(pageNum, pageSize, moduleType, actionType,
                targetCode, traceId, callId, projectId, projectCode, success, startTime, endTime, modelFormat);
        if (page.getRecords() != null) {
            page.getRecords().forEach(item -> {
                item.setRawRequestBody(null);
                item.setRawResponseBody(null);
                item.setOriginalRequestBody(null);
                item.setOriginalResponseBody(null);
                item.setTraceSteps(null);
            });
        }
        return ApiResponse.ok(page);
    }

    /**
     * 按物理日志记录及项目请求受控报文。
     *
     * @param id 运行调用日志主键
     * @param projectId 所属项目主键
     * @return 本次调用可查看的请求与响应内容
     */
    @GetMapping("/{id}/payload")
    public ApiResponse<Map<String, Object>> payload(@org.springframework.web.bind.annotation.PathVariable Long id,
                                           @RequestParam(required = false) Long projectId) {
        return ApiResponse.ok(logService.payload(id, projectId));
    }

    /**
     * 用逻辑调用标识读取管理端可展示的报文信息。
     *
     * @param callId 同一逻辑外数调用及其重试共享的标识
     * @param projectId 所属项目主键
     * @return 该调用的请求响应详情
     */
    @GetMapping("/payload/by-call-id")
    public ApiResponse<Map<String, Object>> payloadByCallId(@RequestParam String callId,
                                                   @RequestParam(required = false) Long projectId) {
        return ApiResponse.ok(logService.managementPayloadByCallId(callId, projectId));
    }

    /**
     * 从根规则追踪号查找关联的模块调用报文。
     *
     * @param rootTraceId 规则根请求的追踪号
     * @param projectId 所属项目主键
     * @return 当前项目范围内可读取的报文集合
     */
    @GetMapping("/payload/by-root-trace-id")
    public ApiResponse<java.util.List<Map<String, Object>>> payloadsByRootTraceId(
            @RequestParam String rootTraceId,
            @RequestParam(required = false) Long projectId) {
        return ApiResponse.ok(logService.payloadsByRootTraceId(rootTraceId, projectId));
    }

    /**
     * 按接口和时间范围汇总外数调用情况。
     *
     * @param projectId 所属项目主键
     * @param targetRefId 外数接口主键
     * @param startTime 查询起始时刻
     * @param endTime 查询结束时刻
     * @return 对应的外数运行统计
     */
    @GetMapping("/external-api-stats")
    public ApiResponse<Map<String, Object>> externalApiStats(
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) Long targetRefId,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime) {
        return ApiResponse.ok(logService.externalApiStats(projectId, targetRefId, startTime, endTime));
    }
}
