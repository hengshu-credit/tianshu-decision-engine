package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSONPath;
import com.alibaba.qlexpress4.InitOptions;
import com.alibaba.qlexpress4.aparser.QLParser;
import com.alibaba.qlexpress4.aparser.QLParserBaseVisitor;
import com.alibaba.qlexpress4.runtime.function.CustomFunction;
import com.hengshucredit.rule.core.compiler.ConstantValueCodec;
import com.hengshucredit.rule.core.engine.QLExpressEngine;
import com.hengshucredit.rule.core.engine.QLExpressScriptSecurity;
import com.hengshucredit.rule.core.engine.ResourceVersionCall;
import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.core.function.BuiltinFunctionInvoker;
import com.hengshucredit.rule.core.function.ManagedFunctionInvoker;
import com.hengshucredit.rule.model.dto.ResolvedField;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.model.dto.RuleValidationIssue;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelVersion;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService.RuntimeSnapshot;
import com.hengshucredit.rule.server.derived.HistoryFieldValues;
import jakarta.annotation.Resource;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 离线脚本与生产脚本使用不同的运行器。这里不注册来源服务或自定义 Java / Bean 方法，
 * 也不进入生产变量解析器的依赖扩展、懒加载和重试路径。
 */
@Service
public class OfflineRuleRuntime {
    @Resource private RuleVariableService variableService;
    @Resource private RuleModelService modelService;
    @Resource private RuleFunctionService functionService;
    @Resource private FunctionRegistrar functionRegistrar;
    @Resource private ExecutionParameterBinder executionParameterBinder;
    @Resource private OfflineModelExecutor offlineModels;
    @Resource @Lazy private ResourceVersionService resourceVersions;
    @Resource @Lazy private ModelVersionTestService modelVersions;

    private final QLExpressEngine engine = new QLExpressEngine(InitOptions.builder()
            .traceExpression(true).securityStrategy(QLExpressScriptSecurity.standardFunctionWhitelist(false)).build());

    public OfflineRuleRuntime(RuleRuntimeInvoker invoker) {
        var runner = engine.getRunner();
        invoker.registerRuleFunctions(runner);
        for (String name : List.of("isInLists", "listMatch", "isInListsNumber", "listMatchNumber")) {
            runner.addFunction(name, (context, args) -> null);
        }
        runner.addFunction("__offlineListCondition", (context, args) -> false);
    }

    private static final Set<String> CHILD_CALLS = Set.of("executeRule", "executeRuleField",
            "executeRuleById", "executeRuleFieldById", "executeRuleVersionById", "executeRuleVersionFieldById");

    /** 用原脚本的行、列标识实际调用点，最后一个实参求值才记录，未走过的分支不产生调用。 */
    static String withCallSites(QLExpressEngine engine, String script) {
        if (!script.contains("executeRule")) return script;
        var inserts = new TreeMap<Integer, String>();
        engine.getRunner().parseToSyntaxTree(script).accept(new QLParserBaseVisitor<Void>() {
            @Override public Void visitVarIdExpr(QLParser.VarIdExprContext call) {
                if (call.argumentList() != null && CHILD_CALLS.contains(call.varId().getText())) {
                    var args = call.argumentList().expression();
                    if (args.isEmpty()) return super.visitVarIdExpr(call);
                    var last = args.get(args.size() - 1);
                    var token = call.varId().getStart();
                    String site = "QL:" + token.getLine() + ":" + (token.getCharPositionInLine() + 1);
                    inserts.put(last.getStart().getStartIndex(), "__testCallSite(");
                    inserts.put(last.getStop().getStopIndex() + 1, ",'" + site + "')");
                }
                return super.visitVarIdExpr(call);
            }
        });
        var source = new StringBuilder(script);
        inserts.descendingMap().forEach((position, text) -> source.insert(position.intValue(), text));
        return source.toString();
    }

    // 可视化编译器会生成 !isInLists(...) 和 !(listMatch(...))。缺失时正反条件均不命中。
    private static final Pattern LIST_CONDITION = Pattern.compile(
            "'(?:\\\\.|[^'\\\\])*'|\"(?:\\\\.|[^\"\\\\])*\"|//[^\\n]*|/\\*[\\s\\S]*?\\*/"
                    + "|(?:!\\s*(\\(\\s*)?)?\\b(isInLists|listMatch)(?=\\s*\\()");

    private String conditionScript(String script, String modelType) {
        if ("SCRIPT".equalsIgnoreCase(modelType) || !script.contains("isInLists") && !script.contains("listMatch")) return script;
        return LIST_CONDITION.matcher(script).replaceAll(match -> match.group(2) == null
                ? Matcher.quoteReplacement(match.group()) : (match.group(1) == null ? "" : "(") + "__offlineListCondition");
    }

