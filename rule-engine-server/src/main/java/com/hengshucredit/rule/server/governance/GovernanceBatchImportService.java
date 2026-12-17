package com.hengshucredit.rule.server.governance;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.core.compiler.ConstantValueCodec;
import com.hengshucredit.rule.model.dto.GovernanceDraftRequest;
import com.hengshucredit.rule.model.dto.ParsedConstant;
import com.hengshucredit.rule.model.dto.ParsedConstantGroup;
import com.hengshucredit.rule.model.dto.ParsedField;
import com.hengshucredit.rule.model.dto.ParsedObject;
import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;
import com.hengshucredit.rule.model.entity.RuleDataObject;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.model.enums.GovernanceAction;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.mapper.RuleDataObjectMapper;
import com.hengshucredit.rule.server.mapper.RuleVariableMapper;
import com.hengshucredit.rule.server.service.parser.DdlTableParser;
import com.hengshucredit.rule.server.service.parser.JavaEntityParser;
import com.hengshucredit.rule.server.service.parser.JsonSchemaParser;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 将 Java、JSON 和 DDL 导入内容组装成统一审批草稿。批次先核对编码与上游对象，再为实际变化项创建申请。
 */
@Service
public class GovernanceBatchImportService {

    @Resource
    private JavaEntityParser javaEntityParser;
    @Resource
    private JsonSchemaParser jsonSchemaParser;
    @Resource
    private DdlTableParser ddlTableParser;
    @Resource
    private RuleVariableMapper variableMapper;
    @Resource
    private RuleDataObjectMapper dataObjectMapper;
    @Resource
    private GovernedResourceAdapterRegistry adapterRegistry;
    @Resource
    private GovernanceApprovalService approvalService;
    @Resource private com.hengshucredit.rule.server.security.ConsoleProjectAccess projects;

    /**
     * 从 Java 常量声明解析编码和默认值，交给批量草稿流程。
     *
     * @param projectId 所属项目主键
     * @param scope 资源作用范围
     * @param javaSource 待解析的Java源码
     * @param actor 当前操作人标识
     * @return 申请编号列表与常量数量，解析失败时含错误说明
     */
    @Transactional
    public Map<String, Object> importConstantsFromJava(
            Long projectId, String scope, String javaSource, String actor) {
        ParsedConstantGroup parsed;
        try {
            parsed = javaEntityParser.parseConstants(javaSource);
        } catch (RuntimeException exception) {
            return failure(exception.getMessage());
        }
        if (parsed == null || parsed.getConstants() == null
                || parsed.getConstants().isEmpty()) {
            return failure("未能从 Java 源码中解析出任何常量，请检查源码格式");
        }
        return importConstants(projectId, scope, parsed, actor);
    }

    /**
     * 根据 JSON 顶层键值创建常量草稿。
     *
     * @param projectId 所属项目主键
     * @param scope 资源作用范围
     * @param jsonContent 原始JSON文本
     * @param actor 当前操作人标识
     * @return 草稿统计或解析、编码冲突信息
     */
    @Transactional
    public Map<String, Object> importConstantsFromJson(
            Long projectId, String scope, String jsonContent, String actor) {
        return importJsonValues(projectId, scope, jsonContent, actor, false);
    }

    /**
     * 将 JSON 值作为固定样例创建输入变量草稿。
     *
     * @param projectId 所属项目主键
     * @param scope 资源作用范围
     * @param jsonContent 原始JSON文本
     * @param actor 当前操作人标识
     * @return 输入变量数量和申请主键，或失败说明
     */
    @Transactional
    public Map<String, Object> importInputVariablesFromJson(Long projectId, String scope, String jsonContent, String actor) {
        return importJsonValues(projectId, scope, jsonContent, actor, true);
    }

