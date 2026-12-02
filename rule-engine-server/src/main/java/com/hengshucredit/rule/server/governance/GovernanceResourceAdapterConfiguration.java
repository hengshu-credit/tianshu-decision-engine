package com.hengshucredit.rule.server.governance;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleDataObject;
import com.hengshucredit.rule.server.mapper.RuleBillingConfigMapper;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleExperiment;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.server.mapper.RuleDataObjectMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldOptionMapper;
import com.hengshucredit.rule.server.mapper.RuleDbDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionContentMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionInputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionOutputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionRefMapper;
import com.hengshucredit.rule.server.mapper.RuleExperimentMapper;
import com.hengshucredit.rule.server.mapper.RuleExperimentGroupMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalApiConfigMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleFieldValidationMapper;
import com.hengshucredit.rule.server.mapper.RuleFunctionMapper;
import com.hengshucredit.rule.server.mapper.RuleModelInputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleModelMapper;
import com.hengshucredit.rule.server.mapper.RuleModelOutputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleListLibraryMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import com.hengshucredit.rule.server.mapper.RuleVariableMapper;
import com.hengshucredit.rule.server.service.RuleExternalApiConfigService;
import com.hengshucredit.rule.server.service.FunctionMethodCatalogService;
import com.hengshucredit.rule.server.service.DBConnectPools;
import com.hengshucredit.rule.server.service.SftpConnectPools;
import com.hengshucredit.rule.server.mapper.RuleSftpDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleVariableOptionMapper;
import com.hengshucredit.rule.server.service.RuleLifecycleService;
import com.hengshucredit.rule.server.service.RuleDraftService;
import com.hengshucredit.rule.server.service.RuleListChangeBatchService;
import com.hengshucredit.rule.server.publish.RuleFunctionPushService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;

@Configuration
public class GovernanceResourceAdapterConfiguration {
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.security.ConsoleProjectAccess consoleProjects;
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.security.ConsoleDataWriteInterceptor consoleWrites;

    @Bean
    public GovernedResourceAdapter variableGovernanceAdapter(
            RuleVariableMapper mapper,
            RuleVariableOptionMapper optionMapper,
            GovernanceSecretCodec secretCodec,
            VariableSourceReferenceValidator sourceValidator) {
        return new VariableGovernedResourceAdapter(
                store(mapper), optionMapper, secretCodec,
                sourceValidator);
    }

    @Bean
    public GovernedResourceAdapter dataObjectGovernanceAdapter(
            RuleDataObjectMapper mapper,
            RuleDataObjectFieldMapper fieldMapper,
            RuleDataObjectFieldOptionMapper optionMapper,
            GovernanceSecretCodec secretCodec,
            RuleVariableMapper variableMapper) {
        return new DataObjectGovernedResourceAdapter(
                store(mapper), fieldMapper, optionMapper,
                secretCodec, variableMapper, mapper);
    }

    @Bean
    public GovernedResourceAdapter modelGovernanceAdapter(
            RuleModelMapper mapper,
            RuleModelInputFieldMapper inputMapper,
            RuleModelOutputFieldMapper outputMapper,
            GovernanceSecretCodec secretCodec) {
        return new ModelGovernedResourceAdapter(
                store(mapper), inputMapper, outputMapper,
                secretCodec);
    }

    @Bean
    public GovernedResourceAdapter externalDatasourceGovernanceAdapter(
            RuleExternalDatasourceMapper mapper,
            GovernanceSecretCodec secretCodec,
            RuleExternalApiConfigService apiConfigService) {
        return new ExternalDatasourceGovernedResourceAdapter(store(mapper), apiConfigService, secretCodec);
    }

    @Bean
    public GovernedResourceAdapter externalApiGovernanceAdapter(
            RuleExternalApiConfigMapper mapper,
            GovernanceSecretCodec secretCodec,
            RuleExternalDatasourceMapper datasourceMapper,
            RuleDataObjectMapper dataObjectMapper) {
        return new ExternalApiGovernedResourceAdapter(store(mapper), secretCodec,
                datasourceMapper, dataObjectMapper);
    }

    @Bean
    public GovernedResourceAdapter databaseGovernanceAdapter(
            RuleDbDatasourceMapper mapper,
            GovernanceSecretCodec secretCodec,
            DBConnectPools pools) {
        return new DatabaseGovernedResourceAdapter(store(mapper), secretCodec, pools);
    }

    @Bean
    public GovernedResourceAdapter sftpGovernanceAdapter(
            RuleSftpDatasourceMapper mapper,
            GovernanceSecretCodec secretCodec,
            SftpConnectPools pools) {
        return new SftpGovernedResourceAdapter(store(mapper), secretCodec, pools);
    }

    @Bean
    public GovernedResourceAdapter functionGovernanceAdapter(
            RuleFunctionMapper mapper,
            GovernanceSecretCodec secretCodec,
            RuleFunctionPushService functionPushService,
            FunctionMethodCatalogService methodCatalogService) {
        return new FunctionGovernedResourceAdapter(
                store(mapper), secretCodec, functionPushService, methodCatalogService);
    }

    @Bean
    public GovernedResourceAdapter ruleGovernanceAdapter(
            RuleDefinitionMapper mapper,
            GovernanceSecretCodec secretCodec,
            RuleLifecycleService lifecycleService,
            RuleDraftService draftService,
            RuleDefinitionContentMapper contentMapper,
            RuleDefinitionInputFieldMapper inputMapper,
            RuleDefinitionOutputFieldMapper outputMapper,
            RuleDataObjectFieldMapper dataObjectFieldMapper) {
        return new RuleGovernedResourceAdapter(
                store(mapper), secretCodec, lifecycleService,
                draftService,
                contentMapper, inputMapper, outputMapper,
                dataObjectFieldMapper);
    }

