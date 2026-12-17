package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;

import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.server.derived.IndexedHistoryCount;
import java.time.LocalDateTime;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import com.hengshucredit.rule.server.derived.HistoricalFieldDefinition;
import com.hengshucredit.rule.server.derived.HistoryFieldValues;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.server.artifact.CanonicalJson;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** 保存同一次执行内已经完成的取值、调用和来源状态，供子规则复用以及检查点恢复。禁止在无关请求间共享。 */
public class VariableResolutionInvocationCache {

    private final ConcurrentHashMap<String, CompletableFuture<Map<String, Object>>> apiResponses =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<SourceResolutionResult>> variableResults =
            new ConcurrentHashMap<>();
    /** 同一根规则内共享的 SFTP 文件字节；不进入跨请求检查点，避免持久化文件内容。 */
    private final ConcurrentHashMap<String, CompletableFuture<byte[]>> sftpFiles =
            new ConcurrentHashMap<>();
    private List<RuleVariable> rootVariables = List.of();
    private final Map<Long, RuleExternalApiConfig> apis = new ConcurrentHashMap<>();
    private final Map<Long, RuleExternalDatasource> datasources = new ConcurrentHashMap<>();

    /**
     * 取得本次调用使用的接口配置。
     *
     * @param id 外数接口主键
     * @param load 本次执行首次读取该主键时加载接口配置的回调
     * @return 外数接口配置
     */
    RuleExternalApiConfig api(Long id,
            java.util.function.Function<Long, RuleExternalApiConfig> load) {
        return id == null ? null : apis.computeIfAbsent(id, load);
    }

    /**
     * 取得当前取值对应的数据源。调用入口见 {@code VariableSourceResolver.collectApiConfigDependencies}。
     *
     * @param id 外数数据源主键
     * @param load 本次执行首次读取该主键时加载数据源配置的回调
     * @return 外数数据源
     */
    RuleExternalDatasource datasource(Long id,
            java.util.function.Function<Long, RuleExternalDatasource> load) {
        return id == null ? null : datasources.computeIfAbsent(id, load);
    }

    /**
     * 访问根规则已登记的变量。
     *
     * @return 变量列表
     */
    public List<RuleVariable> rootVariables() { return rootVariables; }

    /**
     * 设置根变量。
     *
     * @param variables 变量集合
     */
    void setRootVariables(List<RuleVariable> variables) {
        rootVariables = List.copyOf(variables);
    }

    /**
     * 封装单次执行的取值缓存使用的字段数量。
     *
     * @param selection 选择
     * @param field 当前处理的字段
     * @param inputJson 输入的JSON文本
     */
    private record FieldCount(IndexedHistoryCount.Selection selection,String field,String inputJson) {}
    private final Map<Object, Map<LocalDateTime, IndexedHistoryCount.Count>> historicalCounts =
            new ConcurrentHashMap<>();

    /**
     * 统计已登记的历史数据。
     *
     * @param selection 选择
     * @param from 查询或统计的时间起点
     * @param loader 在需要时提供值的回调
     * @return 数量
     */
    public IndexedHistoryCount.Count historyCount(
            IndexedHistoryCount.Selection selection, LocalDateTime from,
            Supplier<Map<LocalDateTime, IndexedHistoryCount.Count>> loader) {
        return cachedCount(selection,from,loader);
    }

    /**
     * 统计可追溯的历史字段。
     *
     * @param selection 选择
     * @param field 当前处理的字段
     * @param input 输入数据
     * @param from 查询或统计的时间起点
     * @param loader 在需要时提供值的回调
     * @return 数量
     */
    public IndexedHistoryCount.Count historyFieldCount(IndexedHistoryCount.Selection selection,String field,Object input,
            LocalDateTime from,Supplier<Map<LocalDateTime,IndexedHistoryCount.Count>> loader) {
        return cachedCount(new FieldCount(selection,field,com.alibaba.fastjson.JSON.toJSONString(input)),from,loader);
    }

    /**
     * 统计已经缓存的调用结果数量。供 {@code historyCount} 使用。
     *
     * @param key 查找或写入时使用的键
     * @param from 查询或统计的时间起点
     * @param loader 在需要时提供值的回调
     * @return 数量
     */
    private IndexedHistoryCount.Count cachedCount(Object key, LocalDateTime from,
            Supplier<Map<LocalDateTime,IndexedHistoryCount.Count>> loader) {
        return historicalCounts.compute(key, (ignored, previous) -> {
            if (previous != null && previous.containsKey(from)) return previous;
            var loaded = loader.get();
            if (previous == null || previous.isEmpty()) return loaded;
            var combined = new LinkedHashMap<>(previous);
            combined.putAll(loaded);
            return Map.copyOf(combined);
        }).get(from);
    }

    private final Map<String, HistoricalFieldDefinition> historyDefinitions = new ConcurrentHashMap<>();
    private final Map<String, HistoricalFieldDefinition> historyDefaults = new ConcurrentHashMap<>();
    private final Map<String, Object> fieldResults = new ConcurrentHashMap<>();
    private final Map<String, Object> originalObjectInputs = new ConcurrentHashMap<>();
    /** source key -> the response cache entries it populated. */
    private final Map<String, Set<String>> sourceResponseKeys = new ConcurrentHashMap<>();
    /** response cache key -> source keys that share it. */
    private final Map<String, Set<String>> responseSourceKeys = new ConcurrentHashMap<>();
    /** source fingerprints from the current runtime snapshot. */
    private final Map<String, String> sourceFingerprints = new ConcurrentHashMap<>();
    /** Durable, non-repeatable source steps completed by this logical execution. */
    private final Map<String, SourceStep> completedSteps = new ConcurrentHashMap<>();
    /** 离线回溯中没有历史快照而被置为 null 的来源。 */
    private final Map<String, Map<String, Object>> replayMissingSources = new ConcurrentHashMap<>();
    private volatile SourceStepListener sourceStepListener;
    private String rootOrderTrace;
    private VariableResolutionInvocationCache inheritedCalls;

