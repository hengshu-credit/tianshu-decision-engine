package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.alibaba.fastjson.TypeReference;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.server.artifact.CanonicalJson;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 仅管理端试运行安装的调用域；正式 API 调用不读取或创建试运行状态。 */
final class ExternalApiTrialContext implements AutoCloseable {
    private static final long STEP_IDENTITY_RANGE = 1L << 16;
    private static final long MAX_ROW_ID = (Long.MAX_VALUE - (STEP_IDENTITY_RANGE - 1)) / STEP_IDENTITY_RANGE;
    private static final ThreadLocal<ExternalApiTrialContext> CURRENT = new ThreadLocal<>();
    private final ExternalApiTrialContext previous = CURRENT.get();
    final String trialId;
    final long expiresAt;
    final long rootIdentity;
    final JSONObject snapshot;
    private final Runnable verifyLease;
    private final Consumer<Map<String, Object>> persist;
    private final Set<String> callbacks = new LinkedHashSet<>();
    private final Set<String> tokenKeys = new LinkedHashSet<>();
    private final Map<Long, String> callIds = new LinkedHashMap<>();
    private Map<String, Object> continuation;

    /**
     * 初始化外数接口试算的运行参数。
     *
     * @param trialId 外数试算任务标识
     * @param rowId 行主键
     * @param expiresAt 到期时间
     * @param snapshot 本次操作所依据的快照
     * @param saved 已保存的记录
     * @param verifyLease 要在当前执行策略下运行的任务
     * @param persist 接收处理结果的回调
     */
    ExternalApiTrialContext(String trialId, long rowId, long expiresAt, JSONObject snapshot,
                            Map<String, Object> saved, Runnable verifyLease,
                            Consumer<Map<String, Object>> persist) {
        this.trialId = trialId;
        this.expiresAt = expiresAt;
        this.snapshot = snapshot;
        this.rootIdentity = rootIdentity(rowId);
        callIds.put(rootIdentity, trialId);
        Set<String> uniqueCalls = new LinkedHashSet<>();
        uniqueCalls.add(trialId);
        JSONObject indexes = snapshot.getJSONObject("stepIndexes");
        JSONObject stepCalls = snapshot.getJSONObject("stepCallIds");
        if (indexes != null) for (String step : indexes.keySet()) {
            String call = stepCalls == null ? null : stepCalls.getString(step);
            try {
                if (call == null || call.length() != 36 || !UUID.fromString(call).toString().equals(call)
                        || !uniqueCalls.add(call) || callIds.putIfAbsent(stepIdentity(step), call) != null) {
                    throw new IllegalArgumentException();
                }
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("试运行快照缺少有效且独立的步骤调用标识，请核对原调用后重新创建", invalid);
            }
        }
        this.verifyLease = verifyLease;
        this.persist = persist;
        if (saved != null) {
            if (saved.get("continuation") instanceof Map<?, ?> map) continuation = copy(map);
            if (saved.get("callbackIds") instanceof Iterable<?> ids) ids.forEach(id -> callbacks.add(String.valueOf(id)));
            if (saved.get("tokenKeys") instanceof Iterable<?> keys) keys.forEach(key -> tokenKeys.add(String.valueOf(key)));
        }
        CURRENT.set(this);
    }

    /**
     * 获取当前生效的外数接口试算。
     *
     * @return 外数接口试算上下文
     */
    static ExternalApiTrialContext current() { return CURRENT.get(); }

    /**
     * 在当前试算作用域之外运行回调。调用入口见 {@code ExternalApiInvokeService.doInvokeRuleEngine}。
     *
     * @param <T> 调用方约定的返回值类型
     * @param operation 在需要时提供值的回调
     * @return 回调或转换方法产生的值
     */
    static <T> T outside(Supplier<T> operation) {
        ExternalApiTrialContext previous = current();
        CURRENT.remove();
        try { return operation.get(); }
        finally { if (previous != null) CURRENT.set(previous); }
    }

    /** 检查试算是否仍允许继续。调用入口见 {@code ExternalApiWorkflow.execute}。 */
    static void check() {
        ExternalApiTrialContext context = current();
        if (context != null) {
            if (System.currentTimeMillis() >= context.expiresAt) throw new Stopped("试运行已过期");
            context.verifyLease.run();
        }
    }

    /**
     * 记录当前处理进度，供中断后恢复。调用入口见 {@code ExternalApiTrialService.execute}。
     *
     * @param pending 待处理
     */
    static void checkpoint(Map<String, Object> pending) {
        ExternalApiTrialContext context = current();
        if (context != null) {
            context.continuation = pending == null ? null : copy(pending);
            context.persist.accept(context.state());
        }
    }

