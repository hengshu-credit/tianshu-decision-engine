package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.engine.ExecutionCapacityException;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.entity.RuleDataObject;
import com.hengshucredit.rule.model.entity.RuleDataObjectField;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectMapper;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 将 API 或数据库来源装载到数据对象，显式传入的对象字段优先。 */
@Service
public class DataObjectSourceResolver {
    private final ThreadLocal<Set<Long>> resolving = ThreadLocal.withInitial(LinkedHashSet::new);

    @Resource
    private RuleDataObjectFieldMapper fieldMapper;
    @Resource
    private RuleDataObjectMapper objectMapper;
    @Resource
    private ExternalApiInvokeService externalApiInvokeService;
    @Resource private ExternalApiConsumerService externalApiConsumerService;
    @Resource private VariableSourceResolver variableSourceResolver;
    @Resource private RuleVariableService variableService;
    @Resource
    private DBConnectPools dbConnectPools;

    /**
     * 按本次模型直接引用的字段装载对象来源，优先保留调用方已提供的值。调用入口见 {@code resolveWholeObject}。
     *
     * @param projectId 本次访问资源所属的项目主键
     * @param directFields 直接字段
     * @param values 按字段名或资源键组织的取值
     * @param options 控制本次取值范围、来源和调用缓存的选项
     */
    public void resolve(Long projectId, List<RuleDefinitionInputField> directFields,
                        Map<String, Object> values, VariableResolveOptions options) {
        resolve(projectId, directFields, values, options, null);
    }

