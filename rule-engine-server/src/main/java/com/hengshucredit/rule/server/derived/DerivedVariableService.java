package com.hengshucredit.rule.server.derived;

import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.server.service.OperandDependencyCollector;
import com.hengshucredit.rule.server.service.OperandValueResolver;
import com.hengshucredit.rule.server.service.RuleFunctionService;
import com.hengshucredit.rule.server.service.RuleVariableService;
import com.hengshucredit.rule.server.service.VariableResolveOptions;
import com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 在当前执行范围内计算表达式和跨进件统计。按稳定主键取值，能够精确覆盖时复用索引计数，其他情况回到历史快照。 */
@Service
public class DerivedVariableService {
    @Resource
    private ApplicationHistoryRepository historyRepository;
    @Resource private IndexedHistoryCount indexedCounts;
    @Value("${rule-engine.search.enabled:false}") private boolean searchEnabled;
    @Resource
    private ExecutionLogHistoryRepository executionLogHistoryRepository;
    @Resource
    private RuleFunctionService functionService;
    @Resource
    private RuleVariableService variableService;
    @Resource
    private com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper dataObjectFieldMapper;

    /**
     * 未传入上下文值时按项目配置解析字段路径。
     *
     * @param projectId 根请求实际执行的项目主键
     * @return 包含对象别名的引用路径表
     */
    public Map<String, String> referencePaths(Long projectId) {
        return referencePaths(projectId, Map.of());
    }

    /**
     * 在处理字段映射前保留数据对象自身的路径。
     *
     * @param projectId 根请求实际执行的项目主键
     * @return 仅包含数据对象字段的原始路径
     */
    public Map<String, String> objectReferencePaths(Long projectId) {
        Map<String, String> result = new LinkedHashMap<>();
        variableService.buildRefScriptNameMap(projectId).forEach((key, path) -> {
            if (key.startsWith("DATA_OBJECT:")) result.put(key, path);
        });
        return result;
    }

    /**
     * 根据变量绑定展开对象字段别名，调用方已显式赋值的对象路径优先。
     *
     * @param projectId 根请求实际执行的项目主键
     * @param values 本次执行上下文中的实际值
     * @return 本次执行应采用的字段读取路径
     */
    public Map<String, String> referencePaths(Long projectId, Map<String, Object> values) {
        Map<String, String> paths = new LinkedHashMap<>(variableService.buildRefScriptNameMap(projectId));
        Map<String, String> original = new LinkedHashMap<>(paths);
        List<Long> ids = paths.keySet().stream().filter(key -> key.startsWith("DATA_OBJECT:"))
                .map(key -> Long.valueOf(key.substring("DATA_OBJECT:".length()))).toList();
        if (!ids.isEmpty()) HistoryFieldValues.applyAliases(paths, dataObjectFieldMapper.selectByIds(ids));
        HistoryFieldValues.preferAssignedObjectPaths(paths, original, values);
        return paths;
    }

    /**
     * 加载引用到的数据对象字段，和变量、模型输出共同确定历史取值资格。
     *
     * @param variables 参与本次执行的变量与常量
     * @param models 包含冻结输出字段的模型集合
     * @param paths 字段类型与主键到执行路径的映射
     * @return 按稳定标识索引的历史字段定义
     */
    public Map<String, HistoricalFieldDefinition> historyDefinitions(List<RuleVariable> variables,
            List<com.hengshucredit.rule.model.entity.RuleModel> models, Map<String, String> paths) {
        List<Long> ids = paths.keySet().stream().filter(key -> key.startsWith("DATA_OBJECT:"))
                .map(key -> Long.valueOf(key.substring("DATA_OBJECT:".length()))).toList();
        var fields = ids.isEmpty() || dataObjectFieldMapper == null ? List.<com.hengshucredit.rule.model.entity.RuleDataObjectField>of()
                : dataObjectFieldMapper.selectByIds(ids);
        return HistoricalFieldDefinition.build(variables, fields, models, paths);
    }

