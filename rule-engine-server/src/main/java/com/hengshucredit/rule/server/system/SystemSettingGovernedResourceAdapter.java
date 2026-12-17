package com.hengshucredit.rule.server.system;

import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.governance.*;
import org.springframework.stereotype.Component;
import java.util.List;

/** 将通知邮箱、访问策略和外部结果码接入治理审批，只支持修改已有全局配置。 */
@Component
public class SystemSettingGovernedResourceAdapter implements GovernedResourceAdapter {
    private final SystemSettingsService settings;
    private final SystemSettingsAccess access;
    /**
     * 绑定全局配置读写和真实控制台身份检查。
     *
     * @param settings 系统配置读写服务
     * @param access 系统配置权限检查器
     */
    public SystemSettingGovernedResourceAdapter(SystemSettingsService settings, SystemSettingsAccess access) { this.settings = settings; this.access = access; }
    /**
     * 供治理注册表定位系统配置的审批实现。
     *
     * @return 系统配置资源类型编码
     */
    @Override public String resourceType() { return SystemSettingsService.RESOURCE_TYPE; }
    /**
     * 读取指定配置分组的当前生效版本，供草稿比对。
     *
     * @param id 配置分组主键
     * @return 已分离敏感载荷的配置快照
     */
    @Override public ResourceSnapshot loadEffective(Long id) { return settings.snapshot(id); }
    /**
     * 先检查写权限，再校验分组范围和字段集合，统一处理凭据。
     *
     * @param draft 待审批的系统配置快照
     * @return 规范化后的审批草稿
     */
    @Override public ResourceSnapshot normalizeDraft(ResourceSnapshot draft) { access.requireWrite(); return settings.normalize(draft); }
    /**
     * 按修改动作检查系统配置草稿。
     *
     * @param draft 待审批的系统配置快照
     * @return 不合规项列表，合法时为空
     */
    @Override public List<GovernanceIssue> validate(ResourceSnapshot draft) { return validate(draft, "UPDATE"); }
    /**
     * 校验审批动作与分组，拒绝将直接维护的品牌配置作为普通审批修改。
     *
     * @param draft 待审批的系统配置快照
     * @param action 审批动作编码
     * @return 含配置主键和错误原因的问题列表
     */
    @Override public List<GovernanceIssue> validate(ResourceSnapshot draft, String action) {
        Long id = ((Number) CanonicalJson.readMap(draft.snapshotJson()).get("id")).longValue();
        try {
            if (!"UPDATE".equals(action) || id == 1) throw new IllegalArgumentException("此系统配置仅支持修改审批");
            settings.validate(draft); return List.of();
        } catch (IllegalArgumentException error) { return List.of(GovernanceIssue.error("SYSTEM_SETTING_INVALID", error.getMessage(), resourceType(), id, "$")); }
    }
    /**
     * 系统配置分组独立维护，无需治理层额外展开业务引用。
     *
     * @param draft 待审批的系统配置快照
     * @return 空的资源依赖列表
     */
    @Override public List<ResourceDependencyRef> collectDependencies(ResourceSnapshot draft) { return List.of(); }
    /**
     * 供审批界面对照生效配置与候选配置的公开内容。
     *
     * @param left 变更前的配置快照
     * @param right 待生效的配置快照
     * @return 字段级配置差异
     */
    @Override public ResourceDiff diff(ResourceSnapshot left, ResourceSnapshot right) { return JsonResourceDiff.compare(left, right); }
    /**
     * 核对操作类型、资源身份和写权限后持久化已验证的正式配置。
     *
     * @param context 已批准的动作和配置快照上下文
     * @return 本次生效的配置主键及新版本
     */
    @Override public AppliedResource apply(ApprovalApplyContext context) {
        access.requireWrite();
        if (!"UPDATE".equals(context.action()) || context.draftWrite() || context.insertRoot()) throw new IllegalArgumentException("系统配置仅支持修改审批");
        var value = CanonicalJson.readMap(context.snapshot().snapshotJson());
        if (!java.util.Objects.equals(context.resourceId(), ((Number) value.get("id")).longValue())) throw new IllegalArgumentException("系统配置身份不一致");
        settings.validate(context.snapshot()); settings.persist(context.snapshot(), context.actor());
        return new AppliedResource(context.resourceId(), context.nextVersionNo(), "ACTIVE", null);
    }
}
