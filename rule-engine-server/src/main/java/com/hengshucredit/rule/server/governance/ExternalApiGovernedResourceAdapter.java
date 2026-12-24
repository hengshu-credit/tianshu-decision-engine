package com.hengshucredit.rule.server.governance;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.model.entity.RuleDataObject;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalDatasourceMapper;
import com.hengshucredit.rule.server.service.ExternalApiConfigValidator;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 外数接口治理适配器，在项目范围内绑定执行字段和认证引用，校验请求响应契约并按实际发布状态同步计费配置。
 */
public class ExternalApiGovernedResourceAdapter extends SimpleEntityGovernedResourceAdapter<RuleExternalApiConfig> {
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.service.RuleBillingService billingService;
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.service.RuleVariableService variableService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hengshucredit.rule.server.service.EngineFieldValidationService fieldValidationService;
    @jakarta.annotation.Resource private RuleDataObjectFieldMapper dataObjectFieldMapper;
    @jakarta.annotation.Resource @org.springframework.context.annotation.Lazy
    private com.hengshucredit.rule.server.service.ResourceVersionService versions;
    private final GovernanceSecretCodec secrets;
    private final RuleExternalDatasourceMapper datasourceMapper;
    private final RuleDataObjectMapper dataObjectMapper;

    /**
     * 装配外数接口治理，保护鉴权与签名配置并校验请求和响应对象。
     *
     * @param store 业务实体读写接口
     * @param secrets 快照凭据保护组件
     * @param datasourceMapper 上游数据源查询
     * @param dataObjectMapper 数据对象查询
     */
    public ExternalApiGovernedResourceAdapter(EntityStore<RuleExternalApiConfig> store, GovernanceSecretCodec secrets,
                                              RuleExternalDatasourceMapper datasourceMapper,
                                              RuleDataObjectMapper dataObjectMapper) {
        super(GovernanceResourceTypes.EXTERNAL_API, RuleExternalApiConfig.class, store,
                RuleExternalApiConfig::getId, RuleExternalApiConfig::setId,
                RuleExternalApiConfig::getStatus, RuleExternalApiConfig::setStatus,
                Set.of("datasourceId", "apiCode", "apiName", "requestMethod", "endpointUrl"),
                Set.of("authApiConfig", "headerConfig", "asyncCallbackConfig", "signatureSecret"), secrets);
        this.secrets = secrets;
        this.datasourceMapper = datasourceMapper;
        this.dataObjectMapper = dataObjectMapper;
    }

    /**
     * 恢复内部受保护配置后提取接口依赖，将对象字段关联到所属对象。
     *
     * @param draft 待处理的资源草稿快照
     * @return 带引用路径和目标主键的依赖列表
     */
    @Override
    public List<ResourceDependencyRef> collectDependencies(ResourceSnapshot draft) {
        return DataObjectGovernanceReferences.owners(dependenciesIn(
                com.hengshucredit.rule.server.artifact.CanonicalJson.write(secrets.restore(draft))), dataObjectFieldMapper);
    }

    /**
     * 解析执行配置，按数据源所属项目绑定字段引用，再统一生成脱敏草稿。
     *
     * @param draft 待处理的资源草稿快照
     * @return 供审批比对和应用的配置快照
     */
    @Override
    public ResourceSnapshot normalizeDraft(ResourceSnapshot draft) {
        var snapshot = com.hengshucredit.rule.server.artifact.CanonicalJson.readMap(draft.snapshotJson());
        if (snapshot.get("executionConfig") instanceof String text && !text.isBlank()) {
            snapshot.put("executionConfig", JSON.parseObject(text));
        }
        if (snapshot.get("executionConfig") != null && variableService != null && snapshot.get("datasourceId") != null) {
            var source = datasourceMapper.selectById(Long.valueOf(String.valueOf(snapshot.get("datasourceId"))));
            if (source != null) {
                var execution = JSON.parseObject(JSON.toJSONString(snapshot.get("executionConfig")));
                com.hengshucredit.rule.server.service.ExternalApiExecutionConfig.bindReferences(execution, variableService.buildRefScriptNameMap(source.getProjectId()));
                snapshot.put("executionConfig", execution);
            }
        }
        return super.normalizeDraft(new ResourceSnapshot(com.hengshucredit.rule.server.artifact.CanonicalJson.write(snapshot),
                draft.effectiveStatus(), draft.secretPayloadCiphertext(), draft.secretDigest()));
    }