    /**
     * 复用 JSON 常量解析器提取字段，按输入变量或常量分别建草稿。
     *
     * @param projectId 所属项目主键
     * @param scope 资源作用范围
     * @param jsonContent 原始JSON文本
     * @param actor 当前操作人标识
     * @param inputs 是否按输入变量处理，false表示常量
     * @return 批量处理结果，空对象或解析失败时含错误信息
     */
    private Map<String,Object> importJsonValues(Long projectId, String scope, String jsonContent, String actor, boolean inputs) {
        ParsedConstantGroup parsed;
        try {
            parsed = jsonSchemaParser.parseConstants(jsonContent);
        } catch (RuntimeException exception) {
            return failure(exception.getMessage());
        }
        if (parsed == null || parsed.getConstants() == null
                || parsed.getConstants().isEmpty()) {
            return failure("未能从 JSON 中解析出任何常量，请提供非空对象，值可为基本类型、数组或对象");
        }
        return importVariableDrafts(projectId, scope, parsed, actor, inputs);
    }

    /**
     * 解析 Java 类及嵌套字段，生成待审批数据对象。
     *
     * @param projectId 所属项目主键
     * @param scope 资源作用范围
     * @param javaSource 待解析的Java源码
     * @param objectType 待创建的数据对象类型
     * @param actor 当前操作人标识
     * @return 对象与字段统计、申请主键或失败原因
     */
    @Transactional
    public Map<String, Object> importDataObjectsFromJava(
            Long projectId, String scope, String javaSource,
            String objectType, String actor) {
        List<ParsedObject> parsed;
        try {
            parsed = javaEntityParser.parseEntities(javaSource);
        } catch (RuntimeException exception) {
            return failure(exception.getMessage());
        }
        if (parsed == null || parsed.isEmpty()) {
            return failure("未能从 Java 源码中解析出任何类定义，请检查源码格式");
        }
        return importDataObjects(projectId, scope, objectType,
                "JAVA", javaSource, parsed, actor);
    }

    /**
     * 解析 JSON 对象并保留原文供新对象用作固定样例。
     *
     * @param projectId 所属项目主键
     * @param scope 资源作用范围
     * @param jsonContent 原始JSON文本
     * @param objectCode 目标对象编码
     * @param objectType 待创建的数据对象类型
     * @param actor 当前操作人标识
     * @return 对象导入结果，未解析出字段时返回失败说明
     */
    @Transactional
    public Map<String, Object> importDataObjectsFromJson(
            Long projectId, String scope, String jsonContent,
            String objectCode, String objectType, String actor) {
        ParsedObject parsed;
        try {
            parsed = jsonSchemaParser.parseObject(jsonContent, objectCode);
        } catch (RuntimeException exception) {
            return failure(exception.getMessage());
        }
        if (parsed == null || parsed.getFields() == null
                || parsed.getFields().isEmpty()) {
            return failure("未能从 JSON 中解析出任何字段，请确保 JSON 格式正确");
        }
        return importDataObjects(projectId, scope, objectType,
                "JSON", jsonContent, List.of(parsed), actor);
    }

    /**
     * 解析建表语句中的表和列，按原始字段名生成对象草稿。
     *
     * @param projectId 所属项目主键
     * @param scope 资源作用范围
     * @param ddlSource 包含建表语句的文本
     * @param objectType 待创建的数据对象类型
     * @param actor 当前操作人标识
     * @return 对象导入统计或 DDL 解析错误
     */
    @Transactional
    public Map<String, Object> importDataObjectsFromDdl(
            Long projectId, String scope, String ddlSource,
            String objectType, String actor) {
        List<ParsedObject> parsed;
        try {
            parsed = ddlTableParser.parseCreateTables(ddlSource);
        } catch (RuntimeException exception) {
            return failure(exception.getMessage());
        }
        if (parsed == null || parsed.isEmpty()) {
            return failure("未能从 DDL 中解析出任何表结构，请检查 DDL 语法");
        }
        return importDataObjects(projectId, scope, objectType,
                "DDL", ddlSource, parsed, actor);
    }

