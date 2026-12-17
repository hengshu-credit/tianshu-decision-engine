package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.core.engine.RuntimeWriteTarget;
import com.hengshucredit.rule.server.derived.HistoryFieldValues;

import java.util.AbstractMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** 图规则保留根字段按需解析，只有引用计划显式开启的对象叶子才延迟取值。 */
final class RuleVariableExecutionContext {
    /** 从静态准备入口创建独立取值视图，禁止跨次请求共享状态。 */
    private RuleVariableExecutionContext() { }

    /**
     * 为脚本建立一次执行的取值视图。FLOW 和 TREE 在无需提前获取来源状态时按根字段延迟加载，
     * 对象叶子是否延迟由引用计划决定。请用 try-with-resources 及时解除状态解析器。
     *
     * @param modelType 规则模型类型编码
     * @param values 已绑定的本次参数，解析结果和脚本赋值都会写入其中
     * @param options 请求独占的来源选项，记录本轮需要的字段名与来源状态
     * @param plan 根据实时定义或冻结快照建立的对象字段引用关系
     * @param explicitTargets 从原始请求捕获的显式输入路径，避免自动补值覆盖用户输入
     * @param resolve 读取当前 options 中选定的来源并将结果写入 values 的回调，可能调用多次
     * @return 可直接传给 QL 执行器的 Map 视图
     */
    static Scope prepare(String modelType, Map<String, Object> values,
            VariableResolveOptions options, DataObjectFieldReferenceResolver.ReferencePlan plan,
            Set<String> explicitTargets, Runnable resolve) {
        return new Scope(modelType, values, options, plan, explicitTargets, resolve);
    }

    /** 包装单次规则执行的可写参数映射，区分显式输入、提前解析和首次访问时才取值的字段。 */
    static final class Scope extends AbstractMap<String, Object> implements AutoCloseable, RuntimeWriteTarget {
        private final Map<String, Object> values;
        private final VariableResolveOptions options;
        private final DataObjectFieldReferenceResolver.ReferencePlan plan;
        private final Set<String> explicitTargets;
        private final Runnable resolve;
        private final Set<String> required;
        private final Set<String> direct;
        private final Set<String> statusKeys;
        private final com.hengshucredit.rule.core.engine.RequestContext.SourceStateScope statusScope;
        private final Set<String> pendingRoots = new LinkedHashSet<>();
        private final boolean graph;
        private boolean active = true;

        /**
         * 确定立即解析和延迟读取的字段，并为来源状态按需查询绑定当前请求回调。
         *
         * @param modelType 规则模型类型
         * @param values 可写的本次参数
         * @param options 请求独占的来源配置
         * @param plan 对象字段到上游来源的解析计划
         * @param explicitTargets 进入规则前已赋值的路径
         * @param resolve 按当前选择读取来源的回调
         */
        private Scope(String modelType, Map<String, Object> values, VariableResolveOptions options,
                DataObjectFieldReferenceResolver.ReferencePlan plan, Set<String> explicitTargets, Runnable resolve) {
            this.values = values;
            this.options = options;
            this.plan = plan;
            this.explicitTargets = explicitTargets;
            this.resolve = resolve;
            required = options.getRequiredScriptNames() == null ? Set.of() : new LinkedHashSet<>(options.getRequiredScriptNames());
            direct = plan.withoutBindingNames(required);
            statusKeys = options.getStatusReferenceKeys() == null ? Set.of() : new LinkedHashSet<>(options.getStatusReferenceKeys());
            Set<String> eagerStatus = new LinkedHashSet<>(statusKeys); eagerStatus.removeAll(plan.deferredStatusKeys());
            graph = ("FLOW".equalsIgnoreCase(modelType) || "TREE".equalsIgnoreCase(modelType))
                    && eagerStatus.isEmpty();
            for (String name : required) if (name != null && !name.isBlank()) pendingRoots.add(root(name));
            for (String name : plan.targetPaths()) pendingRoots.add(root(name));
            options.setRequiredNamesUpstreamOnly(true);
            Set<String> initial = graph ? new LinkedHashSet<>() : new LinkedHashSet<>(direct);
            if (!graph) initial.addAll(plan.missingSources(null, values, false));
            resolveNames(initial);
            statusScope = RuntimeContextBridge.currentContext().bindSourceStateResolver(key -> {
                Set<String> selected = plan.sourcesForStatus(key, values);
                if (!selected.isEmpty()) resolveNames(selected);
            });
        }

        /**
         * 从嵌套对象路径或数组访问中截取根字段名。
         *
         * @param path 相对于运行参数根节点的访问路径
         * @return 首次点号或数组下标之前的字段名
         */
        private static String root(String path) { return path.split("[.\\[]", 2)[0]; }

        /**
         * 临时把解析范围收窄到本轮所需来源，同步对象字段和状态，无论成功与否都恢复原范围。
         *
         * @param selected 当前需要求值的脚本名称集合
         */
        private void resolveNames(Set<String> selected) {
            options.setRequiredScriptNames(selected);
            options.setStatusReferenceKeys(plan.sourceStatusKeys(selected, statusKeys));
            try {
                resolve.run();
                plan.apply(values, explicitTargets, selected);
                plan.copyTargetStates(values, options);
                RuntimeContextBridge.replaceSourceStates(options.getSourceStates());
            } finally { options.setRequiredScriptNames(required); options.setStatusReferenceKeys(statusKeys); }
        }

