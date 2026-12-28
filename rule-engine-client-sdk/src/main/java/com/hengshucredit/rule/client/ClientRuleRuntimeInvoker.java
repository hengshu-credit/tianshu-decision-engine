package com.hengshucredit.rule.client;

import com.alibaba.fastjson.JSONObject;
import com.alibaba.qlexpress4.Express4Runner;
import com.hengshucredit.rule.client.cache.CachedRule;
import com.hengshucredit.rule.client.cache.L1MemoryCache;
import com.hengshucredit.rule.client.sync.HttpSyncClient;
import com.hengshucredit.rule.client.function.ClientFunctionRegistrar;
import com.hengshucredit.rule.core.engine.InputFieldValidator;
import com.hengshucredit.rule.core.engine.InputParameterBinder;
import com.hengshucredit.rule.core.engine.QLExpressEngine;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.core.engine.RuleTerminationResultCollector;
import com.hengshucredit.rule.core.engine.RuleTerminationSignal;
import com.hengshucredit.rule.core.trace.TraceIdGenerator;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleTraceFrame;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * 将规则间调用注册到本机脚本引擎。在一次根执行内复用已选子规则版本，并在返回时恢复上层函数、条件和追踪状态。
 */
class ClientRuleRuntimeInvoker {

    private static final Logger log = LoggerFactory.getLogger(ClientRuleRuntimeInvoker.class);
    private static final Class<?>[] ONE_STRING = new Class<?>[]{String.class};
    private static final Class<?>[] TWO_STRINGS = new Class<?>[]{String.class, String.class};
    private static final Class<?>[] NO_ARGS = new Class<?>[]{};

    private final InputParameterBinder parameterBinder = new InputParameterBinder();
    private final L1MemoryCache l1Cache;
    private final HttpSyncClient httpSyncClient;
    private final QLExpressEngine engine;
    private final RuleEngineClientConfig config;
    private final Function<String, CachedRule> codeRuleLoader;
    private final ClientFunctionRegistrar functionRegistrar;
    private final AtomicBoolean registered = new AtomicBoolean(false);
    private final ThreadLocal<ExecutionFrame> currentFrame = new ThreadLocal<>();

    /**
     * 为子规则调用配置独立的缓存查询和回源流程。
     *
     * @param l1Cache 本机规则缓存
     * @param httpSyncClient 缓存未命中时的同步客户端
     * @param engine 执行子规则的引擎
     * @param config 项目身份和追踪默认值
     */
    ClientRuleRuntimeInvoker(L1MemoryCache l1Cache, HttpSyncClient httpSyncClient,
                             QLExpressEngine engine, RuleEngineClientConfig config) {
        this(l1Cache, httpSyncClient, engine, config, null, null);
    }

    /**
     * 接入根规则使用的按编码加载函数，使并发调用可以共享同一次回源。
     *
     * @param l1Cache 本机规则缓存
     * @param httpSyncClient 按定义和版本绑定拉取规则的客户端
     * @param engine 执行子规则的引擎
     * @param config 项目身份和追踪默认值
     * @param codeRuleLoader 可选加载函数，传 null 时自行查缓存和回源
     * @param functionRegistrar 按执行固定远端函数，独立调用器可不配置
     */
    ClientRuleRuntimeInvoker(L1MemoryCache l1Cache, HttpSyncClient httpSyncClient,
                             QLExpressEngine engine, RuleEngineClientConfig config,
                             Function<String, CachedRule> codeRuleLoader, ClientFunctionRegistrar functionRegistrar) {
        this.l1Cache = l1Cache;
        this.httpSyncClient = httpSyncClient;
        this.engine = engine;
        this.config = config;
        this.codeRuleLoader = codeRuleLoader;
        this.functionRegistrar = functionRegistrar;
    }

    record Selection(CachedRule rule, ClientFunctionRegistrar.RemoteSnapshot functions) {
        ClientFunctionRegistrar.Binding bind() {
            return functions == null ? null : functions.bind();
        }
    }

