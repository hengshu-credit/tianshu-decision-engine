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

/**
 * 统一装配各类治理适配器，将业务表读写、身份字段、依赖查询及发布后的操作绑定到对应资源类型。
 */
@Configuration
public class GovernanceResourceAdapterConfiguration {
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.security.ConsoleProjectAccess consoleProjects;
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.security.ConsoleDataWriteInterceptor consoleWrites;

    /**
     * 装配变量治理，统一保存枚举选项并校验取值来源。
     *
     * @param mapper 对应业务表的读写接口
     * @param optionMapper 变量枚举选项读写接口
     * @param secretCodec 快照凭据加解密组件
     * @param sourceValidator 变量来源校验器
     * @return 供统一审批按资源类型定位的适配器
     */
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

    /**
     * 装配对象、字段及选项的整体审批，复用变量和对象查询核实引用。
     *
     * @param mapper 对应业务表的读写接口
     * @param fieldMapper 数据对象字段读写接口
     * @param optionMapper 对象字段选项读写接口
     * @param secretCodec 快照凭据加解密组件
     * @param variableMapper 变量定义查询接口
     * @return 供统一审批按资源类型定位的适配器
     */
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

    /**
     * 将模型正文和输入输出字段纳入同一审批适配器。
     *
     * @param mapper 对应业务表的读写接口
     * @param inputMapper 输入字段读写接口
     * @param outputMapper 输出字段读写接口
     * @param secretCodec 快照凭据加解密组件
     * @return 供统一审批按资源类型定位的适配器
     */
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

    /**
     * 为外数来源治理连接凭据保护及下属接口清理逻辑。
     *
     * @param mapper 对应业务表的读写接口
     * @param secretCodec 快照凭据加解密组件
     * @param apiConfigService 关联外数接口管理服务
     * @return 供统一审批按资源类型定位的适配器
     */
    @Bean
    public GovernedResourceAdapter externalDatasourceGovernanceAdapter(
            RuleExternalDatasourceMapper mapper,
            GovernanceSecretCodec secretCodec,
            RuleExternalApiConfigService apiConfigService) {
        return new ExternalDatasourceGovernedResourceAdapter(store(mapper), apiConfigService, secretCodec);
    }

    /**
     * 配置外数接口审批所需的数据源和请求响应对象查询。
     *
     * @param mapper 对应业务表的读写接口
     * @param secretCodec 快照凭据加解密组件
     * @param datasourceMapper 外数来源查询接口
     * @param dataObjectMapper 数据对象查询接口
     * @return 供统一审批按资源类型定位的适配器
     */
    @Bean
    public GovernedResourceAdapter externalApiGovernanceAdapter(
            RuleExternalApiConfigMapper mapper,
            GovernanceSecretCodec secretCodec,
            RuleExternalDatasourceMapper datasourceMapper,
            RuleDataObjectMapper dataObjectMapper) {
        return new ExternalApiGovernedResourceAdapter(store(mapper), secretCodec,
                datasourceMapper, dataObjectMapper);
    }

    /**
     * 在数据库数据源生效后通过适配器通知本机连接池更新。
     *
     * @param mapper 对应业务表的读写接口
     * @param secretCodec 快照凭据加解密组件
     * @param pools 本机连接池管理组件
     * @return 供统一审批按资源类型定位的适配器
     */
    @Bean
    public GovernedResourceAdapter databaseGovernanceAdapter(
            RuleDbDatasourceMapper mapper,
            GovernanceSecretCodec secretCodec,
            DBConnectPools pools) {
        return new DatabaseGovernedResourceAdapter(store(mapper), secretCodec, pools);
    }

    /**
     * 配置 SFTP 凭据保护与生效后的连接池刷新。
     *
     * @param mapper 对应业务表的读写接口
     * @param secretCodec 快照凭据加解密组件
     * @param pools 本机连接池管理组件
     * @return 供统一审批按资源类型定位的适配器
     */
    @Bean
    public GovernedResourceAdapter sftpGovernanceAdapter(
            RuleSftpDatasourceMapper mapper,
            GovernanceSecretCodec secretCodec,
            SftpConnectPools pools) {
        return new SftpGovernedResourceAdapter(store(mapper), secretCodec, pools);
    }