    /**
     * 制品执行使用字段快照；普通执行使用当前主表对象。
     *
     * @param projectId 本次访问资源所属的项目主键
     * @param directFields 直接字段
     * @param values 按字段名或资源键组织的取值
     * @param options 控制本次取值范围、来源和调用缓存的选项
     * @param snapshotFields 快照字段
     */
    public void resolve(Long projectId, List<RuleDefinitionInputField> directFields,
                        Map<String, Object> values, VariableResolveOptions options,
                        List<RuleDataObjectField> snapshotFields) {
        if (values == null || directFields == null || directFields.isEmpty()) return;
        VariableResolveOptions effective = options == null ? VariableResolveOptions.defaults() : options;
        effective.setExecutionProjectId(projectId);
        if (effective.isOfflineReplay()) return;
        if (effective.getInvocationCache() == null) {
            effective.setInvocationCache(new VariableResolutionInvocationCache());
        }
        Map<String, ObjectBinding> bindings = new LinkedHashMap<>();
        for (RuleDefinitionInputField direct : directFields) {
            if (direct != null && "DATA_OBJECT_ROOT".equals(direct.getRefType()) && direct.getVarId() != null) {
                RuleDataObject object = effective.getRuntimeSnapshot() == null
                        ? objectMapper.selectById(direct.getVarId()) : effective.getRuntimeSnapshot().getDataObjects().stream()
                        .filter(item -> direct.getVarId().equals(item.getId())).findFirst().orElse(null);
                if (object != null) resolveWholeObject(projectId, object, values, effective, snapshotFields);
                continue;
            }
            if (!isDataObject(direct) || direct.getVarId() == null) continue;
            Set<String> required = effective.getRequiredScriptNames();
            String target = pathOf(direct);
            if (required != null && required.stream().noneMatch(path -> target != null && path != null
                    && (target.equals(path) || target.startsWith(path + ".") || path.startsWith(target + ".")))) continue;
            RuleDataObjectField field = findField(direct.getVarId(), snapshotFields);
            if (field == null) continue;
            var caller = effective.getProjectAuthContext();
            if (snapshotFields == null && caller != null && caller.isInstitutionAccess()
                    && !caller.allowsDependency(field.getScope(), field.getProjectId()))
                throw new IllegalArgumentException("数据对象字段超出本次执行范围");
            String key = field.getObjectId() + ":" + (field.getSourceConfig() == null ? "" : field.getSourceConfig());
            ObjectBinding binding = bindings.computeIfAbsent(key, ignored -> new ObjectBinding());
            if (binding.owner == null) {
                binding.owner = owner(field);
                if (binding.owner != null && field.getSourceConfig() != null && !field.getSourceConfig().isBlank()) {
                    Map<String, Object> config = new LinkedHashMap<>(binding.owner.config);
                    Map<String, Object> child = parseJson(field.getSourceConfig());
                    Map<String, Object> overrides = new LinkedHashMap<>();
                    if (config.get("requestOverrides") instanceof Map<?, ?> rootOverrides) rootOverrides.forEach((id, value) -> overrides.put(String.valueOf(id), value));
                    if (child.get("requestOverrides") instanceof Map<?, ?> childOverrides) childOverrides.forEach((id, value) -> overrides.put(String.valueOf(id), value));
                    config.putAll(child);
                    config.put("requestOverrides", overrides);
                    config.put("bindingMode", "FIELDS");
                    binding.owner = new SourceOwner(binding.owner.id, binding.owner.sourceType, binding.owner.sourceContent,
                            binding.owner.scriptName, binding.owner.objectCode, binding.owner.objectLabel, config);
                }
            }
            binding.fields.add(new FieldBinding(field, pathOf(direct)));
        }
        for (ObjectBinding binding : bindings.values()) {
            if (binding.owner == null || !supportsSource(binding.owner.sourceType)) continue;
            if (effective.isSkipApiSources() && "API".equalsIgnoreCase(binding.owner.sourceType)) continue;
            if (binding.fields.stream().noneMatch(item -> !present(values, item.targetPath))) continue;
            Set<Long> active = resolving.get();
            if (!active.add(binding.owner.id)) throw new IllegalArgumentException("数据对象外数依赖存在循环，对象 ID=" + binding.owner.id);
            try {
            if (variableSourceResolver != null && "API".equalsIgnoreCase(binding.owner.sourceType)) {
                variableSourceResolver.resolveApiDependencies(projectId, binding.owner.config, values, effective);
            } else if (variableSourceResolver != null && "DB".equalsIgnoreCase(binding.owner.sourceType)) {
                variableSourceResolver.resolveSqlDependencies(projectId, binding.owner.config, values, effective);
            }
            Map<String, Object> response = load(projectId, binding.owner, values, effective);
            binding.fields.forEach(item -> ExternalApiConsumerService.recordStatus(response, effective, "DATA_OBJECT", item.field.getId()));
            Object payload = payload(binding.owner, response);
            String mode = upper(binding.owner.config.get("bindingMode"));
            if (payload == null && !"FIELDS".equals(mode)) continue;
            Set<String> provided = new LinkedHashSet<>();
            binding.fields.forEach(item -> { if (present(values, item.targetPath)) provided.add(item.targetPath); });
            if (!"FIELDS".equals(mode)) {
                String root = firstText(binding.owner.scriptName, binding.owner.objectCode);
                if (root != null) mergePath(values, root, payload);
            }
                for (FieldBinding item : binding.fields) {
                    if (item.targetPath == null || provided.contains(item.targetPath)) continue;
                    if (!"FIELDS".equals(mode) && (item.field.getSourcePath() == null || item.field.getSourcePath().isBlank())) continue;
                    String sourcePath = firstText(item.field.getSourcePath(), item.field.getVarCode());
                    boolean absolute = item.field.getSourcePath() != null && sourcePath != null
                            && (sourcePath.startsWith("$") || sourcePath.matches("(?:body|response|request|authentication|steps|status)(?:[.\\[].*)?"));
                    Object origin = absolute ? response : payload;
                    Object value = readPath(origin, sourcePath);
                    if (value != null || containsPath(origin, sourcePath)) {
                        setPath(values, item.targetPath, value);
                    }
                }
            } catch (RuntimeException error) {
                ExecutionCapacityException capacity = ExecutionCapacityException.find(error);
                if (capacity != null) throw capacity;
                boolean waiting = error instanceof ExternalApiWaitingException
                        || error instanceof com.hengshucredit.rule.core.engine.RuleSuspensionSignal
                        || (error instanceof ExternalApiInvokeService.ApiInvokeException api
                        && "WAIT".equalsIgnoreCase(api.getExceptionStrategy()));
                binding.fields.forEach(item -> {
                    effective.recordSourceState("DATA_OBJECT", item.field.getId(), "OUTCOME",
                            waiting ? "WAITING_EXTERNAL" : "ERROR");
                    effective.recordSourceState("DATA_OBJECT", item.field.getId(), "EXCEPTION", "TRUE");
                });
                if (waiting) {
                    if (error instanceof com.hengshucredit.rule.core.engine.RuleSuspensionSignal) throw error;
                    throw new ExternalApiWaitingException("数据对象外数等待恢复", error);
                }
                if (binding.fields.stream().noneMatch(item -> effective.requiresSourceStatus("DATA_OBJECT", item.field.getId()))) throw error;
            } finally { active.remove(binding.owner.id); if (active.isEmpty()) resolving.remove(); }
            if (effective.getInvocationCache() != null) {
                for (FieldBinding item : binding.fields) {
                    effective.getInvocationCache().rememberFieldResult(
                            "DATA_OBJECT:" + item.field.getId(), readPath(values, item.targetPath));
                }
            }
        }
    }

