package com.hengshucredit.rule.core.engine;

import com.hengshucredit.rule.core.function.AggregateBuiltinFunctionRegistry;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.alibaba.qlexpress4.Express4Runner;
import com.alibaba.qlexpress4.InitOptions;
import com.alibaba.qlexpress4.QLOptions;
import com.alibaba.qlexpress4.QLResult;
import com.alibaba.qlexpress4.api.parsecache.LoadedParseCache;
import com.alibaba.qlexpress4.runtime.context.ExpressContext;
import com.alibaba.qlexpress4.runtime.context.ObjectFieldExpressContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 服务端与 Java SDK 共用的脚本执行器。引擎持有函数注册表和预解析缓存，
 * 每次执行的业务参数、常量保护和追踪状态则随请求传入。
 */
public class QLExpressEngine {

    private static final Logger log = LoggerFactory.getLogger(QLExpressEngine.class);

    private static final int MAX_PREPARED_SCRIPTS = 1024;
    /*
     * 保持 avoidNullPointer 关闭，避免未知函数或空对象字段访问被静默转换成 null，
     * 从而掩盖配置错误。缺失值交给已注册的比较运算符和函数实现处理。
     */
    private static final QLOptions NORMAL_OPTIONS = QLOptions.builder()
            .traceExpression(false)
            .avoidNullPointer(false)
            .build();
    private static final QLOptions TRACE_OPTIONS = QLOptions.builder()
            .traceExpression(true)
            .avoidNullPointer(false)
            .build();
    private static final QLOptions MAP_NORMAL_OPTIONS = QLOptions.builder()
            .polluteUserContext(true).traceExpression(false).avoidNullPointer(false).build();
    private static final QLOptions MAP_TRACE_OPTIONS = QLOptions.builder()
            .polluteUserContext(true).traceExpression(true).avoidNullPointer(false).build();
    private final Express4Runner runner;
    private final Map<String, PreparedEntry> preparedScripts = new ConcurrentHashMap<>();
    // 队列变更由 preparedScripts 锁保护，缓存命中只更新条目的近期访问标记。
    private final Deque<PreparedEntry> preparationOrder = new ArrayDeque<>();

    /** 创建启用标准函数白名单的执行器，同时注册内置函数、缺失值运算和决策表冲突处理。 */
    public QLExpressEngine() {
        this.runner = new Express4Runner(InitOptions.builder()
                .traceExpression(true)
                .securityStrategy(QLExpressScriptSecurity.standardFunctionWhitelist())
                .build());
        AggregateBuiltinFunctionRegistry.register(this.runner);
        MissingValueOperators.register(this.runner);
        registerDecisionTableFunctions();
    }

    /**
     * 使用调用方提供的初始化配置。自定义执行器须自行配置安全策略及追踪能力。
     *
     * @param initOptions 创建底层执行器时使用的安全与解析选项
     */
    public QLExpressEngine(InitOptions initOptions) {
        this.runner = new Express4Runner(initOptions);
        AggregateBuiltinFunctionRegistry.register(this.runner);
        MissingValueOperators.register(this.runner);
        registerDecisionTableFunctions();
    }

    /**
     * 注册决策表 UNIQUE 冲突入口，将脚本传入的行号转为可定位的异常，兼容无参数的旧脚本。
     */
    private void registerDecisionTableFunctions() {
        runner.addFunction("UNIQUE_HIT_POLICY_MATCHED_MULTIPLE_RULES", (context, parameters) -> {
            // 无参数调用兼容已发布的历史脚本。
            throw new DecisionTableConflictException(parameters.size() == 0 ? null : String.valueOf(parameters.getValue(0)));
        });
    }

