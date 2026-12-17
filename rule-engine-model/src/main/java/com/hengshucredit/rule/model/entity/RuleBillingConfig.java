package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 按作用域、目标和生效时间匹配的计费项。计量方式与单价用于生成调用明细，账单信息用于月度通知。 */
@Data
@TableName("rule_billing_config")
public class RuleBillingConfig {
    /** 计费配置主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 所属项目 ID，0 表示全局。 */
    private Long projectId;
    /** 作用范围，GLOBAL=全局，PROJECT=项目级。 */
    private String scope;
    /** 计费项编码。 */
    private String billingCode;
    /** 计费项名称。 */
    private String billingName;
    /** 计费对象，ENGINE=规则引擎，API=外数接口，DB=数据库查询。 */
    private String billingTarget;
    /** 具体计费对象 ID，空表示同类型全部。 */
    @TableField(updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.ALWAYS)
    private Long targetRefId;
    /** 审批生效的月度账单收件邮箱，空值表示关闭发送。 */
    @TableField(updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.ALWAYS)
    private String billEmail;
    /** 账单公司抬头，空值表示发送时使用已生效的系统名称。 */
    @TableField(updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.ALWAYS)
    private String billCompanyName;
    /** 计费方式，COUNT=按调用次数，SUCCESS=仅成功调用，DURATION=按耗时，FIXED=每次固定金额。 */
    private String chargeType;
    /** 按当前计费方式对每个计量单位收取的金额。 */
    private BigDecimal unitPrice;
    /** 本计费项单价适用的币种。 */
    private String currency;
    /** 生效时间。 */
    @TableField(updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.ALWAYS)
    private LocalDateTime effectiveTime;
    /** 失效时间。 */
    @TableField(updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.ALWAYS)
    private LocalDateTime expireTime;
    /** 计费配置的业务说明。 */
    private String description;
    /** 计费配置状态，0 表示停用，1 表示启用。 */
    private Integer status;
    /** 查询时补充的所属项目名称，展示用，不写入本表。 */
    @TableField(exist = false)
    private String projectName;
    /** 外数接口实际生效的收费条件；chargeType 仍描述计量单位。 */
    @TableField(exist = false)
    private String apiBillingMode;
    /** 计费配置的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 计费配置最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