    /**
     * 只补齐当前引用路径需要的数据。调用入口见 {@code VariableSourceResolver.resolveObjectDependencies}。
     *
     * @param projectId 本次访问资源所属的项目主键
     * @param requiredPaths 必填路径
     * @param values 按字段名或资源键组织的取值
     * @param options 控制本次取值范围、来源和调用缓存的选项
     */
    void resolveReferencedPaths(Long projectId, Set<String> requiredPaths, Map<String, Object> values, VariableResolveOptions options) {
        List<RuleDefinitionInputField> references = new ArrayList<>();
        options.getDerivedReferencePaths().forEach((key, path) -> {
            if (!key.startsWith("DATA_OBJECT:") || present(values, path)) return;
            if (requiredPaths.stream().noneMatch(required -> required.equals(path) || required.startsWith(path + ".") || path.startsWith(required + "."))) return;
            RuleDefinitionInputField direct = new RuleDefinitionInputField();
            direct.setVarId(Long.valueOf(key.substring("DATA_OBJECT:".length()))); direct.setRefType("DATA_OBJECT"); direct.setScriptName(path);
            references.add(direct);
        });
        resolve(projectId, references, values, options, options.getRuntimeSnapshot() == null ? null : options.getRuntimeSnapshot().getDataObjectFields());
    }

