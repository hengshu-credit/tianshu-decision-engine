package com.hengshucredit.rule.server.governance;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hengshucredit.rule.model.entity.RuleDbDatasource;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.model.entity.RuleListLibrary;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.model.entity.RuleSftpDatasource;
import com.hengshucredit.rule.server.mapper.RuleDbDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalApiConfigMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleListLibraryMapper;
import com.hengshucredit.rule.server.mapper.RuleSftpDatasourceMapper;
import com.hengshucredit.rule.server.service.DatabaseQueryOptions;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 校验变量的外数、数据库、名单、SFTP 和派生来源，复用相同范围限制构建设计器的可选资源目录。
 */
@Service
public class VariableSourceReferenceValidator {
    private static final Set<String> LIST_COMBINATION_MODES = Set.of(
            "ANY_FIELD_ANY_LIST", "ALL_FIELDS_ANY_LIST",
            "ANY_FIELD_ALL_LISTS", "ALL_FIELDS_ALL_LISTS");
    private static final Set<String> LIST_MATCH_MODES = Set.of(
            "IN_LIST", "NOT_IN_LIST", "CONTAINED_IN_LIST", "NOT_CONTAINED_IN_LIST");
    private static final Set<String> LIST_ITEM_TYPES = Set.of(
            "MOBILE", "ID_CARD", "ADDRESS", "IP", "DEVICE",
            "NAME", "GPS", "EMAIL", "BANK_CARD", "OTHER");
    @Resource
    private com.hengshucredit.rule.server.security.ConsoleAccessGuard accessGuard;

    @Resource private com.hengshucredit.rule.server.mapper.GovernedResourceMapper governedResources;
    @Resource
    private RuleExternalApiConfigMapper apiConfigMapper;

    @Resource
    private RuleExternalDatasourceMapper externalDatasourceMapper;

    @Resource
    private RuleDbDatasourceMapper dbDatasourceMapper;

    @Resource
    private RuleListLibraryMapper listLibraryMapper;

    @Resource
    private RuleSftpDatasourceMapper sftpDatasourceMapper;

    @Resource
    private com.hengshucredit.rule.server.derived.DerivedVariableValidator derivedVariableValidator;
    @Resource private com.hengshucredit.rule.server.service.RuleVariableService variableService;

    /**
     * 按项目范围和查看权限筛选已启用的 API、数据库、名单及 SFTP 来源并排序。
     *
     * @param scope 资源作用范围
     * @param projectId 所属项目主键
     * @return 带生产版本的可选来源目录
     */
    public VariableSourceCatalog catalog(String scope, Long projectId) {
        String normalizedScope = normalizeScope(scope, projectId);
        Map<Long, RuleExternalDatasource> compatibleApiSources = compatibleApiSources(normalizedScope, projectId);

        List<VariableSourceOption> apiOptions = new ArrayList<>();
        for (RuleExternalApiConfig api : availableApis(compatibleApiSources, false)) {
            RuleExternalDatasource source = compatibleApiSources.get(api.getDatasourceId());
            apiOptions.add(new VariableSourceOption(
                    api.getId(), api.getApiCode(), api.getApiName(),
                    source.getScope(), source.getProjectId(),
                    source.getId(), source.getDatasourceName()));
        }

        List<VariableSourceOption> databaseOptions = new ArrayList<>();
        for (RuleDbDatasource datasource : safeList(
                dbDatasourceMapper.selectList(catalogQuery(normalizedScope, projectId,
                        "id", "datasource_code", "datasource_name", "scope", "project_id", "status")))) {
            if (!isEnabled(datasource.getStatus()) || !isCompatible(
                    normalizedScope, projectId,
                    datasource.getScope(), datasource.getProjectId())) {
                continue;
            }
            databaseOptions.add(new VariableSourceOption(
                    datasource.getId(), datasource.getDatasourceCode(),
                    datasource.getDatasourceName(), datasource.getScope(),
                    datasource.getProjectId(), null, null));
        }

        List<VariableSourceOption> listOptions = new ArrayList<>();
        QueryWrapper<RuleListLibrary> listQuery = catalogQuery(normalizedScope, projectId,
                "id", "list_code", "list_name", "scope", "project_id", "status", "list_type");
        for (RuleListLibrary library : safeList(
                listLibraryMapper.selectList(listQuery))) {
            if (!isEnabled(library.getStatus()) || !isCompatible(
                    normalizedScope, projectId,
                    library.getScope(), library.getProjectId())) {
                continue;
            }
            listOptions.add(new VariableSourceOption(
                    library.getId(), library.getListCode(),
                    library.getListName(), library.getScope(),
                    library.getProjectId(), null, null, library.getListType()));
        }

        List<VariableSourceOption> sftpOptions = new ArrayList<>();
        for (RuleSftpDatasource datasource : safeList(sftpDatasourceMapper == null ? null : sftpDatasourceMapper.selectList(
                catalogQuery(normalizedScope, projectId, "id", "datasource_code", "datasource_name", "scope", "project_id", "status")))) {
            if (!isEnabled(datasource.getStatus()) || !isCompatible(normalizedScope, projectId,
                    datasource.getScope(), datasource.getProjectId())) continue;
            sftpOptions.add(new VariableSourceOption(datasource.getId(), datasource.getDatasourceCode(),
                    datasource.getDatasourceName(), datasource.getScope(), datasource.getProjectId(), null, null));
        }

        Comparator<VariableSourceOption> ordering = Comparator
                .comparing((VariableSourceOption option) ->
                        text(option.name()))
                .thenComparing(option -> text(option.code()))
                .thenComparing(VariableSourceOption::id);
        apiOptions.sort(ordering);
        databaseOptions.sort(ordering);
        listOptions.sort(ordering);
        sftpOptions.sort(ordering);
        return new VariableSourceCatalog(
                accessGuard == null || accessGuard.can("datasource:view") ? versionedOptions("EXTERNAL_API", apiOptions) : List.of(),
                accessGuard == null || accessGuard.can("database:view") ? versionedOptions("DATABASE", databaseOptions) : List.of(),
                accessGuard == null || accessGuard.can("list:view") ? versionedOptions("LIST_LIBRARY", listOptions) : List.of(),
                accessGuard == null || accessGuard.can("sftp:view") ? versionedOptions("SFTP", sftpOptions) : List.of());
    }

