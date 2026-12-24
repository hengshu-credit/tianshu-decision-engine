package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.server.search.ElasticLogClient.Ref;
import com.hengshucredit.rule.server.search.LogSearchPages;
import java.io.Serializable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.annotation.Isolation;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import com.hengshucredit.rule.model.entity.RuleDefinitionVersion;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.server.mapper.RuleExecutionLogMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionVersionMapper;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.annotation.Resource;
import com.hengshucredit.rule.server.derived.HistoryFieldIndex;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Collection;

/** 管理分区中的规则执行记录，以根追踪号串行处理同一次执行的尝试，查询可按逻辑记录读取摘要、详情或规则集统计。 */
@Service
public class RuleExecutionLogService extends ServiceImpl<RuleExecutionLogMapper, RuleExecutionLog> {

    @Resource
    private ProjectFilterService projectFilterService;
    @Resource
    private RulePublishedMapper publishedMapper;
    @Resource
    private RuleDefinitionVersionMapper definitionVersionMapper;
    @Resource
    private RuleSetStatisticsStore statisticsStore;
    @Resource private HistoryFieldIndex historyIndex;
    @Autowired(required = false)
    private LogSearchPages searchPages;
    @Value("${rule-engine.search.enabled:false}") private boolean deferStatistics;

    /**
     * 在客户端未完整上报执行身份时核对真实发布记录，补充版本、修订及制品归属。
     *
     * @param log 本次规则执行日志
     * @param authenticatedProjectCode 通过项目凭据确认的项目编码
     */
    public void applyPublishedAttribution(RuleExecutionLog log, String authenticatedProjectCode) {
        if (log == null || !hasText(log.getRuleCode())) return;
        if (log.getRevisionId() != null && hasText(log.getArtifactDigest())) return;
        RulePublished published = findPublished(log.getRuleCode(), authenticatedProjectCode);
        if (published == null) return;
        log.setRuleVersion(published.getVersion());
        log.setRevisionId(published.getRevisionId());
        log.setArtifactDigest(published.getArtifactDigest());
    }

