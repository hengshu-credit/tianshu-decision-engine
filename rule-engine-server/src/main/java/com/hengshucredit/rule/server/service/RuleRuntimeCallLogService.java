package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.trace.ServiceTrace;
import com.hengshucredit.rule.server.search.LogSearchPages;
import java.io.Serializable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;
import com.hengshucredit.rule.server.mapper.RuleRuntimeCallLogMapper;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 查询和保存变量、模型与外数等来源调用日志。报文按单次调用或根追踪聚合，正式外数历史结果需可靠落库。 */
@Service
public class RuleRuntimeCallLogService extends ServiceImpl<RuleRuntimeCallLogMapper, RuleRuntimeCallLog> {

    @Resource
    private RuntimeCallLogAsyncWriter asyncWriter;
    @Resource
    private RuntimeCallLogContentPolicy contentPolicy;
    @Autowired(required = false)
    private LogSearchPages searchPages;

    /**
     * 从模块日志页按目标与追踪号查阅调用记录。
     *
     * @param pageNum 从1开始的页码
     * @param pageSize 每页记录数，最大100条
     * @param moduleType 调用所属业务模块
     * @param actionType 实际执行的操作类型
     * @param targetCode 被调用目标的编码关键词
     * @param traceId 当前执行追踪标识
     * @param success 可选的成功状态筛选
     * @param startTime 查询起始时刻，含边界
     * @param endTime 查询结束时刻，含边界
     * @return 按创建时间倒序的日志页
     */
    public IPage<RuleRuntimeCallLog> pageList(int pageNum, int pageSize, String moduleType, String actionType,
                                              String targetCode, String traceId, Integer success,
                                              LocalDateTime startTime, LocalDateTime endTime) {
        return pageList(pageNum, pageSize, moduleType, actionType, targetCode, traceId, null,
                null, null, success, startTime, endTime);
    }

    /**
     * 在模块和时间范围中进一步定位一组逻辑调用及其重试。
     *
     * @param pageNum 从1开始的页码
     * @param pageSize 每页记录数，最大100条
     * @param moduleType 调用所属业务模块
     * @param actionType 实际执行的操作类型
     * @param targetCode 被调用目标的编码关键词
     * @param traceId 当前执行追踪标识
     * @param callId 同一次逻辑调用及重试共用的标识
     * @param success 可选的成功状态筛选
     * @param startTime 查询起始时刻，含边界
     * @param endTime 查询结束时刻，含边界
     * @return 匹配调用标识的分页记录
     */
    public IPage<RuleRuntimeCallLog> pageList(int pageNum, int pageSize, String moduleType, String actionType,
                                              String targetCode, String traceId, String callId, Integer success,
                                              LocalDateTime startTime, LocalDateTime endTime) {
        return pageList(pageNum, pageSize, moduleType, actionType, targetCode, traceId, callId,
                null, null, success, startTime, endTime);
    }

    /**
     * 按稳定项目主键限制结果，供项目内调用日志查询。
     *
     * @param pageNum 从1开始的页码
     * @param pageSize 每页记录数，最大100条
     * @param moduleType 调用所属业务模块
     * @param actionType 实际执行的操作类型
     * @param targetCode 被调用目标的编码关键词
     * @param traceId 当前执行追踪标识
     * @param callId 同一次逻辑调用及重试共用的标识
     * @param projectId 可选的项目主键，提供时核对日志实际归属
     * @param success 可选的成功状态筛选
     * @param startTime 查询起始时刻，含边界
     * @param endTime 查询结束时刻，含边界
     * @return 指定项目的调用日志页
     */
    public IPage<RuleRuntimeCallLog> pageList(int pageNum, int pageSize, String moduleType, String actionType,
                                              String targetCode, String traceId, String callId, Long projectId,
                                              Integer success, LocalDateTime startTime, LocalDateTime endTime) {
        return pageList(pageNum, pageSize, moduleType, actionType, targetCode, traceId, callId, projectId,
                null, success, startTime, endTime);
    }

