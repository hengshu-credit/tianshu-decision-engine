package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 资源变更前的引用影响报告。确认时复核操作、影响摘要和令牌有效期，避免沿用过期的分析结论。 */
@Data
@TableName("resource_impact_analysis")
public class ResourceImpactAnalysis {
    /** 影响分析报告主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 影响分析结果的唯一确认令牌。 */
    private String analysisToken;
    /** 待分析的资源类型编码，当前模型变更使用 MODEL=模型。 */
    private String resourceType;
    /** 业务资源标识，资源表由 resource_type 决定。 */
    private Long resourceId;
    /** 拟执行的资源变更动作，例如 DELETE=删除、REPLACE=替换、OFFLINE=下线。 */
    private String action;
    /** 影响分析依赖集合及内容的 SHA-256 摘要。 */
    private String impactDigest;
    /** 资源变更影响分析报告 JSON。 */
    private String reportJson;
    /** 影响分析状态，PENDING=待确认，CONFIRMED=已确认。 */
    private String status;
    /** 影响分析确认令牌的失效时间。 */
    private LocalDateTime expiresAt;
    /** 创建人标识。 */
    private String createBy;
    /** 记录创建时间。 */
    private LocalDateTime createTime;
    /** 确认影响的操作人标识。 */
    private String confirmBy;
    /** 影响确认时间。 */
    private LocalDateTime confirmTime;
}
