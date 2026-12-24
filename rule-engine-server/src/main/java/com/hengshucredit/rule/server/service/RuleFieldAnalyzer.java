package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.core.compiler.ScorecardLevelCompiler;
import com.hengshucredit.rule.core.script.QLScriptAnalysis;
import com.hengshucredit.rule.core.script.QLScriptAnalyzer;
import com.hengshucredit.rule.model.dto.RuleValidationIssue;
import com.hengshucredit.rule.model.entity.RuleDataObject;
import com.hengshucredit.rule.model.entity.RuleDataObjectField;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelInputField;
import com.hengshucredit.rule.model.entity.RuleModelOutputField;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.server.mapper.RuleDataObjectMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionInputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionOutputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalApiConfigMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleModelInputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleModelMapper;
import com.hengshucredit.rule.server.mapper.RuleModelOutputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleVariableMapper;
import com.hengshucredit.rule.server.artifact.PublishedRuleFieldSnapshotResolver;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.hengshucredit.rule.server.service.VariableSourceResolver;

import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 解析规则模型中的显式引用与上游依赖，区分业务输入、运行时来源和实际输出。预览只返回字段与诊断，写入时再按规则主键更新字段投影。 */
@Service
public class RuleFieldAnalyzer {
    @Resource @org.springframework.context.annotation.Lazy private ResourceVersionService resourceVersions;

    private static final Pattern EXPRESSION_IDENTIFIER_PATTERN =
            Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*");
    private static final Set<String> EXPRESSION_KEYWORDS = new HashSet<>(Arrays.asList(
            "if", "else", "for", "while", "switch", "case", "default", "break", "continue", "return",
            "true", "false", "null", "and", "or", "in", "new", "var", "let", "const", "do",
            "try", "catch", "finally", "throw", "class", "import", "package"
    ));

    @Resource
    private RuleDefinitionInputFieldMapper inputFieldMapper;

    @Resource
    private RuleDefinitionOutputFieldMapper outputFieldMapper;
    @Resource
    private PublishedRuleFieldSnapshotResolver publishedFieldSnapshotResolver;

    @Resource
    private RuleVariableMapper ruleVariableMapper;

    @Resource
    private RuleDataObjectFieldMapper dataObjectFieldMapper;

    @Resource
    private RuleDataObjectMapper dataObjectMapper;

    @Resource
    private RuleModelMapper modelMapper;

    @Resource
    private RuleModelInputFieldMapper modelInputFieldMapper;

    @Resource
    private RuleModelOutputFieldMapper modelOutputFieldMapper;

    @Resource
    private VariableSourceResolver variableSourceResolver;

    @Resource
    private RuleExternalApiConfigMapper externalApiConfigMapper;

    @Resource
    private RuleExternalDatasourceMapper externalDatasourceMapper;

    @Resource
    private QLScriptFieldResolver qlScriptFieldResolver;

    @Resource
    private DataObjectSchemaResolver dataObjectSchemaResolver;

    /**
     * 解析模型内容，提取输入/输出变量，持久化到字段表。
     * 写入字段时，优先通过 projectId 从变量管理表（rule_variable / rule_data_object_field）
     * 仅通过 varId + refType 查询真实元信息（varLabel / varType / scriptName）。
     *
     * @param definitionId 规则ID
     * @param modelJson    设计器保存的模型 JSON
     * @param modelType    模型类型：TABLE/TREE/FLOW/CROSS/SCORE/CROSS_ADV/SCORE_ADV/SCRIPT
     * @param projectId    所属项目ID（查询变量元信息用，0 表示全局）
     */
    @Transactional
    public void analyzeAndPersist(Long definitionId, String modelJson, String modelType, Long projectId) {
        if (modelJson == null || modelJson.isEmpty() || "{}".equals(modelJson)) {
            return;
        }

        ResolvedFields resolvedFields = resolveFields(definitionId, modelJson, modelType, projectId);
        persistResolvedFields(definitionId, resolvedFields);
    }

    /**
     * 持久化已经解析完成的字段投影，不重新解析或按名称回绑引用。
     *
     * @param definitionId 规则定义主键
     * @param resolvedFields 同一规则模型已完成的字段解析结果
     */
    @Transactional
    public void persistResolvedFields(Long definitionId, ResolvedFields resolvedFields) {
        if (definitionId == null || resolvedFields == null) {
            throw new IllegalArgumentException("definitionId 和 resolvedFields 不能为空");
        }
        List<RuleDefinitionInputField> preparedInputFields = resolvedFields.getInputFields();
        List<RuleDefinitionOutputField> preparedOutputFields = resolvedFields.getOutputFields();

        // 删除旧字段
        inputFieldMapper.delete(new LambdaQueryWrapper<RuleDefinitionInputField>()
                .eq(RuleDefinitionInputField::getDefinitionId, definitionId));
        outputFieldMapper.delete(new LambdaQueryWrapper<RuleDefinitionOutputField>()
                .eq(RuleDefinitionOutputField::getDefinitionId, definitionId));

        // 写入新字段（补充变量元信息 + 恢复已有的 varId 关联）
        int inputOrder = 0;
        for (RuleDefinitionInputField field : preparedInputFields) {
            field.setDefinitionId(definitionId);
            field.setSortOrder(inputOrder++);
            field.setStatus(1);
            field.setCreateTime(LocalDateTime.now());
            if (inputFieldMapper.insert(field) != 1) {
                throw new IllegalStateException(
                        "规则输入字段投影写入失败");
            }
        }

        int outputOrder = 0;
        for (RuleDefinitionOutputField field : preparedOutputFields) {
            field.setDefinitionId(definitionId);
            field.setSortOrder(outputOrder++);
            field.setStatus(1);
            field.setCreateTime(LocalDateTime.now());
            if (outputFieldMapper.insert(field) != 1) {
                throw new IllegalStateException(
                        "规则输出字段投影写入失败");
            }
        }
    }

    /**
     * 使用与持久化完全相同的规则解析字段，但不写数据库。
     *
     * @param definitionId 规则定义主键
     * @param modelJson 待解析的规则模型 JSON 原文
     * @param modelType 选择规则编译和字段分析方式的设计器类型
     * @param projectId 当前业务所属项目主键
     * @return 与保存流程一致的输入、输出、结构和问题列表
     */
    public ResolvedFields resolveFields(Long definitionId, String modelJson, String modelType, Long projectId) {
        if ("SCRIPT".equalsIgnoreCase(modelType)) {
            return resolveScriptFields(definitionId, modelJson, projectId);
        }
        List<RuleDefinitionInputField> inputFields = extractInputFields(modelJson, modelType);
        Map<RuleDefinitionOutputField, JSONObject> subScores = new IdentityHashMap<>();
        List<RuleDefinitionOutputField> outputFields = "SCORE_ADV".equalsIgnoreCase(modelType)
                ? extractOutputFields(modelJson, modelType, subScores) : extractOutputFields(modelJson, modelType);
        Map<String, RuleDefinitionInputField> existingInputFieldMap = definitionId == null
                ? Collections.emptyMap() : getExistingInputFieldMap(definitionId);
        Map<String, FieldRef> explicitRefMap = collectExplicitRefs(modelJson);
        Map<String, Map<String, Object>> varMetaMap = buildVarMetaMap(projectId);
        ResolvedFields ruleCallFields = resolveRuleCallFields(definitionId, modelJson);

        List<RuleDefinitionInputField> preparedInputFields = new ArrayList<>();
        for (RuleDefinitionInputField field : inputFields) {
            applyExplicitRef(field, explicitRefMap);
            enrichFieldFromMeta(field, varMetaMap);
            preparedInputFields.add(field);
        }
        preparedInputFields.addAll(ruleCallFields.getInputFields());
        preparedInputFields.addAll(resolveDirectApiInputFields(modelJson, projectId, varMetaMap));

        List<RuleDefinitionOutputField> preparedOutputFields = new ArrayList<>();
        Set<RuleDefinitionOutputField> localRuleCallOutputs =
                Collections.newSetFromMap(new IdentityHashMap<>());
        for (RuleDefinitionOutputField field : outputFields) {
            JSONObject subScore = subScores.get(field);
            if (subScore == null) {
                if (!"SCORE_ADV".equalsIgnoreCase(modelType) || field.getVarId() == null) {
                    applyExplicitRef(field, explicitRefMap);
                }
                enrichFieldFromMeta(field, varMetaMap);
            } else {
                resolveSubScore(field, subScore, varMetaMap);
            }
            preparedOutputFields.add(field);
        }
        for (RuleDefinitionOutputField field : ruleCallFields.getOutputFields()) {
            preparedOutputFields.add(field);
            if (ruleCallFields.isLocalOutput(field)) {
                localRuleCallOutputs.add(field);
            }
        }
        preparedOutputFields = deduplicateOutputFields(preparedOutputFields);
        Set<String> retainedLocalOutputs =
                retainedLocalOutputNames(preparedOutputFields, localRuleCallOutputs);
        preparedInputFields = expandModelInputFields(preparedInputFields, varMetaMap);
        if (resourceVersions != null) mergeVersionInputs(preparedInputFields, resourceVersions.inputs(parseObject(modelJson), projectId));
        preparedInputFields = removeOutputFields(preparedInputFields, preparedOutputFields);
        for (RuleDefinitionInputField field : preparedInputFields) {
            RuleDefinitionInputField existing = existingInputFieldMap.get(inputFieldKey(field));
            if (existing != null && Integer.valueOf(1).equals(existing.getValidationOverride())) {
                field.setValidationRuleIds(normalizeValidationRuleIds(existing.getValidationRuleIds()));
                field.setValidationOverride(1);
            } else if (field.getValidationOverride() == null) {
                field.setValidationOverride(0);
            }
        }
        return new ResolvedFields(
                preparedInputFields, preparedOutputFields,
                ruleCallFields.getDiagnostics(), retainedLocalOutputs,
                ruleCallFields.getInputPropertySchemas(),
                ruleCallFields.getOutputPropertySchemas());
    }

    /**
     * 按子规则主键和业务版本绑定读取冻结字段，合并输入输出与结构，快照不可读时保留诊断。
     *
     * @param definitionId 规则定义主键
     * @param modelJson 待解析的规则模型 JSON 原文
     * @return 由子规则调用带来的字段及可定位的问题
     */
    private ResolvedFields resolveRuleCallFields(Long definitionId, String modelJson) {
        Map<String, OperandDependencyCollector.Reference> references = new LinkedHashMap<>();
        for (OperandDependencyCollector.Reference reference : OperandDependencyCollector.collectReferences(parseObject(modelJson))) {
            if ("RULE".equals(reference.getRefType()) && reference.getRefId() != null)
                references.put(reference.getRefId() + ":" + reference.getVersionBindingId(), reference);
        }
        List<RuleDefinitionInputField> inputs = new ArrayList<>();
        List<RuleDefinitionOutputField> outputs = new ArrayList<>();
        List<RuleValidationIssue> diagnostics = new ArrayList<>();
        Set<RuleDefinitionOutputField> localCandidates =
                Collections.newSetFromMap(new IdentityHashMap<>());
        Map<String, Object> inputSchemas = new LinkedHashMap<>();
        Map<String, Object> outputSchemas = new LinkedHashMap<>();
        for (OperandDependencyCollector.Reference reference : references.values()) {
            Long ruleId = reference.getRefId();
            ResolvedFields fields;
            if (publishedFieldSnapshotResolver == null) {
                RuleValidationIssue issue = RuleValidationIssue.error(
                        "FROZEN_REVISION_FIELD_SNAPSHOT_MISSING", "$.ruleFields",
                        "RULE", ruleId, "已发布规则字段快照解析器不可用");
                fields = new ResolvedFields(
                        Collections.emptyList(), Collections.emptyList(),
                        Collections.singletonList(issue), Collections.emptySet(),
                        Collections.emptyMap(), Collections.emptyMap());
            } else {
                fields = "FIXED".equals(reference.getVersionMode())
                        ? publishedFieldSnapshotResolver.resolve(ruleId, reference.getVersionBindingId())
                        : publishedFieldSnapshotResolver.resolve(ruleId);
            }
            for (RuleDefinitionInputField input : fields.getInputFields()) inputs.add(copyDefinitionInputField(input));
            for (RuleDefinitionOutputField output : fields.getOutputFields()) {
                RuleDefinitionOutputField inherited = copyDefinitionOutputField(output);
                outputs.add(inherited);
                if (fields.isLocalOutput(output)) {
                    localCandidates.add(inherited);
                }
            }
            diagnostics.addAll(fields.getDiagnostics());
            inputSchemas.putAll(fields.getInputPropertySchemas());
            outputSchemas.putAll(fields.getOutputPropertySchemas());
        }
        outputs = deduplicateOutputFields(outputs);
        Set<String> localOutputs = retainedLocalOutputNames(outputs, localCandidates);
        return new ResolvedFields(inputs, outputs, diagnostics, localOutputs,
                inputSchemas, outputSchemas);
    }

    /**
     * 分析脚本读写、显式引用和子规则调用，区分局部结果与需要外部提供的字段。
     *
     * @param definitionId 规则定义主键
     * @param modelJson 待解析的规则模型 JSON 原文
     * @param projectId 当前业务所属项目主键
     * @return 包含脚本公开输入、输出及结构约束的结果
     */
    private ResolvedFields resolveScriptFields(Long definitionId, String modelJson, Long projectId) {
        ResolvedFields scriptFields = qlScriptFieldResolver.resolve(modelJson, projectId);
        ResolvedFields calledFields = resolveRuleCallFields(definitionId, modelJson);
        if (!calledFields.getInputFields().isEmpty() || !calledFields.getOutputFields().isEmpty() || !calledFields.getDiagnostics().isEmpty()) {
            List<RuleDefinitionInputField> inputs = new ArrayList<>(scriptFields.getInputFields()); inputs.addAll(calledFields.getInputFields());
            List<RuleDefinitionOutputField> outputs = new ArrayList<>(scriptFields.getOutputFields()); outputs.addAll(calledFields.getOutputFields());
            List<RuleValidationIssue> issues = new ArrayList<>(scriptFields.getDiagnostics()); issues.addAll(calledFields.getDiagnostics());
            Set<String> localNames = new LinkedHashSet<>(scriptFields.getLocalOutputNames()); localNames.addAll(calledFields.getLocalOutputNames());
            Map<String, Object> inputSchemas = new LinkedHashMap<>(scriptFields.getInputPropertySchemas()); inputSchemas.putAll(calledFields.getInputPropertySchemas());
            Map<String, Object> outputSchemas = new LinkedHashMap<>(scriptFields.getOutputPropertySchemas()); outputSchemas.putAll(calledFields.getOutputPropertySchemas());
            scriptFields = new ResolvedFields(inputs, outputs, issues, localNames, inputSchemas, outputSchemas);
        }
        QLScriptAnalysis scriptAnalysis = new QLScriptAnalyzer()
                .analyze(parseObject(modelJson).getString("script"));
        List<RuleValidationIssue> diagnostics =
                new ArrayList<>(scriptFields.getDiagnostics());
        Map<String, Object> inputPropertySchemas =
                new LinkedHashMap<>(scriptFields.getInputPropertySchemas());
        Map<String, Object> outputPropertySchemas =
                new LinkedHashMap<>(scriptFields.getOutputPropertySchemas());
        Map<String, String> verifiedInputTypes = resolveScriptInputShapes(
                scriptFields.getInputFields(), projectId,
                diagnostics, inputPropertySchemas);
        Map<String, Map<String, Object>> varMetaMap = buildVarMetaMap(projectId);
        List<RuleDefinitionInputField> preparedInputFields =
                expandStableScriptInputFields(scriptFields.getInputFields(), varMetaMap);
        // 固定版本读取消除了脚本中的直接变量表达式，仍需要从绑定快照还原业务输入。
        if (resourceVersions != null) mergeVersionInputs(preparedInputFields,resourceVersions.inputs(parseObject(modelJson),projectId));
        List<RuleDefinitionOutputField> preparedOutputFields =
                deduplicateOutputFields(new ArrayList<>(scriptFields.getOutputFields()));
        Map<String, RuleDefinitionInputField> existingInputFieldMap = definitionId == null
                ? Collections.emptyMap() : getExistingInputFieldMap(definitionId);
        for (RuleDefinitionInputField field : preparedInputFields) {
            RuleDefinitionInputField existing = existingInputFieldMap.get(inputFieldKey(field));
            if (existing != null && Integer.valueOf(1).equals(existing.getValidationOverride())) {
                field.setValidationRuleIds(normalizeValidationRuleIds(existing.getValidationRuleIds()));
                field.setValidationOverride(1);
            } else if (field.getValidationOverride() == null) {
                field.setValidationOverride(0);
            }
        }
        addStableInputFieldSchemas(preparedInputFields, projectId,
                diagnostics, inputPropertySchemas);
        applyScriptOutputTypes(scriptAnalysis, preparedOutputFields,
                verifiedInputTypes, outputPropertySchemas);
        addStableOutputFieldSchemas(preparedOutputFields, projectId,
                diagnostics, outputPropertySchemas);
        return new ResolvedFields(
                preparedInputFields, preparedOutputFields,
                diagnostics, scriptFields.getLocalOutputNames(),
                inputPropertySchemas, outputPropertySchemas);
    }

    /**
     * 核实脚本使用的对象字段路径，补充输入结构并记录无法推断的路径。
     *
     * @param inputFields 当前规则的输入字段定义
     * @param projectId 当前业务所属项目主键
     * @param diagnostics 接收解析问题的诊断列表
     * @param inputPropertySchemas 按属性路径索引的输入字段结构
     * @return 已确认的输入路径与数据类型
     */
    private Map<String, String> resolveScriptInputShapes(
            List<RuleDefinitionInputField> inputFields,
            Long projectId,
            List<RuleValidationIssue> diagnostics,
            Map<String, Object> inputPropertySchemas) {
        Map<String, String> verifiedTypes = new LinkedHashMap<>();
        Map<Long, ObjectShapeIndex> variableShapeCache = new HashMap<>();
        for (RuleDefinitionInputField field : inputFields) {
            String inputPath = trimToNull(field.getScriptName());
            String refType = normalizeRefType(field.getRefType());
            if (inputPath == null || field.getVarId() == null || refType == null) {
                continue;
            }
            if (isDataObjectReference(refType)) {
                if (dataObjectSchemaResolver == null) {
                    continue;
                }
                Map<String, Object> schema = resolveDataObjectInputSchema(
                        field, projectId, diagnostics);
                if (schema == null) {
                    field.setFieldType(null);
                    inputPropertySchemas.remove(inputPath);
                    continue;
                }
                inputPropertySchemas.put(inputPath, schema);
                String type = shapeType(schema);
                if (type != null) {
                    verifiedTypes.put(normalizeIndexedPath(inputPath), type);
                    field.setFieldType(type);
                }
                continue;
            }
            if (!"VARIABLE".equals(refType) && !"CONSTANT".equals(refType)) {
                String type = trimToNull(field.getFieldType());
                if (type != null) {
                    verifiedTypes.put(normalizeIndexedPath(inputPath), type);
                    inputPropertySchemas.put(inputPath, propertySchema(type));
                }
                continue;
            }

            RuleVariable variable = ruleVariableMapper == null
                    ? null : ruleVariableMapper.selectById(field.getVarId());
            if (variable == null) {
                continue;
            }
            String scriptRoot = firstNonBlank(variable.getScriptName(), variable.getVarCode());
            String relativePath = relativePath(inputPath, scriptRoot);
            String variableType = trimToNull(variable.getVarType());
            if (relativePath == null) {
                continue;
            }
            if (relativePath.isEmpty()
                    && !isObjectOrList(variableType)) {
                field.setFieldType(variableType);
                verifiedTypes.put(normalizeIndexedPath(inputPath), variableType);
                inputPropertySchemas.put(inputPath, propertySchema(variableType));
                continue;
            }
            if (!isObjectOrList(variableType)) {
                addMissingDescendantDiagnostic(diagnostics, inputPath);
                field.setFieldType(null);
                inputPropertySchemas.remove(inputPath);
                continue;
            }

            ObjectShapeIndex shape = variableShapeCache.computeIfAbsent(
                    field.getVarId(),
                    ignored -> loadApiVariableShape(variable, projectId, diagnostics));
            if (relativePath.isEmpty()) {
                inputPropertySchemas.put(inputPath, shape.schema);
                verifiedTypes.put(normalizeIndexedPath(inputPath), variableType);
                field.setFieldType(variableType);
                continue;
            }
            String normalizedRelative = normalizeIndexedPath(relativePath);
            String leafType = shape.leafTypes.get(normalizedRelative);
            Map<String, Object> leafSchema = shape.schemasByPath.get(normalizedRelative);
            if (leafType == null || leafSchema == null) {
                addMissingDescendantDiagnostic(diagnostics, inputPath);
                field.setFieldType(null);
                inputPropertySchemas.remove(inputPath);
                continue;
            }
            field.setFieldType(leafType);
            verifiedTypes.put(normalizeIndexedPath(inputPath), leafType);
            inputPropertySchemas.put(inputPath, leafSchema);
        }
        return verifiedTypes;
    }