    /**
     * 同时支持项目主键和编码筛选，不限定具体模型格式。
     *
     * @param pageNum 从1开始的页码
     * @param pageSize 每页记录数，最大100条
     * @param moduleType 调用所属业务模块
     * @param actionType 实际执行的操作类型
     * @param targetCode 被调用目标的编码关键词
     * @param traceId 当前执行追踪标识
     * @param callId 同一次逻辑调用及重试共用的标识
     * @param projectId 可选的项目主键，提供时核对日志实际归属
     * @param projectCode 项目编码筛选
     * @param success 可选的成功状态筛选
     * @param startTime 查询起始时刻，含边界
     * @param endTime 查询结束时刻，含边界
     * @return 符合项目和调用条件的日志页
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public IPage<RuleRuntimeCallLog> pageList(int pageNum, int pageSize, String moduleType, String actionType,
                                              String targetCode, String traceId, String callId, Long projectId,
                                              String projectCode, Integer success, LocalDateTime startTime,
                                              LocalDateTime endTime) {
        return pageList(pageNum, pageSize, moduleType, actionType, targetCode, traceId, callId, projectId,
                projectCode, success, startTime, endTime, null);
    }

    /**
     * 在模块、操作及时间范围内检查当前、规则或根追踪号。模型格式仅限模型模块支持的类型。
     *
     * @param pageNum 从1开始的页码
     * @param pageSize 每页记录数，最大100条
     * @param moduleType 调用所属业务模块
     * @param actionType 实际执行的操作类型
     * @param targetCode 被调用目标的编码关键词
     * @param traceId 当前执行追踪标识
     * @param callId 同一次逻辑调用及重试共用的标识
     * @param projectId 可选的项目主键，提供时核对日志实际归属
     * @param projectCode 项目编码筛选
     * @param success 可选的成功状态筛选
     * @param startTime 查询起始时刻，含边界
     * @param endTime 查询结束时刻，含边界
     * @param modelFormat 可选的模型文件格式
     * @return 已按实际存储方式还原的调用日志页
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public IPage<RuleRuntimeCallLog> pageList(int pageNum, int pageSize, String moduleType, String actionType,
                                              String targetCode, String traceId, String callId, Long projectId,
                                              String projectCode, Integer success, LocalDateTime startTime,
                                              LocalDateTime endTime, String modelFormat) {
        LambdaQueryWrapper<RuleRuntimeCallLog> wrapper = new LambdaQueryWrapper<>();
        if (hasText(modelFormat)) {
            if (!"MODEL".equals(moduleType) || !java.util.Set.of("PMML","ONNX","PYTHON_PACKAGE").contains(modelFormat))
                throw new IllegalArgumentException("请选择有效的模型调用日志格式");
            wrapper.eq(RuleRuntimeCallLog::getModelFormat, modelFormat);
        }
        if (hasText(moduleType)) {
            wrapper.eq(RuleRuntimeCallLog::getModuleType, moduleType);
        }
        if (hasText(actionType)) {
            wrapper.eq(RuleRuntimeCallLog::getActionType, actionType);
        }
        if (hasText(targetCode)) {
            wrapper.like(RuleRuntimeCallLog::getTargetCode, targetCode);
        }
        if (hasText(traceId)) {
            wrapper.and(w -> w.eq(RuleRuntimeCallLog::getTraceId, traceId)
                    .or().eq(RuleRuntimeCallLog::getRuleTraceId, traceId)
                    .or().eq(RuleRuntimeCallLog::getRootTraceId, traceId));
        }
        if (hasText(callId)) {
            wrapper.eq(RuleRuntimeCallLog::getCallId, callId);
        }
        if (projectId != null) {
            wrapper.eq(RuleRuntimeCallLog::getProjectId, projectId);
        }
        if (hasText(projectCode)) {
            wrapper.eq(RuleRuntimeCallLog::getProjectCode, projectCode);
        }
        if (success != null) {
            wrapper.eq(RuleRuntimeCallLog::getSuccess, success);
        }
        if (startTime != null) {
            wrapper.ge(RuleRuntimeCallLog::getCreateTime, startTime);
        }
        if (endTime != null) {
            wrapper.le(RuleRuntimeCallLog::getCreateTime, endTime);
        }
        wrapper.orderByDesc(RuleRuntimeCallLog::getCreateTime,RuleRuntimeCallLog::getId);
        if (searchPages != null) return searchPages.calls(() -> baseMapper.selectSearchPage(new Page<>(pageNum,pageSize),wrapper));
        return page(new Page<>(pageNum, pageSize), wrapper);
    }

    /**
     * 读取调用审计明细，有搜索存储时按对应分页读取器还原内容。
     *
     * @param wrapper 带归属与操作条件的日志查询
     * @return 满足审计筛选的完整日志记录
     */
    private List<RuleRuntimeCallLog> auditLogs(LambdaQueryWrapper<RuleRuntimeCallLog> wrapper) {
        if (searchPages == null) return list(wrapper);
        return searchPages.calls(() -> baseMapper.selectSearchPage(new Page<>(1,-1,false),wrapper)).getRecords();
    }