    /**
     * 按来源主键批量查询生产版本，保持候选项的原有顺序。
     *
     * @param type 治理资源类型
     * @param options 同一类别的候选项列表
     * @return 补齐版本号的来源列表
     */
    private List<VariableSourceOption> versionedOptions(String type, List<VariableSourceOption> options) {
        var versions = governedResources.productionVersions(type, options.stream().map(VariableSourceOption::id).toList());
        return options.stream().map(option -> option.withVersion(versions.get(option.id()))).toList();
    }

    /**
     * 设计器与变量来源复用相同范围，仅返回选择内容所需的元数据，不返回鉴权或样例值。
     *
     * @param projectId 所属项目主键
     * @return 含字符串 ID、生产版本和结果结构的接口列表，无查看权限时为空
     */
    public List<Map<String, Object>> apiReferenceCatalog(Long projectId) {
        if (accessGuard != null && !accessGuard.can("datasource:view")) return List.of();
        var sources = compatibleApiSources(normalizeScope(null, projectId), projectId);
        List<Map<String, Object>> result = new ArrayList<>();
        var apis = availableApis(sources, true);
        var versions = governedResources.productionVersions("EXTERNAL_API", apis.stream().map(RuleExternalApiConfig::getId).toList());
        for (var api : apis) {
            var source = sources.get(api.getDatasourceId());
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("id", String.valueOf(api.getId()));
            metadata.put("displayVersion", versions.get(api.getId()));
            metadata.put("apiCode", api.getApiCode()); metadata.put("apiName", api.getApiName());
            metadata.put("scope", source.getScope()); metadata.put("projectId", source.getProjectId() == null ? null : String.valueOf(source.getProjectId()));
            metadata.put("resultFields", com.hengshucredit.rule.server.service.ExternalApiResponseSchema.catalog(api));
            result.add(metadata);
        }
        result.sort(Comparator.comparing((Map<String, Object> value) -> text((String) value.get("apiName")))
                .thenComparing(value -> text((String) value.get("apiCode"))).thenComparing(value -> (String) value.get("id")));
        return result;
    }

    /**
     * 加载作用范围内启用的外数来源，仅查询筛选所需列。
     *
     * @param scope 资源作用范围
     * @param projectId 所属项目主键
     * @return 以数据源主键索引的可用来源
     */
    private Map<Long, RuleExternalDatasource> compatibleApiSources(String scope, Long projectId) {
        Map<Long, RuleExternalDatasource> sources = new LinkedHashMap<>();
        for (var source : safeList(externalDatasourceMapper.selectList(catalogQuery(scope, projectId,
                "id", "datasource_name", "scope", "project_id", "status")))) {
            if (isEnabled(source.getStatus()) && isCompatible(scope, projectId, source.getScope(), source.getProjectId())) {
                sources.put(source.getId(), source);
            }
        }
        return sources;
    }