    /**
     * 使用已解析的常量组进入变量批量导入流程。
     *
     * @param projectId 所属项目主键
     * @param scope 资源作用范围
     * @param parsed 解析器提取的变量定义列表
     * @param actor 当前操作人标识
     * @return 申请主键与常量统计，或冲突提示
     */
    Map<String, Object> importConstants(
            Long projectId, String scope, ParsedConstantGroup parsed,
            String actor) {
        return importVariableDrafts(projectId, scope, parsed, actor, false);
    }

    /**
     * 先校验整批编码、来源和取值，再为变化项创建申请，输入样例与常量默认值分开保存。
     *
     * @param projectId 所属项目主键
     * @param scope 资源作用范围
     * @param parsed 解析器提取的变量定义列表
     * @param actor 当前操作人标识
     * @param inputs 是否按输入变量处理，false表示常量
     * @return 批次条数、申请主键和分组信息，或冲突提示
     */
    private Map<String,Object> importVariableDrafts(Long projectId, String scope, ParsedConstantGroup parsed,
                                                     String actor, boolean inputs) {
        String source = inputs ? "INPUT" : "CONSTANT";
        String kind = inputs ? "输入变量" : "常量";
        String normalizedScope = normalizeScope(scope, projectId);
        Long effectiveProjectId = effectiveProjectId(
                normalizedScope, projectId);
        if (projects != null) projects.requirePermission((inputs ? "variable" : "constant") + ":upload", effectiveProjectId);
        List<ConstantDraft> pending = new ArrayList<>();
        Set<String> importedCodes = new LinkedHashSet<>();
        int order = 0;
        for (ParsedConstant constant : parsed.getConstants()) {
            if (constant.getConstCode() == null
                    || constant.getConstCode().isBlank()) {
                throw new IllegalArgumentException("导入" + kind + "的编码不能为空");
            }
            if (constant.getConstValue() == null) {
                throw new IllegalArgumentException(
                        "常量 [" + constant.getConstCode() + "] 缺少默认值");
            }
            RuleVariable existing = findVariable(
                    effectiveProjectId, normalizedScope,
                    constant.getConstCode());
            if (!importedCodes.add(constant.getConstCode())) {
                return failure("同一批次存在重复" + kind + "编码：" + constant.getConstCode());
            }
            if (existing != null && !source.equals(existing.getVarSource())) {
                return failure(kind + "编码 [" + constant.getConstCode() + (inputs ? "] 已被其他来源占用，请调整编码后导入" : "] 已被普通变量占用，请调整编码后导入"));
            }
            Map<String, Object> snapshot = existing == null
                    ? new LinkedHashMap<>()
                    : loadEffective(GovernanceResourceTypes.VARIABLE,
                    existing.getId());
            snapshot.put("projectId", effectiveProjectId);
            snapshot.put("scope", normalizedScope);
            snapshot.put("varCode", constant.getConstCode());
            snapshot.put("varLabel", firstNotBlank(
                    constant.getConstLabel(), constant.getConstCode()));
            snapshot.put("scriptName", firstNotBlank(
                    constant.getScriptName(), constant.getConstCode()));
            snapshot.put("varType", constant.getConstType());
            snapshot.put("varSource", source);
            if (inputs) {
                snapshot.put("exampleMode", "FIXED");
                snapshot.put("exampleValue", "STRING".equals(constant.getConstType())
                        ? JSON.toJSONString(constant.getConstValue()) : constant.getConstValue());
                snapshot.put("mockRuleId", null);
                snapshot.put("exampleCaseBinding", null);
            } else {
                snapshot.put("defaultValue", ConstantValueCodec.normalize(
                        constant.getConstType(), constant.getConstValue()));
            }
            snapshot.put("sortOrder", order++);
            snapshot.put("status", 1);
            snapshot.putIfAbsent("options", List.of());
            pending.add(new ConstantDraft(existing, snapshot));
        }

        List<Long> requestIds = new ArrayList<>();
        for (ConstantDraft item : pending) {
            GovernanceDraftRequest draft = draft(
                    GovernanceResourceTypes.VARIABLE,
                    item.existing() == null ? null : item.existing().getId(),
                    effectiveProjectId,
                    action(item.existing() != null,
                            item.existing() == null
                                    ? null : item.existing().getStatus()),
                    item.snapshot(),
                    "批量导入" + kind + " "
                            + item.snapshot().get("varCode"));
            GovernanceApprovalRequest created = createDraft(draft, actor);
            if (created != null) requestIds.add(created.getId());
        }
        Map<String, Object> result = success(requestIds);
        result.put(inputs ? "inputVariableCount" : "constantCount", pending.size());
        result.put("groupCode", parsed.getGroupCode());
        return result;
    }