    /**
     * 查询默认支持回溯的请求入参、三方结果和系统字段。
     *
     * @param projectId 根请求实际执行的项目主键
     * @return 无需额外结果记录开关的历史字段
     */
    public Map<String, HistoricalFieldDefinition> historyDefaults(Long projectId) {
        var definitions = historyDefinitions(variableService.listByProject(projectId, null), List.of(), referencePaths(projectId));
        Map<String, HistoricalFieldDefinition> defaults = new LinkedHashMap<>();
        definitions.forEach((key, field) -> {
            if ("INPUT".equals(field.source()) || "API".equals(field.source()) || "ENGINE".equals(field.source())) defaults.put(key, field);
        });
        return defaults;
    }

    /**
     * 以冻结依赖填充路径、历史字段及本次需要的衍生变量，拒绝未建立本地主键映射的导入历史统计。
     *
     * @param options 承载项目授权、执行快照和调用缓存的解析选项
     * @param modelJson 供扫描当前引用的设计内容
     * @param snapshot 已验证的执行制品快照
     */
    public static void prepareSnapshot(VariableResolveOptions options, String modelJson,
                                       ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot) {
        options.setDerivedReferencePaths(HistoryFieldValues.frozenPaths(snapshot));
        options.setDataObjectReferencePaths(new LinkedHashMap<>(snapshot.getReferencePaths()));
        options.setHistoryFieldDefinitions(HistoricalFieldDefinition.build(snapshot.getVariables(),
                snapshot.getDataObjectFields(), snapshot.getModels(), options.getDerivedReferencePaths()));
        java.util.Set<Long> derivedIds = new java.util.HashSet<>();
        snapshot.getVariables().stream().filter(variable -> "DERIVED".equals(variable.getVarSource()))
                .forEach(variable -> derivedIds.add(variable.getId()));
        if (snapshot.isImported() && snapshot.getVariables().stream().anyMatch(variable ->
                "DERIVED".equals(variable.getVarSource()) && "HISTORY".equals(JSON.parseObject(variable.getSourceConfig()).getString("mode")))) {
            throw new IllegalArgumentException("导入制品的历史统计字段尚未建立本地 ID 映射，不能查询本地进件历史");
        }
        if (derivedIds.isEmpty() || modelJson == null) return;
        java.util.Set<String> required = options.getRequiredScriptNames() == null
                ? new java.util.LinkedHashSet<>() : new java.util.LinkedHashSet<>(options.getRequiredScriptNames());
        for (var reference : OperandDependencyCollector.collectReferences(JSON.parse(modelJson))) {
            if ("VARIABLE".equals(reference.getRefType()) && derivedIds.contains(reference.getRefId())) {
                required.add(options.getDerivedReferencePaths().get("VARIABLE:" + reference.getRefId()));
            }
        }
        options.setRequiredScriptNames(required);
    }

    /**
     * 在无需历史字段定义和调用缓存时按上游值计算衍生变量。
     *
     * @param variable 待计算的衍生变量
     * @param values 本次执行上下文中的实际值
     * @param paths 字段类型与主键到执行路径的映射
     * @param functions 按主键索引的已冻结函数，缺省时查询函数服务
     * @return 经变量声明类型校验的结果
     */
    public Object resolve(RuleVariable variable, Map<String, Object> values, Map<String, String> paths,
                          Map<Long, RuleFunction> functions) {
        return resolve(variable, values, paths, functions, null);
    }

    /**
     * 按给定历史字段范围计算变量，缺少查询资格的历史字段会被拒绝。
     *
     * @param variable 待计算的衍生变量
     * @param values 本次执行上下文中的实际值
     * @param paths 字段类型与主键到执行路径的映射
     * @param functions 按主键索引的已冻结函数，缺省时查询函数服务
     * @param definitions 当前快照允许查询的历史字段定义
     * @return 表达式值或历史聚合值
     */
    public Object resolve(RuleVariable variable, Map<String, Object> values, Map<String, String> paths,
                          Map<Long, RuleFunction> functions, Map<String, HistoricalFieldDefinition> definitions) {
        return resolve(variable, values, paths, functions, definitions, null);
    }

