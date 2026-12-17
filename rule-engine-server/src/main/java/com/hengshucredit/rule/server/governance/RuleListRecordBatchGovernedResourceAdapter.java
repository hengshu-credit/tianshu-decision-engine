package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.service.RuleListChangeBatchService;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 将每批名单记录变更绑定到服务端保存的内容摘要，审批成功时整批应用，终止时封存该批次。
 */
public class RuleListRecordBatchGovernedResourceAdapter
        implements GovernedResourceAdapter {

    private final RuleListChangeBatchService batchService;

    /**
     * 通过专用批次服务管理名单变更的暂存和生效。
     *
     * @param batchService 名单批次审批服务
     */
    public RuleListRecordBatchGovernedResourceAdapter(
            RuleListChangeBatchService batchService) {
        this.batchService = batchService;
    }

    /**
     * 将名单内容批次与名单库配置分开审批。
     *
     * @return 记录批次资源类型码
     */
    @Override
    public String resourceType() {
        return GovernanceResourceTypes.LIST_RECORD_BATCH;
    }

    /**
     * 按批次主键读取服务端保存的名单变更摘要。
     *
     * @param resourceId 业务资源主键
     * @return 供审批比对和应用的配置快照
     */
    @Override
    public ResourceSnapshot loadEffective(Long resourceId) {
        return batchService.loadBatchSnapshot(resourceId);
    }

    /**
     * 仅使用草稿中的批次 ID，从服务端重新取得可信的批次快照。
     *
     * @param draft 待处理的资源草稿快照
     * @return 供审批比对和应用的配置快照
     */
    @Override
    public ResourceSnapshot normalizeDraft(ResourceSnapshot draft) {
        return batchService.loadBatchSnapshot(batchId(draft));
    }

    /**
     * 核对名单批次身份和所提交内容的摘要。
     *
     * @param draft 待处理的资源草稿快照
     * @return 预检问题列表，通过时为空
     */
    @Override
    public List<GovernanceIssue> validate(ResourceSnapshot draft) {
        Map<String, Object> value = value(draft);
        return batchService.validateBatch(longValue(value.get("batchId")),
                stringValue(value.get("contentDigest")));
    }

    /**
     * 用名单库 ID 标明变更批次的归属依赖。
     *
     * @param draft 待处理的资源草稿快照
     * @return 带引用路径和目标主键的依赖列表
     */
    @Override
    public List<ResourceDependencyRef> collectDependencies(
            ResourceSnapshot draft) {
        Long listId = longValue(value(draft).get("listId"));
        if (listId == null || listId <= 0) {
            return List.of();
        }
        return List.of(new ResourceDependencyRef(
                GovernanceResourceTypes.LIST_LIBRARY, listId,
                GovernanceResourceTypes.LIST_LIBRARY, "$.listId",
                "BELONGS_TO", true));
    }

    /**
     * 展示批次快照间的内容与统计差异。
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
     * 限定为创建审批，核实批次和摘要后将整批名单变更应用到业务记录。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    public AppliedResource apply(ApprovalApplyContext context) {
        if (!"CREATE".equals(normalize(context.action()))) {
            throw new IllegalArgumentException(
                    "名单记录批次只支持创建审批");
        }
        Map<String, Object> value = value(context.snapshot());
        Long batchId = longValue(value.get("batchId"));
        Long appliedId = batchService.applyBatch(batchId,
                stringValue(value.get("contentDigest")),
                context.actor());
        return new AppliedResource(appliedId,
                context.nextVersionNo(), "ACTIVE", null);
    }

    /**
     * 创建审批终止时封存对应名单批次及原因。
     *
     * @param requestSnapshot 包含名单批次身份的申请快照
     * @param actor 当前操作人标识
     * @param comment 本次操作说明
     * @param terminalStatus 申请最终状态
     */
    @Override
    public void onCreateApprovalTerminated(
            ResourceSnapshot requestSnapshot,
            String actor,
            String comment,
            String terminalStatus) {
        batchService.terminateBatch(batchId(requestSnapshot),
                terminalStatus, comment);
    }

    /**
     * 校验并提取名单批次主键。
     *
     * @param snapshot 本次操作的资源快照
     * @return 用于核验或执行的正数批次 ID
     */
    private Long batchId(ResourceSnapshot snapshot) {
        Long batchId = longValue(value(snapshot).get("batchId"));
        if (batchId == null || batchId <= 0) {
            throw new IllegalArgumentException(
                    "名单变更批次 ID 不能为空");
        }
        return batchId;
    }

    /**
     * 解析必填的名单变更快照。
     *
     * @param snapshot 本次操作的资源快照
     * @return 包含批次 ID、名单 ID 和摘要的业务字段
     */
    private Map<String, Object> value(ResourceSnapshot snapshot) {
        if (snapshot == null) {
            throw new IllegalArgumentException(
                    "名单变更批次快照不能为空");
        }
        return CanonicalJson.readMap(snapshot.snapshotJson());
    }

    /**
     * 从批次配置中读取名单或批次主键。
     *
     * @param value 待检查的字段值
     * @return 长整型 ID，缺失或无效时为 null
     */
    private Long longValue(Object value) {
        if (value instanceof Number number) return number.longValue();
        if (value == null || String.valueOf(value).isBlank()) return null;
        try {
            return Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    /**
     * 读取批次内容摘要等可选文本。
     *
     * @param value 待检查的字段值
     * @return 原始文本表示，空引用返回 null
     */
    private String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 整理名单批次的审批动作标识。
     *
     * @param value 待检查的字段值
     * @return 大写动作名，未提供时为空串
     */
    private String normalize(String value) {
        return value == null ? ""
                : value.trim().toUpperCase(Locale.ROOT);
    }
}