    /**
     * 提前检查对象间引用，再合并原有字段并逐项建草稿，同批未生效的上游须先审批。
     *
     * @param projectId 所属项目主键
     * @param scope 资源作用范围
     * @param objectType 待创建的数据对象类型
     * @param sourceType Java、JSON 或 DDL 来源标识
     * @param sourceContent 导入时的原始文本
     * @param parsedObjects 待导入的对象及其字段定义
     * @param actor 当前操作人标识
     * @return 生成的申请及对象、字段统计，或未解决的依赖
     */
    Map<String, Object> importDataObjects(
            Long projectId, String scope, String objectType,
            String sourceType, String sourceContent,
            List<ParsedObject> parsedObjects, String actor) {
        String normalizedScope = normalizeScope(scope, projectId);
        Long effectiveProjectId = effectiveProjectId(
                normalizedScope, projectId);
        if (projects != null) projects.requirePermission("object:upload", effectiveProjectId);
        List<ParsedObject> objects = distinctObjects(parsedObjects);
        ReferenceResolution references = resolveObjectReferences(
                effectiveProjectId, normalizedScope, objects);
        if (!references.missing().isEmpty()
                || !references.batchPending().isEmpty()) {
            List<String> conflicts = new ArrayList<>(
                    references.missing());
            conflicts.addAll(references.batchPending());
            String message = references.batchPending().isEmpty()
                    ? "导入内容存在未生效的对象依赖："
                    + String.join("、", references.missing())
                    : "导入内容引用了同批次尚未生效的数据对象，"
                    + "请先单独导入并完成审批："
                    + String.join("、", references.batchPending());
            if (!references.missing().isEmpty()
                    && !references.batchPending().isEmpty()) {
                message += "；其他缺失依赖："
                        + String.join("、", references.missing());
            }
            Map<String, Object> result = failure(message);
            result.put("conflicts", conflicts);
            if (!references.batchPending().isEmpty()) {
                result.put("batchPendingDependencies",
                        references.batchPending());
            }
            return result;
        }

        List<ObjectDraft> pending = new ArrayList<>();
        int fieldCount = 0;
        for (ParsedObject parsed : objects) {
            if (parsed.getObjectCode() == null
                    || parsed.getObjectCode().isBlank()) {
                throw new IllegalArgumentException("导入数据对象的编码不能为空");
            }
            RuleDataObject existing = findDataObject(
                    effectiveProjectId, normalizedScope,
                    parsed.getObjectCode());
            Map<String, Object> snapshot = existing == null
                    ? new LinkedHashMap<>()
                    : loadEffective(GovernanceResourceTypes.DATA_OBJECT,
                    existing.getId());
            snapshot.put("projectId", effectiveProjectId);
            snapshot.put("scope", normalizedScope);
            snapshot.put("objectCode", parsed.getObjectCode());
            snapshot.put("objectLabel", firstNotBlank(
                    parsed.getObjectLabel(), parsed.getObjectCode()));
            snapshot.put("scriptName", firstNotBlank(
                    stringValue(snapshot.get("scriptName")), firstNotBlank(parsed.getScriptName(), parsed.getObjectCode())));
            if (existing == null && "JSON".equals(sourceType)) {
                snapshot.put("exampleMode", "FIXED");
                snapshot.put("exampleValue", sourceContent);
            }
            snapshot.put("objectType", objectType);
            snapshot.put("sourceType", sourceType);
            snapshot.put("sourceContent", sourceContent);
            snapshot.put("status", 1);
            List<Map<String, Object>> fields = mergeFields(
                    snapshot.get("fields"), parsed.getFields(),
                    effectiveProjectId, normalizedScope);
            snapshot.put("fields", fields);
            fieldCount += parsed.getFields() == null
                    ? 0 : parsed.getFields().size();
            pending.add(new ObjectDraft(existing, snapshot));
        }

        List<Long> requestIds = new ArrayList<>();
        for (ObjectDraft item : pending) {
            GovernanceDraftRequest draft = draft(
                    GovernanceResourceTypes.DATA_OBJECT,
                    item.existing() == null ? null : item.existing().getId(),
                    effectiveProjectId,
                    action(item.existing() != null,
                            item.existing() == null
                                    ? null : item.existing().getStatus()),
                    item.snapshot(),
                    "批量导入数据对象 "
                            + item.snapshot().get("objectCode"));
            GovernanceApprovalRequest created = createDraft(draft, actor);
            if (created != null) requestIds.add(created.getId());
        }
        Map<String, Object> result = success(requestIds);
        result.put("objectCount", pending.size());
        result.put("variableCount", fieldCount);
        return result;
    }