    /**
     * 按日志主键读取单次调用，复用与列表一致的内容恢复方式。
     *
     * @param id 调用日志的记录主键
     * @return 可访问的日志，未命中时为空
     */
    @Override
    public RuleRuntimeCallLog getById(Serializable id) {
        if (searchPages == null) return super.getById(id);
        var logs = auditLogs(new LambdaQueryWrapper<RuleRuntimeCallLog>().eq(RuleRuntimeCallLog::getId,id));
        return logs.isEmpty() ? null : logs.get(0);
    }

    /**
     * 返回一次调用的原始报文和稳定关联键，供业务分析按日志主键取数。
     *
     * @param id 调用日志的记录主键
     * @return 带字段赋值追踪的报文映射
     */
    public Map<String, Object> payload(Long id) {
        return payload(id, null);
    }

    /**
     * 在返回报文前核对指定的项目归属，归属不符时隐藏记录。
     *
     * @param id 调用日志的记录主键
     * @param projectId 可选的项目主键，提供时核对日志实际归属
     * @return 调用详情，无记录或超出指定项目时为空映射
     */
    public Map<String, Object> payload(Long id, Long projectId) {
        RuleRuntimeCallLog log = id == null ? null : getById(id);
        if (projectId != null && (log == null || !projectId.equals(log.getProjectId()))) {
            return Collections.emptyMap();
        }
        return payloadWithAssignments(log);
    }

    /**
     * 按逻辑外数调用定位报文，同一调用的重试共用标识，优先使用正式汇总。
     *
     * @param callId 同一次逻辑调用及重试共用的标识
     * @return 正式调用的汇总或可用尝试报文
     */
    public Map<String, Object> payloadByCallId(String callId) {
        return payloadByCallId(callId, null);
    }

    /**
     * 读取指定项目下的正式外数报文，排除管理端独立试运行。
     *
     * @param callId 同一次逻辑调用及重试共用的标识
     * @param projectId 可选的项目主键，提供时核对日志实际归属
     * @return 对应逻辑调用的报文，未找到时为空映射
     */
    public Map<String, Object> payloadByCallId(String callId, Long projectId) {
        return payloadByCallId(callId, projectId, false);
    }

    /**
     * 供控制台同时审阅正式调用和独立试运行，业务令牌仍使用正式范围入口。
     *
     * @param callId 同一次逻辑调用及重试共用的标识
     * @param projectId 可选的项目主键，提供时核对日志实际归属
     * @return 含试运行候选的可见调用报文
     */
    public Map<String, Object> managementPayloadByCallId(String callId, Long projectId) {
        return payloadByCallId(callId, projectId, true);
    }

    /**
     * 优先使用调用汇总或工作流步骤，缺失时选择最近的尝试记录。
     *
     * @param callId 同一次逻辑调用及重试共用的标识
     * @param projectId 可选的项目主键，提供时核对日志实际归属
     * @param includeTrial 是否允许选择草稿试运行及其重试
     * @return 合并赋值步骤后的报文
     */
    private Map<String, Object> payloadByCallId(String callId, Long projectId, boolean includeTrial) {
        if (!hasText(callId)) return Collections.emptyMap();
        List<RuleRuntimeCallLog> logs = payloadLogsByCallId(callId, projectId, includeTrial
                ? new String[]{"API_INVOKE", "API_WORKFLOW_STEP", "API_DRAFT_INVOKE"} : new String[]{"API_INVOKE", "API_WORKFLOW_STEP"});
        if (logs.isEmpty()) {
            logs = payloadLogsByCallId(callId, projectId, includeTrial
                    ? new String[]{"API_ATTEMPT", "API_DRAFT_ATTEMPT"} : new String[]{"API_ATTEMPT"});
        }
        return payloadWithAssignments(logs.isEmpty() ? null : logs.get(0));
    }