    /**
     * 不分区的 trace 身份行负责并发互斥，日志仍保留在原 create_time 分区中。已存在的历史重复记录不删除；首次使用时绑定最高尝试的代表行。
     *
     * @param log 本次规则执行日志
     */
    @Transactional
    public void saveLogical(RuleExecutionLog log) {
        if (log!=null) log.setErrorMessage(limitError(log.getErrorMessage(),1024));
        if (log != null && deferStatistics) {
            log.setRuleSetStatsJson(null);
            log.setRuleSetStatsStatus(null);
            log.setRuleSetStatsVersion(null);
        } else if (log != null) {
            RuleSetTraceSummary summary = RuleSetTraceSummary.fromTrace(log.getTraceInfo());
            log.setRuleSetStatsJson(summary.json());
            log.setRuleSetStatsStatus(summary.status());
            log.setRuleSetStatsVersion(RuleSetStatisticsStore.FORMAT_VERSION);
        }
        if (log == null || !hasText(log.getTraceId())) {
            if (log != null) log.setId(null);
            if (log != null && !save(log)) {
                throw new IllegalStateException("执行日志未写入");
            }
            if (log != null && (statisticsStore != null || historyIndex != null)) {
                log.setCreateTime(baseMapper.selectPhysicalCreateTime(log.getId()));
                persistStatistics(log);
                if (historyIndex != null) historyIndex.replace(null, log);
            }
            return;
        }
        // 单元测试和无持久化的预览执行可能通过子类覆盖 save；不要强制调用
        // MyBatis-Plus 的 lambdaQuery（其 baseMapper 尚未注入）。
        if (baseMapper == null) {
            if (!save(log)) {
                throw new IllegalStateException("执行日志未写入");
            }
            return;
        }
        baseMapper.lockLogicalIdentity(log.getTraceId());
        RuleExecutionLogMapper.LogicalIdentity identity = baseMapper.selectLogicalIdentity(log.getTraceId());
        if (identity == null) throw new IllegalStateException("无法锁定逻辑执行日志身份");
        RuleExecutionLog existing;
        if (identity.logId() == null) {
            existing = baseMapper.selectLegacyLogicalRecord(log.getTraceId());
            boolean created = existing == null;
            if (created) {
                // 物理主键由数据库分配，不复用客户端或旧恢复载荷携带的行 ID。
                log.setId(null);
                if (!save(log)) throw new IllegalStateException("执行日志未写入");
                LocalDateTime storedTime = baseMapper.selectInsertedCreateTime(log.getId(), log.getTraceId());
                if (storedTime == null) throw new IllegalStateException("无法确认新执行日志的物理位置");
                log.setCreateTime(storedTime);
                existing = log;
            }
            if (baseMapper.bindLogicalIdentity(log.getTraceId(), existing.getId(), existing.getCreateTime()) != 1) {
                throw new IllegalStateException("逻辑执行日志身份未绑定");
            }
            if (created) {
                log.setCreateTime(existing.getCreateTime());
                persistStatistics(log);
                if (historyIndex != null) historyIndex.replace(null, log);
                return;
            }
        } else {
            existing = baseMapper.selectLogicalRecord(identity.logId(), identity.logCreateTime());
            if (existing == null) throw new IllegalStateException("逻辑执行日志关联的审计记录不存在");
        }
        if (attempt(existing) > attempt(log)) return;
        log.setId(existing.getId());
        log.setCreateTime(existing.getCreateTime());
        LambdaUpdateWrapper<RuleExecutionLog> update = new LambdaUpdateWrapper<RuleExecutionLog>()
                .eq(RuleExecutionLog::getId, existing.getId())
                .eq(RuleExecutionLog::getCreateTime, existing.getCreateTime())
                .eq(RuleExecutionLog::getTraceId, log.getTraceId())
                .apply("COALESCE(attempt_no, 1) <= {0}", attempt(log))
                .setSql("es_revision=es_revision+1,es_due_at=CURRENT_TIMESTAMP(6),es_attempts=0,es_trace_archive=NULL,es_order_checked=0")
                .set(deferStatistics,RuleExecutionLog::getRuleSetStatsVersion,null)
                .set(deferStatistics,RuleExecutionLog::getRuleSetStatsStatus,null)
                .set(log.getHistoryFields() == null, RuleExecutionLog::getHistoryFields, null)
                .set(log.getOutputResult() == null, RuleExecutionLog::getOutputResult, null)
                .set(log.getTraceInfo() == null, RuleExecutionLog::getTraceInfo, null)
                .set(log.getErrorMessage() == null, RuleExecutionLog::getErrorMessage, null);
        if (baseMapper.update(log, update) != 1) {
            RuleExecutionLog current = baseMapper.selectLogicalRecord(existing.getId(), existing.getCreateTime());
            if (current != null && attempt(current) > attempt(log)) return;
            throw new IllegalStateException("执行日志更新未生效");
        }
        if (deferStatistics && statisticsStore != null) statisticsStore.invalidate(existing.getId(),existing.getCreateTime());
        else persistStatistics(log);
        if (historyIndex != null) historyIndex.replace(existing, log);
    }

    /**
     * 在日志主键及分区时间确定后，关联保存本次提取的规则集统计信息。
     *
     * @param log 本次规则执行日志
     */
    private void persistStatistics(RuleExecutionLog log) {
        if (!deferStatistics && statisticsStore != null) statisticsStore.persist(log.getId(), log.getCreateTime(), log.getRuleSetStatsJson(), log.getRuleSetStatsStatus());
    }

    /**
     * 从日志读取同一请求的执行次序。
     *
     * @param log 本次规则执行日志
     * @return 当前尝试序号，旧日志缺失时按 1 处理
     */
    private static int attempt(RuleExecutionLog log) {
        return log.getAttemptNo() == null ? 1 : log.getAttemptNo();
    }

