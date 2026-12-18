package com.hengshucredit.rule.core.engine;

import com.alibaba.qlexpress4.runtime.trace.ExpressionTrace;
import com.alibaba.qlexpress4.runtime.trace.TraceType;
import com.alibaba.qlexpress4.runtime.function.CustomFunction;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 将编译脚本产生的中间结果通知给当前请求的运行时上下文。
 * 每次执行显式持有；跨线程仅分享不可变元数据。
 */
public final class RequestContext {

    /**
     * 嵌套规则与来源工作线程共享的不可变执行限制，不包含请求数据或可变缓存。
     *
     * @param offlineReplay 是否按离线重放方式执行
     * @param dryRun 是否为试运行
     * @param skipApiSources 是否跳过 API 来源取值
     * @param forceRefreshSource 是否要求重新读取来源
     * @param listMatchTime 名单匹配采用的业务时刻
     */
    public record SourceExecutionPolicy(boolean offlineReplay, boolean dryRun, boolean skipApiSources,
                                        boolean forceRefreshSource, java.time.LocalDateTime listMatchTime) {
        public static final SourceExecutionPolicy DEFAULT =
                new SourceExecutionPolicy(false, false, false, false, null);
    }

    private SourceExecutionPolicy sourceExecutionPolicy = SourceExecutionPolicy.DEFAULT;

    /** 随工作线程传递的已鉴权调用身份，仅由宿主在受信执行边界安装。 */
    public interface CallIdentity {}
    private CallIdentity callIdentity;
    /**
     * 为来源工作线程和子调用提供根请求的已认证身份。
     *
     * @return 宿主安装的调用身份，尚未绑定时为 null
     */
    public CallIdentity callIdentity() { return callIdentity; }
    /**
     * 在受信执行入口保存已认证的身份，后续派生工作上下文时一并传递。
     *
     * @param identity 宿主完成认证后的身份对象
     */
    public void setCallIdentity(CallIdentity identity) { callIdentity = identity; }

    /**
     * 为嵌套规则和来源解析读取同一次执行的限制。
     *
     * @return 当前来源策略，未设置时为默认策略
     */
    public SourceExecutionPolicy sourceExecutionPolicy() { return sourceExecutionPolicy; }
    /**
     * 在执行前指定离线重放、试运行、来源刷新及名单匹配时间等约束。
     *
     * @param policy 非空的不可变来源策略
     */
    public void setSourceExecutionPolicy(SourceExecutionPolicy policy) {
        sourceExecutionPolicy = Objects.requireNonNull(policy);
    }

    /** 离线订单须在建立根规则帧前固定时钟，工作线程和嵌套规则沿用同一个时刻。 */
    public void startOffline(java.time.LocalDateTime businessTime) {
        restoreStartedAt(businessTime);
        setSourceExecutionPolicy(new SourceExecutionPolicy(true, true, true, false, businessTime));
    }

    /** 恢复订单的首次执行时间，不改变调用方式和来源授权。 */
    public void restoreStartedAt(java.time.LocalDateTime businessTime) {
        if (!rootRule.isEmpty()) throw new IllegalStateException("根规则已开始执行，不能更换业务时间");
        startedAt = Objects.requireNonNull(businessTime);
    }

    private BiConsumer<String, Object> listener;
    private Map<String, Object> rule = Collections.emptyMap();
    private Map<String, Object> rootRule = Collections.emptyMap();
    private Object rootInput;

    /**
     * 在进入根规则时保存快照，工作线程共享只读输入，避免后续赋值覆盖调用方报文。
     *
     * @param input 进入根规则前的调用参数，映射、列表和数组会递归复制
     */
    public void setRootInput(Object input) { rootInput = snapshotValue(input); }
    /**
     * 读取执行前保存的业务输入，对支持的容器再做一次快照。
     *
     * @return 根请求的原始输入，尚未保存时为 null
     */
    public Object rootInput() { return snapshotValue(rootInput); }
    private java.time.LocalDateTime startedAt = java.time.LocalDateTime.now();
    private Map<String, Object> engineFields = Map.of();
    private List<String> matchedConditions = Collections.emptyList();
    private Map<String, Object> constantValues;
    private Consumer<Map<String, Object>> traceEventListener;
    private boolean ruleTraceEnabled;
    /**
     * 判断当前请求是否启用了规则追踪。
     *
     * @return 本次请求的规则追踪开关
     */
    public boolean isRuleTraceEnabled() { return ruleTraceEnabled; }
    /**
     * 设置请求级追踪选项，派生的工作上下文沿用该值。
     *
     * @param enabled 是否启用规则追踪
     */
    public void setRuleTraceEnabled(boolean enabled) { ruleTraceEnabled = enabled; }
    private Map<String, Map<String, Object>> sourceStates = Collections.emptyMap();
    private Consumer<String> sourceStateResolver;
    private final ArrayDeque<Map<String, Object>> executionContexts = new ArrayDeque<>();
    private Runnable checkpointListener;
    /**
     * 从同一次逻辑执行派生的工作上下文共享已取得的随机值，便于检查点恢复时重放。
     */
    private Map<String, Object> randomValues = new ConcurrentHashMap<>();
    private AtomicLong randomSequence = new AtomicLong();
    /** 每个规则/函数/参数签名的调用序号，避免前面插入了另一个随机节点后发生整体错位。 */
    private Map<String, AtomicLong> randomSlots = new ConcurrentHashMap<>();

