package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import org.springframework.beans.BeanUtils;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;

/** 正式模型版本执行期间持有的外数配置，仅覆盖该版本明确绑定的接口。 */
public final class FrozenExternalApiScope implements AutoCloseable {
    private static final ThreadLocal<FrozenExternalApiScope> CURRENT = new ThreadLocal<>();
    private static final ThreadLocal<FrozenExternalApiScope> INVOCATION = new ThreadLocal<>();
    private final FrozenExternalApiScope previous;
    private final Map<Long, RuleExternalApiConfig> apis;
    private final Map<Long, RuleExternalDatasource> datasources;
    private final Map<String, String> paths;
    private final String identity;

    /**
     * 初始化冻结外数接口作用域的运行参数。
     *
     * @param apis 接口
     * @param datasources 数据源
     * @param paths 待处理的路径集合
     * @param identity 身份
     */
    private FrozenExternalApiScope(Map<Long, RuleExternalApiConfig> apis, Map<Long, RuleExternalDatasource> datasources,
                                   Map<String, String> paths, String identity) {
        this.previous = CURRENT.get();
        this.apis = apis;
        this.datasources = datasources;
        this.paths = paths;
        this.identity = identity;
        CURRENT.set(this);
    }

    /**
     * 进入已冻结的外数配置作用域。
     *
     * @param apis 接口
     * @param datasources 数据源
     * @param paths 待处理的路径集合
     * @param identity 身份
     * @return 冻结外数接口作用域
     */
    public static FrozenExternalApiScope open(Map<Long, RuleExternalApiConfig> apis,
                                               Map<Long, RuleExternalDatasource> datasources,
                                               Map<String, String> paths, String identity) {
        if (identity == null || identity.isBlank()) throw new IllegalArgumentException("模型外数版本身份不能为空");
        Map<Long, RuleExternalApiConfig> savedApis = new HashMap<>();
        Map<Long, RuleExternalDatasource> savedSources = new HashMap<>();
        datasources.forEach((id, source) -> {
            if (id == null || !id.equals(source.getId())) throw new IllegalArgumentException("冻结数据源 ID 不一致");
            RuleExternalDatasource copy = new RuleExternalDatasource();
            BeanUtils.copyProperties(source, copy);
            savedSources.put(id, copy);
        });
        apis.forEach((id, api) -> {
            if (id == null || !id.equals(api.getId()) || !savedSources.containsKey(api.getDatasourceId()))
                throw new IllegalArgumentException("冻结 API 身份或所属数据源缺失");
            RuleExternalApiConfig copy = new RuleExternalApiConfig();
            BeanUtils.copyProperties(api, copy);
            savedApis.put(id, copy);
        });
        return new FrozenExternalApiScope(Map.copyOf(savedApis), Map.copyOf(savedSources), Map.copyOf(paths), identity);
    }

    /**
     * 按接口主键选择本次可以使用的冻结绑定。调用入口见 {@code bindApi}。
     *
     * @param id 目标记录主键
     * @return 冻结外数接口作用域
     */
    static FrozenExternalApiScope forApi(Long id) {
        var scope = CURRENT.get();
        return scope != null && id != null && scope.apis.containsKey(id) ? scope : null;
    }

    /**
     * 判断冻结外数接口作用域是否生效。
     *
     * @return 冻结外数接口作用域是否生效
     */
    static boolean active() { return CURRENT.get() != null; }

    /**
     * 查找制品中的接口配置。
     *
     * @param id 目标记录主键
     * @return 外数接口配置
     */
    RuleExternalApiConfig api(Long id) { return Objects.requireNonNull(apis.get(id)); }
    /**
     * 查找该版本绑定的数据源。
     *
     * @param id 目标记录主键
     * @return 外数数据源
     */
    RuleExternalDatasource datasource(Long id) { return Objects.requireNonNull(datasources.get(id)); }
    /**
     * 取得已冻结的外数引用路径。
     *
     * @return 已冻结的外数引用路径
     */
    Map<String, String> paths() { return paths; }
    /**
     * 确定本次使用的外数版本身份。
     *
     * @return 本次使用的外数版本身份
     */
    String identity() { return identity; }

    /**
     * 只在匹配的 API 请求内启用冻结数据源、表达式和鉴权，其他 API 即使共用数据源也走常规链路。
     *
     * @param id 目标记录主键
     * @return 关联关系
     */
    static Binding bindApi(Long id) {
        var previous = INVOCATION.get();
        var selected = forApi(id);
        if (previous == selected) return () -> {};
        setInvocation(selected);
        return () -> setInvocation(previous);
    }

    /**
     * 读取作用域内的调用状态。
     *
     * @return 冻结外数接口作用域
     */
    static FrozenExternalApiScope invocation() { return INVOCATION.get(); }

    /**
     * 为当前作用域设置实际执行的外数调用。
     *
     * @param scope 业务作用域
     */
    private static void setInvocation(FrozenExternalApiScope scope) {
        if (scope == null) INVOCATION.remove();
        else INVOCATION.set(scope);
    }

    /** 记录来源和目标之间的关联，执行时据此组织取值。 */
    interface Binding extends AutoCloseable {
        /** 结束冻结外数接口作用域的关联关系的使用，释放本次调用占用的资源。 */
        @Override void close();
    }

    /**
     * 将当前冻结绑定传递给异步任务。调用入口见 {@code SourceResolutionExecutor.submit}。
     *
     * @param <T> 调用方约定的返回值类型
     * @param task 需要调度执行且会返回结果的任务
     * @return {@code Callable<T>} 实例
     */
    static <T> Callable<T> wrap(Callable<T> task) {
        var captured = CURRENT.get();
        if (captured == null) return task;
        return () -> {
            try (var ignored = new FrozenExternalApiScope(captured.apis, captured.datasources, captured.paths, captured.identity)) {
                return task.call();
            }
        };
    }

    /**
     * 关闭冻结外数接口作用域，释放运行期间持有的资源。
     *
     * @throws IllegalStateException 模型外数作用域须在打开线程按嵌套顺序关闭
     */
    @Override public void close() {
        if (CURRENT.get() != this) throw new IllegalStateException("模型外数作用域须在打开线程按嵌套顺序关闭");
        if (previous == null) CURRENT.remove();
        else CURRENT.set(previous);
    }
}
