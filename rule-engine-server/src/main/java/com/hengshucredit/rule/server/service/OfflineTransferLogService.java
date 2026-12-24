package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hengshucredit.rule.model.entity.OfflineTransferLog;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.mapper.OfflineTransferLogMapper;
import com.hengshucredit.rule.server.transfer.TransferBundleCodec;
import com.hengshucredit.rule.server.transfer.TransferBundle;
import com.hengshucredit.rule.server.transfer.TransferKey;
import com.hengshucredit.rule.server.transfer.TransferRootRequest;
import com.hengshucredit.rule.server.transfer.TransferImportOptions;
import com.hengshucredit.rule.server.transfer.OfflineResourceTransferService.ExportedPackage;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 记录离线导入导出结果以及涉及的资源，供迁移后追溯。 */
@Service
@org.springframework.context.annotation.DependsOn("schemaSyncService")
public class OfflineTransferLogService extends ServiceImpl<OfflineTransferLogMapper, OfflineTransferLog> {
    @Resource private com.hengshucredit.rule.server.mapper.OfflineTransferLogResourceMapper visibilityIndex;
    @Resource private com.hengshucredit.rule.server.security.ConsoleResourceAccess resourceAccess;
    private final TransferBundleCodec codec = new TransferBundleCodec();

    /** 根据旧日志保存的血缘校正导出数量，补齐权限索引，保留原始审计内容。 */
    @jakarta.annotation.PostConstruct
    public void indexExistingLogs() {
        if (visibilityIndex == null) return;
        baseMapper.repairExportResourceCounts();
        for (var rows = visibilityIndex.unindexed(); !rows.isEmpty(); rows = visibilityIndex.unindexed()) rows.forEach(this::indexVisibility);
    }

    /**
     * 记录本次离线导出的资源清单。
     *
     * @param roots 根节点
     * @param exported 导出的资源
     * @param operator 当前操作人标识
     * @return 保存后的迁移日志主键
     */
    public Long recordExport(List<TransferRootRequest> roots, ExportedPackage exported, String operator) {
        return recordExport(roots, exported.bundle(), Sha256Digests.bytes(exported.bytes()), operator);
    }