        /**
         * 首次读取图规则根字段时合并直接输入与当前路径缺失的引用来源，避免重复取值。
         *
         * @param path 相对于运行参数根节点的访问路径
         */
        private void read(String path) {
            if (!active) return;
            Set<String> selected = new LinkedHashSet<>();
            if (graph && pendingRoots.remove(path)) {
                for (String name : direct) if (name != null && (name.equals(path) || name.startsWith(path + ".") || name.startsWith(path + "["))) selected.add(name);
            }
            selected.addAll(plan.missingSources(path, values, false));
            if (!selected.isEmpty()) resolveNames(selected);
        }

        /**
         * 包含延迟子字段时提供路径视图，直到读取具体叶子才获取该字段的实际来源。
         *
         * @param path 相对于运行参数根节点的访问路径
         * @return 已解析的值或支持按需加载的对象视图
         */
        private Object value(String path) {
            read(path);
            Object value = HistoryFieldValues.read(values, path);
            boolean pendingChildren = plan.lazyPaths().stream().anyMatch(target -> target.startsWith(path + ".") && !HistoryFieldValues.present(values, target));
            if (active && pendingChildren && (value instanceof Map || !HistoryFieldValues.present(values, path))) return new ObjectView(path);
            return value;
        }

        /**
         * 为脚本读取入口解析字符串字段，其他键直接查询已绑定参数。
         *
         * @param key 脚本访问的字段键
         * @return 字段值或嵌套对象视图
         */
        @Override public Object get(Object key) { return key instanceof String name ? value(name) : values.get(key); }
        /**
         * 只读已写入参数表的值，供检查赋值前状态，避免触发额外外数调用。
         *
         * @param key 脚本访问的字段键
         * @return 当前已有值，未绑定时为空
         */
        @Override public Object runtimeValue(String key) { return values.get(key); }
        /**
         * 同时考虑已有参数和含延迟子字段的根键，不触发外部取数。
         *
         * @param key 脚本访问的字段键
         * @return 参数视图中是否存在该键
         */
        @Override public boolean containsKey(Object key) { return values.containsKey(key) || key instanceof String name && plan.lazyPaths().stream().anyMatch(path -> path.startsWith(name + ".")); }
        /**
         * 遍历已绑定参数，保持未访问来源的延迟状态。
         *
         * @return 当前参数表的键值对集合
         */
        @Override public Set<Entry<String, Object>> entrySet() { return values.entrySet(); }
        /**
         * 显式赋值后移除该根字段的延迟标记，嵌套路径视图按实际对象写回。
         *
         * @param key 脚本访问的字段键
         * @param value 脚本待写入的值
         * @return 写入前保存的值
         */
        @Override public Object put(String key, Object value) {
            pendingRoots.remove(key);
            return values.put(key, unwrap(value));
        }

        /**
         * 将参数视图转换为底层实际值，防止把内部视图写入业务对象。
         *
         * @param value 脚本待写入的值
         * @return 底层对象或原普通值
         */
        private Object unwrap(Object value) { return value instanceof ObjectView view ? HistoryFieldValues.read(values, view.path) : value; }

        /** 表示带有延迟子字段的嵌套对象，将成员访问转发到根执行视图。 */
        private final class ObjectView extends AbstractMap<String, Object> {
            private final String path;
            /**
             * 绑定当前对象的位置，后续读取成员时在此路径追加字段名。
             *
             * @param path 相对于运行参数根节点的访问路径
             */
            private ObjectView(String path) { this.path = path; }
            /**
             * 通过完整子路径读取一个成员，按需触发引用解析。
             *
             * @param key 脚本访问的字段键
             * @return 对应成员值或下一层对象视图
             */
            @Override public Object get(Object key) { return key instanceof String name ? value(path + "." + name) : null; }
            /**
             * 检查对象内已赋值路径与显式引用目标，无需预先加载来源。
             *
             * @param key 脚本访问的字段键
             * @return 是否能在该对象上访问指定成员
             */
            @Override public boolean containsKey(Object key) {
                return key instanceof String name && (HistoryFieldValues.present(values, path + "." + name) || plan.targetPaths().contains(path + "." + name));
            }
            /**
             * 遍历当前对象已经存在的属性，未形成对象时按空集合处理。
             *
             * @return 已有对象条目集合
             */
            @Override @SuppressWarnings("unchecked") public Set<Entry<String, Object>> entrySet() {
                // Trace/log inspection is a snapshot of values already read, never a reason to call a provider.
                Object current = HistoryFieldValues.read(values, path);
                if (!(current instanceof Map<?, ?> map)) return Set.of();
                return ((Map<String, Object>) map).entrySet();
            }
            /**
             * 沿对象路径建立缺少的中间映射并写入成员，父路径为非对象时报告冲突。
             *
             * @param key 脚本访问的字段键
             * @param value 脚本待写入的值
             * @return 被覆盖的旧成员值
             */
            @Override @SuppressWarnings("unchecked") public Object put(String key, Object value) {
                Map<String, Object> current = values;
                for (String part : path.split("\\.")) {
                    Object child = current.get(part);
                    if (child == null) { child = new LinkedHashMap<String, Object>(); current.put(part, child); }
                    if (!(child instanceof Map)) throw new IllegalArgumentException("对象字段路径不是对象: " + path);
                    current = (Map<String, Object>) child;
                }
                return current.put(key, unwrap(value));
            }
        }

        /** 退出自动关闭块时停用延迟解析并解除本次来源状态回调。 */
        @Override public void close() { active = false; statusScope.close(); }
    }
}
