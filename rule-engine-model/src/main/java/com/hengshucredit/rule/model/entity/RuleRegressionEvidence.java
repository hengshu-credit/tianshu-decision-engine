package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import java.time.LocalDateTime;

/** 固定测试用例的一次服务端执行证据。发布前核对修订、内容、依赖及用例摘要，再检查执行和预期校验结果。 */
@Data
@TableName("rule_regression_evidence")
public class RuleRegressionEvidence {
    /** 固定用例回归报告主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 规则定义标识。 */
    private Long definitionId;
    /** 固定测试用例标识，关联 rule_api_doc_scenario.id。 */
    private Long scenarioId;
    /** 执行时的测试用例名称快照。 */
    private String scenarioName;
    /** 规则修订标识。 */
    private Long revisionId;
    /** 所属项目标识，关联 rule_project.id，0 表示全局资源。 */
    private Long projectId;
    /** 工作区、画布、修订、发布快照或业务版本等测试来源。 */
    private String sourceType;
    /** 与 sourceType 配对的测试来源标识。 */
    private String sourceId;
    /** 内容规范快照的 SHA-256 摘要。 */
    private String contentDigest;
    /** 执行依赖快照的 SHA-256 摘要。 */
    private String dependencyDigest;
    /** 测试输入与预期配置的 SHA-256 摘要。 */
    private String scenarioDigest;
    /** 能否作为发布回归依据，0=不能，1=可以。 */
    private Integer eligible;
    /** 证据状态，RUNNING=执行中，COMPLETED=已完成，STALE=内容已变更而失效，ERROR=执行出错。 */
    private String state;
    /** 执行是否成功，0=否，1=是，空值表示未知或不适用。 */
    private Integer success;
    /** 预期校验结论，与规则自身是否执行成功分开记录。 */
    private String validationStatus;
    /** 用例预期校验报告 JSON。 */
    private String validationJson;
    /** 结果或失效原因说明。 */
    private String message;
    /** 执行追踪唯一标识。 */
    private String traceId;
    /** 实际执行的修订、版本及制品身份快照 JSON。 */
    private String executionIdentityJson;
    /** 执行测试的账户标识。 */
    private String executedBy;
    /** 记录创建时间。 */
    private LocalDateTime createTime;
    /** 处理完成时间。 */
    private LocalDateTime completedAt;
}
