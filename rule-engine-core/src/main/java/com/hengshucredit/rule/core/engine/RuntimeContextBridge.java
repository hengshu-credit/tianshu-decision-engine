package com.hengshucredit.rule.core.engine;

import com.alibaba.qlexpress4.runtime.trace.ExpressionTrace;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 让没有显式请求参数的 QL 内置函数访问当前线程绑定的请求。
 * 业务入口优先传递 RequestContext。线程池任务通过 captureContext 和 installContext 接力，
 * 并在 try-with-resources 中关闭作用域，避免后续任务读到前一次请求。
 */
public final class RuntimeContextBridge {
    private static final ThreadLocal<RequestContext> CURRENT = new ThreadLocal<>();

    /**
     * 限制实例化，脚本内置函数通过静态入口访问线程绑定的请求。
     */
    private RuntimeContextBridge() { }

    /**
     * 获取当前上下文，缺失时创建并留在线程上。仅记录日志时用 currentTraceIdIfPresent。
     *
     * @return 当前线程的请求上下文
     */
    public static RequestContext currentContext() {
        RequestContext context = CURRENT.get();
        if (context == null) {
            context = new RequestContext();
            CURRENT.set(context);
        }
        return context;
    }

    /** 移除当前线程绑定。嵌套执行使用 ContextScope.close 以恢复外层上下文。 */
    public static void clear() { CURRENT.remove(); }

    /** 读取当前策略时不为普通工具函数创建常驻线程上下文。 */
    public static boolean offlineReplay() {
        RequestContext context = CURRENT.get();
        return context != null && context.sourceExecutionPolicy().offlineReplay();
    }

    /** 仅规则内业务日期使用订单时钟，执行超时等仍由宿主计时。 */
    public static java.time.LocalDateTime businessTime() {
        return offlineReplay() ? CURRENT.get().startedAt() : java.time.LocalDateTime.now();
    }

    /**
     * 只读探查当前规则的追踪号，未绑定时返回 null，不为日志创建线程状态。
     *
     * @return 当前追踪号，缺少线程绑定或追踪号时为 null
     */
    public static String currentTraceIdIfPresent() {
        RequestContext context = CURRENT.get();
        Object trace = context == null ? null : context.currentRule().get("traceId");
        return trace instanceof String value ? value : null;
    }

    /**
     * 为一次执行选择请求上下文，缺少外层绑定时仅创建新对象，绑定由执行作用域负责。
     *
     * @return 当前线程绑定的上下文或新的独立实例
     */
    static RequestContext executionContext() {
        RequestContext context = CURRENT.get();
        return context == null ? new RequestContext() : context;
    }

    /**
     * 临时将请求关联到当前线程。
     *
     * @param context 即将执行的请求
     * @return 关闭时恢复原绑定的作用域。嵌套时按与创建相反的顺序关闭
     */
    public static ContextScope install(RequestContext context) {
        ContextScope scope = new ContextScope(CURRENT.get());
        CURRENT.set(context);
        return scope;
    }

    /**
     * 在提交线程捕获工作线程需要的规则、来源和函数等信息。
     * 部分请求级数据（如随机值记录）仍被共享，快照不可用作另一笔交易的模板。
     *
     * @return 供工作线程安装的上下文快照
     */
    public static ContextSnapshot captureContext() {
        return new ContextSnapshot(currentContext().forkForWorker(null));
    }

    /**
     * 在工作线程创建并绑定子上下文。
     *
     * @param snapshot 提交任务时捕获的上下文，null 表示从空白上下文开始
     * @param listener 子任务追踪事件的接收器，可为 null
     * @return 在工作线程中关闭的作用域
     */
    public static ContextScope installContext(ContextSnapshot snapshot, Consumer<Map<String, Object>> listener) {
        RequestContext source = snapshot == null ? new RequestContext() : snapshot.context;
        return install(source.forkForWorker(listener));
    }