    /**
     * 从兼容来源中读取启用的接口，按需查询执行配置以提取结果结构。
     *
     * @param sources 已筛选的数据源索引
     * @param includeSchema 是否需要读取接口结构
     * @return 符合范围及状态限制的接口
     */
    private List<RuleExternalApiConfig> availableApis(Map<Long, RuleExternalDatasource> sources, boolean includeSchema) {
        if (sources.isEmpty()) return List.of();
        QueryWrapper<RuleExternalApiConfig> query = new QueryWrapper<RuleExternalApiConfig>()
                .select(includeSchema
                        ? new String[]{"id", "datasource_id", "api_code", "api_name", "status", "execution_config"}
                        : new String[]{"id", "datasource_id", "api_code", "api_name", "status"})
                .eq("status", 1).in("datasource_id", sources.keySet());
        return safeList(apiConfigMapper.selectList(query)).stream()
                .filter(api -> isEnabled(api.getStatus()) && sources.containsKey(api.getDatasourceId())).toList();
    }

    /**
     * 为来源选择器限制查询列、启用状态和项目范围。
     *
     * @param <T> 业务表实体类型
     * @param scope 资源作用范围
     * @param projectId 所属项目主键
     * @param columns 目录展示所需的列名
     * @return 仅查询全局或当前项目的条件
     */
    private <T> QueryWrapper<T> catalogQuery(String scope, Long projectId, String... columns) {
        return new QueryWrapper<T>().select(columns).eq("status", 1)
                .and(query -> query.eq("scope", "GLOBAL").or().isNull("project_id").or().le("project_id", 0)
                        .or("PROJECT".equals(scope), own -> own.eq("project_id", projectId)));
    }

    /**
     * 按变量来源类型解析配置并检查引用，非外部或派生来源跳过此项。
     *
     * @param variable 待检查的变量定义
     * @return 预检问题列表，通过时为空
     */
    public List<GovernanceIssue> validate(RuleVariable variable) {
        List<GovernanceIssue> issues = new ArrayList<>();
        if (variable == null || !isExternalSource(
                variable.getVarSource())) {
            return issues;
        }
        JSONObject config;
        try {
            config = JSON.parseObject(variable.getSourceConfig());
        } catch (RuntimeException exception) {
            issues.add(issue(variable,
                    "VARIABLE_SOURCE_CONFIG_INVALID",
                    "字段取值配置不是有效 JSON", "$.sourceConfig"));
            return issues;
        }
        if (config == null) {
            issues.add(issue(variable,
                    "VARIABLE_SOURCE_CONFIG_REQUIRED",
                    "请完成字段取值来源配置", "$.sourceConfig"));
            return issues;
        }
        switch (variable.getVarSource()) {
            case "API" -> validateApi(variable, config, issues);
            case "DB" -> validateDatabase(variable, config, issues);
            case "LIST" -> validateLists(variable, config, issues);
            case "SFTP" -> validateSftp(variable, config, issues);
            case "DERIVED" -> {
                try {
                    derivedVariableValidator.validate(variable, config);
                } catch (IllegalArgumentException exception) {
                    issues.add(issue(variable, "VARIABLE_SOURCE_DERIVED_INVALID", exception.getMessage(), "$.sourceConfig"));
                }
            }
            default -> {
            }
        }
        return issues;
    }

    /**
     * 保存变量前执行来源检查，有问题时以首条原因抛出参数异常。
     *
     * @param variable 待检查的变量定义
     */
    public void validateOrThrow(RuleVariable variable) {
        List<GovernanceIssue> issues = validate(variable);
        if (!issues.isEmpty()) {
            throw new IllegalArgumentException(issues.get(0).message());
        }
    }