    /**
     * 按脚本原文在当前引擎内复用解析结果及静态检查信息。解析失败也会缓存，
     * 重复准备同一份错误脚本将重新抛出原异常。缓存满时优先淘汰最近未使用的条目。
     *
     * @param script 非空 QL 源码，不能传设计器的 modelJson
     * @return 只能交回本引擎执行的句柄，不包含任何一次请求的业务值
     * @throws IllegalArgumentException 脚本为空时抛出
     */
    public PreparedScript prepare(String script) {
        if (script == null || script.isBlank()) throw new IllegalArgumentException("QL 脚本不能为空");
        PreparedEntry cached = preparedScripts.get(script);
        if (cached != null) return cached.access();
        synchronized (preparedScripts) {
            cached = preparedScripts.get(script);
            if (cached != null) return cached.access();
            PreparedScript prepared;
            try {
                LoadedParseCache loaded = runner.loadSerializableCache(runner.parseToSerializableCache(script));
                prepared = new PreparedScript(this, loaded, ScriptStaticChecks.assignmentRoots(runner, script),
                        Collections.unmodifiableSet(new LinkedHashSet<>(runner.getOutFunctions(script))), null);
            } catch (RuntimeException invalid) {
                prepared = new PreparedScript(this, null, Collections.emptySet(), Collections.emptySet(), invalid);
            }
            if (preparedScripts.size() >= MAX_PREPARED_SCRIPTS) {
                // Scan at most one rotation, even when every entry is concurrently accessed.
                int remaining = preparationOrder.size();
                while (remaining-- > 0 && preparationOrder.peekFirst().recentlyUsed) {
                    PreparedEntry candidate = preparationOrder.removeFirst();
                    candidate.recentlyUsed = false;
                    preparationOrder.addLast(candidate);
                }
                preparedScripts.remove(preparationOrder.removeFirst().source);
            }
            PreparedEntry entry = new PreparedEntry(script, prepared);
            preparedScripts.put(script, entry);
            preparationOrder.addLast(entry);
            return prepared.requireValid();
        }
    }

    /**
     * 发布或预热时，利用制品中的常量名检查赋值目标。每次都检查当前传入的常量集合。
     *
     * @param script 已编译的 QL 源码
     * @param constantNames 当前规则受保护的常量名
     * @return 通过静态赋值检查的预解析句柄
     */
    public PreparedScript prepare(String script, Set<String> constantNames) {
        PreparedScript prepared = prepare(script);
        ScriptStaticChecks.assertDoesNotAssignConstants(prepared.assignmentRoots, constantNames);
        return prepared;
    }

    /** 清除本引擎的预解析索引与底层编译缓存。正在执行的请求仍可持有之前取得的句柄。 */
    public void clearPreparedScripts() {
        synchronized (preparedScripts) {
            preparedScripts.clear();
            preparationOrder.clear();
            runner.clearCompileCache();
        }
    }

    /**
     * 直接执行 QL，默认不采集表达式追踪。可变 Map 中的全局赋值可能写回调用方。
     *
     * @param script 待执行的 QL 源码
     * @param context 本次请求的字段和值
     * @return 不含表达式追踪的执行结果
     */
    public RuleResult execute(String script, Map<String, Object> context) {
        return execute(script, context, false);
    }

    /**
     * 执行源码并指定是否追踪。
     *
     * @param script QL 源码
     * @param context 参数及赋值写回使用的 Map
     * @param trace 是否采集表达式轨迹
     * @return 业务结果或脚本失败诊断
     */
    public RuleResult execute(String script, Map<String, Object> context, boolean trace) {
        return execute(script, (Object) context, trace);
    }

    /**
     * 直接执行源码。若无上层请求上下文，本次调用会使用新的上下文。
     *
     * @param script QL 源码，内部按需准备
     * @param context 请求数据，Map 靠键名访问，普通对象通过字段上下文读取
     * @param trace 是否采集表达式轨迹
     * @return 包含返回值或执行错误的结果
     */
    public RuleResult execute(String script, Object context, boolean trace) {
        return executeInternal(null, script, context, trace, RuntimeContextBridge.executionContext());
    }

    /**
     * 使用当前绑定的请求执行预解析脚本，无绑定时创建独立上下文。
     *
     * @param script 由本引擎准备的句柄
     * @param context 本次调用的参数 Map 或对象
     * @param trace 是否采集表达式轨迹
     * @return 规则执行结果
     */
    public RuleResult execute(PreparedScript script, Object context, boolean trace) {
        return execute(script, context, trace, RuntimeContextBridge.executionContext());
    }

