package com.hengshucredit.rule.server.audit;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hengshucredit.rule.model.entity.ConsoleOperationLog;
import com.hengshucredit.rule.server.mapper.ConsoleOperationLogMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDateTime;

/** 在独立事务内保存操作日志，同一账户相邻且内容完全一致的操作合并为一个时间区间。 */
@Service
@RequiredArgsConstructor
public class ConsoleOperationLogService {
    private final ConsoleOperationLogMapper mapper;

    /**
     * 规范时间和耗时后持账户锁核对上一条记录。匹配时延长区间并累加耗时，否则新增，缺少账户主键时直接新增。
     *
     * @param log 待追加的操作记录，完成后回填实际日志主键
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void append(ConsoleOperationLog log) {
        if (log.getCreateTime() == null) log.setCreateTime(LocalDateTime.now());
        long duration = log.getDurationMs() == null ? 0 : Math.max(0, log.getDurationMs());
        log.setDurationMs(duration);
        if (log.getLeaveTime() == null) log.setLeaveTime(log.getCreateTime().plusNanos(duration * 1_000_000));
        if (log.getLeaveTime().isBefore(log.getCreateTime())) log.setLeaveTime(log.getCreateTime());
        if (log.getUserId() != null && log.getUserId() > 0) {
            mapper.lockAppend(log.getUserId());
            ConsoleOperationLog previous = mapper.latestForAppend(log.getUserId());
            if (previous != null && Content.of(previous).equals(Content.of(log))) {
                if (mapper.extendForAppend(previous.getId(), log.getUserId(), log.getCreateTime(), log.getLeaveTime(), duration) == 1) {
                    log.setId(previous.getId());
                    return;
                }
                // 记录被保留策略删除时，从当前操作开始新建，不恢复已清理的历史。
            }
        }
        log.setId(null);
        mapper.insert(log);
    }

    /**
     * 连续操作的比较内容。除时间、耗时和存储主键外，其余元信息必须逐项一致才可合并。
     *
     * @param userId 所属账户主键
     * @param username 当时的账户名
     * @param module 模块编码
     * @param action 业务动作
     * @param method 请求方法
     * @param requestPath 接口路径
     * @param pagePath 来源页面
     * @param targetType 目标资源类型
     * @param targetId 目标资源标识
     * @param targetName 目标名称
     * @param version 目标版本
     * @param outcome 操作结果
     * @param resultCode HTTP 状态码
     * @param summary 变更摘要
     * @param clientIp 操作来源地址
     * @param browserHeaders 白名单浏览器请求头摘要
     */
    private record Content(Long userId, String username, String module, String action,
                           String method, String requestPath, String pagePath, String targetType,
                           String targetId, String targetName, String version, String outcome,
                           Integer resultCode, String summary, String clientIp, String browserHeaders) {
        /**
         * 从持久化记录或新操作提取同一组比较字段。
         *
         * @param log 需要参与比较的日志
         * @return 用于判断连续操作是否等价的不可变内容
         */
        private static Content of(ConsoleOperationLog log) {
            return new Content(log.getUserId(), log.getUsername(), log.getModule(), log.getAction(),
                    log.getRequestMethod(), log.getRequestPath(), log.getPagePath(), log.getTargetType(),
                    log.getTargetId(), log.getTargetName(), log.getTargetVersion(), log.getOutcome(),
                    log.getResultCode(), log.getChangeSummary(), log.getClientIp(), log.getBrowserHeadersJson());
        }
    }

    /**
     * 读取可见的操作历史，包含查看、字段交互和业务变更。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param username 账户名称片段
     * @param module 要精确匹配的模块编码
     * @param action 要精确匹配的动作编码
     * @param outcome 要精确匹配的操作结果
     * @param keyword 目标名称、主键、请求路径、页面或摘要中的文字
     * @param startTime 进入时间下限，含该时刻
     * @param endTime 进入时间上限，含该时刻
     * @return 按首次进入时间和日志主键倒序的结果页
     */
    public IPage<ConsoleOperationLog> page(int pageNum, int pageSize, String username,
            String module, String action, String outcome, String keyword, LocalDateTime startTime, LocalDateTime endTime) {
        return page(pageNum, pageSize, username, module, action, outcome, keyword, startTime, endTime, false);
    }