    @Bean
    public GovernedResourceAdapter ruleProjectBindingGovernanceAdapter(
            RuleDefinitionRefMapper refMapper,
            RuleDefinitionMapper definitionMapper,
            RuleProjectMapper projectMapper) {
        return new RuleProjectBindingGovernedResourceAdapter(
                refMapper, definitionMapper, projectMapper);
    }

    @Bean
    public GovernedResourceAdapter listLibraryGovernanceAdapter(
            RuleListLibraryMapper mapper,
            RuleProjectMapper projectMapper) {
        return new RuleListLibraryGovernedResourceAdapter(
                mapper, projectMapper);
    }

    @Bean
    public GovernedResourceAdapter listRecordBatchGovernanceAdapter(
            RuleListChangeBatchService batchService) {
        return new RuleListRecordBatchGovernedResourceAdapter(
                batchService);
    }

    @Bean
    public GovernedResourceAdapter fieldValidationGovernanceAdapter(
            RuleFieldValidationMapper mapper,
            RuleProjectMapper projectMapper,
            RuleDefinitionInputFieldMapper inputFieldMapper) {
        return new FieldValidationGovernedResourceAdapter(
                mapper, projectMapper, inputFieldMapper);
    }

    @Bean
    public GovernedResourceAdapter billingConfigGovernanceAdapter(
            RuleBillingConfigMapper mapper,
            RuleProjectMapper projectMapper,
            RuleDefinitionMapper definitionMapper,
            RuleDefinitionRefMapper definitionRefMapper,
            RuleExternalApiConfigMapper apiMapper,
            RuleExternalDatasourceMapper externalDatasourceMapper,
            RuleDbDatasourceMapper dbMapper) {
        return new BillingConfigGovernedResourceAdapter(
                mapper, projectMapper, definitionMapper,
                definitionRefMapper, apiMapper,
                externalDatasourceMapper, dbMapper);
    }

    @Bean
    public GovernedResourceAdapter experimentGovernanceAdapter(
            RuleExperimentMapper mapper,
            RuleExperimentGroupMapper groupMapper,
            GovernanceSecretCodec secretCodec) {
        return new ExperimentGovernedResourceAdapter(
                store(mapper), groupMapper, secretCodec);
    }

    @Bean
    public GovernedResourceAdapter projectGovernanceAdapter(
            RuleProjectMapper mapper,
            GovernanceSecretCodec secretCodec) {
        return adapter(GovernanceResourceTypes.PROJECT,
                RuleProject.class, mapper,
                RuleProject::getId, RuleProject::setId,
                RuleProject::getStatus,
                RuleProject::setStatus,
                Set.of("projectCode", "projectName"),
                Set.of(), secretCodec);
    }

    private <T> GovernedResourceAdapter adapter(
            String resourceType,
            Class<T> entityType,
            BaseMapper<T> mapper,
            Function<T, Long> idGetter,
            BiConsumer<T, Long> idSetter,
            Function<T, Integer> statusGetter,
            BiConsumer<T, Integer> statusSetter,
            Set<String> requiredKeys,
            Set<String> secretKeys,
            GovernanceSecretCodec secretCodec) {
        return new SimpleEntityGovernedResourceAdapter<>(
                resourceType, entityType, store(mapper),
                idGetter, idSetter, statusGetter, statusSetter,
                requiredKeys, secretKeys, secretCodec);
    }

    private <T> SimpleEntityGovernedResourceAdapter.EntityStore<T>
    store(BaseMapper<T> mapper) {
        return new SimpleEntityGovernedResourceAdapter.EntityStore<>() {
            @Override
            public T load(Long id) {
                return mapper.selectById(id);
            }

            @Override
            public void insert(T entity) {
                // 所有控制台、迁移和恢复创建的记录均为业务来源；客户端不能声明内置身份。
                if (entity instanceof RuleVariable value) value.setBuiltIn(false);
                if (entity instanceof RuleDataObject value) value.setBuiltIn(false);
                if (entity instanceof RuleFunction value) value.setBuiltIn(false);
                if (mapper.insert(entity) != 1) {
                    throw new IllegalStateException("资源创建失败");
                }
                if (entity instanceof RuleProject project && consoleProjects != null) consoleProjects.grantCreatedProject(project.getId());
            }

            @Override
            public void update(T entity) {
                int updated = mapper instanceof RuleFunctionMapper functions && entity instanceof RuleFunction function
                        ? functions.updateImplementation(function) : mapper.updateById(entity);
                if (updated != 1) {
                    throw new IllegalStateException(
                            "资源不存在或已被并发修改");
                }
            }

            @Override
            public void restore(T entity) {
                if (consoleWrites != null) consoleWrites.validateEntity(entity);
                // Immutable snapshots are complete: nulls must clear values written by another version.
                var table = com.baomidou.mybatisplus.core.metadata.TableInfoHelper.getTableInfo(entity.getClass());
                var bean = new org.springframework.beans.BeanWrapperImpl(entity);
                var update = new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<T>()
                        .eq(table.getKeyColumn(), bean.getPropertyValue(table.getKeyProperty()));
                for (var field : table.getFieldList()) {
                    if (entity instanceof RuleModel && "modelContent".equals(field.getProperty()) && bean.getPropertyValue("modelContent") == null) continue;
                    if (!Set.of("createTime", "updateTime", "accessToken", "builtIn", "systemConstant").contains(field.getProperty()))
                        update.set(field.getColumn(), bean.getPropertyValue(field.getProperty()));
                }
                if (mapper.update(null, update) != 1) throw new IllegalStateException("生产版本投影恢复失败");
            }
        };
    }
}