    /** 在回源前后核对同一目录。若跨过发布点，只重选规则，不重放已经开始的执行。 */
    Selection select(java.util.function.Supplier<CachedRule> load) {
        if (functionRegistrar == null) return new Selection(load.get(), null);
        for (int attempt = 0; attempt < 3; attempt++) {
            var before = functionRegistrar.remoteSnapshot();
            var rule = load.get();
            if (before == functionRegistrar.remoteSnapshot()) return new Selection(rule, before);
        }
        throw new IllegalStateException("规则加载期间函数目录持续变更，请重试");
    }

    /**
     * 为脚本注册子规则、字段读取和全链终止函数。同一实例只注册一次，失败时允许重试。
     *
     * @param runner 本机执行引擎的 QLExpress 运行器
     */
    void register(Express4Runner runner) {
        if (runner == null || !registered.compareAndSet(false, true)) {
            return;
        }
        try {
            runner.addFunctionOfServiceMethod("executeRule", this, "executeRule", ONE_STRING);
            runner.addFunctionOfServiceMethod("executeRuleField", this, "executeRuleField", TWO_STRINGS);
            runner.addFunctionOfServiceMethod("executeRuleById", this, "executeRuleById", ONE_STRING);
            runner.addFunctionOfServiceMethod("executeRuleFieldById", this, "executeRuleFieldById", TWO_STRINGS);
            runner.addFunctionOfServiceMethod("executeRuleVersionById", this, "executeRuleVersionById", TWO_STRINGS);
            runner.addFunctionOfServiceMethod("executeRuleVersionFieldById", this, "executeRuleVersionFieldById", new Class<?>[]{String.class, String.class, String.class});
            runner.addFunctionOfServiceMethod("terminateAllRules", this, "terminateAllRules", NO_ARGS);
        } catch (Exception e) {
            registered.set(false);
            log.warn("Register client rule runtime functions failed: {}", e.getMessage());
        }
    }

    /** 新协议按已发布字段绑定并校验，再交给同一份根、子规则共享的可写上下文。 */
    @SuppressWarnings("unchecked")
    Object bindRootInputs(CachedRule rule, Object input) {
        var fields = rule.getInputFields();
        if (fields == null) return input; // 旧服务端没有下发入参声明。
        try {
            Object raw = input == null || input instanceof Map ? input : JSONObject.toJSON(input);
            if (raw != null && !(raw instanceof Map)) throw new IllegalArgumentException("规则输入必须是对象");
            var values = parameterBinder.bindRuleInputsPreservingMissing(fields, (Map<String, Object>) raw);
            var violations = new java.util.ArrayList<String>();
            for (var field : fields) {
                InputFieldValidator.validate(field, field.getValidations(), values,
                        (path, validation, message) -> violations.add(message));
            }
            if (!violations.isEmpty())
                throw new PlatformException(PlatformCode.PARAMETER_INVALID, String.join("；", violations));
            return values;
        } catch (IllegalArgumentException invalid) {
            throw new PlatformException(PlatformCode.PARAMETER_INVALID, invalid.getMessage(), invalid);
        }
    }

    /**
     * 按编码解析根规则并进入执行作用域，执行结束后调用 exit。
     *
     * @param ruleCode 根规则调用编码
     * @param context 根规则与子规则共享的参数对象
     * @throws IllegalArgumentException 未找到规则
     */
    void enter(String ruleCode, Object context) {
        CachedRule cached = getCachedRule(ruleCode);
        if (cached == null) {
            throw new IllegalArgumentException("调用规则不存在或未同步: " + ruleCode);
        }
        enter(cached, context);
    }

    /**
     * 使用客户端默认追踪开关进入根规则执行作用域。
     *
     * @param rule 已选定版本的根规则
     * @param context 本次执行共享的参数对象
     */
    void enter(CachedRule rule, Object context) {
        enter(rule, context, config.isTraceEnabled());
    }