    Row row(RuleTestSchema schema, String traceId, LocalDateTime time) {
        return new Row(schema, traceId, time);
    }

    /** 同一笔订单的子规则、条件分支共享索引及已算过的模型，下一笔重新创建。 */
    final class Row {
        private final String traceId;
        private final LocalDateTime time;
        private final Map<String, String> paths = new LinkedHashMap<>();
        private final Map<String, String> apiFields = new HashMap<>();
        private final Map<String, List<String>> modelIdentities = new HashMap<>();
        private final Map<String, Map<String, Object>> computed = new HashMap<>();
        private final List<RuleValidationIssue> issues = new ArrayList<>();

        Row(RuleTestSchema schema, String traceId, LocalDateTime time) {
            this.traceId = traceId;
            this.time = time;
            for (ResolvedField field : schema.getInputs()) {
                if (field.getRefId() == null) continue;
                String key = field.getRefType() + ":" + field.getRefId();
                String api = key;
                String path = null;
                for (String dependency : field.getDependencies()) {
                    if (dependency.startsWith("VERSION:")) key += "@" + dependency.substring(8);
                    if (dependency.startsWith("API_PATH:")) path = dependency.substring(9);
                    if (dependency.startsWith("EXTERNAL_API:")) api = dependency;
                }
                if (path != null) apiFields.put(api + ":" + path, field.getScriptName());
                else paths.put(key, field.getScriptName());
                if ("MODEL_OUTPUT".equals(field.getRefType())) modelIdentities.put(key, field.getDependencies());
            }
        }

        String traceId() { return traceId; }
        LocalDateTime businessTime() { return time; }

        void attachIssues(RuleResult result) {
            if (issues.isEmpty()) return;
            if (result.getExecutionIssues() != null) issues.addAll(result.getExecutionIssues());
            result.setExecutionIssues(issues);
        }

        RuleResult evaluate(Long projectId, String script, String modelType, RuntimeSnapshot snapshot,
                            Map<String, Object> values, boolean workspace) {
            var request = RuntimeContextBridge.currentContext();
            if (!request.sourceExecutionPolicy().offlineReplay()) throw new IllegalStateException("未建立离线执行上下文");
            List<RuleFunction> functions = snapshot != null ? snapshot.getFunctions() : functionService.listByProject(projectId);
            List<RuleModel> models = snapshot != null ? snapshot.getModels() : modelService.listByProject(projectId);
            List<RuleVariable> variables = snapshot != null ? snapshot.getVariables() : variableService.listByProject(projectId, null);
            Map<String, String> bindings = snapshot == null ? new LinkedHashMap<>() : HistoryFieldValues.frozenPaths(snapshot);
            bindings.putAll(paths);
            for (RuleVariable variable : variables) {
                String name = first(variable.getScriptName(), variable.getVarCode());
                if (name == null) continue;
                if ("CONSTANT".equals(variable.getVarSource())) {
                    Object value = ConstantValueCodec.toRuntimeValue(variable.getVarType(), variable.getDefaultValue());
                    values.put(name, value);
                    request.registerConstant(name, value);
                    bindings.put("CONSTANT:" + variable.getId(), name);
                } else if ("ENGINE".equals(variable.getVarSource())) {
                    values.put(name, request.engineFields().get(variable.getVarCode()));
                } else {
                    String path = paths.get("VARIABLE:" + variable.getId());
                    if (!values.containsKey(name)) values.put(name, HistoryFieldValues.read(values, path));
                }
            }
            Map<String, CustomFunction> calls = new HashMap<>();
            Map<Long, RuleFunction> byId = new HashMap<>();
            for (RuleFunction fn : functions) {
                if (fn.getId() == null) continue;
                byId.put(fn.getId(), fn);
                if (!functionRegistrar.isBuiltin(fn)) continue;
                var builtin = engine.getRunner().getFunction(fn.getFuncCode());
                if (builtin != null) calls.put(ManagedFunctionInvoker.bindingKey(fn.getId()), builtin);
            }
            String source = conditionScript(request.isRuleTraceEnabled() ? withCallSites(engine,script) : script, modelType);
            if (workspace) source = functionRegistrar.buildScriptFunctionPrefix(functions) + "\n" + source;
            try (var ignored = request.bindFunctions(calls);
                 var external = request.bindExternalValueResolver((id, path) -> external(id, path, values));
                 var writes = request.bindListWriteResolver((config, args) -> null);
                 var inputs = new OfflineModelInputs(values, models, bindings, suppliedOutputs(models), computed, issues,
                         executionParameterBinder, modelService, offlineModels,
                         (id, code, args) -> function(byId.get(id), args));
                 var versions = request.bindResourceVersions(call -> version(call, snapshot, projectId, values, inputs))) {
                return engine.execute(engine.prepare(source), inputs, request.isRuleTraceEnabled(), request);
            }
        }