    /**
     * 继承前一阶段已经计费的外数调用。
     *
     * @param route 路由
     */
    void inheritPaidCalls(VariableResolutionInvocationCache route) {
        this.inheritedCalls = route;
    }

    private final Set<String> recoveredCalls = ConcurrentHashMap.newKeySet();
    private final Map<String,Set<String>> recoveredConsumers = new ConcurrentHashMap<>();

    /**
     * 要求恢复时能够核实原始调用身份。调用入口见 {@code ExternalApiConsumerService.resolveCall}。
     *
     * @param source 原始数据
     * @param apiId 接口主键
     * @param identity 身份
     */
    void requireOriginalIdentity(String source, long apiId, String identity) {
        requireOriginalIdentity(source, apiId, identity, null);
    }

    /**
     * 要求恢复时能够核实原始调用身份。调用入口见 {@code ExternalApiConsumerService.resolveCall}。
     *
     * @param source 原始数据
     * @param apiId 接口主键
     * @param identity 身份
     * @param context 本次调用的上下文
     */
    void requireOriginalIdentity(String source, long apiId, String identity, String context) {
        if (recoveredCalls.contains(identity)) return;
        String prefix = "API_CHAIN:" + apiId + ":";
        for (String key : recoveredCalls) {
            var previous = completedStep(key);
            if (previous == null || "FAILED".equals(previous.getStatus())) continue;
            // A rule and its frozen model may legitimately consume separate contracts for the
            // same variable/API IDs. Never reinterpret an unconfirmed or a legacy call this way.
            Object origin = previous.getMetadata().get("orderCallContext");
            if ("SUCCESS".equals(previous.getStatus())
                    && origin != null
                    && context != null
                    && !context.equals(origin)) continue;
            var consumers = recoveredConsumers.getOrDefault(key, Set.of());
            if (source != null && consumers.contains(source) || consumers.isEmpty() && key.startsWith(prefix))
                throw ExternalApiWaitingException.manualReview("原订单的外数请求身份已变化，请核对原接口配置和入参后恢复");
        }
    }

    /**
     * 查找原始调用记录。调用入口见 {@code ExternalApiConsumerService.resolveCall}。
     *
     * @param key 查找或写入时使用的键
     * @return 来源步骤
     */
    SourceStep originalCall(String key) {
        SourceStep own = completedStep(key);
        return own != null || inheritedCalls == null ? own : inheritedCalls.completedStep(key);
    }
    private final PendingListActions listActions = new PendingListActions();
    /**
     * 取得本次执行尚待写入的名单动作。
     *
     * @return 待写入的名单动作
     */
    PendingListActions listActions() { return listActions; }