    /**
     * 注册首次生成随机结果后的检查点回调，便于恢复时复用已取到的值。
     *
     * @param listener 请求检查点保存动作，传 null 解除绑定
     */
    public void bindCheckpointListener(Runnable listener) {
        checkpointListener = listener;
    }

    /**
     * 在没有稳定节点标识时，按规则、函数、参数及同签名调用次序定位可重放的随机结果。
     *
     * @param function 随机函数名
     * @param argumentsKey 区分实参组合的标识
     * @param generator 未命中历史值时的取值函数
     * @return 已恢复的随机值或本次新值
     */
    public Object randomValue(String function, Object argumentsKey, Supplier<Object> generator) {
        return randomValue(function, null, argumentsKey, generator);
    }

    /**
     * 优先按稳定节点和参数复用随机值，未指定节点时兼容旧检查点。生成新值后保存快照并通知检查点监听器。
     *
     * @param function 随机函数名
     * @param stableIdentity 编译或运行时提供的稳定节点标识，可为空
     * @param argumentsKey 本次实参组合的标识
     * @param generator 没有历史结果时调用的取值函数
     * @return 同一位置复用的结果或新生成的值
     */
    public Object randomValue(String function, String stableIdentity,
                              Object argumentsKey, Supplier<Object> generator) {
        long sequence = randomSequence.getAndIncrement();
        String arguments = String.valueOf(argumentsKey);
        String ruleIdentity = ruleIdentity();
        String signature = ruleIdentity + "|" + function + "|" + arguments;
        long slot = randomSlots.computeIfAbsent(signature, ignored -> new AtomicLong()).getAndIncrement();
        String key = stableIdentity == null || stableIdentity.trim().isEmpty()
                ? "slot:" + ruleIdentity + "|" + function + "|" + slot + "|" + arguments
                : "slot:" + stableIdentity.trim() + "#" + arguments;
        Object restored = randomValues.get(key);
        if (restored != null || randomValues.containsKey(key)) return restored;
        // 兼容旧检查点（function#sequence#arguments），按同一参数签名迁移，
        // 规则前面新增了不同随机节点时仍能命中原结果。
        if (stableIdentity == null || stableIdentity.trim().isEmpty()) {
            String legacyPrefix = function + "#";
            String legacySuffix = "#" + arguments;
            long wanted = slot;
            for (Map.Entry<String, Object> entry : randomValues.entrySet()) {
                if (!entry.getKey().startsWith(legacyPrefix) || !entry.getKey().endsWith(legacySuffix)) continue;
                if (wanted-- == 0) {
                    randomValues.put(key, entry.getValue());
                    return entry.getValue();
                }
            }
        }
        Object value = generator.get();
        randomValues.put(key, snapshotValue(value));
        Runnable listener = checkpointListener;
        if (listener != null) listener.run();
        return value;
    }

    /**
     * 在创建执行检查点时导出已有随机结果。
     *
     * @return 随机位置到取值的浅拷贝
     */
    public Map<String, Object> randomSnapshot() {
        return new LinkedHashMap<>(randomValues);
    }

    /**
     * 为未提供节点标识的随机调用区分所属规则。
     *
     * @return 优先使用规则 ID，其次为编码，均缺失时为 ROOT
     */
    private String ruleIdentity() {
        Object id = rule == null ? null : rule.get("id");
        if (id != null) return String.valueOf(id);
        Object code = rule == null ? null : rule.get("code");
        return code == null ? "ROOT" : String.valueOf(code);
    }

    /**
     * 恢复检查点中的随机结果，清空同签名调用计数并从旧键推算后续序号。
     *
     * @param values 保存的随机位置与取值，传 null 时清空
     */
    public void restoreRandomValues(Map<String, Object> values) {
        randomValues.clear();
        randomSlots.clear();
        if (values != null) randomValues.putAll(values);
        long next = randomValues.keySet().stream().map(this::sequenceOf)
                .filter(java.util.Objects::nonNull).mapToLong(Long::longValue).max().orElse(-1L) + 1L;
        randomSequence.set(next);
    }

    /**
     * 读取兼容键中两个井号之间的旧版调用序号。
     *
     * @param key 随机结果的存储键
     * @return 解析出的序号，格式不匹配时为 null
     */
    private Long sequenceOf(String key) {
        int start = key == null ? -1 : key.indexOf('#');
        int end = start < 0 ? -1 : key.indexOf('#', start + 1);
        if (start < 0 || end < 0) return null;
        try { return Long.valueOf(key.substring(start + 1, end)); }
        catch (NumberFormatException ignored) { return null; }
    }

    /**
     * 临时安装按资源键加载来源状态的回调，用完后关闭返回的作用域。
     *
     * @param resolver 查询状态之前执行的加载动作
     * @return 关闭时恢复此前解析器的作用域
     */
    public SourceStateScope bindSourceStateResolver(Consumer<String> resolver) {
        SourceStateScope scope = new SourceStateScope(sourceStateResolver);
        sourceStateResolver = resolver;
        return scope;
    }