    /**
     * 登记试算回调相关信息。调用入口见 {@code ExternalApiCallbackStore.register}。
     *
     * @param id 目标记录的标识
     */
    void callback(String id) {
        callbacks.add(id);
        persist.accept(state());
    }

    /**
     * 记录试算用令牌情况。
     *
     * @param key 查找或写入时使用的键
     */
    void token(String key) {
        if (tokenKeys.add(key)) persist.accept(state());
    }

    /**
     * 读取外数接口试算当前状态。调用入口见 {@code token}。
     *
     * @return 包含{@code continuation}、{@code callbackIds}、{@code tokenKeys}字段的映射
     */
    Map<String, Object> state() {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("continuation", continuation);
        state.put("callbackIds", new ArrayList<>(callbacks));
        state.put("tokenKeys", new ArrayList<>(tokenKeys));
        return state;
    }

    /**
     * 取得本次试算绑定的数据源。调用入口见 {@code ExternalApiInvokeService.invocationDatasource}。
     *
     * @param id 目标记录主键
     * @return 外数数据源
     */
    RuleExternalDatasource datasource(Long id) {
        JSONObject sources = snapshot.getJSONObject("datasources");
        return sources == null ? null : sources.getObject(String.valueOf(id), RuleExternalDatasource.class);
    }

    /**
     * 取得本次试算绑定的接口。调用入口见 {@code ExternalApiInvokeService.invocationApi}。
     *
     * @param id 目标记录主键
     * @return 外数接口配置
     */
    RuleExternalApiConfig api(Long id) {
        JSONObject apis = snapshot.getJSONObject("apis");
        return apis == null ? null : apis.getObject(String.valueOf(id), RuleExternalApiConfig.class);
    }

    /**
     * 生成区分试算步骤的标识。
     *
     * @param stepId 步骤标识
     * @return 区分试算步骤的标识
     */
    long stepIdentity(String stepId) {
        JSONObject indexes = snapshot.getJSONObject("stepIndexes");
        Integer ordinal = indexes == null ? null : indexes.getInteger(stepId);
        if (ordinal == null || ordinal <= 0 || ordinal > 65535) throw new IllegalArgumentException("试运行步骤不在冻结快照中");
        return Math.subtractExact(rootIdentity, ordinal.longValue());
    }

    /**
     * 用负数地址隔离试运行临时资源，并为每个步骤预留低 16 位序号空间。
     * 先校验再计算，避免恶意或损坏的数据库 ID 把清理流程打成 ArithmeticException。
     *
     * @param rowId 行主键
     * @return 根身份
     */
    static long rootIdentity(long rowId) {
        if (rowId <= 0 || rowId > MAX_ROW_ID) {
            throw new IllegalArgumentException("试运行内部身份超出可用范围");
        }
        return -rowId * STEP_IDENTITY_RANGE;
    }

    /**
     * 取得本步骤的调用标识。
     *
     * @param identity 身份
     * @return 本步骤的调用标识
     */
    String callId(Long identity) {
        String value = callIds.get(identity == null ? rootIdentity : identity);
        if (value == null) throw new IllegalArgumentException("调用身份未包含在试运行冻结快照中");
        return value;
    }

    /**
     * 定位试算关联的资源。调用入口见 {@code ExternalApiInvokeService.logTokenCall}。
     *
     * @param id 目标记录主键
     * @return 试算关联的资源
     */
    static Long resourceId(Long id) { return id != null && id < 0 && current() != null ? null : id; }

    /**
     * 复制外数接口试算，供后续处理使用。调用入口见 {@code checkpoint}。
     *
     * @param value 待解析的键值数据
     * @return 复制后的试算上下文数据
     */
    static Map<String, Object> copy(Map<?, ?> value) {
        // 共享对象按业务值复制，不能让 Fastjson 的 $ref 改变恢复时的路径取值。
        return JSON.parseObject(CanonicalJson.write(value), new TypeReference<LinkedHashMap<String, Object>>() { });
    }

    /** 关闭外数接口试算，释放运行期间持有的资源。 */
    @Override public void close() {
        if (previous == null) CURRENT.remove();
        else CURRENT.set(previous);
    }

    /** 表示试算流程需要停止，不再继续执行后续步骤。 */
    static final class Stopped extends IllegalStateException {
        /**
         * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
         *
         * @param message 返回或记录的提示信息
         */
        Stopped(String message) { super(message); }
    }
}