    private final Map<String, Integer> actionVisits = new ConcurrentHashMap<>();
    /**
     * 设置订单追踪。
     *
     * @param trace 当前追踪信息
     */
    void setOrderTrace(String trace) { rootOrderTrace = trace; }
    /**
     * 生成可用于重试去重的名单任务标识。
     *
     * @param project 当前项目记录
     * @param rule 当前规则配置
     * @param config 当前使用的配置
     * @param values 同一上下文中的值集合
     * @return 可用于重试去重的名单任务标识，无可用值时返回 null
     */
    String listTaskId(Long project, Map<String,Object> rule, Object config, Object values) {
        if (rootOrderTrace == null) return null;
        var identity = java.util.Arrays.asList(rootOrderTrace, project, rule.get("id"), rule.get("revisionId"), config, values);
        String key = sha256(CanonicalJson.write(identity));
        int visit = actionVisits.merge(key, 1, Integer::sum);
        return java.util.UUID.nameUUIDFromBytes((key + ":" + visit).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private boolean freshExternalCalls;
    private VariableResolutionInvocationCache originalCalls;
    /**
     * 读取本次已经关联的原始调用记录。
     *
     * @return 变量解析调用缓存
     */
    VariableResolutionInvocationCache originalCalls() { return originalCalls == null ? this : originalCalls; }
    /**
     * 共享同一订单内的调用记录。
     *
     * @param parent 上级
     */
    void shareOriginalCalls(VariableResolutionInvocationCache parent) { originalCalls = parent.originalCalls(); }

    /**
     * 设置新的外部调用。
     *
     * @param fresh 是否为本次新加载的结果
     */
    void setFreshExternalCalls(boolean fresh) { freshExternalCalls = fresh; }
    /**
     * 设置恢复期间是否重新发出外数请求。
     *
     * @return 设置恢复期间是否重新发出外数请求
     */
    boolean freshExternalCalls() { return freshExternalCalls; }
    private static final Object NULL_VALUE = new Object();

    /**
     * 收集已经完成的外数调用。
     *
     * @return 已经完成的外数调用列表
     */
    public List<Map<String, Object>> completedApiCalls() {
        List<Map<String, Object>> calls = new ArrayList<>();
        apiResponses.forEach((key, future) -> {
            if (key.startsWith("API_CHAIN:") && future.isDone() && !future.isCompletedExceptionally()) calls.add(copyMap(future.join()));
        });
        return calls;
    }

    /**
     * 在来源步骤结束后接收进度，供调用方保存恢复检查点。
     * Durable sink supplied by the logical execution coordinator. The cache remains usable
     * without a listener for previews and ordinary executions.
     */
    @FunctionalInterface
    public interface SourceStepListener {
        /**
         * 登记来源步骤完成时的通知逻辑。
         *
         * @param step 当前执行步骤
         */
        void onCompleted(SourceStep step);
    }

    /**
     * 表示一个可独立恢复的取值步骤及其已确认的结果。
     * A stable source checkpoint; it never contains pure QL assignment state.
     */
    public static final class SourceStep {
        private final String sourceKey;
        private final String sourceType;
        private final String configDigest;
        private final String inputDigest;
        private final String dependencyDigest;
        private final String status;
        private final Object value;
        private final Map<String, Object> response;
        private final Map<String, Map<String, Object>> sourceStates;
        private final Map<String, Object> metadata;

        /**
         * 构造来源步骤，供单次执行的取值缓存使用。
         *
         * @param sourceKey 来源标识键
         * @param sourceType 来源类型
         * @param configDigest 配置摘要
         * @param inputDigest 输入摘要
         * @param dependencyDigest 依赖摘要
         * @param status 状态值
         * @param value 待处理的原值
         * @param response 本次响应的字段和值
         * @param sourceStates 来源状态
         * @param metadata 关联元数据
         */
        public SourceStep(String sourceKey, String sourceType, String configDigest,
                          String inputDigest, String dependencyDigest, String status,
                          Object value, Map<String, Object> response,
                          Map<String, Map<String, Object>> sourceStates,
                          Map<String, Object> metadata) {
            this.sourceKey = sourceKey;
            this.sourceType = sourceType;
            this.configDigest = configDigest;
            this.inputDigest = inputDigest;
            this.dependencyDigest = dependencyDigest;
            this.status = status;
            this.value = copyValueStatic(value);
            this.response = copyMapStatic(response);
            this.sourceStates = copyStatesStatic(sourceStates);
            this.metadata = copyMapStatic(metadata);
        }

        /**
         * 读取来源键。
         *
         * @return 来源标识键
         */
        public String getSourceKey() { return sourceKey; }
        /**
         * 读取来源类型。
         *
         * @return 来源类型
         */
        public String getSourceType() { return sourceType; }
        /**
         * 读取配置摘要。
         *
         * @return 配置摘要
         */
        public String getConfigDigest() { return configDigest; }
        /**
         * 读取输入摘要。
         *
         * @return 输入摘要
         */
        public String getInputDigest() { return inputDigest; }
        /**
         * 读取依赖摘要。
         *
         * @return 依赖摘要
         */
        public String getDependencyDigest() { return dependencyDigest; }
        /**
         * 读取状态。
         *
         * @return 状态值
         */
        public String getStatus() { return status; }
        /**
         * 读取值。
         *
         * @return 已完成步骤保存的值
         */
        public Object getValue() { return copyValueStatic(value); }
        /**
         * 读取响应。
         *
         * @return 本次调用的响应
         */
        public Map<String, Object> getResponse() { return copyMapStatic(response); }
        /**
         * 读取来源状态。
         *
         * @return 来源状态
         */
        public Map<String, Map<String, Object>> getSourceStates() { return sourceStates; }
        /**
         * 读取元数据。
         *
         * @return 关联元数据
         */
        public Map<String, Object> getMetadata() { return metadata; }

        /**
         * 将调用进度转换成可保存的字段。
         *
         * @return 当前结果
         */
        public Map<String, Object> toMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("sourceKey", sourceKey);
            result.put("sourceType", sourceType);
            result.put("configDigest", configDigest);
            result.put("inputDigest", inputDigest);
            result.put("dependencyDigest", dependencyDigest);
            result.put("status", status);
            result.put("value", "MODEL".equalsIgnoreCase(sourceType) ? null : copyValueStatic(value));
            result.put("response", copyMapStatic(response));
            result.put("sourceStates", copyStatesStatic(sourceStates));
            result.put("metadata", copyMapStatic(metadata));
            return result;
        }

        /**
         * 从已保存字段还原调用进度。
         *
         * @param sourceKey 来源标识键
         * @param raw 尚未转换的原始值
         * @return 来源步骤，无可用值时返回 null
         */
        @SuppressWarnings("unchecked")
        public static SourceStep fromMap(String sourceKey, Object raw) {
            if (!(raw instanceof Map<?, ?> map)) return null;
            Map<String, Object> values = new LinkedHashMap<>();
            map.forEach((key, value) -> values.put(String.valueOf(key), value));
            Map<String, Map<String, Object>> states = new LinkedHashMap<>();
            Object rawStates = values.get("sourceStates");
            if (rawStates instanceof Map<?, ?> stateMap) {
                stateMap.forEach((key, value) -> {
                    if (value instanceof Map<?, ?> item) {
                        Map<String, Object> state = new LinkedHashMap<>();
                        item.forEach((stateKey, stateValue) -> state.put(String.valueOf(stateKey), stateValue));
                        states.put(String.valueOf(key), state);
                    }
                });
            }
            Map<String, Object> response = values.get("response") instanceof Map<?, ?> responseMap
                    ? copyMapStatic(responseMap) : null;
            Map<String, Object> metadata = values.get("metadata") instanceof Map<?, ?> metadataMap
                    ? copyMapStatic(metadataMap) : null;
            return new SourceStep(sourceKey,
                    stringValue(values.get("sourceType")),
                    stringValue(values.get("configDigest")),
                    stringValue(values.get("inputDigest")),
                    stringValue(values.get("dependencyDigest")),
                    stringValue(values.get("status")), values.get("value"), response,
                    states, metadata);
        }

        /**
         * 将输入转换为字符串。
         *
         * @param value 转换前的原始值
         * @return 字符串值
         */
        private static String stringValue(Object value) {
            return value == null ? null : String.valueOf(value);
        }
    }

    /**
     * 设置来源步骤监听器。
     *
     * @param listener 监听器
     */
    public void setSourceStepListener(SourceStepListener listener) {
        this.sourceStepListener = listener;
    }

    /**
     * 判断是否需要在来源完成时写入检查点。
     *
     * @return 是否需要在来源完成时写入检查点
     */
    public boolean hasSourceStepListener() {
        return sourceStepListener != null;
    }

    /**
     * 查找已经完成的来源步骤。调用入口见 {@code pendingStep}。
     *
     * @param sourceKey 来源标识键
     * @return 来源步骤
     */
    public SourceStep completedStep(String sourceKey) {
        return sourceKey == null ? null : completedSteps.get(sourceKey);
    }

    /**
     * 返回待恢复的异步来源；成功步骤和普通失败步骤不会被当作恢复凭据。
     *
     * @param sourceKey 来源标识键
     * @return 来源步骤
     */
    public SourceStep pendingStep(String sourceKey) {
        SourceStep step = completedStep(sourceKey);
        return step != null && "WAITING_EXTERNAL".equalsIgnoreCase(step.getStatus()) ? step : null;
    }

    /**
     * 记录离线回放时缺少的数据来源。调用入口见 {@code VariableSourceResolver.resolveOneVariable}。
     *
     * @param sourceType 来源类型
     * @param sourceKey 来源标识键
     * @param scriptName 规则脚本中的字段名
     */
    public void recordReplayMissing(String sourceType, String sourceKey, String scriptName) {
        if (sourceKey == null) return;
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("sourceType", sourceType);
        item.put("sourceKey", sourceKey);
        item.put("scriptName", scriptName);
        replayMissingSources.putIfAbsent(sourceKey, item);
    }

    /**
     * 读取本次回放缺失的来源清单。
     *
     * @return 本次回放缺失的来源清单
     */
    public List<Map<String, Object>> replayMissingSources() {
        return new ArrayList<>(replayMissingSources.values());
    }

    /**
     * 判断已保存的步骤结果能否用于当前计算。
     *
     * @param sourceKey 来源标识键
     * @param configDigest 配置摘要
     * @param inputDigest 输入摘要
     * @param dependencyDigest 依赖摘要
     * @return 满足条件时返回 true，否则返回 false
     */
    public boolean hasReusableStep(String sourceKey, String configDigest,
                                   String inputDigest, String dependencyDigest) {
        SourceStep step = completedStep(sourceKey);
        return step != null
                && java.util.Objects.equals(step.getConfigDigest(), configDigest)
                && java.util.Objects.equals(step.getInputDigest(), inputDigest)
                && java.util.Objects.equals(step.getDependencyDigest(), dependencyDigest)
                && "SUCCESS".equalsIgnoreCase(step.getStatus());
    }

    /**
     * 保存已完成步骤及其关联结果。
     * Persist first, then expose the step to the in-memory cache.
     * <p>调用入口见 {@code ExternalApiConsumerService.saveCall}。
     *
     * @param step 当前执行步骤
     */
    public void completeStep(SourceStep step) {
        if (step == null || step.getSourceKey() == null) return;
        SourceStepListener listener = sourceStepListener;
        if (listener != null) listener.onCompleted(step);
        completedSteps.put(step.getSourceKey(), step);
    }

    /**
     * 让依赖发生变化的步骤不再参与复用。调用入口见 {@code VariableSourceResolver.refreshCheckpointSources}。
     *
     * @param sourceKey 来源标识键
     */
    public void invalidateStep(String sourceKey) {
        if (sourceKey == null) return;
        completedSteps.remove(sourceKey);
        variableResults.remove(sourceKey);
        fieldResults.remove(sourceKey);
        if (sourceKey.startsWith("MODEL:")) apiResponses.remove(sourceKey);
        Set<String> responseKeys = sourceResponseKeys.remove(sourceKey);
        if (responseKeys != null) {
            for (String responseKey : responseKeys) {
                Set<String> owners = responseSourceKeys.get(responseKey);
                if (owners != null) {
                    owners.remove(sourceKey);
                    if (!owners.isEmpty()) continue;
                    responseSourceKeys.remove(responseKey);
                }
                if (!responseKey.startsWith("API_CHAIN:") || !hasSourceStepListener()) apiResponses.remove(responseKey);
            }
        }
    }

    /**
     * 提取已完成步骤的检查点。
     *
     * @return 按来源索引的已完成步骤
     */
    public Map<String, Object> snapshotCompletedSteps() { return snapshotCompletedSteps(false); }

    /**
     * 提取已完成步骤的检查点。调用入口见 {@code RuleIdempotencyService.snapshotCheckpoint}。
     *
     * @param separateReceipts 是否单独的回执
     * @return 按来源索引的已完成步骤
     */
    Map<String, Object> snapshotCompletedSteps(boolean separateReceipts) {
        Map<String, Object> result = new LinkedHashMap<>();
        completedSteps.forEach((key, step) -> {
            if (!separateReceipts || !"EXTERNAL_API".equals(step.getSourceType())) result.put(key, step.toMap());
        });
        return result;
    }

    /**
     * 仅导出不可重复来源写入的上下文根字段。纯 QL 赋值不进入检查点，
     * 这样规则版本变化后不会把旧的计算变量带入新脚本。
     *
     * @return 可用于恢复本次取值的快照
     */
    public Map<String, Object> snapshotSourceValues() {
        Map<String, Object> result = new LinkedHashMap<>();
        completedSteps.values().forEach(step -> {
            if (step == null) return;
            if (!"SUCCESS".equalsIgnoreCase(step.getStatus())) return;
            Object path = step.getMetadata().get("scriptName");
            if (path == null) path = step.getMetadata().get("modelCode");
            if (path == null || String.valueOf(path).isBlank()) return;
            putPath(result, String.valueOf(path), step.getValue());
        });
        return result;
    }

    /**
     * 从检查点恢复可复用的步骤。调用入口见 {@code RuleIdempotencyService.restoreCheckpoint}。
     *
     * @param values 按字段名或资源键组织的取值
     */
    public void restoreCompletedSteps(Map<String, ?> values) {
        if (values == null) return;
        values.forEach((key, value) -> {
            String identity = ExternalApiRequestPlan.checkpointIdentity(String.valueOf(key));
            SourceStep step = SourceStep.fromMap(identity, value);
            if (step == null) return;
            completedSteps.put(identity, step);
            if ("EXTERNAL_API".equals(step.getSourceType())) {
                recoveredCalls.add(identity);
                Object consumer = step.getMetadata().get("orderSourceKey");
                if (consumer instanceof String name) recoveredConsumers.computeIfAbsent(identity, ignored -> ConcurrentHashMap.newKeySet()).add(name);
            }
            if ("EXTERNAL_API".equals(step.getSourceType()) && !"SUCCESS".equals(step.getStatus())) apiResponses.remove(identity);
            if ("VARIABLE".equalsIgnoreCase(step.getSourceType())
                    && "SUCCESS".equalsIgnoreCase(step.getStatus())) {
                Object scriptName = step.getMetadata().get("scriptName");
                restoreVariableResult(step.getSourceKey(), scriptName == null ? null : String.valueOf(scriptName),
                        step.getValue(), step.getSourceStates());
            } else if (("MODEL".equalsIgnoreCase(step.getSourceType())
                    || "EXTERNAL_API".equalsIgnoreCase(step.getSourceType()))
                    && "SUCCESS".equalsIgnoreCase(step.getStatus())) {
                Map<String, Object> response = step.getResponse();
                if (response == null && step.getValue() instanceof Map<?, ?> map) {
                    response = copyMapStatic(map);
                }
                if (response != null) restoreResponse(step.getSourceKey(), response);
                associateResponse(step.getSourceKey(), step.getSourceKey());
            }
        });
    }

    /**
     * 计算本次来源取值的内容摘要。调用入口见 {@code sourceValueDigestForPath}。
     *
     * @param sourceKey 来源标识键
     * @return 本次来源取值的内容摘要，无可用值时返回 null
     */
    public String sourceValueDigest(String sourceKey) {
        SourceStep step = completedStep(sourceKey);
        if (step == null) return null;
        Object value = step.getValue();
        if (value == null && step.getResponse() != null) value = step.getResponse().get("outputs");
        return sha256(CanonicalJson.write(value));
    }

    /**
     * 计算指定字段路径对应的值摘要。调用入口见 {@code VariableSourceResolver.sourceStepDigests}。
     *
     * @param path 需要定位的路径
     * @return 指定字段路径对应的值摘要，无可用值时返回 null
     */
    public String sourceValueDigestForPath(String path) {
        if (path == null) return null;
        for (SourceStep step : completedSteps.values()) {
            Object scriptName = step.getMetadata().get("scriptName");
            Object modelCode = step.getMetadata().get("modelCode");
            String candidate = scriptName == null ? modelCode == null ? null
                    : String.valueOf(modelCode) : String.valueOf(scriptName);
            if (candidate != null && (path.equals(candidate) || path.startsWith(candidate + ".")
                    || path.startsWith(candidate + "["))) {
                return sourceValueDigest(step.getSourceKey());
            }
        }
        return null;
    }

    /**
     * 取得用于核对来源配置的指纹。调用入口见 {@code VariableSourceResolver.sourceStepDigests}。
     *
     * @param sourceKey 来源标识键
     * @return 来源指纹
     */
    public String sourceFingerprint(String sourceKey) {
        return sourceKey == null ? null : sourceFingerprints.get(sourceKey);
    }

    /**
     * 登记数据对象路径与原始输入的对应关系。
     *
     * @param paths 待处理的路径集合
     * @param original 修改前的原始数据
     */
    public void registerObjectInputs(Map<String, String> paths, Map<String, Object> original) {
        paths.forEach((key, path) -> {
            if (key.startsWith("DATA_OBJECT:") && HistoryFieldValues.present(original, path)) {
                Object value = HistoryFieldValues.read(original, path);
                originalObjectInputs.put(key, value == null ? NULL_VALUE : copyValue(value));
            }
        });
    }

    /**
     * 登记将用于后续历史查询的字段。
     *
     * @param definitions 规则定义
     */
    public void registerHistoryFields(Map<String, HistoricalFieldDefinition> definitions) {
        if (definitions != null) definitions.forEach(historyDefinitions::putIfAbsent);
    }

    /**
     * 补充历史查询所需的默认字段配置。
     *
     * @param definitions 规则定义
     */
    public void registerHistoryDefaults(Map<String, HistoricalFieldDefinition> definitions) {
        if (definitions != null) definitions.forEach(historyDefaults::putIfAbsent);
    }

    /**
     * 保留已成功解析的单个字段结果。
     *
     * @param key 查找或写入时使用的键
     * @param value 待处理的原值
     */
    public void rememberFieldResult(String key, Object value) {
        fieldResults.putIfAbsent(key, value == null ? NULL_VALUE : copyValue(value));
    }

    /**
     * 返回当前根执行已成功取得的来源结果，供跨请求检查点持久化。
     *
     * @return 可用于恢复本次取值的快照
     */
    public Map<String, Object> snapshotFieldResults() {
        Map<String, Object> result = new LinkedHashMap<>();
        fieldResults.forEach((key, value) -> result.put(key, value == NULL_VALUE ? null : copyValue(value)));
        return result;
    }

    /**
     * 返回已完成的 API/模型响应；未完成或失败的 Future 不进入检查点。
     *
     * @return 可用于恢复本次取值的快照
     */
    public Map<String, Object> snapshotResponses() { return snapshotResponses(false); }

    /**
     * 保存本次可以用于恢复的响应快照。调用入口见 {@code RuleIdempotencyService.snapshotCheckpoint}。
     *
     * @param separateReceipts 是否单独的回执
     * @return 可用于恢复本次取值的快照
     */
    Map<String, Object> snapshotResponses(boolean separateReceipts) {
        Map<String, Object> result = new LinkedHashMap<>();
        apiResponses.forEach((key, future) -> {
            if (separateReceipts && key.startsWith("API_CHAIN:") && completedSteps.containsKey(key)) return;
            if (future != null && future.isDone() && !future.isCompletedExceptionally()) {
                result.put(key, copyMap(future.getNow(null)));
            }
        });
        return result;
    }

    /**
     * 保存变量值的独立快照。调用入口见 {@code RuleIdempotencyService.snapshotCheckpoint}。
     *
     * @return 变量值的独立快照
     */
    public Map<String, Object> snapshotVariableResults() {
        Map<String, Object> result = new LinkedHashMap<>();
        variableResults.forEach((key, future) -> {
            if (future != null && future.isDone() && !future.isCompletedExceptionally()) {
                SourceResolutionResult value = future.getNow(null);
                if (value != null && value.isResolved()) result.put(key, value.getValue());
            }
        });
        return result;
    }

    /**
     * 记录各来源当前配置的指纹。
     *
     * @return 各来源当前配置的指纹
     */
    public Map<String, String> snapshotSourceFingerprints() {
        return new LinkedHashMap<>(sourceFingerprints);
    }

    /**
     * 还原检查点中登记的来源指纹。调用入口见 {@code RuleIdempotencyService.restoreCheckpoint}。
     *
     * @param values 按字段名或资源键组织的取值
     */
    public void restoreSourceFingerprints(Map<String, String> values) {
        if (values != null) sourceFingerprints.putAll(values);
    }

    /**
     * 用重新计算的来源指纹替换原有集合。调用入口见 {@code VariableSourceResolver.refreshCheckpointSources}。
     *
     * @param values 按字段名或资源键组织的取值
     */
    public void replaceSourceFingerprints(Map<String, String> values) {
        sourceFingerprints.clear();
        if (values != null) sourceFingerprints.putAll(values);
    }

    /**
     * 清除已失效的不匹配的来源。
     * Drops only source results whose ID-bound configuration changed. Shared API responses are
     * retained while another unchanged source still owns the same request cache entry.
     * <p>调用入口见 {@code VariableSourceResolver.refreshCheckpointSources}。
     *
     * @param current 当前生效的值
     * @return 不匹配的来源集合
     */
    public Set<String> invalidateMismatchedSources(Map<String, String> current) {
        Set<String> changed = new HashSet<>();
        if (current == null) current = Collections.emptyMap();
        for (Map.Entry<String, String> entry : new LinkedHashMap<>(sourceFingerprints).entrySet()) {
            if (!java.util.Objects.equals(entry.getValue(), current.get(entry.getKey()))) {
                changed.add(entry.getKey());
            }
        }
        return changed;
    }

    /**
     * 为已完成的来源记录本次使用的指纹。
     *
     * @param sourceKey 来源标识键
     * @param fingerprint 指纹
     */
    public void recordSourceFingerprint(String sourceKey, String fingerprint) {
        if (sourceKey != null && fingerprint != null) sourceFingerprints.put(sourceKey, fingerprint);
    }

    /**
     * 将外数响应缓存键关联到取值来源。调用入口见 {@code restoreCompletedSteps}。
     *
     * @param sourceKey 来源标识键
     * @param responseKey 响应键
     */
    public void associateResponse(String sourceKey, String responseKey) {
        if (sourceKey == null || responseKey == null) return;
        sourceResponseKeys.computeIfAbsent(sourceKey, ignored -> ConcurrentHashMap.newKeySet()).add(responseKey);
        responseSourceKeys.computeIfAbsent(responseKey, ignored -> ConcurrentHashMap.newKeySet()).add(sourceKey);
    }

    /**
     * 保存各取值来源与响应缓存键的对应关系。调用入口见 {@code RuleIdempotencyService.snapshotCheckpoint}。
     *
     * @return 取值来源到已缓存响应的对应关系
     */
    public Map<String, List<String>> snapshotSourceResponseKeys() {
        Map<String, List<String>> result = new LinkedHashMap<>();
        sourceResponseKeys.forEach((key, values) -> result.put(key, new ArrayList<>(values)));
        return result;
    }

    /**
     * 恢复取值来源与响应缓存键的对应关系。调用入口见 {@code RuleIdempotencyService.restoreCheckpoint}。
     *
     * @param values 按字段名或资源键组织的取值
     */
    public void restoreSourceResponseKeys(Map<String, ?> values) {
        if (values == null) return;
        values.forEach((source, rawKeys) -> {
            if (!(rawKeys instanceof Iterable<?> iterable)) return;
            for (Object rawKey : iterable) {
                if (rawKey != null) {
                    String identity = ExternalApiRequestPlan.checkpointIdentity(String.valueOf(rawKey));
                    associateResponse(source, identity);
                    if (!source.equals(identity)) recoveredConsumers.computeIfAbsent(identity, ignored -> ConcurrentHashMap.newKeySet()).add(source);
                }
            }
        });
    }

    /**
     * 从已确认的记录恢复外数响应。调用入口见 {@code restoreCompletedSteps}。
     *
     * @param key 查找或写入时使用的键
     * @param value 待解析的键值数据
     */
    public void restoreResponse(String key, Map<String, Object> value) {
        if (key == null || value == null) return;
        apiResponses.put(ExternalApiRequestPlan.checkpointIdentity(key), CompletableFuture.completedFuture(copyMap(value)));
    }

    /**
     * 恢复已计算的变量值。调用入口见 {@code restoreCompletedSteps}。
     *
     * @param key 查找或写入时使用的键
     * @param scriptName 规则脚本中的字段名
     * @param value 待处理的原值
     */
    public void restoreVariableResult(String key, String scriptName, Object value) {
        restoreVariableResult(key, scriptName, value, Collections.emptyMap());
    }

    /**
     * 恢复已计算的变量值。调用入口见 {@code restoreCompletedSteps}。
     *
     * @param key 查找或写入时使用的键
     * @param scriptName 规则脚本中的字段名
     * @param value 待处理的原值
     * @param sourceStates 来源状态
     */
    public void restoreVariableResult(String key, String scriptName, Object value,
                                      Map<String, Map<String, Object>> sourceStates) {
        if (key == null) return;
        variableResults.putIfAbsent(key, CompletableFuture.completedFuture(
                new SourceResolutionResult(0, scriptName, true, copyValue(value),
                sourceStates, Collections.emptyList())));
    }

    /**
     * 回填单个字段的历史结果。
     *
     * @param key 查找或写入时使用的键
     * @param value 待处理的原值
     */
    public void restoreFieldResult(String key, Object value) {
        if (key != null) fieldResults.putIfAbsent(key, value == null ? NULL_VALUE : copyValue(value));
    }

    /**
     * 汇总输入和取值结果，供后续历史查询使用。
     *
     * @param inputs 规则输入字段集合
     * @param original 修改前的原始数据
     * @param values 按字段名或资源键组织的取值
     * @return 包含{@code version}、{@code fields}、{@code apiIds}字段的映射
     */
    public Map<String, Object> historySnapshot(List<RuleDefinitionInputField> inputs,
            Map<String, Object> original, Map<String, Object> values) {
        Map<String, Object> fields = new LinkedHashMap<>();
        originalObjectInputs.forEach((key, value) -> fields.put(key, value == NULL_VALUE ? null : copyValue(value)));
        Map<String, HistoricalFieldDefinition> definitions = new LinkedHashMap<>(historyDefaults);
        definitions.putAll(historyDefinitions);
        java.util.Set<String> inputKeys = new java.util.HashSet<>();
        java.util.Set<String> resolvedObjectKeys = new java.util.HashSet<>();
        for (RuleDefinitionInputField input : inputs == null ? List.<RuleDefinitionInputField>of() : inputs) {
            if (input.getVarId() == null || input.getRefType() == null) continue;
            String key = input.getRefType() + ":" + input.getVarId();
            HistoricalFieldDefinition definition = definitions.get(key);
            if (definition != null && !"INPUT".equals(definition.source())) continue;
            inputKeys.add(key);
            String path = input.getScriptName() == null ? input.getFieldName() : input.getScriptName();
            if ("DATA_OBJECT".equals(input.getRefType())
                    && !HistoryFieldValues.present(original, path)
                    && fieldResults.containsKey(key)) {
                resolvedObjectKeys.add(key);
                if (definition != null && definition.recordResult()) {
                    Object result = fieldResults.get(key);
                    fields.put(key, result == NULL_VALUE ? null : copyValue(result));
                }
            } else {
                fields.put(key, HistoryFieldValues.read(original, path));
            }
        }
        for (HistoricalFieldDefinition field : definitions.values()) {
            if ("ENGINE".equals(field.source())) {
                fields.put(field.key(), HistoryFieldValues.read(values, field.path()));
                continue;
            }
            Object originalValue = HistoryFieldValues.read(original, field.path());
            if ("INPUT".equals(field.source()) && !resolvedObjectKeys.contains(field.key())
                    && (originalValue != null || inputKeys.contains(field.inputRootKey()))) {
                fields.put(field.key(), originalValue);
            }
            if (field.recordResult() && !"API".equals(field.source()) && !fields.containsKey(field.key())) {
                Object result = fieldResults.get(field.key());
                HistoricalFieldDefinition root = definitions.get(field.inputRootKey());
                if (result == null && root != null && root.path() != null && field.path() != null
                        && fieldResults.containsKey(root.key())
                        && (field.path().equals(root.path()) || field.path().startsWith(root.path() + ".")
                            || field.path().startsWith(root.path() + "["))) {
                    Object source = fieldResults.get(root.key());
                    String suffix = field.path().substring(root.path().length());
                    result = source == NULL_VALUE ? null : suffix.isEmpty() ? copyValue(source)
                            : HistoryFieldValues.read(Map.of("value", source), "value" + suffix);
                    if (result == null) result = NULL_VALUE;
                }
                if (result != null) fields.put(field.key(), result == NULL_VALUE ? null : copyValue(result));
                else if ("INPUT".equals(field.source()) || "COMPUTED".equals(field.source()) || "CONSTANT".equals(field.source())) fields.put(field.key(), HistoryFieldValues.read(values, field.path()));
            }
        }
        List<Long> apiIds = apiResponses.keySet().stream().filter(key -> key.startsWith("API:"))
                .map(VariableResolutionInvocationCache::apiIdFromCacheKey)
                .filter(java.util.Objects::nonNull).distinct().sorted().toList();
        return Map.of("version", 1, "fields", fields, "apiIds", apiIds);
    }

    /**
     * 解析响应缓存键中的外数接口主键。
     *
     * @param key 查找或写入时使用的键
     * @return 缓存键中的接口主键
     */
    private static Long apiIdFromCacheKey(String key) {
        String value = key.substring(4);
        int separator = value.indexOf(':');
        if (separator >= 0) value = value.substring(0, separator);
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * 区分已解析的空值与尚未取值的变量。调用入口见 {@code RuleExecutionReplayService.restoreSourceLogs}。
     *
     * @param key 查找或写入时使用的键
     * @return 本次操作是否成功
     */
    public boolean hasVariableResult(String key) {
        CompletableFuture<SourceResolutionResult> value = variableResults.get(key);
        return value != null && value.isDone();
    }

    /**
     * 复用当前请求已取得的变量值，必要时执行取值回调。调用入口见 {@code VariableSourceResolver.resolveOneVariable}。
     *
     * @param key 查找或写入时使用的键
     * @param supplier 在需要时提供值的回调
     * @return 来源解析结果
     */
    public SourceResolutionResult resolveVariable(String key, Supplier<SourceResolutionResult> supplier) {
        CompletableFuture<SourceResolutionResult> created = new CompletableFuture<>();
        CompletableFuture<SourceResolutionResult> existing = variableResults.putIfAbsent(key, created);
        if (existing == null) {
            try { created.complete(supplier.get()); }
            catch (Throwable error) { created.completeExceptionally(error); }
        }
        return (existing == null ? created : existing).join();
    }

    /**
     * 取出本次请求保存的变量结果。
     *
     * @param key 查找或写入时使用的键
     * @return 来源解析结果
     */
    public SourceResolutionResult variableResult(String key) {
        return variableResults.get(key).join();
    }

    /**
     * 判断当前执行是否已取得该SFTP文件。
     *
     * @param key 查找或写入时使用的键
     * @return 当前执行是否已取得该SFTP文件
     */
    public boolean hasSftpFile(String key) {
        CompletableFuture<byte[]> value = sftpFiles.get(key);
        return value != null && value.isDone() && !value.isCompletedExceptionally();
    }

    /**
     * 合并同一请求内的SFTP文件读取。
     *
     * @param key 查找或写入时使用的键
     * @param loader 需要调度执行且会返回结果的任务
     * @return SFTP文件的字节数组
     * @throws IllegalArgumentException SFTP文件调用键和加载器不能为空
     */
    public byte[] resolveSftpFile(String key, java.util.concurrent.Callable<byte[]> loader) throws Exception {
        if (key == null || loader == null) throw new IllegalArgumentException("SFTP文件调用键和加载器不能为空");
        CompletableFuture<byte[]> created = new CompletableFuture<>();
        CompletableFuture<byte[]> existing = sftpFiles.putIfAbsent(key, created);
        CompletableFuture<byte[]> shared = existing == null ? created : existing;
        if (existing == null) {
            try {
                byte[] content = loader.call();
                created.complete(content == null ? null : content.clone());
            } catch (Throwable failure) {
                created.completeExceptionally(failure);
            }
        }
        try {
            byte[] content = shared.join();
            return content == null ? null : content.clone();
        } catch (CompletionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Exception exception) throw exception;
            if (cause instanceof Error error) throw error;
            throw failure;
        }
    }

    /**
     * 判断给定响应是否已有可复用记录。调用入口见 {@code VariableSourceResolver.resolveVariablesAndModels}。
     *
     * @param key 查找或写入时使用的键
     * @return 给定响应是否已有可复用记录
     */
    public boolean hasResponse(String key) {
        CompletableFuture<Map<String, Object>> value = apiResponses.get(key);
        return value != null && value.isDone();
    }

    /**
     * 按调用标识复用已有结果或执行本次加载。调用入口见 {@code ExternalApiConsumerService.resolveCall}。
     *
     * @param key 查找或写入时使用的键
     * @param supplier 在需要时提供值的回调
     * @return 当前执行可复用的调用结果
     */
    public Map<String, Object> resolve(String key, Supplier<Map<String, Object>> supplier) {
        if (key == null || supplier == null) {
            throw new IllegalArgumentException("API response cache key and supplier must not be null");
        }
        CompletableFuture<Map<String, Object>> created = new CompletableFuture<>();
        CompletableFuture<Map<String, Object>> existing = apiResponses.putIfAbsent(key, created);
        CompletableFuture<Map<String, Object>> shared = existing == null ? created : existing;
        if (existing == null) {
            try {
                created.complete(copyMap(supplier.get()));
            } catch (Throwable e) {
                created.completeExceptionally(e);
            }
        }
        try {
            return copyMap(shared.join());
        } catch (CompletionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw e;
        }
    }

    /**
     * 复制键值数据，供本次调用独立修改。供 {@code resolve} 使用。
     *
     * @param source 供读取或转换的源数据
     * @return 以字符串为键的字段映射，无可用值时返回 null
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> copyMap(Map<String, Object> source) {
        if (source == null) {
            return null;
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            copy.put(entry.getKey(), copyValue(entry.getValue()));
        }
        return copy;
    }

    /**
     * 复制当前字段值。供 {@code copyMap} 使用。
     *
     * @param value 待处理的原值
     * @return 复制当前字段值
     */
    private Object copyValue(Object value) {
        if (value instanceof Map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                copy.put(String.valueOf(entry.getKey()), copyValue(entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List) {
            List<Object> copy = new ArrayList<>();
            for (Object item : (List<?>) value) {
                copy.add(copyValue(item));
            }
            return copy;
        }
        if (value != null && value.getClass().isArray()) {
            int length = Array.getLength(value);
            Object[] copy = new Object[length];
            for (int i = 0; i < length; i++) {
                copy[i] = copyValue(Array.get(value, i));
            }
            return copy;
        }
        return value;
    }

    /**
     * 复制字段映射。供 {@code toMap} 使用。
     *
     * @param source 供读取或转换的源数据
     * @return 以字符串为键的字段映射，无可用值时返回 null
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> copyMapStatic(Map<?, ?> source) {
        if (source == null) return null;
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> copy.put(String.valueOf(key), copyValueStatic(value)));
        return copy;
    }

    /**
     * 避免在恢复记录间共享可变来源状态。供 {@code toMap} 使用。
     *
     * @param source 供读取或转换的源数据
     * @return 复制后的来源状态记录
     */
    private static Map<String, Map<String, Object>> copyStatesStatic(
            Map<String, Map<String, Object>> source) {
        if (source == null || source.isEmpty()) return Collections.emptyMap();
        Map<String, Map<String, Object>> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> copy.put(key, copyMapStatic(value)));
        return Collections.unmodifiableMap(copy);
    }

    /**
     * 复制检查点中可能包含的嵌套值。供 {@code toMap} 使用。
     *
     * @param value 待处理的原值
     * @return 值静态
     */
    private static Object copyValueStatic(Object value) {
        if (value instanceof Map<?, ?> map) return copyMapStatic(map);
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>();
            list.forEach(item -> copy.add(copyValueStatic(item)));
            return copy;
        }
        if (value != null && value.getClass().isArray()) {
            int length = Array.getLength(value);
            List<Object> copy = new ArrayList<>(length);
            for (int i = 0; i < length; i++) copy.add(copyValueStatic(Array.get(value, i)));
            return copy;
        }
        return value;
    }

    /**
     * 沿字段路径回填已恢复的结果。供 {@code snapshotSourceValues} 使用。
     *
     * @param values 按字段名或资源键组织的取值
     * @param path 需要定位的路径
     * @param value 待处理的原值
     */
    @SuppressWarnings("unchecked")
    private static void putPath(Map<String, Object> values, String path, Object value) {
        String[] parts = path.split("\\.");
        Map<String, Object> current = values;
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].trim();
            if (part.isEmpty()) continue;
            if (i == parts.length - 1) {
                current.put(part, copyValueStatic(value));
                return;
            }
            Object child = current.get(part);
            if (!(child instanceof Map<?, ?>)) {
                child = new LinkedHashMap<String, Object>();
                current.put(part, child);
            }
            current = (Map<String, Object>) child;
        }
    }

    /**
     * 计算输入内容的SHA-256摘要。
     *
     * @param value 待处理的原值
     * @return 计算所得的SHA-256摘要
     * @throws IllegalStateException 来源结果摘要计算失败
     */
    private static String sha256(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(bytes.length * 2);
            for (byte item : bytes) result.append(String.format("%02x", item & 0xff));
            return result.toString();
        } catch (Exception e) {
            throw new IllegalStateException("来源结果摘要计算失败", e);
        }
    }
}