    /**
     * 为外数来源变量解析 API 的输出结构，检查资源范围及协议配置。
     *
     * @param variable 引擎变量的当前定义
     * @param projectId 当前业务所属项目主键
     * @param diagnostics 接收解析问题的诊断列表
     * @return 变量引用结果的结构和路径类型索引
     */
    private ObjectShapeIndex loadApiVariableShape(
            RuleVariable variable,
            Long projectId,
            List<RuleValidationIssue> diagnostics) {
        String scriptRoot = firstNonBlank(variable.getScriptName(), variable.getVarCode());
        if (!"API".equalsIgnoreCase(trimToNull(variable.getVarSource()))) {
            addOpenShapeDiagnostic(diagnostics, scriptRoot,
                    "对象变量缺少可由稳定 ID 证明的结构来源");
            return ObjectShapeIndex.open();
        }
        Long apiConfigId = parseObject(variable.getSourceConfig()).getLong("apiConfigId");
        if (apiConfigId == null || externalApiConfigMapper == null) {
            addApiChainDiagnostic(diagnostics, "REFERENCE_NOT_FOUND",
                    "$.apiConfig." + apiConfigId,
                    "API 对象变量缺少可用的稳定 apiConfigId");
            return ObjectShapeIndex.open();
        }
        RuleExternalApiConfig apiConfig = apiConfigId == null
                ? null : externalApiConfigMapper.selectById(apiConfigId);
        if (apiConfig == null) {
            addApiChainDiagnostic(diagnostics, "REFERENCE_NOT_FOUND",
                    "$.apiConfig." + apiConfigId, "API 配置不存在");
            return ObjectShapeIndex.open();
        }
        if (!Integer.valueOf(1).equals(apiConfig.getStatus())) {
            addApiChainDiagnostic(diagnostics, "REFERENCE_TYPE_MISMATCH",
                    "$.apiConfig." + apiConfigId, "API 配置未启用");
            return ObjectShapeIndex.open();
        }
        Long datasourceId = apiConfig.getDatasourceId();
        RuleExternalDatasource datasource =
                datasourceId == null || externalDatasourceMapper == null
                        ? null : externalDatasourceMapper.selectById(datasourceId);
        if (datasource == null) {
            addApiChainDiagnostic(diagnostics, "REFERENCE_NOT_FOUND",
                    "$.datasource." + datasourceId, "API 所属外部数据源不存在");
            return ObjectShapeIndex.open();
        }
        if (!Integer.valueOf(1).equals(datasource.getStatus())
                || !resourceAvailable(
                datasource.getScope(), datasource.getProjectId(), projectId)) {
            addApiChainDiagnostic(diagnostics, "REFERENCE_TYPE_MISMATCH",
                    "$.datasource." + datasourceId,
                    "API 所属外部数据源未启用或不属于当前项目");
            return ObjectShapeIndex.open();
        }
        JSONObject execution = ExternalApiRequestPlan.specification(apiConfig);
        if (execution != null) return loadApiExecutionShape(execution, variable.getSourceConfig());
        if (apiConfig.getResponseObjectId() == null) {
            addApiChainDiagnostic(diagnostics, "REFERENCE_NOT_FOUND",
                    "$.apiConfig." + apiConfigId,
                    "API 配置缺少稳定 responseObjectId");
            return ObjectShapeIndex.open();
        }
        return loadObjectShape(apiConfig.getResponseObjectId(), projectId,
                scriptRoot, diagnostics);
    }

    /**
     * 从接口执行配置和字段绑定中选择与变量对应的响应结构。
     *
     * @param execution 接口执行协议
     * @param binding 变量的接口来源绑定
     * @return 该绑定可公开的结构与字段类型
     */
    @SuppressWarnings("unchecked")
    private ObjectShapeIndex loadApiExecutionShape(JSONObject execution, String binding) {
        Map<String, Object> sampleResult = new LinkedHashMap<>();
        String path = parseObject(binding).getString("resultPath");
        for (Map<String, Object> envelope : ExternalApiResponseSchema.sampleEnvelopes(execution)) {
            Object selected = ExternalApiConsumerService.select(envelope, path);
            if (selected instanceof Map<?, ?> fields) fields.forEach((key, value) -> sampleResult.putIfAbsent(String.valueOf(key), value));
        }
        Map<String, Object> schema = apiSampleSchema(sampleResult);
        Map<String, Map<String, Object>> indexed = new LinkedHashMap<>();
        Map<String, String> types = new LinkedHashMap<>();
        ((Map<String, Object>) schema.get("properties")).forEach((name, field) -> indexStableSchema(name, (Map<String, Object>) field, indexed, types));
        return new ObjectShapeIndex(schema, indexed, types);
    }

    /**
     * 将接口示例值转换为可分析的响应属性结构。
     *
     * @param sample 接口配置中的响应示例
     * @return 根据样本取得的 JSON Schema
     */
    private Map<String, Object> apiSampleSchema(Object sample) {
        if (sample instanceof Map<?, ?> fields) {
            Map<String, Object> schema = propertySchema("OBJECT");
            Map<String, Object> properties = new LinkedHashMap<>();
            fields.forEach((key, value) -> properties.put(String.valueOf(key), apiSampleSchema(value)));
            schema.put("properties", properties); schema.put("additionalProperties", false); return schema;
        }
        if (sample instanceof List<?> items) {
            Map<String, Object> schema = propertySchema("LIST");
            schema.put("items", items.isEmpty() ? Map.of() : apiSampleSchema(items.get(0))); return schema;
        }
        return propertySchema(sample instanceof Number ? "NUMBER" : sample instanceof Boolean ? "BOOLEAN" : "STRING");
    }

    /**
     * 按对象主键获取当前项目可访问的字段层次，无法确定结构时记录诊断。
     *
     * @param objectId 所属数据对象主键
     * @param projectId 当前业务所属项目主键
     * @param diagnosticPath 用于定位问题的配置路径
     * @param diagnostics 接收解析问题的诊断列表
     * @return 对象整体结构及可验证的字段路径
     */
    private ObjectShapeIndex loadObjectShape(
            Long objectId,
            Long projectId,
            String diagnosticPath,
            List<RuleValidationIssue> diagnostics) {
        if (dataObjectMapper == null || dataObjectFieldMapper == null
                || dataObjectSchemaResolver == null) {
            addOpenShapeDiagnostic(diagnostics, diagnosticPath,
                    "数据对象 Schema 解析器不可用");
            return ObjectShapeIndex.open();
        }
        RuleDataObject object = dataObjectMapper.selectById(objectId);
        if (object == null || !Integer.valueOf(1).equals(object.getStatus())
                || !resourceAvailable(object.getScope(), object.getProjectId(), projectId)) {
            addOpenShapeDiagnostic(diagnostics, diagnosticPath,
                    "API 响应对象不存在、未启用或不属于当前项目");
            return ObjectShapeIndex.open();
        }
        List<RuleDataObjectField> selected = dataObjectFieldMapper.selectList(
                new LambdaQueryWrapper<RuleDataObjectField>()
                        .eq(RuleDataObjectField::getObjectId, objectId)
                        .eq(RuleDataObjectField::getStatus, 1)
                        .orderByAsc(RuleDataObjectField::getSortOrder)
                        .orderByAsc(RuleDataObjectField::getId));
        List<RuleDataObjectField> roots = new ArrayList<>();
        for (RuleDataObjectField field : selected == null
                ? Collections.<RuleDataObjectField>emptyList() : selected) {
            if (Objects.equals(objectId, field.getObjectId())
                    && field.getParentFieldId() == null
                    && Integer.valueOf(1).equals(field.getStatus())
                    && resourceAvailable(field.getScope(), field.getProjectId(), projectId)) {
                roots.add(field);
            }
        }
        if (roots.isEmpty()) {
            addOpenShapeDiagnostic(diagnostics, diagnosticPath,
                    "API 响应对象缺少可由稳定字段 ID 证明的根字段");
            return ObjectShapeIndex.open();
        }
        roots.sort(Comparator
                .comparing(RuleDataObjectField::getSortOrder,
                        Comparator.nullsLast(Integer::compareTo))
                .thenComparing(RuleDataObjectField::getId,
                        Comparator.nullsLast(Long::compareTo)));

        Map<String, Object> rootProperties = new LinkedHashMap<>();
        Map<String, Long> rootPropertyIds = new LinkedHashMap<>();
        Map<String, Map<String, Object>> schemasByPath = new LinkedHashMap<>();
        Map<String, String> leafTypes = new LinkedHashMap<>();
        for (RuleDataObjectField root : roots) {
            String rootName = firstNonBlank(root.getScriptName(), root.getVarCode());
            if (rootName == null || root.getId() == null) {
                continue;
            }
            Long existingId = rootPropertyIds.get(rootName);
            if (existingId != null && !existingId.equals(root.getId())) {
                addDiagnosticIfAbsent(diagnostics, RuleValidationIssue.error(
                        "OBJECT_SHAPE_CONFLICT",
                        "$.field." + root.getId(),
                        "API 响应对象同名根字段对应不同稳定字段 ID: " + rootName));
                continue;
            }
            if (existingId != null) {
                continue;
            }
            DataObjectSchemaResolver.ShapeResult shape =
                    dataObjectSchemaResolver.resolveField(root.getId(), projectId);
            mergeDiagnostics(diagnostics, shape.getDiagnostics());
            Map<String, Object> rootSchema = shape.getSchema();
            rootProperties.put(rootName, rootSchema);
            rootPropertyIds.put(rootName, root.getId());
            indexStableSchema(
                    rootName, rootSchema, schemasByPath, leafTypes);
        }
        Map<String, Object> schema = propertySchema("OBJECT");
        schema.put("properties", rootProperties);
        schema.put("additionalProperties", false);
        return new ObjectShapeIndex(schema, schemasByPath, leafTypes);
    }