    /**
     * 按导入作用范围检查变量编码是否已占用。
     *
     * @param projectId 所属项目主键
     * @param scope 资源作用范围
     * @param code 待导入的变量编码
     * @return 同范围已有变量，未找到时为 null
     */
    protected RuleVariable findVariable(
            Long projectId, String scope, String code) {
        LambdaQueryWrapper<RuleVariable> wrapper =
                new LambdaQueryWrapper<RuleVariable>()
                        .eq(RuleVariable::getScope, scope)
                        .eq(RuleVariable::getVarCode, code);
        if (projectId == null || projectId == 0L) {
            wrapper.and(value -> value
                    .isNull(RuleVariable::getProjectId)
                    .or().eq(RuleVariable::getProjectId, 0L));
        } else {
            wrapper.eq(RuleVariable::getProjectId, projectId);
        }
        return variableMapper.selectOne(wrapper.last("LIMIT 1"));
    }

    /**
     * 检查导入范围内是否存在同编码的数据对象。
     *
     * @param projectId 所属项目主键
     * @param scope 资源作用范围
     * @param code 待导入的对象编码
     * @return 匹配的数据对象，未找到时为 null
     */
    protected RuleDataObject findDataObject(
            Long projectId, String scope, String code) {
        LambdaQueryWrapper<RuleDataObject> wrapper =
                new LambdaQueryWrapper<RuleDataObject>()
                        .eq(RuleDataObject::getScope, scope)
                        .eq(RuleDataObject::getObjectCode, code);
        if (projectId == null || projectId == 0L) {
            wrapper.and(value -> value
                    .isNull(RuleDataObject::getProjectId)
                    .or().eq(RuleDataObject::getProjectId, 0L));
        } else {
            wrapper.eq(RuleDataObject::getProjectId, projectId);
        }
        return dataObjectMapper.selectOne(wrapper.last("LIMIT 1"));
    }

    /**
     * 获取当前生产配置副本供导入时合并。
     *
     * @param resourceType 治理资源类型
     * @param resourceId 业务资源主键
     * @return 可独立编辑的字段映射
     */
    protected Map<String, Object> loadEffective(
            String resourceType, Long resourceId) {
        ResourceSnapshot snapshot = adapterRegistry.require(resourceType)
                .loadEffective(resourceId);
        return new LinkedHashMap<>(
                CanonicalJson.readMap(snapshot.snapshotJson()));
    }

    /**
     * 提交一条导入草稿，配置一致的条目无需新建申请。
     *
     * @param draft 申请动作、资源身份与待保存配置
     * @param actor 当前操作人标识
     * @return 新增申请，跳过时为 null
     */
    protected GovernanceApprovalRequest createDraft(
            GovernanceDraftRequest draft, String actor) {
        return approvalService.createImportDraft(draft, actor).orElse(null);
    }