    /**
     * 按凭据和根请求限定窗口，复用同次调用的操作数及可合并计数，必要时加载历史快照求值。
     *
     * @param variable 待计算的衍生变量
     * @param values 本次执行上下文中的实际值
     * @param paths 字段类型与主键到执行路径的映射
     * @param functions 按主键索引的已冻结函数，缺省时查询函数服务
     * @param definitions 当前快照允许查询的历史字段定义
     * @param options 承载项目授权、执行快照和调用缓存的解析选项
     * @return 经过结果类型核验的值，无适用数据时可能为空
     */
    public Object resolve(RuleVariable variable, Map<String, Object> values, Map<String, String> paths,
                          Map<Long, RuleFunction> functions, Map<String, HistoricalFieldDefinition> definitions,
                          VariableResolveOptions options) {
        JSONObject config = JSON.parseObject(variable.getSourceConfig());
        DerivedVariableConfig.validate(config);
        Map<String, Object> references = new LinkedHashMap<>();
        paths.forEach((key, path) -> references.put(key, HistoryFieldValues.read(values, path)));
        for (JSONObject input : DerivedVariableConfig.currentInputs(config)) {
            for (var reference : OperandDependencyCollector.collectReferences(input)) {
                if (reference.getVersionId() != null) continue;
                if ("FUNCTION".equals(reference.getRefType())) continue;
                String key = reference.getRefType() + ":" + reference.getRefId();
                DerivedVariableConfig.require(paths.containsKey(key), "衍生上游字段不在当前执行快照中: " + key);
            }
        }
        var caller = options != null && options.getProjectAuthContext() != null
                ? options.getProjectAuthContext() : VariableResolveOptions.currentProjectAuthContext();
        OperandValueResolver.FunctionInvoker invoker = (id, code, args) -> {
            RuleFunction function = functions == null ? functionService.getById(id) : functions.get(id);
            DerivedVariableConfig.require(function != null && Integer.valueOf(1).equals(function.getStatus()), "衍生引用函数不存在或未生效: " + id);
            if (functions == null && caller != null && caller.isInstitutionAccess()
                    && !caller.allowsDependency(function.getScope(), function.getProjectId()))
                throw new IllegalArgumentException("衍生引用函数超出本次执行范围");
            return functionService.invokeSnapshot(function, args);
        };
        Map<JSONObject, Object> inputValues = new LinkedHashMap<>();
        java.util.function.Function<JSONObject, Object> input = operand -> {
            if (!inputValues.containsKey(operand)) inputValues.put(operand, OperandValueResolver.resolve(operand, values, references, invoker));
            return inputValues.get(operand);
        };
        if ("EXPRESSION".equals(config.getString("mode"))) return checkedValue(variable, input.apply(config.getJSONObject("expression")));
        var context = RuntimeContextBridge.currentContext();
        Map<String, Object> root = context.rootRule();
        Long projectId = root.get("projectId") instanceof Number n ? n.longValue() : variable.getProjectId();
        Long rootRuleId = root.get("id") instanceof Number n ? n.longValue() : null;
        String scopeType = config.getString("scope");
        List<Long> ruleIds = "SELECTED_RULES".equals(scopeType) ? DerivedVariableConfig.selectedRuleIds(config)
                : rootRuleId == null ? List.of() : List.of(rootRuleId);
        Long credentialId = caller != null && caller.isInstitutionAccess() ? caller.getAuthId() : null;
        if (credentialId != null) projectId = caller.getExecutionProjectId();
        HistoryScope scope = new HistoryScope(scopeType, projectId, ruleIds, (String) root.get("traceId"), credentialId);
        var window = HistoryWindow.resolve(config, root.isEmpty() ? LocalDateTime.now() : context.startedAt(), input);
        LocalDateTime before = window.before();
        LocalDateTime from = window.from();
        java.util.Set<String> historyKeys = new java.util.LinkedHashSet<>();
        for (JSONObject field : DerivedVariableConfig.historicalFields(config)) {
            String key = DerivedVariableConfig.fieldKey(field);
            historyKeys.add(key);
            if (definitions != null) {
                HistoricalFieldDefinition definition = definitions.get(key);
                DerivedVariableConfig.require(definition != null && definition.queryable(),
                        "历史字段未开启结果记录；默认仅支持请求入参和三方调用结果: " + key);
            }
        }
        HistoryQuery.Row current = null;
        if (before != null && config.getBooleanValue("includeCurrent")
                && (!scope.filtersRules() || rootRuleId != null && scope.ruleIds().contains(rootRuleId))) {
            Map<String, Object> fields = new LinkedHashMap<>();
            for (JSONObject field : DerivedVariableConfig.historicalFields(config)) {
                fields.put(DerivedVariableConfig.fieldKey(field), input.apply(field));
            }
            current = new HistoryQuery.Row(Long.MAX_VALUE, window.entryCutoff(), fields);
        }
        if (searchEnabled && from != null && window.fieldKey() == null && equalityCount(config)) {
            var step = DerivedVariableConfig.objects(config,"steps").get(0);
            var field = DerivedVariableConfig.fieldKey(DerivedVariableConfig.objects(step,"fields").get(0));
            var key = input.apply(DerivedVariableConfig.objects(step,"inputs").get(0));
            Supplier<Map<LocalDateTime,IndexedHistoryCount.Count>> load = () ->
                    executionLogHistoryRepository.searchCounts(scope,before,countWindows(config,options,before,from),field,key);
            IndexedHistoryCount.Count count = null;
            if (definitions == null || !"ENGINE".equals(definitions.get(field).source())) {
                count = options == null || options.getInvocationCache() == null ? load.get().get(from)
                        : options.getInvocationCache().historyFieldCount(new IndexedHistoryCount.Selection(scope,before,null),field,key,from,load);
            }
            if (count != null) {
                long included = current == null ? 0 : (Long) HistoryQuery.evaluate(config,List.of(current),input,invoker);
                recordHistory(variable,config,from,before,count.candidates() + (current == null ? 0 : 1), options);
                return checkedValue(variable,count.matched()+included);
            }
        }
        if (indexedCounts != null && simpleCount(config)) {
            JSONObject geo = config.getJSONObject("geo");
            IndexedHistoryCount.Region region = geo == null ? null : new IndexedHistoryCount.Region(
                    DerivedVariableConfig.fieldKey(geo.getJSONObject("longitudeField")),
                    DerivedVariableConfig.fieldKey(geo.getJSONObject("latitudeField")),
                    HistoryQuery.number(input.apply(geo.getJSONObject("longitude"))).doubleValue(),
                    HistoryQuery.number(input.apply(geo.getJSONObject("latitude"))).doubleValue(),
                    HistoryQuery.number(input.apply(geo.getJSONObject("radiusMeters"))).doubleValue());
            var selection = new IndexedHistoryCount.Selection(scope, before, region);
            Supplier<Map<LocalDateTime, IndexedHistoryCount.Count>> load = () -> {
                var windows = countWindows(config,options,before,from);
                if (searchEnabled) {
                    var counts = region == null ? executionLogHistoryRepository.searchCounts(scope,before,windows,null,null)
                            : executionLogHistoryRepository.spatialCounts(selection,windows);
                    if (!counts.isEmpty()) return counts;
                }
                return indexedCounts.count(selection,windows);
            };
            var count = options == null || options.getInvocationCache() == null ? load.get().get(from)
                    : options.getInvocationCache().historyCount(selection, from, load);
            if (count != null) {
                long currentMatches = current == null ? 0L : (Long) HistoryQuery.evaluate(config, List.of(current), input, invoker);
                recordHistory(variable, config, from, before, count.candidates() + (current == null ? 0 : 1), options);
                return checkedValue(variable, count.matched() + currentMatches);
            }
        }
        List<HistoryQuery.Row> history = List.of();
        if (before != null) {
            LocalDateTime entryFrom = window.fieldKey() == null ? from : null;
            history = executionLogHistoryRepository == null
                    ? historyRepository.query(scope, entryFrom, window.entryCutoff())
                    : executionLogHistoryRepository.query(scope, entryFrom, window.entryCutoff(), historyKeys,
                            definitions == null ? Map.of() : definitions);
            if (window.fieldKey() != null) history = history.stream().filter(window::matches).toList();
            if (current != null) {
                history = new java.util.ArrayList<>(history);
                history.add(current);
            }
        }
        Object result = HistoryQuery.evaluate(config, history, input, invoker);
        recordHistory(variable, config, from, before, history.size(), options);
        return checkedValue(variable, result);
    }