    /**
     * 核对接口状态、可覆盖参数、请求绑定和所属数据源范围。
     *
     * @param variable 待检查的变量定义
     * @param config 外数 API 取值配置
     * @param issues 接收校验问题的列表
     */
    private void validateApi(RuleVariable variable, JSONObject config,
                             List<GovernanceIssue> issues) {
        Long apiId = longValue(config.get("apiConfigId"));
        if (apiId == null) {
            issues.add(issue(variable,
                    "VARIABLE_SOURCE_REFERENCE_REQUIRED",
                    "请选择外数 API", "$.sourceConfig.apiConfigId"));
            return;
        }
        RuleExternalApiConfig api = apiConfigMapper.selectById(apiId);
        if (api == null) {
            issues.add(issue(variable,
                    "VARIABLE_SOURCE_NOT_FOUND",
                    "所选外数 API 不存在或已删除",
                    "$.sourceConfig.apiConfigId"));
            return;
        }
        if (!isEnabled(api.getStatus())) {
            issues.add(issue(variable,
                    "VARIABLE_SOURCE_DISABLED",
                    "所选外数 API 已停用",
                    "$.sourceConfig.apiConfigId"));
            return;
        }
        if (config.getJSONObject("requestOverrides") != null) {
            try {
                var definition = com.hengshucredit.rule.server.service.ExternalApiRequestPlan.specification(api);
                var fields = com.hengshucredit.rule.server.service.ExternalApiRequestPlan.fields(definition);
                if (definition != null && definition.getJSONArray("requestBranches") != null) {
                    for (Object branch : definition.getJSONArray("requestBranches")) fields.addAll(com.hengshucredit.rule.server.service.ExternalApiRequestPlan.fields(JSON.parseObject(JSON.toJSONString(branch))));
                }
                for (String key : config.getJSONObject("requestOverrides").keySet()) {
                    if (fields.stream().noneMatch(field -> key.equals(field.getString("id")) && field.getBooleanValue("overridable"))) throw new IllegalArgumentException("API 参数不允许覆盖或已被删除: " + key);
                }
                if (variableService != null) com.hengshucredit.rule.server.service.ExternalApiExecutionConfig.bindReferences(config.get("requestOverrides"), variableService.buildRefScriptNameMap(variable.getProjectId()));
            } catch (IllegalArgumentException exception) {
                issues.add(issue(variable, "API_PARAMETER_OVERRIDE_INVALID", exception.getMessage(), "$.sourceConfig.requestOverrides"));
            }
        }
        try {
            com.hengshucredit.rule.server.service.ExternalApiRequestPlan.validateBinding(config);
        } catch (IllegalArgumentException exception) {
            issues.add(issue(variable, "API_BINDING_INVALID", exception.getMessage(), "$.sourceConfig"));
        }
        RuleExternalDatasource source = externalDatasourceMapper
                .selectById(api.getDatasourceId());
        validateResource(variable, source == null ? null : source.getScope(),
                source == null ? null : source.getProjectId(),
                source == null ? null : source.getStatus(),
                source == null, "外数 API 所属数据源",
                "$.sourceConfig.apiConfigId", issues);
    }

    /**
     * 检查查询选项、数据库 ID、连接可用范围及 SQL 是否填写。
     *
     * @param variable 待检查的变量定义
     * @param config 数据库取值配置
     * @param issues 接收校验问题的列表
     */
    private void validateDatabase(RuleVariable variable, JSONObject config,
                                  List<GovernanceIssue> issues) {
        try {
            DatabaseQueryOptions.from(config, 1000);
        } catch (IllegalArgumentException exception) {
            issues.add(issue(variable, "VARIABLE_SOURCE_QUERY_LIMIT_INVALID", exception.getMessage(), "$.sourceConfig"));
        }
        Long datasourceId = longValue(config.get("dbDatasourceId"));
        if (datasourceId == null) {
            datasourceId = longValue(config.get("datasourceId"));
        }
        if (datasourceId == null) {
            issues.add(issue(variable,
                    "VARIABLE_SOURCE_REFERENCE_REQUIRED",
                    "请选择数据库连接",
                    "$.sourceConfig.dbDatasourceId"));
            return;
        }
        RuleDbDatasource datasource = dbDatasourceMapper.selectById(
                datasourceId);
        validateResource(variable,
                datasource == null ? null : datasource.getScope(),
                datasource == null ? null : datasource.getProjectId(),
                datasource == null ? null : datasource.getStatus(),
                datasource == null, "数据库连接",
                "$.sourceConfig.dbDatasourceId", issues);
        if (config.getString("sql") == null
                || config.getString("sql").isBlank()) {
            issues.add(issue(variable,
                    "VARIABLE_SOURCE_SQL_REQUIRED",
                    "请填写只读查询 SQL", "$.sourceConfig.sql"));
        }
    }