    /**
     * 核验已有对象 ID，为可用的导入引用补入真实主键，区分缺失项与同批未生效项。
     *
     * @param projectId 所属项目主键
     * @param scope 资源作用范围
     * @param objects 待导入对象，成功解析的字段将回填引用 ID
     * @return 两类未解决依赖的清单
     */
    private ReferenceResolution resolveObjectReferences(
            Long projectId, String scope, List<ParsedObject> objects) {
        Set<String> batchObjectCodes = new LinkedHashSet<>();
        for (ParsedObject object : objects) {
            if (object.getObjectCode() != null
                    && !object.getObjectCode().isBlank()) {
                batchObjectCodes.add(object.getObjectCode());
            }
        }
        Set<String> missing = new LinkedHashSet<>();
        Set<String> batchPending = new LinkedHashSet<>();
        for (ParsedObject object : objects) {
            if (object.getFields() == null) {
                continue;
            }
            for (ParsedField field : object.getFields()) {
                if (field.getRefObjectId() != null
                        && field.getRefObjectId() > 0) {
                    RuleDataObject target = dataObjectMapper == null
                            ? null : dataObjectMapper.selectById(
                            field.getRefObjectId());
                    if (target == null || inactive(target)) {
                        missing.add("DATA_OBJECT:"
                                + field.getRefObjectId());
                    }
                    continue;
                }
                if (field.getRefObjectCode() == null
                        || field.getRefObjectCode().isBlank()) {
                    continue;
                }
                RuleDataObject target = findActiveReferencedObject(
                        projectId, scope, field.getRefObjectCode());
                if (target == null) {
                    if (batchObjectCodes.contains(
                            field.getRefObjectCode())) {
                        batchPending.add(field.getRefObjectCode());
                    } else {
                        missing.add(field.getRefObjectCode());
                    }
                } else {
                    field.setRefObjectId(target.getId());
                }
            }
        }
        return new ReferenceResolution(
                new ArrayList<>(missing),
                new ArrayList<>(batchPending));
    }

    /**
     * 优先检查当前范围，项目内找不到可用对象时再检查全局。
     *
     * @param projectId 所属项目主键
     * @param scope 资源作用范围
     * @param code 解析器提取的对象编码
     * @return 已启用的候选对象，缺失时为 null
     */
    private RuleDataObject findActiveReferencedObject(
            Long projectId, String scope, String code) {
        RuleDataObject target = findDataObject(projectId, scope, code);
        if (target != null && !inactive(target)) {
            return target;
        }
        if (!"GLOBAL".equals(scope)) {
            target = findDataObject(null, "GLOBAL", code);
        }
        return target != null && !inactive(target) ? target : null;
    }

