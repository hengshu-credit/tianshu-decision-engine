package com.hengshucredit.rule.server.governance;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.core.function.FunctionParameterContract;
import com.hengshucredit.rule.core.function.FunctionScriptContract;
import com.hengshucredit.rule.model.dto.RulePushMessage;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.server.publish.RuleFunctionPushService;
import com.hengshucredit.rule.server.service.FunctionMethodCatalogService;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 函数治理适配器，提交前核实脚本声明或精确原生签名，正式写入后按作用范围更新客户端并登记版本。
 */
public class FunctionGovernedResourceAdapter
        implements GovernedResourceAdapter {

    private final SimpleEntityGovernedResourceAdapter<RuleFunction> delegate;
    private final RuleFunctionPushService functionPushService;
    private final FunctionMethodCatalogService methodCatalogService;
    @jakarta.annotation.Resource @org.springframework.context.annotation.Lazy
    private com.hengshucredit.rule.server.service.RuleFunctionService functionService;

    /**
     * 为函数治理绑定推送服务与本机原生方法目录。
     *
     * @param store 业务实体读写接口
     * @param secretCodec 快照凭据加解密组件
     * @param functionPushService 函数变更推送服务
     * @param methodCatalogService 原生方法授权及签名核验服务
     */
    public FunctionGovernedResourceAdapter(
            SimpleEntityGovernedResourceAdapter.EntityStore<RuleFunction>
                    store,
            GovernanceSecretCodec secretCodec,
            RuleFunctionPushService functionPushService,
            FunctionMethodCatalogService methodCatalogService) {
        this.delegate = new SimpleEntityGovernedResourceAdapter<>(
                GovernanceResourceTypes.FUNCTION,
                RuleFunction.class,
                store,
                RuleFunction::getId,
                RuleFunction::setId,
                RuleFunction::getStatus,
                RuleFunction::setStatus,
                Set.of("funcCode", "funcName", "implType"),
                Set.of(), secretCodec);
        this.functionPushService = functionPushService;
        this.methodCatalogService = methodCatalogService;
    }

    /**
     * 查询函数适配器在统一审批注册表中的类型。
     *
     * @return 函数资源类型码
     */
    @Override
    public String resourceType() {
        return delegate.resourceType();
    }

    /**
     * 按函数主键加载当前业务配置，复用单实体快照规则。
     *
     * @param resourceId 业务资源主键
     * @return 供审批比对和应用的配置快照
     */
    @Override
    public ResourceSnapshot loadEffective(Long resourceId) {
        return delegate.loadEffective(resourceId);
    }

    /**
     * 检查原生权限并预先构造推送内容，再整理函数草稿。
     *
     * @param draft 待处理的资源草稿快照
     * @return 供审批比对和应用的配置快照
     */
    @Override
    public ResourceSnapshot normalizeDraft(ResourceSnapshot draft) {
        RuleFunction function = function(draft);
        if (methodCatalogService != null) methodCatalogService.requireNativePermission(function);
        functionPushService.prepare(function, "FUNC_UPDATE");
        return delegate.normalizeDraft(snapshot(draft, function));
    }

    /**
     * 汇总函数通用字段与具体实现绑定的校验结果。
     *
     * @param draft 待处理的资源草稿快照
     * @return 预检问题列表，通过时为空
     */
    @Override
    public List<GovernanceIssue> validate(ResourceSnapshot draft) {
        List<GovernanceIssue> issues = new ArrayList<>(delegate.validate(draft));
        issues.addAll(bindingIssues(function(draft)));
        return issues;
    }

    /**
     * 校验脚本声明或精确原生签名及返回类型，区分目标不可用、旧签名警告与阻断错误。
     *
     * @param function 待检查的函数定义
     * @return 预检问题列表，通过时为空
     */
    private List<GovernanceIssue> bindingIssues(RuleFunction function) {
        try {
            FunctionParameterContract.parse(function.getParamsJson());
            if ("SCRIPT".equals(function.getImplType())) {
                FunctionScriptContract.validate(function.getFuncCode(), function.getImplScript(), function.getParamsJson());
                return List.of();
            }
            if (!"JAVA".equals(function.getImplType()) && !"BEAN".equals(function.getImplType())) {
                throw new IllegalArgumentException("函数实现方式必须是 SCRIPT、JAVA 或 BEAN");
            }
            var catalog = methodCatalogService.inspect(function);
            if ("UNAVAILABLE".equals(catalog.status())) {
                return List.of(new GovernanceIssue("WARNING", "FUNCTION_TARGET_UNVERIFIED", catalog.message(),
                        resourceType(), function.getId(), "$.implMethod", null,
                        "目标运行端方法尚未验证", "在目标运行端部署相同实现并验证精确签名后再使用"));
            }
            if (!catalog.valid()) throw new IllegalArgumentException(catalog.message());
            var selected = catalog.methods().stream()
                    .filter(method -> java.util.Objects.equals(method.signature(), catalog.signature()))
                    .findFirst().orElse(null);
            if (selected != null && function.getReturnType() != null && !function.getReturnType().isBlank()) {
                String declared = function.getReturnType().trim().toUpperCase(java.util.Locale.ROOT);
                String actual = methodCatalogService.suggestedBusinessType(selected.returnJavaType());
                boolean numeric = ("NUMBER".equals(declared) || "DOUBLE".equals(declared)) && "NUMBER".equals(actual);
                if (!"OBJECT".equals(declared) && !numeric && !declared.equals(actual)) {
                    throw new IllegalArgumentException("函数返回类型 " + declared + " 与实际方法返回类型 " + selected.returnJavaType() + " 不匹配");
                }
            }
            if (catalog.legacySignature()) {
                return List.of(new GovernanceIssue("WARNING", "FUNCTION_LEGACY_SIGNATURE",
                        "当前按旧类型映射绑定 " + catalog.signature() + "；选择具体方法后可保存精确签名",
                        resourceType(), function.getId(), "$.paramsJson", null,
                        "沿用旧方法参数映射", "核对实际签名，不会自动变更历史绑定"));
            }
            return List.of();
        } catch (IllegalArgumentException error) {
            String code = "SCRIPT".equals(function.getImplType())
                    ? "FUNCTION_DEFINITION_INVALID" : "FUNCTION_METHOD_SIGNATURE_INVALID";
            return List.of(GovernanceIssue.error(code, error.getMessage(),
                    resourceType(), function.getId(), "SCRIPT".equals(function.getImplType()) ? "$.implScript" : "$.paramsJson"));
        }
    }

    /**
     * 从函数参数等配置中提取受管资源引用。
     *
     * @param draft 待处理的资源草稿快照
     * @return 带引用路径和目标主键的依赖列表
     */
    @Override
    public List<ResourceDependencyRef> collectDependencies(
            ResourceSnapshot draft) {
        return delegate.collectDependencies(draft);
    }

    /**
     * 比较函数签名、实现等治理字段。
     *
     * @param left 变更前的快照
     * @param right 变更后的快照
     * @return 按配置路径列出的变化
     */
    @Override
    public ResourceDiff diff(ResourceSnapshot left,
                             ResourceSnapshot right) {
        return delegate.diff(left, right);
    }

    /**
     * 写入前复核可用函数的绑定，成功后记录版本，独立发布跳过对当前客户端的推送。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    public AppliedResource apply(ApprovalApplyContext context) {
        if (context.draftWrite() || context.projectionOnly()) return delegate.apply(context);
        RuleFunction function = function(context.snapshot());
        if (java.util.Set.of("CREATE", "ENABLE", "RESTORE").contains(context.action())) function.setStatus(1);
        else if ("DISABLE".equals(context.action())) function.setStatus(0);
        else if ("DELETE".equals(context.action())) function.setStatus(-1);
        if (!"DELETE".equalsIgnoreCase(context.action()) && !"DISABLE".equalsIgnoreCase(context.action())) {
            var error = bindingIssues(function).stream().filter(GovernanceIssue::isError).findFirst();
            if (error.isPresent()) throw new IllegalArgumentException(error.get().message());
        }
        String action = Set.of("DELETE", "DISABLE").contains(context.action())
                ? "FUNC_DELETE" : "FUNC_UPDATE";
        RulePushMessage message = functionPushService.prepare(function,
                action);
        ResourceSnapshot normalized = delegate.normalizeDraft(
                snapshot(context.snapshot(), function));
        AppliedResource applied = delegate.apply(new ApprovalApplyContext(
                context.requestId(), context.resourceId(),
                context.nextVersionNo(), context.action(), normalized,
                context.actor(), context.sourceVersionId()));
        if (!context.isolatedPublication()) functionPushService.push(message);
        if (functionService != null && !context.selectingLatest()) {
            int number = functionService.recordAppliedVersion(applied.resourceId(), context.reuseVersion() ? context.nextVersionNo() : null,
                    "审批 " + context.requestId(), context.actor());
            return new AppliedResource(applied.resourceId(), number, applied.effectiveStatus(), applied.artifactId());
        }
        return applied;
    }

    /**
     * 判断函数能否先写入未生效工作区。
     *
     * @return 支持草稿工作区
     */
    @Override
    public boolean supportsDraftWorkspace() { return true; }

    /**
     * 将审批快照中的业务配置还原为函数实体。
     *
     * @param snapshot 本次操作的资源快照
     * @return 可供绑定和发布检查的函数定义
     */
    private RuleFunction function(ResourceSnapshot snapshot) {
        RuleFunction function = JSON.parseObject(snapshot.snapshotJson(),
                RuleFunction.class);
        if (function == null) {
            throw new IllegalArgumentException("函数审批快照无效");
        }
        return function;
    }

    /**
     * 替换函数正文并保留原快照状态和凭据保护信息。
     *
     * @param original 原始资源快照
     * @param function 待检查的函数定义
     * @return 供审批比对和应用的配置快照
     */
    private ResourceSnapshot snapshot(ResourceSnapshot original,
                                      RuleFunction function) {
        return new ResourceSnapshot(JSON.toJSONString(function),
                original.effectiveStatus(),
                original.secretPayloadCiphertext(),
                original.secretDigest());
    }
}