    /**
     * 执行已准备的规则，显式传递当前请求的保护与追踪状态。嵌套执行退出时恢复外层作用域。
     *
     * @param script 本引擎 prepare 返回的句柄
     * @param context 本次执行的数据。需要读回赋值时应使用独立的可写 Map
     * @param trace 是否将表达式轨迹放入结果
     * @param request 本次请求的上下文，含常量、引擎字段和运行时回调，不可跨请求共用
     * @return 普通脚本错误反映在 success 和 errorMessage 中，受控终止和挂起信号交给上层处理
     * @throws ExecutionCapacityException 底层报告容量不足时原样传播，供上层决定重试策略
     */
    public RuleResult execute(PreparedScript script, Object context, boolean trace, RequestContext request) {
        return executeInternal(script, null, context, trace, request);
    }

    /** 执行规则并按参数类型选择可回写的映射上下文或对象字段访问。退出时自动恢复外层请求作用域。
     *
     * @param prepared 本引擎所属的预解析句柄，缺省时准备源码
     * @param source 未传入句柄时使用的 QL 源码
     * @param context 本次执行的参数映射或 Java 对象
     * @param trace 是否采集表达式追踪
     * @param request 本次请求的保护字段及运行时作用域
     * @return 包含业务值、耗时或执行诊断的结果
     * @throws ExecutionCapacityException 底层资源容量不足
     * @throws RuleTerminationSignal 脚本要求结束整个规则调用链
     * @throws RuleSuspensionSignal 请求需要挂起等待外部处理
     */
    @SuppressWarnings("unchecked")
    /*
     * 源码和预解析句柄共用的执行路径。绑定参数后复查常量与引擎字段的写入限制，
     * 执行完成再核对常量值。异常分支须区分控制信号、容量拒绝与业务诊断。
     */
    private RuleResult executeInternal(PreparedScript prepared, String source, Object context,
                                       boolean trace, RequestContext request) {
        RuleResult ruleResult = new RuleResult();
        long start = System.currentTimeMillis();
        boolean protectConstants = request.containsRegisteredConstants(context);
        RequestMapExpressContext mapContext = context == null || context instanceof Map
                ? new RequestMapExpressContext(context == null ? Collections.emptyMap() : (Map<String, Object>) context, request)
                : null;
        try (RuntimeContextBridge.ContextScope ignored = RuntimeContextBridge.install(request);
             RequestContext.ExecutionContextScope executionScope = request.bindExecutionContext(mapContext == null ? context : mapContext)) {
            if (prepared == null) prepared = prepare(source);
            if (prepared.owner != this) throw new IllegalArgumentException("预编译脚本不能跨执行器复用");
            // Runtime policy check against precomputed targets; no source scanning on execution.
            ScriptStaticChecks.assertDoesNotAssignConstants(prepared.assignmentRoots, request.constantNames());
            ExpressContext expressContext = mapContext == null ? new ObjectFieldExpressContext(context, runner) : mapContext;
            var internal = request.engineFields();
            if (!internal.isEmpty()) {
                ScriptStaticChecks.assertDoesNotAssignConstants(prepared.assignmentRoots, internal.keySet());
                ExpressContext delegate = expressContext;
                expressContext = (attachments, name) -> internal.containsKey(name)
                        ? new com.alibaba.qlexpress4.runtime.data.DataValue(internal.get(name)) : delegate.get(attachments, name);
            }
            QLOptions options = mapContext == null ? (trace ? TRACE_OPTIONS : NORMAL_OPTIONS)
                    : (trace ? MAP_TRACE_OPTIONS : MAP_NORMAL_OPTIONS);
            QLResult result = runner.execute(prepared.loaded, expressContext, options);
            if (protectConstants) request.assertConstantsUnchanged(context);
            ruleResult.setResult(result.getResult());
            ruleResult.setSuccess(true);
            if (trace && result.getExpressionTraces() != null) {
                ruleResult.setTraces(Collections.singletonList(result.getExpressionTraces()));
            }
        } catch (StackOverflowError e) {
            if (protectConstants) request.restoreConstants(context);
            log.error("QLExpress execution stack overflow", e);
            ruleResult.setSuccess(false);
            ruleResult.setErrorMessage("QLExpress execution failed: StackOverflowError");
        } catch (Exception e) {
            ExecutionCapacityException capacity = ExecutionCapacityException.find(e);
            if (capacity != null) {
                if (protectConstants) request.restoreConstants(context);
                throw capacity;
            }
            rethrowControlledTermination(e);
            if (protectConstants) request.restoreConstants(context);
            log.error("QLExpress execution error: {}", e.getMessage(), e);
            ruleResult.setSuccess(false);
            ruleResult.setErrorMessage(e.getMessage());
            Throwable cause = e;
            while (cause != null) {
                if (cause instanceof com.hengshucredit.rule.core.function.DecisionBuiltinFunctions.ScriptConditionException rejected) {
                    ruleResult.setExecutionErrorDetail(e.getMessage());
                    ruleResult.setErrorMessage(rejected.getMessage());
                    break;
                }
                if (cause instanceof DecisionTableConflictException conflict) {
                    ruleResult.setExecutionErrorDetail(e.getMessage());
                    ruleResult.setErrorMessage(conflict.getMessage());
                    ruleResult.setExecutionIssues(conflict.issues());
                    break;
                }
                cause = cause.getCause();
            }
        } finally {
            ruleResult.setExecuteTimeMs(System.currentTimeMillis() - start);
        }
        return ruleResult;
    }