    /**
     * 逐项检查名单库身份、组合方式、匹配与返回模式及待匹配内容。
     *
     * @param variable 待检查的变量定义
     * @param config 名单匹配配置
     * @param issues 接收校验问题的列表
     */
    private void validateLists(RuleVariable variable, JSONObject config,
                               List<GovernanceIssue> issues) {
        JSONArray listIds = config.getJSONArray("listIds");
        if (listIds == null || listIds.isEmpty()) {
            issues.add(issue(variable,
                    "VARIABLE_SOURCE_REFERENCE_REQUIRED",
                    "请至少选择一个名单库",
                    "$.sourceConfig.listIds"));
            return;
        }
        for (int index = 0; index < listIds.size(); index++) {
            Long listId = longValue(listIds.get(index));
            if (listId == null) {
                issues.add(issue(variable,
                        "VARIABLE_SOURCE_REFERENCE_INVALID",
                        "名单库引用必须是有效 ID",
                        "$.sourceConfig.listIds[" + index + "]"));
                continue;
            }
            RuleListLibrary library = listLibraryMapper.selectById(
                    listId);
            validateResource(variable,
                    library == null ? null : library.getScope(),
                    library == null ? null : library.getProjectId(),
                    library == null ? null : library.getStatus(),
                    library == null, "名单库",
                    "$.sourceConfig.listIds[" + index + "]", issues);
        }
        String combinationMode = text(config.get("combinationMode")).toUpperCase(java.util.Locale.ROOT);
        if (!LIST_COMBINATION_MODES.contains(combinationMode)) {
            issues.add(issue(variable, "VARIABLE_SOURCE_LIST_COMBINATION_INVALID",
                    "名单组合模式无效", "$.sourceConfig.combinationMode"));
        }
        String matchMode = text(config.get("matchMode")).toUpperCase(java.util.Locale.ROOT);
        if (!LIST_MATCH_MODES.contains(matchMode)) {
            issues.add(issue(variable, "VARIABLE_SOURCE_LIST_MATCH_INVALID",
                    "名单匹配模式无效", "$.sourceConfig.matchMode"));
        }
        String returnMode = text(config.get("returnMode"));
        if (!Set.of("BOOLEAN", "NUMBER").contains(returnMode)) {
            issues.add(issue(variable, "VARIABLE_SOURCE_LIST_RETURN_INVALID",
                    "名单变量返回模式只能是 BOOLEAN 或 NUMBER", "$.sourceConfig.returnMode"));
        }
        JSONArray itemTypes = config.getJSONArray("itemTypes");
        if (itemTypes != null) {
            for (int index = 0; index < itemTypes.size(); index++) {
                String type = text(itemTypes.get(index)).toUpperCase(java.util.Locale.ROOT);
                if (!LIST_ITEM_TYPES.contains(type)) {
                    issues.add(issue(variable, "VARIABLE_SOURCE_LIST_ITEM_TYPE_INVALID",
                            "名单内容类型无效", "$.sourceConfig.itemTypes[" + index + "]"));
                }
            }
        }
        JSONArray operands = config.getJSONArray("queryOperands");
        if (operands == null || operands.isEmpty()) {
            issues.add(issue(variable, "VARIABLE_SOURCE_LIST_QUERY_REQUIRED",
                    "名单变量至少需要一个待匹配内容", "$.sourceConfig.queryOperands"));
        } else {
            for (int index = 0; index < operands.size(); index++) {
                Object raw = operands.get(index);
                if (!(raw instanceof JSONObject operand)) {
                    issues.add(issue(variable, "VARIABLE_SOURCE_LIST_QUERY_INVALID",
                            "待匹配内容必须是表达式对象", "$.sourceConfig.queryOperands[" + index + "]"));
                    continue;
                }
                validateListOperand(variable, operand, "$.sourceConfig.queryOperands[" + index + "]", issues);
            }
        }
    }