    /**
     * 将函数审批接入原生方法目录校验和客户端推送。
     *
     * @param mapper 对应业务表的读写接口
     * @param secretCodec 快照凭据加解密组件
     * @param functionPushService 函数变更推送服务
     * @param methodCatalogService 原生函数方法目录
     * @return 供统一审批按资源类型定位的适配器
     */
    @Bean
    public GovernedResourceAdapter functionGovernanceAdapter(
            RuleFunctionMapper mapper,
            GovernanceSecretCodec secretCodec,
            RuleFunctionPushService functionPushService,
            FunctionMethodCatalogService methodCatalogService) {
        return new FunctionGovernedResourceAdapter(
                store(mapper), secretCodec, functionPushService, methodCatalogService);
    }

    /**
     * 将规则的草稿、设计内容、字段契约和生命周期操作接入统一审批。
     *
     * @param mapper 对应业务表的读写接口
     * @param secretCodec 快照凭据加解密组件
     * @param lifecycleService 规则生命周期服务
     * @param draftService 规则草稿管理服务
     * @param contentMapper 规则设计内容读写接口
     * @param inputMapper 输入字段读写接口
     * @param outputMapper 输出字段读写接口
     * @param dataObjectFieldMapper 数据对象字段查询接口
     * @return 供统一审批按资源类型定位的适配器
     */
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

    /**
     * 为全局规则授权项目的绑定关系注册独立审批入口。
     *
     * @param refMapper 项目规则绑定读写接口
     * @param definitionMapper 规则定义读写接口
     * @param projectMapper 项目归属查询接口
     * @return 供统一审批按资源类型定位的适配器
     */
    @Bean
    public GovernedResourceAdapter ruleProjectBindingGovernanceAdapter(
            RuleDefinitionRefMapper refMapper,
            RuleDefinitionMapper definitionMapper,
            RuleProjectMapper projectMapper) {
        return new RuleProjectBindingGovernedResourceAdapter(
                refMapper, definitionMapper, projectMapper);
    }

    /**
     * 为名单库配置所属项目核验和状态写入。
     *
     * @param mapper 对应业务表的读写接口
     * @param projectMapper 项目归属查询接口
     * @return 供统一审批按资源类型定位的适配器
     */
    @Bean
    public GovernedResourceAdapter listLibraryGovernanceAdapter(
            RuleListLibraryMapper mapper,
            RuleProjectMapper projectMapper) {
        return new RuleListLibraryGovernedResourceAdapter(
                mapper, projectMapper);
    }

    /**
     * 为名单记录批次接入整批复核与执行逻辑。
     *
     * @param batchService 名单批次审批服务
     * @return 供统一审批按资源类型定位的适配器
     */
    @Bean
    public GovernedResourceAdapter listRecordBatchGovernanceAdapter(
            RuleListChangeBatchService batchService) {
        return new RuleListRecordBatchGovernedResourceAdapter(
                batchService);
    }

    /**
     * 注册字段校验规则的归属与下游引用检查。
     *
     * @param mapper 对应业务表的读写接口
     * @param projectMapper 项目归属查询接口
     * @param inputFieldMapper 规则输入字段查询接口
     * @return 供统一审批按资源类型定位的适配器
     */
    @Bean
    public GovernedResourceAdapter fieldValidationGovernanceAdapter(
            RuleFieldValidationMapper mapper,
            RuleProjectMapper projectMapper,
            RuleDefinitionInputFieldMapper inputFieldMapper) {
        return new FieldValidationGovernedResourceAdapter(
                mapper, projectMapper, inputFieldMapper);
    }