    /**
     * 按配置读取整个对象并合并到执行参数。调用入口见 {@code resolve}。
     *
     * @param projectId 本次访问资源所属的项目主键
     * @param object 对象
     * @param values 按字段名或资源键组织的取值
     * @param options 控制本次取值范围、来源和调用缓存的选项
     * @param snapshotFields 快照字段
     */
    public void resolveWholeObject(Long projectId, RuleDataObject object, Map<String, Object> values, VariableResolveOptions options,
                                   List<RuleDataObjectField> snapshotFields) {
        String root = firstText(object.getScriptName(), object.getObjectCode());
        if (root == null || present(values, root) || !supportsSource(object.getSourceType()) || options.isOfflineReplay()
                || options.isSkipApiSources() && "API".equalsIgnoreCase(object.getSourceType())) return;
        var caller = options.getProjectAuthContext();
        if (snapshotFields == null && caller != null && caller.isInstitutionAccess()
                && !caller.allowsDependency(object.getScope(), object.getProjectId()))
            throw new IllegalArgumentException("数据对象超出本次执行范围");
        Set<String> required = options.getRequiredScriptNames();
        if (required != null && required.stream().noneMatch(path -> path != null && (path.equals(root) || path.startsWith(root + ".") || path.startsWith(root + "[")))) return;
        if (options.getInvocationCache() == null) options.setInvocationCache(new VariableResolutionInvocationCache());
        List<RuleDataObjectField> fields = snapshotFields == null ? fieldMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<RuleDataObjectField>()
                        .eq(RuleDataObjectField::getObjectId, object.getId()).eq(RuleDataObjectField::getStatus, 1))
                : snapshotFields.stream().filter(field -> object.getId().equals(field.getObjectId())).toList();
        if (!fields.isEmpty()) {
            List<RuleDefinitionInputField> inputs = new ArrayList<>();
            var fieldsById = DataObjectScriptPath.index(fields);
            for (var field : fields) {
                String path = DataObjectScriptPath.resolve(root, field, fieldsById::get);
                if (path == null) continue;
                RuleDefinitionInputField input = new RuleDefinitionInputField(); input.setVarId(field.getId()); input.setRefType("DATA_OBJECT");
                input.setScriptName(path); inputs.add(input);
            }
            VariableResolveOptions wholeOptions = new VariableResolveOptions();
            org.springframework.beans.BeanUtils.copyProperties(options, wholeOptions);
            wholeOptions.setRequiredScriptNames(Set.of(root));
            resolve(projectId, inputs, values, wholeOptions, snapshotFields);
            return;
        }
        SourceOwner source = new SourceOwner(object.getId(), object.getSourceType(), object.getSourceContent(), root,
                object.getObjectCode(), object.getObjectLabel(), parseJson(object.getSourceContent()));
        Set<Long> active = resolving.get();
        if (!active.add(object.getId())) throw new IllegalArgumentException("数据对象外数依赖存在循环，对象 ID=" + object.getId());
        try {
            if (variableSourceResolver != null) {
                if ("API".equalsIgnoreCase(source.sourceType)) variableSourceResolver.resolveApiDependencies(projectId, source.config, values, options);
                else variableSourceResolver.resolveSqlDependencies(projectId, source.config, values, options);
            }
            Map<String, Object> response = load(projectId, source, values, options);
            ExternalApiConsumerService.recordStatus(response, options, "DATA_OBJECT_ROOT", object.getId());
            setPath(values, root, payload(source, response));
        } finally { active.remove(object.getId()); if (active.isEmpty()) resolving.remove(); }
    }

    /**
     * 定位需要补值的字段。供 {@code resolve} 使用。
     *
     * @param id 目标记录主键
     * @param snapshotFields 快照字段
     * @return 数据对象字段，无可用值时返回 null
     */
    private RuleDataObjectField findField(Long id, List<RuleDataObjectField> snapshotFields) {
        if (snapshotFields != null) {
            for (RuleDataObjectField field : snapshotFields) {
                if (field != null && id.equals(field.getId())) return field;
            }
            return null;
        }
        return fieldMapper == null ? null : fieldMapper.selectById(id);
    }

    /**
     * 确定数据来源配置所属的对象或字段。供 {@code resolve} 使用。
     *
     * @param field 数据对象的字段定义
     * @return 来源配置的归属信息
     */
    private SourceOwner owner(RuleDataObjectField field) {
        if (field.getObjectSourceType() != null || field.getObjectSourceContent() != null) {
            return new SourceOwner(field.getObjectId(), field.getObjectSourceType(),
                    field.getObjectSourceContent(), field.getObjectScriptName(), field.getObjectCode(), null,
                    supportsSource(field.getObjectSourceType()) ? parseJson(field.getObjectSourceContent()) : Map.of());
        }
        RuleDataObject object = field.getObjectId() == null || objectMapper == null
                ? null : objectMapper.selectById(field.getObjectId());
        if (object == null) return null;
        return new SourceOwner(object.getId(), object.getSourceType(), object.getSourceContent(),
                firstText(object.getScriptName(), object.getObjectCode()), object.getObjectCode(),
                object.getObjectLabel(), supportsSource(object.getSourceType()) ? parseJson(object.getSourceContent()) : Map.of());
    }

    /**
     * 调用已绑定的外数或数据库来源。供 {@code resolve} 使用。
     *
     * @param projectId 本次访问资源所属的项目主键
     * @param owner 来源所属主体
     * @param values 按字段名或资源键组织的取值
     * @param options 控制本次取值范围、来源和调用缓存的选项
     * @return 包含{@code rows}字段的映射
     * @throws IllegalStateException 数据对象数据库查询失败
     */
    private Map<String, Object> load(Long projectId, SourceOwner owner, Map<String, Object> values,
                                     VariableResolveOptions options) {
        if ("API".equalsIgnoreCase(owner.sourceType) && externalApiConsumerService != null) {
            Long apiId = longValue(owner.config.get("apiConfigId"));
            if (apiId == null) throw new IllegalArgumentException("数据对象 API 来源缺少 apiConfigId");
            ExternalApiRequestPlan.validateBinding(owner.config);
            return externalApiConsumerService.resolve(projectId, apiId, owner.config, values, options, "DATA_OBJECT:" + owner.id());
        }
        Long datasourceId = longValue(firstNonNull(owner.config.get("dbDatasourceId"), owner.config.get("datasourceId")));
        var caller = options.getProjectAuthContext();
        if (caller != null && caller.isInstitutionAccess() && !"API".equalsIgnoreCase(owner.sourceType))
            variableSourceResolver.authorizedDatabase(datasourceId, options);
        String sql = text(owner.config.get("sql"));
        List<Object> params = "DB".equalsIgnoreCase(owner.sourceType)
                || "DATABASE".equalsIgnoreCase(owner.sourceType)
                ? queryParams(projectId, owner.config.get("params"), values, options) : List.of();
        DatabaseQueryOptions queryOptions = DatabaseQueryOptions.from(owner.config, 1000);
        Map<String, Object> cacheIdentity = new LinkedHashMap<>();
        cacheIdentity.put("projectId", projectId);
        cacheIdentity.put("ownerId", owner.id);
        cacheIdentity.put("sourceType", owner.sourceType);
        cacheIdentity.put("sourceConfig", owner.config);
        cacheIdentity.put("datasourceId", datasourceId);
        cacheIdentity.put("sql", sql);
        cacheIdentity.put("params", params);
        cacheIdentity.put("maxRows", queryOptions.maxRows());
        cacheIdentity.put("queryTimeoutSeconds", queryOptions.queryTimeoutSeconds());
        String key = "DATA_OBJECT_SOURCE:" + owner.id + ":"
                + Sha256Digests.text(CanonicalJson.write(cacheIdentity));
        return options.getInvocationCache().resolve(key, () -> {
            if ("API".equalsIgnoreCase(owner.sourceType)) {
                Long apiId = longValue(owner.config.get("apiConfigId"));
                if (apiId == null) throw new IllegalArgumentException("数据对象 API 来源缺少 apiConfigId");
                ExternalApiRequestPlan.validateBinding(owner.config);
                return externalApiInvokeService.invoke(apiId, values);
            }
            if (datasourceId == null) throw new IllegalArgumentException("数据对象数据库来源缺少 datasourceId");
            if (sql == null) throw new IllegalArgumentException("数据对象数据库来源缺少查询 SQL");
            List<Map<String, Object>> rows;
            try {
                var selected = variableSourceResolver == null ? null
                        : variableSourceResolver.databaseVersion(projectId, datasourceId, owner.config, options);
                rows = dbConnectPools.querySelected(datasourceId, selected, sql, params,
                        queryOptions.maxRows(), queryOptions.queryTimeoutSeconds(), queryOptions.maxContentBytes());
            } catch (Exception e) {
                throw new IllegalStateException("数据对象数据库查询失败：" + e.getMessage(), e);
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("rows", rows == null ? Collections.emptyList() : rows);
            if (rows != null && !rows.isEmpty()) result.putAll(rows.get(0));
            return result;
        });
    }

    /**
     * 提取用于对象映射的响应内容。供 {@code resolve} 使用。
     *
     * @param owner 来源所属主体
     * @param response 本次响应的字段和值
     * @return 载荷，无可用值时返回 null
     */
    private Object payload(SourceOwner owner, Map<String, Object> response) {
        if (response == null) return null;
        if ("DB".equalsIgnoreCase(owner.sourceType) || "DATABASE".equalsIgnoreCase(owner.sourceType)) {
            Object rows = response.get("rows");
            if (rows instanceof List<?> list) return list.isEmpty() ? null : list.get(0);
            return response;
        }
        String path = firstText(text(owner.config.get("resultPath")), "body");
        return ExternalApiConsumerService.select(response, path);
    }

    /**
     * 从已有变量组装查询入参。供 {@code load} 使用。
     *
     * @param projectId 本次访问资源所属的项目主键
     * @param rawParams 原始参数
     * @param values 按字段名或资源键组织的取值
     * @param options 控制本次取值范围、来源和调用缓存的选项
     * @return 本次查询所需的绑定值
     */
    private List<Object> queryParams(Long projectId, Object rawParams, Map<String, Object> values, VariableResolveOptions options) {
        if (rawParams == null || rawParams instanceof List<?> list && list.isEmpty()) return List.of();
        Map<String, String> paths = options.getDerivedReferencePaths();
        if (paths == null) paths = variableService.buildRefScriptNameMap(projectId);
        Map<String, Object> constants = options.getRuntimeSnapshot() != null || variableService == null
                ? Map.of() : variableService.buildRefConstantValueMap(projectId);
        return SqlParameterValues.resolve(rawParams, values, paths, constants);
    }

    /**
     * 判断当前来源类型能否为对象取数。供 {@code owner} 使用。
     *
     * @param sourceType 来源类型，分支判断包括{@code API}、{@code DB}、{@code DATABASE}
     * @return 满足条件时返回 true，否则返回 false
     */
    private boolean supportsSource(String sourceType) {
        return "API".equalsIgnoreCase(sourceType) || "DB".equalsIgnoreCase(sourceType)
                || "DATABASE".equalsIgnoreCase(sourceType);
    }

    /**
     * 判断目标是否为数据对象引用。
     *
     * @param field 规则输入字段契约
     * @return 目标是否为数据对象引用
     */
    private boolean isDataObject(RuleDefinitionInputField field) {
        return field != null && "DATA_OBJECT".equalsIgnoreCase(text(field.getRefType()));
    }

    /**
     * 定位对象取值路径。供 {@code resolve} 使用。
     *
     * @param field 规则输入字段契约
     * @return 对象取值路径
     */
    private String pathOf(RuleDefinitionInputField field) {
        return firstText(field == null ? null : field.getScriptName(), field == null ? null : field.getFieldName());
    }

    /**
     * 解析来源配置或响应中的JSON。供 {@code owner} 使用。
     *
     * @param content 资源内容
     * @return 来源配置或响应中的JSON
     * @throws IllegalArgumentException 数据对象来源配置不是合法 JSON
     */
    private Map<String, Object> parseJson(String content) {
        if (content == null || content.trim().isEmpty()) return new LinkedHashMap<>();
        try { return JSON.parseObject(content); }
        catch (RuntimeException e) { throw new IllegalArgumentException("数据对象来源配置不是合法 JSON", e); }
    }

    /**
     * 选择第一个非空值。供 {@code load} 使用。
     *
     * @param first 优先使用的值
     * @param second 第二个值
     * @return 第一个非空值
     */
    private Object firstNonNull(Object first, Object second) { return first == null ? second : first; }
    /**
     * 将输入转换为长整数。供 {@code load} 使用。
     *
     * @param value 转换前的原始值
     * @return 长整数，无可用值时返回 null
     */
    private Long longValue(Object value) {
        if (value instanceof Number number) return number.longValue();
        if (value == null || text(value) == null) return null;
        try { return Long.valueOf(text(value)); } catch (NumberFormatException e) { return null; }
    }
    /**
     * 将配置标识转为大写以便比较。供 {@code resolve} 使用。
     *
     * @param value 待处理的原值
     * @return 转为大写的配置值
     */
    private String upper(Object value) { return text(value) == null ? "" : text(value).toUpperCase(Locale.ROOT); }
    /**
     * 取得输入的文本表示。供 {@code load} 使用。
     *
     * @param value 待检查或整理的文本，可为空
     * @return 输入的文本表示
     */
    private String text(Object value) { return value == null ? null : text(String.valueOf(value)); }
    /**
     * 取得输入的文本表示。供 {@code load} 使用。
     *
     * @param value 待检查或整理的文本，可为空
     * @return 输入的文本表示
     */
    private String text(String value) { return value == null || value.trim().isEmpty() ? null : value.trim(); }
    /**
     * 按调用方传入的顺序选择首个有效文本。
     *
     * @param values 同一上下文中的值集合
     * @return 按顺序找到的首个有效文本
     */
    private String firstText(String... values) { for (String value : values) if (text(value) != null) return text(value); return null; }
    /**
     * 去除引用表达式外层的模板标记。供 {@code setPath} 使用。
     *
     * @param value 待处理的原值
     * @return 去掉模板标记后的字段路径
     */
    private String stripTemplate(String value) {
        String result = value.trim();
        if (result.startsWith("${") && result.endsWith("}")) return result.substring(2, result.length() - 1).trim();
        if (result.startsWith("$.")) return result.substring(2);
        return result;
    }

    /**
     * 检查是否提供了数据对象来源。供 {@code resolve} 使用。
     *
     * @param values 按字段名或资源键组织的取值
     * @param path 需要定位的路径
     * @return 是否提供了数据对象来源
     */
    private boolean present(Map<String, Object> values, String path) {
        return com.hengshucredit.rule.server.derived.HistoryFieldValues.present(values, path);
    }
    /**
     * 检查调用方是否已显式提供路径。供 {@code resolve} 使用。
     *
     * @param root 遍历的根节点
     * @param path 需要定位的路径
     * @return 调用方是否已显式提供路径
     */
    private boolean containsPath(Object root, String path) {
        return ExternalApiRequestPlan.present(root, path);
    }
    /**
     * 按路径从对象、数组或字段映射中读取目标值。供 {@code resolve} 使用。
     *
     * @param root 遍历的根节点
     * @param path 需要定位的路径
     * @return 路径
     */
    private Object readPath(Object root, String path) {
        return ExternalApiRequestPlan.read(root, path);
    }
    /**
     * 解析路径中的数组下标。
     *
     * @param value 待处理的原值
     * @return 路径中的数组下标，无可用值时返回 null
     */
    private Integer index(String value) { try { return Integer.valueOf(value); } catch (Exception e) { return null; } }
    /**
     * 沿目标路径合并来源值。供 {@code resolve} 使用。
     *
     * @param values 按字段名或资源键组织的取值
     * @param path 需要定位的路径
     * @param payload 载荷
     */
    @SuppressWarnings("unchecked")
    private void mergePath(Map<String, Object> values, String path, Object payload) {
        if (!containsPath(values, path)) { setPath(values, path, copy(payload)); return; }
        Object current = readPath(values, path);
        if (current instanceof Map<?, ?> currentMap && payload instanceof Map<?, ?> payloadMap) {
            setPath(values, path, ExternalApiConsumerService.merge(currentMap, payloadMap));
        }
    }
    /**
     * 递归合并对象属性，避免用来源数据覆盖显式输入。
     *
     * @param target 接收字段的目标对象，原地更新
     * @param source 供读取或转换的源数据
     */
    @SuppressWarnings("unchecked")
    private void mergeMap(Map<String, Object> target, Map<?, ?> source) {
        source.forEach((key, value) -> {
            String name = String.valueOf(key);
            Object existing = target.get(name);
            if (existing instanceof Map<?, ?> && value instanceof Map<?, ?>) mergeMap((Map<String, Object>) existing, (Map<?, ?>) value);
            else if (!target.containsKey(name)) target.put(name, copy(value));
        });
    }
    /**
     * 向目标对象路径写入取值结果。供 {@code resolve} 使用。
     *
     * @param values 按字段名或资源键组织的取值
     * @param path 需要定位的路径
     * @param value 待写入的字段值
     */
    @SuppressWarnings("unchecked")
    private void setPath(Map<String, Object> values, String path, Object value) {
        String[] parts = stripTemplate(path).split("\\.");
        Map<String, Object> current = values;
        for (int i = 0; i < parts.length; i++) {
            if (i == parts.length - 1) { current.put(parts[i], copy(value)); return; }
            Object child = current.get(parts[i]);
            if (!(child instanceof Map<?, ?>)) { child = new LinkedHashMap<String, Object>(); current.put(parts[i], child); }
            current = (Map<String, Object>) child;
        }
    }
    /**
     * 复制对象数据以免改写上游返回值。供 {@code mergeMap} 使用。
     *
     * @param value 待处理的原值
     * @return 独立副本
     */
    @SuppressWarnings("unchecked")
    private Object copy(Object value) {
        if (value instanceof Map<?, ?> map) { Map<String, Object> result = new LinkedHashMap<>(); map.forEach((k, v) -> result.put(String.valueOf(k), copy(v))); return result; }
        if (value instanceof List<?> list) { List<Object> result = new ArrayList<>(); list.forEach(item -> result.add(copy(item))); return result; }
        return value;
    }

    /** 数据对象来源使用的对象绑定。 */
    private static final class ObjectBinding {
        private SourceOwner owner;
        private final List<FieldBinding> fields = new ArrayList<>();
    }
    /**
     * 封装数据对象来源使用的字段绑定。
     *
     * @param field 数据对象的字段定义
     * @param targetPath 目标路径
     */
    private record FieldBinding(RuleDataObjectField field, String targetPath) { }
    /**
     * 封装数据对象来源使用的来源所属主体。
     *
     * @param id 目标记录主键
     * @param sourceType 来源类型
     * @param sourceContent 来源内容
     * @param scriptName 规则脚本中的字段名
     * @param objectCode 对象编码
     * @param objectLabel 对象标签
     * @param config 当前业务配置的字段和值
     */
    private record SourceOwner(Long id, String sourceType, String sourceContent, String scriptName,
                               String objectCode, String objectLabel, Map<String, Object> config) { }
}
