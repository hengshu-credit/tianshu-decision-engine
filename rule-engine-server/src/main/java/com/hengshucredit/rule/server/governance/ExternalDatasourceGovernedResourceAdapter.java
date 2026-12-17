package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.server.service.RuleExternalApiConfigService;

/**
 * 外数数据源审批删除必须复用直接删除路径的级联清理，避免留下接口配置和运行时缓存。
 */
public class ExternalDatasourceGovernedResourceAdapter
        extends SimpleEntityGovernedResourceAdapter<RuleExternalDatasource> {
    private final RuleExternalApiConfigService apiConfigService;
    private final GovernanceSecretCodec secrets;
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.service.RuleVariableService variableService;
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper dataObjectFieldMapper;

    /**
     * 装配外数来源治理，单独保护认证内容并关联接口清理服务。
     *
     * @param store 业务实体读写接口
     * @param apiConfigService 关联外数接口管理服务
     * @param secretCodec 快照凭据加解密组件
     */
    public ExternalDatasourceGovernedResourceAdapter(EntityStore<RuleExternalDatasource> store,
                                                     RuleExternalApiConfigService apiConfigService,
                                                     GovernanceSecretCodec secretCodec) {
        super(GovernanceResourceTypes.EXTERNAL_DATASOURCE, RuleExternalDatasource.class, store,
                RuleExternalDatasource::getId, RuleExternalDatasource::setId,
                RuleExternalDatasource::getStatus, RuleExternalDatasource::setStatus,
                java.util.Set.of("datasourceCode", "datasourceName", "protocol"),
                java.util.Set.of("authConfig"), secretCodec);
        this.apiConfigService = apiConfigService;
        this.secrets = secretCodec;
    }

    /**
     * 从还原的认证配置中提取依赖，保留固定版本的真实来源。
     *
     * @param draft 待处理的资源草稿快照
     * @return 带引用路径和目标主键的依赖列表
     */
    @Override
    public java.util.List<ResourceDependencyRef> collectDependencies(ResourceSnapshot draft) {
        return DataObjectGovernanceReferences.owners(dependenciesIn(
                com.hengshucredit.rule.server.artifact.CanonicalJson.write(secrets.restore(draft))), dataObjectFieldMapper);
    }

    /**
     * 根据数据源所属项目的可用字段检查鉴权配置。
     *
     * @param draft 待处理的资源草稿快照
     * @return 预检问题列表，通过时为空
     */
    @Override
    public java.util.List<GovernanceIssue> validate(ResourceSnapshot draft) {
        var issues = new java.util.ArrayList<>(super.validate(draft));
        try {
            RuleExternalDatasource datasource = com.alibaba.fastjson.JSON.parseObject(
                    com.alibaba.fastjson.JSON.toJSONString(secrets.restore(draft)), RuleExternalDatasource.class);
            Long projectId = "GLOBAL".equals(datasource.getScope()) ? 0L : datasource.getProjectId();
            com.hengshucredit.rule.server.service.ExternalApiAuthConfig.validate(datasource.getAuthConfig(),
                    variableService == null ? java.util.Map.of() : variableService.buildRefScriptNameMap(projectId));
        } catch (RuntimeException error) {
            issues.add(GovernanceIssue.error("EXTERNAL_DATASOURCE_AUTH_INVALID", error.getMessage(), resourceType(), null, "$.authConfig"));
        }
        return issues;
    }

    /**
     * 应用外数来源变更，正式删除时同步清理该来源下的接口配置。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    public AppliedResource apply(ApprovalApplyContext context) {
        AppliedResource applied = super.apply(context);
        if ("DELETE".equalsIgnoreCase(context.action()) && applied.resourceId() != null) {
            apiConfigService.deleteByDatasourceId(applied.resourceId());
        }
        return applied;
    }
}
