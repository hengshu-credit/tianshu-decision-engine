package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.service.RuleLineageService;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 检查资源停用、删除及对象字段变更的下游影响。已停用的消费方仍可能持有引用，已删除记录不再阻断操作。
 */
@Service
public class GovernanceImpactService {

    private final RuleLineageService lineageService;
    @jakarta.annotation.Resource private DataObjectUpdateReferenceGuard dataObjectUpdateGuard;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hengshucredit.rule.server.mapper.GovernanceDependencySnapshotMapper dependencySnapshotMapper;

    /**
     * 接入血缘查询以核对下游引用影响。
     *
     * @param lineageService 查询资源直接消费者的血缘服务
     */
    public GovernanceImpactService(RuleLineageService lineageService) {
        this.lineageService = lineageService;
    }

    /**
     * 修改对象时检查字段变型影响，停用或删除时同时核验未发布依赖与现有业务引用。
     *
     * @param resourceType 治理资源类型
     * @param resourceId 业务资源主键
     * @param action 本次申请的生命周期动作
     * @param snapshot 本次操作的资源快照
     * @return 预检问题列表，通过时为空
     */
    public List<GovernanceIssue> analyze(
            String resourceType,
            Long resourceId,
            String action,
            ResourceSnapshot snapshot) {
        if ("UPDATE".equals(normalize(action)) && GovernanceResourceTypes.DATA_OBJECT.equals(normalize(resourceType))
                && dataObjectUpdateGuard != null) {
            return dataObjectUpdateGuard.validate(resourceId, CanonicalJson.readMap(snapshot.snapshotJson()));
        }
        if (!destructive(action) || resourceId == null
                || resourceId <= 0) {
            return List.of();
        }
        List<GovernanceIssue> issues = new ArrayList<>();
        if (dependencySnapshotMapper != null) {
            List<String> consumers = dependencySnapshotMapper.activeConsumers(normalize(resourceType), resourceId);
            if (!consumers.isEmpty()) issues.add(GovernanceIssue.error("DOWNSTREAM_DRAFT_DEPENDENCY",
                    "仍有未发布草稿或待审批内容引用当前资源，请先删除下游内容：" + String.join("、", consumers),
                    resourceType, resourceId, "$"));
        }
        if (GovernanceResourceTypes.DATA_OBJECT.equals(
                normalize(resourceType))) {
            analyzeDataObject(resourceId, snapshot, issues);
            return issues;
        }
        String lineageType = lineageType(resourceType);
        if (lineageType != null) {
            analyzeNode(resourceType, resourceId, lineageType,
                    resourceId, "$", issues);
        }
        return issues;
    }

    /**
     * 批量查询对象全部字段的直接消费者并关联到原字段下标。
     *
     * @param resourceId 业务资源主键
     * @param snapshot 本次操作的资源快照
     * @param issues 接收校验问题的列表
     */
    private void analyzeDataObject(
            Long resourceId,
            ResourceSnapshot snapshot,
            List<GovernanceIssue> issues) {
        Object raw = CanonicalJson.readMap(snapshot.snapshotJson())
                .get("fields");
        if (!(raw instanceof List<?> fields)) {
            return;
        }
        List<Long> fieldIds = fields.stream().filter(Map.class::isInstance)
                .map(value -> longValue(((Map<?, ?>) value).get("id")))
                .filter(java.util.Objects::nonNull).distinct().toList();
        Map<Long, List<Map<String, Object>>> consumers = lineageService.directReferenceConsumers("DATA_FIELD", fieldIds);
        for (int index = 0; index < fields.size(); index++) {
            if (!(fields.get(index) instanceof Map<?, ?> field)) {
                continue;
            }
            Long fieldId = longValue(field.get("id"));
            if (fieldId != null) {
                analyzeConsumers(GovernanceResourceTypes.DATA_OBJECT,
                        resourceId, "DATA_FIELD", fieldId,
                        "$.fields[" + index + "]", consumers.getOrDefault(fieldId, List.of()), issues);
            }
        }
    }

    /**
     * 按血缘身份查询直接引用当前资源的下游并汇总影响。
     *
     * @param resourceType 治理资源类型
     * @param resourceId 业务资源主键
     * @param lineageType 血缘节点类型
     * @param lineageId 血缘节点主键
     * @param referencePath 引用在源配置中的字段路径
     * @param issues 接收校验问题的列表
     */
    private void analyzeNode(
            String resourceType,
            Long resourceId,
            String lineageType,
            Long lineageId,
            String referencePath,
            List<GovernanceIssue> issues) {
        List<Map<String, Object>> nodes = lineageService.directReferenceConsumers(lineageType, lineageId);
        analyzeConsumers(resourceType, resourceId, lineageType, lineageId, referencePath, nodes, issues);
    }