    /** 工作线程初始化所需的上下文。只在同一次请求中传递。 */
    public static final class ContextSnapshot {
        private final RequestContext context;
        /**
         * 封装提交任务时派生的请求信息，供同一次执行中的工作线程安装。
         *
         * @param context 已隔离写入和追踪监听的请求快照
         */
        private ContextSnapshot(RequestContext context) { this.context = context; }
    }

    /** 保存线程的上一份请求绑定，关闭时恢复它。重复关闭不会再次修改线程状态。 */
    public static final class ContextScope implements AutoCloseable {
        private final RequestContext previous;
        private boolean closed;
        /**
         * 在切换线程绑定前记住需要恢复的请求。
         *
         * @param previous 此前绑定的上下文，未绑定时为 null
         */
        private ContextScope(RequestContext previous) { this.previous = previous; }
        /**
         * 在安装上下文的线程上恢复原请求，无原绑定时清空线程状态，重复关闭无效。
         */
        @Override
        public void close() {
            if (closed) return;
            if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
            closed = true;
        }
    }

    /**
     * 监听规则赋值。
     *
     * @param listener 接收写入路径和新值的回调
     */
    public static void bind(BiConsumer<String, Object> listener) {
        currentContext().bind(listener);
    }

    /**
     * 进入规则帧时替换当前规则信息及命中列表。
     *
     * @param rule 当前规则元数据，含已分配的追踪号等信息
     * @param matchedConditions 已命中的条件描述，按传入顺序保留
     */
    public static void setRuleContext(Map<String, Object> rule, List<String> matchedConditions) {
        currentContext().setRuleContext(rule, matchedConditions);
    }

    /**
     * 绑定追踪事件的接收方。
     *
     * @param listener 处理事件 Map 的回调，传 null 时不再分发
     */
    public static void bindTraceEventListener(Consumer<Map<String, Object>> listener) {
        currentContext().bindTraceEventListener(listener);
    }

    /**
     * 设置检查点回调，供随机值生成等操作及时记录恢复信息。
     *
     * @param listener 调用方提供的进度保存逻辑
     */
    public static void bindCheckpointListener(Runnable listener) {
        currentContext().bindCheckpointListener(listener);
    }

    /**
     * 在当前调用期间提供外数读取能力。
     *
     * @param resolver 接收 API 主键与字段路径并返回对应值的函数
     * @return 关闭后恢复上一读取器的作用域
     */
    public static RequestContext.ExternalValueScope bindExternalValueResolver(BiFunction<Long, String, Object> resolver) {
        return currentContext().bindExternalValueResolver(resolver);
    }

    /**
     * 委托当前请求的外数读取器访问字段。
     *
     * @param apiId 外数接口主键
     * @param path 响应字段路径
     * @return 读取器的结果，主键缺失或路径空白时为 null
     */
    public static Object externalApiValue(Long apiId, String path) {
        return currentContext().externalApiValue(apiId, path);
    }

    /**
     * 按当前规则、函数和调用顺序复用检查点中的随机值。
     *
     * @param function 随机函数名
     * @param argumentsKey 用于区分参数组合的标识
     * @param generator 没有可复用值时调用的生成器
     * @return 恢复或新生成的值
     */
    public static Object randomValue(String function, Object argumentsKey, Supplier<Object> generator) {
        return currentContext().randomValue(function, argumentsKey, generator);
    }

    /**
     * 按稳定调用点区分随机值，使恢复时不必完全依赖调用顺序。
     *
     * @param function 随机函数名
     * @param stableIdentity 调用节点的稳定标识，空白时按顺序定位
     * @param argumentsKey 描述本次参数组合的标识
     * @param generator 没有对应记录时调用的生成器
     * @return 本次调用点及参数对应的值
     */
    public static Object randomSlot(String function, String stableIdentity,
                                    Object argumentsKey, Supplier<Object> generator) {
        return currentContext().randomValue(function, stableIdentity, argumentsKey, generator);
    }

    /** {@return 可保存到检查点的随机值映射副本} */
    public static Map<String, Object> randomSnapshot() {
        return currentContext().randomSnapshot();
    }