    /**
     * 根规则执行前安装请求上下文、冻结函数、写入目标和追踪监听器，调用方须在 finally 中调用 exit。
     *
     * @param rule 决定根输出字段与函数绑定的规则
     * @param context 根规则与子规则共享的参数对象
     * @param traceEnabled 本次请求是否保留表达式追踪
     */
    void enter(CachedRule rule, Object context, boolean traceEnabled) {
        ExecutionFrame frame = new ExecutionFrame();
        frame.traceEnabled = traceEnabled;
        frame.currentRule = rule;
        frame.context = context;
        frame.rootOutputScriptNames = rule == null || rule.getOutputScriptNames() == null
                ? Collections.<String>emptyList() : rule.getOutputScriptNames();
        frame.rootTrace = createTraceFrame(rule, null);
        frame.traceStack.addLast(frame.rootTrace);
        if (rule != null && hasText(rule.getRuleCode())) {
            frame.stack.addLast(rule.getRuleCode());
        }
        currentFrame.set(frame);
        frame.contextScope = RuntimeContextBridge.install(frame.requestContext);
        frame.functionScope = frame.requestContext.bindFunctions(rule == null ? null : rule.getPreparedFunctions());
        RuntimeContextBridge.bind(this::writeRuntimeValue);
        RuntimeContextBridge.bindTraceEventListener(event -> {
            RuleTraceFrame currentTrace = frame.traceStack.peekLast();
            if (currentTrace != null) {
                currentTrace.getEvents().add(event);
            }
        });
        setRuleContext(rule, frame.rootTrace.getTraceId());
    }

    /**
     * 在退出作用域前补齐根结果的追踪号，并按请求开关合并或清除表达式追踪。
     *
     * @param result 接收追踪信息的执行结果，原地更新
     */
    void completeRoot(RuleResult result) {
        ExecutionFrame frame = currentFrame.get();
        if (frame == null || result == null) {
            return;
        }
        // 执行身份与表达式追踪开关独立，日志补报复用同一次执行的 traceId。
        result.setTraceId(frame.rootTrace.getTraceId());
        if (frame.traceEnabled) {
            frame.rootTrace.setExpressionTrace(result.getTraces() == null
                    ? Collections.<Object>emptyList() : result.getTraces());
            frame.rootTrace.setStatus(result.isSuccess() ? "SUCCESS" : "FAILED");
            frame.rootTrace.setDurationMs(result.getExecuteTimeMs());
            result.setTraces(Collections.<Object>singletonList(frame.rootTrace));
        } else {
            result.setTraces(null);
        }
    }

    /**
     * 在 enter 与 exit 之间取得子调用共享的请求状态。
     *
     * @return 当前线程执行帧中的请求上下文
     */
    com.hengshucredit.rule.core.engine.RequestContext requestContext() {
        return currentFrame.get().requestContext;
    }

    /**
     * 结束根规则执行，依次恢复函数和上下文绑定并清除线程中的执行帧。
     */
    void exit() {
        ExecutionFrame frame = currentFrame.get();
        if (frame != null) {
            frame.functionScope.close();
            frame.contextScope.close();
        }
        currentFrame.remove();
    }

    /**
     * 供未导入的脚本按调用编码执行子规则。
     *
     * @param ruleCode 子规则调用编码
     * @return 子规则返回的业务结果
     */
    public Object executeRule(String ruleCode) {
        return doExecuteRule(ruleCode);
    }