    /**
     * 按父字段与原始字段名合并并保留已有主键，新字段用递减负数建立临时父子关系。
     *
     * @param rawExisting 当前快照里的字段数组
     * @param parsedFields 父字段在前的导入字段序列
     * @param projectId 所属项目主键
     * @param scope 资源作用范围
     * @return 合并后可供审批写入的字段列表
     */
    private List<Map<String, Object>> mergeFields(
            Object rawExisting, List<ParsedField> parsedFields,
            Long projectId, String scope) {
        List<Map<String, Object>> fields = maps(rawExisting);
        Map<String, Map<String, Object>> existingByKey = new HashMap<>();
        long nextTemporaryId = -1L;
        for (Map<String, Object> field : fields) {
            field.remove("objectId");
            field.remove("projectId");
            field.remove("scope");
            field.remove("createTime");
            field.remove("updateTime");
            existingByKey.put(fieldKey(
                    longValue(field.get("parentFieldId")),
                    stringValue(field.get("varCode"))), field);
            Long id = longValue(field.get("id"));
            if (id != null && id < 0) {
                nextTemporaryId = Math.min(nextTemporaryId, id - 1);
            }
        }
        Map<Long, Long> parsedIds = new HashMap<>();
        List<ParsedField> incoming = parsedFields == null
                ? List.of() : parsedFields;
        int order = 0;
        for (ParsedField parsed : incoming) {
            Long parentId = parsed.getParentFieldId() == null
                    ? null : parsedIds.get(parsed.getParentFieldId());
            if (parsed.getParentFieldId() != null && parentId == null) {
                throw new IllegalArgumentException(
                        "导入字段的父子顺序无效：" + parsed.getFieldName());
            }
            String key = fieldKey(parentId, parsed.getFieldName());
            Map<String, Object> field = existingByKey.get(key);
            if (field == null) {
                field = new LinkedHashMap<>();
                field.put("id", nextTemporaryId--);
                field.put("options", List.of());
                fields.add(field);
                existingByKey.put(key, field);
            }
            Long fieldId = longValue(field.get("id"));
            if (parsed.getTempId() != null) {
                parsedIds.put(parsed.getTempId(), fieldId);
            }
            field.put("projectId", projectId == null ? 0L : projectId);
            field.put("scope", scope);
            field.put("varCode", parsed.getFieldName());
            field.put("varLabel", firstNotBlank(
                    parsed.getFieldLabel(), parsed.getFieldName()));
            field.put("scriptName", firstNotBlank(
                    stringValue(field.get("scriptName")), firstNotBlank(parsed.getScriptName(), parsed.getFieldName())));
            field.put("varType", parsed.getVarType());
            field.put("refObjectCode", parsed.getRefObjectCode());
            field.put("refObjectId", parsed.getRefObjectId());
            field.put("genericType", parsed.getGenericType());
            field.put("parentFieldId", parentId);
            field.put("sortOrder", order++);
            field.put("status", 1);
            field.putIfAbsent("options", List.of());
        }
        return fields;
    }

    /**
     * 为合并步骤复制已有字段列表，避免改动原快照。
     *
     * @param value 待检查的字段值
     * @return 可编辑的映射列表，非列表时为空
     */
    private List<Map<String, Object>> maps(Object value) {
        if (!(value instanceof List<?> list)) {
            return new ArrayList<>();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : list) {
            result.add(new LinkedHashMap<>(
                    CanonicalJson.readMap(CanonicalJson.write(item))));
        }
        return result;
    }

    /**
     * 过滤空对象并在建草稿前拒绝同批次重复对象编码。
     *
     * @param parsedObjects 待导入的对象及其字段定义
     * @return 保持输入顺序的对象列表
     */
    private List<ParsedObject> distinctObjects(
            List<ParsedObject> parsedObjects) {
        Map<String, ParsedObject> distinct = new LinkedHashMap<>();
        if (parsedObjects != null) {
            for (ParsedObject object : parsedObjects) {
                if (object != null) {
                    if (distinct.putIfAbsent(object.getObjectCode(), object) != null) {
                        throw new IllegalArgumentException("同一批次存在重复数据对象编码：" + object.getObjectCode());
                    }
                }
            }
        }
        return new ArrayList<>(distinct.values());
    }

    /**
     * 将业务配置封装为统一审批入口接收的草稿。
     *
     * @param resourceType 治理资源类型
     * @param resourceId 业务资源主键
     * @param projectId 所属项目主键
     * @param action 本次申请的生命周期动作
     * @param snapshot 本次操作的资源快照
     * @param summary 变更说明
     * @return 待创建的草稿请求
     */
    private GovernanceDraftRequest draft(
            String resourceType, Long resourceId, Long projectId,
            String action, Map<String, Object> snapshot,
            String summary) {
        GovernanceDraftRequest draft = new GovernanceDraftRequest();
        draft.setResourceType(resourceType);
        draft.setResourceId(resourceId);
        draft.setProjectId(projectId);
        draft.setAction(action);
        draft.setSnapshotJson(CanonicalJson.write(snapshot));
        draft.setChangeSummary(summary);
        return draft;
    }

    /**
     * 根据原记录是否存在及删除状态选择导入动作。
     *
     * @param exists 同一范围内是否已有记录
     * @param status 业务表状态值
     * @return 新建、恢复或更新的动作名
     */
    private String action(boolean exists, Integer status) {
        if (!exists) {
            return GovernanceAction.CREATE.name();
        }
        return Integer.valueOf(-1).equals(status)
                ? GovernanceAction.RESTORE.name()
                : GovernanceAction.UPDATE.name();
    }