    /**
     * 记录历史候选数、范围和时间窗口，测试解释模式下同步写入来源信息。
     *
     * @param variable 待计算的衍生变量
     * @param config 衍生表达式或历史统计的配置对象
     * @param from 窗口下界，包含该时刻，空表示不设下界
     * @param before 统计窗口上界，不含该时刻
     * @param candidates 本次统计使用的候选进件数
     * @param options 承载项目授权、执行快照和调用缓存的解析选项
     */
    private void recordHistory(RuleVariable variable, JSONObject config, LocalDateTime from, LocalDateTime before, long candidates, VariableResolveOptions options) {
        Map<String, Object> event = new LinkedHashMap<>(Map.of("type", "DERIVED_HISTORY", "variableId", variable.getId() == null ? 0L : variable.getId(),
                "scope", config.getString("scope"), "candidateCount", candidates, "windowUnit", config.getString("windowUnit")));
        if (from != null) event.put("from", from.toString());
        if (before != null) event.put("before", before.toString());
        if (DerivedVariableConfig.windowField(config) != null) event.put("timeField", DerivedVariableConfig.fieldKey(DerivedVariableConfig.windowField(config)));
        event.put("includeCurrent", config.getBooleanValue("includeCurrent"));
        if (options != null && options.isExplainTestValue()) {
            for (String key : List.of("scope", "candidateCount", "from", "before", "windowUnit", "includeCurrent")) {
                if (event.containsKey(key)) options.recordSourceState("VARIABLE", variable.getId(), key, event.get(key));
            }
        }
        RuntimeContextBridge.addTraceEvent(event);
    }

