package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 规则修订的编译、字段兼容性和回归预检报告。送审或发布前应核对修订及摘要，逐项处理阻断错误。 */
@Data
public class RulePreflightReport {
    /** 本次预检对应的规则修订主键。 */
    private Long revisionId;
    /** 执行预检时的草稿锁版本。 */
    private Integer lockVersion;
    /** 当前检查是否通过阻断项校验。 */
    private boolean valid;
    /** 输入或输出结构是否存在破坏兼容性的变更。 */
    private boolean breakingSchemaChange;
    /** 继续发布前是否必须说明破坏性变更原因。 */
    private boolean breakingChangeReasonRequired;
    /** 本次解析得到的输入字段结构和类型约束 JSON。 */
    private String inputSchemaJson;
    /** 本次解析得到的输出字段结构和类型约束 JSON。 */
    private String outputSchemaJson;
    /** 与既有字段契约比较后得到的兼容性报告 JSON。 */
    private String schemaCompatibilityJson;
    /** 本次预检所依据的依赖快照摘要。 */
    private String dependencyDigest;
    /** 本次检查的修订内容摘要，供后续操作核对。 */
    private String contentDigest;
    /** 输入输出字段快照摘要。 */
    private String fieldDigest;
    /** 启用的固定用例是否已有有效且通过的回归证据。 */
    private RuleRegressionGate regression;
    /** 编译器基于当前模型生成的可执行脚本。 */
    private String compiledScript;
    /** 标识应由哪个引擎解释编译产物。 */
    private String compiledType;
    /** 阻断本次预检的错误及位置。 */
    private List<RuleValidationIssue> errors = new ArrayList<>();
    /** 需要关注但不直接阻断的提示。 */
    private List<RuleValidationIssue> warnings = new ArrayList<>();
}
