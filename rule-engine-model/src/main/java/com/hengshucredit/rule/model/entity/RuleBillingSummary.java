package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** 按自然日、账户、项目和计费维度聚合的明细。核对账单时分别查看请求数、收费条数、计费数量与金额。 */
@Data
@TableName("rule_billing_summary")
public class RuleBillingSummary implements AccountOwnedRecord {
    /** 所属控制台账户，跨账户汇总不得混入个人结果。 */
    @TableField(fill = FieldFill.INSERT, updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER)
    private Long actorUserId;
    /** 日汇总记录主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 汇总日期。 */
    private LocalDate summaryDate;
    /** 项目 ID。 */
    private Long projectId;
    /** 项目编码。 */
    private String projectCode;
    /** 汇总明细共同引用的计费配置主键，历史或混合来源可为空。 */
    private Long billingConfigId;
    /** 当日按请求标识去重的请求数，缺少标识时为空。 */
    private Long requestCount;
    /** 当日计费数量大于零的明细条数。 */
    private Long chargedCount;
    /** 计费明细的共同单价，存在多种单价时为空。 */
    private BigDecimal billedUnitPrice;
    /** 该日汇总所含计费明细的最低实际单价。 */
    private BigDecimal minUnitPrice;
    /** 该日汇总所含计费明细的最高实际单价。 */
    private BigDecimal maxUnitPrice;
    /** 查询时判断该项目是否有匹配且已启用的账单收件配置。 */
    @TableField(exist = false)
    private boolean mailAvailable;
    /** 计费项编码。 */
    private String billingCode;
    /** 计费对象，ENGINE=规则引擎，API=外数接口，DB=数据库查询。 */
    private String billingTarget;
    /** 具体计费对象 ID。 */
    private Long targetRefId;
    /** 鉴权配置 ID。 */
    private Long authId;
    /** 鉴权配置编码快照。 */
    private String authCode;
    /** 调用时采用的鉴权类型，区分长期凭据、临时令牌和全局签名。 */
    private String authType;
    /** 当日计入本组的总调用次数。 */
    private Long totalCount;
    /** 成功次数。 */
    private Long successCount;
    /** 失败次数。 */
    private Long failCount;
    /** 总计费数量。 */
    private BigDecimal totalQuantity;
    /** 当日计入本组的金额合计。 */
    private BigDecimal totalAmount;
    /** 本组单价和汇总金额对应的币种。 */
    private String currency;
    /** 纳入本组统计的平均调用耗时，单位为毫秒。 */
    private BigDecimal avgCostTimeMs;
    /** 日汇总记录的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 日汇总记录最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