    /**
     * 检查能否按进件时间窗口直接计数，排除逐主体取最新、复杂关联或过滤。
     *
     * @param config 衍生表达式或历史统计的配置对象
     * @return 是否可尝试简单计数路径
     */
    private static boolean simpleCount(JSONObject config) {
        return "HISTORY".equals(config.getString("mode")) && "COUNT".equals(config.getString("aggregate"))
                && !"ALL".equals(config.getString("windowUnit")) && !"FIELD".equals(config.getString("timeSource"))
                && !"LATEST_PER_SUBJECT".equals(config.getString("recordMode"))
                && DerivedVariableConfig.objects(config,"steps").isEmpty() && DerivedVariableConfig.objects(config,"filters").isEmpty();
    }

    /**
     * 识别一次单字段等值关联且没有其他过滤的计数任务。
     *
     * @param config 衍生表达式或历史统计的配置对象
     * @return 是否适用基于字段匹配的查询
     */
    private static boolean equalityCount(JSONObject config) {
        if (!"HISTORY".equals(config.getString("mode")) || !"COUNT".equals(config.getString("aggregate"))
                || "ALL".equals(config.getString("windowUnit")) || "FIELD".equals(config.getString("timeSource"))
                || "LATEST_PER_SUBJECT".equals(config.getString("recordMode"))
                || config.getJSONObject("geo") != null || !DerivedVariableConfig.objects(config,"filters").isEmpty()) return false;
        var steps = DerivedVariableConfig.objects(config,"steps");
        if (steps.size()!=1) return false;
        var step = steps.get(0);
        var inputs = DerivedVariableConfig.objects(step,"inputs");
        return inputs.size()==1 && ("LITERAL".equals(inputs.get(0).getString("kind")) || "REFERENCE".equals(inputs.get(0).getString("kind")))
                && DerivedVariableConfig.objects(step,"fields").size()==1 && DerivedVariableConfig.objects(step,"filters").isEmpty();
    }