    /**
     * 校验导入范围，项目级导入要求指定所属项目。
     *
     * @param scope 资源作用范围
     * @param projectId 所属项目主键
     * @return GLOBAL 或 PROJECT，未指定时默认项目范围
     */
    private String normalizeScope(String scope, Long projectId) {
        String normalized = scope == null
                ? "PROJECT" : scope.trim().toUpperCase(Locale.ROOT);
        if (!"GLOBAL".equals(normalized)
                && !"PROJECT".equals(normalized)) {
            throw new IllegalArgumentException("作用域仅支持 GLOBAL 或 PROJECT");
        }
        if ("PROJECT".equals(normalized) && projectId == null) {
            throw new IllegalArgumentException("项目级导入必须选择所属项目");
        }
        return normalized;
    }

    /**
     * 统一批量导入写入的项目身份。
     *
     * @param scope 资源作用范围
     * @param projectId 所属项目主键
     * @return 全局返回零，项目级返回指定主键
     */
    private Long effectiveProjectId(String scope, Long projectId) {
        return "GLOBAL".equals(scope)
                ? 0L : projectId;
    }

    /**
     * 判断对象能否作为已生效上游。
     *
     * @param object 候选数据对象
     * @return 状态已设置且不为启用值时为 true
     */
    private boolean inactive(RuleDataObject object) {
        return object.getStatus() != null && object.getStatus() != 1;
    }

    /**
     * 按父节点区分同名导入字段。
     *
     * @param parentId 父字段实际或临时主键
     * @param code 字段原始编码
     * @return 父 ID 和字段编码组成的合并键
     */
    private String fieldKey(Long parentId, String code) {
        return String.valueOf(parentId) + "\u0000" + code;
    }

    /**
     * 从快照字段读取数字或数字文本形式的主键。
     *
     * @param value 待检查的字段值
     * @return 长整型 ID，空白时为 null
     */
    private Long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        return Long.valueOf(String.valueOf(value));
    }

    /**
     * 将已保存的字段名或脚本名按原文读取。
     *
     * @param value 待检查的字段值
     * @return 文本表示，空引用仍为 null
     */
    private String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 选择导入标签或脚本名，保留非空原值。
     *
     * @param value 待检查的字段值
     * @param fallback 未提供值时使用的默认值
     * @return 首选文本或缺省值
     */
    private String firstNotBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    /**
     * 汇总本批实际产生的申请。
     *
     * @param requestIds 已写入的草稿主键
     * @return 含成功标识、数量和 ID 列表的映射
     */
    private Map<String, Object> success(List<Long> requestIds) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("requestCount", requestIds.size());
        result.put("requestIds", requestIds);
        return result;
    }

    /**
     * 将解析或批次冲突转换为导入失败响应。
     *
     * @param error 导入失败原因
     * @return 含失败标记和原因的映射
     */
    private Map<String, Object> failure(String error) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", false);
        result.put("error", error);
        return result;
    }

    /**
     * 批量导入常量和输入变量时暂存的单项变更，整批检查后再创建草稿。
     *
     * @param existing 目标范围内已有的变量，新增时为空
     * @param snapshot 合并来源、类型及样例或默认值后的配置
     */
    private record ConstantDraft(
            RuleVariable existing, Map<String, Object> snapshot) {
    }

    /**
     * 批量检查完成后用于建立数据对象草稿的内容。
     *
     * @param existing 目标范围已有对象，首次创建时为空
     * @param snapshot 包含合并字段及父子关系的对象配置
     */
    private record ObjectDraft(
            RuleDataObject existing, Map<String, Object> snapshot) {
    }

    /**
     * 批量导入时未能确认的对象依赖，按是否来自本批次区分修复方式。
     *
     * @param missing 目标环境中不存在或不可用的上游
     * @param batchPending 同批提供但尚未审批生效的上游
     */
    private record ReferenceResolution(
            List<String> missing,
            List<String> batchPending) {
    }
}
