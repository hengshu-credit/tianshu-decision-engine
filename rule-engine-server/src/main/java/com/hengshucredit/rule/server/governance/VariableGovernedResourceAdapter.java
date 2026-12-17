package com.hengshucredit.rule.server.governance;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.model.entity.RuleVariableOption;
import com.hengshucredit.rule.server.mapper.RuleVariableMapper;
import com.hengshucredit.rule.server.mapper.RuleVariableOptionMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper;

import jakarta.annotation.Resource;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 变量及其选项的治理入口，负责来源校验、对象引用定位和系统常量身份保护。
 */
public class VariableGovernedResourceAdapter
        extends AggregateEntityGovernedResourceAdapter<RuleVariable> {

    private final RuleVariableOptionMapper optionMapper;
    private final VariableSourceReferenceValidator sourceValidator;
    private final SimpleEntityGovernedResourceAdapter.EntityStore<RuleVariable> variableStore;

    @jakarta.annotation.Resource @org.springframework.context.annotation.Lazy
    private com.hengshucredit.rule.server.testdata.TestDataCatalog mockCatalog;
    @Resource
    private RuleDataObjectFieldMapper dataObjectFieldMapper;

    /**
     * 兼容只处理变量及选项而未提供来源校验器的调用方。
     *
     * @param store 业务实体读写接口
     * @param optionMapper 字段选项读写接口
     * @param secretCodec 快照凭据加解密组件
     */
    public VariableGovernedResourceAdapter(
            SimpleEntityGovernedResourceAdapter.EntityStore<RuleVariable>
                    store,
            RuleVariableOptionMapper optionMapper,
            GovernanceSecretCodec secretCodec) {
        this(store, optionMapper, secretCodec, null);
    }

    /**
     * 配置变量字段、枚举选项及来源的统一治理检查。
     *
     * @param store 业务实体读写接口
     * @param optionMapper 字段选项读写接口
     * @param secretCodec 快照凭据加解密组件
     * @param sourceValidator 变量来源校验器
     */
    public VariableGovernedResourceAdapter(
            SimpleEntityGovernedResourceAdapter.EntityStore<RuleVariable>
                    store,
            RuleVariableOptionMapper optionMapper,
            GovernanceSecretCodec secretCodec,
            VariableSourceReferenceValidator sourceValidator) {
        super(new SimpleEntityGovernedResourceAdapter<>(
                GovernanceResourceTypes.VARIABLE,
                RuleVariable.class,
                store,
                RuleVariable::getId,
                RuleVariable::setId,
                RuleVariable::getStatus,
                RuleVariable::setStatus,
                Set.of("varCode", "varLabel", "varType"),
                Set.of(),
                secretCodec));
        this.optionMapper = optionMapper;
        this.sourceValidator = sourceValidator;
        this.variableStore = store;
    }

    /**
     * 拒绝创建引擎内部字段或伪造系统常量身份，有主键时同时检查库内身份。
     *
     * @param draft 待处理的资源草稿快照
     * @return 供审批比对和应用的配置快照
     */
    @Override
    public ResourceSnapshot normalizeDraft(ResourceSnapshot draft) {
        var value = JSON.parseObject(draft.snapshotJson());
        if ("ENGINE".equals(value.getString("varSource"))) throw new IllegalArgumentException("引擎内部字段不能通过业务配置创建或修改");
        Long id = value.getLong("id");
        if (id != null) com.hengshucredit.rule.server.service.SystemConstantPolicy.requireMutable(variableStore.load(id));
        if (Boolean.TRUE.equals(value.getBoolean("systemConstant"))) throw new IllegalArgumentException("系统常量身份不能通过业务配置创建或修改");
        return super.normalizeDraft(draft);
    }

    /**
     * 写入时按目标主键复核系统常量保护，防止通过修改草稿标志绕过。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    public AppliedResource apply(ApprovalApplyContext context) {
        if (context.resourceId() != null) com.hengshucredit.rule.server.service.SystemConstantPolicy.requireMutable(variableStore.load(context.resourceId()));
        return super.apply(context);
    }

    /**
     * 收集变量取值依赖并将普通对象字段归到所属对象。
     *
     * @param draft 待处理的资源草稿快照
     * @return 带引用路径和目标主键的依赖列表
     */
    @Override
    public List<ResourceDependencyRef> collectDependencies(ResourceSnapshot draft) {
        return DataObjectGovernanceReferences.owners(super.collectDependencies(draft), dataObjectFieldMapper);
    }

    /**
     * 按排序号和主键将变量的全部选项写入聚合快照。
     *
     * @param resourceId 业务资源主键
     * @param snapshot 本次操作的资源快照
     */
    @Override
    protected void enrichSnapshot(Long resourceId,
                                  Map<String, Object> snapshot) {
        snapshot.put("options", optionMapper.selectList(
                new LambdaQueryWrapper<RuleVariableOption>()
                        .eq(RuleVariableOption::getVariableId,
                                resourceId)
                        .orderByAsc(RuleVariableOption::getSortOrder)
                        .orderByAsc(RuleVariableOption::getId)));
    }

    /**
     * 判断选项引用是否只是变量内部归属。
     *
     * @param dependency 待判断的资源引用
     * @return 仅选项中的 variableId 归属路径返回 true
     */
    @Override
    protected boolean isOwnershipReference(
            ResourceDependencyRef dependency) {
        return isCollectionOwnershipReference(
                dependency, "options", "variableId");
    }

    /**
     * 停用或删除时忽略旧来源配置失效的问题，其他校验仍保留。
     *
     * @param draft 待处理的资源草稿快照
     * @param action 本次申请的生命周期动作
     * @return 预检问题列表，通过时为空
     */
    @Override
    public List<GovernanceIssue> validate(ResourceSnapshot draft,
                                          String action) {
        List<GovernanceIssue> issues = super.validate(draft);
        if (!"DISABLE".equalsIgnoreCase(action)
                && !"DELETE".equalsIgnoreCase(action)) {
            return issues;
        }
        return issues.stream()
                .filter(issue -> !isSourceValidationIssue(issue))
                .toList();
    }

    /**
     * 校验变量样例所用规则、用例绑定和取值来源。
     *
     * @param snapshot 本次操作的资源快照
     * @param issues 接收校验问题的列表
     */
    @Override
    protected void validateAggregate(Map<String, Object> snapshot,
                                     List<GovernanceIssue> issues) {
        if (sourceValidator == null) {
            return;
        }
        RuleVariable variable = JSON.parseObject(
                JSON.toJSONString(snapshot), RuleVariable.class);
        if ((variable.getExampleMode() != null || variable.getMockRuleId() != null) && !mockCatalog.validExample(variable.getExampleMode(), variable.getMockRuleId(), variable.getVarType(), variable.getProjectId(), variable.getExampleCaseBinding()))
            issues.add(GovernanceIssue.error("MOCK_RULE_INVALID", "请检查变量示例的规则、用例路径与数据类型", "VARIABLE", variable.getId(), "$.mockRuleId"));
        issues.addAll(sourceValidator.validate(variable));
    }

    /**
     * 区分可在停用或删除时忽略的取值来源问题。
     *
     * @param issue 变量预检中的单条问题
     * @return 属于来源配置或作用范围问题时为 true
     */
    private boolean isSourceValidationIssue(GovernanceIssue issue) {
        return issue != null && issue.code() != null
                && (issue.code().startsWith("VARIABLE_SOURCE_")
                || "VARIABLE_SCOPE_INVALID".equals(issue.code()));
    }

    /**
     * 按普通发布方式重建变量选项。
     *
     * @param resourceId 业务资源主键
     * @param snapshot 本次操作的资源快照
     */
    @Override
    protected void applyAggregate(Long resourceId,
                                  Map<String, Object> snapshot) {
        applyOptions(resourceId, snapshot, false);
    }

    /**
     * 根据版本复用策略同步变量选项，保留主记录的应用结果。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @param applied 主记录的实际写入结果
     * @param snapshot 本次操作的资源快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    protected AppliedResource applyAggregateWithResult(ApprovalApplyContext context, AppliedResource applied, Map<String, Object> snapshot) {
        applyOptions(applied.resourceId(), snapshot, context.reuseVersion());
        return applied;
    }

    /**
     * 替换变量原有选项并按快照次序重新编号，历史主键被其他变量占用时拒绝复用。
     *
     * @param resourceId 业务资源主键
     * @param snapshot 本次操作的资源快照
     * @param reuse 是否保留历史版本中的主键
     */
    private void applyOptions(Long resourceId, Map<String, Object> snapshot, boolean reuse) {
        optionMapper.delete(new LambdaQueryWrapper<RuleVariableOption>()
                .eq(RuleVariableOption::getVariableId, resourceId));
        List<RuleVariableOption> options = JSON.parseArray(
                JSON.toJSONString(snapshot.get("options")),
                RuleVariableOption.class);
        if (options == null) {
            return;
        }
        for (int index = 0; index < options.size(); index++) {
            RuleVariableOption option = options.get(index);
            if (reuse && option.getId() != null && optionMapper.selectById(option.getId()) != null)
                throw new IllegalArgumentException("历史选项 ID 已被其他变量占用，不能复用原版本");
            if (!reuse) option.setId(null);
            option.setVariableId(resourceId);
            option.setSortOrder(index);
            optionMapper.insert(option);
        }
    }
}
