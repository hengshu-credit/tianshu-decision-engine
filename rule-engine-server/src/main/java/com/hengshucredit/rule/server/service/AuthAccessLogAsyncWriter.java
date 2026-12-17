package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.RuleAuthAccessLog;
import com.hengshucredit.rule.server.mapper.RuleAuthAccessLogMapper;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.List;

/** 异步写入鉴权访问记录，保留调用时的身份和请求信息。 */
@Component
public class AuthAccessLogAsyncWriter {
    private final SqlSessionFactory sqlSessionFactory;
    private final BoundedAsyncLogWriter<RuleAuthAccessLog> writer;

    /**
     * 初始化鉴权访问日志异步写入器所需的协作组件。
     *
     * @param properties 当前环境的配置项
     * @param sqlSessionFactory SQL会话工厂
     */
    public AuthAccessLogAsyncWriter(ExternalCallProperties properties, SqlSessionFactory sqlSessionFactory) {
        this.sqlSessionFactory = sqlSessionFactory;
        this.writer = new BoundedAsyncLogWriter<>(properties.getAsyncLogQueueCapacity(),
                properties.getAsyncLogBatchSize(), properties.getAsyncLogFlushMillis(),
                properties.getAsyncLogShutdownWaitMillis(), "auth-access-log-writer",
                this::copy, this::writeBatch);
    }

    /** 启动鉴权访问日志异步写入器。 */
    @PostConstruct
    public void start() { writer.start(); }

    /**
     * 向异步队列提交鉴权访问日志。调用入口见 {@code ProjectAuthService.recordAccess}。
     *
     * @param log 本次操作的日志记录
     * @return 本次操作是否成功
     */
    public boolean offer(RuleAuthAccessLog log) { return writer.offer(copy(log)); }

    /**
     * 批量写入待持久化的访问记录。
     *
     * @param batch 批次
     */
    private void writeBatch(List<RuleAuthAccessLog> batch) {
        try (SqlSession session = sqlSessionFactory.openSession(ExecutorType.BATCH, false)) {
            RuleAuthAccessLogMapper mapper = session.getMapper(RuleAuthAccessLogMapper.class);
            for (RuleAuthAccessLog log : batch) mapper.insert(log);
            session.flushStatements();
            session.commit();
        }
    }

    /**
     * 在进入异步线程前复制当前请求的访问信息。供 {@code offer} 使用。
     *
     * @param source 规则鉴权访问日志
     * @return 规则鉴权访问日志，无可用值时返回 null
     */
    private RuleAuthAccessLog copy(RuleAuthAccessLog source) {
        if (source == null) return null;
        RuleAuthAccessLog target = new RuleAuthAccessLog();
        target.setProjectId(source.getProjectId());
        target.setProjectCode(source.getProjectCode());
        target.setAuthId(source.getAuthId());
        target.setAuthCode(source.getAuthCode());
        target.setAuthType(source.getAuthType());
        target.setTokenId(source.getTokenId());
        target.setTokenCode(source.getTokenCode());
        target.setAuthPhase(source.getAuthPhase());
        target.setRequestMethod(source.getRequestMethod());
        target.setRequestUri(source.getRequestUri());
        target.setRequestId(source.getRequestId());
        target.setClientIp(source.getClientIp());
        target.setSuccess(source.getSuccess());
        target.setFailureReason(source.getFailureReason());
        target.setCreateTime(source.getCreateTime());
        return target;
    }

    /** 关闭鉴权访问日志异步写入器，释放运行期间持有的资源。 */
    @PreDestroy
    public void close() { writer.close(); }
}