    /**
     * 暂存外层的来源状态解析器，退出当前调用时恢复原有的按需加载逻辑。
     */
    public final class SourceStateScope implements AutoCloseable {
        private final Consumer<String> previous;
        private boolean closed;
        /**
         * 保存进入当前来源状态作用域前的解析器。
         *
         * @param previous 外层的来源状态加载回调
         */
        private SourceStateScope(Consumer<String> previous) { this.previous = previous; }
        /**
         * 首次关闭时恢复外层来源状态加载回调。
         */
        @Override public void close() {
            if (!closed) { sourceStateResolver = previous; closed = true; }
        }
    }
    private List<RuntimeWrite> runtimeWrites;
    private int runtimeWriteDepth;
    private Map<String, CustomFunction> functions = Collections.emptyMap();
    private boolean functionBindingsPresent;
    private Map<Long, Map<String, String>> externalFieldPaths = new java.util.concurrent.ConcurrentHashMap<>();
    private Map<Long, Map<String, String>> externalDefaultPaths = new java.util.concurrent.ConcurrentHashMap<>();
    private Map<Long, Map<String, String>> externalDefaultAliases = new java.util.concurrent.ConcurrentHashMap<>();
    private BiFunction<Long, String, Object> externalValueResolver;
    private BiFunction<String, Object, Object> listWriteResolver;

    /**
     * 为服务端名单动作安装本次请求的写入实现。
     *
     * @param resolver 接收配置文本和待写内容的回调
     * @return 关闭时恢复上一层名单写入器的作用域
     */
    public ListWriteScope bindListWriteResolver(BiFunction<String, Object, Object> resolver) {
        ListWriteScope scope = new ListWriteScope(listWriteResolver);
        listWriteResolver = resolver;
        return scope;
    }

    /**
     * 将脚本提交的名单动作交给宿主执行。
     *
     * @param config 名单动作配置 JSON
     * @param values 按内容类型顺序排列的实际取值
     * @return 宿主写入器返回的结果
     * @throws IllegalStateException 当前没有名单写入器
     */
    public Object writeRuleList(String config, Object values) {
        if (listWriteResolver == null) throw new IllegalStateException("名单落库需要服务端执行上下文");
        return listWriteResolver.apply(config, values);
    }

    /**
     * 管理名单写入回调的嵌套绑定，关闭时恢复外层写入器。
     */
    public final class ListWriteScope implements AutoCloseable {
        private final BiFunction<String, Object, Object> previous;
        private boolean closed;
        /**
         * 保存外层请求的名单写入能力。
         *
         * @param previous 进入本层前的名单写入器
         */
        private ListWriteScope(BiFunction<String, Object, Object> previous) { this.previous = previous; }
        /**
         * 退出当前名单动作作用域，重复关闭不会再次恢复。
         */
        @Override public void close() {
            if (!closed) { listWriteResolver = previous; closed = true; }
        }
    }
    private java.util.function.Function<ResourceVersionCall, Object> resourceVersionResolver;

    /**
     * 临时绑定固定版本资源读取器，供脚本按版本取值、调用函数或检查状态。
     *
     * @param resolver 接收资源版本调用描述的宿主函数
     * @return 关闭时恢复之前读取器的作用域
     */
    public ResourceVersionScope bindResourceVersions(java.util.function.Function<ResourceVersionCall, Object> resolver) {
        ResourceVersionScope scope = new ResourceVersionScope(resourceVersionResolver);
        resourceVersionResolver = resolver;
        return scope;
    }

    /**
     * 按脚本中冻结的资源身份和版本调用当前读取器。
     *
     * @param call 资源类型、主键、版本及可选实参或状态条件
     * @return 固定版本返回的字段值、函数结果或状态判断
     * @throws IllegalStateException 当前请求未绑定固定版本读取器
     */
    public Object resourceVersionValue(ResourceVersionCall call) {
        if (resourceVersionResolver == null) throw new IllegalStateException("当前执行上下文未绑定固定版本读取器");
        return resourceVersionResolver.apply(call);
    }

    /**
     * 管理固定版本读取器的有效范围，关闭后恢复调用前的绑定。
     */
    public final class ResourceVersionScope implements AutoCloseable {
        private final java.util.function.Function<ResourceVersionCall, Object> previous;
        private boolean closed;
        /**
         * 保存外层的固定版本读取逻辑，供子调用退出时恢复。
         *
         * @param previous 原有资源版本读取器
         */
        private ResourceVersionScope(java.util.function.Function<ResourceVersionCall, Object> previous) { this.previous = previous; }
        /**
         * 首次关闭时恢复外层的固定版本读取器。
         */
        @Override public void close() {
            if (!closed) { resourceVersionResolver = previous; closed = true; }
        }
    }

    /**
     * 安装按接口 ID 和结果路径读取外数的函数。
     *
     * @param resolver 宿主提供的外数读取器
     * @return 关闭时恢复外层读取器的作用域
     */
    public ExternalValueScope bindExternalValueResolver(BiFunction<Long, String, Object> resolver) {
        ExternalValueScope scope = new ExternalValueScope(externalValueResolver);
        externalValueResolver = resolver;
        return scope;
    }

    /**
     * 通过当前请求绑定的外数读取器提取接口结果。
     *
     * @param apiId 外数 API 主键
     * @param path 结果字段路径，美元符号表示完整结果
     * @return 指定路径的值，ID 或路径缺失时为 null
     * @throws IllegalStateException 请求有效但尚未绑定外数读取器
     */
    public Object externalApiValue(Long apiId, String path) {
        if (apiId == null || path == null || path.isBlank()) return null;
        BiFunction<Long, String, Object> resolver = externalValueResolver;
        if (resolver == null) throw new IllegalStateException("当前执行上下文未绑定外数读取器");
        return resolver.apply(apiId, path);
    }

    /**
     * 管理外数 API 结果读取器的作用域，避免子规则的读取逻辑影响父规则。
     */
    public final class ExternalValueScope implements AutoCloseable {
        private final BiFunction<Long, String, Object> previous;
        private boolean closed;
        /**
         * 保留子调用进入前的外数读取能力。
         *
         * @param previous 外层外数读取器
         */
        private ExternalValueScope(BiFunction<Long, String, Object> previous) { this.previous = previous; }
        /**
         * 首次关闭时恢复原来的外数读取器。
         */
        @Override public void close() {
            if (!closed) { externalValueResolver = previous; closed = true; }
        }
    }