    /**
     * 从同次执行中合并范围、关联与地理配置相同的统计窗口。
     *
     * @param config 衍生表达式或历史统计的配置对象
     * @param options 承载项目授权、执行快照和调用缓存的解析选项
     * @param before 统计窗口上界，不含该时刻
     * @param from 窗口下界，包含该时刻，空表示不设下界
     * @return 包含当前起点在内的至多32个窗口起点
     */
    private static List<LocalDateTime> countWindows(JSONObject config, VariableResolveOptions options,
                                                     LocalDateTime before, LocalDateTime from) {
        var windows = new java.util.LinkedHashSet<LocalDateTime>();
        windows.add(from);
        if (options != null && options.getRuntimeSnapshot() != null) {
            List<RuleVariable> variables = options.getInvocationCache() == null ? List.of() : options.getInvocationCache().rootVariables();
            if (variables.isEmpty()) variables = options.getRuntimeSnapshot().getVariables();
            for (RuleVariable other : variables) {
                if (!"DERIVED".equals(other.getVarSource())) continue;
                var candidate = JSON.parseObject(other.getSourceConfig());
                if (candidate != null && (simpleCount(candidate) || equalityCount(candidate))
                        && DerivedVariableConfig.objects(candidate,"steps").equals(DerivedVariableConfig.objects(config,"steps"))
                        && java.util.Objects.equals(candidate.get("geo"),config.get("geo"))
                        && java.util.Objects.equals(candidate.get("scope"),config.get("scope"))
                        && java.util.Objects.equals(candidate.get("ruleIds"), config.get("ruleIds"))) {
                    windows.add(historyStart(before,candidate.getLongValue("window"),candidate.getString("windowUnit")));
                    if (windows.size() == 32) break;
                }
            }
        }
        return List.copyOf(windows);
    }

    /**
     * 按窗口单位从截止时间回推，日历日包括截止日期并取首日零点。
     *
     * @param before 统计窗口上界，不含该时刻
     * @param window 窗口长度
     * @param unit 分钟小时天或日历日等单位
     * @return 窗口起始时刻
     */
    static LocalDateTime historyStart(LocalDateTime before, long window, String unit) {
        return switch (unit) {
            case "MINUTE" -> before.minusMinutes(window);
            case "HOUR" -> before.minusHours(window);
            case "CALENDAR_DAY" -> before.toLocalDate().minusDays(window - 1).atStartOfDay();
            default -> before.minusDays(window);
        };
    }

    /**
     * 按声明类型核对结果，类型不匹配时要求显式转换。
     *
     * @param variable 待计算的衍生变量
     * @param value 表达式或聚合返回值
     * @return 符合类型的原始结果或空值
     */
    private Object checkedValue(RuleVariable variable, Object value) {
        if (value == null) return null;
        String type = variable.getVarType() == null ? "OBJECT" : variable.getVarType();
        boolean valid = switch (type) {
            case "NUMBER", "DOUBLE", "INTEGER", "INT", "LONG", "FLOAT", "DECIMAL", "PROBABILITY" -> value instanceof Number;
            case "STRING", "ENUM" -> value instanceof String;
            case "BOOLEAN" -> value instanceof Boolean;
            case "LIST", "ARRAY", "VECTOR" -> value instanceof java.util.Collection<?> || value.getClass().isArray();
            case "MAP", "OBJECT" -> value instanceof Map<?, ?>;
            case "DATE", "DATETIME" -> value instanceof String || value instanceof java.time.temporal.TemporalAccessor || value instanceof java.util.Date;
            default -> false;
        };
        DerivedVariableConfig.require(valid, "衍生结果与字段类型 " + type + " 不一致，请调整表达式或使用显式类型转换");
        return value;
    }
}