    /**
     * 递归检查名单查询表达式的节点类型、引用身份、字段路径与嵌套操作数。
     *
     * @param variable 待检查的变量定义
     * @param operand 待检查的单个操作数
     * @param path 配置字段路径
     * @param issues 接收校验问题的列表
     */
    private void validateListOperand(RuleVariable variable, JSONObject operand,
                                     String path, List<GovernanceIssue> issues) {
        String kind = text(operand.get("kind"));
        if (!Set.of("PATH", "REFERENCE", "LITERAL", "FUNCTION", "OPERATION",
                "ACCESS", "CAST", "ARRAY").contains(kind)) {
            issues.add(issue(variable, "VARIABLE_SOURCE_LIST_QUERY_KIND_INVALID",
                    "名单待匹配表达式类型不支持", path + ".kind"));
            return;
        }
        if ("REFERENCE".equals(kind)
                && (longValue(operand.get("refId")) == null || text(operand.get("refType")).isBlank())) {
            issues.add(issue(variable, "VARIABLE_SOURCE_LIST_QUERY_REFERENCE_INVALID",
                    "名单待匹配引用缺少 refType 或 refId", path));
        }
        if (("PATH".equals(kind) || "REFERENCE".equals(kind))
                && text(operand.get("code")).isBlank() && text(operand.get("value")).isBlank()) {
            issues.add(issue(variable, "VARIABLE_SOURCE_LIST_QUERY_PATH_REQUIRED",
                    "名单待匹配字段路径不能为空", path));
        }
        if ("FUNCTION".equals(kind)) validateListOperandArray(variable, operand.getJSONArray("args"), path + ".args", issues);
        if ("OPERATION".equals(kind)) validateListOperandArray(variable, operand.getJSONArray("terms"), path + ".terms", issues);
        if ("ARRAY".equals(kind)) validateListOperandArray(variable, operand.getJSONArray("items"), path + ".items", issues);
        if ("ACCESS".equals(kind)) {
            Object target = operand.get("target");
            Object accessor = operand.get("accessor");
            if (target instanceof JSONObject child) validateListOperand(variable, child, path + ".target", issues);
            else issues.add(issue(variable, "VARIABLE_SOURCE_LIST_QUERY_INVALID", "访问目标不能为空", path + ".target"));
            if (accessor instanceof JSONObject child) validateListOperand(variable, child, path + ".accessor", issues);
            else issues.add(issue(variable, "VARIABLE_SOURCE_LIST_QUERY_INVALID", "访问索引不能为空", path + ".accessor"));
        }
        if ("CAST".equals(kind) && operand.getJSONObject("operand") != null) {
            validateListOperand(variable, operand.getJSONObject("operand"), path + ".operand", issues);
        }
    }

    /**
     * 检查名单表达式的子项列表并为每个错误保留下标。
     *
     * @param variable 待检查的变量定义
     * @param values 函数实参、运算项或数组元素
     * @param path 配置字段路径
     * @param issues 接收校验问题的列表
     */
    private void validateListOperandArray(RuleVariable variable, JSONArray values,
                                          String path, List<GovernanceIssue> issues) {
        if (values == null || values.isEmpty()) {
            issues.add(issue(variable, "VARIABLE_SOURCE_LIST_QUERY_INVALID",
                    "名单表达式子项不能为空", path));
            return;
        }
        for (int index = 0; index < values.size(); index++) {
            Object raw = values.get(index);
            if (raw instanceof JSONObject child) validateListOperand(variable, child, path + "[" + index + "]", issues);
            else issues.add(issue(variable, "VARIABLE_SOURCE_LIST_QUERY_INVALID",
                    "名单表达式子项必须是对象", path + "[" + index + "]"));
        }
    }