    /**
     * 登记接口字段的缺省路径和可选别名来源，已有登记优先。
     *
     * @param apiId 外数 API 主键
     * @param key 默认字段键
     * @param path 默认结果路径
     * @param sourceKey 别名所依赖的原字段键，独立字段可为空
     */
    public void registerExternalDefaultField(Long apiId, String key, String path, String sourceKey) {
        if (apiId == null || key == null || path == null) return;
        externalDefaultPaths.computeIfAbsent(apiId, ignored -> new java.util.concurrent.ConcurrentHashMap<>()).putIfAbsent(key, path);
        if (sourceKey != null && !sourceKey.equals(key)) externalDefaultAliases.computeIfAbsent(apiId,
                ignored -> new java.util.concurrent.ConcurrentHashMap<>()).putIfAbsent(key, sourceKey);
    }

    /**
     * 根请求内只增加 ID 绑定的接口字段元信息，工作线程共享并发安全的注册表。
     *
     * @param apiId 外数 API 主键
     * @param referenceKey 绑定字段身份的引用键
     * @param resultPath 接口响应中的字段路径
     */
    public void registerExternalField(Long apiId, String referenceKey, String resultPath) {
        if (apiId == null || referenceKey == null || resultPath == null) return;
        externalFieldPaths.computeIfAbsent(apiId, ignored -> new java.util.concurrent.ConcurrentHashMap<>())
                .putIfAbsent(referenceKey, resultPath);
    }

    /**
     * 合并默认和实际的外数字段路径，源字段路径变化时一并替换相关别名的路径前缀。
     *
     * @param apiId 外数 API 主键
     * @return 按字段键索引的结果路径副本
     */
    public Map<String, String> externalFieldPaths(Long apiId) {
        Map<String, String> result = new LinkedHashMap<>(externalDefaultPaths.getOrDefault(apiId, Collections.emptyMap()));
        Map<String, String> actual = externalFieldPaths.getOrDefault(apiId, Collections.emptyMap());
        externalDefaultAliases.getOrDefault(apiId, Collections.emptyMap()).forEach((key, source) -> {
            String previous = result.get(source);
            String replacement = actual.get(source);
            String path = result.get(key);
            if (previous != null && replacement != null && path != null && (path.equals(previous) || path.startsWith(previous + "."))) {
                result.put(key, replacement + path.substring(previous.length()));
            }
        });
        result.putAll(actual);
        return result;
    }

    /**
     * 在当前函数作用域中查找已绑定目标。
     *
     * @param code 函数编码或按 ID 构造的绑定键
     * @return 本层函数，未绑定时为 null
     */
    public CustomFunction function(String code) {
        return functions.get(code);
    }

    /**
     * 区分没有冻结定义的旧请求与明确冻结为空的请求。
     *
     * @return 当前作用域提供过显式函数绑定时为 true
     */
    public boolean hasFunctionBindings() { return functionBindingsPresent; }

    /**
     * 切换到当前规则或转换函数独占的完整绑定集，显式空表同样禁止查找其他规则的实现。
     *
     * @param bindings 按函数键索引的目标，null 表示旧版无冻结作用域
     * @return 关闭后恢复之前绑定表和存在标记的作用域
     */
    public FunctionScope bindFunctions(Map<String, CustomFunction> bindings) {
        FunctionScope scope = new FunctionScope(functions, functionBindingsPresent);
        // null仅用于旧客户端调用域；显式空集合仍是完整、禁止回退的冻结函数集。
        functions = bindings == null ? Collections.emptyMap() : Map.copyOf(bindings);
        functionBindingsPresent = bindings != null;
        return scope;
    }

    /**
     * 保存外层冻结函数表及其是否显式绑定的标志，使空快照和旧版无绑定状态可以分别恢复。
     */
    public final class FunctionScope implements AutoCloseable {
        private final Map<String, CustomFunction> previous;
        private final boolean previouslyPresent;
        private boolean closed;

        /**
         * 同时记录外层函数表与是否显式绑定，避免把空快照误判为可回退。
         *
         * @param previous 原有函数目标表
         * @param previouslyPresent 外层是否提供显式绑定
         */
        private FunctionScope(Map<String, CustomFunction> previous, boolean previouslyPresent) {
            this.previous = previous;
            this.previouslyPresent = previouslyPresent;
        }

        /**
         * 首次关闭时恢复原函数集合及绑定标记。
         */
        @Override
        public void close() {
            if (!closed) {
                functions = previous;
                functionBindingsPresent = previouslyPresent;
                closed = true;
            }
        }
    }

    /**
     * 注册接收运行时赋值的宿主监听器。
     *
     * @param listener 接收字段路径和新值的回调，传 null 解除绑定
     */
    public void bind(BiConsumer<String, Object> listener) {
        this.listener = listener;
    }

    /**
     * 当前 QLExpress 局部上下文；运行时写入会同步回同一份 Map。
     *
     * @param context 执行中的参数对象，仅 Map 会被加入回写栈
     * @return 关闭时弹出本次绑定的作用域
     */
    public ExecutionContextScope bindExecutionContext(Object context) {
        @SuppressWarnings("unchecked")
        Map<String, Object> values = context instanceof Map ? (Map<String, Object>) context : null;
        if (values == null) return new ExecutionContextScope(false);
        executionContexts.addLast(values);
        return new ExecutionContextScope(true);
    }

