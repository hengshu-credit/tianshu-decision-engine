package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.core.engine.RuntimeWriteTarget;
import com.hengshucredit.rule.server.derived.HistoryFieldValues;

import java.util.AbstractMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** 图规则保留根字段按需解析；对象仅显式开启的引用型叶子延迟取值。 */
final class RuleVariableExecutionContext {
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

        private static String root(String path) { return path.split("[.\\[]", 2)[0]; }

        /**
         * 临时把解析范围收窄到本轮所需来源，取值后同步对象字段和状态。
         * 无论成功与否，都要恢复原范围，避免影响下一次读取。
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

        /** 首次访问图规则的某个根字段时收集对应的直接输入，同时补齐当前路径缺少的引用来源。 */
        private void read(String path) {
            if (!active) return;
            Set<String> selected = new LinkedHashSet<>();
            if (graph && pendingRoots.remove(path)) {
                for (String name : direct) if (name != null && (name.equals(path) || name.startsWith(path + ".") || name.startsWith(path + "["))) selected.add(name);
            }
            selected.addAll(plan.missingSources(path, values, false));
            if (!selected.isEmpty()) resolveNames(selected);
        }

        /** 访问包含未取值子字段的对象时返回路径视图，读取具体叶子后才获取该叶子的来源。 */
        private Object value(String path) {
            read(path);
            Object value = HistoryFieldValues.read(values, path);
            boolean pendingChildren = plan.lazyPaths().stream().anyMatch(target -> target.startsWith(path + ".") && !HistoryFieldValues.present(values, target));
            if (active && pendingChildren && (value instanceof Map || !HistoryFieldValues.present(values, path))) return new ObjectView(path);
            return value;
        }

        @Override public Object get(Object key) { return key instanceof String name ? value(name) : values.get(key); }
        /** 只读已落入参数表的值，供运行时检查写入前状态，避免触发额外外数调用。 */
        @Override public Object runtimeValue(String key) { return values.get(key); }
        @Override public boolean containsKey(Object key) { return values.containsKey(key) || key instanceof String name && plan.lazyPaths().stream().anyMatch(path -> path.startsWith(name + ".")); }
        @Override public Set<Entry<String, Object>> entrySet() { return values.entrySet(); }
        @Override public Object put(String key, Object value) {
            pendingRoots.remove(key);
            return values.put(key, unwrap(value));
        }

        private Object unwrap(Object value) { return value instanceof ObjectView view ? HistoryFieldValues.read(values, view.path) : value; }

        private final class ObjectView extends AbstractMap<String, Object> {
            private final String path;
            private ObjectView(String path) { this.path = path; }
            @Override public Object get(Object key) { return key instanceof String name ? value(path + "." + name) : null; }
            @Override public boolean containsKey(Object key) {
                return key instanceof String name && (HistoryFieldValues.present(values, path + "." + name) || plan.targetPaths().contains(path + "." + name));
            }
            @Override @SuppressWarnings("unchecked") public Set<Entry<String, Object>> entrySet() {
                // Trace/log inspection is a snapshot of values already read, never a reason to call a provider.
                Object current = HistoryFieldValues.read(values, path);
                if (!(current instanceof Map<?, ?> map)) return Set.of();
                return ((Map<String, Object>) map).entrySet();
            }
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

        @Override public void close() { active = false; statusScope.close(); }
    }
}