    /**
     * 区分内置收件目录与外部 SFTP，核验远端路径、上传配置、输出格式和重试范围。
     *
     * @param variable 待检查的变量定义
     * @param config SFTP 文件取值配置
     * @param issues 接收校验问题的列表
     */
    private void validateSftp(RuleVariable variable, JSONObject config,
                              List<GovernanceIssue> issues) {
        Long datasourceId = longValue(config.get("sftpDatasourceId"));
        boolean internal = Boolean.TRUE.equals(config.get("engineSftp"));
        if (internal && (datasourceId != null || !text(config.get("fileAddress")).isBlank())) {
            issues.add(issue(variable, "VARIABLE_SOURCE_REFERENCE_INVALID", "内置 SFTP 使用项目收件目录，请由上传方提供文件路径", "$.sourceConfig.remotePath"));
        }
        if (!internal && datasourceId == null) {
            issues.add(issue(variable, "VARIABLE_SOURCE_REFERENCE_REQUIRED", "请选择 SFTP 数据源",
                    "$.sourceConfig.sftpDatasourceId"));
            return;
        }
        if (!internal) {
            RuleSftpDatasource datasource = sftpDatasourceMapper.selectById(datasourceId);
            validateResource(variable, datasource == null ? null : datasource.getScope(),
                    datasource == null ? null : datasource.getProjectId(), datasource == null ? null : datasource.getStatus(),
                    datasource == null, "SFTP数据源", "$.sourceConfig.sftpDatasourceId", issues);
        }
        if (config.get("remotePath") instanceof JSONObject reference) {
            String path = "$.sourceConfig.remotePath";
            if (!"REFERENCE".equals(reference.getString("kind")) || longValue(reference.get("refId")) == null
                    || text(reference.get("refType")).isBlank()) {
                issues.add(issue(variable, "VARIABLE_SOURCE_REFERENCE_REQUIRED", "请选择有效的远端路径字段", path));
            } else {
                try {
                    com.hengshucredit.rule.server.service.ExternalApiExecutionConfig.bindReferences(reference,
                            variableService.buildRefScriptNameMap(variable.getProjectId()));
                } catch (IllegalArgumentException error) {
                    issues.add(issue(variable, "VARIABLE_SOURCE_REFERENCE_INVALID", error.getMessage(), path));
                }
            }
        } else if (config.getString("remotePath") == null || config.getString("remotePath").isBlank()) {
            issues.add(issue(variable, "VARIABLE_SOURCE_PATH_REQUIRED", "请填写远端文件路径",
                    "$.sourceConfig.remotePath"));
        }
        boolean hasFileAddress = config.getString("fileAddress") != null
                && !config.getString("fileAddress").isBlank();
        String uploadPath = config.getString("uploadRemotePath");
        if (hasFileAddress && (uploadPath == null || uploadPath.isBlank())) {
            issues.add(issue(variable, "VARIABLE_SOURCE_UPLOAD_PATH_REQUIRED",
                    "配置业务文件地址时必须填写 SFTP 上传目标路径；未填写时请清空业务文件地址",
                    "$.sourceConfig.uploadRemotePath"));
        }
        validateIntegerRange(variable, config.get("uploadTimeoutMs"), 100, 300000,
                "业务文件上传超时必须在 100 到 300000 毫秒之间", "$.sourceConfig.uploadTimeoutMs", issues);
        String format = config.getString("outputFormat");
        if (format != null && !List.of("TEXT", "BASE64", "JSON").contains(format.toUpperCase())) {
            issues.add(issue(variable, "VARIABLE_SOURCE_FORMAT_INVALID", "SFTP输出格式仅支持 TEXT、BASE64 或 JSON",
                    "$.sourceConfig.outputFormat"));
        }
        validateIntegerRange(variable, config.get("retryCount"), 0, 5,
                "SFTP重试次数必须在 0 到 5 之间", "$.sourceConfig.retryCount", issues);
        validateIntegerRange(variable, config.get("retryBackoffMs"), 0, 60000,
                "SFTP重试退避必须在 0 到 60000 毫秒之间", "$.sourceConfig.retryBackoffMs", issues);
        validateIntegerRange(variable, config.get("cacheSeconds"), 0, 86400,
                "SFTP缓存时长必须在 0 到 86400 秒之间，0 表示不缓存", "$.sourceConfig.cacheSeconds", issues);
        Object multiplier = config.get("retryBackoffMultiplier");
        if (multiplier != null) {
            try {
                double value = Double.parseDouble(String.valueOf(multiplier));
                if (!Double.isFinite(value) || value < 1D || value > 5D) {
                    issues.add(issue(variable, "VARIABLE_SOURCE_RETRY_INVALID",
                            "SFTP退避倍数必须在 1 到 5 之间", "$.sourceConfig.retryBackoffMultiplier"));
                }
            } catch (NumberFormatException e) {
                issues.add(issue(variable, "VARIABLE_SOURCE_RETRY_INVALID",
                        "SFTP退避倍数必须是数字", "$.sourceConfig.retryBackoffMultiplier"));
            }
        }
    }

    /**
     * 按含端点的整数范围检查可选数值设置，未提供时跳过。
     *
     * @param variable 待检查的变量定义
     * @param raw 待解析的配置值
     * @param min 允许的最小值
     * @param max 允许的最大值
     * @param message 问题说明
     * @param path 配置字段路径
     * @param issues 接收校验问题的列表
     */
    private void validateIntegerRange(RuleVariable variable, Object raw, int min, int max,
                                     String message, String path, List<GovernanceIssue> issues) {
        if (raw == null) return;
        try {
            int value = Integer.parseInt(String.valueOf(raw));
            if (value < min || value > max) issues.add(issue(variable, "VARIABLE_SOURCE_RETRY_INVALID", message, path));
        } catch (NumberFormatException e) {
            issues.add(issue(variable, "VARIABLE_SOURCE_RETRY_INVALID", message, path));
        }
    }