    /**
     * 在当前请求内按定义 ID 解析并固定首次选中的最新版。
     *
     * @param ruleId 子规则定义 ID 的十进制文本
     * @return 子规则返回的业务结果
     */
    public Object executeRuleById(String ruleId) { return executeVersion(ruleId, null); }
    /**
     * 供脚本显式执行某个业务版本。
     *
     * @param ruleId 子规则定义 ID 文本
     * @param bindingId 版本绑定 ID 文本
     * @return 指定版本返回的业务结果
     */
    public Object executeRuleVersionById(String ruleId, String bindingId) { return executeVersion(ruleId, bindingId); }
    /**
     * 执行按定义 ID 选取的最新版并读取单个输出。
     *
     * @param ruleId 子规则定义 ID 文本
     * @param field 结果映射中的字段名
     * @return 字段值，字段缺失或结果非映射时为 null
     */
    public Object executeRuleFieldById(String ruleId, String field) { return output(executeVersion(ruleId, null), field); }
    /**
     * 执行固定版本并读取单个输出。
     *
     * @param ruleId 子规则定义 ID 文本
     * @param bindingId 版本绑定 ID 文本
     * @param field 结果映射中的字段名
     * @return 字段值，字段缺失或结果非映射时为 null
     */
    public Object executeRuleVersionFieldById(String ruleId, String bindingId, String field) { return output(executeVersion(ruleId, bindingId), field); }
    /**
     * 从子规则的映射结果读取指定输出，不对标量做属性反射。
     *
     * @param value 子规则业务结果
     * @param field 原始字段名
     * @return 命中的字段值，无法读取时为 null
     */
    private Object output(Object value, String field) { return value instanceof Map<?, ?> map ? map.get(field) : null; }
    /**
     * 先映射导入制品的资源 ID，再按定义与绑定在本次请求内复用首次解析的规则。
     *
     * @param rawId 脚本记录的规则定义 ID
     * @param rawBinding 版本绑定 ID，null 表示最新版
     * @return 选定子规则的业务结果
     * @throws IllegalStateException 缺少执行作用域或导入绑定
     * @throws IllegalArgumentException ID 非法或指定版本不可用
     */
    private Object executeVersion(String rawId, String rawBinding) {
        Long id = positiveId(rawId), binding = rawBinding == null ? null : positiveId(rawBinding);
        ExecutionFrame frame = currentFrame.get();
        if (frame == null) throw new IllegalStateException("规则调用只能在执行期间使用");
        if (frame.currentRule != null && frame.currentRule.isImported()) {
            Map<String, Long> bindings = frame.currentRule.getImportBindings();
            Long mappedId = bindings == null ? null : bindings.get("RULE:" + id);
            if (mappedId == null) throw new IllegalStateException("导入制品缺少规则 ID 绑定");
            id = mappedId;
            if (binding != null) {
                binding = bindings.get("RULE_VERSION:" + binding);
                if (binding == null) throw new IllegalStateException("导入制品缺少指定版本绑定");
            }
        }
        String key = id + ":" + (binding == null ? "LATEST" : binding);
        Long definitionId = id, bindingId = binding;
        Selection selected = frame.resolvedRules.computeIfAbsent(key, ignored -> select(() -> {
            var cached = l1Cache.getById(definitionId, bindingId);
            if (cached != null) return cached;
            var loaded = l1Cache.loadById(definitionId, bindingId, httpSyncClient::fetchRuleById);
            if (loaded == null) throw new IllegalArgumentException("指定规则版本不存在或不可访问: " + key);
            return loaded;
        }));
        return doExecuteRule(selected.rule().getRuleCode(), selected);
    }
    /**
     * 校验脚本传来的资源标识，拒绝零、符号和前导零。
     *
     * @param id 规则定义或版本绑定的 ID 文本
     * @return 正整数主键
     * @throws IllegalArgumentException 格式不合法或超出 long 范围
     */
    private static Long positiveId(String id) {
        if (id == null || !id.matches("[1-9][0-9]*")) throw new IllegalArgumentException("规则或版本 ID 无效");
        return Long.valueOf(id);
    }

    /**
     * 按调用编码执行子规则，按需读取单个输出字段。
     *
     * @param ruleCode 子规则调用编码
     * @param outputField 字段名，空白表示保留整个结果
     * @return 完整结果或指定字段值，无法提取时为 null
     */
    public Object executeRuleField(String ruleCode, String outputField) {
        Object result = doExecuteRule(ruleCode);
        if (!hasText(outputField) || result == null) {
            return result;
        }
        if (result instanceof Map) {
            return ((Map<?, ?>) result).get(outputField);
        }
        if (result instanceof JSONObject) {
            return ((JSONObject) result).get(outputField);
        }
        return null;
    }