    /**
     * 递归登记对象属性和数组路径对应的结构及类型，供脚本表达式定位。
     *
     * @param path 字段在对象结构中的访问路径
     * @param schema 当前节点的 JSON Schema
     * @param schemasByPath 按完整字段路径索引的结构定义
     * @param typesByPath 接收各路径的已核实类型
     */
    @SuppressWarnings("unchecked")
    private void indexStableSchema(
            String path,
            Map<String, Object> schema,
            Map<String, Map<String, Object>> schemasByPath,
            Map<String, String> typesByPath) {
        String normalizedPath = normalizeIndexedPath(path);
        schemasByPath.putIfAbsent(normalizedPath, schema);
        String type = shapeType(schema);
        if (type != null) {
            typesByPath.putIfAbsent(normalizedPath, type);
        }

        Object properties = schema.get("properties");
        if (properties instanceof Map) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) properties).entrySet()) {
                if (entry.getKey() instanceof String
                        && entry.getValue() instanceof Map) {
                    indexStableSchema(
                            path + "." + entry.getKey(),
                            (Map<String, Object>) entry.getValue(),
                            schemasByPath, typesByPath);
                }
            }
        }
        Object items = schema.get("items");
        if (items instanceof Map && !((Map<?, ?>) items).isEmpty()) {
            indexStableSchema(
                    path + "[]",
                    (Map<String, Object>) items,
                    schemasByPath, typesByPath);
        }
    }

    /**
     * 为输入中具有稳定对象引用的字段补充精确属性结构，无法解析时追加校验问题。
     *
     * @param fields 本次处理的字段集合
     * @param projectId 当前业务所属项目主键
     * @param diagnostics 接收解析问题的诊断列表
     * @param schemas 按属性名称保存的字段结构
     */
    private void addStableInputFieldSchemas(
            List<RuleDefinitionInputField> fields,
            Long projectId,
            List<RuleValidationIssue> diagnostics,
            Map<String, Object> schemas) {
        if (dataObjectSchemaResolver == null) {
            return;
        }
        for (RuleDefinitionInputField field : fields) {
            if (!isDataObjectReference(normalizeRefType(field.getRefType()))
                    || field.getVarId() == null) {
                continue;
            }
            Map<String, Object> schema = resolveDataObjectInputSchema(
                    field, projectId, diagnostics);
            if (schema == null) {
                continue;
            }
            String fieldName = trimToNull(field.getFieldName());
            if (fieldName != null) {
                schemas.put(fieldName, schema);
            }
            String type = shapeType(schema);
            if (type != null) {
                field.setFieldType(type);
            }
        }
    }

    /**
     * 判断引用类别是否需要作为数据对象展开。
     *
     * @param type 要检查的引用类型
     * @return 属于受支持对象引用时为 true
     */
    private boolean isDataObjectReference(String type) {
        return "DATA_OBJECT".equals(type) || "DATA_OBJECT_ROOT".equals(type);
    }

    /**
     * 按对象或对象字段主键加载可见范围内的结构。
     *
     * @param type 对象引用的具体种类
     * @param id 所选对象或子字段主键
     * @param projectId 当前业务所属项目主键
     * @return 结构解析结果及相应诊断
     */
    private DataObjectSchemaResolver.ShapeResult dataObjectShape(String type, Long id, Long projectId) {
        return "DATA_OBJECT_ROOT".equalsIgnoreCase(type) ? dataObjectSchemaResolver.resolveRoot(id, projectId)
                : dataObjectSchemaResolver.resolveField(id, projectId);
    }

    /**
     * 使用输入字段中的显式引用还原对象结构，收集问题用于预检。
     *
     * @param field 当前处理的字段定义
     * @param projectId 当前业务所属项目主键
     * @param diagnostics 接收解析问题的诊断列表
     * @return 可用于输入契约的属性定义
     */
    private Map<String, Object> resolveDataObjectInputSchema(
            RuleDefinitionInputField field,
            Long projectId,
            List<RuleValidationIssue> diagnostics) {
        DataObjectSchemaResolver.ShapeResult shape =
                dataObjectShape(field.getRefType(), field.getVarId(), projectId);
        mergeDiagnostics(diagnostics, shape.getDiagnostics());
        QLScriptFieldResolver.ValidatedScriptReference reference =
                qlScriptFieldResolver.validateReference(
                        projectId, field.getVarId(), field.getRefType());
        String inputPath = trimToNull(field.getScriptName());
        String stableRoot = reference == null ? null : reference.getScriptRoot();
        String descendantPath = relativePath(inputPath, stableRoot);
        if (descendantPath == null) {
            addMissingDescendantDiagnostic(diagnostics, inputPath);
            return null;
        }
        if (descendantPath.isEmpty()) {
            return shape.getSchema();
        }
        Map<String, Map<String, Object>> schemasByPath = new LinkedHashMap<>();
        Map<String, String> typesByPath = new LinkedHashMap<>();
        indexStableSchema(
                stableRoot, shape.getSchema(), schemasByPath, typesByPath);
        Map<String, Object> descendantSchema =
                schemasByPath.get(normalizeIndexedPath(inputPath));
        if (descendantSchema == null) {
            addMissingDescendantDiagnostic(diagnostics, inputPath);
        }
        return descendantSchema;
    }

    /**
     * 将明确引用的数据对象结构加入输出契约，保留解析失败的位置。
     *
     * @param fields 本次处理的字段集合
     * @param projectId 当前业务所属项目主键
     * @param diagnostics 接收解析问题的诊断列表
     * @param schemas 按属性名称保存的字段结构
     */
    private void addStableOutputFieldSchemas(
            List<RuleDefinitionOutputField> fields,
            Long projectId,
            List<RuleValidationIssue> diagnostics,
            Map<String, Object> schemas) {
        if (dataObjectSchemaResolver == null) {
            return;
        }
        for (RuleDefinitionOutputField field : fields) {
            if (!isDataObjectReference(normalizeRefType(field.getRefType()))
                    || field.getVarId() == null) {
                continue;
            }
            DataObjectSchemaResolver.ShapeResult shape =
                    dataObjectShape(field.getRefType(), field.getVarId(), projectId);
            mergeDiagnostics(diagnostics, shape.getDiagnostics());
            String fieldName = trimToNull(field.getFieldName());
            if (fieldName != null) {
                schemas.put(fieldName, shape.getSchema());
            }
            String type = shapeType(shape.getSchema());
            if (type != null) {
                field.setFieldType(type);
            }
        }
    }

    /**
     * 沿实际公开结果和局部赋值推导输出类型，对动态下标等无法确认的情况清理旧类型和结构。
     *
     * @param analysis 脚本读写分析及公开输出
     * @param outputFields 规则输出字段配置
     * @param verifiedInputTypes 已从稳定引用核实的输入类型索引
     * @param outputSchemas 需要原地补齐或移除的输出属性定义
     */
    private void applyScriptOutputTypes(
            QLScriptAnalysis analysis,
            List<RuleDefinitionOutputField> outputFields,
            Map<String, String> verifiedInputTypes,
            Map<String, Object> outputSchemas) {
        Map<String, QLScriptAnalysis.OutputField> analysisByName =
                new LinkedHashMap<>();
        for (QLScriptAnalysis.OutputField output : analysis.getPublicOutputs()) {
            analysisByName.putIfAbsent(output.getName(), output);
        }
        Map<String, String> visibleAssignments = analysis.hasExplicitResult()
                ? Collections.emptyMap() : analysis.getLocalAssignments();
        for (RuleDefinitionOutputField field : outputFields) {
            String outputName = firstNonBlank(field.getScriptName(), field.getFieldName());
            QLScriptAnalysis.OutputField analyzed = analysisByName.get(outputName);
            if (analyzed == null) {
                continue;
            }
            String type = resolveExpressionType(
                    analyzed.getSourceExpression(),
                    visibleAssignments,
                    verifiedInputTypes,
                    new LinkedHashSet<>());
            if (type == null) {
                if (analysis.hasExplicitResult() || usesDynamicIndex(
                        analyzed.getSourceExpression(),
                        visibleAssignments,
                        new LinkedHashSet<>())) {
                    field.setFieldType(null);
                    outputSchemas.remove(outputName);
                }
                continue;
            }
            field.setFieldType(type);
            outputSchemas.put(outputName, propertySchema(type));
        }
    }

    /**
     * 追踪表达式引用与局部赋值，用已核实输入类型推断输出，访问集合防止自引用。
     *
     * @param expression 要解析或求值的表达式
     * @param localAssignments 脚本中允许追踪的局部赋值表达式
     * @param verifiedInputTypes 已从稳定引用核实的输入类型索引
     * @param visiting 当前递归路径上的标识，用于检查循环
     * @return 可确认的规则字段类型，无法判断时返回 null
     */
    private String resolveExpressionType(
            String expression,
            Map<String, String> localAssignments,
            Map<String, String> verifiedInputTypes,
            Set<String> visiting) {
        String value = trimOuterParentheses(trimToNull(expression));
        if (value == null) {
            return null;
        }
        String verified = verifiedInputTypes.get(normalizeIndexedPath(value));
        if (verified != null) {
            return verified;
        }
        if (localAssignments.containsKey(value) && visiting.add(value)) {
            try {
                return resolveExpressionType(localAssignments.get(value),
                        localAssignments, verifiedInputTypes, visiting);
            } finally {
                visiting.remove(value);
            }
        }
        if ((value.startsWith("\"") && value.endsWith("\""))
                || (value.startsWith("'") && value.endsWith("'"))) {
            return "STRING";
        }
        if (value.matches("[-+]?\\d+")) {
            return "INTEGER";
        }
        if (value.matches("[-+]?(?:\\d+\\.\\d*|\\d*\\.\\d+)")) {
            return "NUMBER";
        }
        if ("true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value)) {
            return "BOOLEAN";
        }
        if (value.startsWith("{") && value.endsWith("}")) {
            return "OBJECT";
        }
        if (value.startsWith("[") && value.endsWith("]")) {
            return "LIST";
        }
        return null;
    }

    /**
     * 沿表达式和局部赋值判断是否存在运行时才可确定的下标。
     *
     * @param expression 要解析或求值的表达式
     * @param localAssignments 脚本中允许追踪的局部赋值表达式
     * @param visiting 当前递归路径上的标识，用于检查循环
     * @return 出现动态索引时为 true
     */
    private boolean usesDynamicIndex(
            String expression,
            Map<String, String> localAssignments,
            Set<String> visiting) {
        String value = trimOuterParentheses(trimToNull(expression));
        if (value == null) {
            return false;
        }
        Matcher indexMatcher = Pattern.compile("\\[([^\\]]*)]").matcher(value);
        while (indexMatcher.find()) {
            String index = indexMatcher.group(1).trim();
            if (!index.matches("-?\\d+")
                    && !((index.startsWith("\"") && index.endsWith("\""))
                    || (index.startsWith("'") && index.endsWith("'")))) {
                return true;
            }
        }
        if (localAssignments.containsKey(value) && visiting.add(value)) {
            try {
                return usesDynamicIndex(
                        localAssignments.get(value), localAssignments, visiting);
            } finally {
                visiting.remove(value);
            }
        }
        return false;
    }

    /**
     * 在识别引用或局部变量前移除表达式的外层圆括号。
     *
     * @param value 待检查的原始字段值
     * @return 适合后续类型分析的表达式文本
     */
    private String trimOuterParentheses(String value) {
        String current = value;
        while (current != null && current.length() >= 2
                && current.startsWith("(") && current.endsWith(")")) {
            current = trimToNull(current.substring(1, current.length() - 1));
        }
        return current;
    }

    /**
     * 当脚本读取的下级属性不存在时补充字段定位问题。
     *
     * @param diagnostics 接收解析问题的诊断列表
     * @param inputPath 无法在输入结构中找到的属性路径
     */
    private void addMissingDescendantDiagnostic(
            List<RuleValidationIssue> diagnostics, String inputPath) {
        RuleValidationIssue issue = RuleValidationIssue.error(
                        "SCRIPT_INPUT_REF_MISSING",
                        "$.script." + inputPath,
                        "脚本对象后代无法由稳定字段 ID 证明")
                .withSafeDetail("fieldPath", inputPath);
        addDiagnosticIfAbsent(diagnostics, issue);
    }

    /**
     * 为只知道整体对象而无法核实下级路径的输入追加说明。
     *
     * @param diagnostics 接收解析问题的诊断列表
     * @param path 字段在对象结构中的访问路径
     * @param message 展示给设计器的诊断说明
     */
    private void addOpenShapeDiagnostic(
            List<RuleValidationIssue> diagnostics,
            String path,
            String message) {
        addDiagnosticIfAbsent(diagnostics, RuleValidationIssue.warning(
                "OBJECT_SHAPE_INCOMPLETE",
                "$.script." + (path == null ? "" : path), message));
    }

    /**
     * 在外数多步配置的指定位置记录字段解析问题。
     *
     * @param diagnostics 接收解析问题的诊断列表
     * @param code 接口链路结构诊断编码
     * @param path 字段在对象结构中的访问路径
     * @param message 展示给设计器的诊断说明
     */
    private void addApiChainDiagnostic(
            List<RuleValidationIssue> diagnostics,
            String code,
            String path,
            String message) {
        addDiagnosticIfAbsent(
                diagnostics, RuleValidationIssue.error(code, path, message));
    }

    /**
     * 将其他解析阶段发现的问题合入当前结果，避免重复报错。
     *
     * @param diagnostics 接收解析问题的诊断列表
     * @param additions 需要并入的新增问题
     */
    private void mergeDiagnostics(
            List<RuleValidationIssue> diagnostics,
            List<RuleValidationIssue> additions) {
        for (RuleValidationIssue issue : additions) {
            addDiagnosticIfAbsent(diagnostics, issue);
        }
    }

    /**
     * 检查现有问题后只追加尚未收录的诊断。
     *
     * @param diagnostics 接收解析问题的诊断列表
     * @param addition 待检查的单条问题
     */
    private void addDiagnosticIfAbsent(
            List<RuleValidationIssue> diagnostics,
            RuleValidationIssue addition) {
        for (RuleValidationIssue existing : diagnostics) {
            if (Objects.equals(existing.getCode(), addition.getCode())
                    && Objects.equals(existing.getPath(), addition.getPath())
                    && Objects.equals(existing.getSeverity(), addition.getSeverity())) {
                return;
            }
        }
        diagnostics.add(addition);
    }

    /**
     * 从完整字段名中去除指定根路径，供对象内部属性查找。
     *
     * @param fullPath 完整的脚本字段路径
     * @param root 所属对象的根引用名
     * @return 对象内的相对访问路径
     */
    private String relativePath(String fullPath, String root) {
        String path = trimToNull(fullPath);
        String scriptRoot = trimToNull(root);
        if (path == null || scriptRoot == null) {
            return null;
        }
        if (path.equals(scriptRoot)) {
            return "";
        }
        return path.startsWith(scriptRoot + ".")
                ? path.substring(scriptRoot.length() + 1) : null;
    }

    /**
     * 将带索引的脚本访问路径整理为结构索引可匹配的形式。
     *
     * @param path 字段在对象结构中的访问路径
     * @return 用于对照数组元素结构的规范路径
     */
    private String normalizeIndexedPath(String path) {
        String value = trimToNull(path);
        return value == null ? null : value.replaceAll("\\[[^\\]]*]", "[]");
    }

    /**
     * 判断字段是否需要按容器继续展开。
     *
     * @param type 字段类型标记
     * @return 对象或列表类型时为 true
     */
    private boolean isObjectOrList(String type) {
        String value = trimToNull(type);
        if (value == null) {
            return false;
        }
        String normalized = value.toUpperCase(Locale.ROOT);
        return "OBJECT".equals(normalized) || "MAP".equals(normalized)
                || "LIST".equals(normalized) || "ARRAY".equals(normalized)
                || "SET".equals(normalized);
    }

    /**
     * 检查结构引用的项目范围，全局资源或未指定筛选项目时按兼容范围处理。
     *
     * @param scope 全局或项目作用域
     * @param resourceProjectId 目标资源所在项目主键
     * @param projectId 当前业务所属项目主键
     * @return 可在本次解析范围内读取时为 true
     */
    private boolean resourceAvailable(
            String scope, Long resourceProjectId, Long projectId) {
        return RuleVariableService.SCOPE_GLOBAL.equalsIgnoreCase(
                scope == null ? "" : scope.trim())
                || projectId == null
                || Objects.equals(resourceProjectId, projectId);
    }

    /**
     * 从 JSON Schema 扩展属性取回引擎类型。
     *
     * @param schema 当前节点的 JSON Schema
     * @return x-rule-type 的文本值，缺失或类型不符时为空
     */
    private String shapeType(Map<String, Object> schema) {
        Object ruleType = schema == null ? null : schema.get("x-rule-type");
        return ruleType instanceof String ? (String) ruleType : null;
    }

    /**
     * 将引擎类型映射为 JSON 类型，日期附加格式并保留原规则类型扩展。
     *
     * @param type 字段类型标记
     * @return 描述单个属性的结构映射
     */
    private Map<String, Object> propertySchema(String type) {
        String ruleType = trimToNull(type);
        ruleType = ruleType == null ? "OBJECT" : ruleType.toUpperCase(Locale.ROOT);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", switch (ruleType) {
            case "INTEGER", "LONG", "SHORT", "BYTE" -> "integer";
            case "NUMBER", "DOUBLE", "FLOAT", "DECIMAL", "BIGDECIMAL" -> "number";
            case "BOOLEAN", "BOOL" -> "boolean";
            case "LIST", "ARRAY", "SET" -> "array";
            case "OBJECT", "MAP" -> "object";
            default -> "string";
        });
        if ("DATE".equals(ruleType)) {
            schema.put("format", "date");
        } else if ("DATETIME".equals(ruleType)
                || "LOCALDATETIME".equals(ruleType)) {
            schema.put("format", "date-time");
        }
        schema.put("x-rule-type", ruleType);
        return schema;
    }

    /**
     * 依据显式标识展开脚本输入中可确认的受管来源。
     *
     * @param inputFields 当前规则的输入字段定义
     * @param varMetaMap 已加载的变量元数据索引
     * @return 脚本运行需要调用方提供的字段清单
     */
    private List<RuleDefinitionInputField> expandStableScriptInputFields(
            List<RuleDefinitionInputField> inputFields,
            Map<String, Map<String, Object>> varMetaMap) {
        List<RuleDefinitionInputField> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (RuleDefinitionInputField field : inputFields) {
            if (field.getVarId() == null || normalizeRefType(field.getRefType()) == null) {
                addInputFieldIfAbsent(result, seen, field);
                continue;
            }
            Map<String, Map<String, Object>> stableMetaMap = new HashMap<>(varMetaMap);
            Map<String, Object> stableMeta =
                    findMetaById(field.getVarId(), field.getRefType(), varMetaMap);
            String scriptName = trimToNull(field.getScriptName());
            if (stableMeta != null && scriptName != null) {
                stableMetaMap.put(scriptName.toLowerCase(), stableMeta);
            }
            for (RuleDefinitionInputField expanded
                    : expandModelInputFields(Collections.singletonList(field), stableMetaMap)) {
                addInputFieldIfAbsent(result, seen, expanded);
            }
        }
        return result;
    }

    /**
     * 将模型或变量引用递归展开到输入变量与数据对象叶子。
     *
     * @param fields 本次处理的字段集合
     * @param projectId 当前业务所属项目主键
     * @return 业务调用需要直接提供的输入定义
     */
    public List<RuleDefinitionInputField> resolveInputFields(List<RuleDefinitionInputField> fields, Long projectId) {
        if (fields == null || fields.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, Map<String, Object>> varMetaMap = buildVarMetaMap(projectId);
        List<RuleDefinitionInputField> prepared = new ArrayList<>();
        for (RuleDefinitionInputField field : fields) {
            enrichFieldFromMeta(field, varMetaMap);
            prepared.add(field);
        }
        return expandModelInputFields(prepared, varMetaMap);
    }

    /**
     * 仅按制品冻结目录展开模型输入依赖，不访问当前业务表。
     *
     * @param root 待分析的冻结根模型
     * @param snapshot 当前执行目标的冻结运行时快照
     * @return 该模型版本所需的外部输入
     */
    public List<RuleDefinitionInputField> resolveFrozenModelInputFields(RuleModel root,
            com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot) {
        Map<Long, RuleModel> models = new LinkedHashMap<>();
        snapshot.getModels().forEach(model -> models.put(model.getId(), model));
        RuleFieldAnalyzer frozen = new RuleFieldAnalyzer() {
            /**
             * 在冻结解析器内从快照目录取得模型字段，避免实时查询。
             *
             * @param id 冻结模型主键
             * @return 该模型在本制品中的输入配置
             */
            @Override protected List<RuleModelInputField> loadModelInputFields(Long id) {
                RuleModel model = models.get(id);
                if (model == null || model.getInputFields() == null) throw new IllegalArgumentException("冻结模型输入不存在: " + id);
                return model.getInputFields();
            }
        };
        List<Map<String, Object>> entries = new ArrayList<>();
        for (RuleVariable variable : snapshot.getVariables()) {
            Map<String, Object> meta = frozenBeanMetadata(variable);
            meta.put("id", variable.getId()); meta.put("projectId", variable.getProjectId());
            meta.put("refType", "CONSTANT".equals(variable.getVarSource()) ? "CONSTANT" : "VARIABLE");
            meta.put("scriptName", firstNonBlank(variable.getScriptName(), variable.getVarCode()));
            entries.add(meta);
        }
        for (RuleDataObject object : snapshot.getDataObjects()) {
            Map<String, Object> meta = new LinkedHashMap<>(); meta.put("id", object.getId()); meta.put("refType", "DATA_OBJECT_ROOT");
            meta.put("scriptName", snapshot.getReferencePaths().get("DATA_OBJECT_ROOT:" + object.getId()));
            meta.put("varLabel", object.getObjectLabel()); meta.put("varType", "OBJECT"); meta.put("varSource", "dataObject"); entries.add(meta);
        }
        for (RuleDataObjectField field : snapshot.getDataObjectFields()) {
            Map<String, Object> meta = frozenBeanMetadata(field);
            meta.put("id", field.getId()); meta.put("refVariableId", field.getRefVariableId());
            meta.put("refType", "DATA_OBJECT"); meta.put("varSource", "dataObject");
            meta.put("scriptName", snapshot.getReferencePaths().get("DATA_OBJECT:" + field.getId()));
            entries.add(meta);
        }
        for (RuleModel model : snapshot.getModels()) {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("id", model.getId()); meta.put("refType", "MODEL"); meta.put("varSource", "MODEL");
            meta.put("scriptName", model.getModelCode()); meta.put("varCode", model.getModelCode());
            meta.put("varLabel", model.getModelName()); meta.put("varType", "MODEL");
            entries.add(meta);
            for (RuleModelOutputField field : model.getOutputFields()) {
                Map<String, Object> output = new LinkedHashMap<>();
                output.put("id", field.getId()); output.put("modelId", model.getId());
                output.put("refType", "MODEL_OUTPUT"); output.put("varSource", "MODEL_OUTPUT");
                String name = firstNonBlank(field.getFieldName(), field.getFeatureName(), field.getScriptName());
                output.put("varCode", name); output.put("scriptName", model.getModelCode() + "." + name);
                output.put("varLabel", field.getFieldLabel()); output.put("varType", field.getFieldType());
                entries.add(output);
            }
        }
        Map<String, Map<String, Object>> metadata = new LinkedHashMap<>();
        Map<String, Long> pathCounts = entries.stream().filter(entry -> entry.get("scriptName") != null)
                .collect(java.util.stream.Collectors.groupingBy(entry -> String.valueOf(entry.get("scriptName")).toLowerCase(Locale.ROOT),
                        java.util.stream.Collectors.counting()));
        for (Map<String, Object> entry : entries) {
            metadata.put("@" + entry.get("refType") + ":" + entry.get("id"), entry);
            String path = entry.get("scriptName") == null ? null : String.valueOf(entry.get("scriptName")).toLowerCase(Locale.ROOT);
            if (path != null && pathCounts.get(path) == 1L) metadata.put(path, entry);
        }
        List<RuleDefinitionInputField> inputs = new ArrayList<>();
        for (RuleModelInputField field : root.getInputFields()) {
            if (Integer.valueOf(0).equals(field.getStatus())) continue;
            for (RuleDefinitionInputField input : frozen.copyModelInputFields(field)) {
                frozen.enrichFieldFromMeta(input, metadata);
                inputs.add(input);
            }
        }
        for (JSONObject api : snapshot.getFrozenModelApis().values()) {
            JSONObject paths = api.getJSONObject("paths");
            if (paths == null) throw new IllegalArgumentException("模型外数版本缺少冻结字段目录");
            for (String ref : paths.keySet()) {
                Map<String, Object> source = metadata.get("@" + ref);
                if (source == null || !java.util.Objects.equals(source.get("scriptName"), paths.getString(ref))) {
                    throw new IllegalArgumentException("模型外数请求字段与冻结引用不一致: " + ref);
                }
                inputs.add(frozen.inputFieldFromMeta(source));
            }
        }
        return frozen.expandModelInputFields(inputs, metadata);
    }

    /**
     * 提取快照中的字段属性，用于统一分析冻结和实时引用。
     *
     * @param value 制品内的字段或资源对象
     * @return 冻结实体的元数据映射
     */
    private static Map<String, Object> frozenBeanMetadata(Object value) {
        return com.hengshucredit.rule.server.artifact.CanonicalJson.readMap(
                com.hengshucredit.rule.server.artifact.CanonicalJson.write(value));
    }

    /** 一次字段解析的只读结果，供预览、预检和制品构建复用。区分局部输出、受管引用及可公开的字段结构。 */
    public static class ResolvedFields {
        private final List<RuleDefinitionInputField> inputFields;
        private final List<RuleDefinitionOutputField> outputFields;
        private final List<RuleValidationIssue> diagnostics;
        private final Set<String> localOutputNames;
        private final Map<String, Object> inputPropertySchemas;
        private final Map<String, Object> outputPropertySchemas;
        private final String snapshotModelType;

        /**
         * 只指定输入与输出时构造基础结果，其他诊断和结构信息使用空集合。
         *
         * @param inputFields 当前规则的输入字段定义
         * @param outputFields 规则输出字段配置
         */
        public ResolvedFields(List<RuleDefinitionInputField> inputFields,
                              List<RuleDefinitionOutputField> outputFields) {
            this(inputFields, outputFields, Collections.emptyList(), Collections.emptySet(),
                    Collections.emptyMap(), Collections.emptyMap(), null);
        }

        /**
         * 为字段及其校验、局部输出和属性结构建立统一结果，未显式指定快照模型类型。
         *
         * @param inputFields 当前规则的输入字段定义
         * @param outputFields 规则输出字段配置
         * @param diagnostics 接收解析问题的诊断列表
         * @param localOutputNames 记录脚本本地输出名称的集合
         * @param inputPropertySchemas 按属性路径索引的输入字段结构
         * @param outputPropertySchemas 按输出属性名索引的字段结构
         */
        public ResolvedFields(List<RuleDefinitionInputField> inputFields,
                              List<RuleDefinitionOutputField> outputFields,
                              List<RuleValidationIssue> diagnostics,
                              Set<String> localOutputNames,
                              Map<String, Object> inputPropertySchemas,
                              Map<String, Object> outputPropertySchemas) {
            this(inputFields, outputFields, diagnostics, localOutputNames,
                    inputPropertySchemas, outputPropertySchemas, null);
        }

        /**
         * 复制输入输出、诊断和嵌套结构，保留生成该结果的快照模型类别。
         *
         * @param inputFields 当前规则的输入字段定义
         * @param outputFields 规则输出字段配置
         * @param diagnostics 接收解析问题的诊断列表
         * @param localOutputNames 记录脚本本地输出名称的集合
         * @param inputPropertySchemas 按属性路径索引的输入字段结构
         * @param outputPropertySchemas 按输出属性名索引的字段结构
         * @param snapshotModelType 用于还原快照的原始决策模型类型
         */
        public ResolvedFields(List<RuleDefinitionInputField> inputFields,
                              List<RuleDefinitionOutputField> outputFields,
                              List<RuleValidationIssue> diagnostics,
                              Set<String> localOutputNames,
                              Map<String, Object> inputPropertySchemas,
                              Map<String, Object> outputPropertySchemas,
                              String snapshotModelType) {
            this.inputFields = immutableList(inputFields);
            this.outputFields = immutableList(outputFields);
            this.diagnostics = immutableList(diagnostics);
            this.localOutputNames = localOutputNames == null
                    ? Collections.emptySet()
                    : Collections.unmodifiableSet(new LinkedHashSet<>(localOutputNames));
            this.inputPropertySchemas = immutableMap(inputPropertySchemas);
            this.outputPropertySchemas = immutableMap(outputPropertySchemas);
            this.snapshotModelType = snapshotModelType;
        }

        /**
         * 读取解析后需要提供的输入定义。
         *
         * @return 只读输入字段列表
         */
        public List<RuleDefinitionInputField> getInputFields() {
            return inputFields;
        }

        /**
         * 获取本次分析确认的业务输出。
         *
         * @return 只读输出字段列表
         */
        public List<RuleDefinitionOutputField> getOutputFields() {
            return outputFields;
        }

        /**
         * 查看解析过程中的定位信息。
         *
         * @return 引用缺失、结构冲突等诊断清单
         */
        public List<RuleValidationIssue> getDiagnostics() {
            return diagnostics;
        }

        /**
         * 读取当前规则局部生成的输出名称。
         *
         * @return 用于识别非目录输出的只读名称集合
         */
        public Set<String> getLocalOutputNames() {
            return localOutputNames;
        }

        /**
         * 获取建模输入的结构定义。
         *
         * @return 按输入属性名称索引的只读映射
         */
        public Map<String, Object> getInputPropertySchemas() {
            return inputPropertySchemas;
        }

        /**
         * 读取输出契约所需的属性结构。
         *
         * @return 按输出名称索引的只读映射
         */
        public Map<String, Object> getOutputPropertySchemas() {
            return outputPropertySchemas;
        }

        /**
         * 读取本次字段信息对应的制品模型类型。
         *
         * @return 快照记录的类型，没有相关信息时为空
         */
        public String getSnapshotModelType() {
            return snapshotModelType;
        }

        /**
         * 排除已绑定主键或引用类型的输出后，再按实际脚本名核对本地输出。
         *
         * @param field 当前处理的字段定义
         * @return 仅未绑定资源且名称已登记的局部输出返回 true
         */
        public boolean isLocalOutput(RuleDefinitionOutputField field) {
            if (field == null) {
                return false;
            }
            if (field.getVarId() != null || field.getRefType() != null) {
                return false;
            }
            String name = field.getScriptName() != null
                    ? field.getScriptName() : field.getFieldName();
            return name != null && localOutputNames.contains(name);
        }

        /**
         * 复制字段或诊断清单并禁止在原集合上增删。
         *
         * @param <T> 集合内元素类型
         * @param values 需要保护的原列表
         * @return 保持元素次序的只读列表，缺省时返回空列表
         */
        private static <T> List<T> immutableList(List<T> values) {
            return values == null || values.isEmpty()
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(values));
        }

        /**
         * 递归复制属性结构并将各级映射转为只读。
         *
         * @param values 本次分析收集的原始结构
         * @return 保持属性顺序的结构快照
         */
        private static Map<String, Object> immutableMap(Map<String, Object> values) {
            if (values == null || values.isEmpty()) {
                return Collections.emptyMap();
            }
            Map<String, Object> snapshot = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : values.entrySet()) {
                snapshot.put(entry.getKey(), immutableValue(entry.getValue()));
            }
            return Collections.unmodifiableMap(snapshot);
        }

        /**
         * 将嵌套映射或集合转换为独立只读结构，标量直接保留。
         *
         * @param value 待检查的原始字段值
         * @return 安全共享的属性节点
         */
        private static Object immutableValue(Object value) {
            if (value instanceof Map) {
                Map<?, ?> source = (Map<?, ?>) value;
                Map<Object, Object> snapshot = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : source.entrySet()) {
                    snapshot.put(entry.getKey(), immutableValue(entry.getValue()));
                }
                return Collections.unmodifiableMap(snapshot);
            }
            if (value instanceof List) {
                List<?> source = (List<?>) value;
                List<Object> snapshot = new ArrayList<>(source.size());
                for (Object item : source) {
                    snapshot.add(immutableValue(item));
                }
                return Collections.unmodifiableList(snapshot);
            }
            if (value instanceof Set) {
                Set<?> source = (Set<?>) value;
                Set<Object> snapshot = new LinkedHashSet<>();
                for (Object item : source) {
                    snapshot.add(immutableValue(item));
                }
                return Collections.unmodifiableSet(snapshot);
            }
            return value;
        }
    }

    /**
     * 汇集项目与全局的变量、对象字段和模型输出元数据。索引用于解析，持久引用仍核对资源类型和主键。
     *
     * @param projectId 当前业务所属项目主键
     * @return 包含主键、脚本路径、类型与来源的字段元数据表
     */
    private Map<String, Map<String, Object>> buildVarMetaMap(Long projectId) {
        Map<String, Map<String, Object>> map = new HashMap<>();

        // 查询普通变量和常量（rule_variable）
        LambdaQueryWrapper<RuleVariable> varWrapper = new LambdaQueryWrapper<>();
        if (projectId != null && projectId > 0) {
            varWrapper.and(w -> w.eq(RuleVariable::getScope, RuleVariableService.SCOPE_GLOBAL)
                    .or()
                    .eq(RuleVariable::getScope, RuleVariableService.SCOPE_PROJECT)
                    .eq(RuleVariable::getProjectId, projectId));
        } else {
            varWrapper.eq(RuleVariable::getScope, RuleVariableService.SCOPE_GLOBAL);
        }
        varWrapper.eq(RuleVariable::getStatus, 1);
        List<RuleVariable> vars = ruleVariableMapper.selectList(varWrapper);
        for (RuleVariable v : vars) {
            String key = getVarKey(v);
            if (key != null && (!map.containsKey(key)
                    || preferVariableMetadata(v, map.get(key), projectId))) {
                Map<String, Object> meta = new HashMap<>();
                meta.put("id", v.getId());
                meta.put("scope", v.getScope());
                meta.put("projectId", v.getProjectId());
                meta.put("varLabel", v.getVarLabel());
                meta.put("varType", v.getVarType());
                meta.put("scriptName", v.getScriptName());
                meta.put("varCode", v.getVarCode());
                meta.put("varSource", v.getVarSource());
                meta.put("sourceConfig", v.getSourceConfig());
                meta.put("defaultValue", v.getDefaultValue());
                meta.put("exampleValue", v.getExampleValue());
                meta.put("refType", "CONSTANT".equals(v.getVarSource()) ? "CONSTANT" : "VARIABLE");
                map.put(key, meta);
            }
        }

        // 查询数据对象字段（rule_data_object_field）
        Map<Long, RuleDataObject> objectMap = buildObjectMap(projectId);
        for (RuleDataObject object : objectMap.values()) {
            String root = firstNonBlank(object.getScriptName(), object.getObjectCode());
            if (root == null) continue;
            Map<String, Object> meta = new HashMap<>();
            meta.put("id", object.getId()); meta.put("refType", "DATA_OBJECT_ROOT"); meta.put("varSource", "dataObject");
            meta.put("scriptName", root); meta.put("varCode", object.getObjectCode());
            meta.put("varLabel", object.getObjectLabel()); meta.put("varType", "OBJECT");
            map.putIfAbsent(root.toLowerCase(), meta);
        }
        LambdaQueryWrapper<RuleDataObjectField> fieldWrapper = new LambdaQueryWrapper<>();
        if (projectId != null && projectId > 0) {
            fieldWrapper.and(w -> w.eq(RuleDataObjectField::getScope, RuleVariableService.SCOPE_GLOBAL)
                    .or()
                    .eq(RuleDataObjectField::getScope, RuleVariableService.SCOPE_PROJECT)
                    .eq(RuleDataObjectField::getProjectId, projectId));
        } else {
            fieldWrapper.eq(RuleDataObjectField::getScope, RuleVariableService.SCOPE_GLOBAL);
        }
        fieldWrapper.eq(RuleDataObjectField::getStatus, 1);
        List<RuleDataObjectField> doFields = dataObjectFieldMapper.selectList(fieldWrapper);
        Map<Long, RuleDataObjectField> objectFieldMap = new HashMap<>();
        for (RuleDataObjectField field : doFields == null
                ? Collections.<RuleDataObjectField>emptyList() : doFields) {
            if (field != null && field.getId() != null) {
                objectFieldMap.put(field.getId(), field);
            }
        }
        for (RuleDataObjectField f : doFields) {
            String scriptName = buildObjectFieldScriptName(f, objectMap, objectFieldMap);
            String key = scriptName != null ? scriptName.toLowerCase() : null;
            if (key != null && !map.containsKey(key)) {
                Map<String, Object> meta = new HashMap<>();
                meta.put("id", f.getId());
                meta.put("varLabel", f.getVarLabel());
                meta.put("varType", f.getVarType());
                meta.put("scriptName", scriptName);
                meta.put("varCode", f.getVarCode());
                meta.put("varSource", "dataObject");
                meta.put("refType", "DATA_OBJECT");
                meta.put("refVariableId", f.getRefVariableId());
                meta.put("referenceMode", f.getReferenceMode());
                map.put(key, meta);
            }
        }

        LambdaQueryWrapper<RuleModel> modelWrapper = new LambdaQueryWrapper<RuleModel>()
                .select(RuleModel.class, field -> !"model_content".equals(field.getColumn()));
        if (projectId != null && projectId > 0) {
            modelWrapper.and(w -> w.eq(RuleModel::getScope, RuleVariableService.SCOPE_GLOBAL)
                    .or()
                    .eq(RuleModel::getScope, RuleVariableService.SCOPE_PROJECT)
                    .eq(RuleModel::getProjectId, projectId));
        } else {
            modelWrapper.eq(RuleModel::getScope, RuleVariableService.SCOPE_GLOBAL);
        }
        modelWrapper.eq(RuleModel::getStatus, 1);
        List<RuleModel> models = modelMapper.selectList(modelWrapper);
        for (RuleModel m : models) {
            String modelCode = trimToNull(m.getModelCode());
            if (modelCode != null && !map.containsKey(modelCode.toLowerCase())) {
                Map<String, Object> meta = new HashMap<>();
                meta.put("id", m.getId());
                meta.put("varLabel", m.getModelName());
                meta.put("varType", "MODEL");
                meta.put("scriptName", modelCode);
                meta.put("varCode", modelCode);
                meta.put("varSource", "MODEL");
                meta.put("refType", "MODEL");
                map.put(modelCode.toLowerCase(), meta);
            }
        }
        appendModelOutputMeta(map, models);

        return map;
    }

    /**
     * 将模型的输出字段及其所属模型主键补充到引用目录。
     *
     * @param map 目标元数据索引
     * @param models 当前项目可引用的模型集合
     */
    private void appendModelOutputMeta(Map<String, Map<String, Object>> map, List<RuleModel> models) {
        if (models == null || models.isEmpty() || modelOutputFieldMapper == null) {
            return;
        }
        Map<Long, String> modelCodeMap = new HashMap<>();
        Map<Long, String> modelNameMap = new HashMap<>();
        for (RuleModel model : models) {
            String modelCode = trimToNull(model.getModelCode());
            if (model.getId() != null && modelCode != null) {
                modelCodeMap.put(model.getId(), modelCode);
                modelNameMap.put(model.getId(), trimToNull(model.getModelName()));
            }
        }
        if (modelCodeMap.isEmpty()) {
            return;
        }
        List<RuleModelOutputField> fields = modelOutputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleModelOutputField>()
                        .in(RuleModelOutputField::getModelId, modelCodeMap.keySet())
                        .orderByAsc(RuleModelOutputField::getSortOrder)
                        .orderByAsc(RuleModelOutputField::getId));
        for (RuleModelOutputField field : fields) {
            String modelCode = modelCodeMap.get(field.getModelId());
            String outputScript = firstNonBlank(field.getFieldName(), field.getFeatureName(), field.getScriptName());
            if (modelCode == null || outputScript == null) {
                continue;
            }
            String scriptName = modelCode + "." + outputScript;
            if (map.containsKey(scriptName.toLowerCase())) {
                continue;
            }
            Map<String, Object> meta = new HashMap<>();
            meta.put("id", field.getId());
            meta.put("modelId", field.getModelId());
            meta.put("varLabel", firstNonBlank(modelNameMap.get(field.getModelId()), modelCode)
                    + "/" + firstNonBlank(field.getFieldLabel(), field.getFieldName(), outputScript));
            meta.put("varType", firstNonBlank(field.getFieldType(), "STRING"));
            meta.put("scriptName", scriptName);
            meta.put("varCode", outputScript);
            meta.put("varSource", "MODEL_OUTPUT");
            meta.put("refType", "MODEL_OUTPUT");
            map.put(scriptName.toLowerCase(), meta);
        }
    }

    /**
     * 为变量建立内部查找键，优先使用脚本名，其次使用原编码，不回写名称。
     *
     * @param v 待登记的变量实体
     * @return 内部小写查找键，没有可用名称时为空
     */
    private String getVarKey(RuleVariable v) {
        if (v.getScriptName() != null && !v.getScriptName().isEmpty()) {
            return v.getScriptName().toLowerCase();
        }
        if (v.getVarCode() != null && !v.getVarCode().isEmpty()) {
            return v.getVarCode().toLowerCase();
        }
        return null;
    }

    /**
     * 为对象字段建立内部查找键，优先采用脚本引用名，未配置时采用字段编码。
     *
     * @param f 待登记的对象字段
     * @return 内部小写查找键，无法确定时为空
     */
    private String getFieldKey(RuleDataObjectField f) {
        if (f.getScriptName() != null && !f.getScriptName().isEmpty()) {
            return f.getScriptName().toLowerCase();
        }
        if (f.getVarCode() != null && !f.getVarCode().isEmpty()) {
            return f.getVarCode().toLowerCase();
        }
        return null;
    }

    /**
     * 按输入已有主键与类型补齐显示名、脚本名和字段类型，不用可变名称推断主键。
     *
     * @param field 当前处理的字段定义
     * @param varMetaMap 已加载的变量元数据索引
     */
    private void enrichFieldFromMeta(RuleDefinitionInputField field,
            Map<String, Map<String, Object>> varMetaMap) {
        Map<String, Object> meta = findMetaById(field.getVarId(), field.getRefType(), varMetaMap);
        if (meta != null) {
            // 补充变量元信息
            if (field.getFieldLabel() == null || field.getFieldLabel().isEmpty() || field.getFieldLabel().equals(field.getFieldName())) {
                String varLabel = (String) meta.get("varLabel");
                if (varLabel != null && !varLabel.isEmpty()) {
                    field.setFieldLabel(varLabel);
                }
            }
            String varType = (String) meta.get("varType");
            if (varType != null && !varType.isEmpty()) {
                field.setFieldType(varType);
            }
            String scriptName = (String) meta.get("scriptName");
            if (scriptName != null && !scriptName.isEmpty()) {
                field.setScriptName(scriptName);
            }
        }
    }

    /**
     * 根据输出的引用类型及资源主键查找对应元数据，再补全展示和类型属性。
     *
     * @param field 当前处理的字段定义
     * @param varMetaMap 已加载的变量元数据索引
     */
    private void enrichFieldFromMeta(RuleDefinitionOutputField field,
            Map<String, Map<String, Object>> varMetaMap) {
        Map<String, Object> meta = findMetaById(field.getVarId(), field.getRefType(), varMetaMap);
        if (meta != null) {
            if (field.getFieldLabel() == null || field.getFieldLabel().isEmpty() || field.getFieldLabel().equals(field.getFieldName())) {
                String varLabel = (String) meta.get("varLabel");
                if (varLabel != null && !varLabel.isEmpty()) {
                    field.setFieldLabel(varLabel);
                }
            }
            String varType = (String) meta.get("varType");
            if (varType != null && !varType.isEmpty()) {
                field.setFieldType(varType);
            }
            String scriptName = (String) meta.get("scriptName");
            if (scriptName != null && !scriptName.isEmpty()) {
                field.setScriptName(scriptName);
            }
        }
    }

    /**
     * 在元数据中同时匹配规范引用类型与资源主键，避免变量和模型输出主键相同时取错记录。
     *
     * @param varId 已持久化的引用主键
     * @param refType 必须与引用主键配对的资源类型
     * @param varMetaMap 已加载的变量元数据索引
     * @return 准确匹配的字段元数据，条件不足或未找到时为空
     */
    private Map<String, Object> findMetaById(Long varId, String refType, Map<String, Map<String, Object>> varMetaMap) {
        if (varId == null || normalizeRefType(refType) == null
                || varMetaMap == null || varMetaMap.isEmpty()) {
            return null;
        }
        String normalizedRefType = normalizeRefType(refType);
        for (Map<String, Object> meta : varMetaMap.values()) {
            Object id = meta.get("id");
            if (!(id instanceof Long) || !varId.equals(id)) {
                continue;
            }
            String metaRefType = normalizeRefType((String) meta.get("refType"));
            if (normalizedRefType.equals(metaRefType)) {
                return meta;
            }
        }
        return null;
    }

    /**
     * 比较同一查找键下候选变量与现有目录项的项目归属。
     *
     * @param candidate 准备加入目录的变量
     * @param existing 当前查找键已有的元数据
     * @param projectId 本次字段分析所在项目
     * @return 应优先采用当前候选变量时为 true
     */
    private boolean preferVariableMetadata(RuleVariable candidate,
            Map<String, Object> existing, Long projectId) {
        if (candidate == null || existing == null) return false;
        String existingScope = String.valueOf(existing.get("scope"));
        String candidateScope = candidate.getScope();
        if (!"PROJECT".equalsIgnoreCase(candidateScope)) return false;
        if (!"PROJECT".equalsIgnoreCase(existingScope)) return true;
        Object existingProject = existing.get("projectId");
        return projectId != null && existingProject instanceof Number
                && ((Number) existingProject).longValue() != projectId;
    }

    /**
     * 顺着模型输入及变量来源递归展开调用方需要直接提供的依赖。
     *
     * @param inputFields 当前规则的输入字段定义
     * @param varMetaMap 已加载的变量元数据索引
     * @return 去重后的外部输入字段
     */
    private List<RuleDefinitionInputField> expandModelInputFields(List<RuleDefinitionInputField> inputFields,
            Map<String, Map<String, Object>> varMetaMap) {
        List<RuleDefinitionInputField> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Set<String> visited = new LinkedHashSet<>();
        for (RuleDefinitionInputField field : inputFields) {
            expandFieldRecursive(field, varMetaMap, seen, visited, result);
        }
        return result;
    }

    /**
     * 复制输入映射和约束，避免展开子规则时修改原快照。
     *
     * @param source 待复制的字段定义
     * @return 独立的规则输入字段对象
     */
    private RuleDefinitionInputField copyDefinitionInputField(RuleDefinitionInputField source) {
        RuleDefinitionInputField field = new RuleDefinitionInputField();
        field.setVarId(source.getVarId());
        field.setRefType(source.getRefType());
        field.setFieldName(source.getFieldName());
        field.setFieldLabel(source.getFieldLabel());
        field.setScriptName(source.getScriptName());
        field.setFieldType(source.getFieldType());
        field.setMissingValue(source.getMissingValue());
        field.setDefaultValue(source.getDefaultValue());
        field.setExampleValue(source.getExampleValue());
        field.setValidValues(source.getValidValues());
        field.setTransformType(source.getTransformType());
        field.setTransformParams(source.getTransformParams());
        field.setValidationRuleIds(normalizeValidationRuleIds(source.getValidationRuleIds()));
        field.setValidationOverride(0);
        field.setStatus(source.getStatus());
        return field;
    }

    /**
     * 将输出引用及字段元信息复制到当前分析使用的记录。
     *
     * @param source 待复制的字段定义
     * @return 独立的输出字段对象
     */
    private RuleDefinitionOutputField copyDefinitionOutputField(RuleDefinitionOutputField source) {
        RuleDefinitionOutputField field = new RuleDefinitionOutputField();
        field.setVarId(source.getVarId());
        field.setRefType(source.getRefType());
        field.setFieldName(source.getFieldName());
        field.setFieldLabel(source.getFieldLabel());
        field.setScriptName(source.getScriptName());
        field.setFieldType(source.getFieldType());
        field.setTransformType(source.getTransformType());
        field.setTransformParams(source.getTransformParams());
        field.setValidValues(source.getValidValues());
        field.setStatus(source.getStatus());
        return field;
    }

    /**
     * 将多处引用产生的重复输出合并并保持发现顺序。
     *
     * @param fields 本次处理的字段集合
     * @return 保留实际返回字段的输出列表
     */
    private List<RuleDefinitionOutputField> deduplicateOutputFields(List<RuleDefinitionOutputField> fields) {
        Map<String, RuleDefinitionOutputField> dedup = new LinkedHashMap<>();
        for (RuleDefinitionOutputField field : fields) {
            String scriptName = trimToNull(field.getScriptName());
            String fieldName = trimToNull(field.getFieldName());
            String key = scriptName != null ? scriptName.toLowerCase()
                    : (fieldName == null ? null : fieldName.toLowerCase());
            if (key != null) {
                dedup.putIfAbsent(key, field);
            }
        }
        return new ArrayList<>(dedup.values());
    }

    /**
     * 只保留去重后仍存在的脚本局部输出。
     *
     * @param retainedOutputs 去重后保留的输出定义
     * @param localCandidates 分析时标记为局部输出的候选实例
     * @return 实际可公开的局部结果名称集合
     */
    private Set<String> retainedLocalOutputNames(
            List<RuleDefinitionOutputField> retainedOutputs,
            Set<RuleDefinitionOutputField> localCandidates) {
        Set<String> names = new LinkedHashSet<>();
        for (RuleDefinitionOutputField output : retainedOutputs) {
            if (!localCandidates.contains(output)) {
                continue;
            }
            String name = trimToNull(output.getScriptName());
            if (name == null) {
                name = trimToNull(output.getFieldName());
            }
            if (name != null) {
                names.add(name);
            }
        }
        return names;
    }

    /**
     * 排除与已声明输出使用同一脚本名的输入候选，防止要求调用方重复填写计算结果。
     *
     * @param inputFields 当前规则的输入字段定义
     * @param outputFields 规则输出字段配置
     * @return 过滤后的输入字段列表
     */
    private List<RuleDefinitionInputField> removeOutputFields(List<RuleDefinitionInputField> inputFields,
            List<RuleDefinitionOutputField> outputFields) {
        if (inputFields == null || inputFields.isEmpty() || outputFields == null || outputFields.isEmpty()) {
            return inputFields;
        }
        Set<String> outputNames = new HashSet<>();
        for (RuleDefinitionOutputField output : outputFields) {
            String scriptName = trimToNull(output.getScriptName());
            if (scriptName != null) {
                outputNames.add(scriptName.toLowerCase());
            }
        }
        if (outputNames.isEmpty()) {
            return inputFields;
        }
        List<RuleDefinitionInputField> result = new ArrayList<>();
        for (RuleDefinitionInputField input : inputFields) {
            String scriptName = trimToNull(input.getScriptName());
            if (scriptName == null || !outputNames.contains(scriptName.toLowerCase())) {
                result.add(input);
            }
        }
        return result;
    }

    /**
     * 识别字段来源并递归展开模型、计算或外部依赖，用访问集合阻止重复遍历。
     *
     * @param field 当前处理的字段定义
     * @param varMetaMap 已加载的变量元数据索引
     * @param seen 记录已处理标识的去重集合
     * @param visited 已处理的节点集合，用于避免重复遍历
     * @param result 接收本次递归展开的输入字段
     */
    private void expandFieldRecursive(RuleDefinitionInputField field,
            Map<String, Map<String, Object>> varMetaMap,
            Set<String> seen, Set<String> visited,
            List<RuleDefinitionInputField> result) {
        String scriptName = trimToNull(field.getScriptName());
        String refType = normalizeRefType(field.getRefType());
        Map<String, Object> meta = scriptName != null ? varMetaMap.get(scriptName.toLowerCase()) : null;
        if (meta == null) {
            meta = findMetaById(field.getVarId(), field.getRefType(), varMetaMap);
            if (meta != null) {
                String metaScriptName = trimToNull((String) meta.get("scriptName"));
                if (metaScriptName != null) {
                    field.setScriptName(metaScriptName);
                    scriptName = metaScriptName;
                }
                String metaType = trimToNull((String) meta.get("varType"));
                if (metaType != null && ("STRING".equals(field.getFieldType()) || field.getFieldType() == null)) {
                    field.setFieldType(metaType);
                }
            }
        }
        String varSource = meta != null ? (String) meta.get("varSource") : null;
        applySampleValuesFromMeta(field, meta);

        if ("CONSTANT".equals(refType) || "CONSTANT".equals(varSource) || "ENGINE".equals(varSource)) {
            return;
        }

        if ("DATA_OBJECT".equals(refType) && meta != null
                && !"STRUCTURE".equals(meta.get("referenceMode"))
                && meta.get("refVariableId") instanceof Long) {
            Map<String, Object> referencedMeta = findMetaById(
                    (Long) meta.get("refVariableId"), "VARIABLE", varMetaMap);
            if (referencedMeta == null) {
                referencedMeta = findMetaById((Long) meta.get("refVariableId"), "CONSTANT", varMetaMap);
            }
            if (referencedMeta != null) {
                expandFieldRecursive(inputFieldFromMeta(referencedMeta),
                        varMetaMap, seen, visited, result);
                return;
            }
        }

        // 防环：同一 (refType:scriptName) 只展开一次，避免变量/模型相互引用导致死循环
        String visitKey = (refType != null ? refType : "NONE") + ":" + (scriptName != null ? scriptName.toLowerCase() : "null");
        boolean alreadyVisited = !visited.add(visitKey);
        if (alreadyVisited) {
            if ("DERIVED".equals(varSource)) throw new IllegalArgumentException("衍生变量依赖存在循环: " + scriptName);
            addInputFieldIfAbsent(result, seen, field);
            return;
        }

        if ("DERIVED".equals(varSource)) {
            JSONObject config = parseObject((String) meta.get("sourceConfig"));
            com.hengshucredit.rule.server.derived.DerivedVariableConfig.validate(config);
            for (JSONObject operand : com.hengshucredit.rule.server.derived.DerivedVariableConfig.currentInputs(config)) {
                for (OperandDependencyCollector.Reference reference : OperandDependencyCollector.collectReferences(operand)) {
                    if ("FUNCTION".equals(reference.getRefType())) continue;
                    Map<String, Object> dependency = findMetaById(reference.getRefId(), reference.getRefType(), varMetaMap);
                    if (dependency == null) throw new IllegalArgumentException("衍生上游字段不可用: " + reference.getRefType() + ":" + reference.getRefId());
                    expandFieldRecursive(inputFieldFromMeta(dependency), varMetaMap, seen, visited, result);
                }
            }
            visited.remove(visitKey);
            return;
        }

        // 名单查询变量展开为查询依赖；仅无法解析依赖时保留源字段
        if ("VARIABLE".equals(refType) && "LIST".equals(varSource)) {
            List<RuleDefinitionInputField> listDependencies =
                    buildListDependencyFields(field, varMetaMap);
            for (RuleDefinitionInputField listDependency : listDependencies) {
                enrichFieldFromMeta(listDependency, varMetaMap);
                expandFieldRecursive(listDependency, varMetaMap, seen, visited, result);
            }
            if (listDependencies.isEmpty()) {
                addInputFieldIfAbsent(result, seen, field);
            }
            visited.remove(visitKey);
            return;
        }

        // 仅当未展开过且携带 varId 时递归穿透（visited 仅防止重复展开，不阻止叶子落库）
        if (field.getVarId() != null && ("MODEL".equals(refType) || "MODEL_OUTPUT".equals(refType))) {
            expandModelOrOutputFields(field, meta, varMetaMap, seen, visited, result);
            visited.remove(visitKey);
            return;
        }
        if ("DB".equals(varSource) || "API".equals(varSource) || "COMPUTED".equals(varSource)) {
            expandSourceVariableFields(field, meta, varMetaMap, seen, visited, result);
            visited.remove(visitKey);
            return;
        }

        // 叶子字段（INPUT / CONSTANT / DATA_OBJECT / 未知引用 / 无法解析的依赖）：保留
        addInputFieldIfAbsent(result, seen, field);
        visited.remove(visitKey);
    }

    /**
     * 将已核实的资源元数据投影为规则输入，保留引用身份和样本信息。
     *
     * @param meta 引用资源的字段元数据
     * @return 可参与后续展开的输入定义
     */
    private RuleDefinitionInputField inputFieldFromMeta(Map<String, Object> meta) {
        RuleDefinitionInputField field = new RuleDefinitionInputField();
        field.setVarId((Long) meta.get("id"));
        field.setRefType(normalizeRefType((String) meta.get("refType")));
        field.setFieldName(firstNonBlank(
                (String) meta.get("varCode"), (String) meta.get("scriptName")));
        field.setFieldLabel(firstNonBlank(
                (String) meta.get("varLabel"), field.getFieldName()));
        field.setScriptName((String) meta.get("scriptName"));
        field.setFieldType(firstNonBlank((String) meta.get("varType"), "STRING"));
        field.setDefaultValue((String) meta.get("defaultValue"));
        field.setExampleValue((String) meta.get("exampleValue"));
        field.setStatus(1);
        field.setCreateTime(LocalDateTime.now());
        return field;
    }

    /**
     * 由模型或模型输出主键定位所属模型，逐个展开其输入依赖并追加到目标列表。
     *
     * @param field 当前处理的字段定义
     * @param meta 引用资源的字段元数据
     * @param varMetaMap 已加载的变量元数据索引
     * @param seen 记录已处理标识的去重集合
     * @param visited 已处理的节点集合，用于避免重复遍历
     * @param result 接收本次递归展开的输入字段
     */
    private void expandModelOrOutputFields(RuleDefinitionInputField field, Map<String, Object> meta,
            Map<String, Map<String, Object>> varMetaMap, Set<String> seen, Set<String> visited,
            List<RuleDefinitionInputField> result) {
        if (field.getVarId() == null) {
            addInputFieldIfAbsent(result, seen, field);
            return;
        }
        Long modelId = resolveModelId(field, meta);
        if (modelId == null) {
            addInputFieldIfAbsent(result, seen, field);
            return;
        }
        List<RuleModelInputField> modelFields = loadModelInputFields(modelId);
        if (modelFields == null || modelFields.isEmpty()) {
            addInputFieldIfAbsent(result, seen, field);
            return;
        }
        int before = result.size();
        boolean hasOperandBinding = false;
        boolean hasResolvedDependency = false;
        for (RuleModelInputField modelField : modelFields) {
            if (trimToNull(modelField.getSourceOperand()) != null || trimToNull(modelField.getDefaultOperand()) != null) {
                hasOperandBinding = true;
            }
            List<RuleDefinitionInputField> expandedFields = copyModelInputFields(modelField);
            if (!expandedFields.isEmpty()) {
                hasResolvedDependency = true;
            }
            for (RuleDefinitionInputField expanded : expandedFields) {
                enrichFieldFromMeta(expanded, varMetaMap);
                expandFieldRecursive(expanded, varMetaMap, seen, visited, result);
            }
        }
        if (result.size() == before && !hasOperandBinding && !hasResolvedDependency) {
            addInputFieldIfAbsent(result, seen, field);
        }
    }

    /**
     * 加载模型的输入字段，独立入口允许冻结快照解析器替换数据库读取。
     *
     * @param modelId 模型主键
     * @return 当前模型的输入字段列表
     */
    protected List<RuleModelInputField> loadModelInputFields(Long modelId) {
        if (modelInputFieldMapper == null || modelId == null) {
            return java.util.Collections.emptyList();
        }
        return modelInputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleModelInputField>()
                        .eq(RuleModelInputField::getModelId, modelId)
                        .and(w -> w.isNull(RuleModelInputField::getStatus).or().eq(RuleModelInputField::getStatus, 1))
                        .orderByAsc(RuleModelInputField::getSortOrder)
                        .orderByAsc(RuleModelInputField::getId));
    }

    /**
     * MODEL 直接使用模型主键，MODEL_OUTPUT 由输出元数据或输出字段记录回查模型。
     *
     * @param field 当前处理的字段定义
     * @param meta 引用资源的字段元数据
     * @return 所属模型主键，不属于模型引用或未找到时为空
     */
    private Long resolveModelId(RuleDefinitionInputField field, Map<String, Object> meta) {
        String refType = normalizeRefType(field.getRefType());
        if ("MODEL".equals(refType)) {
            return field.getVarId();
        }
        if ("MODEL_OUTPUT".equals(refType)) {
            if (meta != null && meta.get("modelId") instanceof Long) {
                return (Long) meta.get("modelId");
            }
            if (modelOutputFieldMapper != null) {
                RuleModelOutputField mof = modelOutputFieldMapper.selectById(field.getVarId());
                if (mof != null) {
                    return mof.getModelId();
                }
            }
        }
        return null;
    }

    /**
     * 根据变量来源配置补齐调用上游所需的字段，递归解析各层引用并去重。
     *
     * @param field 当前处理的字段定义
     * @param meta 引用资源的字段元数据
     * @param varMetaMap 已加载的变量元数据索引
     * @param seen 记录已处理标识的去重集合
     * @param visited 已处理的节点集合，用于避免重复遍历
     * @param result 接收本次递归展开的输入字段
     */
    private void expandSourceVariableFields(RuleDefinitionInputField field, Map<String, Object> meta,
            Map<String, Map<String, Object>> varMetaMap, Set<String> seen, Set<String> visited,
            List<RuleDefinitionInputField> result) {
        if (meta == null) {
            addInputFieldIfAbsent(result, seen, field);
            return;
        }
        String varSource = (String) meta.get("varSource");
        String sourceConfig = (String) meta.get("sourceConfig");
        if (varSource == null) {
            addInputFieldIfAbsent(result, seen, field);
            return;
        }
        Set<String> depNames = new LinkedHashSet<>();
        if ("COMPUTED".equals(varSource)) {
            String expr = null;
            if (sourceConfig != null) {
                JSONObject obj = parseObject(sourceConfig);
                expr = firstNonBlank(obj.getString("expression"), obj.getString("computeExpression"), obj.getString("script"));
            }
            if (expr == null) {
                expr = sourceConfig;
            }
            if (expr != null) {
                depNames.addAll(collectExpressionIdentifiers(expr));
            }
        } else if (variableSourceResolver != null) {
            RuleVariable variable = new RuleVariable();
            variable.setId(field.getVarId());
            if (meta.get("projectId") instanceof Number projectId) {
                variable.setProjectId(projectId.longValue());
            }
            if (meta.get("scope") != null) {
                variable.setScope(String.valueOf(meta.get("scope")));
            }
            variable.setScriptName(trimToNull(field.getScriptName()));
            variable.setVarSource(varSource);
            variable.setSourceConfig(sourceConfig);
            depNames.addAll(variableSourceResolver.collectVariableDependencies(variable));
        }
        int before = result.size();
        for (String depName : depNames) {
            RuleDefinitionInputField depField = new RuleDefinitionInputField();
            depField.setScriptName(depName);
            depField.setFieldName(depName);
            depField.setFieldLabel(depName);
            depField.setFieldType(inferFieldType(depName));
            depField.setStatus(1);
            depField.setCreateTime(LocalDateTime.now());
            Map<String, Object> depMeta = findFieldMeta(depField, varMetaMap);
            if (depField.getRefType() == null && depMeta != null && depMeta.get("refType") != null) {
                depField.setRefType(normalizeRefType(String.valueOf(depMeta.get("refType"))));
            }
            if (depField.getRefType() == null && depMeta != null && depMeta.get("varSource") != null) {
                depField.setRefType("VARIABLE");
            }
            if (depField.getVarId() == null && depMeta != null
                    && depMeta.get("id") instanceof Number id) {
                depField.setVarId(id.longValue());
            }
            if (depMeta != null && depMeta.get("varType") != null) {
                depField.setFieldType(String.valueOf(depMeta.get("varType")));
            }
            enrichFieldFromMeta(depField, varMetaMap);
            String depScriptName = trimToNull(depField.getScriptName());
            String depRefType = normalizeRefType(depField.getRefType());
            String depVisitKey = (depRefType != null ? depRefType : "NONE") + ":"
                    + (depScriptName != null ? depScriptName.toLowerCase() : "null");
            if (visited.contains(depVisitKey)) {
                addInputFieldIfAbsent(result, seen, field);
            }
            expandFieldRecursive(depField, varMetaMap, seen, visited, result);
        }
        if ("COMPUTED".equals(varSource) && result.size() == before) {
            addInputFieldIfAbsent(result, seen, field);
        }
    }

    /**
     * 将变量默认值、示例和有效值等取值提示补充到输入定义。
     *
     * @param field 当前处理的字段定义
     * @param meta 引用资源的字段元数据
     */
    private void applySampleValuesFromMeta(RuleDefinitionInputField field, Map<String, Object> meta) {
        if (field == null || meta == null) {
            return;
        }
        if ((field.getDefaultValue() == null || field.getDefaultValue().isEmpty()) && meta.get("defaultValue") instanceof String) {
            field.setDefaultValue((String) meta.get("defaultValue"));
        }
        if ((field.getExampleValue() == null || field.getExampleValue().isEmpty()) && meta.get("exampleValue") instanceof String) {
            field.setExampleValue((String) meta.get("exampleValue"));
        }
    }

    /**
     * 从名单查询配置中提取所有显式依赖，供准备测试参数和执行输入。
     *
     * @param field 当前处理的字段定义
     * @param varMetaMap 已加载的变量元数据索引
     * @return 该名单匹配需要的上游字段列表
     */
    private List<RuleDefinitionInputField> buildListDependencyFields(
            RuleDefinitionInputField field,
            Map<String, Map<String, Object>> varMetaMap) {
        Map<String, Object> meta = findFieldMeta(field, varMetaMap);
        if (meta == null || !"LIST".equals(meta.get("varSource"))) {
            return Collections.emptyList();
        }
        JSONObject config = parseObject((String) meta.get("sourceConfig"));
        JSONArray operands = config.getJSONArray("queryOperands");
        List<RuleDefinitionInputField> dependencies = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (operands != null) {
            for (int i = 0; i < operands.size(); i++) {
                JSONObject operand = operands.getJSONObject(i);
                if (operand == null) continue;
                for (JSONObject reference
                        : OperandValueResolver.collectReferences(
                                operand.toJSONString())) {
                    String refType = normalizeRefType(
                            reference.getString("refType"));
                    if ("CONSTANT".equals(refType)) continue;
                    String path = firstNonBlank(
                            reference.getString("value"),
                            reference.getString("code"));
                    if (path == null || !seen.add(path.toLowerCase())) continue;
                    RuleDefinitionInputField dependency =
                            new RuleDefinitionInputField();
                    dependency.setFieldName(path);
                    dependency.setFieldLabel(firstNonBlank(
                            reference.getString("label"), path));
                    dependency.setScriptName(path);
                    dependency.setFieldType(firstNonBlank(
                            reference.getString("valueType"), "STRING"));
                    dependency.setVarId(reference.getLong("refId"));
                    dependency.setRefType(refType);
                    dependency.setStatus(1);
                    dependency.setCreateTime(LocalDateTime.now());
                    dependencies.add(dependency);
                }
            }
        }
        if (!dependencies.isEmpty()) {
            return dependencies;
        }
        RuleDefinitionInputField legacy =
                buildListDependencyField(field, varMetaMap);
        return legacy == null
                ? Collections.emptyList()
                : Collections.singletonList(legacy);
    }

    /**
     * 兼容单一名单取值字段的配置，按引用信息定位依赖。
     *
     * @param field 当前处理的字段定义
     * @param varMetaMap 已加载的变量元数据索引
     * @return 对应的输入字段，未配置可用引用时为空
     */
    private RuleDefinitionInputField buildListDependencyField(RuleDefinitionInputField field,
            Map<String, Map<String, Object>> varMetaMap) {
        Map<String, Object> meta = findFieldMeta(field, varMetaMap);
        if (meta == null || !"LIST".equals(meta.get("varSource"))) {
            return null;
        }
        JSONObject config = parseObject((String) meta.get("sourceConfig"));
        String queryField = firstNonBlank(config.getString("queryField"), config.getString("queryPath"), config.getString("field"));
        if (queryField == null) {
            return null;
        }
        if (queryField.startsWith("$.")) {
            queryField = queryField.substring(2);
        }
        RuleDefinitionInputField dependency = new RuleDefinitionInputField();
        dependency.setFieldName(firstNonBlank(config.getString("queryFieldName"), leafName(queryField), queryField));
        dependency.setFieldLabel(firstNonBlank(config.getString("queryFieldLabel"), dependency.getFieldName()));
        dependency.setScriptName(queryField);
        dependency.setFieldType(firstNonBlank(config.getString("queryFieldType"), "STRING"));
        dependency.setVarId(config.getLong("queryVarId"));
        dependency.setRefType(normalizeRefType(config.getString("queryRefType")));
        dependency.setStatus(1);
        dependency.setCreateTime(LocalDateTime.now());
        return dependency;
    }

    /**
     * 从现有字段的引用主键和类型查找原始元数据。
     *
     * @param field 当前处理的字段定义
     * @param varMetaMap 已加载的变量元数据索引
     * @return 对应资源的元数据，无法确认时为空
     */
    private Map<String, Object> findFieldMeta(RuleDefinitionInputField field, Map<String, Map<String, Object>> varMetaMap) {
        String scriptName = trimToNull(field.getScriptName());
        if (scriptName != null) {
            Map<String, Object> meta = varMetaMap.get(scriptName.toLowerCase());
            if (meta != null) {
                return meta;
            }
        }
        String fieldName = trimToNull(field.getFieldName());
        return fieldName != null ? varMetaMap.get(fieldName.toLowerCase()) : null;
    }

    /**
     * 尝试解析可选的来源或模型配置。
     *
     * @param json 配置原文
     * @return 可读取的 JSON 对象，内容为空或解析失败时按缺省处理
     */
    private JSONObject parseObject(String json) {
        if (json == null || json.trim().isEmpty()) {
            return new JSONObject();
        }
        try {
            return JSON.parseObject(json);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /**
     * 把单个模型特征映射为规则侧输入字段，保留取值约束。
     *
     * @param modelField 模型输入特征配置
     * @return 匹配该特征的规则输入定义
     */
    private RuleDefinitionInputField copyModelInputField(RuleModelInputField modelField) {
        RuleDefinitionInputField field = new RuleDefinitionInputField();
        String scriptName = firstNonBlank(modelField.getScriptName(), modelField.getFieldName());
        String displayName = firstNonBlank(modelField.getFieldName(), leafName(scriptName));
        field.setVarId(modelField.getVarId());
        field.setRefType(normalizeRefType(modelField.getRefType()));
        field.setFieldName(displayName);
        field.setFieldLabel(firstNonBlank(modelField.getFieldLabel(), displayName, scriptName));
        field.setScriptName(scriptName);
        field.setFieldType(firstNonBlank(modelField.getFieldType(), "STRING"));
        field.setDefaultValue(modelField.getDefaultValue());
        field.setValidValues(modelField.getValidValues());
        field.setTransformType(modelField.getTransformType());
        field.setTransformParams(modelField.getTransformParams());
        field.setStatus(1);
        field.setCreateTime(LocalDateTime.now());
        return field;
    }

    /**
     * 提取模型特征来源和默认表达式涉及的多个上游输入。
     *
     * @param modelField 含来源和默认操作数的模型特征
     * @return 实际需要解析的规则字段列表
     */
    private List<RuleDefinitionInputField> copyModelInputFields(RuleModelInputField modelField) {
        List<JSONObject> operands = new ArrayList<>();
        collectReferenceOperands(parseObject(modelField.getSourceOperand()), operands);
        collectReferenceOperands(parseObject(modelField.getDefaultOperand()), operands);
        if (operands.isEmpty()) {
            if (trimToNull(modelField.getSourceOperand()) != null || trimToNull(modelField.getDefaultOperand()) != null) {
                return Collections.emptyList();
            }
            return Collections.singletonList(copyModelInputField(modelField));
        }
        List<RuleDefinitionInputField> fields = new ArrayList<>();
        for (JSONObject operand : operands) {
            RuleDefinitionInputField field = new RuleDefinitionInputField();
            String scriptName = firstNonBlank(operand.getString("code"), operand.getString("value"));
            field.setVarId(operand.getLong("refId"));
            field.setRefType(normalizeRefType(operand.getString("refType")));
            field.setFieldName(leafName(scriptName));
            field.setFieldLabel(firstNonBlank(operand.getString("label"), field.getFieldName(), scriptName));
            field.setScriptName(scriptName);
            field.setFieldType(firstNonBlank(operand.getString("valueType"), modelField.getFieldType(), "STRING"));
            field.setDefaultValue(modelField.getDefaultValue());
            field.setValidValues(modelField.getValidValues());
            field.setTransformType(modelField.getTransformType());
            field.setTransformParams(modelField.getTransformParams());
            field.setStatus(1);
            field.setCreateTime(LocalDateTime.now());
            fields.add(field);
        }
        return fields;
    }

    /**
     * 递归检查操作数本身及其子项，把字段引用追加到收集结果。
     *
     * @param operand 需要解析的结构化操作数
     * @param result 接收显式引用操作数的列表
     */
    private void collectReferenceOperands(JSONObject operand, List<JSONObject> result) {
        if (operand == null) return;
        String kind = operand.getString("kind");
        if ("PATH".equals(kind) || "REFERENCE".equals(kind)) {
            result.add(operand);
            return;
        }
        if ("FUNCTION".equals(kind)) collectReferenceOperands(operand.getJSONArray("args"), result);
        else if ("OPERATION".equals(kind)) collectOperationTerms(operand.getJSONArray("terms"), result);
        else if ("ARRAY".equals(kind)) collectReferenceOperands(operand.getJSONArray("items"), result);
        else if ("ACCESS".equals(kind)) {
            collectReferenceOperands(operand.getJSONObject("target"), result);
            collectReferenceOperands(operand.getJSONObject("accessor"), result);
        } else if ("CAST".equals(kind)) collectReferenceOperands(operand.getJSONObject("operand"), result);
    }

    /**
     * 按顺序处理一组嵌套操作数，将引用汇入同一集合。
     *
     * @param operands 函数参数或运算子项
     * @param result 接收显式引用操作数的列表
     */
    private void collectReferenceOperands(JSONArray operands, List<JSONObject> result) {
        if (operands == null) return;
        for (int i = 0; i < operands.size(); i++) {
            collectReferenceOperands(operands.getJSONObject(i), result);
        }
    }

    /**
     * 展开运算项并收集其中使用的受管字段引用。
     *
     * @param terms 表达式的运算项数组
     * @param result 接收引用操作数的列表
     */
    private void collectOperationTerms(JSONArray terms, List<JSONObject> result) {
        if (terms == null) return;
        for (int i = 0; i < terms.size(); i++) {
            JSONObject term = terms.getJSONObject(i);
            collectReferenceOperands(term == null ? null : term.getJSONObject("operand"), result);
        }
    }

    /**
     * 在目标集合尚未包含同一字段时追加，维护已收录标识集合。
     *
     * @param fields 本次处理的字段集合
     * @param seen 记录已处理标识的去重集合
     * @param field 当前处理的字段定义
     */
    private void addInputFieldIfAbsent(List<RuleDefinitionInputField> fields, Set<String> seen, RuleDefinitionInputField field) {
        String normalized = inputFieldKey(field);
        if ("NAME:".equals(normalized)) return;
        if (seen.add(normalized)) {
            fields.add(field);
            return;
        }
        for (RuleDefinitionInputField existing : fields) {
            if (normalized.equals(inputFieldKey(existing))) {
                mergeInputValidation(existing, field);
                break;
            }
        }
    }

    /**
     * 显式外数动作和结果引用复用接口变量的来源展开，外数结果本身不作为外部输入。
     *
     * @param modelJson 待解析的规则模型 JSON 原文
     * @param projectId 当前业务所属项目主键
     * @param metadata 本次已核实的字段元数据索引
     * @return 调用接口前需要准备的上游字段
     */
    List<RuleDefinitionInputField> resolveDirectApiInputFields(String modelJson, Long projectId,
                                                             Map<String, Map<String, Object>> metadata) {
        List<RuleDefinitionInputField> result = new ArrayList<>();
        Set<Long> apiIds = new LinkedHashSet<>();
        Set<String> seen = new LinkedHashSet<>();
        for (var reference : OperandDependencyCollector.collectReferences(parseObject(modelJson))) {
            if (!"EXTERNAL_API".equals(reference.getRefType()) || reference.getRefId() == null || !apiIds.add(reference.getRefId())) continue;
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("projectId", projectId); source.put("varSource", "API");
            source.put("sourceConfig", JSON.toJSONString(Map.of("apiConfigId", reference.getRefId())));
            expandSourceVariableFields(new RuleDefinitionInputField(), source, metadata, seen, new LinkedHashSet<>(), result);
        }
        return result;
    }

    /**
     * 继承子规则字段校验设置，当前规则显式覆盖时保留其选择，包括明确清空的配置。
     *
     * @param outer 当前规则的输入配置
     * @param inherited 子规则提供的已有校验配置
     */
    private void mergeInputValidation(RuleDefinitionInputField outer, RuleDefinitionInputField inherited) {
        if (outer == null || inherited == null || Integer.valueOf(1).equals(outer.getValidationOverride())) {
            return;
        }
        String inheritedRules = normalizeValidationRuleIds(inherited.getValidationRuleIds());
        if (!"[]".equals(inheritedRules)) {
            outer.setValidationRuleIds(inheritedRules);
        } else if (outer.getValidationRuleIds() == null) {
            outer.setValidationRuleIds("[]");
        }
        outer.setValidationOverride(0);
    }

    /**
     * 读取已保存输入并建立定位索引，供字段刷新时沿用校验与取值设置。
     *
     * @param definitionId 规则定义主键
     * @return 按字段身份排列的现有输入映射
     */
    private Map<String, RuleDefinitionInputField> getExistingInputFieldMap(Long definitionId) {
        Map<String, RuleDefinitionInputField> result = new HashMap<>();
        List<RuleDefinitionInputField> fields = inputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleDefinitionInputField>()
                        .eq(RuleDefinitionInputField::getDefinitionId, definitionId));
        for (RuleDefinitionInputField field : fields == null
                ? Collections.<RuleDefinitionInputField>emptyList() : fields) {
            result.put(inputFieldKey(field), field);
        }
        return result;
    }

    /**
     * 按字段身份合入历史版本输入，同一引用出现路径或类型差异时拒绝合并。
     *
     * @param inputs 接收历史字段的输入集合
     * @param historical 来自历史版本的输入记录
     */
    private void mergeVersionInputs(List<RuleDefinitionInputField> inputs, List<RuleDefinitionInputField> historical) {
        if (historical.isEmpty()) return;
        Map<String, RuleDefinitionInputField> byId = new LinkedHashMap<>();
        for (var input : inputs) byId.put(inputFieldKey(input), input);
        for (var input : historical) {
            var previous = byId.putIfAbsent(inputFieldKey(input), input);
            if (previous == null) inputs.add(input);
            else if (!java.util.Objects.equals(input.getScriptName(), previous.getScriptName())
                    || !java.util.Objects.equals(input.getFieldType(), previous.getFieldType())) {
                throw new IllegalArgumentException("同一输入引用的历史路径或类型与当前规则冲突：" + input.getScriptName());
            }
        }
    }

    /**
     * 为输入字段选择去重键，有引用身份时优先按类型和主键区分。
     *
     * @param field 当前处理的字段定义
     * @return 稳定引用键或无绑定字段的名称键
     */
    private String inputFieldKey(RuleDefinitionInputField field) {
        String refType = normalizeRefType(field.getRefType());
        if (refType != null && field.getVarId() != null) {
            return refType + ":" + field.getVarId();
        }
        String name = firstNonBlank(field.getScriptName(), field.getFieldName());
        return "NAME:" + (name == null ? "" : name.toLowerCase());
    }

    /**
     * 解析并按原顺序去重校验规则主键，兼容历史空值和损坏配置。
     *
     * @param json 字段的校验规则主键数组
     * @return 可直接写入的 JSON 数组文本，无有效结果时为空数组
     */
    private String normalizeValidationRuleIds(String json) {
        if (json == null || json.trim().isEmpty()) return "[]";
        try {
            return JSON.toJSONString(ValidationBindings.read(json));
        } catch (RuntimeException ignored) {
            return "[]";
        }
    }

    /**
     * 从规则模型建立显式资源引用索引，供字段还原其绑定身份。
     *
     * @param modelJson 待解析的规则模型 JSON 原文
     * @return 模型中已保存的主键及引用类型
     */
    private Map<String, FieldRef> collectExplicitRefs(String modelJson) {
        Map<String, FieldRef> refs = new HashMap<>();
        try {
            Object root = JSON.parse(modelJson);
            collectExplicitRefsRecursive(root, refs);
        } catch (Exception ignored) {
            // 字段提取后续会走原有解析异常路径，这里只作为引用信息补充。
        }
        return refs;
    }

    /**
     * 遍历对象和数组，收集设计器保存的显式引用与脚本变量映射。
     *
     * @param node 待检查的模型节点
     * @param refs 记录模型显式引用的索引
     */
    private void collectExplicitRefsRecursive(Object node, Map<String, FieldRef> refs) {
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            Long refId = obj.containsKey("_varId") ? obj.getLong("_varId") : null;
            if (refId == null && obj.containsKey("varId")) {
                refId = obj.getLong("varId");
            }
            if (refId == null && obj.containsKey("refId")) {
                refId = obj.getLong("refId");
            }
            String refType = normalizeRefType(obj.getString("_refType"));
            if (refType == null) {
                refType = normalizeRefType(obj.getString("refType"));
            }
            if (refId != null) {
                addExplicitRef(refs, obj.getString("varCode"), refId, refType);
                addExplicitRef(refs, obj.getString("refCode"), refId, refType);
                addExplicitRef(refs, obj.getString("code"), refId, refType);
                addExplicitRef(refs, obj.getString("value"), refId, refType);
                addExplicitRef(refs, obj.getString("condVar"), refId, refType);
                addExplicitRef(refs, obj.getString("target"), refId, refType);
                addExplicitRef(refs, obj.getString("matchVar"), refId, refType);
                addExplicitRef(refs, obj.getString("itemVar"), refId, refType);
                addExplicitRef(refs, obj.getString("checkVar"), refId, refType);
                addExplicitRef(refs, obj.getString("resultVar"), refId, refType);
            }
            addExplicitFieldRef(refs, obj, "target", "_targetVarId", "_targetRefType");
            addExplicitFieldRef(refs, obj, "condVar", "_condVarId", "_condVarRefType");
            addExplicitFieldRef(refs, obj, "matchVar", "_matchVarId", "_matchVarRefType");
            addExplicitFieldRef(refs, obj, "checkVar", "_checkVarId", "_checkVarRefType");
            addExplicitFieldRef(refs, obj, "value", "_rightVarId", "_rightRefType");
            for (Object value : obj.values()) {
                collectExplicitRefsRecursive(value, refs);
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (Object value : arr) {
                collectExplicitRefsRecursive(value, refs);
            }
        }
    }

    /**
     * 从指定属性组提取模型节点中的编码、主键和引用类型并登记。
     *
     * @param refs 记录模型显式引用的索引
     * @param obj 正在遍历的模型对象
     * @param codeField 保存字段名的属性
     * @param idField 保存引用主键的属性
     * @param refTypeField 保存引用类型的属性
     */
    private void addExplicitFieldRef(Map<String, FieldRef> refs, JSONObject obj, String codeField,
                                     String idField, String refTypeField) {
        Long refId = obj.containsKey(idField) ? obj.getLong(idField) : null;
        if (refId == null) return;
        addExplicitRef(refs, obj.getString(codeField), refId, normalizeRefType(obj.getString(refTypeField)));
    }

    /**
     * 将字段文本与模型明确提供的引用主键及类型一起登记，供当前模型解析使用。
     *
     * @param refs 记录模型显式引用的索引
     * @param code 模型节点保存的字段标识文本
     * @param refId 按引用类型解释的业务资源主键
     * @param refType 必须与引用主键配对的资源类型
     */
    private void addExplicitRef(Map<String, FieldRef> refs, String code, Long refId, String refType) {
        String key = trimToNull(code);
        if (key != null && refId != null) {
            refs.put(key, new FieldRef(refId, refType));
            refs.put(key.toLowerCase(), new FieldRef(refId, refType));
        }
    }

    /**
     * 把模型中已保存的显式引用还原到输入字段，保留实际资源类型。
     *
     * @param field 当前处理的字段定义
     * @param explicitRefMap 模型中显式保存的字段引用索引
     */
    private void applyExplicitRef(RuleDefinitionInputField field, Map<String, FieldRef> explicitRefMap) {
        FieldRef ref = findExplicitRef(field, explicitRefMap);
        if (ref == null) {
            ref = findRootVariableExplicitRef(field, explicitRefMap);
        }
        if (ref != null) {
            field.setVarId(ref.refId);
            field.setRefType(ref.refType);
        }
    }

    /**
     * 对嵌套访问路径查找模型中显式登记的根变量身份。
     *
     * @param field 当前处理的字段定义
     * @param explicitRefMap 模型中显式保存的字段引用索引
     * @return 存在明确绑定时返回根引用，未定位时为空
     */
    private FieldRef findRootVariableExplicitRef(RuleDefinitionInputField field,
                                                  Map<String, FieldRef> explicitRefMap) {
        String path = trimToNull(field.getScriptName());
        if (path == null) {
            path = trimToNull(field.getFieldName());
        }
        while (path != null) {
            int separator = path.lastIndexOf('.');
            if (separator <= 0) {
                return null;
            }
            path = path.substring(0, separator);
            FieldRef ref = explicitRefMap.get(path);
            if (ref == null) {
                ref = explicitRefMap.get(path.toLowerCase());
            }
            if (ref != null && "VARIABLE".equals(normalizeRefType(ref.refType))) {
                return ref;
            }
        }
        return null;
    }

    /**
     * 将结果字段在设计器中保存的引用类型和主键应用到输出。
     *
     * @param field 当前处理的字段定义
     * @param explicitRefMap 模型中显式保存的字段引用索引
     */
    private void applyExplicitRef(RuleDefinitionOutputField field, Map<String, FieldRef> explicitRefMap) {
        FieldRef ref = findExplicitRef(field, explicitRefMap);
        if (ref != null) {
            field.setVarId(ref.refId);
            field.setRefType(ref.refType);
        }
    }

    /**
     * 结合输入字段已有路径查找当前模型内的显式绑定。
     *
     * @param field 当前处理的字段定义
     * @param explicitRefMap 模型中显式保存的字段引用索引
     * @return 匹配的输入引用，缺失时为空
     */
    private FieldRef findExplicitRef(RuleDefinitionInputField field, Map<String, FieldRef> explicitRefMap) {
        FieldRef ref = explicitRefMap.get(field.getScriptName());
        if (ref == null && field.getScriptName() != null) {
            ref = explicitRefMap.get(field.getScriptName().toLowerCase());
        }
        if (ref == null) ref = explicitRefMap.get(field.getFieldName());
        if (ref == null && field.getFieldName() != null) {
            ref = explicitRefMap.get(field.getFieldName().toLowerCase());
        }
        return ref;
    }

    /**
     * 根据输出字段在模型中的出现位置查找显式绑定。
     *
     * @param field 当前处理的字段定义
     * @param explicitRefMap 模型中显式保存的字段引用索引
     * @return 匹配的输出引用，缺失时为空
     */
    private FieldRef findExplicitRef(RuleDefinitionOutputField field, Map<String, FieldRef> explicitRefMap) {
        FieldRef ref = explicitRefMap.get(field.getScriptName());
        if (ref == null && field.getScriptName() != null) {
            ref = explicitRefMap.get(field.getScriptName().toLowerCase());
        }
        if (ref == null) ref = explicitRefMap.get(field.getFieldName());
        if (ref == null && field.getFieldName() != null) {
            ref = explicitRefMap.get(field.getFieldName().toLowerCase());
        }
        return ref;
    }

    /**
     * 按决策模型类型选择对应的条件和动作读取方式，识别外部输入候选。
     *
     * @param modelJson 待解析的规则模型 JSON 原文
     * @param modelType 选择规则编译和字段分析方式的设计器类型
     * @return 当前模型直接分析出的输入字段
     */
    public List<RuleDefinitionInputField> extractInputFields(String modelJson, String modelType) {
        List<RuleDefinitionInputField> fields = new ArrayList<>();
        JSONObject model = JSON.parseObject(modelJson);
        if (model == null) return fields;

        Set<String> varCodes = new LinkedHashSet<>();
        String type = modelType != null ? modelType.toUpperCase() : "";

        switch (type) {
            case "TABLE":
                extractFromDecisionTable(model, varCodes);
                break;
            case "TREE":
            case "FLOW":
                extractFromGraphModel(model, varCodes, true);
                break;
            case "RULE_SET":
                extractFromRuleSet(model, varCodes, true);
                break;
            case "CROSS":
                extractFromCrossTable(model, varCodes);
                break;
            case "SCORE":
                extractFromScorecard(model, varCodes);
                break;
            case "CROSS_ADV":
                extractFromAdvancedCrossTable(model, varCodes);
                break;
            case "SCORE_ADV":
                extractFromAdvancedScorecard(model, varCodes);
                break;
            case "SCRIPT":
                return qlScriptFieldResolver.resolve(modelJson, null).getInputFields();
            default:
                extractAllVarCodes(model, varCodes);
        }

        int order = 0;
        for (String varCode : varCodes) {
            RuleDefinitionInputField field = new RuleDefinitionInputField();
            field.setFieldName(varCode);
            field.setScriptName(varCode);
            field.setFieldLabel(varCode);
            field.setFieldType(inferFieldType(varCode));
            field.setSortOrder(order++);
            field.setStatus(1);
            field.setCreateTime(LocalDateTime.now());
            fields.add(field);
        }

        return fields;
    }

    /**
     * 只收集规则模型中具有稳定引用的变量、模型或模型输出，普通脚本标识符不触发来源解析。
     *
     * @param modelJson 待解析的规则模型 JSON 原文
     * @param modelType 选择规则编译和字段分析方式的设计器类型
     * @return 可用于运行时直接取值的引用字段
     */
    public List<RuleDefinitionInputField> extractDirectModelInputFields(String modelJson, String modelType) {
        if ("SCRIPT".equalsIgnoreCase(modelType)) {
            if (qlScriptFieldResolver == null) {
                return Collections.emptyList();
            }
            List<RuleDefinitionInputField> result = new ArrayList<>();
            for (RuleDefinitionInputField field
                    : qlScriptFieldResolver.resolve(modelJson, null).getInputFields()) {
                String refType = normalizeRefType(field.getRefType());
                if ("VARIABLE".equals(refType) || "DATA_OBJECT".equals(refType) || "DATA_OBJECT_ROOT".equals(refType)
                        || "MODEL".equals(refType)
                        || "MODEL_OUTPUT".equals(refType)) {
                    result.add(field);
                }
            }
            return result;
        }
        List<RuleDefinitionInputField> result = new ArrayList<>();
        Map<String, FieldRef> explicitRefMap = collectExplicitRefs(modelJson);
        for (RuleDefinitionInputField field : extractInputFields(modelJson, modelType)) {
            applyExplicitRef(field, explicitRefMap);
            String refType = normalizeRefType(field.getRefType());
            if ("VARIABLE".equals(refType) || "DATA_OBJECT".equals(refType) || "DATA_OBJECT_ROOT".equals(refType)
                    || "MODEL".equals(refType) || "MODEL_OUTPUT".equals(refType)) {
                result.add(field);
            }
        }
        return result;
    }

    /**
     * 与编译器共用按主键定位的元数据，纠正展示路径过期的字段。
     *
     * @param modelJson 待解析的规则模型 JSON 原文
     * @param modelType 选择规则编译和字段分析方式的设计器类型
     * @param projectId 当前业务所属项目主键
     * @return 使用当前有效脚本路径的直接输入引用
     */
    public List<RuleDefinitionInputField> resolveDirectModelInputFields(
            String modelJson, String modelType, Long projectId) {
        List<RuleDefinitionInputField> fields = extractDirectModelInputFields(modelJson, modelType);
        if (ruleVariableMapper == null) return fields;
        Map<String, Map<String, Object>> metadata = buildVarMetaMap(projectId);
        for (RuleDefinitionInputField field : fields) {
            // 脚本语法中的访问路径不可重写；其引用在脚本解析阶段已校验。
            if (!"SCRIPT".equalsIgnoreCase(modelType)) {
                enrichFieldFromMeta(field, metadata);
            }
        }
        return fields;
    }

    /**
     * 只读取冻结模型和制品元信息，避免调用访问当前业务主表的脚本解析器。
     *
     * @param modelJson 待解析的规则模型 JSON 原文
     * @param modelType 选择规则编译和字段分析方式的设计器类型
     * @param snapshot 当前执行目标的冻结运行时快照
     * @return 当前制品自身确定的输入引用
     */
    public List<RuleDefinitionInputField> extractFrozenModelInputFields(
            String modelJson, String modelType,
            com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot) {
        List<RuleDefinitionInputField> fields = new ArrayList<>();
        if (modelJson == null || modelJson.isBlank()) return new ArrayList<>(snapshot.getInputFields());
        Map<String, FieldRef> references = collectExplicitRefs(modelJson);
        if ("SCRIPT".equalsIgnoreCase(modelType)) {
            for (String path : new QLScriptAnalyzer().analyze(parseObject(modelJson).getString("script")).getDirectInputs()) {
                RuleDefinitionInputField field = new RuleDefinitionInputField();
                field.setFieldName(path);
                field.setScriptName(path);
                applyExplicitRef(field, references);
                if (field.getVarId() != null) fields.add(field);
            }
        } else {
            // 可视化提取只读取 JSON，不查询实时资源。
            fields.addAll(extractDirectModelInputFields(modelJson, modelType));
        }
        Map<String, String> paths = new HashMap<>(snapshot.getReferencePaths());
        for (RuleVariable variable : snapshot.getVariables()) {
            paths.put(("CONSTANT".equals(variable.getVarSource()) ? "CONSTANT:" : "VARIABLE:")
                    + variable.getId(), firstNonBlank(variable.getScriptName(), variable.getVarCode()));
        }
        for (RuleDefinitionInputField field : fields) {
            String path = paths.get(field.getRefType() + ":" + field.getVarId());
            if (path != null && !"SCRIPT".equalsIgnoreCase(modelType)) field.setScriptName(path);
            for (RuleVariable variable : snapshot.getVariables()) {
                if ("VARIABLE".equals(field.getRefType()) && Objects.equals(variable.getId(), field.getVarId())) {
                    field.setFieldType(variable.getVarType());
                }
            }
            for (RuleDataObjectField dataField : snapshot.getDataObjectFields()) {
                if ("DATA_OBJECT".equals(field.getRefType()) && Objects.equals(dataField.getId(), field.getVarId())) {
                    field.setFieldType(dataField.getVarType());
                }
            }
        }
        return fields;
    }

    /**
     * 按设计器模型类型分析动作结果、赋值目标及脚本返回字段。
     *
     * @param modelJson 待解析的规则模型 JSON 原文
     * @param modelType 选择规则编译和字段分析方式的设计器类型
     * @return 可供规则输出映射的字段列表
     */
    public List<RuleDefinitionOutputField> extractOutputFields(String modelJson, String modelType) {
        return extractOutputFields(modelJson, modelType, new IdentityHashMap<>());
    }

    private List<RuleDefinitionOutputField> extractOutputFields(String modelJson, String modelType,
            Map<RuleDefinitionOutputField, JSONObject> subScores) {
        List<RuleDefinitionOutputField> fields = new ArrayList<>();
        JSONObject model = JSON.parseObject(modelJson);
        if (model == null) return fields;

        Set<String> varCodes = new LinkedHashSet<>();
        String type = modelType != null ? modelType.toUpperCase() : "";

        switch (type) {
            case "TABLE":
                extractOutputFromDecisionTable(model, varCodes);
                break;
            case "TREE":
            case "FLOW":
                extractFromGraphModel(model, varCodes, false);
                break;
            case "RULE_SET":
                extractFromRuleSet(model, varCodes, false);
                break;
            case "CROSS":
                extractOutputFromCrossTable(model, varCodes);
                break;
            case "SCORE":
                extractOutputFromScorecard(model, varCodes);
                break;
            case "CROSS_ADV":
                extractOutputFromAdvancedCrossTable(model, varCodes);
                break;
            case "SCORE_ADV":
                extractOutputFromAdvancedScorecard(model, varCodes);
                break;
            case "SCRIPT":
                return qlScriptFieldResolver.resolve(modelJson, null).getOutputFields();
            default:
                // 默认不提取输出字段
        }

        int order = 0;
        for (String varCode : varCodes) {
            RuleDefinitionOutputField field = new RuleDefinitionOutputField();
            field.setFieldName(varCode);
            field.setScriptName(varCode);
            field.setFieldLabel(varCode);
            field.setFieldType(inferFieldType(varCode));
            field.setSortOrder(order++);
            field.setStatus(1);
            field.setCreateTime(LocalDateTime.now());
            fields.add(field);
        }
        if ("RULE_SET".equals(type)) {
            applyRuleSetResultVarMetadata(model, fields);
        } else if ("SCORE".equals(type) || "SCORE_ADV".equals(type)) {
            applyResultVarMetadata(model.getJSONObject("resultVar"), fields);
            if (ScorecardLevelCompiler.isEnabled(model)) {
                applyResultVarMetadata(ScorecardLevelCompiler.getTarget(model), fields);
            }
            if ("SCORE_ADV".equals(type)) addSubScoreOutputs(model, fields, subScores);
        }

        return fields;
    }

    /**
     * 将规则集的结果变量配置补充到对应输出字段。
     *
     * @param model 解析后的设计器模型对象
     * @param fields 本次处理的字段集合
     */
    private void applyRuleSetResultVarMetadata(JSONObject model, List<RuleDefinitionOutputField> fields) {
        applyResultVarMetadata(model.getJSONObject("resultVar"), fields);
    }

    /**
     * 按明确选择的结果引用完善字段主键、类型和展示属性。
     *
     * @param resultVar 设计器保存的结果变量节点
     * @param fields 本次处理的字段集合
     */
    private void applyResultVarMetadata(JSONObject resultVar, List<RuleDefinitionOutputField> fields) {
        if (resultVar == null) return;
        JSONObject operand = resultVar.getJSONObject("operand");
        String code = firstNonBlank(operand != null ? operand.getString("code") : null,
                operand != null ? operand.getString("value") : null,
                resultVar.getString("varCode"));
        if (code == null) return;
        for (RuleDefinitionOutputField field : fields) {
            if (!code.equals(field.getScriptName())) continue;
            String fieldType = firstNonBlank(operand != null ? operand.getString("valueType") : null,
                    resultVar.getString("varType"));
            if (fieldType != null) field.setFieldType(fieldType);
            Long refId = operand != null && operand.getLong("refId") != null
                    ? operand.getLong("refId") : resultVar.getLong("_varId");
            String refType = firstNonBlank(operand != null ? operand.getString("refType") : null,
                    resultVar.getString("_refType"));
            field.setVarId(refId);
            field.setRefType(normalizeRefType(refType));
            String label = firstNonBlank(resultVar.getString("varLabel"),
                    operand != null ? operand.getString("label") : null);
            if (label != null) field.setFieldLabel(label);
            return;
        }
    }

    // ==================== 决策表 ====================

    /**
     * 从决策表条件列和决策表达式提取输入引用。
     *
     * @param model 解析后的设计器模型对象
     * @param inputVars 接收本模型用作输入的字段名
     */
    private void extractFromDecisionTable(JSONObject model, Set<String> inputVars) {
        // 从 conditions 提取输入变量
        JSONArray conditions = model.getJSONArray("conditions");
        if (conditions != null) {
            for (int i = 0; i < conditions.size(); i++) {
                JSONObject cond = conditions.getJSONObject(i);
                String varCode = getString(cond, "varCode");
                if (varCode != null && !varCode.isEmpty()) {
                    inputVars.add(varCode);
                }
                // 递归提取条件树中的变量
                collectVarCodesFromConditionTree(cond, inputVars);
            }
        }
        // 从 rules 的 conditionRoot 提取
        JSONArray rules = model.getJSONArray("rules");
        if (rules != null) {
            for (int i = 0; i < rules.size(); i++) {
                JSONObject rule = rules.getJSONObject(i);
                JSONObject condRoot = rule.getJSONObject("conditionRoot");
                if (condRoot != null) {
                    collectVarCodesFromConditionTree(condRoot, inputVars);
                }
                JSONArray ruleActions = rule.getJSONArray("actions");
                if (ruleActions != null) {
                    for (int j = 0; j < ruleActions.size(); j++) {
                        OperandDependencyCollector.collect(ruleActions.getJSONObject(j).getJSONObject("valueOperand"), inputVars);
                    }
                }
            }
        }
    }

    /**
     * 递归检查条件组和叶子操作数，把使用的变量名加入输入集合。
     *
     * @param node 待检查的模型节点
     * @param inputVars 接收本模型用作输入的字段名
     */
    private void collectVarCodesFromConditionTree(JSONObject node, Set<String> inputVars) {
        if (node == null) return;
        OperandDependencyCollector.collect(node.getJSONObject("leftOperand"), inputVars);
        OperandDependencyCollector.collect(node.getJSONObject("rightOperand"), inputVars);
        String varCode = getString(node, "varCode");
        if (varCode != null && !varCode.isEmpty()) {
            inputVars.add(varCode);
        }
        if ("VAR".equals(getString(node, "valueKind"))) {
            String rightVarCode = getString(node, "value");
            if (rightVarCode != null && !rightVarCode.isEmpty()) {
                inputVars.add(rightVarCode);
            }
        }
        // 处理子条件（AND/OR 组）
        JSONArray children = node.getJSONArray("children");
        if (children != null) {
            for (int i = 0; i < children.size(); i++) {
                JSONObject child = children.getJSONObject(i);
                collectVarCodesFromConditionTree(child, inputVars);
            }
        }
        // 处理左操作数
        JSONObject left = node.getJSONObject("left");
        if (left != null) {
            collectVarCodesFromConditionTree(left, inputVars);
        }
        // 处理右操作数（如果是变量引用）
        JSONObject right = node.getJSONObject("right");
        if (right != null) {
            collectVarCodesFromConditionTree(right, inputVars);
        }
    }

    /**
     * 汇集决策表动作列和结果赋值中的输出字段。
     *
     * @param model 解析后的设计器模型对象
     * @param outputVars 接收本模型实际写入的字段名
     */
    private void extractOutputFromDecisionTable(JSONObject model, Set<String> outputVars) {
        // 从 actions 提取输出变量（动作列的 varCode）
        JSONArray actions = model.getJSONArray("actions");
        if (actions != null) {
            for (int i = 0; i < actions.size(); i++) {
                JSONObject action = actions.getJSONObject(i);
                OperandDependencyCollector.collect(action.getJSONObject("targetOperand"), outputVars);
                String varCode = getString(action, "varCode");
                if (varCode != null && !varCode.isEmpty()) {
                    outputVars.add(varCode);
                }
            }
        }
        // 从 rules 的 actions 提取
        JSONArray rules = model.getJSONArray("rules");
        if (rules != null) {
            for (int i = 0; i < rules.size(); i++) {
                JSONObject rule = rules.getJSONObject(i);
                JSONArray ruleActions = rule.getJSONArray("actions");
                if (ruleActions != null) {
                    for (int j = 0; j < ruleActions.size(); j++) {
                        JSONObject action = ruleActions.getJSONObject(j);
                        OperandDependencyCollector.collect(action.getJSONObject("targetOperand"), outputVars);
                        String varCode = getString(action, "varCode");
                        if (varCode != null && !varCode.isEmpty()) {
                            outputVars.add(varCode);
                        }
                    }
                }
            }
        }
    }

    // ==================== 规则集 ====================

    /**
     * 逐层读取规则集中的条件与动作，按分析方向提取依赖或写入目标。
     *
     * @param model 解析后的设计器模型对象
     * @param varCodes 收集原始变量编码的集合
     * @param isInput 是否按输入字段处理
     */
    private void extractFromRuleSet(JSONObject model, Set<String> varCodes, boolean isInput) {
        if (!isInput) {
            JSONObject resultVar = model.getJSONObject("resultVar");
            if (resultVar != null) {
                JSONObject operand = resultVar.getJSONObject("operand");
                if (operand != null) {
                    OperandDependencyCollector.collect(operand, varCodes);
                } else {
                    String varCode = resultVar.getString("varCode");
                    if (varCode != null && !varCode.trim().isEmpty()) varCodes.add(varCode);
                }
            }
        }
        JSONArray rules = model.getJSONArray("rules");
        if (rules == null) {
            return;
        }
        for (int i = 0; i < rules.size(); i++) {
            JSONObject rule = rules.getJSONObject(i);
            if (rule == null) {
                continue;
            }
            if (isInput) {
                JSONObject condRoot = rule.getJSONObject("conditionRoot");
                if (condRoot != null) {
                    collectVarCodesFromConditionTree(condRoot, varCodes);
                }
                JSONArray conditions = rule.getJSONArray("conditions");
                if (conditions != null) {
                    for (int j = 0; j < conditions.size(); j++) {
                        collectVarCodesFromConditionTree(conditions.getJSONObject(j), varCodes);
                    }
                }
            }
            collectActionDataVars(rule.getJSONArray("actionData"), varCodes, isInput);
        }
        if (isInput && !varCodes.isEmpty()) {
            Set<String> outputVars = new LinkedHashSet<>();
            extractFromRuleSet(model, outputVars, false);
            varCodes.removeAll(outputVars);
        }
    }

    // ==================== 决策树 / 决策流 ====================

    /**
     * 遍历决策树或决策流的节点和连线，按输入或输出方向分析条件与动作。
     *
     * @param model 解析后的设计器模型对象
     * @param varCodes 收集原始变量编码的集合
     * @param isInput 是否按输入字段处理
     */
    private void extractFromGraphModel(JSONObject model, Set<String> varCodes, boolean isInput) {
        JSONArray nodes = model.getJSONArray("nodes");
        if (nodes == null && model.containsKey("graph")) {
            nodes = model.getJSONObject("graph").getJSONArray("nodes");
        }
        if (nodes != null) {
            for (int i = 0; i < nodes.size(); i++) {
                JSONObject node = nodes.getJSONObject(i);
                if (isInput) {
                    extractGraphInputVars(node, varCodes);
                } else {
                    extractGraphOutputVars(node, varCodes);
                }
            }
        }

        JSONArray edges = model.getJSONArray("edges");
        if (edges == null && model.containsKey("graph")) {
            edges = model.getJSONObject("graph").getJSONArray("edges");
        }
        if (edges != null) {
            for (int i = 0; i < edges.size(); i++) {
                JSONObject edge = edges.getJSONObject(i);
                if (isInput) {
                    extractGraphInputVars(edge, varCodes);
                }
            }
        }

        if (isInput && !varCodes.isEmpty()) {
            Set<String> outputVars = new LinkedHashSet<>();
            extractFromGraphModel(model, outputVars, false);
            varCodes.removeAll(outputVars);
            Set<String> localVars = new LinkedHashSet<>();
            collectActionLocalVars(model, localVars);
            varCodes.removeAll(localVars);
        }
    }

    /**
     * 递归收集动作中声明的局部变量，供后续从外部依赖中排除。
     *
     * @param value 待检查的原始字段值
     * @param localVars 接收局部标识的集合
     */
    private void collectActionLocalVars(Object value, Set<String> localVars) {
        if (value instanceof JSONObject) {
            JSONObject obj = (JSONObject) value;
            if ("foreach".equals(getString(obj, "type"))) {
                addVarName(localVars, getString(obj, "itemVar"));
            }
            for (String key : obj.keySet()) {
                collectActionLocalVars(obj.get(key), localVars);
            }
        } else if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            for (int i = 0; i < array.size(); i++) {
                collectActionLocalVars(array.get(i), localVars);
            }
        }
    }

    /**
     * 提取图模型节点或边的条件、取值表达式与动作输入。
     *
     * @param obj 正在遍历的模型对象
     * @param varCodes 收集原始变量编码的集合
     */
    private void extractGraphInputVars(JSONObject obj, Set<String> varCodes) {
        if (obj == null) return;
        collectConditionRefs(obj, varCodes);
        JSONArray actionData = obj.getJSONArray("actionData");
        if (actionData != null) {
            collectActionDataVars(actionData, varCodes, true);
        }
        JSONObject data = obj.getJSONObject("data");
        if (data != null && data != obj) {
            extractGraphInputVars(data, varCodes);
        }
        JSONObject properties = obj.getJSONObject("properties");
        if (properties != null && properties != obj) {
            extractGraphInputVars(properties, varCodes);
        }
    }

    /**
     * 收集图中动作实际赋值的结果名称，用于构造规则输出契约。
     *
     * @param obj 正在遍历的模型对象
     * @param varCodes 收集原始变量编码的集合
     */
    private void extractGraphOutputVars(JSONObject obj, Set<String> varCodes) {
        if (obj == null) return;
        String type = normalizeType(getString(obj, "type"));
        boolean mayContainOutput = type == null || type.contains("task") || type.contains("action");
        if (mayContainOutput) {
            addVarName(varCodes, getString(obj, "target"));
            addVarName(varCodes, getString(obj, "outputVar"));
            JSONObject resultVar = obj.getJSONObject("resultVar");
            if (resultVar != null) {
                addVarName(varCodes, getString(resultVar, "varCode"));
            }
            JSONArray actionData = obj.getJSONArray("actionData");
            if (actionData != null) {
                collectActionDataVars(actionData, varCodes, false);
            }
        }
        JSONObject data = obj.getJSONObject("data");
        if (data != null && data != obj) {
            extractGraphOutputVars(data, varCodes);
        }
        JSONObject properties = obj.getJSONObject("properties");
        if (properties != null && properties != obj) {
            extractGraphOutputVars(properties, varCodes);
        }
    }

    /**
     * 按分析方向遍历动作数据块和嵌套分支，提取读写字段。
     *
     * @param actionData 可视化动作配置
     * @param varCodes 收集原始变量编码的集合
     * @param isInput 是否按输入字段处理
     */
    private void collectActionDataVars(JSONArray actionData, Set<String> varCodes, boolean isInput) {
        if (actionData == null) return;
        for (int i = 0; i < actionData.size(); i++) {
            Object item = actionData.get(i);
            if (item instanceof JSONObject) {
                collectActionBlockVars((JSONObject) item, varCodes, isInput);
            }
        }
    }

    /**
     * 检查函数参数是否明确携带字段引用标识。
     *
     * @param ref 待核验的参数引用对象
     * @return 已有可识别引用时为 true
     */
    private boolean hasExplicitArgRef(JSONObject ref) {
        return ref != null && (ref.getLong("_varId") != null || ref.getLong("varId") != null);
    }

    /**
     * 区分赋值、调用和控制流动作的取值来源与写入目标，递归处理子块。
     *
     * @param block 单个结构化动作块
     * @param varCodes 收集原始变量编码的集合
     * @param isInput 是否按输入字段处理
     */
    private void collectActionBlockVars(JSONObject block, Set<String> varCodes, boolean isInput) {
        if (block == null) return;
        String type = getString(block, "type");
        boolean disabledRuleCallMapping = "rule-call".equals(type)
                && block.containsKey("enableOutputMapping")
                && !Boolean.TRUE.equals(block.getBoolean("enableOutputMapping"));
        if (!isInput && !disabledRuleCallMapping) {
            OperandDependencyCollector.collect(block.getJSONObject("targetOperand"), varCodes);
            addVarName(varCodes, getString(block, "target"));
            addVarName(varCodes, getString(block, "outputVar"));
            if (type == null || "action".equals(type)) {
                addVarName(varCodes, getString(block, "varCode"));
            }
        }

        if (isInput) {
            OperandDependencyCollector.collect(block.getJSONObject("valueOperand"), varCodes);
            OperandDependencyCollector.collect(block.getJSONObject("leftOperand"), varCodes);
            OperandDependencyCollector.collect(block.getJSONObject("rightOperand"), varCodes);
            OperandDependencyCollector.collect(block.getJSONObject("matchOperand"), varCodes);
            OperandDependencyCollector.collect(block.getJSONObject("listOperand"), varCodes);
            OperandDependencyCollector.collect(block.getJSONObject("checkOperand"), varCodes);
            OperandDependencyCollector.collect(block.getJSONObject("trueOperand"), varCodes);
            OperandDependencyCollector.collect(block.getJSONObject("falseOperand"), varCodes);
            JSONArray operandArgs = block.getJSONArray("args");
            JSONArray entries = block.getJSONArray("entries");
            if (entries != null) for (int i = 0; i < entries.size(); i++) OperandDependencyCollector.collect(entries.getJSONObject(i).getJSONObject("valueOperand"), varCodes);
            if (operandArgs != null) {
                for (int i = 0; i < operandArgs.size(); i++) {
                    Object arg = operandArgs.get(i);
                    if (arg instanceof JSONObject) OperandDependencyCollector.collect((JSONObject) arg, varCodes);
                }
            }
            if ("assign".equals(type)) {
                extractIdentifiersFromExpression(getString(block, "value"), varCodes);
            } else if ("func-call".equals(type)) {
                JSONArray args = block.getJSONArray("args");
                JSONArray argRefs = block.getJSONArray("_argRefs");
                if (args != null && argRefs != null) {
                    for (int i = 0; i < args.size(); i++) {
                        JSONObject ref = i < argRefs.size() ? argRefs.getJSONObject(i) : null;
                        if (hasExplicitArgRef(ref)) {
                            addVarName(varCodes, args.getString(i));
                        }
                    }
                }
            } else if ("foreach".equals(type)) {
                extractIdentifiersFromExpression(getString(block, "listExpr"), varCodes);
            } else if ("ternary".equals(type)) {
                addVarName(varCodes, getString(block, "condVar"));
                extractIdentifiersFromExpression(getString(block, "trueValue"), varCodes);
                extractIdentifiersFromExpression(getString(block, "falseValue"), varCodes);
            } else if ("in-check".equals(type)) {
                addVarName(varCodes, getString(block, "checkVar"));
                JSONArray inOperands = block.getJSONArray("inOperands");
                if (inOperands != null) for (int i = 0; i < inOperands.size(); i++) OperandDependencyCollector.collect(inOperands.getJSONObject(i), varCodes);
            } else if ("template-str".equals(type)) {
                JSONArray parts = block.getJSONArray("parts");
                if (parts != null) {
                    for (int i = 0; i < parts.size(); i++) {
                        JSONObject part = parts.getJSONObject(i);
                        OperandDependencyCollector.collect(part.getJSONObject("operand"), varCodes);
                        if ("expr".equals(getString(part, "type"))) {
                            extractIdentifiersFromExpression(getString(part, "content"), varCodes);
                        }
                    }
                }
            } else {
                collectConditionRefs(block, varCodes);
                extractIdentifiersFromExpression(getString(block, "value"), varCodes);
            }
        }

        if ("if-block".equals(type)) {
            JSONArray branches = block.getJSONArray("branches");
            if (branches != null) {
                for (int i = 0; i < branches.size(); i++) {
                    JSONObject branch = branches.getJSONObject(i);
                    if (isInput) {
                        OperandDependencyCollector.collect(branch.getJSONObject("leftOperand"), varCodes);
                        OperandDependencyCollector.collect(branch.getJSONObject("rightOperand"), varCodes);
                        addVarName(varCodes, getString(branch, "condVar"));
                        extractIdentifiersFromExpression(getString(branch, "condition"), varCodes);
                    }
                    collectActionDataVars(branch.getJSONArray("actions"), varCodes, isInput);
                }
            }
        } else if ("switch-block".equals(type)) {
            if (isInput) {
                addVarName(varCodes, getString(block, "matchVar"));
            }
            JSONArray cases = block.getJSONArray("cases");
            if (cases != null) {
                for (int i = 0; i < cases.size(); i++) {
                    if (isInput) OperandDependencyCollector.collect(cases.getJSONObject(i).getJSONObject("valueOperand"), varCodes);
                    collectActionDataVars(cases.getJSONObject(i).getJSONArray("actions"), varCodes, isInput);
                }
            }
            collectActionDataVars(block.getJSONArray("defaultActions"), varCodes, isInput);
        } else if ("foreach".equals(type)) {
            collectActionDataVars(block.getJSONArray("actions"), varCodes, isInput);
        }
    }

    /**
     * 递归提取结构化条件树中用作比较项的字段引用。
     *
     * @param obj 正在遍历的模型对象
     * @param varCodes 收集原始变量编码的集合
     */
    private void collectConditionRefs(JSONObject obj, Set<String> varCodes) {
        if (obj == null) return;
        addVarName(varCodes, getString(obj, "varCode"));
        addVarName(varCodes, getString(obj, "condVar"));
        addVarName(varCodes, getString(obj, "leftVar"));
        addVarName(varCodes, getString(obj, "matchVar"));
        addVarName(varCodes, getString(obj, "checkVar"));
        OperandDependencyCollector.collect(obj.getJSONObject("leftOperand"), varCodes);
        OperandDependencyCollector.collect(obj.getJSONObject("rightOperand"), varCodes);

        JSONObject condVar = obj.getJSONObject("condVar");
        if (condVar != null) {
            addVarName(varCodes, getString(condVar, "varCode"));
        }
        JSONObject left = obj.getJSONObject("left");
        if (left != null) {
            collectConditionRefs(left, varCodes);
        }
        JSONObject right = obj.getJSONObject("right");
        if (right != null) {
            collectConditionRefs(right, varCodes);
        }
        JSONObject conditionRoot = obj.getJSONObject("conditionRoot");
        if (conditionRoot != null) {
            collectVarCodesFromConditionTree(conditionRoot, varCodes);
        }
        JSONObject conditionConfig = obj.getJSONObject("conditionConfig");
        if (conditionConfig != null) {
            collectVarCodesFromConditionTree(conditionConfig, varCodes);
        }
        String[] exprKeys = { "condition", "conditionExpression", "expression", "leftExpr", "rightExpr" };
        for (String key : exprKeys) {
            String expr = getString(obj, key);
            if (expr != null && !expr.isEmpty()) {
                extractIdentifiersFromExpression(expr, varCodes);
            }
        }
        JSONArray children = obj.getJSONArray("children");
        if (children != null) {
            for (int i = 0; i < children.size(); i++) {
                Object child = children.get(i);
                if (child instanceof JSONObject) {
                    collectConditionRefs((JSONObject) child, varCodes);
                }
            }
        }
    }

    /**
     * 对文本条件执行表达式标识符分析，忽略空条件。
     *
     * @param condition 模型中保存的条件表达式
     * @param varCodes 收集原始变量编码的集合
     */
    private void extractVarCodesFromConditionString(String condition, Set<String> varCodes) {
        if (condition == null || condition.isEmpty()) return;
        extractIdentifiersFromExpression(condition, varCodes);
    }

    /**
     * 检查候选变量名的组成并排除布尔值、空值和逻辑关键字。
     *
     * @param name 待判断的标识符
     * @return 文本具备变量或字段路径的基本形式时为 true
     */
    private boolean isValidVarName(String name) {
        if (name == null || name.isEmpty()) return false;
        char c = name.charAt(0);
        if (!Character.isLetter(c) && c != '_') return false;
        for (int i = 1; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (!Character.isLetterOrDigit(ch) && ch != '_' && ch != '.') return false;
        }
        // 排除明显不是变量名的关键词
        String lower = name.toLowerCase();
        if (lower.equals("true") || lower.equals("false") || lower.equals("null") || lower.equals("and") || lower.equals("or")) {
            return false;
        }
        return true;
    }

    // ==================== 交叉表 ====================

    /**
     * 从普通交叉表的行列条件收集参与匹配的输入名称。
     *
     * @param model 解析后的设计器模型对象
     * @param inputVars 接收本模型用作输入的字段名
     */
    private void extractFromCrossTable(JSONObject model, Set<String> inputVars) {
        extractConfiguredVar(model.getJSONObject("rowVar"), inputVars);
        extractConfiguredVar(model.getJSONObject("colVar"), inputVars);
        collectOperandValues(model.get("rowHeaderOperands"), inputVars);
        collectOperandValues(model.get("colHeaderOperands"), inputVars);
        collectOperandValues(model.get("cellOperands"), inputVars);
    }

    /**
     * 收集普通交叉表结果配置声明的输出字段。
     *
     * @param model 解析后的设计器模型对象
     * @param outputVars 接收本模型实际写入的字段名
     */
    private void extractOutputFromCrossTable(JSONObject model, Set<String> outputVars) {
        extractConfiguredVar(model.getJSONObject("resultVar"), outputVars);
    }

    // ==================== 评分卡 ====================

    /**
     * 从评分卡的指标、条件和阈值中收集待求值的输入。
     *
     * @param model 解析后的设计器模型对象
     * @param inputVars 接收本模型用作输入的字段名
     */
    private void extractFromScorecard(JSONObject model, Set<String> inputVars) {
        JSONArray scoreItems = model.getJSONArray("scoreItems");
        if (scoreItems != null) {
            for (int i = 0; i < scoreItems.size(); i++) {
                JSONObject item = scoreItems.getJSONObject(i);
                if (item.getJSONObject("leftOperand") != null) {
                    // 与评分卡编译器一致：Operand 是有效配置，condition/condVar 只是旧展示副本。
                    OperandDependencyCollector.collect(item.getJSONObject("leftOperand"), inputVars);
                    OperandDependencyCollector.collect(item.getJSONObject("rightOperand"), inputVars);
                    continue;
                }
                String varCode = getString(item, "condVar");
                String operator = getString(item, "condOperator");
                if (varCode != null && !varCode.trim().isEmpty()
                        && (item.get("condValue") != null || "between".equals(operator) || "not_between".equals(operator))) {
                    inputVars.add(varCode);
                    continue;
                }
                // 仅真正使用旧表达式的评分项才解析文本，不能把 between 等展示操作符当字段。
                String condition = getString(item, "condition");
                if (condition != null && !condition.isEmpty()) {
                    extractVarCodesFromConditionString(condition, inputVars);
                }
            }
        }
        collectThresholdOperands(model, inputVars);
    }

    /**
     * 获取评分卡汇总得分及其他配置结果的输出名称。
     *
     * @param model 解析后的设计器模型对象
     * @param outputVars 接收本模型实际写入的字段名
     */
    private void extractOutputFromScorecard(JSONObject model, Set<String> outputVars) {
        extractConfiguredVar(model.getJSONObject("resultVar"), outputVars);
        if (ScorecardLevelCompiler.isEnabled(model)) {
            JSONObject levelVar = ScorecardLevelCompiler.getTarget(model);
            JSONObject operand = levelVar.getJSONObject("operand");
            if (operand != null) OperandDependencyCollector.collect(operand, outputVars);
            else addVarName(outputVars, levelVar.getString("varCode"));
        }
    }

    // ==================== 复杂交叉表 ====================

    /**
     * 读取复杂交叉表各维度的取值和阈值表达式，收集输入。
     *
     * @param model 解析后的设计器模型对象
     * @param inputVars 接收本模型用作输入的字段名
     */
    private void extractFromAdvancedCrossTable(JSONObject model, Set<String> inputVars) {
        JSONArray rowDimensions = model.getJSONArray("rowDimensions");
        if (rowDimensions != null) {
            for (int i = 0; i < rowDimensions.size(); i++) {
                extractDimensionVar(rowDimensions.getJSONObject(i), inputVars);
            }
        }
        JSONArray colDimensions = model.getJSONArray("colDimensions");
        if (colDimensions != null) {
            for (int i = 0; i < colDimensions.size(); i++) {
                extractDimensionVar(colDimensions.getJSONObject(i), inputVars);
            }
        }
    }

    /**
     * 将单个维度引用的变量和表达式字段加入结果集合。
     *
     * @param dim 行或列维度的定义
     * @param varCodes 收集原始变量编码的集合
     */
    private void extractDimensionVar(JSONObject dim, Set<String> varCodes) {
        extractConfiguredVar(dim, varCodes);
        // 兼容嵌套结构
        JSONObject condVar = dim.getJSONObject("condVar");
        if (dim.getJSONObject("operand") == null && condVar != null) {
            String cv = getString(condVar, "varCode");
            if (cv != null && !cv.isEmpty()) varCodes.add(cv);
        }
        JSONArray segments = dim.getJSONArray("segments");
        if (segments != null) for (int i = 0; i < segments.size(); i++) {
            JSONObject segment = segments.getJSONObject(i);
            OperandDependencyCollector.collect(segment.getJSONObject("valueOperand"), varCodes);
            OperandDependencyCollector.collect(segment.getJSONObject("minOperand"), varCodes);
            OperandDependencyCollector.collect(segment.getJSONObject("maxOperand"), varCodes);
        }
    }

    /**
     * 保存复杂交叉表为命中结果配置的目标字段名到输出集合。
     *
     * @param model 解析后的设计器模型对象
     * @param outputVars 接收本模型实际写入的字段名
     */
    private void extractOutputFromAdvancedCrossTable(JSONObject model, Set<String> outputVars) {
        extractConfiguredVar(model.getJSONObject("resultVar"), outputVars);
    }

    // ==================== 复杂评分卡 ====================

    /**
     * 展开复杂评分卡指标及维度条件，识别计算得分所需的字段。
     *
     * @param model 解析后的设计器模型对象
     * @param inputVars 接收本模型用作输入的字段名
     */
    private void extractFromAdvancedScorecard(JSONObject model, Set<String> inputVars) {
        JSONArray dimensionGroups = model.getJSONArray("dimensionGroups");
        if (dimensionGroups != null) {
            for (int i = 0; i < dimensionGroups.size(); i++) {
                JSONObject group = dimensionGroups.getJSONObject(i);
                JSONArray dimensions = group.getJSONArray("dimensions");
                if (dimensions != null) {
                    for (int j = 0; j < dimensions.size(); j++) {
                        JSONObject dim = dimensions.getJSONObject(j);
                        extractConfiguredVar(dim, inputVars);
                        // 兼容 condition
                        String condition = getString(dim, "condition");
                        if (condition != null && !condition.isEmpty()) {
                            extractVarCodesFromConditionString(condition, inputVars);
                        }
                        JSONArray rules = dim.getJSONArray("rules");
                        if (rules != null) for (int k = 0; k < rules.size(); k++) {
                            JSONObject rule = rules.getJSONObject(k);
                            if (rule.containsKey("conditionRoot")) {
                                collectVarCodesFromConditionTree(rule.getJSONObject("conditionRoot"), inputVars);
                                continue;
                            }
                            JSONArray conditions = rule.getJSONArray("conditions");
                            if (conditions != null) for (int n = 0; n < conditions.size(); n++) {
                                JSONObject conditionItem = conditions.getJSONObject(n);
                                OperandDependencyCollector.collect(conditionItem.getJSONObject("leftOperand"), inputVars);
                                OperandDependencyCollector.collect(conditionItem.getJSONObject("rightOperand"), inputVars);
                            }
                        }
                    }
                }
            }
        }
        collectThresholdOperands(model, inputVars);
    }

    /**
     * 子分使用操作数携带的类型和主键。按当前锚点脚本名拼回相对路径，不能把对象本身当作数值子分。
     */
    private void resolveSubScore(RuleDefinitionOutputField field, JSONObject target,
            Map<String, Map<String, Object>> metadata) {
        String suffix = target.getString("relativePath");
        if (suffix == null || suffix.isEmpty()) {
            enrichFieldFromMeta(field, metadata);
            return;
        }
        Map<String, Object> anchor = findMetaById(field.getVarId(), field.getRefType(), metadata);
        if (anchor != null && anchor.get("scriptName") instanceof String root && !root.isBlank()) {
            field.setScriptName(root + suffix);
        }
    }

    /** 子分在总分和等级之间，直接使用选中的引用。不能按可能已经过期的展示编码去重或回绑。 */
    private void addSubScoreOutputs(JSONObject model, List<RuleDefinitionOutputField> fields,
            Map<RuleDefinitionOutputField, JSONObject> subScores) {
        JSONArray groups = model.getJSONArray("dimensionGroups");
        if (groups == null) return;
        int index = Math.max(0, fields.size() - (ScorecardLevelCompiler.isEnabled(model) ? 1 : 0));
        for (int g = 0; g < groups.size(); g++) {
            JSONArray dimensions = groups.getJSONObject(g).getJSONArray("dimensions");
            if (dimensions == null) continue;
            for (int d = 0; d < dimensions.size(); d++) {
                JSONObject target = dimensions.getJSONObject(d).getJSONObject("subScoreOperand");
                if (target == null) continue;
                String path = firstNonBlank(target.getString("code"), target.getString("value"));
                if (path == null) continue;
                RuleDefinitionOutputField field = new RuleDefinitionOutputField();
                field.setScriptName(path);
                field.setFieldName(path);
                field.setFieldLabel(firstNonBlank(target.getString("label"), path));
                field.setFieldType(firstNonBlank(target.getString("valueType"), "NUMBER"));
                field.setVarId(target.getLong("refId"));
                field.setRefType(normalizeRefType(target.getString("refType")));
                field.setStatus(1);
                field.setCreateTime(LocalDateTime.now());
                fields.add(index++, field);
                subScores.put(field, target);
            }
        }
        for (int i = 0; i < fields.size(); i++) fields.get(i).setSortOrder(i);
    }

    /** 收集复杂评分卡的总分和可选等级。 */
    private void extractOutputFromAdvancedScorecard(JSONObject model, Set<String> outputVars) {
        extractConfiguredVar(model.getJSONObject("resultVar"), outputVars);
        if (ScorecardLevelCompiler.isEnabled(model)) {
            JSONObject levelVar = ScorecardLevelCompiler.getTarget(model);
            JSONObject operand = levelVar.getJSONObject("operand");
            if (operand != null) OperandDependencyCollector.collect(operand, outputVars);
            else addVarName(outputVars, levelVar.getString("varCode"));
        }
    }

    /**
     * 从可选配置中读取显式设置的变量名称，补充到指定字段集合。
     *
     * @param config 包含字段引用的配置节点
     * @param variables 接收识别出的变量名
     */
    private void extractConfiguredVar(JSONObject config, Set<String> variables) {
        if (config == null) return;
        JSONObject operand = config.getJSONObject("operand");
        if (operand != null) OperandDependencyCollector.collect(operand, variables);
        else {
            String code = getString(config, "varCode");
            if (code != null && !code.isEmpty()) variables.add(code);
        }
    }

    /**
     * 查找阈值定义中的动态操作数，补充计算阈值所需的输入字段。
     *
     * @param model 解析后的设计器模型对象
     * @param inputVars 接收本模型用作输入的字段名
     */
    private void collectThresholdOperands(JSONObject model, Set<String> inputVars) {
        if (!ScorecardLevelCompiler.isEnabled(model)) return;
        JSONArray thresholds = model.getJSONArray("thresholds");
        for (int i = 0; i < thresholds.size(); i++) {
            OperandDependencyCollector.collectThreshold(thresholds.getJSONObject(i), inputVars);
        }
    }

    /**
     * 遍历嵌套操作数的取值部分，将引用字段汇集到目标集合。
     *
     * @param value 待检查的原始字段值
     * @param vars 接收输入变量标识的集合
     */
    private void collectOperandValues(Object value, Set<String> vars) {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            if (object.getString("kind") != null) OperandDependencyCollector.collect(object, vars);
            else for (Object nested : object.values()) collectOperandValues(nested, vars);
        } else if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            for (int i = 0; i < array.size(); i++) collectOperandValues(array.get(i), vars);
        }
    }

    /**
     * 清理表达式字面量等非字段片段，筛掉函数名及关键字。
     *
     * @param expression 要解析或求值的表达式
     * @return 按表达式提取的变量标识符集合
     */
    private Set<String> collectExpressionIdentifiers(String expression) {
        Set<String> identifiers = new LinkedHashSet<>();
        String sanitized = sanitizeExpression(expression);
        Matcher matcher = EXPRESSION_IDENTIFIER_PATTERN.matcher(sanitized);
        while (matcher.find()) {
            String token = matcher.group();
            if (isExpressionKeyword(token)) continue;
            if (isFunctionCall(sanitized, matcher.end())) continue;
            if (token.startsWith("java.") || token.startsWith("com.") || token.startsWith("org.")) continue;
            addVarName(identifiers, token);
        }
        return identifiers;
    }

    /**
     * 将一段表达式识别出的字段标识加入已有集合。
     *
     * @param expr 待分析的表达式文本
     * @param varCodes 收集原始变量编码的集合
     */
    private void extractIdentifiersFromExpression(String expr, Set<String> varCodes) {
        if (expr == null || expr.isEmpty()) return;
        varCodes.addAll(collectExpressionIdentifiers(expr));
    }

    /**
     * 从候选名称尾部跳过空白并检查后续左括号。
     *
     * @param source 待分析的脚本原文
     * @param end 候选名称结束后的首个下标
     * @return 该标识符在此位置为函数调用时返回 true
     */
    private boolean isFunctionCall(String source, int end) {
        int i = end;
        while (i < source.length() && Character.isWhitespace(source.charAt(i))) i++;
        return i < source.length() && source.charAt(i) == '(';
    }

    /**
     * 判断扫描到的文本是否应从变量候选中排除。
     *
     * @param token 已扫描到的标识符
     * @return 空值或已登记表达式关键字时返回 true
     */
    private boolean isExpressionKeyword(String token) {
        if (token == null) return true;
        return EXPRESSION_KEYWORDS.contains(token.toLowerCase());
    }

    /**
     * 扫描引号和转义内容，清理可能被误识别为变量的文本片段。
     *
     * @param expression 要解析或求值的表达式
     * @return 可继续提取字段名的表达式
     */
    private String sanitizeExpression(String expression) {
        StringBuilder sb = new StringBuilder(expression.length());
        boolean inSingle = false;
        boolean inDouble = false;
        boolean inLineComment = false;
        boolean inBlockComment = false;
        for (int i = 0; i < expression.length(); i++) {
            char c = expression.charAt(i);
            char next = i + 1 < expression.length() ? expression.charAt(i + 1) : '\0';
            if (inLineComment) {
                if (c == '\n') {
                    inLineComment = false;
                    sb.append(c);
                } else {
                    sb.append(' ');
                }
                continue;
            }
            if (inBlockComment) {
                if (c == '*' && next == '/') {
                    inBlockComment = false;
                    sb.append("  ");
                    i++;
                } else {
                    sb.append(c == '\n' ? '\n' : ' ');
                }
                continue;
            }
            if (!inSingle && !inDouble && c == '/' && next == '/') {
                inLineComment = true;
                sb.append("  ");
                i++;
                continue;
            }
            if (!inSingle && !inDouble && c == '/' && next == '*') {
                inBlockComment = true;
                sb.append("  ");
                i++;
                continue;
            }
            if (!inDouble && c == '\'' && !isEscaped(expression, i)) {
                inSingle = !inSingle;
                sb.append(' ');
                continue;
            }
            if (!inSingle && c == '"' && !isEscaped(expression, i)) {
                inDouble = !inDouble;
                sb.append(' ');
                continue;
            }
            sb.append(inSingle || inDouble ? (c == '\n' ? '\n' : ' ') : c);
        }
        return sb.toString();
    }

    /**
     * 检查当前位置之前的转义序列，判断引号等字符是否有语法作用。
     *
     * @param text 原始表达式
     * @param index 待检查的字符下标
     * @return 指定位置的字符已被转义时为 true
     */
    private boolean isEscaped(String text, int index) {
        int slashCount = 0;
        for (int i = index - 1; i >= 0 && text.charAt(i) == '\\'; i--) {
            slashCount++;
        }
        return slashCount % 2 == 1;
    }

    /**
     * 先确认标识可用，再加入当前收集的变量名称集合。
     *
     * @param varCodes 收集原始变量编码的集合
     * @param value 待检查的原始字段值
     */
    private void addVarName(Set<String> varCodes, String value) {
        String name = trimToNull(value);
        if (name != null && isValidVarName(name) && !isExpressionKeyword(name)) {
            varCodes.add(name);
        }
    }

    /**
     * 整理模型中可选的字段类型，供构建输入输出定义。
     *
     * @param type 字段类型标记
     * @return 统一后的字段类型标记
     */
    private String normalizeType(String type) {
        String t = trimToNull(type);
        return t == null ? null : t.toLowerCase();
    }

    // ==================== 通用提取（兜底） ====================

    /**
     * 为缺少专用解析分支的模型收集全部可识别变量。
     *
     * @param model 解析后的设计器模型对象
     * @param varCodes 收集原始变量编码的集合
     */
    private void extractAllVarCodes(JSONObject model, Set<String> varCodes) {
        // 递归扫描所有 varCode 字段
        collectVarCodesRecursive(model, varCodes);
    }

    /**
     * 按模型节点的属性和嵌套集合递归收集字段编码。
     *
     * @param obj 正在遍历的模型对象
     * @param varCodes 收集原始变量编码的集合
     */
    private void collectVarCodesRecursive(JSONObject obj, Set<String> varCodes) {
        if (obj == null) return;
        for (String key : obj.keySet()) {
            Object val = obj.get(key);
            if ("varCode".equals(key) || "scriptName".equals(key)) {
                String vc = obj.getString(key);
                if (vc != null && !vc.isEmpty() && isValidVarName(vc)) {
                    varCodes.add(vc);
                }
            } else if (val instanceof JSONObject) {
                collectVarCodesRecursive((JSONObject) val, varCodes);
            } else if (val instanceof JSONArray) {
                JSONArray arr = (JSONArray) val;
                for (int i = 0; i < arr.size(); i++) {
                    Object item = arr.get(i);
                    if (item instanceof JSONObject) {
                        collectVarCodesRecursive((JSONObject) item, varCodes);
                    }
                }
            }
        }
    }

    // ==================== 工具方法 ====================

    /**
     * 读取模型节点中的可选文本属性。
     *
     * @param obj 正在遍历的模型对象
     * @param key 要读取的模型属性名
     * @return 该属性的文本表示，缺失时为空
     */
    private String getString(JSONObject obj, String key) {
        if (obj == null) return null;
        Object val = obj.get(key);
        return val != null ? val.toString() : null;
    }

    /**
     * 仅为未提供明确类型的字段按常见名称片段推测展示类型。
     *
     * @param varCode 原始变量名称，不会改写
     * @return 数值、整数、布尔或默认字符串类型
     */
    private String inferFieldType(String varCode) {
        if (varCode == null) return "STRING";
        String lower = varCode.toLowerCase();
        if (lower.contains("rate") || lower.contains("ratio") || lower.contains("amount") || lower.contains("score") || lower.contains("percent")) {
            return "DOUBLE";
        }
        if (lower.contains("count") || lower.contains("num") || lower.contains("qty") || lower.contains("total")) {
            return "INTEGER";
        }
        if (lower.contains("flag") || lower.contains("is") || lower.contains("has") || lower.contains("enable")) {
            return "BOOLEAN";
        }
        return "STRING";
    }

    /**
     * 为后续对象字段路径解析加载项目可见对象。
     *
     * @param projectId 当前业务所属项目主键
     * @return 按数据对象主键索引的对象目录
     */
    private Map<Long, RuleDataObject> buildObjectMap(Long projectId) {
        LambdaQueryWrapper<RuleDataObject> wrapper = new LambdaQueryWrapper<>();
        if (projectId != null && projectId > 0) {
            wrapper.and(w -> w.eq(RuleDataObject::getScope, RuleVariableService.SCOPE_GLOBAL)
                    .or()
                    .eq(RuleDataObject::getScope, RuleVariableService.SCOPE_PROJECT)
                    .eq(RuleDataObject::getProjectId, projectId));
        } else {
            wrapper.eq(RuleDataObject::getScope, RuleVariableService.SCOPE_GLOBAL);
        }
        wrapper.eq(RuleDataObject::getStatus, 1);
        Map<Long, RuleDataObject> map = new HashMap<>();
        for (RuleDataObject object : dataObjectMapper.selectList(wrapper)) {
            if (object.getId() != null) {
                map.put(object.getId(), object);
            }
        }
        return map;
    }

    /**
     * 从所属对象和父字段链还原对象子字段完整脚本路径。
     *
     * @param field 当前处理的字段定义
     * @param objectMap 数据对象主键索引
     * @param objectFieldMap 按字段主键查找父节点的索引
     * @return 可用于脚本和展示的嵌套引用名
     */
    public static String buildObjectFieldScriptName(RuleDataObjectField field,
                                              Map<Long, RuleDataObject> objectMap,
                                              Map<Long, RuleDataObjectField> objectFieldMap) {
        RuleDataObject owner = objectMap.get(field.getObjectId());
        return DataObjectScriptPath.resolve(owner == null ? null : owner.getScriptName(), field,
                id -> objectFieldMap == null ? null : objectFieldMap.get(id));
    }

    /**
     * 统一引用类型表达，以配合稳定主键匹配实际资源。
     *
     * @param refType 必须与引用主键配对的资源类型
     * @return 规范引用类型，未指定时可为空
     */
    private String normalizeRefType(String refType) {
        String type = trimToNull(refType);
        return type != null ? type.toUpperCase() : null;
    }

    /**
     * 清除可选属性首尾空白。
     *
     * @param value 待检查的原始字段值
     * @return 处理后的文本，空白返回 null
     */
    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 依次选择可用的脚本名或原始字段名。
     *
     * @param values 本次分析收集的原始结构
     * @return 第一个非空白名称，没有可用项时为空
     */
    private String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            String trimmed = trimToNull(value);
            if (trimmed != null) {
                return trimmed;
            }
        }
        return null;
    }

    /**
     * 从点分隔脚本路径中读取末级字段。
     *
     * @param path 字段在对象结构中的访问路径
     * @return 用于匹配局部属性的名称
     */
    private String leafName(String path) {
        String value = trimToNull(path);
        if (value == null) {
            return null;
        }
        int idx = value.lastIndexOf('.');
        return idx >= 0 ? value.substring(idx + 1) : value;
    }

    /** 同一对象的整体结构、路径索引及叶子类型，供脚本访问路径校验和输出推断共用。 */
    private static final class ObjectShapeIndex {

        private final Map<String, Object> schema;
        private final Map<String, Map<String, Object>> schemasByPath;
        private final Map<String, String> leafTypes;

        /**
         * 将解析到的根结构和路径类型索引保存在一起。
         *
         * @param schema 当前节点的 JSON Schema
         * @param schemasByPath 按完整字段路径索引的结构定义
         * @param leafTypes 按叶子字段路径索引的已确认类型
         */
        private ObjectShapeIndex(
                Map<String, Object> schema,
                Map<String, Map<String, Object>> schemasByPath,
                Map<String, String> leafTypes) {
            this.schema = schema;
            this.schemasByPath = schemasByPath;
            this.leafTypes = leafTypes;
        }

        /**
         * 构建允许额外属性的开放对象结构，避免捏造未识别的字段。
         *
         * @return 没有固定叶子约束的对象结构索引
         */
        private static ObjectShapeIndex open() {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "object");
            schema.put("x-rule-type", "OBJECT");
            schema.put("additionalProperties", true);
            return new ObjectShapeIndex(
                    schema, Collections.emptyMap(), Collections.emptyMap());
        }
    }

    /** 模型中的稳定字段身份，使用引用类型区分主键相同的不同资源。 */
    private static class FieldRef {
        private final Long refId;
        private final String refType;

        /**
         * 同时保存资源主键和类型，供字段投影恢复时核对。
         *
         * @param refId 按引用类型解释的业务资源主键
         * @param refType 必须与引用主键配对的资源类型
         */
        private FieldRef(Long refId, String refType) {
            this.refId = refId;
            this.refType = refType;
        }
    }
}