    /**
     * 核实目标资源存在、已启用且在变量允许的作用范围内。
     *
     * @param variable 待检查的变量定义
     * @param sourceScope 上游资源范围
     * @param sourceProjectId 上游所属项目主键
     * @param sourceStatus 上游启停状态
     * @param missing 是否未找到上游
     * @param label 提示中展示的来源类别
     * @param path 配置字段路径
     * @param issues 接收校验问题的列表
     */
    private void validateResource(RuleVariable variable,
                                  String sourceScope,
                                  Long sourceProjectId,
                                  Integer sourceStatus,
                                  boolean missing,
                                  String label,
                                  String path,
                                  List<GovernanceIssue> issues) {
        if (missing) {
            issues.add(issue(variable,
                    "VARIABLE_SOURCE_NOT_FOUND",
                    "所选" + label + "不存在或已删除", path));
            return;
        }
        if (!isEnabled(sourceStatus)) {
            issues.add(issue(variable,
                    "VARIABLE_SOURCE_DISABLED",
                    "所选" + label + "已停用", path));
            return;
        }
        String variableScope;
        try {
            variableScope = normalizeScope(variable.getScope(),
                    variable.getProjectId());
        } catch (IllegalArgumentException exception) {
            issues.add(issue(variable,
                    "VARIABLE_SCOPE_INVALID", exception.getMessage(),
                    "$.projectId"));
            return;
        }
        if (!isCompatible(variableScope, variable.getProjectId(),
                sourceScope, sourceProjectId)) {
            issues.add(issue(variable,
                    "VARIABLE_SOURCE_SCOPE_MISMATCH",
                    "所选" + label + "不属于全局或当前项目", path));
        }
    }

    /**
     * 解析作用范围，缺省时由项目 ID 判断，明确的项目范围须具有正数主键。
     *
     * @param scope 资源作用范围
     * @param projectId 所属项目主键
     * @return 全局或项目级范围标记
     */
    private String normalizeScope(String scope, Long projectId) {
        String normalized = scope == null ? "" : scope.trim().toUpperCase();
        if (normalized.isEmpty()) {
            normalized = projectId == null || projectId <= 0
                    ? "GLOBAL" : "PROJECT";
        }
        if (!"GLOBAL".equals(normalized)
                && !"PROJECT".equals(normalized)) {
            throw new IllegalArgumentException("字段作用范围无效");
        }
        if ("PROJECT".equals(normalized)
                && (projectId == null || projectId <= 0)) {
            throw new IllegalArgumentException("项目级字段必须选择项目");
        }
        return normalized;
    }

    /**
     * 限制全局变量仅引用全局来源，项目变量还可引用本项目来源。
     *
     * @param targetScope 变量作用范围
     * @param targetProjectId 变量所属项目主键
     * @param sourceScope 上游资源范围
     * @param sourceProjectId 上游所属项目主键
     * @return 来源可用于目标变量时为 true
     */
    private boolean isCompatible(String targetScope, Long targetProjectId,
                                 String sourceScope, Long sourceProjectId) {
        boolean globalSource = "GLOBAL".equalsIgnoreCase(sourceScope)
                || sourceProjectId == null || sourceProjectId <= 0;
        if ("GLOBAL".equals(targetScope)) {
            return globalSource;
        }
        return globalSource || targetProjectId.equals(sourceProjectId);
    }

    /**
     * 识别需要解析来源配置的变量类别。
     *
     * @param source 变量的来源标识
     * @return 属于接口、数据库、名单、SFTP 或派生变量时为 true
     */
    private boolean isExternalSource(String source) {
        return "API".equals(source) || "DB".equals(source)
                || "LIST".equals(source) || "SFTP".equals(source) || "DERIVED".equals(source);
    }

    /**
     * 按业务表的启停标志过滤来源候选项。
     *
     * @param status 业务表状态值
     * @return 状态值等于一时为 true
     */
    private boolean isEnabled(Integer status) {
        return Integer.valueOf(1).equals(status);
    }

    /**
     * 生成可定位到变量及来源配置路径的校验错误。
     *
     * @param variable 待检查的变量定义
     * @param code 问题编码
     * @param message 问题说明
     * @param path 配置字段路径
     * @return 包含资源及字段位置的校验问题
     */
    private GovernanceIssue issue(RuleVariable variable,
                                  String code, String message,
                                  String path) {
        return GovernanceIssue.error(code, message,
                GovernanceResourceTypes.VARIABLE,
                variable == null ? null : variable.getId(), path);
    }

    /**
     * 读取外部来源的引用主键，兼容数字文本。
     *
     * @param value 待检查的字段值
     * @return 长整型 ID，缺失或非法时为 null
     */
    private Long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    /**
     * 统一空查询结果，保证目录装配可以直接遍历。
     *
     * @param <T> 查询返回的来源实体类型
     * @param values 查询得到的资源列表
     * @return 原始查询结果或空列表
     */
    private <T> List<T> safeList(List<T> values) {
        return values == null ? List.of() : values;
    }

    /**
     * 为候选项排序提供空值安全的名称或编码。
     *
     * @param value 待检查的字段值
     * @return 原文本，null 时为空串
     */
    private String text(String value) {
        return value == null ? "" : value;
    }

    /**
     * 读取来源配置中的类型或模式字段。
     *
     * @param value 待检查的字段值
     * @return 文本表示，空引用返回空串
     */
    private String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
