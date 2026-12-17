package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;
import java.time.LocalDateTime;

/** 变量、外数、数据库和模型的已保存配置预检结果。根据错误决定是否修复，真实连通性需另行测试。 */
@Data
public class ResourcePreflightReport {
    /** 本次检查的业务资源类型。 */
    private String resourceType;
    /** 已保存的目标资源主键。 */
    private Long resourceId;
    /** 报告生成时间；用于页面判断报告是否已过期。 */
    private LocalDateTime checkedAt;
    /** 检查范围固定为已保存配置，避免把预检误解为真实连通性测试。 */
    private String checkScope;
    /** 是否通过配置层面的阻断检查。 */
    private boolean valid;
    /** 必须先修复的配置或依赖问题。 */
    private List<RuleValidationIssue> errors = new ArrayList<>();
    /** 不阻断当前预检的风险提示。 */
    private List<RuleValidationIssue> warnings = new ArrayList<>();
}