    /**
     * 将日志按逻辑追踪号有序写入，降低批次间争锁，写入未生效时抛出异常。
     *
     * @param logs 待批量写入的执行日志
     */
    @Transactional
    public void saveLogicalBatch(Collection<RuleExecutionLog> logs) {
        if (logs == null || logs.isEmpty()) return;
        if (baseMapper == null) {
            if (!saveBatch(logs)) throw new IllegalStateException("执行日志批量写入未生效");
            return;
        }
        List<RuleExecutionLog> ordered = new ArrayList<>(logs);
        ordered.removeIf(java.util.Objects::isNull);
        ordered.sort(Comparator.comparing(RuleExecutionLog::getTraceId,
                Comparator.nullsFirst(String.CASE_INSENSITIVE_ORDER)));
        for (RuleExecutionLog log : ordered) saveLogical(log);
    }

    /**
     * 从规则编码和可信项目上下文定位可匹配的上线快照。
     *
     * @param ruleCode 规则原始编码
     * @param projectCode 项目编码
     * @return 可确定的发布记录，缺失或不能确认时为空
     */
    protected RulePublished findPublished(String ruleCode, String projectCode) {
        if (publishedMapper == null) return null;
        LambdaQueryWrapper<RulePublished> exact = new LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getRuleCode, ruleCode)
                .eq(RulePublished::getStatus, 1);
        if (hasText(projectCode)) exact.eq(RulePublished::getProjectCode, projectCode);
        RulePublished published = publishedMapper.selectOne(exact.last("LIMIT 1"));
        if (published != null || !hasText(projectCode)) return published;

