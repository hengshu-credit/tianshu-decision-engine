package com.hengshucredit.rule.server.transfer;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.*;
import com.hengshucredit.rule.server.governance.*;
import com.hengshucredit.rule.server.mapper.GovernedResourceMapper;
import com.hengshucredit.rule.server.security.ConsoleAccessGuard;
import com.hengshucredit.rule.server.service.ResourceVersionService;
import com.hengshucredit.rule.server.service.RuleDefinitionService;
import com.hengshucredit.rule.server.service.RuleVersionBindingService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import java.util.*;

/**
 * 导出时记录源版本与字段契约，预检和写入时核对目标端状态、字段与显式绑定，再按真实身份重写引用。
 */
@Service
public class TransferVersionService {
    @Resource private ResourceVersionService resources;
    @Resource private GovernanceApprovalService approvals;
    @Resource private GovernanceResourceBootstrapService bootstrap;
    @Resource private GovernedResourceMapper governedResources;
    @Resource private RuleVersionBindingService rules;
    @Resource private RuleDefinitionService definitions;
    @Resource private ConsoleAccessGuard access;

    /**
     * 将常量、模型输出及对象根引用归到实际持有版本的资源类别。
     *
     * @param type 原始引用类型
     * @return 版本所属的治理类型
     */
    static String ownerType(String type) {
        return switch (type) { case "CONSTANT" -> "VARIABLE"; case "MODEL_OUTPUT" -> "MODEL"; case "DATA_OBJECT_ROOT" -> "DATA_OBJECT"; default -> type; };
    }