    /**
     * 标记本层执行参数是否已加入写入栈，关闭时只移除此层实际绑定的 Map。
     */
    public final class ExecutionContextScope implements AutoCloseable {
        private final boolean bound;
        private boolean closed;
        /**
         * 记录本次参数对象是否真正进入回写栈。
         *
         * @param bound 是否为已入栈的 Map 上下文
         */
        private ExecutionContextScope(boolean bound) { this.bound = bound; }
        /**
         * 仅为已入栈的上下文弹出一次栈顶，保留外层写入目标。
         */
        @Override public void close() {
            if (!closed) {
                if (bound && !executionContexts.isEmpty()) executionContexts.removeLast();
                closed = true;
            }
        }
    }

    /**
     * 子规则只替换当前帧，父帧的三份只读数据可以原样恢复。
     *
     * @return 在子规则执行结束时关闭，以恢复父规则、命中条件和来源状态
     */
    public RuleFrameScope preserveRuleFrame() {
        return new RuleFrameScope();
    }

    /**
     * 保存父规则元数据、已命中条件和来源状态，供子规则退出时恢复当前帧。
     */
    public final class RuleFrameScope implements AutoCloseable {
        private final Map<String, Object> parentRule = rule;
        private final List<String> parentConditions = matchedConditions;
        private final Map<String, Map<String, Object>> parentStates = sourceStates;
        private boolean closed;

        /**
         * 创建时由字段初始化器捕获父规则、已命中条件和来源状态。
         */
        private RuleFrameScope() { }

        /**
         * 首次关闭时恢复进入子规则前的规则信息、命中条件及来源状态。
         */
        @Override public void close() {
            if (closed) return;
            rule = parentRule;
            matchedConditions = parentConditions;
            sourceStates = parentStates;
            closed = true;
        }
    }