    /**
     * 用检查点替换当前随机记录并重置调用计数。
     *
     * @param values randomSnapshot 产生的映射，传 null 清空已有值
     */
    public static void restoreRandomValues(Map<String, Object> values) {
        currentContext().restoreRandomValues(values);
    }

    /**
     * 将一条业务追踪事件交给已绑定的监听器。
     *
     * @param event 描述当前节点或动作的事件数据
     */
    public static void addTraceEvent(Map<String, Object> event) {
        currentContext().addTraceEvent(event);
    }

    /** {@return 当前规则帧的元数据，未提供时返回空 Map} */
    public static Map<String, Object> currentRule() {
        return currentContext().currentRule();
    }

    /** {@return 当前规则帧已命中的条件，未提供时返回空列表} */
    public static List<String> currentMatchedConditions() {
        return currentContext().currentMatchedConditions();
    }

    /**
     * 按根字段保存常量的原始值，用于执行后的写入检查。
     *
     * @param path 常量在执行参数中的路径
     * @param value 需要保护的根值
     */
    public static void registerConstant(String path, Object value) {
        currentContext().registerConstant(path, value);
    }

    /**
     * 检查已登记常量是否被修改或移除，发现变化时先还原再抛出异常。
     *
     * @param context 执行后的参数 Map，非 Map 对象不参与此项检查
     */
    public static void assertConstantsUnchanged(Object context) {
        currentContext().assertConstantsUnchanged(context);
    }

    /**
     * 用本轮取值状态替换当前规则帧中的状态表。
     *
     * @param states 外层键为资源类型和主键，内层按状态维度存值
     */
    public static void replaceSourceStates(Map<String, Map<String, Object>> states) {
        currentContext().replaceSourceStates(states);
    }

    /** {@return 当前帧已记录的变量来源状态，读取该表本身不触发额外取数} */
    public static Map<String, Map<String, Object>> currentSourceStates() {
        return currentContext().currentSourceStates();
    }

    /**
     * 更新一个来源的单个状态维度。
     *
     * @param refType 资源类型
     * @param refId 对应资源主键
     * @param dimension 状态维度名称
     * @param value 本轮取值产生的状态值
     */
    public static void putSourceState(String refType, Long refId, String dimension, Object value) {
        currentContext().putSourceState(refType, refId, dimension, value);
    }

    /**
     * 按需加载来源状态，再忽略大小写比较维度值。
     *
     * @param refType 资源类型
     * @param refId 资源主键的字符串形式
     * @param dimension 要核对的状态维度
     * @param expected 预期的状态文本
     * @return 实际值匹配时为 true，缺少状态时为 false
     */
    public static boolean sourceStatusMatches(String refType, String refId, String dimension, String expected) {
        return currentContext().sourceStatusMatches(refType, refId, dimension, expected);
    }

    /**
     * 检查是否需要对当前参数执行常量保护。
     *
     * @param context 执行前的参数对象
     * @return 已登记常量且 Map 中所有对应值都与登记快照相同时为 true
     */
    public static boolean containsRegisteredConstants(Object context) {
        return currentContext().containsRegisteredConstants(context);
    }

    /**
     * 恢复常量根字段，保留其他字段的当前值。
     *
     * @param context 出现异常或常量变更时需要还原的可写参数 Map
     */
    public static void restoreConstants(Object context) {
        currentContext().restoreConstants(context);
    }

    /**
     * 检查引擎保留字段和常量保护，通知监听器并把赋值同步到活动上下文。
     *
     * @param path 脚本写入的字段路径
     * @param value 新的字段值
     * @return 传入的新值，供赋值表达式继续使用
     */
    public static Object setValue(String path, Object value) {
        return currentContext().setValue(path, value);
    }

    /**
     * 递归检查表达式追踪并同步赋值。
     *
     * @param traces 本次执行的表达式追踪树
     * @param context 同一次执行的参数 Map
     */
    public static void syncTraceAssignments(List<ExpressionTrace> traces, Object context) {
        currentContext().syncTraceAssignments(traces, context);
    }

}