    /**
     * 记录本次离线导出的资源清单。
     *
     * @param roots 根节点
     * @param bundle 配置包
     * @param packageDigest 包摘要
     * @param operator 当前操作人标识
     * @return 保存后的迁移日志主键
     */
    public Long recordExport(List<TransferRootRequest> roots, TransferBundle bundle, String packageDigest, String operator) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("roots", roots == null ? List.of() : roots);
        content.put("lineage", lineageSnapshot(bundle, null));
        return saveLog("EXPORT", "SUCCESS", operator, packageDigest,
                bundle.roots(), bundle.resources().size(), content, null);
    }

    /**
     * 记录导入内容与执行结果。
     *
     * @param bytes 原始字节序列
     * @param result 用于保存计算结果的键值映射
     * @param operator 当前操作人标识
     * @param errorMessage 失败的具体说明
     */
    public void recordImport(byte[] bytes, Map<String, Object> result, String operator, String errorMessage) {
        TransferBundleCodec.Decoded decoded = null;
        try { decoded = codec.decodeDeferred(bytes); } catch (RuntimeException ignored) { }
        recordDecodedImport(decoded, Sha256Digests.bytes(bytes), result, operator, errorMessage);
    }

    /**
     * 从已解码的迁移包生成导入记录。调用入口见 {@code recordImport}。
     *
     * @param decoded 解码后
     * @param digest 用于核对内容一致性的摘要
     * @param result 用于保存计算结果的键值映射
     * @param operator 当前操作人标识
     * @param errorMessage 失败的具体说明
     */
    public void recordDecodedImport(TransferBundleCodec.Decoded decoded, String digest, Map<String,Object> result, String operator, String errorMessage) {
        List<String> roots = decoded == null ? List.of() : decoded.bundle().roots();
        int count = decoded == null ? 0 : decoded.bundle().resources().size();
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("roots", roots);
        content.put("options", result == null ? Map.of() : result.getOrDefault("options", Map.of()));
        content.put("result", result == null ? Map.of() : result);
        if (decoded != null) {
            List<String> selected = selectedKeys(result);
            content.put("lineage", lineageSnapshot(decoded.bundle(), selected));
        }
        saveLog("IMPORT", errorMessage == null ? "SUCCESS" : "FAILED", operator,
                digest, roots, count, content, errorMessage);
    }

    /**
     * 记录本次操作失败的状态及原因。
     *
     * @param operationType 操作类型
     * @param roots 根节点
     * @param operator 当前操作人标识
     * @param errorMessage 失败的具体说明
     */
    public void recordFailure(String operationType, List<TransferRootRequest> roots, String operator, String errorMessage) {
        List<String> keys = roots == null ? List.of() : roots.stream()
                .map(root -> root.resourceType() + ":" + root.resourceId()).toList();
        saveLog(operationType, "FAILED", operator, null, keys, keys.size(), Map.of("roots", keys), errorMessage);
    }

    /**
     * 按操作人和资源权限分页读取迁移日志。
     *
     * @param pageNum 查询页码
     * @param pageSize 每页返回的记录数
     * @param operationType 操作类型
     * @return 离线迁移日志的当前页记录和分页信息
     */
    public IPage<OfflineTransferLog> page(int pageNum, int pageSize, String operationType) {
        return page(pageNum, pageSize, operationType, null, null, false);
    }

    /**
     * 按操作人和资源权限分页读取迁移日志。
     *
     * @param pageNum 查询页码
     * @param pageSize 每页返回的记录数
     * @param operationType 操作类型
     * @param status 状态值
     * @param keyword 用于模糊筛选的关键字
     * @param summaryOnly 是否汇总仅
     * @return 离线迁移日志的当前页记录和分页信息
     */
    public IPage<OfflineTransferLog> page(int pageNum, int pageSize, String operationType,
                                          String status, String keyword, boolean summaryOnly) {
        LambdaQueryWrapper<OfflineTransferLog> query = new LambdaQueryWrapper<>();
        if (summaryOnly) {
            query.select(OfflineTransferLog::getId, OfflineTransferLog::getOperationType, OfflineTransferLog::getStatus,
                    OfflineTransferLog::getOperator, OfflineTransferLog::getPackageDigest, OfflineTransferLog::getResourceCount,
                    OfflineTransferLog::getCreateTime, OfflineTransferLog::getErrorMessage);
        }
        if (status != null && !status.isBlank()) query.eq(OfflineTransferLog::getStatus, status);
        if (keyword != null && !keyword.isBlank()) {
            // 按原文查找，资源编码中的下划线、百分号等字符也按字面匹配。
            query.apply("(INSTR(operator, {0}) > 0 OR INSTR(package_digest, {0}) > 0 OR INSTR(roots_json, {0}) > 0 "
                    + "OR INSTR(content_json, {0}) > 0 OR INSTR(error_message, {0}) > 0)", keyword.strip());
        }
        if (operationType != null && !operationType.isBlank()) query.eq(OfflineTransferLog::getOperationType, operationType);
        query.orderByDesc(OfflineTransferLog::getCreateTime, OfflineTransferLog::getId);
        return page(new Page<>(pageNum, pageSize), query);
    }

    /**
     * 核对用户能否导出所选资源。
     *
     * @param exportLogId 导出日志主键
     */
    public void requireExportPermissions(long exportLogId) {
        var refs = visibilityIndex.exportedResources(exportLogId);
        if (refs.isEmpty()) throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("配置包缺少可核对的资源索引");
        for (var ref : refs) {
            if (ref.resourceId() == null || ref.resourceId() <= 0)
                throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("配置包资源归属未知");
            resourceAccess.requireExport(ref.type(), ref.resourceId());
        }
    }

    /**
     * 查询与迁移记录关联的血缘信息。
     *
     * @param logId 日志主键
     * @return 与迁移记录关联的血缘信息
     */
    public Map<String, Object> lineage(Long logId) {
        OfflineTransferLog log = getById(logId);
        if (log == null || log.getContentJson() == null || log.getContentJson().isBlank()) return emptyLineage();
        try {
            Map<String, Object> content = com.hengshucredit.rule.server.artifact.CanonicalJson.readMap(log.getContentJson());
            Object value = content.get("lineage");
            return value instanceof Map<?, ?> map
                    ? normalizeLineage(com.hengshucredit.rule.server.artifact.CanonicalJson.readMap(
                    com.alibaba.fastjson.JSON.toJSONString(map)))
                    : emptyLineage();
        } catch (RuntimeException ignored) {
            return emptyLineage();
        }
    }

    /**
     * 收集导出请求中明确选定的资源键。供 {@code recordDecodedImport} 使用。
     *
     * @param result 用于保存计算结果的键值映射，读取 {@code options}等字段
     * @return 导出请求中明确选定的资源键列表，无可用值时返回 null
     */
    private List<String> selectedKeys(Map<String, Object> result) {
        if (result == null) return null;
        Object options = result.get("options");
        if (options instanceof TransferImportOptions parsed
                && parsed.selectedResourceKeys() != null && !parsed.selectedResourceKeys().isEmpty()) {
            return parsed.selectedResourceKeys();
        }
        if (!(options instanceof Map<?, ?> map)) return null;
        Object value = map.get("selectedResourceKeys");
        if (!(value instanceof List<?> list) || list.isEmpty()) return null;
        return list.stream().map(String::valueOf).toList();
    }

    /**
     * 保留导出当时的血缘关系快照。供 {@code recordExport} 使用。
     *
     * @param bundle 配置包
     * @param selectedKeys 所选键集合
     * @return 包含{@code nodes}、{@code edges}、{@code startNode}字段的映射
     */
    private Map<String, Object> lineageSnapshot(TransferBundle bundle, List<String> selectedKeys) {
        java.util.Set<String> selected = selectedKeys == null || selectedKeys.isEmpty()
                ? bundle.resources().stream().map(TransferBundle.Resource::key).collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new))
                : new java.util.LinkedHashSet<>(selectedKeys);
        List<Map<String, Object>> nodes = new java.util.ArrayList<>();
        List<Map<String, Object>> edges = new java.util.ArrayList<>();
        for (TransferBundle.Resource resource : bundle.resources()) {
            if (!selected.contains(resource.key())) continue;
            String sourceKey = resource.latestResourceKey() == null ? resource.key() : resource.latestResourceKey();
            var key = TransferKey.parse(sourceKey);
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("id", resource.key());
            node.put("type", graphType(key.type().name()));
            node.put("label", resource.configuration().getOrDefault(key.type().codeField, resource.key()));
            node.put("code", resource.configuration().get(key.type().codeField));
            // 多个业务版本共用真实主键，包内别名只用于标识独立节点。
            Object owner = resource.configuration().get("_transferVersion") instanceof Map<?,?> version
                    ? version.get("resourceId") : key.id();
            node.put("refId",owner);
            nodes.add(node);
            for (TransferBundle.Reference reference : resource.references()) {
                if (!selected.contains(reference.targetKey())) continue;
                Map<String, Object> edge = new LinkedHashMap<>();
                edge.put("from", resource.key()); edge.put("to", reference.targetKey());
                edge.put("label", reference.path() == null ? "依赖" : reference.path());
                edges.add(edge);
            }
        }
        Map<String, Object> graph = new LinkedHashMap<>();
        graph.put("nodes", nodes); graph.put("edges", edges);
        graph.put("startNode", nodes.isEmpty() ? null : nodes.get(0));
        return graph;
    }

    /**
     * 统一迁移日志中血缘数据的结构。供 {@code lineage} 使用。
     *
     * @param source 供读取或转换的源数据，读取 {@code nodes}、{@code edges}等字段
     * @return 包含{@code nodes}、{@code edges}、{@code startNode}字段的映射
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> normalizeLineage(Map<String, Object> source) {
        List<Map<String, Object>> nodes = source.get("nodes") instanceof List<?> list
                ? list.stream().filter(Map.class::isInstance).map(item -> (Map<String, Object>) item).toList() : List.of();
        java.util.Set<String> nodeIds = nodes.stream().map(item -> String.valueOf(item.get("id")))
                .collect(java.util.stream.Collectors.toSet());
        List<Map<String, Object>> edges = source.get("edges") instanceof List<?> list
                ? list.stream().filter(Map.class::isInstance).map(item -> (Map<String, Object>) item)
                .filter(item -> nodeIds.contains(String.valueOf(item.get("from"))) && nodeIds.contains(String.valueOf(item.get("to"))))
                .toList() : List.of();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("nodes", nodes); result.put("edges", edges);
        result.put("startNode", nodes.isEmpty() ? null : nodes.get(0));
        return result;
    }

    /**
     * 将迁移资源类型转换为血缘节点类型。供 {@code lineageSnapshot} 使用。
     *
     * @param type 用于选择处理分支的类型
     * @return 图类型
     */
    private String graphType(String type) {
        return switch (type) {
            case "DATABASE" -> "DB";
            case "SFTP" -> "SFTP";
            case "EXTERNAL_DATASOURCE" -> "DATASOURCE";
            case "EXTERNAL_API" -> "API";
            case "LIST_LIBRARY" -> "LIST";
            default -> type;
        };
    }

    /**
     * 在缺少可用关系时构造空图。供 {@code lineage} 使用。
     *
     * @return 包含{@code nodes}、{@code edges}、{@code startNode}字段的映射
     */
    private Map<String, Object> emptyLineage() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("nodes", List.of()); result.put("edges", List.of()); result.put("startNode", null);
        return result;
    }

    /**
     * 保存本次迁移的操作记录。供 {@code recordExport} 使用。
     *
     * @param operationType 操作类型
     * @param status 状态值
     * @param operator 当前操作人标识
     * @param digest 用于核对内容一致性的摘要
     * @param roots 根节点
     * @param count 条目数
     * @param content 资源内容
     * @param error 导致本次处理失败的异常
     * @return 保存后的迁移日志主键
     */
    private Long saveLog(String operationType, String status, String operator, String digest,
                         List<String> roots, int count, Map<String, Object> content, String error) {
        OfflineTransferLog log = new OfflineTransferLog();
        log.setOperationType(operationType); log.setStatus(status); log.setOperator(operator);
        log.setPackageDigest(digest); log.setRootsJson(JSON.toJSONString(roots)); log.setResourceCount(count);
        log.setContentJson(JSON.toJSONString(content)); log.setErrorMessage(error); save(log);
        if (visibilityIndex != null) indexVisibility(log);
        return log.getId();
    }

    /**
     * 为后续权限过滤登记迁移涉及的资源。供 {@code saveLog} 使用。
     *
     * @param log 本次操作的日志记录
     */
    private void indexVisibility(OfflineTransferLog log) {
        var refs = new java.util.LinkedHashSet<String>();
        try {
            var content = log.getContentJson() == null ? new com.alibaba.fastjson.JSONObject() : JSON.parseObject(log.getContentJson());
            var result = content.getJSONObject("result");
            var mapping = result == null ? null : result.getJSONObject("resourceIdMapping");
            if ("IMPORT".equals(log.getOperationType()) && mapping != null && !mapping.isEmpty()) {
                for (String source : mapping.keySet()) {
                    var key = com.hengshucredit.rule.server.transfer.TransferKey.parse(source);
                    Long target = mapping.getLong(source);
                    if (target != null && target > 0) refs.add(key.type().name() + ":" + target);
                }
            } else {
                var graph = content.getJSONObject("lineage");
                var nodes = graph == null ? null : graph.getJSONArray("nodes");
                if (nodes != null) for (int i = 0; i < nodes.size(); i++) {
                    var key = com.hengshucredit.rule.server.transfer.TransferKey.parse(nodes.getJSONObject(i).getString("id"));
                    Long owner = nodes.getJSONObject(i).getLong("refId");
                    refs.add(key.type().name() + ":" + ("IMPORT".equals(log.getOperationType()) ? 0 : owner==null ? key.id() : owner));
                }
                if (refs.isEmpty() && log.getRootsJson() != null) for (String root : JSON.parseArray(log.getRootsJson(), String.class)) {
                    var key = com.hengshucredit.rule.server.transfer.TransferKey.parse(root);
                    refs.add(key.type().name() + ":" + ("IMPORT".equals(log.getOperationType()) ? 0 : key.id()));
                }
            }
            if (refs.isEmpty()) refs.add("TRANSFER_LOG:0");
        } catch (RuntimeException error) { refs.clear(); refs.add("UNREADABLE:0"); }
        var indexed = new java.util.ArrayList<com.hengshucredit.rule.server.mapper.OfflineTransferLogResourceMapper.Reference>();
        for (String ref : refs) {
            int split = ref.indexOf(':');
            indexed.add(new com.hengshucredit.rule.server.mapper.OfflineTransferLogResourceMapper.Reference(ref.substring(0, split), Long.valueOf(ref.substring(split + 1))));
        }
        visibilityIndex.index(log.getId(), indexed);
    }
}