    /**
     * 导出前读取可见的版本身份、快照摘要和字段契约，最新版只登记所属资源。
     *
     * @param configuration 待迁移的业务配置
     * @return 可供目标环境逐项核对的版本声明
     */
    public List<Map<String, Object>> describe(Object configuration) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (var reference : TransferVersionReferences.scan(configuration)) {
            access.requireResource(ownerType(reference.refType()), "view");
            Map<String, Object> row = reference.descriptor();
            if ("LATEST".equals(reference.versionSource())) {
                row.put("ownerId", reference.refId()); rows.add(row); continue;
            }
            if ("RULE".equals(reference.refType())) {
                var version = rules.resolveSnapshot(reference.refId(), reference.versionId());
                row.put("ownerId", reference.refId()); row.put("version", RuleVersionBindingService.businessVersion(version));
                row.put("sourceSnapshotId", version.getId()); row.put("digest", version.getArtifactDigest());
            } else if (TransferVersionReferences.sourceType(reference.refType())
                    && "BUSINESS_VERSION".equals(reference.versionSource())) {
                var head = resources.configurationVersion(reference.refType(),reference.refId(),reference.versionId());
                row.put("ownerId",reference.refId());
                row.put("sourceGovernedSnapshotId",head.getId());
                row.put("version",head.getDisplayVersion());
                row.put("digest",head.getSnapshotDigest());
            } else {
                var metadata = resources.field(reference.refType(), reference.refId(), reference.versionId(),
                        "SNAPSHOT".equals(reference.versionSource()) ? null : reference.versionSource());
                if ("BUSINESS_VERSION".equals(reference.versionSource())) {
                    Long owner = Long.valueOf(String.valueOf(metadata.get("versionOwnerId")));
                    var head = resources.configurationVersion(ownerType(reference.refType()), owner, reference.versionId());
                    row.put("sourceGovernedSnapshotId", head.getId());
                    row.put("digest", head.getSnapshotDigest());
                }
                row.put("ownerId", metadata.get("versionOwnerId")); row.put("version", metadata.get("displayVersion"));
                row.put("label", metadata.getOrDefault("label", metadata.get("funcName")));
                row.put("valueType", metadata.getOrDefault("valueType", metadata.get("returnType")));
                if ("FUNCTION".equals(reference.refType())) row.put("paramsJson", metadata.get("paramsJson"));
            }
            rows.add(row);
        }
        return rows;
    }

    /**
     * 提供可选择的已发布版本，只返回公开的版本与字段信息。
     *
     * @param refType 字段或资源的引用类型
     * @param ownerId 版本所属业务资源主键
     * @return 规则绑定或治理版本的候选列表
     */
    public List<Map<String, Object>> candidates(String refType, Long ownerId) {
        String type = ownerType(refType); access.requireResource(type, "view");
        if ("RULE".equals(type)) {
            return rules.publishedVersions(ownerId).stream().filter(row -> !Boolean.FALSE.equals(row.get("available"))).map(row -> {
                Map<String, Object> option = new LinkedHashMap<>();
                option.put("versionId", row.get("bindingId")); option.put("snapshotId", row.get("id"));
                option.put("version", row.get("version")); option.put("fields", List.of()); return option;
            }).toList();
        }
        bootstrap.ensure(type, ownerId);
        return ResourceVersionLines.heads(approvals.versions(type, ownerId)).stream().filter(ResourceVersionLines::published).map(version -> {
            JSONObject payload = JSON.parseObject(version.getSnapshotJson());
            Map<String, Object> option = new LinkedHashMap<>();
            option.put("versionId", version.getId()); option.put("snapshotId", version.getId());
            option.put("version", version.getDisplayVersion()); option.put("revision", version.getVersionNo());
            option.put("fields", fields(refType, payload)); return option;
        }).toList();
    }

    /**
     * 仅提取对象字段或模型输出的最小展示信息。
     *
     * @param type 迁移资源类型
     * @param payload 已发布版本的公开配置
     * @return 含主键、标签及值类型的字段列表
     */
    private List<Map<String, Object>> fields(String type, JSONObject payload) {
        String collection = "MODEL_OUTPUT".equals(type) ? "outputFields" : "DATA_OBJECT".equals(type) ? "fields" : null;
        if (collection == null || payload.getJSONArray(collection) == null) return List.of();
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object raw : payload.getJSONArray(collection)) {
            JSONObject field = (JSONObject) JSON.toJSON(raw);
            Map<String, Object> row = new LinkedHashMap<>(); row.put("id", field.get("id"));
            row.put("label", first(field, "varLabel", "fieldLabel", "varCode", "fieldName"));
            row.put("valueType", first(field, "varType", "fieldType")); result.add(row);
        }
        return result;
    }

    /**
     * 优先采用包内版本别名，未配置时按真实资源类型和所属主键定位。
     *
     * @param ref 已扫描的版本引用描述
     * @return 包内上游资源键
     */
    static String ownerKey(Map<String,Object> ref) {
        return Objects.toString(ref.get("packedResourceKey"),
                ownerType(String.valueOf(ref.get("refType"))) + ":" + ref.getOrDefault("ownerId", ref.get("refId")));
    }

    /**
     * 校验归档中的资源确实来自引用的指定快照或绑定，并核实子字段存在。
     *
     * @param ref 源版本引用描述
     * @param selected 本次选择的资源键索引
     * @return 可用于重绑的包内资源键，未随包提供时为 null
     */
    static String includedVersion(Map<String,Object> ref, Map<String,TransferBundle.Resource> selected) {
        String owner = ownerKey(ref);
        var packed = selected.get(owner);
        if (packed == null) return null;
        if (packed.configuration().get(TransferFreeze.META) instanceof Map<?,?> meta) {
            if (!ownerType(String.valueOf(ref.get("refType"))).equals(TransferKey.parse(owner).type().name())
                    || !Objects.equals(String.valueOf(meta.get("resourceId")),String.valueOf(ref.get("ownerId")))
                    || !Objects.equals(String.valueOf(meta.get("snapshotId")),String.valueOf(ref.get("sourceGovernedSnapshotId")))
                    || !Objects.equals(meta.get("digest"),ref.get("sourceGovernedDigest")))
                throw new IllegalArgumentException("包内引用与实际冻结快照不一致：" + owner);
        }
        boolean governed = "BUSINESS_VERSION".equals(ref.get("versionSource"));
        boolean nativeModel = "MODEL_OUTPUT".equals(ref.get("refType")) && "SNAPSHOT".equals(ref.get("versionSource"));
        if (!governed && !nativeModel && !"RULE_BINDING".equals(ref.get("versionSource"))) return null;
        Object expected = ref.get(governed ? "sourceGovernedSnapshotId" : "versionId");
        Object stored = packed.configuration().get(governed ? "_transferSourceGovernedSnapshot" : nativeModel
                ? "_transferSourceModelVersion" : "_transferSourceRuleBinding");
        if (expected == null || stored == null || !expected.toString().equals(stored.toString())) return null;
        if ("MODEL_OUTPUT".equals(ref.get("refType")))
            TransferModelFields.outputPath(packed.configuration(), TransferVersionReferences.positive(ref.get("refId")));
        if ("DATA_OBJECT".equals(ref.get("refType")))
            TransferObjectFieldIndex.of(packed.configuration()).path(TransferVersionReferences.positive(ref.get("refId")));
        return owner;
    }

    /**
     * 在尚未自动映射上游时，以用户显式绑定生成版本预检。
     *
     * @param selected 本次选择的资源列表
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @return 逐个版本引用的绑定与校验结论
     */
    public List<Map<String, Object>> preview(List<TransferBundle.Resource> selected, TransferImportOptions options) {
        return preview(selected, options, options.normalizedResourceBindings());
    }

    /**
     * 优先解析包内同版本和最新版依赖，外部目标逐项核对作用域、字段及版本一致性。
     *
     * @param selected 本次选择的资源列表
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param mappedOwners 已经确定的源资源到目标所属资源的映射
     * @return 包含有效性标记、映射及失败原因的预检明细
     */
    List<Map<String, Object>> preview(List<TransferBundle.Resource> selected, TransferImportOptions options,
                                      Map<String, Long> mappedOwners) {
        var included = TransferSelection.index(selected);
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String,String> consistent = new HashMap<>();
        for (var resource : selected) for (Map<String, Object> source : sourceDescriptors(resource)) {
            Map<String, Object> row = new LinkedHashMap<>(source);
            row.put("targetResourceType", ownerType(String.valueOf(source.get("refType"))));
            var binding = options.normalizedVersionBindings().get(String.valueOf(source.get("referenceKey")));
            row.put("binding", binding);
            Long projectId = options.projectBindings() == null ? options.targetProjectId()
                    : options.projectBindings().getOrDefault(String.valueOf(resource.configuration().get("projectId")), options.targetProjectId());
            String owner = includedVersion(source, included);
            if (source.containsKey("packedResourceKey") && (owner == null || binding != null))
                throw new IllegalArgumentException("请保留对应随包的固定版本，不允许改绑其他版本：" + source.get("path"));
            if (binding == null && resource.key().startsWith("RULE_VERSION:")) {
                String parent = "RULE:" + source.get("ownerId");
                var rule = included.get(parent);
                if (rule != null && rule.fixedBusinessVersion() != null && rule.fixedBusinessVersion().longValue() == TransferVersionReferences.positive(source.get("version")))
                    owner = parent;
            }
            if ("LATEST".equals(source.get("versionSource"))) {
                row.put("valid",false);
                row.put("message","旧包未固定子规则版本，请从源环境重新导出");
                rows.add(row);
                continue;
            }
            if (binding == null && owner != null) {
                row.put("includedModel", owner);
                row.put("valid", true);
                rows.add(row);
                continue;
            }
            try {
                if (binding == null && options.updatingSetProject()) binding = verifiedSourceBinding(source,options.normalizedScope(), projectId);
                checkMappedOwner(mappedOwners, source, binding);
                row.put("target", target(source, binding, options.normalizedScope(), projectId));
                checkVersionLine(consistent, source, binding);
                row.put("valid", true);
            }
            catch (IllegalArgumentException | IllegalStateException invalid) { row.put("valid", false); row.put("message", invalid.getMessage()); }
            rows.add(row);
        }
        return rows;
    }

    /**
     * 兼容以独立规则版本资源表达固定引用的旧包。
     *
     * @param resource 当前迁移资源及引用描述
     * @return 标准格式的源版本描述
     */
    private List<Map<String, Object>> sourceDescriptors(TransferBundle.Resource resource) {
        if (!resource.key().startsWith("RULE_VERSION:")) return TransferVersionReferences.descriptors(resource);
        Map<String, Object> row = new LinkedHashMap<>(); row.put("referenceKey", resource.key()); row.put("sourceResourceKey", resource.key());
        row.put("refType", "RULE"); row.put("refId", resource.configuration().get("definitionId")); row.put("ownerId", resource.configuration().get("definitionId"));
        row.put("versionId", TransferKey.parse(resource.key()).id()); row.put("version", resource.configuration().get("versionNo")); row.put("versionSource", "RULE_BINDING");
        if (resource.configuration().get("snapshot") instanceof Map<?,?> snapshot) {
            row.put("sourceSnapshotId",resource.configuration().get("snapshotId"));
            row.put("digest",snapshot.get("artifactDigest"));
        }
        return List.of(row);
    }

    /**
     * 更新已有项目时仅在原来源身份和快照摘要可核验时沿用绑定，包内临时标识不得查询目标库。
     *
     * @param descriptor 来源版本及摘要证据
     * @param scope 资源作用范围
     * @param projectId 所属项目主键
     * @return 已复核的版本绑定，证据不足时为 null
     */
    private TransferVersionBinding verifiedSourceBinding(Map<String,Object> descriptor,String scope,Long projectId) {
        if (Boolean.TRUE.equals(descriptor.get("portable"))) return null; // 包内句柄不能用于查询目标库。
        Object expected = "RULE_BINDING".equals(descriptor.get("versionSource")) ? descriptor.get("sourceSnapshotId")
                : "BUSINESS_VERSION".equals(descriptor.get("versionSource")) ? descriptor.get("sourceGovernedSnapshotId") : null;
        if (expected == null || !(descriptor.get("digest") instanceof String digest) || digest.isBlank()) return null;
        Long owner = TransferVersionReferences.positive(descriptor.get("ownerId"));
        var binding = new TransferVersionBinding(owner,TransferVersionReferences.positive(descriptor.get("versionId")),
                TransferVersionReferences.positive(descriptor.get("refId")),TransferVersionReferences.positive(expected));
        var checked = target(descriptor,binding,scope,projectId);
        if (!digest.equals(checked.get("digest"))) throw new IllegalArgumentException("目标固定版本摘要与包内源快照不符");
        return binding;
    }

    /**
     * 导入写入前执行版本预检，在第一处无效关联上终止并报告引用键。
     *
     * @param selected 本次选择的资源列表
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     */
    public void validate(List<TransferBundle.Resource> selected, TransferImportOptions options) {
        for (var row : preview(selected, options)) if (!Boolean.TRUE.equals(row.get("valid")))
            throw new IllegalArgumentException(row.get("referenceKey") + ": " + row.get("message"));
    }

    /**
     * 在指定定义下定位业务版本对应的真实绑定。
     *
     * @param owner 规则定义主键
     * @param businessVersion 实际发布的业务版本号
     * @return 目标端规则版本绑定主键
     */
    Long ruleBinding(long owner, int businessVersion) { return rules.requireBusinessVersion(owner, businessVersion).getId(); }

    /**
     * 旧规则版本未单独选定目标时，优先复用同批次已导入且版本一致的绑定。
     *
     * @param source 含版本引用的源资源
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param idMap 源资源键到目标业务主键的映射
     * @param projectId 所属项目主键
     * @param included 本次包含的资源索引
     * @param importedHeads 按包内键收集的目标快照或规则绑定主键
     * @return 已核实的目标规则版本绑定 ID
     */
    public Long bindLegacyRule(TransferBundle.Resource source, TransferImportOptions options, Map<String,Long> idMap, Long projectId,
                               Map<String,TransferBundle.Resource> included, Map<String,Long> importedHeads) {
        if (!options.normalizedVersionBindings().containsKey(source.key())) {
            String key = "RULE:" + source.configuration().get("definitionId");
            var parent = included.get(key);
            if (parent != null && parent.fixedBusinessVersion() != null && importedHeads.containsKey(key)
                    && parent.fixedBusinessVersion().longValue() == TransferVersionReferences.positive(source.configuration().get("versionNo")))
                return importedHeads.get(key);
        }
        return bindLegacyRule(source,options,idMap,projectId);
    }

    /**
     * 解析并复核旧包指定的目标规则版本，同时检查规则主键映射与版本所属定义一致。
     *
     * @param source 含版本引用的源资源
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param idMap 源资源键到目标业务主键的映射
     * @param projectId 所属项目主键
     * @return 目标规则绑定主键
     */
    public Long bindLegacyRule(TransferBundle.Resource source, TransferImportOptions options, Map<String, Long> idMap, Long projectId) {
        var descriptor = sourceDescriptors(source).get(0);
        var binding = options.normalizedVersionBindings().get(source.key());
        if (binding == null && options.updatingSetProject()) binding = verifiedSourceBinding(descriptor, options.normalizedScope(), projectId);
        target(descriptor, binding, options.normalizedScope(), projectId);
        Long owner = idMap.get("RULE:" + descriptor.get("ownerId"));
        if (owner != null && !owner.equals(binding.resourceId())) throw new IllegalArgumentException("目标规则版本与资源关联不一致");
        return binding.versionId();
    }

    /**
     * 依据显式绑定重写版本引用，兼容没有包内字段索引的调用方。
     *
     * @param configuration 待迁移的业务配置
     * @param source 含版本引用的源资源
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param idMap 源资源键到目标业务主键的映射
     * @param projectId 所属项目主键
     * @return 按引用位置记录的目标映射
     */
    public Map<String, Object> rewrite(Map<String, Object> configuration, TransferBundle.Resource source,
                                       TransferImportOptions options, Map<String, Long> idMap, Long projectId) {
        return rewrite(configuration, source, options, idMap, projectId, Map.of(), Map.of());
    }

    /**
     * 结合本次资源与子字段映射重写版本引用，未额外指定新版本头。
     *
     * @param configuration 待迁移的业务配置
     * @param source 含版本引用的源资源
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param idMap 源资源键到目标业务主键的映射
     * @param projectId 所属项目主键
     * @param included 本次包含的资源索引
     * @param childMap 按源资源键保存的子字段主键映射
     * @return 每个版本引用的重写结果
     */
    public Map<String,Object> rewrite(Map<String,Object> configuration, TransferBundle.Resource source,
            TransferImportOptions options, Map<String,Long> idMap, Long projectId,
            Map<String,TransferBundle.Resource> included, Map<String,Map<Long,Long>> childMap) {
        return rewrite(configuration,source,options,idMap,projectId,included,childMap,Map.of());
    }

    /**
     * 按已核定的资源、字段和版本身份原地改写操作数与镜像，脚本只按语法树位置倒序替换 ID 实参。
     *
     * @param configuration 待迁移的业务配置
     * @param source 含版本引用的源资源
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param idMap 源资源键到目标业务主键的映射
     * @param projectId 所属项目主键
     * @param included 本次包含的资源索引
     * @param childMap 按源资源键保存的子字段主键映射
     * @param importedHeads 按包内键收集的目标快照或规则绑定主键
     * @return 以引用选择键索引的实际映射
     */
    Map<String,Object> rewrite(Map<String,Object> configuration, TransferBundle.Resource source, TransferImportOptions options,
            Map<String,Long> idMap, Long projectId, Map<String,TransferBundle.Resource> included,
            Map<String,Map<Long,Long>> childMap, Map<String,Long> importedHeads) {
        Map<String, Map<String, Object>> descriptors = new LinkedHashMap<>();
        TransferVersionReferences.descriptors(source).forEach(row -> descriptors.put(String.valueOf(row.get("path")), row));
        Map<String, Object> mappings = new LinkedHashMap<>();
        Map<String, String> consistent = new HashMap<>();
        Map<String, List<ScriptEdit>> scriptEdits = new LinkedHashMap<>();
        for (var reference : TransferVersionReferences.scan(source.configuration())) {
            var descriptor = descriptors.get(reference.path());
            var binding = options.normalizedVersionBindings().get(reference.key(source.key()));
            if (descriptor.containsKey("packedResourceKey") && binding!=null)
                throw new IllegalArgumentException("随包引用禁止手动改绑：" + reference.path());
            if (binding == null) {
                String owner = includedVersion(descriptor, included);
                if (owner == null && descriptor.containsKey("packedResourceKey"))
                    throw new IllegalArgumentException("缺少随包固定版本：" + reference.path());
                if (owner != null && "RULE".equals(reference.refType())) {
                    Long targetId = idMap.get(owner), version = importedHeads.get(owner);
                    if (targetId == null || version == null) throw new IllegalArgumentException("固定子规则尚未分配目标版本：" + reference.path());
                    if (reference.scriptPath() != null) {
                        var edits = scriptEdits.computeIfAbsent(reference.scriptPath(), ignored -> new ArrayList<>());
                        edits.add(new ScriptEdit(reference.idStart(), reference.idEnd(), JSON.toJSONString(targetId.toString())));
                        edits.add(new ScriptEdit(reference.versionStart(), reference.versionEnd(), JSON.toJSONString(version.toString())));
                    } else {
                        TransferJsonPath.replace(configuration,TransferJsonPath.child(reference.path(),reference.idField()),targetId);
                        TransferJsonPath.replace(configuration,TransferJsonPath.child(reference.path(),reference.versionField()),version);
                    }
                    mappings.put(reference.key(source.key()),Map.of("refId",targetId,"versionId",version,"mode","FIXED"));
                    continue;
                }
                if (owner != null) {
                    Long targetOwner = idMap.get(owner);
                    Long fieldId = Set.of("MODEL_OUTPUT", "DATA_OBJECT").contains(reference.refType())
                            ? childMap.getOrDefault(owner, Map.of()).get(reference.refId()) : targetOwner;
                    if (targetOwner == null || fieldId == null) throw new IllegalArgumentException("缺少随包资源或字段的导入结果：" + owner + " " + reference.path());
                    Long version = importedHeads.get(owner);
                    if (version == null)
                        throw new IllegalArgumentException("随包依赖尚未发布或未取得本次目标版本，请先发布上游：" + owner);
                    binding = new TransferVersionBinding(targetOwner, version, fieldId, version);
                }
            }
            if ("LATEST".equals(reference.versionSource()) && binding==null)
                throw new IllegalArgumentException("旧包缺少冻结的子规则版本，请重新导出：" + reference.path());
            String scope = "GLOBAL".equals(configuration.get("scope")) ? "GLOBAL" : options.normalizedScope();
            if (binding == null && options.updatingSetProject()) binding = verifiedSourceBinding(descriptor,scope,projectId);
            Map<String, Object> target = new LinkedHashMap<>(target(descriptor, binding, scope, projectId));
            String type = ownerType(reference.refType());
            if (includedVersion(descriptor,included)==null && target.get("snapshotId")!=null)
                target.put("externalVersionType",type);
            checkMappedOwner(idMap, descriptor, binding);
            checkVersionLine(consistent, descriptor, binding);
            if (reference.scriptPath() != null) {
                var edits = scriptEdits.computeIfAbsent(reference.scriptPath(), ignored -> new ArrayList<>());
                edits.add(new ScriptEdit(reference.idStart(), reference.idEnd(), JSON.toJSONString(String.valueOf(target.get("refId")))));
                if (reference.versionStart() != null) edits.add(new ScriptEdit(reference.versionStart(), reference.versionEnd(), JSON.toJSONString(("RULE".equals(type) ? "" : "BUSINESS_VERSION:") + binding.versionId())));
                mappings.put(reference.key(source.key()), target); continue;
            }
            @SuppressWarnings("unchecked") Map<String, Object> operand = new LinkedHashMap<>((Map<String, Object>) (reference.path().isEmpty() ? configuration : TransferJsonPath.read(configuration, reference.path())));
            operand.put(reference.idField(), target.get("refId")); operand.put(reference.versionField(), binding.versionId());
            if (reference.path().contains("/sourceVersions/") || "FIELD_VALIDATION".equals(reference.refType())) {
                TransferJsonPath.replace(configuration,reference.path(),operand);
                mappings.put(reference.key(source.key()),target);
                continue;
            }
            operand.put("versionOwnerId", binding.resourceId()); operand.put("version", target.get("version")); operand.put("displayVersion", target.get("version"));
            if (!"RULE".equals(type)) operand.put("versionSource", "BUSINESS_VERSION");
            if (target.get("code") != null) operand.put("FUNCTION".equals(type) ? "functionCode" : "code", target.get("code"));
            if (target.get("label") != null) operand.put("label", target.get("label"));
            if (reference.path().isEmpty()) { configuration.clear(); configuration.putAll(operand); }
            else TransferJsonPath.replace(configuration, reference.path(), operand);
            for (String alias : reference.aliases()) TransferJsonPath.replace(configuration, alias, target.get("refId"));
            mappings.put(reference.key(source.key()), target);
        }
        scriptEdits.forEach((path, edits) -> {
            StringBuilder text = new StringBuilder(String.valueOf(TransferJsonPath.read(configuration, path)));
            edits.stream().sorted(Comparator.comparingInt(ScriptEdit::start).reversed()).forEach(edit -> text.replace(edit.start(), edit.end(), edit.value()));
            TransferJsonPath.replace(configuration, path, text.toString());
        });
        return mappings;
    }

    /**
     * 确认同一源版本的不同字段始终指向同一目标资源和版本。
     *
     * @param reviewed 当前已确认的源版本与目标版本对应表
     * @param source 源版本引用描述
     * @param binding 目标资源、版本及预期快照的绑定
     */
    private static void checkVersionLine(Map<String,String> reviewed, Map<String,Object> source, TransferVersionBinding binding) {
        String key = ownerType(String.valueOf(source.get("refType"))) + ":" + source.getOrDefault("ownerId", source.get("refId"))
                + ":" + source.get("versionSource") + ":" + source.get("versionId");
        String target = binding.resourceId() + ":" + binding.versionId();
        String previous = reviewed.putIfAbsent(key, target);
        if (previous != null && !previous.equals(target))
            throw new IllegalArgumentException("同一源版本的字段必须绑定同一个目标版本：" + key + "，当前选择为 " + previous + " 和 " + target);
    }

    /**
     * 检查显式固定版本与资源映射是否指向同一所有者。
     *
     * @param mapped 已确认的资源主键映射
     * @param descriptor 来源版本和所属资源身份
     * @param binding 目标资源、版本及预期快照的绑定
     */
    private static void checkMappedOwner(Map<String, Long> mapped, Map<String, Object> descriptor, TransferVersionBinding binding) {
        if (binding == null || descriptor.get("ownerId") == null) return;
        String ownerKey = ownerKey(descriptor);
        Long target = mapped.get(ownerKey);
        if (target != null && !target.equals(binding.resourceId()))
            throw new IllegalArgumentException("固定版本归属不一致：" + descriptor.get("referenceKey") + " 引用的 " + ownerKey
                    + " 映射到目标 #" + target + "，所选版本属于 #" + binding.resourceId() + "。请核对关联后重新预检");
    }

    /**
     * 只修改已定位脚本实参的替换指令，同一脚本内按偏移倒序执行。
     *
     * @param start 替换起点，包含该字符
     * @param end 替换结束位置，不含该字符
     * @param value 准备写入的脚本文本
     */
    private record ScriptEdit(int start, int end, String value) { }

    /**
     * 检查绑定目标的权限、范围、当前快照和字段契约。规则按真实绑定验证制品，函数另核对参数类型。
     *
     * @param source 源版本引用描述
     * @param binding 目标资源、版本及预期快照的绑定
     * @param scope 资源作用范围
     * @param projectId 所属项目主键
     * @return 可用于重写的目标身份、版本摘要和展示信息
     */
    protected Map<String, Object> target(Map<String, Object> source, TransferVersionBinding binding, String scope, Long projectId) {
        boolean latest = "LATEST".equals(source.get("versionSource"));
        if (binding == null || binding.resourceId() == null || !latest && (binding.versionId() == null || binding.expectedSnapshotId() == null))
            throw new IllegalArgumentException("请选择目标资源、版本和对应字段，并重新预检");
        String refType = String.valueOf(source.get("refType")), type = ownerType(refType);
        access.requireResource(type, "view");
        Map<String, Object> result = new LinkedHashMap<>(); result.put("resourceId", binding.resourceId()); result.put("versionId", binding.versionId());
        if ("RULE".equals(type)) {
            RuleDefinition definition = org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                    && !org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                    ? definitions.getOne(new LambdaQueryWrapper<RuleDefinition>().eq(RuleDefinition::getId, binding.resourceId()).last("FOR UPDATE"))
                    : definitions.getById(binding.resourceId());
            if (definition == null || Integer.valueOf(-1).equals(definition.getStatus())) throw new IllegalArgumentException("目标规则不存在或已删除");
            checkScope(definition.getScope(), definition.getProjectId(), scope, projectId);
            result.put("ownerLabel", definition.getRuleName()); result.put("code", definition.getRuleCode());
            if (latest) {
                if (!Integer.valueOf(1).equals(definition.getStatus()) || definition.getPublishedVersion() == null) throw new IllegalArgumentException("目标规则尚未发布");
                result.put("refId", binding.resourceId()); result.put("mode", "LATEST"); return result;
            }
            var version = rules.resolveSnapshot(binding.resourceId(), binding.versionId());
            if (!Objects.equals(version.getId(), binding.expectedSnapshotId())) throw new IllegalStateException("目标规则固定版本已变化：规则 " + binding.resourceId() + " 的版本绑定 ID " + binding.versionId() + " 当前对应快照 " + version.getId() + "，预检记录的是 " + binding.expectedSnapshotId() + "，请重新预检");
            if (version.getArtifactId() == null || version.getRevisionId() == null) throw new IllegalArgumentException("目标规则版本缺少执行制品");
            result.put("refId", binding.resourceId()); result.put("snapshotId", version.getId()); result.put("version", RuleVersionBindingService.businessVersion(version));
            result.put("digest", version.getArtifactDigest()); return result;
        }
        GovernedResource owner = governedResources.selectOne(new LambdaQueryWrapper<GovernedResource>()
                .eq(GovernedResource::getResourceType, type).eq(GovernedResource::getResourceId, binding.resourceId())
                .last(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                        && !org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly(), "FOR UPDATE"));
        if (owner == null || "DELETED".equals(owner.getEffectiveStatus())) throw new IllegalArgumentException("目标资源不存在或已删除");
        Long selected = latest ? owner.getEffectiveVersionId() : binding.versionId();
        if (selected == null) throw new IllegalArgumentException("目标资源尚无已发布的生产版本");
        var version = resources.configurationVersion(type, binding.resourceId(), selected);
        if (!latest && !version.getId().equals(binding.expectedSnapshotId())) throw new IllegalStateException("目标资源固定版本已变化：" + type + " #" + binding.resourceId() + " 的版本绑定 ID " + binding.versionId() + " 当前对应快照 " + version.getId() + "，预检记录的是 " + binding.expectedSnapshotId() + "，请重新预检");
        JSONObject payload = JSON.parseObject(version.getSnapshotJson());
        result.put("ownerLabel", first(payload, "varLabel", "objectLabel", "modelName", "funcName", "apiName", "varCode", "objectCode", "modelCode", "funcCode", "apiCode"));
        if ("EXTERNAL_API".equals(type)) {
            // APIs inherit scope from their datasource; the runtime resolver validates this exact version's owner.
            var call = new com.hengshucredit.rule.core.engine.ResourceVersionCall(refType, binding.resourceId(), binding.versionId(), "", List.of(), null, null, "BUSINESS_VERSION");
            resources.validateScope(call, "GLOBAL".equals(scope) ? 0L : projectId);
        } else checkScope(payload.getString("scope"), payload.getLong("projectId"), scope, projectId);
        Long refId = binding.resourceId(); JSONObject field = payload;
        if (Set.of("DATA_OBJECT", "MODEL_OUTPUT").contains(refType)) {
            if (binding.fieldId() == null) throw new IllegalArgumentException("请选择目标版本中的字段");
            String collection = "MODEL_OUTPUT".equals(refType) ? "outputFields" : "fields";
            field = payload.getJSONArray(collection) == null ? null : payload.getJSONArray(collection).stream()
                    .map(raw -> (JSONObject) JSON.toJSON(raw)).filter(item -> Objects.equals(item.getLong("id"), binding.fieldId())).findFirst().orElse(null);
            if (field == null) throw new IllegalArgumentException("所选字段不属于目标版本");
            refId = binding.fieldId();
        }
        if ("CONSTANT".equals(refType) && !"CONSTANT".equals(payload.getString("varSource"))) throw new IllegalArgumentException("目标版本不是常量");
        String valueType = "MODEL".equals(refType) ? "OBJECT" : first(field, "varType", "fieldType", "returnType");
        if (source.get("valueType") != null && valueType != null && !String.valueOf(source.get("valueType")).equalsIgnoreCase(valueType))
            throw new IllegalArgumentException("目标版本字段类型与源版本不兼容");
        if ("FUNCTION".equals(type) && source.get("paramsJson") != null && !parameterTypes(String.valueOf(source.get("paramsJson"))).equals(parameterTypes(payload.getString("paramsJson"))))
            throw new IllegalArgumentException("目标函数版本的参数契约不兼容");
        result.put("refId", refId); result.put("snapshotId", version.getId()); result.put("version", version.getDisplayVersion()); result.put("digest", version.getSnapshotDigest());
        String code = "MODEL_OUTPUT".equals(refType) ? payload.getString("modelCode") + "." + first(field, "fieldName", "featureName", "scriptName")
                : first(field, "scriptName", "varCode", "modelCode", "funcCode", "apiCode", "fieldName");
        result.put("code", code);
        result.put("label", first(field, "varLabel", "modelName", "funcName", "apiName", "fieldLabel")); return result;
    }

    /**
     * 按声明顺序提取函数参数业务类型，兼容旧版 varType 属性。
     *
     * @param json 函数参数声明 JSON
     * @return 用于跨版本比较的类型序列
     */
    private List<String> parameterTypes(String json) {
        if (json == null || json.isBlank()) return List.of();
        return JSON.parseArray(json).stream().map(value -> (JSONObject) JSON.toJSON(value)).map(value -> Objects.toString(value.get("type"), Objects.toString(value.get("varType"), ""))).toList();
    }
    /**
     * 检查目标版本能否被导入项目引用，全局范围仅可引用全局资源。
     *
     * @param targetScope 目标资源范围
     * @param targetProject 目标资源所属项目主键
     * @param scope 本次导入范围
     * @param projectId 当前导入项目主键
     */
    private static void checkScope(String targetScope, Long targetProject, String scope, Long projectId) {
        if (!"GLOBAL".equals(targetScope) && ("GLOBAL".equals(scope) || projectId == null || !Objects.equals(projectId, targetProject)))
            throw new IllegalArgumentException("目标版本不属于导入项目或全局范围");
    }
    /**
     * 在不同类型资源的候选展示属性中取首个有效文本。
     *
     * @param value 公开资源或字段配置
     * @param keys 按优先级排列的候选属性名
     * @return 首个非空白值，无匹配时为 null
     */
    private static String first(JSONObject value, String... keys) {
        for (String key : keys) { String text = value.getString(key); if (text != null && !text.isBlank()) return text; } return null;
    }
}