    /**
     * 由脚本请求提前结束整条规则调用链。
     *
     * @return 仅用于匹配脚本函数签名，调用总会抛出信号或异常
     * @throws RuleTerminationSignal 通知根执行入口收集输出
     * @throws IllegalStateException 当前没有正在执行的规则
     */
    public Object terminateAllRules() {
        if (currentFrame.get() == null) {
            throw new IllegalStateException("terminateAllRules 只能在规则执行过程中调用");
        }
        throw new RuleTerminationSignal();
    }

    /**
     * 整条调用链提前结束时，从共享参数对象按根规则的输出声明收集已有值。
     *
     * @return 根规则输出映射，无执行帧时为空
     */
    @SuppressWarnings("unchecked")
    Map<String, Object> collectTerminationResult() {
        ExecutionFrame frame = currentFrame.get();
        if (frame == null) {
            return Collections.emptyMap();
        }
        Map<String, Object> values;
        if (frame.context instanceof Map) {
            values = (Map<String, Object>) frame.context;
        } else {
            values = JSONObject.parseObject(JSONObject.toJSONString(frame.context));
        }
        return RuleTerminationResultCollector.collect(values, frame.rootOutputScriptNames);
    }

    /**
     * 对按编码调用的脚本检查导入限制，再进入子规则执行流程。
     *
     * @param ruleCode 子规则调用编码
     * @return 子规则业务结果
     * @throws IllegalStateException 导入制品未使用显式 ID 绑定
     */
    private Object doExecuteRule(String ruleCode) {
        ExecutionFrame frame = currentFrame.get();
        if (frame != null && frame.currentRule != null && frame.currentRule.isImported())
            throw new IllegalStateException("导入制品的规则调用必须使用显式 ID 绑定");
        return doExecuteRule(ruleCode, null);
    }
    /**
     * 检查循环和本机执行能力，切换子规则函数及追踪作用域。结束时恢复父规则和已命中条件。
     *
     * @param ruleCode 用于循环检测和追踪的子规则编码
     * @param selected 按 ID 已确定的版本，null 时按编码加载
     * @return 子规则返回的业务结果
     * @throws IllegalStateException 缺少执行帧、发生循环、依赖服务端或子规则执行失败
     * @throws RuleTerminationSignal 子规则要求终止整条调用链
     */
    private Object doExecuteRule(String ruleCode, Selection selected) {
        if (!hasText(ruleCode)) {
            throw new IllegalArgumentException("调用规则编码不能为空");
        }
        ExecutionFrame frame = currentFrame.get();
        if (frame == null) {
            throw new IllegalStateException("executeRule 只能在规则执行过程中调用");
        }
        if (frame.stack.contains(ruleCode)) {
            throw new IllegalStateException("规则调用存在循环: " + buildCyclePath(frame.stack, ruleCode));
        }
        if (selected == null) selected = select(() -> getCachedRule(ruleCode));
        CachedRule cached = selected.rule();
        if (cached == null) {
            throw new IllegalArgumentException("调用规则不存在或未同步: " + ruleCode);
        }
        if (cached.isRequiresServerExecution()) {
            throw new IllegalStateException("子规则依赖服务端运行能力，当前为本地纯计算模式；请配置 serverSideExecution=true"
                    + (cached.getServerExecutionReason() == null || cached.getServerExecutionReason().isBlank()
                    ? "" : "（" + cached.getServerExecutionReason() + "）"));
        }
        RuleTraceFrame childTrace = createTraceFrame(cached, frame.traceStack.peekLast().getTraceId());
        frame.traceStack.peekLast().getChildren().add(childTrace);
        frame.traceStack.addLast(childTrace);
        Map<String, Object> previousRule = RuntimeContextBridge.currentRule();
        List<String> previousMatchedConditions = RuntimeContextBridge.currentMatchedConditions();
        frame.stack.addLast(ruleCode);
        long childStart = System.currentTimeMillis();
        CachedRule caller = frame.currentRule;
        try (var remote = selected.bind();
             var ignored = frame.requestContext.bindFunctions(cached.getPreparedFunctions())) {
            frame.currentRule = cached;
            setRuleContext(cached, childTrace.getTraceId());
            // 对齐服务端子规则，仅重绑声明类型，父规则已处理继承及显式覆盖的校验项。
            if (cached.getInputFields() != null && !cached.getInputFields().isEmpty()) {
                if (!(frame.context instanceof Map<?, ?>))
                    throw new IllegalArgumentException("子规则的输入声明需要根规则输入契约，请刷新规则");
                @SuppressWarnings("unchecked")
                var values = (Map<String, Object>) frame.context;
                parameterBinder.bindRuleInputsInPlace(cached.getInputFields(), values, null);
            }
            RuleResult result = engine.execute(engine.prepare(cached.getCompiledScript()), frame.context, frame.traceEnabled, frame.requestContext);
            childTrace.setExpressionTrace(result.getTraces() == null
                    ? Collections.<Object>emptyList() : result.getTraces());
            childTrace.setStatus(result.isSuccess() ? "SUCCESS" : "FAILED");
            if (!result.isSuccess()) {
                throw new IllegalStateException("执行调用规则失败[" + ruleCode + "]: " + result.getErrorMessage());
            }
            return result.getResult();
        } catch (RuleTerminationSignal e) {
            childTrace.setStatus("SUCCESS");
            throw e;
        } catch (RuntimeException e) {
            childTrace.setStatus("FAILED");
            throw e;
        } finally {
            childTrace.setDurationMs(System.currentTimeMillis() - childStart);
            frame.stack.removeLast();
            frame.traceStack.removeLast();
            frame.currentRule = caller;
            RuntimeContextBridge.setRuleContext(previousRule, previousMatchedConditions);
        }
    }