        private Map<String, String> suppliedOutputs(List<RuleModel> models) {
            Map<String, String> supplied = new HashMap<>();
            for (var model : models) {
                if (model.getOutputFields() == null) continue;
                for (var output : model.getOutputFields()) {
                    String key = "MODEL_OUTPUT:" + output.getId();
                    var identity = modelIdentities.get(key);
                    if (identity == null || identity.stream().anyMatch(item ->
                            item.startsWith("MODEL:") && !item.equals("MODEL:" + model.getId())
                            || item.startsWith("MODEL_VERSION:") && !item.equals("MODEL_VERSION:" + model.getCurrentVersion())
                            || item.startsWith("DIGEST:") && !item.equals("DIGEST:" + model.getModelDigest()))) continue;
                    supplied.put(key, paths.get(key));
                }
            }
            return supplied;
        }

        private Object external(Long id, String path, Map<String, Object> values) {
            String field = path.startsWith("$.") ? path.substring(2) : path;
            if (field.startsWith("response.")) field = field.substring("response.".length());
            String prefix = "EXTERNAL_API:" + id + ":";
            String selected = apiFields.get(prefix + field);
            if (selected != null) return HistoryFieldValues.read(values, selected);
            Object body = HistoryFieldValues.read(values, apiFields.get(prefix + "body"));
            if (body == null || !field.startsWith("body.") && !field.startsWith("body[")) return null;
            return ExternalApiConsumerService.select(Map.of("body", body), field);
        }

        private Object function(RuleFunction function, List<Object> arguments) {
            if (function == null) throw new IllegalArgumentException("离线函数引用不存在");
            if (functionRegistrar.isBuiltin(function)) {
                if ("ruleListFunctions".equals(function.getImplBeanName())) return null;
                return BuiltinFunctionInvoker.invoke(function.getFuncCode(), arguments);
            }
            if (!"SCRIPT".equals(function.getImplType())) throw new IllegalArgumentException("离线测试禁止调用自定义原生方法");
            var args = new LinkedHashMap<String, Object>();
            for (int i = 0; i < arguments.size(); i++) args.put("__arg" + i, arguments.get(i));
            String script = functionRegistrar.buildScriptFunctionPrefix(List.of(function))
                    + function.getFuncCode() + "(" + String.join(",", args.keySet()) + ")";
            var result = engine.execute(script, args);
            if (!result.isSuccess()) throw new IllegalArgumentException("离线函数求值失败");
            return result.getResult();
        }

        private Object version(ResourceVersionCall call, RuntimeSnapshot snapshot, Long projectId,
                               Map<String, Object> values, OfflineModelInputs inputs) {
            if (call.statusDimension() != null) return false;
            String key = call.refType() + ":" + call.refId() + "@" + call.versionId();
            Object value = HistoryFieldValues.read(values, paths.get(key));
            if (call.refType().startsWith("MODEL") && paths.containsKey(key) && !HistoryFieldValues.present(values, paths.get(key))) {
                try {
                    var stored = snapshot == null ? resourceVersions.snapshot(call, projectId)
                            : snapshot.getResourceVersions().get(call.bindingKey());
                    if (stored == null) throw new IllegalArgumentException("模型执行快照不可用");
                    var version = stored.getJSONObject("payload").toJavaObject(RuleModelVersion.class);
                    var model = modelVersions.executableModel(version);
                    value = inputs.versionOutput(model, "MODEL".equals(call.refType()) ? null : call.refId());
                } catch (RuntimeException unavailable) {
                    issues.add(RuleValidationIssue.warning("OFFLINE_MODEL_UNAVAILABLE", paths.get(key), "指定模型版本无法离线补算"));
                }
            } else if ("CONSTANT".equals(call.refType()) || "FUNCTION".equals(call.refType())) {
                var stored = snapshot == null ? resourceVersions.snapshot(call, projectId)
                        : snapshot.getResourceVersions().get(call.bindingKey());
                if (stored == null) throw new IllegalArgumentException("未找到选定的离线资源版本");
                var payload = stored.getJSONObject("payload");
                value = "CONSTANT".equals(call.refType())
                        ? ConstantValueCodec.toRuntimeValue(payload.getString("varType"), payload.getString("defaultValue"))
                        : function(payload.toJavaObject(RuleFunction.class), call.arguments());
            }
            return value == null || call.relativePath().isBlank() ? value : JSONPath.eval(value, "$" + call.relativePath());
        }
    }

    static String first(String... values) {
        for (String value : values) if (value != null && !value.isBlank()) return value;
        return null;
    }
}