    /**
     * 排除资源自身及同一对象的内部字段，最多展示五个实际下游的名称。
     *
     * @param resourceType 治理资源类型
     * @param resourceId 业务资源主键
     * @param lineageType 血缘节点类型
     * @param lineageId 血缘节点主键
     * @param referencePath 引用在源配置中的字段路径
     * @param nodes 直接引用的候选血缘节点
     * @param issues 接收校验问题的列表
     */
    private void analyzeConsumers(String resourceType, Long resourceId, String lineageType, Long lineageId,
                                  String referencePath, List<Map<String, Object>> nodes, List<GovernanceIssue> issues) {
        List<String> consumers = nodes.stream()
                .filter(Map.class::isInstance)
                .map(Map.class::cast)
                .filter(node -> !sameNode(
                        lineageType, lineageId, node))
                // 整体下线/删除对象时，其内部字段随对象处理，不是外部消费者。
                .filter(node -> !(GovernanceResourceTypes.DATA_OBJECT.equals(resourceType)
                        && "DATA_FIELD".equals(node.get("type"))
                        && ("DATA_OBJECT:" + resourceId).equals(node.get("objectNodeId"))))
                .limit(5)
                .map(this::nodeLabel)
                .toList();
        if (!consumers.isEmpty()) {
            issues.add(GovernanceIssue.error(
                    "DOWNSTREAM_DEPENDENCY_ACTIVE",
                    "仍有未删除的资源引用当前内容："
                            + String.join("、", consumers),
                    resourceType, resourceId, referencePath));
        }
    }

    /**
     * 用类型与主键同时识别当前节点，避免误判同号异类资源。
     *
     * @param type 血缘类型
     * @param id 血缘节点主键
     * @param node 引用当前资源的血缘节点
     * @return 指向同一节点时为 true
     */
    private boolean sameNode(String type,
                             Long id,
                             Map<?, ?> node) {
        return type.equalsIgnoreCase(
                String.valueOf(node.get("type")))
                && id.equals(longValue(node.containsKey("refId") ? node.get("refId") : node.get("id")));
    }

    /**
     * 为下游影响提示选取名称或编码并附上类型。
     *
     * @param node 引用当前资源的血缘节点
     * @return 可读的血缘节点说明
     */
    private String nodeLabel(Map<?, ?> node) {
        Object label = node.get("label");
        Object code = node.get("code");
        Object type = node.get("type");
        return String.valueOf(label == null ? code : label)
                + "（" + type + "）";
    }

    /**
     * 将治理类型转换为血缘查询类别。
     *
     * @param resourceType 治理资源类型
     * @return 映射后的节点类型，未支持时为空
     */
    private String lineageType(String resourceType) {
        return switch (normalize(resourceType)) {
            case GovernanceResourceTypes.PROJECT -> "PROJECT";
            case GovernanceResourceTypes.VARIABLE -> "VARIABLE";
            case GovernanceResourceTypes.MODEL -> "MODEL";
            case GovernanceResourceTypes.EXTERNAL_DATASOURCE ->
                    "DATASOURCE";
            case GovernanceResourceTypes.EXTERNAL_API -> "API";
            case GovernanceResourceTypes.DATABASE -> "DB";
            case GovernanceResourceTypes.SFTP -> "SFTP";
            case GovernanceResourceTypes.RULE -> "RULE";
            case GovernanceResourceTypes.FUNCTION -> "FUNCTION";
            case GovernanceResourceTypes.EXPERIMENT -> "EXPERIMENT";
            case GovernanceResourceTypes.LIST_LIBRARY -> "LIST";
            default -> null;
        };
    }

    /**
     * 判断是否需要检查删除或停用影响。
     *
     * @param action 本次申请的生命周期动作
     * @return 动作为 DISABLE 或 DELETE 时为 true
     */
    private boolean destructive(String action) {
        String normalized = normalize(action);
        return "DISABLE".equals(normalized)
                || "DELETE".equals(normalized);
    }

    /**
     * 统一影响分析使用的动作或资源类型标识。
     *
     * @param value 待检查的字段值
     * @return 大写文本，缺失时为空串
     */
    private String normalize(String value) {
        return value == null ? ""
                : value.trim().toUpperCase(Locale.ROOT);
    }

    /**
     * 尝试从字段或血缘节点提取主键。
     *
     * @param value 待检查的字段值
     * @return 长整数值，无法解析时为 null
     */
    private Long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            return null;
        }
        try {
            return Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