    /**
     * 在接口汇总原有追踪后附加同项目、同一调用的字段赋值记录。
     *
     * @param log 本次来源调用的日志记录
     * @return 包含接口调用及赋值阶段的报文
     */
    private Map<String, Object> payloadWithAssignments(RuleRuntimeCallLog log) {
        Map<String, Object> result = payload(log);
        if (log == null || !"API_INVOKE".equals(log.getActionType()) || !hasText(log.getCallId())) return result;
        LambdaQueryWrapper<RuleRuntimeCallLog> query = new LambdaQueryWrapper<RuleRuntimeCallLog>()
                .eq(RuleRuntimeCallLog::getCallId, log.getCallId())
                .eq(RuleRuntimeCallLog::getModuleType, "DATASOURCE")
                .eq(RuleRuntimeCallLog::getActionType, "API_ASSIGNMENT")
                .orderByAsc(RuleRuntimeCallLog::getCreateTime).orderByAsc(RuleRuntimeCallLog::getId);
        if (log.getProjectId() == null) query.isNull(RuleRuntimeCallLog::getProjectId);
        else query.eq(RuleRuntimeCallLog::getProjectId, log.getProjectId());
        List<Map<String, Object>> steps = traceSteps(result);
        mergeAssignmentSteps(steps, auditLogs(query));
        result.put("traceSteps", steps);
        return result;
    }

    /**
     * 按允许的动作类型选取同一次外数调用最近一条日志。
     *
     * @param callId 同一次逻辑调用及重试共用的标识
     * @param projectId 可选的项目主键，提供时核对日志实际归属
     * @param actionTypes 当前阶段允许查看的日志动作
     * @return 至多包含一条记录的列表
     */
    private List<RuleRuntimeCallLog> payloadLogsByCallId(String callId, Long projectId, String... actionTypes) {
        LambdaQueryWrapper<RuleRuntimeCallLog> wrapper = new LambdaQueryWrapper<RuleRuntimeCallLog>()
                .eq(RuleRuntimeCallLog::getCallId, callId)
                .eq(RuleRuntimeCallLog::getModuleType, "DATASOURCE")
                .in(RuleRuntimeCallLog::getActionType, (Object[]) actionTypes)
                .orderByDesc(RuleRuntimeCallLog::getCreateTime)
                .orderByDesc(RuleRuntimeCallLog::getId)
                .last("LIMIT 1");
        if (projectId != null) {
            wrapper.eq(RuleRuntimeCallLog::getProjectId, projectId);
        }
        return auditLogs(wrapper);
    }

    /**
     * 按根追踪一次取回该次执行的全部外数逻辑调用报文。
     *
     * @param rootTraceId 根执行追踪标识
     * @return 按执行时间排列的外数报文
     */
    public List<Map<String, Object>> payloadsByRootTraceId(String rootTraceId) {
        return payloadsByRootTraceId(rootTraceId, null);
    }

    /**
     * 取同一根执行下回溯所需的来源日志，调用方据此装载离线结果，排除独立试运行。
     *
     * @param rootTraceId 根执行追踪标识
     * @param projectId 可选的项目主键，提供时核对日志实际归属
     * @return 外数、数据库、名单、文件与模型等来源日志
     */
    public List<RuleRuntimeCallLog> sourceLogsByRootTraceId(String rootTraceId, Long projectId) {
        if (!hasText(rootTraceId)) return Collections.emptyList();
        LambdaQueryWrapper<RuleRuntimeCallLog> wrapper = new LambdaQueryWrapper<RuleRuntimeCallLog>()
                .and(w -> w.eq(RuleRuntimeCallLog::getRootTraceId, rootTraceId)
                        .or().eq(RuleRuntimeCallLog::getRuleTraceId, rootTraceId)
                        .or().eq(RuleRuntimeCallLog::getTraceId, rootTraceId))
                .in(RuleRuntimeCallLog::getActionType,
                        "API_INVOKE", "API_ASSIGNMENT", "DB_VARIABLE_QUERY",
                        "LIST_VARIABLE_MATCH", "SFTP_VARIABLE_READ", "SFTP_QUERY",
                        "MODEL_EXECUTE")
                .orderByAsc(RuleRuntimeCallLog::getCreateTime)
                .orderByAsc(RuleRuntimeCallLog::getId);
        if (projectId != null) wrapper.eq(RuleRuntimeCallLog::getProjectId, projectId);
        return auditLogs(wrapper);
    }