    /**
     * 为计费配置提供规则、接口和数据库等目标的可见性校验。
     *
     * @param mapper 对应业务表的读写接口
     * @param projectMapper 项目归属查询接口
     * @param definitionMapper 规则定义读写接口
     * @param definitionRefMapper 全局规则项目绑定查询接口
     * @param apiMapper 外数接口查询接口
     * @param externalDatasourceMapper 外数来源查询接口
     * @param dbMapper 数据库数据源查询接口
     * @return 供统一审批按资源类型定位的适配器
     */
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

    /**
     * 为实验主记录和分组配置整体版本管理。
     *
     * @param mapper 对应业务表的读写接口
     * @param groupMapper 实验组读写接口
     * @param secretCodec 快照凭据加解密组件
     * @return 供统一审批按资源类型定位的适配器
     */
    @Bean
    public GovernedResourceAdapter experimentGovernanceAdapter(
            RuleExperimentMapper mapper,
            RuleExperimentGroupMapper groupMapper,
            GovernanceSecretCodec secretCodec) {
        return new ExperimentGovernedResourceAdapter(
                store(mapper), groupMapper, secretCodec);
    }

    /**
     * 为项目配置主键、状态与编码及名称必填约束。
     *
     * @param mapper 对应业务表的读写接口
     * @param secretCodec 快照凭据加解密组件
     * @return 供统一审批按资源类型定位的适配器
     */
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

    /**
     * 通过主键、状态访问器和字段约束组装单表治理适配器。
     *
     * @param <T> 业务表实体类型
     * @param resourceType 治理资源类型
     * @param entityType 实体反序列化所需的类型
     * @param mapper 对应业务表的读写接口
     * @param idGetter 读取资源主键的函数
     * @param idSetter 写入资源主键的回调
     * @param statusGetter 读取业务状态的函数
     * @param statusSetter 设置业务状态的回调
     * @param requiredKeys 必须填写的业务字段名
     * @param secretKeys 需要单独保护的凭据字段名
     * @param secretCodec 快照凭据加解密组件
     * @return 供统一审批按资源类型定位的适配器
     */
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

    /**
     * 将 MyBatis 映射器包装为治理所需的业务实体存储接口。
     *
     * @param <T> 业务表实体类型
     * @param mapper 对应业务表的读写接口
     * @return 提供按 ID 查找、新增、更新和投影恢复的实现
     */
    private <T> SimpleEntityGovernedResourceAdapter.EntityStore<T>
    store(BaseMapper<T> mapper) {
        return new SimpleEntityGovernedResourceAdapter.EntityStore<>() {
            /**
             * 按业务主键读取当前实体。
             *
             * @param id 业务资源主键
             * @return 当前业务记录，未找到时为空
             */
            @Override
            public T load(Long id) {
                return mapper.selectById(id);
            }

            /**
             * 新增业务记录时清除可伪造的内置身份，创建项目成功后同步授予创建者权限。
             *
             * @param entity 待写入的业务实体
             */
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

            /**
             * 按主键更新单条记录，函数使用专用实现更新逻辑，行数异常时报告并发修改。
             *
             * @param entity 待写入的业务实体
             */
            @Override
            public void update(T entity) {
                int updated = mapper instanceof RuleFunctionMapper functions && entity instanceof RuleFunction function
                        ? functions.updateImplementation(function) : mapper.updateById(entity);
                if (updated != 1) {
                    throw new IllegalStateException(
                            "资源不存在或已被并发修改");
                }
            }

            /**
             * 按完整版本恢复业务字段，显式清空可空值，排除系统身份、令牌及未加载的模型正文。
             *
             * @param entity 待写入的业务实体
             */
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
                        // Wrapper 参数必须沿用实体字段的映射，密文列不可退化为普通字符串写入。
                        update.set(field.getColumn(), bean.getPropertyValue(field.getProperty()), field.getMapping());
                }
                if (mapper.update(null, update) != 1) throw new IllegalStateException("生产版本投影恢复失败");
            }
        };
    }
}
