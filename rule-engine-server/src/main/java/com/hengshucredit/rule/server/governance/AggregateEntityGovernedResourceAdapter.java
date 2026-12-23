package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.server.artifact.CanonicalJson;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 主表与多张子表共同构成生效配置时使用的治理适配器。协调主记录写入、子项同步和正式发布后的处理。
 *
 * @param <T> 聚合主记录的业务实体类型
 */
public abstract class AggregateEntityGovernedResourceAdapter<T>
        implements GovernedResourceAdapter {

    private final SimpleEntityGovernedResourceAdapter<T> rootAdapter;

    /**
     * 为带子表的资源复用主记录的审批读写流程。
     *
     * @param rootAdapter 负责主记录快照、校验与写入的适配器
     */
    protected AggregateEntityGovernedResourceAdapter(
            SimpleEntityGovernedResourceAdapter<T> rootAdapter) {
        this.rootAdapter = rootAdapter;
    }

    /**
     * 按主记录类型定位整个聚合的治理入口。
     *
     * @return 主记录适配器声明的类型
     */
    @Override
    public String resourceType() {
        return rootAdapter.resourceType();
    }

    /**
     * 判断主记录和子表能否先以未生效状态保存。
     *
     * @return 允许使用草稿工作区
     */
    @Override
    public boolean supportsDraftWorkspace() { return true; }

    /**
     * 读取生效主记录并补齐关联子项，保留原状态与受保护凭据。
     *
     * @param resourceId 业务资源主键
     * @return 供审批比对和应用的配置快照
     */
    @Override
    public ResourceSnapshot loadEffective(Long resourceId) {
        ResourceSnapshot root = rootAdapter.loadEffective(resourceId);
        Map<String, Object> aggregate =
                CanonicalJson.readMap(root.snapshotJson());
        enrichSnapshot(resourceId, aggregate);
        return rootAdapter.normalizeDraft(new ResourceSnapshot(
                CanonicalJson.write(aggregate),
                root.effectiveStatus(),
                root.secretPayloadCiphertext(),
                root.secretDigest()));
    }

    /**
     * 委托主记录适配器整理聚合草稿，统一字段与凭据处理。
     *
     * @param draft 待处理的资源草稿快照
     * @return 供审批比对和应用的配置快照
     */
    @Override
    public ResourceSnapshot normalizeDraft(ResourceSnapshot draft) {
        return rootAdapter.normalizeDraft(draft);
    }

    /**
     * 汇总主记录和各子项的业务校验结果。
     *
     * @param draft 待处理的资源草稿快照
     * @return 预检问题列表，通过时为空
     */
    @Override
    public List<GovernanceIssue> validate(ResourceSnapshot draft) {
        List<GovernanceIssue> issues =
                new ArrayList<>(rootAdapter.validate(draft));
        validateAggregate(CanonicalJson.readMap(
                draft.snapshotJson()), issues);
        return issues;
    }

    /**
     * 提取对外依赖，过滤子项指向自身所属主记录的内部关系。
     *
     * @param draft 待处理的资源草稿快照
     * @return 带引用路径和目标主键的依赖列表
     */
    @Override
    public List<ResourceDependencyRef> collectDependencies(
            ResourceSnapshot draft) {
        return rootAdapter.collectDependencies(draft).stream()
                .filter(dependency ->
                        !isOwnershipReference(dependency))
                .toList();
    }

    /**
     * 比较聚合快照中的主记录和子项配置。
     *
     * @param left 变更前的快照
     * @param right 变更后的快照
     * @return 按配置路径列出的变化
     */
    @Override
    public ResourceDiff diff(ResourceSnapshot left,
                             ResourceSnapshot right) {
        return JsonResourceDiff.compare(left, right);
    }

    /**
     * 先写主记录，再按动作决定是否重建子项。删除或停用保留子配置，草稿和投影恢复跳过发布后处理。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    public AppliedResource apply(ApprovalApplyContext context) {
        AppliedResource applied = rootAdapter.apply(context);
        // 删除、停用只改变资源状态，不重建子字段，也不要求未完成草稿的子配置可用。
        if (!"DRAFT_DELETE".equals(context.action()) && !"DELETE".equals(context.action()) && !"DISABLE".equals(context.action())) {
            Map<String, Object> aggregate = CanonicalJson.readMap(context.snapshot().snapshotJson());
            applied = applyAggregateWithResult(context, applied, aggregate);
        }
        if (context.draftWrite() || context.projectionOnly() || context.selectingLatest()) return applied;
        return afterAggregateApplied(context, applied);
    }

    /**
     * 将审批上下文传给需要复用历史子项主键的实现，默认沿用普通聚合写入。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @param applied 主记录的实际写入结果
     * @param snapshot 本次操作的资源快照
     * @return 实际写入的主键、版本及生效状态
     */
    protected AppliedResource applyAggregateWithResult(
            ApprovalApplyContext context, AppliedResource applied, Map<String, Object> snapshot) {
        return applyAggregateWithResult(applied, snapshot);
    }

    /**
     * 按主记录落库后的实际 ID 写入子项，默认保留原写入结果。
     *
     * @param applied 主记录的实际写入结果
     * @param snapshot 本次操作的资源快照
     * @return 实际写入的主键、版本及生效状态
     */
    protected AppliedResource applyAggregateWithResult(
            AppliedResource applied, Map<String, Object> snapshot) {
        applyAggregate(applied.resourceId(), snapshot);
        return applied;
    }

    /**
     * 加载生效快照时在主记录字段上补入子表内容。
     *
     * @param resourceId 业务资源主键
     * @param snapshot 接收子项的可写配置映射
     */
    protected abstract void enrichSnapshot(
            Long resourceId, Map<String, Object> snapshot);

    /**
     * 将快照中的子项关联到已写入的主记录。
     *
     * @param resourceId 业务资源主键
     * @param snapshot 本次操作的资源快照
     */
    protected abstract void applyAggregate(
            Long resourceId, Map<String, Object> snapshot);

    /**
     * 检查聚合内部的子项配置及相互引用。
     *
     * @param snapshot 本次操作的资源快照
     * @param issues 接收校验问题的列表
     */
    protected void validateAggregate(Map<String, Object> snapshot,
                                     List<GovernanceIssue> issues) {
    }

    /**
     * 判断引用是否仅描述聚合内部归属，由具体资源按需覆盖。
     *
     * @param dependency 待判断的资源引用
     * @return 默认保留所有依赖，返回 false
     */
    protected boolean isOwnershipReference(
            ResourceDependencyRef dependency) {
        return false;
    }

    /**
     * 按引用路径识别数组子项回指主记录的字段。
     *
     * @param dependency 待判断的资源引用
     * @param collection 子项数组名
     * @param field 归属主键字段名
     * @return 路径落在指定集合且以归属字段结尾时为 true
     */
    protected final boolean isCollectionOwnershipReference(
            ResourceDependencyRef dependency,
            String collection, String field) {
        String path = dependency.referencePath();
        return path != null
                && path.startsWith("$." + collection + "[")
                && path.endsWith("]." + field);
    }

    /**
     * 正式应用主记录和子项后执行资源特有的版本处理，默认直接返回。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @param applied 主记录的实际写入结果
     * @return 实际写入的主键、版本及生效状态
     */
    protected AppliedResource afterAggregateApplied(
            ApprovalApplyContext context, AppliedResource applied) {
        return applied;
    }

    /**
     * 审批终止时按原生效快照恢复主记录和子表，跳过版本创建和发布后处理。
     *
     * @param resourceId 业务资源主键
     * @param effectiveSnapshot 原有生效快照
     */
    protected final void restoreProjection(
            Long resourceId, ResourceSnapshot effectiveSnapshot) {
        if (resourceId == null || effectiveSnapshot == null) {
            return;
        }
        rootAdapter.apply(new ApprovalApplyContext(
                null, resourceId, 0, "UPDATE",
                effectiveSnapshot, "审批终止恢复", null));
        applyAggregate(resourceId, CanonicalJson.readMap(
                effectiveSnapshot.snapshotJson()));
    }
}
