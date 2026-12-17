package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 一笔调用产生的计费明细。保留当时的计量依据、单价和规则身份，后续按明细汇总历史费用。 */
@Data
@TableName("rule_billing_record")
public class RuleBillingRecord implements AccountOwnedRecord {
    /** 服务端记录的控制台账户 ID，历史归属不明时可为空。 */
    @com.baomidou.mybatisplus.annotation.TableField(fill = com.baomidou.mybatisplus.annotation.FieldFill.INSERT, updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER)
    private Long actorUserId;
    /** 计费明细主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 项目 ID。 */
    private Long projectId;
    /** 项目编码。 */
    private String projectCode;
    /** 计费项 ID，历史明细可为空。 */
    private Long billingConfigId;
    /** EXECUTION_SNAPSHOT / CURRENT_CONFIG / LEGACY_REPLAY；历史行可为空。 */
    private String billingBasis;
    /** 计费项编码。 */
    private String billingCode;
    /** 计费项名称。 */
    private String billingName;
    /** 计费对象，ENGINE=规则引擎，API=外数接口，DB=数据库查询。 */
    private String billingTarget;
    /** 具体计费对象 ID。 */
    private Long targetRefId;
    /** 规则根追踪 ID。 */
    private String rootTraceId;
    /** 有根追踪号时使用的引擎计费幂等键，外数接口计费保留为空。 */
    private String billingDedupKey;
    /** 逻辑执行恢复尝试次数。 */
    private Integer attemptNo;
    /** 请求 ID。 */
    private String requestId;
    /** 规则编码。 */
    private String ruleCode;
    /** 规则定义标识。 */
    private Long ruleId;
    /** 执行时的规则业务版本号。 */
    private Integer ruleVersion;
    /** 规则修订标识。 */
    private Long revisionId;
    /** 决策制品的 SHA-256 摘要。 */
    private String artifactDigest;
    /** API 编码。 */
    private String apiCode;
    /** 数据源编码。 */
    private String datasourceCode;
    /** 鉴权配置 ID。 */
    private Long authId;
    /** 鉴权配置编码快照。 */
    private String authCode;
    /** 调用时采用的鉴权类型，区分长期凭据、临时令牌和全局签名。 */
    private String authType;
    /** 临时令牌 ID。 */
    private Long tokenId;
    /** 临时令牌编码快照。 */
    private String tokenCode;
    /** 鉴权阶段，DIRECT=长期凭据直接认证，VALID=临时令牌有效期，GRACE=临时令牌宽限期。 */
    private String authPhase;
    /** 执行是否成功，0=否，1=是。 */
    private Integer success;
    /** 按计费方式折算的本次计费数量。 */
    private BigDecimal quantity;
    /** 本次结算实际采用的单价。 */
    private BigDecimal unitPrice;
    /** 按本次计费数量和单价计算的金额。 */
    private BigDecimal amount;
    /** 本笔单价和金额使用的币种。 */
    private String currency;
    /** 被计费调用的耗时，单位为毫秒。 */
    private Long costTimeMs;
    /** 计费明细中保存的失败原因。 */
    private String errorMessage;
    /** 计费对应的业务调用发生时间。 */
    private LocalDateTime occurTime;
    /** 计费明细的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
