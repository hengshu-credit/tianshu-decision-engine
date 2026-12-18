package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import com.hengshucredit.rule.server.service.RuleExecutionLogService;
import com.hengshucredit.rule.server.service.RuleExecutionReplayService;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.baomidou.mybatisplus.core.metadata.IPage;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;
import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.Map;

/** 按执行归属和版本检索规则日志。概览可只加载摘要，离线回溯使用历史记录还原执行。 */
@RestController
@RequestMapping("/api/rule/log")
public class ExecutionLogController {
    @Resource
    private RuleExecutionLogService logService;
    @Resource
    private RuleExecutionReplayService replayService;

    /**
     * 组合项目、规则、鉴权、时间和版本条件检索可见的逻辑执行。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param summaryOnly 是否省略大报文和轨迹正文
     * @param modelType 决策模型类型
     * @param source 执行来源，SERVER 为服务端，CLIENT 为客户端
     * @param projectId 所属项目主键
     * @param projectCode 项目编码筛选值
     * @param projectName 项目名称筛选值
     * @param ruleCode 调用方使用的原始规则编码
     * @param traceId 逻辑执行的根追踪号
     * @param authType 调用时使用的鉴权方式
     * @param authCode 鉴权配置编码
     * @param tokenCode 临时令牌展示编码
     * @param startTime 查询起始时刻
     * @param endTime 查询结束时刻
     * @param versionQuery 按规则、业务版本或修订限定记录的筛选条件
     * @return 按要求返回摘要或完整内容的执行日志页
     */
    @GetMapping("/list")
    public ApiResponse<IPage<RuleExecutionLog>> list(
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "20") int pageSize,
            @RequestParam(defaultValue = "false") boolean summaryOnly,
            @RequestParam(required = false) String modelType,
            @RequestParam(required = false) String source,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) String projectName,
            @RequestParam(required = false) String ruleCode,
            @RequestParam(required = false) String traceId,
            @RequestParam(required = false) String authType,
            @RequestParam(required = false) String authCode,
            @RequestParam(required = false) String tokenCode,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime,
            @ModelAttribute com.hengshucredit.rule.model.dto.ExecutionVersionQuery versionQuery) {
        return ApiResponse.ok(logService.pageList(pageNum, pageSize, modelType, source, projectCode, projectName,
                ruleCode, traceId, authType, authCode, tokenCode, startTime, endTime, versionQuery, projectId, summaryOnly));
    }

    /**
     * 按记录主键和创建时间定位执行详情。需 {@code log:view} 权限。
     *
     * @param id 日志主键
     * @param createTime 记录创建时间，用于辅助分区定位
     * @return 完整执行记录，未找到时返回资源不存在
     */
    @GetMapping("/{id}")
    @RequirePermission("log:view")
    public ApiResponse<RuleExecutionLog> detail(@PathVariable long id,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime createTime) {
        var log = logService.detail(id,createTime);
        return log == null ? ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND,"执行日志不存在")
                : ApiResponse.ok(log);
    }

    /**
     * 汇总所选范围内已记录的规则集运行情况。
     *
     * @param projectCode 项目编码筛选值
     * @param projectName 项目名称筛选值
     * @param ruleCode 调用方使用的原始规则编码
     * @param startTime 查询起始时刻
     * @param endTime 查询结束时刻
     * @return 规则集的命中及执行统计
     */
    @GetMapping("/rule-set-stats")
    public ApiResponse<Map<String, Object>> ruleSetStats(
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) String projectName,
            @RequestParam(required = false) String ruleCode,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime) {
        return ApiResponse.ok(logService.ruleSetStats(projectCode, projectName, ruleCode, startTime, endTime));
    }

    /** 使用列表返回的统计键和原查询条件还原已授权的执行路径，包含实际子规则、修订和调用次数。 */
    @GetMapping("/rule-set-trace")
    @RequirePermission("log:view")
    public ApiResponse<Map<String, Object>> ruleSetTrace(
            @RequestParam String traceKey,
            @RequestParam(required = false) String itemKey,
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) String projectName,
            @RequestParam(required = false) String ruleCode,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime) {
        return ApiResponse.ok(logService.ruleSetTrace(projectCode, projectName, ruleCode,
                startTime, endTime, traceKey, itemKey));
    }

    /**
     * 仅基于历史日志离线回溯，不写入新的执行日志、来源日志或计费记录。需 {@code log:view} 权限。
     *
     * @param id 原始执行日志主键
     * @return 离线重建的执行与差异信息
     */
    @PostMapping("/{id}/replay")
    @RequirePermission("log:view")
    public ApiResponse<Map<String, Object>> replay(@PathVariable Long id) {
        return ApiResponse.ok(replayService.replay(id));
    }
}
