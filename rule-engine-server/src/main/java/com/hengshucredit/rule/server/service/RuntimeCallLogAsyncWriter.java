package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;
import com.hengshucredit.rule.server.mapper.RuleRuntimeCallLogMapper;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.List;

/** 将资源调用明细提交到异步写入流程，减少业务线程等待存储的时间。 */
@Component
public class RuntimeCallLogAsyncWriter {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hengshucredit.rule.server.security.ConsoleRecordOwnership recordOwnership;

    private final SqlSessionFactory sqlSessionFactory;
    private final BoundedAsyncLogWriter<RuleRuntimeCallLog> writer;

    /**
     * 初始化资源调用日志异步写入器所需的协作组件。
     *
     * @param properties 当前环境的配置项
     * @param sqlSessionFactory SQL会话工厂
     */
    public RuntimeCallLogAsyncWriter(ExternalCallProperties properties, SqlSessionFactory sqlSessionFactory) {
        this.sqlSessionFactory = sqlSessionFactory;
        this.writer = new BoundedAsyncLogWriter<>(properties.getAsyncLogQueueCapacity(),
                properties.getAsyncLogBatchSize(), properties.getAsyncLogFlushMillis(),
                properties.getAsyncLogShutdownWaitMillis(), "runtime-call-log-writer",
                this::metadataOnly, this::writeBatch);
    }

    /** 启动资源调用日志异步写入器。 */
    @PostConstruct
    public void start() {
        writer.start();
    }

    /**
     * 提交一条后台写入的模块调用日志。调用入口见 {@code RuleRuntimeCallLogService.safeSave}。
     *
     * @param log 模块调用日志
     * @return 本次操作是否成功
     */
    public boolean offer(RuleRuntimeCallLog log) {
        if (recordOwnership != null) recordOwnership.capture(log);
        return writer.offer(copy(log));
    }

    /**
     * 读取丢弃的报文。
     *
     * @return 丢弃的报文
     */
    public long getDroppedBodies() { return writer.getDroppedBodies(); }
    /**
     * 读取丢弃的日志。
     *
     * @return 丢弃的日志
     */
    public long getDroppedLogs() { return writer.getDroppedLogs(); }
    /**
     * 查看异步调用日志队列的积压状态。
     *
     * @return 当前结果
     */
    public java.util.Map<String, Object> snapshot() {
        java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("detailQueue", writer.detailSize());
        result.put("metadataQueue", writer.metadataSize());
        result.put("retryQueue", 0);
        result.put("droppedBodies", writer.getDroppedBodies());
        result.put("droppedLogs", writer.getDroppedLogs());
        return result;
    }

    /**
     * 批量写入模块调用明细。
     *
     * @param batch 批次
     */
    private void writeBatch(List<RuleRuntimeCallLog> batch) {
        try (SqlSession session = sqlSessionFactory.openSession(ExecutorType.BATCH, false)) {
            RuleRuntimeCallLogMapper mapper = session.getMapper(RuleRuntimeCallLogMapper.class);
            for (RuleRuntimeCallLog log : batch) mapper.insert(log);
            session.flushStatements();
            session.commit();
        }
    }

    /**
     * 仅保留可以定位本次调用的元数据。
     *
     * @param source 模块调用日志
     * @return 资源调用日志详情
     */
    private RuleRuntimeCallLog metadataOnly(RuleRuntimeCallLog source) {
        RuleRuntimeCallLog copy = copy(source);
        copy.setRequestHeaders(null);
        copy.setRequestParams(null);
        copy.setRequestBody(null);
        copy.setResponseBody(null);
        return copy;
    }

    /**
     * 复制日志数据，避免异步写入时读到后续修改。供 {@code offer} 使用。
     *
     * @param source 模块调用日志
     * @return 资源调用日志详情，无可用值时返回 null
     */
    private RuleRuntimeCallLog copy(RuleRuntimeCallLog source) {
        if (source == null) return null;
        RuleRuntimeCallLog target = new RuleRuntimeCallLog();
        target.setActorUserId(source.getActorUserId());
        target.setTraceId(source.getTraceId());
        target.setCallId(source.getCallId());
        target.setRuleTraceId(source.getRuleTraceId());
        target.setRootTraceId(source.getRootTraceId());
        target.setHistoryFields(source.getHistoryFields());
        target.setModuleType(source.getModuleType());
        target.setActionType(source.getActionType());
        target.setProjectId(source.getProjectId());
        target.setProjectCode(source.getProjectCode());
        target.setDatasourceId(source.getDatasourceId());
        target.setRequestId(source.getRequestId());
        target.setTargetRefId(source.getTargetRefId());
        target.setTargetCode(source.getTargetCode());
        target.setTargetName(source.getTargetName());
        target.setModelVersion(source.getModelVersion());
        target.setModelDigest(source.getModelDigest());
        target.setModelFormat(source.getModelFormat());
        target.setModelExecutionDigest(source.getModelExecutionDigest());
        target.setModelEnvDigest(source.getModelEnvDigest());
        target.setConfigurationDigest(source.getConfigurationDigest());
        target.setConfiguredProvider(source.getConfiguredProvider());
        target.setEffectiveProvider(source.getEffectiveProvider());
        target.setExecutionStatus(source.getExecutionStatus());
        target.setSuccess(source.getSuccess());
        target.setRequestSuccess(source.getRequestSuccess());
        target.setFound(source.getFound());
        target.setProviderRequest(source.getProviderRequest());
        target.setCacheStatus(source.getCacheStatus());
        target.setCacheKey(source.getCacheKey());
        target.setAttemptNo(source.getAttemptNo());
        target.setCircuitState(source.getCircuitState());
        target.setTokenCacheStatus(source.getTokenCacheStatus());
        target.setRequestMethod(source.getRequestMethod());
        target.setRequestUrl(source.getRequestUrl());
        target.setRequestHeaders(source.getRequestHeaders());
        target.setRequestParams(source.getRequestParams());
        target.setRequestBody(source.getRequestBody());
        target.setRawRequestBody(source.getRawRequestBody());
        target.setRawRequestMetadata(source.getRawRequestMetadata());
        target.setOriginalRequestBody(source.getOriginalRequestBody());
        target.setTraceSteps(source.getTraceSteps());
        target.setResponseStatus(source.getResponseStatus());
        target.setResponseBody(source.getResponseBody());
        target.setRawResponseBody(source.getRawResponseBody());
        target.setRawResponseMetadata(source.getRawResponseMetadata());
        target.setOriginalResponseBody(source.getOriginalResponseBody());
        target.setErrorType(source.getErrorType());
        target.setErrorMessage(source.getErrorMessage());
        target.setCostTimeMs(source.getCostTimeMs());
        target.setCreateTime(source.getCreateTime());
        return target;
    }

    /** 关闭资源调用日志异步写入器，释放运行期间持有的资源。 */
    @PreDestroy
    public void close() {
        writer.close();
    }
}