        List<RulePublished> candidates = publishedMapper.selectList(
                new LambdaQueryWrapper<RulePublished>()
                        .eq(RulePublished::getRuleCode, ruleCode)
                        .eq(RulePublished::getStatus, 1)
                        .orderByDesc(RulePublished::getPublishTime));
        return candidates.size() == 1 ? candidates.get(0) : null;
    }

    /**
     * 按调用信息和时间范围读取日志，默认不限定执行版本。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @param modelType 选择规则编译和字段分析方式的设计器类型
     * @param source 服务端或客户端等执行来源
     * @param projectCode 项目编码
     * @param projectName 项目名称筛选值
     * @param ruleCode 规则原始编码
     * @param traceId 本次调用的追踪号
     * @param authType 鉴权方式编码
     * @param authCode 鉴权配置编码
     * @param tokenCode 临时令牌展示编码
     * @param startTime 查询时间下限
     * @param endTime 查询时间上限
     * @return 当前可见的逻辑执行日志页
     */
    public IPage<RuleExecutionLog> pageList(int pageNum, int pageSize, String modelType, String source,
                                            String projectCode, String projectName, String ruleCode,
                                            String traceId, String authType, String authCode, String tokenCode,
                                            LocalDateTime startTime, LocalDateTime endTime) {
        return pageList(pageNum, pageSize, modelType, source, projectCode, projectName, ruleCode, traceId, authType, authCode, tokenCode, startTime, endTime, null);
    }

    @jakarta.annotation.Resource private ExecutionVersionFilter executionVersionFilter;

    /**
     * 在常规日志筛选上追加业务版本及修订条件。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @param modelType 选择规则编译和字段分析方式的设计器类型
     * @param source 服务端或客户端等执行来源
     * @param projectCode 项目编码
     * @param projectName 项目名称筛选值
     * @param ruleCode 规则原始编码
     * @param traceId 本次调用的追踪号
     * @param authType 鉴权方式编码
     * @param authCode 鉴权配置编码
     * @param tokenCode 临时令牌展示编码
     * @param startTime 查询时间下限
     * @param endTime 查询时间上限
     * @param versionQuery 规则、业务版本和修订筛选条件
     * @return 满足版本条件的执行记录页
     */
    public IPage<RuleExecutionLog> pageList(int pageNum, int pageSize, String modelType, String source,
                                            String projectCode, String projectName, String ruleCode,
                                            String traceId, String authType, String authCode, String tokenCode,
                                            LocalDateTime startTime, LocalDateTime endTime,
                                            com.hengshucredit.rule.model.dto.ExecutionVersionQuery versionQuery) {
        return pageList(pageNum, pageSize, modelType, source, projectCode, projectName, ruleCode, traceId,
                authType, authCode, tokenCode, startTime, endTime, versionQuery, null);
    }

    /**
     * 按执行项目主键进一步限定版本日志查询。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @param modelType 选择规则编译和字段分析方式的设计器类型
     * @param source 服务端或客户端等执行来源
     * @param projectCode 项目编码
     * @param projectName 项目名称筛选值
     * @param ruleCode 规则原始编码
     * @param traceId 本次调用的追踪号
     * @param authType 鉴权方式编码
     * @param authCode 鉴权配置编码
     * @param tokenCode 临时令牌展示编码
     * @param startTime 查询时间下限
     * @param endTime 查询时间上限
     * @param versionQuery 规则、业务版本和修订筛选条件
     * @param projectId 当前业务所属项目主键
     * @return 限定执行归属的日志页
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public IPage<RuleExecutionLog> pageList(int pageNum, int pageSize, String modelType, String source,
                                            String projectCode, String projectName, String ruleCode,
                                            String traceId, String authType, String authCode, String tokenCode,
                                            LocalDateTime startTime, LocalDateTime endTime,
                                            com.hengshucredit.rule.model.dto.ExecutionVersionQuery versionQuery, Long projectId) {
        return pageList(pageNum,pageSize,modelType,source,projectCode,projectName,ruleCode,traceId,authType,authCode,
                tokenCode,startTime,endTime,versionQuery,projectId,false);
    }

    /**
     * 综合权限、项目、版本与时间条件查询逻辑日志，根据展示需求选择摘要或完整记录。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @param modelType 选择规则编译和字段分析方式的设计器类型
     * @param source 服务端或客户端等执行来源
     * @param projectCode 项目编码
     * @param projectName 项目名称筛选值
     * @param ruleCode 规则原始编码
     * @param traceId 本次调用的追踪号
     * @param authType 鉴权方式编码
     * @param authCode 鉴权配置编码
     * @param tokenCode 临时令牌展示编码
     * @param startTime 查询时间下限
     * @param endTime 查询时间上限
     * @param versionQuery 规则、业务版本和修订筛选条件
     * @param projectId 当前业务所属项目主键
     * @param summaryOnly 是否只加载展示字段及轨迹可用标记
     * @return 可见日志与分页统计
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public IPage<RuleExecutionLog> pageList(int pageNum, int pageSize, String modelType, String source,
                                            String projectCode, String projectName, String ruleCode,
                                            String traceId, String authType, String authCode, String tokenCode,
                                            LocalDateTime startTime, LocalDateTime endTime,
                                            com.hengshucredit.rule.model.dto.ExecutionVersionQuery versionQuery,
                                            Long projectId, boolean summaryOnly) {
        return pageList(pageNum, pageSize, modelType, source, projectCode, projectName, ruleCode, traceId,
                authType, authCode, tokenCode, startTime, endTime, versionQuery, projectId, summaryOnly, null);
    }

    /**
     * 在常规执行日志筛选上追加稳定账户归属，供账户隔离的聚合读取使用。
     *
     * @param actorUserId 控制台账户主键，为空时不追加账户条件
     * @return 满足全部条件的逻辑日志页
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public IPage<RuleExecutionLog> pageList(int pageNum, int pageSize, String modelType, String source,
                                            String projectCode, String projectName, String ruleCode,
                                            String traceId, String authType, String authCode, String tokenCode,
                                            LocalDateTime startTime, LocalDateTime endTime,
                                            com.hengshucredit.rule.model.dto.ExecutionVersionQuery versionQuery,
                                            Long projectId, boolean summaryOnly, Long actorUserId) {
        ProjectFilterService.ProjectMatches projectMatches = projectFilterService.resolve(null, projectName);
        if (projectMatches.isActive() && projectMatches.isEmpty()) {
            return new Page<>(pageNum, pageSize);
        }
        LambdaQueryWrapper<RuleExecutionLog> wrapper = new LambdaQueryWrapper<>();
        if (projectId != null) wrapper.eq(RuleExecutionLog::getExecutionProjectId, projectId);
        if (actorUserId != null) wrapper.eq(RuleExecutionLog::getActorUserId, actorUserId);
        if (versionQuery != null) {
            Integer number = executionVersionFilter.resolve(versionQuery);
            wrapper.eq(versionQuery.getRuleId() != null, RuleExecutionLog::getRootRuleId, versionQuery.getRuleId());
            wrapper.eq(number != null, RuleExecutionLog::getRuleVersion, number);
            wrapper.eq(versionQuery.getRevisionId() != null, RuleExecutionLog::getRevisionId, versionQuery.getRevisionId());
        }
        if (hasText(modelType)) wrapper.eq(RuleExecutionLog::getModelType, modelType);
        if (hasText(source)) wrapper.eq(RuleExecutionLog::getSource, source);
        if (hasText(projectCode)) wrapper.like(RuleExecutionLog::getProjectCode, projectCode);
        if (projectMatches.isActive()) {
            wrapper.in(RuleExecutionLog::getProjectCode, projectMatches.getProjectCodes());
        }
        if (hasText(ruleCode)) wrapper.eq(RuleExecutionLog::getRuleCode, ruleCode);
        if (hasText(traceId)) wrapper.eq(RuleExecutionLog::getTraceId, traceId);
        if (hasText(authType)) wrapper.eq(RuleExecutionLog::getAuthType, authType);
        if (hasText(authCode)) wrapper.like(RuleExecutionLog::getAuthCode, authCode);
        if (hasText(tokenCode)) wrapper.like(RuleExecutionLog::getTokenCode, tokenCode);
        if (startTime != null) wrapper.ge(RuleExecutionLog::getCreateTime, startTime);
        if (endTime != null) wrapper.le(RuleExecutionLog::getCreateTime, endTime);
        wrapper.orderByDesc(RuleExecutionLog::getCreateTime,RuleExecutionLog::getId);
        if (summaryOnly) return baseMapper.selectSummaryPage(new Page<>(pageNum,pageSize),wrapper);
        if (searchPages != null) return searchPages.executions(() -> baseMapper.selectSearchPage(new Page<>(pageNum,pageSize),wrapper));
        return baseMapper.selectLogicalPage(new Page<>(pageNum, pageSize), wrapper);
    }

    /**
     * 按物理主键查询审计记录，启用搜索存储时先定位对应修订。
     *
     * @param id 执行日志主键
     * @return 可查看的历史执行记录，未命中时为空
     */
    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RuleExecutionLog getById(Serializable id) {
        if (searchPages != null) {
            var ref = baseMapper.selectAuditIdentity(id);
            if (ref == null) return null;
            return searchPages.executions(() -> new Page<Ref>(1,1,1)
                    .setRecords(List.of(ref))).getRecords().get(0);
        }
        return baseMapper.selectAuditLogById(id);
    }

    /**
     * 按主键和可选创建时间获取逻辑执行详情，必要时补全版本归属。
     *
     * @param id 执行日志主键
     * @param createTime 日志的分区创建时间，允许为空
     * @return 完整执行记录，无法定位时为空
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RuleExecutionLog detail(long id, LocalDateTime createTime) {
        var wrapper = new LambdaQueryWrapper<RuleExecutionLog>().eq(RuleExecutionLog::getId,id)
                .eq(RuleExecutionLog::getCreateTime,createTime);
        var page = searchPages == null ? baseMapper.selectLogicalPage(new Page<>(1,1,false),wrapper)
                : searchPages.executions(() -> baseMapper.selectSearchPage(new Page<>(1,1,false),wrapper));
        if (page.getRecords().isEmpty()) return null;
        RuleExecutionLog log = page.getRecords().get(0);
        fillMissingRuleVersion(log);
        return log;
    }

    /**
     * 历史日志可能只保存了修订 ID，或来自旧客户端而没有保存规则业务版本。详情读取时按不可变修订快照补齐业务版本，无法关联修订时才回退当前发布版本。该补齐只作用于响应对象，不改写历史日志，避免把当前版本冒充为历史执行版本。
     *
     * @param log 本次规则执行日志
     */
    protected void fillMissingRuleVersion(RuleExecutionLog log) {
        if (log == null || log.getRuleVersion() != null) return;
        Integer version = null;
        if (log.getRevisionId() != null && definitionVersionMapper != null) {
            LambdaQueryWrapper<RuleDefinitionVersion> query = new LambdaQueryWrapper<RuleDefinitionVersion>()
                    .eq(RuleDefinitionVersion::getRevisionId, log.getRevisionId())
                    .orderByDesc(RuleDefinitionVersion::getPublishTime)
                    .last("LIMIT 1");
            if (log.getRootRuleId() != null) query.eq(RuleDefinitionVersion::getDefinitionId, log.getRootRuleId());
            RuleDefinitionVersion snapshot = definitionVersionMapper.selectOne(query);
            if (snapshot != null) {
                version = snapshot.getBusinessVersion() == null ? snapshot.getVersion() : snapshot.getBusinessVersion();
            }
        }
        if (version == null && log.getRevisionId() == null) {
            RulePublished published = findPublished(log.getRuleCode(), log.getProjectCode());
            if (published != null) version = published.getVersion();
        }
        if (version != null) log.setRuleVersion(version);
    }

    @Resource
    private RuleSetStatisticsQuery statistics;

    /**
     * 按项目范围和时间查询已保存的规则集命中统计。
     *
     * @param projectCode 项目编码
     * @param projectName 项目名称筛选值
     * @param ruleCode 规则原始编码
     * @param startTime 查询时间下限
     * @param endTime 查询时间上限
     * @return 可供管理端展示的统计汇总
     */
    public Map<String, Object> ruleSetStats(String projectCode, String projectName, String ruleCode,
                                            LocalDateTime startTime, LocalDateTime endTime) {
        ProjectFilterService.ProjectMatches projects = projectFilterService.resolve(null, projectName);
        return statistics.query(projectCode, projects.isActive() ? projects.getProjectCodes() : null,
                ruleCode, startTime, endTime);
    }

    /** 与命中列表使用相同的项目筛选及授权范围，只查所选统计行对应的执行。 */
    public Map<String,Object> ruleSetTrace(String projectCode, String projectName, String ruleCode,
            LocalDateTime startTime, LocalDateTime endTime, String traceKey, String itemKey) {
        ProjectFilterService.ProjectMatches projects = projectFilterService.resolve(null, projectName);
        return statistics.trace(projectCode, projects.isActive() ? projects.getProjectCodes() : null,
                ruleCode, startTime, endTime, traceKey, itemKey);
    }

    /**
     * 检查查询参数是否包含有效文字。
     *
     * @param value 待检查的原始字段值
     * @return 不是空串或纯空白时为 true
     */
    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /** MySQL VARCHAR 按字符计数，长异常摘要不截断代理对，避免补偿任务重复写入失败。 */
    static String limitError(String message, int size) {
        if (message==null || message.codePointCount(0,message.length())<=size) return message;
        return message.substring(0,message.offsetByCodePoints(0,size-1))+"…";
    }
}
