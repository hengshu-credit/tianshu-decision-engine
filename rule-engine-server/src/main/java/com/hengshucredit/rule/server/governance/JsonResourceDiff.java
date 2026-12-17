package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.server.artifact.CanonicalJson;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 比较两个快照中的公开业务配置，逐层展开对象和列表。凭据变化只展示配置状态及摘要是否改变。
 */
public final class JsonResourceDiff {

    /**
     * 限制实例化，资源快照使用统一差异算法。
     */
    private JsonResourceDiff() {
    }

    /**
     * 递归比较公开字段，另按凭据配置状态和稳定摘要标记敏感变化，避免泄露内容。
     *
     * @param left 变更前的快照
     * @param right 变更后的快照
     * @return 按配置路径列出的变化
     */
    public static ResourceDiff compare(ResourceSnapshot left,
                                       ResourceSnapshot right) {
        Map<String, Object> leftValue = snapshotMap(left);
        Map<String, Object> rightValue = snapshotMap(right);
        Map<String, Boolean> leftSecrets =
                secretStates(leftValue.remove(
                        GovernanceSecretCodec.SECRET_STATE_KEY));
        Map<String, Boolean> rightSecrets =
                secretStates(rightValue.remove(
                        GovernanceSecretCodec.SECRET_STATE_KEY));
        List<ResourceDiff.FieldDiff> fields = new ArrayList<>();
        compareValue("$", "资源配置", leftValue, rightValue, fields);
        addSecretStateDiffs(leftSecrets, rightSecrets, fields);
        if (!Objects.equals(secretDigest(left),
                secretDigest(right))) {
            fields.add(new ResourceDiff.FieldDiff(
                    "$.credentials", "凭据内容",
                    credentialLabel(left), credentialLabel(right),
                    "MODIFIED", true, true));
        }
        long changed = fields.stream()
                .filter(ResourceDiff.FieldDiff::changed)
                .count();
        return new ResourceDiff(
                changed == 0 ? "无配置差异" : "共 " + changed + " 项变更",
                fields,
                CanonicalJson.write(Map.of(
                        "left", leftValue,
                        "right", rightValue)));
    }

    /**
     * 逐键比较对象、按位置比较列表，并为叶子记录变化类型。
     *
     * @param path 配置字段路径
     * @param label 字段展示名
     * @param left 原字段值
     * @param right 候选字段值
     * @param fields 接收逐项差异的列表
     */
    private static void compareValue(
            String path,
            String label,
            Object left,
            Object right,
            List<ResourceDiff.FieldDiff> fields) {
        if (left instanceof Map<?, ?>
                || right instanceof Map<?, ?>) {
            Map<String, Object> leftValues = stringMap(
                    left instanceof Map<?, ?> map ? map : null);
            Map<String, Object> rightValues = stringMap(
                    right instanceof Map<?, ?> map ? map : null);
            Set<String> keys = new LinkedHashSet<>(leftValues.keySet());
            keys.addAll(rightValues.keySet());
            for (String key : keys) {
                compareValue(path + "." + key, key,
                        leftValues.get(key), rightValues.get(key), fields);
            }
            return;
        }
        if (left instanceof List<?>
                || right instanceof List<?>) {
            List<?> leftValues = left instanceof List<?> list
                    ? list : List.of();
            List<?> rightValues = right instanceof List<?> list
                    ? list : List.of();
            int size = Math.max(leftValues.size(), rightValues.size());
            for (int index = 0; index < size; index++) {
                compareValue(path + "[" + index + "]",
                        label + "[" + index + "]",
                        index < leftValues.size()
                                ? leftValues.get(index) : null,
                        index < rightValues.size()
                                ? rightValues.get(index) : null,
                        fields);
            }
            return;
        }
        boolean changed = !Objects.equals(left, right);
        fields.add(new ResourceDiff.FieldDiff(
                path, label, left, right,
                changeType(left, right, changed),
                false, changed));
    }