    /**
     * 过滤系统模块下的纯读取和浏览动作，供查看系统配置变更。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @return 系统变更日志页
     */
    public IPage<ConsoleOperationLog> systemChanges(int pageNum, int pageSize) {
        return page(pageNum, pageSize, null, "system", null, null, null, null, null, true);
    }

    /**
     * 校验时间范围，只选择审计元数据并按进入时间分页。每页限制在 1 到 100 条。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param username 账户名称片段
     * @param module 要精确匹配的模块编码
     * @param action 要精确匹配的动作编码
     * @param outcome 要精确匹配的操作结果
     * @param keyword 目标名称、主键、请求路径、页面或摘要中的文字
     * @param startTime 进入时间下限，含该时刻
     * @param endTime 进入时间上限，含该时刻
     * @param changesOnly 是否剔除读取、页面访问、字段查看及选择操作
     * @return 满足全部筛选条件的可见日志页
     */
    private IPage<ConsoleOperationLog> page(int pageNum, int pageSize, String username,
            String module, String action, String outcome, String keyword, LocalDateTime startTime, LocalDateTime endTime, boolean changesOnly) {
        if (startTime != null && endTime != null && startTime.isAfter(endTime)) throw new IllegalArgumentException("开始时间不能晚于结束时间");
        LambdaQueryWrapper<ConsoleOperationLog> query = new LambdaQueryWrapper<>();
        // 所有读取仅包含对象元信息，不映射旧版正文、响应和快照列。
        query.select(ConsoleOperationLog::getId, ConsoleOperationLog::getUserId, ConsoleOperationLog::getUsername,
                ConsoleOperationLog::getModule, ConsoleOperationLog::getAction, ConsoleOperationLog::getRequestMethod,
                ConsoleOperationLog::getRequestPath, ConsoleOperationLog::getPagePath, ConsoleOperationLog::getTargetType,
                ConsoleOperationLog::getTargetId, ConsoleOperationLog::getTargetName, ConsoleOperationLog::getTargetVersion,
                ConsoleOperationLog::getChangeSummary, ConsoleOperationLog::getOutcome,
                ConsoleOperationLog::getResultCode, ConsoleOperationLog::getClientIp, ConsoleOperationLog::getDurationMs,
                ConsoleOperationLog::getCreateTime, ConsoleOperationLog::getLeaveTime);
        query.like(username != null && !username.isBlank(), ConsoleOperationLog::getUsername, username)
                .eq(module != null && !module.isBlank(), ConsoleOperationLog::getModule, module)
                .eq(action != null && !action.isBlank(), ConsoleOperationLog::getAction, action)
                .eq(outcome != null && !outcome.isBlank(), ConsoleOperationLog::getOutcome, outcome)
                .ge(startTime != null, ConsoleOperationLog::getCreateTime, startTime)
                .le(endTime != null, ConsoleOperationLog::getCreateTime, endTime);
        if (keyword != null && !keyword.isBlank()) query.and(q -> q.like(ConsoleOperationLog::getTargetName, keyword)
                .or().like(ConsoleOperationLog::getTargetId, keyword).or().like(ConsoleOperationLog::getRequestPath, keyword)
                .or().like(ConsoleOperationLog::getPagePath, keyword).or().like(ConsoleOperationLog::getChangeSummary, keyword));
        query.orderByDesc(ConsoleOperationLog::getCreateTime).orderByDesc(ConsoleOperationLog::getId);
        if (changesOnly) query.notIn(ConsoleOperationLog::getAction, java.util.List.of("READ", "PAGE_VIEW", "FIELD_VIEW", "FIELD_SELECT"));
        return mapper.selectPage(new Page<>(Math.max(1, pageNum), Math.max(1, Math.min(100, pageSize))), query);
    }

    /**
     * 按主键读取操作详情，无匹配行时报告日志不存在。
     *
     * @param id 要查看的操作日志主键
     * @return 指定日志及其操作时间区间
     */
    public ConsoleOperationLog detail(Long id) {
        ConsoleOperationLog log = mapper.selectById(id);
        if (log == null) throw new IllegalArgumentException("操作日志不存在");
        return log;
    }
}
