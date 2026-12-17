package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.util.LinkedHashMap;
import java.util.Map;

/** 将已导入的制品部署到指定环境。选择新建或绑定现有规则，再逐项提供目标资源主键。 */
@Data
public class ArtifactDeployRequest {
    /** 待部署的本地制品主键。 */
    private Long artifactId;
    /** 目标部署环境编码。 */
    private String environmentCode;
    /** true 表示新建规则，否则绑定现有规则。 */
    private Boolean createRule;
    /** 绑定现有规则时选择的规则定义主键。 */
    private Long targetDefinitionId;
    /** 新建规则的归属项目主键。 */
    private Long targetProjectId;
    /** 新建规则使用的原始编码。 */
    private String targetRuleCode;
    /** 新建规则显示名称。 */
    private String targetRuleName;
    /** 目标决策模型类型，须与制品匹配。 */
    private String targetModelType;
    /** 此次部署的操作说明。 */
    private String comment;
    /** 按包内组件标识提供目标环境中对应的业务资源主键。 */
    private Map<String, Long> bindings = new LinkedHashMap<>();
}