    /**
     * 在内部还原完整接口配置，检查数据源、对象、认证、执行与字段约束。
     *
     * @param draft 待处理的资源草稿快照
     * @return 预检问题列表，通过时为空
     */
    @Override
    public List<GovernanceIssue> validate(ResourceSnapshot draft) {
        List<GovernanceIssue> issues = new ArrayList<>(super.validate(draft));
        try {
            RuleExternalApiConfig config = JSON.parseObject(JSON.toJSONString(secrets.restore(draft)), RuleExternalApiConfig.class);
            ExternalApiConfigValidator.validateEditableConfig(config);
            RuleExternalDatasource datasource = datasourceMapper.selectById(config.getDatasourceId());
            var sourceConfig = SourceVersions.apiConfig(config.getExecutionConfig());
            if (sourceConfig.get(SourceVersions.KEY) != null) {
                SourceVersions.validate(sourceConfig);
                if (!(sourceConfig.get(SourceVersions.KEY) instanceof List<?> links) || links.size() != 1
                        || SourceVersions.anchor(sourceConfig, "EXTERNAL_DATASOURCE", config.getDatasourceId()) == null)
                    throw new IllegalArgumentException("接口的来源版本与所属数据源不匹配");
                datasource = versions.apiDatasource(config, datasource, null);
            }
            RuleDataObject requestObject = config.getRequestObjectId() == null ? null
                    : dataObjectMapper.selectById(config.getRequestObjectId());
            RuleDataObject responseObject = config.getResponseObjectId() == null ? null
                    : dataObjectMapper.selectById(config.getResponseObjectId());
            ExternalApiConfigValidator.validateReferences(config, datasource, requestObject, responseObject);
            if (config.getExecutionConfig() != null && variableService != null) {
                com.hengshucredit.rule.server.service.ExternalApiExecutionConfig.bindReferences(
                        JSON.parseObject(config.getExecutionConfig()), variableService.buildRefScriptNameMap(datasource.getProjectId()));
                com.hengshucredit.rule.server.service.ExternalApiAuthConfig.validate(config.getAuthApiConfig(), variableService.buildRefScriptNameMap(datasource.getProjectId()));
            }
            if (fieldValidationService != null) {
                Long projectId = datasource == null || "GLOBAL".equalsIgnoreCase(datasource.getScope())
                        ? 0L : datasource.getProjectId();
                fieldValidationService.validateApiConfiguration(projectId, config);
            }
        } catch (RuntimeException e) {
            issues.add(GovernanceIssue.error("EXTERNAL_API_CONFIG_INVALID", e.getMessage(),
                    GovernanceResourceTypes.EXTERNAL_API, null, "$"));
        }
        return issues;
    }

    /**
     * 正式写入外数接口后按实际状态同步计费，工作区、投影恢复和独立发布跳过计费同步。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    public AppliedResource apply(ApprovalApplyContext context) {
        AppliedResource applied = super.apply(context);
        if (context.draftWrite() || context.projectionOnly()) return applied;
        RuleExternalApiConfig api = JSON.parseObject(JSON.toJSONString(secrets.restore(context.snapshot())), RuleExternalApiConfig.class);
        api.setId(applied.resourceId());
        api.setStatus("ACTIVE".equals(applied.effectiveStatus()) ? 1 : 0);
        if (billingService != null && !context.isolatedPublication()) billingService.syncApiBilling(api, datasourceMapper.selectById(api.getDatasourceId()));
        return applied;
    }
}