    /**
     * 按凭据路径的并集比较配置状态，只展示已配置或未配置。
     *
     * @param left 原凭据状态表
     * @param right 新凭据状态表
     * @param fields 接收敏感字段差异的列表
     */
    private static void addSecretStateDiffs(
            Map<String, Boolean> left,
            Map<String, Boolean> right,
            List<ResourceDiff.FieldDiff> fields) {
        Set<String> paths = new LinkedHashSet<>(left.keySet());
        paths.addAll(right.keySet());
        for (String path : paths) {
            Boolean leftValue = left.get(path);
            Boolean rightValue = right.get(path);
            boolean changed = !Objects.equals(leftValue, rightValue);
            fields.add(new ResourceDiff.FieldDiff(
                    "$.credentials" + path,
                    "凭据 " + path,
                    configuredLabel(leftValue),
                    configuredLabel(rightValue),
                    changeType(leftValue, rightValue, changed),
                    true, changed));
        }
    }

    /**
     * 在摘要变化时为凭据整体生成脱敏标签。
     *
     * @param snapshot 本次操作的资源快照
     * @return 未配置或内容受保护的提示
     */
    private static String credentialLabel(ResourceSnapshot snapshot) {
        Map<String, Boolean> configured = secretStates(snapshotMap(snapshot).get(GovernanceSecretCodec.SECRET_STATE_KEY));
        if (!configured.isEmpty() && configured.values().stream().noneMatch(Boolean.TRUE::equals)) return "未配置";
        return snapshot == null || snapshot.secretDigest() == null
                ? "未配置" : "已配置（内容受保护）";
    }

    /**
     * 提取凭据稳定摘要用于比较，避免受随机加密结果影响。
     *
     * @param snapshot 本次操作的资源快照
     * @return 凭据摘要，快照缺失时为 null
     */
    private static String secretDigest(ResourceSnapshot snapshot) {
        return snapshot == null ? null : snapshot.secretDigest();
    }

    /**
     * 将布尔状态转换为公开的凭据配置提示。
     *
     * @param value 是否存在实际凭据
     * @return 已配置或未配置
     */
    private static String configuredLabel(Boolean value) {
        return Boolean.TRUE.equals(value) ? "已配置" : "未配置";
    }

    /**
     * 根据变更标志及两侧缺失情况区分新增、删除和修改。
     *
     * @param left 原值
     * @param right 新值
     * @param changed 是否发现变化
     * @return 字段变更类型
     */
    private static String changeType(Object left,
                                     Object right,
                                     boolean changed) {
        if (!changed) {
            return "UNCHANGED";
        }
        if (left == null) {
            return "ADDED";
        }
        if (right == null) {
            return "REMOVED";
        }
        return "MODIFIED";
    }

    /**
     * 从快照复制公开内容，以便单独移除敏感状态标记。
     *
     * @param snapshot 本次操作的资源快照
     * @return 可独立编辑的字段映射
     */
    private static Map<String, Object> snapshotMap(
            ResourceSnapshot snapshot) {
        return snapshot == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(CanonicalJson.readMap(
                snapshot.snapshotJson()));
    }

    /**
     * 还原各凭据路径是否配置的布尔标记。
     *
     * @param value 快照中的凭据状态字段
     * @return 路径到配置状态的映射，格式不符时为空
     */
    private static Map<String, Boolean> secretStates(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, Boolean> result = new LinkedHashMap<>();
        map.forEach((key, configured) -> result.put(
                String.valueOf(key), Boolean.TRUE.equals(configured)));
        return result;
    }

    /**
     * 将嵌套配置的键统一表示为字符串，保留遍历顺序。
     *
     * @param value 待比较的配置对象
     * @return 有序字段映射
     */
    private static Map<String, Object> stringMap(Map<?, ?> value) {
        if (value == null) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        value.forEach((key, item) ->
                result.put(String.valueOf(key), item));
        return result;
    }
}