    /** 准备阶段产生的句柄。保留所属引擎、已解析脚本和静态检查结果，不保存每次调用的输入。 */
    public static final class PreparedScript {
        private final QLExpressEngine owner;
        private final LoadedParseCache loaded;
        private final Set<String> assignmentRoots;
        private final Set<String> functionNames;
        private final RuntimeException preparationFailure;

        /**
         * 缓存同一份源码的解析产物及静态分析结果，失败时保留原异常。
         *
         * @param owner 唯一可执行该句柄的引擎
         * @param loaded 可执行的解析缓存，准备失败时为空
         * @param assignmentRoots 静态识别到的赋值根字段
         * @param functionNames 脚本可能调用的外部函数名
         * @param preparationFailure 准备异常，成功时为 null
         */
        private PreparedScript(QLExpressEngine owner, LoadedParseCache loaded, Set<String> assignmentRoots,
                               Set<String> functionNames, RuntimeException preparationFailure) {
            this.owner = owner;
            this.loaded = loaded;
            this.assignmentRoots = assignmentRoots;
            this.functionNames = functionNames;
            this.preparationFailure = preparationFailure;
        }

        /**
         * 准备阶段提取的外部/自定义函数名，执行阶段不再重新解析脚本。
         *
         * @return 不可修改的函数名集合
         */
        public Set<String> functionNames() {
            return functionNames;
        }

        /**
         * 返回句柄前检查准备阶段是否成功，失败时重新抛出已缓存的异常。
         *
         * @return 可执行的当前句柄
         */
        private PreparedScript requireValid() {
            if (preparationFailure != null) throw preparationFailure;
            return this;
        }
    }

    /**
     * 脚本预解析缓存条目，保存源码和准备结果，以近期访问标记参与淘汰。
     */
    private static final class PreparedEntry {
        private final String source;
        private final PreparedScript script;
        private volatile boolean recentlyUsed;

        /**
         * 将源码键与准备结果放在同一条目中，供索引和淘汰队列共用。
         *
         * @param source 缓存键使用的脚本原文
         * @param script 已准备的句柄或准备失败记录
         */
        private PreparedEntry(String source, PreparedScript script) {
            this.source = source;
            this.script = script;
        }

        /**
         * 命中缓存时标为近期使用，为下一轮淘汰保留一次机会。
         *
         * @return 校验通过的脚本句柄
         */
        private PreparedScript access() {
            recentlyUsed = true;
            return script.requireValid();
        }
    }

    /** {@return 当前实例使用的底层执行器，供注册运行时函数使用} */
    public Express4Runner getRunner() {
        return runner;
    }

    /**
     * 从引擎包装异常中还原受控终止或挂起信号，普通异常留给执行结果处理。
     *
     * @param error 脚本执行时捕获的异常
     * @throws RuleTerminationSignal 调用链应提前结束
     * @throws RuleSuspensionSignal 执行需要挂起
     */
    private static void rethrowControlledTermination(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof RuleTerminationSignal) {
                throw (RuleTerminationSignal) current;
            }
            if (current instanceof RuleSuspensionSignal suspension) throw suspension;
            current = current.getCause();
        }
    }
}