    /**
     * 按模型及项目范围生成独立追踪号，记录修订和制品摘要。父子层级由调用方挂接。
     *
     * @param rule 提供规则身份和模型信息的缓存对象
     * @param parentTraceId 调用方追踪号，根调用传 null，当前实现未写入追踪帧
     * @return 初始状态为 RUNNING 的追踪帧
     */
    private RuleTraceFrame createTraceFrame(CachedRule rule, String parentTraceId) {
        String modelType = rule == null || !hasText(rule.getModelType()) ? "SCRIPT" : rule.getModelType();
        Long ruleProjectId = rule == null ? null : rule.getProjectId();
        if (ruleProjectId == null || ruleProjectId <= 0) ruleProjectId = config.getProjectId();
        boolean global = rule == null || !hasText(rule.getProjectCode()) || ruleProjectId == null || ruleProjectId <= 0;
        String scopeType = global ? "G" : "P";
        String scopeCode = global ? TraceIdGenerator.GLOBAL_SCOPE_CODE
                : TraceIdGenerator.projectScopeCode(ruleProjectId);
        RuleTraceFrame trace = new RuleTraceFrame();
        trace.setTraceId(TraceIdGenerator.generate(
                TraceIdGenerator.ruleTypeCode(modelType), scopeType, scopeCode));
        trace.setRuleCode(rule == null ? null : rule.getRuleCode());
        if (rule != null) {
            trace.setRuleId(rule.getDefinitionId()); trace.setRuleVersion(rule.getVersion());
            trace.setRevisionId(rule.getRevisionId()); trace.setArtifactDigest(rule.getArtifactDigest());
            trace.setVersionBindingId(rule.getVersionBindingId()); trace.setBindingGeneration(rule.getBindingGeneration());
        }
        trace.setRuleName(rule == null ? null : rule.getRuleCode());
        trace.setModelType(modelType);
        trace.setModelJson(rule == null ? null : rule.getModelJson());
        trace.setScope(global ? "GLOBAL" : "PROJECT");
        trace.setStatus("RUNNING");
        return trace;
    }

