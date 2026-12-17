package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hengshucredit.rule.model.dto.ExecutionVersionQuery;
import com.hengshucredit.rule.model.entity.RuleBillingRecord;
import com.hengshucredit.rule.model.entity.RuleBillingSummary;
import com.hengshucredit.rule.server.mapper.RuleBillingVersionSummaryMapper;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import java.time.LocalDate;

/** 按计费项目和版本查询汇总数据，用于版本间对账。 */
@Service
public class RuleBillingVersionSummaryService {
    @Resource private RuleBillingVersionSummaryMapper mapper;
    @Resource private ExecutionVersionFilter versions;
    @Resource private ProjectFilterService projects;

    /**
     * 判断是否需要从可归属的明细重新汇总。
     *
     * @param query 规则定义、版本或修订选择条件
     * @return 指定规则、修订或非 ALL 版本模式时为 true
     */
    public static boolean selected(ExecutionVersionQuery query) {
        return query != null && (query.getRuleId() != null || query.getRevisionId() != null
                || query.getVersionMode() != null && !"ALL".equals(query.getVersionMode()));
    }

    /**
     * 先按规则版本和账单条件过滤明细，再在数据库中按日期及业务维度分组。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @param billingTarget 引擎、外数等计费目标类型
     * @param billingCode 计费项编码
     * @param projectCode 项目编码
     * @param projectName 项目名称筛选值
     * @param authType 鉴权方式编码
     * @param authCode 鉴权配置编码
     * @param beginDate 账单查询的日期边界
     * @param endDate 账单查询的日期边界
     * @param query 规则定义、版本或修订选择条件
     * @return 当前版本范围的汇总页，不改写既有日汇总
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public IPage<RuleBillingSummary> page(int pageNum, int pageSize, String billingTarget, String billingCode,
                                         String projectCode, String projectName, String authType, String authCode,
                                         String beginDate, String endDate, ExecutionVersionQuery query) {
        Integer number = versions.resolve(query);
        var matches = projects.resolve(null, projectName);
        if (matches.isActive() && matches.isEmpty()) return new Page<>(pageNum, pageSize);
        var filter = new LambdaQueryWrapper<RuleBillingRecord>();
        filter.eq(query.getRuleId() != null, RuleBillingRecord::getRuleId, query.getRuleId())
                .eq(number != null, RuleBillingRecord::getRuleVersion, number)
                .eq(query.getRevisionId() != null, RuleBillingRecord::getRevisionId, query.getRevisionId())
                .eq(StringUtils.hasText(billingTarget), RuleBillingRecord::getBillingTarget, billingTarget)
                .like(StringUtils.hasText(billingCode), RuleBillingRecord::getBillingCode, billingCode)
                .like(StringUtils.hasText(projectCode), RuleBillingRecord::getProjectCode, projectCode)
                .in(matches.isActive(), RuleBillingRecord::getProjectCode, matches.getProjectCodes())
                .eq(StringUtils.hasText(authType), RuleBillingRecord::getAuthType, authType)
                .like(StringUtils.hasText(authCode), RuleBillingRecord::getAuthCode, authCode);
        if (StringUtils.hasText(beginDate)) filter.ge(RuleBillingRecord::getOccurTime, LocalDate.parse(beginDate).atStartOfDay());
        if (StringUtils.hasText(endDate)) filter.lt(RuleBillingRecord::getOccurTime, LocalDate.parse(endDate).plusDays(1).atStartOfDay());
        return mapper.selectVersionSummary(new Page<>(pageNum, pageSize), filter);
    }
}