    /**
     * 刷新当前规则和命中条件。首个非空规则作为根规则，其追踪号和请求开始时间构成只读引擎字段。
     *
     * @param rule 当前执行的规则元数据
     * @param matchedConditions 本规则已经命中的条件列表
     */
    public void setRuleContext(Map<String, Object> rule, List<String> matchedConditions) {
        Map<String, Object> safeRule = rule == null
                ? Collections.<String, Object>emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(rule));
        List<String> safeConditions = matchedConditions == null
                ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new ArrayList<>(matchedConditions));
        this.rule = safeRule;
        if (rootRule.isEmpty() && !safeRule.isEmpty()) {
            rootRule = safeRule;
            if (safeRule.get("traceId") != null) {
                engineFields = Map.of("trace_id", safeRule.get("traceId"), "create_time",
                        startedAt.truncatedTo(java.time.temporal.ChronoUnit.MICROS).toString());
            }
        }
        this.matchedConditions = safeConditions;
    }

    /**
     * 设置当前请求追踪事件的接收方。
     *
     * @param listener 追加事件到当前追踪帧的回调，传 null 解除绑定
     */
    public void bindTraceEventListener(Consumer<Map<String, Object>> listener) {
        this.traceEventListener = listener;
    }

    /**
     * 为工作线程派生独立上下文。共享根输入、函数、外数路径和随机重放记录，隔离常量保护及运行时写入。
     *
     * @param listener 工作线程自己的追踪事件接收方
     * @return 继承当前身份和来源执行策略的工作上下文
     */
    RequestContext forkForWorker(Consumer<Map<String, Object>> listener) {
        RequestContext child = new RequestContext();
        child.rule = rule;
        child.rootRule = rootRule;
        child.rootInput = rootInput;
        child.startedAt = startedAt;
        child.engineFields = engineFields;
        child.matchedConditions = matchedConditions;
        child.sourceStates = sourceStates;
        child.sourceExecutionPolicy = sourceExecutionPolicy;
        child.callIdentity = callIdentity;
        child.traceEventListener = listener;
        child.ruleTraceEnabled = ruleTraceEnabled;
        child.functions = functions;
        child.functionBindingsPresent = functionBindingsPresent;
        child.externalFieldPaths = externalFieldPaths;
        child.externalDefaultPaths = externalDefaultPaths;
        child.externalDefaultAliases = externalDefaultAliases;
        child.externalValueResolver = externalValueResolver;
        child.listWriteResolver = listWriteResolver;
        child.resourceVersionResolver = resourceVersionResolver;
        child.checkpointListener = checkpointListener;
        child.randomValues = randomValues;
        child.randomSequence = randomSequence;
        child.randomSlots = randomSlots;
        return child;
    }

    /**
     * 为执行前的静态赋值检查提供已登记常量。
     *
     * @return 受保护根字段名的只读视图，没有常量时为空
     */
    public Set<String> constantNames() {
        return constantValues == null ? Collections.emptySet()
                : Collections.unmodifiableSet(constantValues.keySet());
    }

    /**
     * 将非空事件发送到当前追踪帧，未安装监听器时跳过。
     *
     * @param event 含事件类型和业务详情的映射
     */
    public void addTraceEvent(Map<String, Object> event) {
        Consumer<Map<String, Object>> listener = this.traceEventListener;
        if (listener != null && event != null) {
            listener.accept(event);
        }
    }

    /**
     * 读取当前执行层的规则元数据。
     *
     * @return 当前规则的只读映射，未设置时为空
     */
    public Map<String, Object> currentRule() {
        Map<String, Object> rule = this.rule;
        return rule == null ? Collections.<String, Object>emptyMap() : rule;
    }

    /**
     * 在嵌套执行中取得最初的规则信息。
     *
     * @return 第一次登记的非空规则元数据，尚未登记时为空
     */
    public Map<String, Object> rootRule() { return rootRule; }

    /**
     * 为各子调用提供一致的请求时间基准。
     *
     * @return 根请求上下文建立时的本地时间
     */
    public java.time.LocalDateTime startedAt() { return startedAt; }
    /**
     * 为脚本提供业务参数不可覆盖的执行元数据。
     *
     * @return 根追踪号和创建时间组成的只读映射，未初始化时为空
     */
    public Map<String, Object> engineFields() { return engineFields; }

    /**
     * 读取当前规则已经命中的条件。
     *
     * @return 按原顺序保存的只读列表，未设置时为空
     */
    public List<String> currentMatchedConditions() {
        List<String> conditions = this.matchedConditions;
        return conditions == null ? Collections.<String>emptyList() : conditions;
    }

    /**
     * 对常量根字段保存值快照，供执行前限制写入并在执行后复核。
     *
     * @param path 常量名或其嵌套字段路径
     * @param value 受保护的原始值
     */
    public void registerConstant(String path, Object value) {
        String rootPath = rootPath(path);
        if (rootPath == null) {
            return;
        }
        Map<String, Object> constants = constantValues;
        if (constants == null) {
            constants = new LinkedHashMap<>();
            constantValues = constants;
        }
        constants.put(rootPath, snapshotValue(value));
    }

    /**
     * 脚本结束后逐项核对常量，发现被删除或修改时先恢复再报错。
     *
     * @param context 本次执行的参数对象，仅对 Map 校验
     * @throws IllegalStateException 常量缺失或内容发生变化
     */
    public void assertConstantsUnchanged(Object context) {
        if (!(context instanceof Map)) {
            return;
        }
        Map<String, Object> constants = constantValues;
        if (constants == null || constants.isEmpty()) {
            return;
        }
        Map<?, ?> values = (Map<?, ?>) context;
        for (Map.Entry<String, Object> entry : constants.entrySet()) {
            if (!values.containsKey(entry.getKey())
                    || !Objects.deepEquals(entry.getValue(), values.get(entry.getKey()))) {
                restoreConstants(context);
                throw new IllegalStateException("常量字段不允许赋值: " + entry.getKey());
            }
        }
    }

    /**
     * 切换到当前规则的完整来源状态快照，避免后续修改外层状态表。
     *
     * @param states 按资源键和维度两级组织的状态值
     */
    public void replaceSourceStates(Map<String, Map<String, Object>> states) {
        sourceStates = copySourceStates(states);
    }

    /**
     * 为嵌套调用保存当前来源状态。
     *
     * @return 资源键到各维度状态的只读映射
     */
    public Map<String, Map<String, Object>> currentSourceStates() {
        return sourceStates;
    }

    /**
     * 按资源类型和 ID 更新单个状态维度，以新快照替换旧映射。
     *
     * @param refType 资源类型
     * @param refId 资源主键
     * @param dimension 状态维度名
     * @param value 本次记录的维度值
     */
    public void putSourceState(String refType, Long refId, String dimension, Object value) {
        if (empty(refType) || refId == null || empty(dimension)) return;
        String key = sourceStateKey(refType, String.valueOf(refId));
        Map<String, Map<String, Object>> next = new LinkedHashMap<>(sourceStates);
        Map<String, Object> state = new LinkedHashMap<>(sourceStates.getOrDefault(key, Collections.emptyMap()));
        state.put(dimension.trim().toUpperCase(), value);
        next.put(key, Collections.unmodifiableMap(state));
        sourceStates = Collections.unmodifiableMap(next);
    }

    /**
     * 查询前触发按需加载，再忽略大小写比较来源状态。
     *
     * @param refType 资源类型
     * @param refId 资源 ID 文本
     * @param dimension 待比较的状态维度
     * @param expected 预期状态文本
     * @return 实际状态存在且符合预期时为 true
     */
    public boolean sourceStatusMatches(String refType, String refId,
                                              String dimension, String expected) {
        if (empty(refType) || empty(refId) || empty(dimension) || expected == null) return false;
        if (sourceStateResolver != null) sourceStateResolver.accept(sourceStateKey(refType, refId));
        Map<String, Map<String, Object>> states = sourceStates;
        if (states == null) return false;
        Map<String, Object> state = states.get(sourceStateKey(refType, refId));
        if (state == null) return false;
        Object actual = state.get(dimension.trim().toUpperCase());
        return actual != null && String.valueOf(actual).equalsIgnoreCase(expected.trim());
    }

    /**
     * 按需加载并读取指定来源的单个维度。
     *
     * @param refType 资源类型
     * @param refId 资源 ID 文本
     * @param dimension 目标状态维度
     * @return 原始状态值，配置或记录缺失时为 null
     */
    public Object sourceStatusValue(String refType, String refId, String dimension) {
        if (empty(refType) || empty(refId) || empty(dimension)) return null;
        String key = sourceStateKey(refType, refId);
        if (sourceStateResolver != null) sourceStateResolver.accept(key);
        Map<String, Object> state = sourceStates == null ? null : sourceStates.get(key);
        return state == null ? null : state.get(dimension.trim().toUpperCase());
    }

    /**
     * 为来源状态登记和查询生成统一键。
     *
     * @param refType 资源类型
     * @param refId 资源 ID 文本
     * @return 大写类型与 ID 以冒号连接的键
     */
    private static String sourceStateKey(String refType, String refId) {
        return refType.trim().toUpperCase() + ":" + refId.trim();
    }

    /**
     * 检查来源状态查询的身份或维度是否缺失。
     *
     * @param value 待检查的文本
     * @return 为 null 或仅含空白时为 true
     */
    private static boolean empty(String value) {
        return value == null || value.trim().isEmpty();
    }

    /**
     * 在执行前确认输入已完整携带本次登记的常量快照。
     *
     * @param context 即将交给脚本的参数对象
     * @return 至少登记一个常量且 Map 中各项均与快照一致时为 true
     */
    public boolean containsRegisteredConstants(Object context) {
        if (!(context instanceof Map)) {
            return false;
        }
        Map<String, Object> constants = constantValues;
        if (constants == null || constants.isEmpty()) {
            return false;
        }
        Map<?, ?> values = (Map<?, ?>) context;
        for (Map.Entry<String, Object> entry : constants.entrySet()) {
            if (!values.containsKey(entry.getKey())
                    || !Objects.deepEquals(entry.getValue(), values.get(entry.getKey()))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 将删除或修改过的常量按快照逐项写回，其他业务字段保持原值。
     *
     * @param context 需恢复常量的可写参数映射
     */
    @SuppressWarnings("unchecked")
    public void restoreConstants(Object context) {
        if (!(context instanceof Map)) {
            return;
        }
        Map<String, Object> constants = constantValues;
        if (constants == null || constants.isEmpty()) {
            return;
        }
        Map<String, Object> values = (Map<String, Object>) context;
        for (Map.Entry<String, Object> entry : constants.entrySet()) {
            if (!values.containsKey(entry.getKey())
                    || !Objects.deepEquals(entry.getValue(), values.get(entry.getKey()))) {
                values.put(entry.getKey(), snapshotValue(entry.getValue()));
            }
        }
    }

    /**
     * 供脚本和内置函数写入共享字段，在有效记录范围内保留写入以备回放。
     *
     * @param path 点分字段路径
     * @param value 写入值
     * @return 本次写入的值
     */
    public Object setValue(String path, Object value) {
        return setValue(path, value, true);
    }

    /**
     * 写入前保护引擎字段和常量，通知监听器后同步各层活动参数映射。
     *
     * @param path 点分字段路径
     * @param value 写入值
     * @param recordRuntimeWrite 是否在监听及记录作用域内追加写入记录，回放时传 false
     * @return 本次写入的值
     * @throws IllegalStateException 试图写入受保护字段
     */
    private Object setValue(String path, Object value, boolean recordRuntimeWrite) {
        String rootPath = rootPath(path);
        if (rootPath != null && engineFields.containsKey(rootPath)) throw new IllegalStateException("引擎内部字段不允许赋值: " + rootPath);
        Map<String, Object> constants = constantValues;
        if (rootPath != null && constants != null && constants.containsKey(rootPath)) {
            throw new IllegalStateException("常量字段不允许赋值: " + rootPath);
        }
        BiConsumer<String, Object> listener = this.listener;
        if (listener != null) {
            listener.accept(path, value);
            if (recordRuntimeWrite && runtimeWriteDepth > 0) {
                if (runtimeWrites == null) runtimeWrites = new ArrayList<>();
                runtimeWrites.add(new RuntimeWrite(path, value));
            }
        }
        for (Map<String, Object> activeContext : executionContexts) {
            if (activeContext != null) writePathSafely(activeContext, path, value);
        }
        return value;
    }

    /**
     * 进入一层运行时写入记录范围，须与 endRuntimeWriteScope 配对。
     *
     * @return 本层起始偏移，交给 replayRuntimeWrites 使用
     */
    int beginRuntimeWriteScope() {
        runtimeWriteDepth++;
        return runtimeWrites == null ? 0 : runtimeWrites.size();
    }

    /**
     * 按记录顺序重新通知监听器并回写目标，不将回放自身再次登记。
     *
     * @param marker 开始记录时返回的偏移
     * @param context 接收赋值的 Map，其他对象忽略
     */
    void replayRuntimeWrites(int marker, Object context) {
        if (!(context instanceof Map)) {
            return;
        }
        List<RuntimeWrite> writes = runtimeWrites;
        if (writes == null || marker >= writes.size()) {
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> values = (Map<String, Object>) context;
        for (int i = Math.max(0, marker); i < writes.size(); i++) {
            RuntimeWrite write = writes.get(i);
            setValue(write.path, write.value, false);
            writePathSafely(values, write.path, write.value);
        }
    }

    /**
     * 退出一层写入记录范围，在最外层退出时释放所有记录。
     */
    void endRuntimeWriteScope() {
        if (--runtimeWriteDepth == 0) runtimeWrites = null;
    }

    /**
     * QLExpress 的脚本局部赋值不会自动回写调用方 Map。开启追踪的规则执行结束后，
     * 按实际求值顺序回放赋值节点，使 QL 脚本与设计器动作共享同一份会话字段。
     *
     * @param traces 按求值顺序提供的表达式追踪节点
     * @param context 接收赋值回放的 Map，其他类型忽略
     */
    public void syncTraceAssignments(List<ExpressionTrace> traces, Object context) {
        if (!(context instanceof Map) || traces == null || traces.isEmpty()) {
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> values = (Map<String, Object>) context;
        for (ExpressionTrace trace : traces) {
            syncTraceAssignment(trace, values);
        }
    }

    /**
     * 先处理子节点，再回写已实际求值且能定位目标的赋值操作。
     *
     * @param trace 单个表达式追踪节点
     * @param values 接收结果的字段映射
     */
    private void syncTraceAssignment(ExpressionTrace trace, Map<String, Object> values) {
        if (trace == null) {
            return;
        }
        List<ExpressionTrace> children = trace.getChildren();
        if (children != null) {
            for (ExpressionTrace child : children) {
                syncTraceAssignment(child, values);
            }
        }
        if (!trace.isEvaluated() || trace.getType() != TraceType.OPERATOR
                || !isAssignmentOperator(trace.getToken()) || children == null || children.isEmpty()) {
            return;
        }
        String path = assignmentPath(children.get(0));
        if (path == null) {
            return;
        }
        Object value = trace.getValue();
        setValue(path, value, false);
        writePathSafely(values, path, value);
    }

    /**
     * 识别普通赋值、复合赋值以及自增自减。
     *
     * @param token 追踪中的运算符文本
     * @return 应按赋值回放时为 true
     */
    private static boolean isAssignmentOperator(String token) {
        return "=".equals(token) || "+=".equals(token) || "-=".equals(token)
                || "*=".equals(token) || "/=".equals(token) || "%=".equals(token)
                || "++".equals(token) || "--".equals(token);
    }

    /**
     * 从赋值左侧提取可以回写的变量标识。
     *
     * @param target 赋值目标的追踪节点
     * @return 去除首尾空白的变量名，非变量或无内容时为 null
     */
    private static String assignmentPath(ExpressionTrace target) {
        if (target == null || target.getType() != TraceType.VARIABLE) {
            return null;
        }
        String token = target.getToken();
        return token == null || token.trim().isEmpty() ? null : token.trim();
    }

    /**
     * 沿点分路径逐层写入，缺失或非映射的中间节点替换为新映射。
     *
     * @param values 可写的根字段映射
     * @param path 目标字段路径
     * @param value 写入末级字段的值
     */
    @SuppressWarnings("unchecked")
    private static void writePath(Map<String, Object> values, String path, Object value) {
        String[] parts = path.split("\\.");
        Map<String, Object> current = values;
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].trim();
            if (part.isEmpty()) {
                continue;
            }
            if (i == parts.length - 1) {
                current.put(part, value);
            } else {
                Object child = rawValue(current, part);
                if (!(child instanceof Map)) {
                    child = new LinkedHashMap<String, Object>();
                    current.put(part, child);
                }
                current = (Map<String, Object>) child;
            }
        }
    }

    /**
     * 遍历嵌套路径时优先读取运行时写入目标的原值。
     *
     * @param values 当前层的字段映射
     * @param key 待读取的字段名
     * @return 继续写入所需的原始子对象
     */
    private static Object rawValue(Map<String, Object> values, String key) {
        if (values instanceof RuntimeWriteTarget target) return target.runtimeValue(key);
        return values.get(key);
    }

    /**
     * 只读调用方上下文仍应收到运行时监听事件；无法回写时保持原有只读语义。
     *
     * @param values 接收写入的上下文映射
     * @param path 点分字段路径
     * @param value 本次赋值结果
     */
    private static void writePathSafely(Map<String, Object> values, String path, Object value) {
        try {
            writePath(values, path, value);
        } catch (UnsupportedOperationException ignored) {
            // Map.of/Collections.unmodifiableMap 等只读上下文不能接收运行时回写。
        }
    }

    /**
     * 提取根字段以校验对常量和引擎内部字段的写入。
     *
     * @param path 完整字段路径
     * @return 首个点号之前的部分，空白路径返回 null
     */
    private static String rootPath(String path) {
        if (path == null || path.trim().isEmpty()) {
            return null;
        }
        String normalized = path.trim();
        int dot = normalized.indexOf('.');
        return dot < 0 ? normalized : normalized.substring(0, dot);
    }

    /**
     * 记录一次运行时赋值的字段路径与新值，供嵌套执行按原顺序回放。
     */
    private static final class RuntimeWrite {
        private final String path;
        private final Object value;

        /**
         * 保存一次实际写入，供嵌套执行结束后按原顺序回放。
         *
         * @param path 写入目标路径
         * @param value 该次写入的值
         */
        private RuntimeWrite(String path, Object value) {
            this.path = path;
            this.value = value;
        }
    }

    /**
     * 复制来源状态表和各资源的维度表，并将两层映射设为只读。
     *
     * @param states 原始来源状态
     * @return 独立的只读状态映射，未提供时为空
     */
    private static Map<String, Map<String, Object>> copySourceStates(
            Map<String, Map<String, Object>> states) {
        if (states == null || states.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Map<String, Object>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> entry : states.entrySet()) {
            Map<String, Object> value = entry.getValue() == null
                    ? Collections.<String, Object>emptyMap()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(entry.getValue()));
            copy.put(entry.getKey(), value);
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * 为输入、常量及随机结果递归复制映射、列表和数组。映射键转为字符串，其他对象沿用原引用。
     *
     * @param value 待保存的值
     * @return 容器快照或原始非容器值
     */
    private static Object snapshotValue(Object value) {
        if (value instanceof Map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                copy.put(String.valueOf(entry.getKey()), snapshotValue(entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List) {
            List<Object> copy = new ArrayList<>();
            for (Object item : (List<?>) value) {
                copy.add(snapshotValue(item));
            }
            return copy;
        }
        if (value != null && value.getClass().isArray()) {
            int length = Array.getLength(value);
            Object[] copy = new Object[length];
            for (int i = 0; i < length; i++) {
                copy[i] = snapshotValue(Array.get(value, i));
            }
            return copy;
        }
        return value;
    }

}