    /**
     * 进入根规则或子规则时更新脚本可见的规则身份，并清空已命中条件。
     *
     * @param rule 当前执行的规则
     * @param traceId 本次规则调用的追踪号
     */
    private void setRuleContext(CachedRule rule, String traceId) {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("code", rule == null ? null : rule.getRuleCode());
        context.put("name", rule == null ? null : rule.getRuleCode());
        context.put("projectId", rule == null || rule.getProjectId() == null
                ? config.getProjectId() : rule.getProjectId());
        context.put("projectCode", rule == null ? null : rule.getProjectCode());
        context.put("traceId", traceId);
        RuntimeContextBridge.setRuleContext(context, Collections.<String>emptyList());
    }

    /**
     * 将脚本写入落到共享 Map，缺失或非映射的中间节点替换为新映射。
     *
     * @param path 以点分隔的字段路径
     * @param value 写入末级字段的值
     */
    @SuppressWarnings("unchecked")
    private void writeRuntimeValue(String path, Object value) {
        ExecutionFrame frame = currentFrame.get();
        if (frame == null || !(frame.context instanceof Map) || !hasText(path)) {
            return;
        }
        Map<String, Object> current = (Map<String, Object>) frame.context;
        String[] parts = path.split("\\.");
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].trim();
            if (part.isEmpty()) {
                continue;
            }
            if (i == parts.length - 1) {
                current.put(part, value);
            } else {
                Object child = current.get(part);
                if (!(child instanceof Map)) {
                    child = new LinkedHashMap<String, Object>();
                    current.put(part, child);
                }
                current = (Map<String, Object>) child;
            }
        }
    }

    /**
     * 优先使用客户端共享加载函数，否则先查本机缓存再向服务端拉取。
     *
     * @param ruleCode 规则调用编码
     * @return 已解析的规则，未找到时为 null
     */
    private CachedRule getCachedRule(String ruleCode) {
        if (codeRuleLoader != null) return codeRuleLoader.apply(ruleCode);
        CachedRule cached = l1Cache.get(ruleCode);
        if (cached == null) {
            cached = l1Cache.load(ruleCode, httpSyncClient::fetchRule);
        }
        return cached;
    }

    /**
     * 在循环调用异常中仅展示从首次重复节点开始的闭合路径。
     *
     * @param stack 当前调用栈，按根到叶排列
     * @param next 即将重复调用的编码
     * @return 用箭头连接的循环路径
     */
    private static String buildCyclePath(Deque<String> stack, String next) {
        StringBuilder sb = new StringBuilder();
        boolean started = false;
        for (String item : stack) {
            if (!started && item.equals(next)) {
                started = true;
            }
            if (started) {
                if (sb.length() > 0) sb.append(" -> ");
                sb.append(item);
            }
        }
        if (sb.length() > 0) sb.append(" -> ");
        sb.append(next);
        return sb.toString();
    }

    /**
     * 在解析规则编码、字段路径和模型类型前排除空值。
     *
     * @param value 待检查的文本
     * @return 去掉首尾空白后仍有内容时为 true
     */
    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /**
     * 当前线程一次根规则执行的状态，保存共享输入、规则调用栈、追踪树和本次已解析的子规则。
     */
    private static class ExecutionFrame {
        private boolean traceEnabled;
        private final com.hengshucredit.rule.core.engine.RequestContext requestContext =
                new com.hengshucredit.rule.core.engine.RequestContext();
        private RuntimeContextBridge.ContextScope contextScope;
        private com.hengshucredit.rule.core.engine.RequestContext.FunctionScope functionScope;
        private CachedRule currentRule;
        private final Map<String, Selection> resolvedRules = new LinkedHashMap<>();
        private Object context;
        private final Deque<String> stack = new ArrayDeque<>();
        private final Deque<RuleTraceFrame> traceStack = new ArrayDeque<>();
        private List<String> rootOutputScriptNames = Collections.emptyList();
        private RuleTraceFrame rootTrace;
    }
}