    /**
     * 关联根追踪下的接口、工作流和草稿调用，按实际项目与调用标识合并赋值步骤。
     *
     * @param rootTraceId 根执行追踪标识
     * @param projectId 可选的项目主键，提供时核对日志实际归属
     * @return 完整逻辑调用报文列表，追踪号无效时为空列表
     */
    public List<Map<String, Object>> payloadsByRootTraceId(String rootTraceId, Long projectId) {
        if (!hasText(rootTraceId)) return Collections.emptyList();
        LambdaQueryWrapper<RuleRuntimeCallLog> wrapper = new LambdaQueryWrapper<RuleRuntimeCallLog>()
                .and(w -> w.eq(RuleRuntimeCallLog::getRootTraceId, rootTraceId)
                        .or().eq(RuleRuntimeCallLog::getRuleTraceId, rootTraceId)
                        .or().eq(RuleRuntimeCallLog::getTraceId, rootTraceId))
                .eq(RuleRuntimeCallLog::getModuleType, "DATASOURCE")
                .in(RuleRuntimeCallLog::getActionType, "API_INVOKE", "API_WORKFLOW_STEP", "API_DRAFT_INVOKE")
                .orderByAsc(RuleRuntimeCallLog::getCreateTime)
                .orderByAsc(RuleRuntimeCallLog::getId);
        if (projectId != null) {
            wrapper.eq(RuleRuntimeCallLog::getProjectId, projectId);
        }
        List<RuleRuntimeCallLog> summaries = auditLogs(wrapper);
        List<String> callIds = summaries.stream().filter(log -> "API_INVOKE".equals(log.getActionType())).map(RuleRuntimeCallLog::getCallId)
                .filter(this::hasText).distinct().toList();
        Map<String, List<RuleRuntimeCallLog>> assignmentsByCallId = new LinkedHashMap<>();
        if (!callIds.isEmpty()) {
            LambdaQueryWrapper<RuleRuntimeCallLog> assignmentWrapper = new LambdaQueryWrapper<RuleRuntimeCallLog>()
                    .in(RuleRuntimeCallLog::getCallId, callIds)
                    .eq(RuleRuntimeCallLog::getModuleType, "DATASOURCE")
                    .eq(RuleRuntimeCallLog::getActionType, "API_ASSIGNMENT")
                    .orderByAsc(RuleRuntimeCallLog::getCreateTime)
                    .orderByAsc(RuleRuntimeCallLog::getId);
            if (projectId != null) assignmentWrapper.eq(RuleRuntimeCallLog::getProjectId, projectId);
            for (RuleRuntimeCallLog assignment : auditLogs(assignmentWrapper)) {
                assignmentsByCallId.computeIfAbsent(assignment.getCallId(), ignored -> new ArrayList<>())
                        .add(assignment);
            }
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (RuleRuntimeCallLog log : summaries) {
            Map<String, Object> item = payload(log);
            List<Map<String, Object>> steps = traceSteps(item);
            List<RuleRuntimeCallLog> assignments = assignmentsByCallId.getOrDefault(log.getCallId(), List.of())
                    .stream().filter(assignment -> java.util.Objects.equals(log.getProjectId(), assignment.getProjectId()))
                    .toList();
            mergeAssignmentSteps(steps, assignments);
            item.put("traceSteps", steps);
            if (!item.isEmpty()) result.add(item);
        }
        return result;
    }

    /**
     * 为合并赋值记录构造可追加的步骤集合。
     *
     * @param payload 从调用记录提取的报文
     * @return 按原顺序保留的追踪步骤
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> traceSteps(Map<String, Object> payload) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (payload == null) return result;
        Object existing = payload.get("traceSteps");
        if (existing instanceof List) {
            for (Object step : (List<?>) existing) {
                if (step instanceof Map) result.add(new LinkedHashMap<>((Map<String, Object>) step));
            }
        }
        return result;
    }

    /**
     * 依次解析关联赋值记录并追加到已收集的追踪步骤。
     *
     * @param target 接收赋值明细的步骤列表
     * @param assignments 当前调用的赋值日志
     */
    @SuppressWarnings("unchecked")
    private void mergeAssignmentSteps(List<Map<String, Object>> target, List<RuleRuntimeCallLog> assignments) {
        if (target == null || assignments == null) return;
        for (RuleRuntimeCallLog assignment : assignments) {
            Object parsed = parseTraceSteps(assignment.getTraceSteps());
            if (!(parsed instanceof List)) continue;
            for (Object step : (List<?>) parsed) {
                if (!(step instanceof Map)) continue;
                Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) step);
                copy.put("sequence", target.size() + 1);
                target.add(copy);
            }
        }
    }

    /**
     * 将单条日志投影成业务分析需要的报文、归属和诊断。
     *
     * @param log 本次来源调用的日志记录
     * @return 含稳定关联键的调用详情，无记录时为空映射
     */
    private Map<String, Object> payload(RuleRuntimeCallLog log) {
        if (log == null) return Collections.emptyMap();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", log.getId());
        result.put("callId", log.getCallId());
        result.put("traceId", log.getTraceId());
        result.put("rootTraceId", log.getRootTraceId());
        result.put("ruleTraceId", log.getRuleTraceId());
        result.put("requestId", log.getRequestId());
        result.put("targetRefId", log.getTargetRefId());
        result.put("targetCode", log.getTargetCode());
        result.put("modelVersion", log.getModelVersion());
        result.put("modelDigest", log.getModelDigest());
        result.put("configurationDigest", log.getConfigurationDigest());
        result.put("configuredProvider", log.getConfiguredProvider());
        result.put("effectiveProvider", log.getEffectiveProvider());
        result.put("executionStatus", log.getExecutionStatus());
        result.put("requestMethod", log.getRequestMethod());
        result.put("requestUrl", log.getRequestUrl());
        result.put("requestBody", log.getRawRequestBody() == null
                ? log.getRequestBody() : log.getRawRequestBody());
        result.put("originalRequestBody", log.getOriginalRequestBody());
        result.put("traceSteps", parseTraceSteps(log.getTraceSteps()));
        result.put("rawRequestMetadata", parseMetadata(log.getRawRequestMetadata()));
        result.put("responseStatus", log.getResponseStatus());
        result.put("responseBody", log.getRawResponseBody() == null
                ? log.getResponseBody() : log.getRawResponseBody());
        result.put("originalResponseBody", log.getOriginalResponseBody());
        result.put("rawResponseMetadata", parseMetadata(log.getRawResponseMetadata()));
        result.put("rawRequestAvailable", log.getRawRequestBody() != null);
        result.put("rawResponseAvailable", log.getRawResponseBody() != null);
        result.put("originalRequestAvailable", log.getOriginalRequestBody() != null);
        result.put("originalResponseAvailable", log.getOriginalResponseBody() != null);
        result.put("rawPayloadAvailable", log.getRawRequestBody() != null || log.getRawResponseBody() != null);
        result.put("success", log.getSuccess());
        result.put("providerRequest", log.getProviderRequest());
        result.put("attemptNo", log.getAttemptNo());
        result.put("createTime", log.getCreateTime());
        return result;
    }

    /**
     * 兼容未保存或无法解析的步骤内容，格式错误时保留显式状态。
     *
     * @param value 保存的追踪步骤JSON
     * @return 步骤列表或表示解析失败的状态项
     */
    private Object parseTraceSteps(String value) {
        if (value == null || value.isBlank()) return Collections.emptyList();
        try {
            Object parsed = JSON.parse(value);
            return parsed instanceof List ? parsed : Collections.emptyList();
        } catch (RuntimeException ignored) {
            return Collections.singletonList(Collections.singletonMap("status", "TRACE_STEPS_INVALID"));
        }
    }

    /**
     * 提取调用附带的元数据，非法 JSON 以状态标记替代。
     *
     * @param value 元数据文本
     * @return 原有元数据、空映射或格式异常标志
     */
    private Object parseMetadata(String value) {
        if (value == null || value.isBlank()) return Collections.emptyMap();
        try {
            return JSON.parseObject(value);
        } catch (RuntimeException ignored) {
            return Collections.singletonMap("status", "METADATA_INVALID");
        }
    }

    /**
     * 应用日志内容策略后写入。正式历史外数结果和搜索投递记录必须先持久化，普通诊断可交由异步写入器处理。
     *
     * @param log 本次来源调用的日志记录
     */
    public void safeSave(RuleRuntimeCallLog log) {
        if (log == null) {
            return;
        }
        ServiceTrace.call(log);
        if (contentPolicy != null) contentPolicy.apply(log);
        if (log.getRootTraceId() != null && "API_INVOKE".equals(log.getActionType()) && log.getHistoryFields() != null) {
            try {
                if (!save(log)) throw new IllegalStateException("insert returned false");
            } catch (RuntimeException failure) {
                throw new HistoryLogWriteException("外数历史结果日志写入失败，不能将本次进件作为完整统计事实", failure);
            }
            return;
        }
        if (searchPages != null) {
            // The inserted row is the durable ES delivery entry. An accepted diagnostic event can
            // be reclaimed by another node even if the process exits before its first bulk request.
            if (!save(log)) throw new IllegalStateException("调用日志投递记录未写入");
            return;
        }
        if (asyncWriter != null) {
            asyncWriter.offer(log);
            return;
        }
        try {
            save(log);
        } catch (Exception ignored) {
            // 业务调用不能因为诊断日志写入失败而失败。
        }
    }

    /** 表示历史统计所需的外数结果未能保存，本次进件不能作为完整统计事实。 */
    public static final class HistoryLogWriteException extends IllegalStateException {
        /**
         * 保存导致历史数据不完整的原始写入错误。
         *
         * @param message 面向调用方的问题说明
         * @param cause 底层持久化异常
         */
        public HistoryLogWriteException(String message, Throwable cause) { super(message, cause); }
    }

    /**
     * 按项目、接口和时段查询外数调用，统计供应商请求与缓存使用情况。
     *
     * @param projectId 可选的项目主键，提供时核对日志实际归属
     * @param targetRefId 可选的外数接口主键
     * @param startTime 查询起始时刻，含边界
     * @param endTime 查询结束时刻，含边界
     * @return 汇总及按目标拆分的调用指标
     */
    public Map<String, Object> externalApiStats(Long projectId, Long targetRefId,
                                                LocalDateTime startTime, LocalDateTime endTime) {
        return externalApiStats(projectId, targetRefId, startTime, endTime, null);
    }

    /**
     * 按项目、接口、时段及稳定账户归属汇总外数调用。
     *
     * @param projectId 可选的项目主键
     * @param targetRefId 可选的外数接口主键
     * @param startTime 查询起始时刻
     * @param endTime 查询结束时刻
     * @param actorUserId 可选的控制台账户主键
     * @return 汇总及按目标拆分的调用指标
     */
    public Map<String, Object> externalApiStats(Long projectId, Long targetRefId,
                                                LocalDateTime startTime, LocalDateTime endTime,
                                                Long actorUserId) {
        LambdaQueryWrapper<RuleRuntimeCallLog> wrapper = new LambdaQueryWrapper<RuleRuntimeCallLog>()
                .eq(RuleRuntimeCallLog::getModuleType, "DATASOURCE")
                .eq(RuleRuntimeCallLog::getActionType, "API_INVOKE");
        if (actorUserId != null) {
            wrapper.eq(RuleRuntimeCallLog::getActorUserId, actorUserId);
        }
        if (projectId != null) {
            wrapper.eq(RuleRuntimeCallLog::getProjectId, projectId);
        }
        if (targetRefId != null) {
            wrapper.eq(RuleRuntimeCallLog::getTargetRefId, targetRefId);
        }
        if (startTime != null) {
            wrapper.ge(RuleRuntimeCallLog::getCreateTime, startTime);
        }
        if (endTime != null) {
            wrapper.le(RuleRuntimeCallLog::getCreateTime, endTime);
        }
        wrapper.select(RuleRuntimeCallLog::getTargetRefId,RuleRuntimeCallLog::getTargetCode,RuleRuntimeCallLog::getTargetName,
                RuleRuntimeCallLog::getCacheStatus,RuleRuntimeCallLog::getProviderRequest,RuleRuntimeCallLog::getRequestSuccess,
                RuleRuntimeCallLog::getFound,RuleRuntimeCallLog::getCostTimeMs);
        wrapper.orderByAsc(RuleRuntimeCallLog::getTargetRefId)
                .orderByAsc(RuleRuntimeCallLog::getCreateTime);
        return buildExternalApiStats(list(wrapper));
    }

    /**
     * 从相同日志集合计算总体与各目标的调用质量和延迟。
     *
     * @param logs 待聚合的外数调用日志
     * @return 总览和按目标排列的指标列表
     */
    Map<String, Object> buildExternalApiStats(List<RuleRuntimeCallLog> logs) {
        List<RuleRuntimeCallLog> safeLogs = logs == null ? Collections.emptyList() : logs;
        StatsAccumulator overview = new StatsAccumulator();
        Map<String, StatsAccumulator> grouped = new LinkedHashMap<>();
        for (RuleRuntimeCallLog log : safeLogs) {
            if (log == null) continue;
            overview.add(log);
            String key = log.getTargetRefId() == null
                    ? "CODE:" + String.valueOf(log.getTargetCode()) : "ID:" + log.getTargetRefId();
            grouped.computeIfAbsent(key, ignored -> new StatsAccumulator()).add(log);
        }
        List<Map<String, Object>> providers = new ArrayList<>();
        for (StatsAccumulator value : grouped.values()) {
            providers.add(value.toMap(true));
        }
        providers.sort(Comparator.comparing(item -> String.valueOf(item.get("targetCode")),
                Comparator.nullsLast(String::compareTo)));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("overview", overview.toMap(false));
        result.put("providers", providers);
        return result;
    }

    /**
     * 写入请求和响应时保留已有字符串，其他对象交给安全日志序列化器。
     *
     * @param value 待记录的报文对象
     * @return 可写入日志的文本
     */
    public String toJson(Object value) {
        if (value instanceof String) return (String) value;
        return SafeLogJson.toJsonSafely(value);
    }


    /**
     * 生成查询条件或关联键前排除空白文本。
     *
     * @param value 待检查的日志字段
     * @return 是否包含实际内容
     */
    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /** 累计一组调用中的缓存结果和真实供应商请求，区分调用次数与实际对外请求次数。 */
    private static class StatsAccumulator {
        private Long targetRefId;
        private String targetCode;
        private String targetName;
        private long totalInvocations;
        private long queryCount;
        private long requestSuccessCount;
        private long foundCount;
        private long cacheHitCount;
        private long cacheMissCount;
        private long cacheKeyIncompleteCount;
        private long costTimeTotal;
        private final List<Long> queryCosts = new ArrayList<>();

        /**
         * 累加一次逻辑调用，仅供应商请求参与请求成功、查得和耗时统计。
         *
         * @param log 本次来源调用的日志记录
         */
        private void add(RuleRuntimeCallLog log) {
            if (targetRefId == null) targetRefId = log.getTargetRefId();
            if (targetCode == null) targetCode = log.getTargetCode();
            if (targetName == null) targetName = log.getTargetName();
            totalInvocations++;
            if ("HIT".equals(log.getCacheStatus())) cacheHitCount++;
            if ("MISS".equals(log.getCacheStatus())) cacheMissCount++;
            if ("CACHE_KEY_INCOMPLETE".equals(log.getCacheStatus())) cacheKeyIncompleteCount++;
            if (!Integer.valueOf(1).equals(log.getProviderRequest())) return;
            queryCount++;
            if (Integer.valueOf(1).equals(log.getRequestSuccess())) requestSuccessCount++;
            if (Integer.valueOf(1).equals(log.getFound())) foundCount++;
            if (log.getCostTimeMs() != null) {
                long cost = Math.max(log.getCostTimeMs(), 0L);
                queryCosts.add(cost);
                costTimeTotal += cost;
            }
        }

        /**
         * 输出命中率、请求成功率、查得率及延迟分位数，按需附加接口身份。
         *
         * @param includeTarget 是否输出目标主键和展示信息
         * @return 该组调用的统计指标映射
         */
        private Map<String, Object> toMap(boolean includeTarget) {
            Map<String, Object> result = new LinkedHashMap<>();
            if (includeTarget) {
                result.put("targetRefId", targetRefId);
                result.put("targetCode", targetCode);
                result.put("targetName", targetName);
            }
            result.put("totalInvocations", totalInvocations);
            result.put("queryCount", queryCount);
            result.put("requestSuccessCount", requestSuccessCount);
            result.put("foundCount", foundCount);
            result.put("cacheHitCount", cacheHitCount);
            result.put("cacheMissCount", cacheMissCount);
            result.put("cacheKeyIncompleteCount", cacheKeyIncompleteCount);
            result.put("cacheHitRate", rate(cacheHitCount, cacheHitCount + cacheMissCount));
            result.put("requestSuccessRate", rate(requestSuccessCount, queryCount));
            result.put("failureRate", queryCount == 0 ? 0D : 1D - rate(requestSuccessCount, queryCount));
            result.put("foundRate", rate(foundCount, queryCount));
            result.put("avgCostTimeMs", queryCosts.isEmpty() ? 0D : (double) costTimeTotal / queryCosts.size());
            result.put("p95CostTimeMs", percentile(queryCosts, 0.95D));
            result.put("p99CostTimeMs", percentile(queryCosts, 0.99D));
            return result;
        }

        /**
         * 统一计算比率，未发生有效请求时避免除零。
         *
         * @param numerator 命中或成功次数
         * @param denominator 对应口径的总次数
         * @return 分子除以分母的比值，分母非正时为零
         */
        private double rate(long numerator, long denominator) {
            return denominator <= 0 ? 0D : (double) numerator / denominator;
        }

        /**
         * 对耗时副本排序后按向上取整的秩提取分位，保留原样本顺序。
         *
         * @param values 非负耗时样本列表
         * @param percentile 目标分位比例
         * @return 选中分位的毫秒值，无样本时为零
         */
        private long percentile(List<Long> values, double percentile) {
            if (values.isEmpty()) return 0L;
            List<Long> sorted = new ArrayList<>(values);
            Collections.sort(sorted);
            int index = Math.max(0, (int) Math.ceil(percentile * sorted.size()) - 1);
            return sorted.get(index);
        }
    }
}
