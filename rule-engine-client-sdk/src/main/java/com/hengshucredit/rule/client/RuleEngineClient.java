package com.hengshucredit.rule.client;

import com.hengshucredit.rule.client.cache.CachedRule;
import com.hengshucredit.rule.client.cache.L1MemoryCache;
import com.hengshucredit.rule.client.auth.ClientAuthConfig;
import com.hengshucredit.rule.client.auth.ClientRequestAuthenticator;
import com.hengshucredit.rule.client.auth.ProjectClientAuthenticationException;
import com.hengshucredit.rule.client.function.ClientFunctionRegistrar;
import com.hengshucredit.rule.client.log.ExecutionLogReporter;
import com.hengshucredit.rule.client.log.HttpLogReporter;
import com.hengshucredit.rule.client.log.NoOpLogReporter;
import com.hengshucredit.rule.client.log.LogReportTransport;
import com.hengshucredit.rule.client.sync.HttpSyncClient;
import com.hengshucredit.rule.client.sync.RedisSubscriber;
import com.hengshucredit.rule.core.engine.QLExpressEngine;
import com.hengshucredit.rule.core.engine.RuleTerminationSignal;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleExperimentExecuteRequest;
import com.hengshucredit.rule.model.dto.RuleExperimentExecuteResult;
import com.hengshucredit.rule.model.dto.RuleExecutionStatus;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

/**
 * 业务应用使用的规则客户端。每个实例持有一套访问身份、项目配置和执行器。
 * 手工接入时先 build 再 start，应用关闭时调用 close，避免为每笔请求重复创建订阅与心跳。
 * <p>远程模式把执行交给服务端。本地模式通过 HTTP 同步、Redis 通知和定时校准维护规则缓存，
 * 只执行明确支持本地计算的规则。
 */
public class RuleEngineClient {

    private static final Logger log = LoggerFactory.getLogger(RuleEngineClient.class);

    private final RuleEngineClientConfig config;
    private final L1MemoryCache l1Cache;
    private final HttpSyncClient httpSyncClient;
    private final RedisSubscriber redisSubscriber;
    private final QLExpressEngine engine;
    private final ExecutionLogReporter logReporter;
    private final boolean ownsLogReporter;
    private final ClientFunctionRegistrar functionRegistrar;
    private final ClientRuleRuntimeInvoker runtimeRuleInvoker;
    private final ConcurrentHashMap<String, CompletableFuture<CachedRule>> ruleLoads = new ConcurrentHashMap<>();
    private final Object lifecycleLock = new Object();
    private LifecycleState lifecycleState = LifecycleState.STOPPED;
    private ScheduledExecutorService scheduler;
    private volatile long lastSuccessfulSyncMs;

    /** 最近一次完整装载规则与函数目录的时间戳，零表示尚未完成首次同步。 */
    public long getLastSuccessfulSyncMs() { return lastSuccessfulSyncMs; }
    private volatile com.hengshucredit.rule.model.ExternalCodeMapping codeMapping = com.hengshucredit.rule.model.ExternalCodeMapping.DEFAULT;
    /** {@return 本地最近生效的对外结果码映射，首次同步前使用平台默认值} */
    public com.hengshucredit.rule.model.ExternalCodeMapping getCodeMapping() { return codeMapping; }

    /**
     * 由构建器组装本机引擎、缓存、同步器与日志通道。调用 start 后才启动规则同步和订阅。
     *
     * @param config 本客户端的执行与认证选项
     * @param connectionFactory 订阅推送的 Redis 连接工厂，远程执行时可为空
     * @param externalReporter 由调用方管理生命周期的可选日志上报器
     * @param applicationContext 供本机 Bean 函数解析实现的容器
     */
    private RuleEngineClient(RuleEngineClientConfig config, RedisConnectionFactory connectionFactory,
                             ExecutionLogReporter externalReporter, ApplicationContext applicationContext) {
        this.config = config;
        this.engine = new QLExpressEngine();
        this.functionRegistrar = new ClientFunctionRegistrar(engine, applicationContext, config.getProjectCode());
        this.l1Cache = new L1MemoryCache(config.getL1CacheMaxSize(),
                rule -> {
                    if (rule.isRequiresServerExecution()) {
                        // 仅缓存能力描述；调用时已有明确本地门禁，不能让服务端Bean阻断其它规则刷新。
                        rule.setPreparedFunctions(null);
                        rule.setPreparedScript(null);
                        return;
                    }
                    boolean frozen = rule.getFrozenFunctions() != null
                            || rule.getArtifactDigest() != null && !rule.getArtifactDigest().isBlank();
                    rule.setPreparedFunctions(frozen ? functionRegistrar.prepareFrozen(rule.getFrozenFunctions()) : null);
                    rule.setPreparedScript(engine.prepare(rule.getCompiledScript()));
                });
        ClientRequestAuthenticator authenticator = new ClientRequestAuthenticator(
                config.getServerUrl(), config.getHttpTimeoutMs(), resolveAuthConfig(config));
        this.httpSyncClient = new HttpSyncClient(config.getServerUrl(), config.getHttpTimeoutMs(), authenticator);
        this.redisSubscriber = connectionFactory == null ? null
                : new RedisSubscriber(l1Cache, connectionFactory, resolvePushSubscriptionKey(config),
                httpSyncClient::fetchRule);
        this.runtimeRuleInvoker = new ClientRuleRuntimeInvoker(l1Cache, httpSyncClient, engine, config,
                this::getOrLoadRule);
        this.runtimeRuleInvoker.register(engine.getRunner());

        if (config.isServerSideExecution() || !config.isLogReportEnabled()) {
            this.logReporter = new NoOpLogReporter();
            this.ownsLogReporter = true;
        } else if (externalReporter != null) {
            this.logReporter = externalReporter;
            this.ownsLogReporter = false;
        } else {
            if (config.getLogReportTransport() == LogReportTransport.KAFKA) {
                throw new IllegalStateException("Kafka 日志上报需要 spring-kafka 依赖和 KafkaTemplate Bean；"
                        + "手工创建客户端时请提供 KafkaLogReporter");
            }
            this.logReporter = new HttpLogReporter(config.getServerUrl(), config.getHttpTimeoutMs(), authenticator,
                    config.getLogBufferSize(), config.getLogBatchSize(), config.getLogFlushIntervalMs());
            this.ownsLogReporter = true;
        }
    }

    /** {@return 新客户端的配置构造器，每套项目身份分别构造} */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * 启动自有日志上报器。本地模式还会先全量同步，再订阅消息并启动心跳。
     * 已启动时重复调用无效。普通同步失败可能只记日志，业务就绪检查应核对所需规则是否可用。
     *
     * @throws ProjectClientAuthenticationException 初次同步的项目鉴权被拒绝
     */
    public void start() {
        synchronized (lifecycleLock) {
            if (lifecycleState == LifecycleState.STARTED) {
                log.debug("RuleEngineClient is already started");
                return;
            }
            lifecycleState = LifecycleState.STARTING;
            startOwnedLogReporter();
            log.info("RuleEngineClient starting: serverUrl={}, appName={}, projectCode={}, logReporter={}",
                    config.getServerUrl(), config.getAppName(), config.getProjectCode(),
                    logReporter.getClass().getSimpleName());
            try {
                if (!config.isServerSideExecution()) {
                    // 本地执行模式才下载规则、函数并订阅 Redis。
                    lastSuccessfulSyncMs = 0;
                    fullSync();
                    redisSubscriber.setFunctionRegistrar(functionRegistrar);
                    redisSubscriber.start();
                    scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "rule-client-heartbeat");
                        t.setDaemon(true);
                        return t;
                    });
                    if (lastSuccessfulSyncMs == 0 && config.getHeartbeatIntervalMs() > 5000) {
                        scheduleInitialRetry(scheduler);
                    }
                    scheduler.scheduleAtFixedRate(this::syncOnHeartbeat,
                            config.getHeartbeatIntervalMs(), config.getHeartbeatIntervalMs(), TimeUnit.MILLISECONDS);
                }
                lifecycleState = LifecycleState.STARTED;
                log.info("RuleEngineClient started, {} rules cached", l1Cache.size());
            } catch (ProjectClientAuthenticationException e) {
                rollbackStart();
                throw e;
            } catch (RuntimeException e) {
                rollbackStart();
                throw e;
            }
        }
    }

    /** 停止本实例的心跳、订阅和自建日志上报器。外部传入的上报器由其创建方关闭。 */
    public void close() {
        synchronized (lifecycleLock) {
            if (lifecycleState == LifecycleState.STOPPED) {
                closeOwnedLogReporter();
                return;
            }
            lifecycleState = LifecycleState.CLOSING;
            log.info("RuleEngineClient shutting down");
            if (scheduler != null) {
                scheduler.shutdownNow();
                scheduler = null;
            }
            if (redisSubscriber != null) redisSubscriber.stop();
            closeOwnedLogReporter();
            lifecycleState = LifecycleState.STOPPED;
        }
    }

    /**
     * 使用客户端配置的追踪策略执行一次规则，例如 {@code client.execute("SCORE_DEMO", Map.of("age", 30))}。
     *
     * @param ruleCode 已授权、已发布的规则编码，保留原大小写
     * @param params 按规则输入契约传业务字段，无参用空 Map。这里不再包一层 params。
     *     本地执行可能写入可变 Map，请按请求隔离
     * @return 先检查 isSuccess()，再取 getResult()。业务判断为 false 也可能执行成功
     * @throws com.hengshucredit.rule.model.PlatformException 本地模式遇到需要服务端能力的规则等情况
     */
    public RuleResult execute(String ruleCode, Map<String, Object> params) {
        return externalResult(() -> doExecute(ruleCode, params));
    }

    /**
     * 按实验编码将分流请求交给服务端。分组和执行记录统一由服务端管理。
     *
     * @param experimentCode 实验编码
     * @param request 实验输入及分流参数
     * @return 实验执行结果
     * @throws IllegalStateException 当前为本地执行模式
     */
    public RuleExperimentExecuteResult executeExperiment(String experimentCode,
                                                          RuleExperimentExecuteRequest request) {
        if (!config.isServerSideExecution()) {
            throw new IllegalStateException("分流实验仅支持服务端执行模式");
        }
        return httpSyncClient.executeExperiment(experimentCode, request);
    }

    /**
     * 查询服务端已受理请求的进度。
     *
     * @param traceId 首次受理返回的根追踪号
     * @return 远程执行状态，完成后可读取结果
     * @throws IllegalStateException 本地纯计算模式没有跨请求状态
     */
    public RuleExecutionStatus getExecutionStatus(String traceId) {
        if (!config.isServerSideExecution()) {
            throw new IllegalStateException("本地纯计算模式没有服务端执行状态");
        }
        return httpSyncClient.getExecutionStatus(traceId);
    }

    /**
     * 恢复同一追踪号对应的服务端订单。
     *
     * @param traceId 原请求的根追踪号
     * @param params 原业务入参，直接作为恢复请求体，不能替换成另一笔业务的数据
     * @return 恢复结果，后续仍可用原追踪号查询
     * @throws IllegalStateException 当前为本地执行模式
     */
    public RuleResult resumeExecution(String traceId, Map<String, Object> params) {
        if (!config.isServerSideExecution()) {
            throw new IllegalStateException("本地纯计算模式没有服务端恢复状态");
        }
        return httpSyncClient.resumeExecution(traceId, params);
    }

    /**
     * 使用对象传参。Map 走键值路径，普通对象在本地直接交给字段上下文，远程模式随请求序列化。
     *
     * @param ruleCode 已发布的规则编码
     * @param paramObj 与规则字段对应的 Java 对象，传 null 时按空 Map 处理
     * @return 包含执行状态、业务结果和追踪号的响应
     */
    public RuleResult execute(String ruleCode, Object paramObj) {
        return externalResult(() -> doExecute(ruleCode, paramObj == null ? Collections.emptyMap() : paramObj));
    }

    /**
     * 在本地执行结束后应用最近同步的对外结果码映射。远程响应已由服务端处理，避免再次映射。
     *
     * @param action 执行规则并产生标准结果的回调
     * @return 应用相应结果码映射后的业务结果
     */
    private RuleResult externalResult(java.util.function.Supplier<RuleResult> action) {
        try {
            RuleResult result = action.get();
            return config.isServerSideExecution() ? result : result.mapExternal(codeMapping);
        } catch (com.hengshucredit.rule.model.PlatformException error) {
            if (!config.isServerSideExecution() && !error.externalMapping().enabled()) error.mapExternal(codeMapping);
            throw error;
        }
    }

    /**
     * 按单次请求覆盖客户端的应用名和追踪配置，不修改客户端默认值。
     *
     * @param ruleCode 路径或业务调用指定的规则编码
     * @param input 非空请求对象，业务字段放入 params。traceEnabled 和 clientAppName 为 null 时继承客户端配置
     * @return 与 execute 一致的业务结果
     */
    public RuleResult executeRequest(String ruleCode, com.hengshucredit.rule.model.RuleExecutionRequest input) {
        return externalResult(() -> doExecute(ruleCode, input.getParams(), input.getTraceEnabled() == null ? config.isTraceEnabled() : input.getTraceEnabled(),
                input.getClientAppName() == null ? config.getAppName() : input.getClientAppName()));
    }

    /**
     * 未提供单次请求选项时，Map 与普通对象都沿用客户端的追踪和应用名配置。
     *
     * @param ruleCode 本次调用的规则编码
     * @param params 业务字段映射或参数对象
     * @return 本次规则执行结果
     */
    private RuleResult doExecute(String ruleCode, Object params) {
        return doExecute(ruleCode, params, config.isTraceEnabled(), config.getAppName());
    }

    /**
     * 远程调用直接返回服务端结果。本地先检查规则能力，再用缓存中的脚本运行，
     * 在退出会话前收集输出和追踪。日志使用执行前记录的输入，避免把执行过程的赋值当作原始输入。
     *
     * @param ruleCode 已授权的规则编码
     * @param params 保留原始 Map 或对象，交给引擎选择键值或对象字段访问方式
     * @param collectTrace 本次解析出的追踪开关，根规则与子规则共用
     * @param appName 本次执行的调用应用名，远程请求和本地上报使用同一取值
     * @return 带业务结果或失败原因的执行记录，对外码映射由外层统一处理
     */
    private RuleResult doExecute(String ruleCode, Object params, boolean collectTrace, String appName) {
        if (config.isServerSideExecution()) {
            return httpSyncClient.executeRule(ruleCode, params, appName, collectTrace);
        }
        long start = System.currentTimeMillis();

        CachedRule cached = getOrLoadRule(ruleCode);
        if (cached == null) {
            RuleResult r = new RuleResult();
            r.setSuccess(false);
            r.setErrorMessage("规则未找到: " + ruleCode);
            r.setPlatformCode(com.hengshucredit.rule.model.PlatformCode.RULE_NOT_FOUND.code());
            return r;
        }
        ensureLocalPureRule(cached);

        String originalInputJson = config.isLogReportEnabled() ? toJsonSafely(params) : null;
        Object bound = runtimeRuleInvoker.bindRootInputs(cached, params);
        runtimeRuleInvoker.enter(cached, bound, collectTrace);
        RuleResult result = new RuleResult();
        try {
            result = engine.execute(cached.getPreparedScript(), bound, collectTrace,
                    runtimeRuleInvoker.requestContext());
        } catch (RuleTerminationSignal e) {
            result.setSuccess(true);
            result.setResult(runtimeRuleInvoker.collectTerminationResult());
        } finally {
            result.setExecuteTimeMs(System.currentTimeMillis() - start);
            com.hengshucredit.rule.model.dto.ExecutionOutputCheck.apply(result);
            runtimeRuleInvoker.completeRoot(result);
            runtimeRuleInvoker.exit();
        }

        reportLog(ruleCode, cached, originalInputJson, result, System.currentTimeMillis() - start, appName);
        return result;
    }

    /**
     * 只上报本地执行。以本次实际使用的缓存条目记录版本和制品，避免并发刷新后归到新版本。
     * 上报异常单独记录，不改变已经交给业务方的决策结果。
     *
     * @param ruleCode 实际调用的规则编码
     * @param cached 本次使用的规则和制品快照
     * @param originalInputJson 执行前序列化的输入
     * @param result 含追踪号、状态和输出的执行结果
     * @param costMs 从开始调用到收尾的耗时毫秒数
     * @param appName 当前请求的应用名
     */
    private void reportLog(String ruleCode, CachedRule cached, String originalInputJson,
                           RuleResult result, long costMs, String appName) {
        if (!config.isLogReportEnabled()) return;
        try {
            RuleExecutionLog entry = new RuleExecutionLog();
            entry.setTraceId(result.getTraceId());
            entry.setRuleCode(ruleCode);
            entry.setProjectCode(config.getProjectCode());
            entry.setExecutionProjectId(cached.getProjectId());
            entry.setRuleVersion(cached.getVersion());
            entry.setRevisionId(cached.getRevisionId());
            entry.setArtifactDigest(cached.getArtifactDigest());
            entry.setModelType(cached.getModelType());
            entry.setSource("CLIENT");
            entry.setClientAppName(appName);
            entry.setInputParams(originalInputJson);
            entry.setOutputResult(toJsonSafely(result.getResult()));
            entry.setSuccess(result.isSuccess() ? 1 : 0);
            entry.setErrorMessage(result.getErrorMessage());
            entry.setExecuteTimeMs(costMs);
            if (result.getTraces() != null) {
                entry.setTraceInfo(toJsonSafely(result.getTraces()));
            }
            logReporter.report(Collections.singletonList(entry));
        } catch (Exception e) {
            log.debug("Log report failed: {}", e.getMessage());
        }
    }

    /**
     * 同一规则首次加载时共享一个进行中的 HTTP 请求。等待者醒来后重新查缓存，
     * 防止加载期间发生下线、覆盖发布或淘汰后仍执行过期对象。
     *
     * @param ruleCode 最新版规则的调用编码
     * @return 当前可执行的缓存条目，未找到时可能为 null
     */
    private CachedRule getOrLoadRule(String ruleCode) {
        CompletableFuture<CachedRule> created;
        while (true) {
            CachedRule cached = l1Cache.get(ruleCode);
            if (cached != null) return cached;
            created = new CompletableFuture<>();
            CompletableFuture<CachedRule> existing = ruleLoads.putIfAbsent(ruleCode, created);
            if (existing == null) break;
            if (awaitRuleLoad(existing) == null) return l1Cache.get(ruleCode);
            // 槽位中的结果可能已下线或被淘汰，重新读取当前缓存，缺失时共享下一次回源。
            ruleLoads.remove(ruleCode, existing);
        }
        try {
            // 首次读取后可能已有上一批加载完成，取得加载槽位后必须再次确认。
            CachedRule loaded = l1Cache.get(ruleCode);
            if (loaded == null) {
                loaded = l1Cache.load(ruleCode, httpSyncClient::fetchRule);
            }
            created.complete(loaded);
            return loaded;
        } catch (Throwable error) {
            created.completeExceptionally(error);
            throw rethrowRuleLoad(error);
        } finally {
            ruleLoads.remove(ruleCode, created);
        }
    }

    /**
     * 等待同一编码的并发加载完成，将原始失败原因传回调用方。
     *
     * @param future 共享的回源任务
     * @return 该次加载取得的规则，使用前仍须重新核对缓存
     */
    private CachedRule awaitRuleLoad(CompletableFuture<CachedRule> future) {
        try {
            return future.join();
        } catch (CompletionException error) {
            throw rethrowRuleLoad(error.getCause() == null ? error : error.getCause());
        }
    }

    /**
     * 统一加载线程和等待线程看到的异常，保留运行时异常或直接抛出严重错误。
     *
     * @param error 拉取规则时捕获的原因
     * @return 原运行时异常或包装后的非法状态异常
     */
    private RuntimeException rethrowRuleLoad(Throwable error) {
        if (error instanceof RuntimeException runtime) return runtime;
        if (error instanceof Error fatal) throw fatal;
        return new IllegalStateException("规则回源加载失败", error);
    }

    /**
     * 为日志序列化输入、输出或追踪。遇到循环引用导致的栈溢出等故障时改记错误标识。
     *
     * @param value 待记录的对象
     * @return 序列化文本或错误标识，空对象引用返回 null
     */
    private String toJsonSafely(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return JSON.toJSONString(value);
        } catch (StackOverflowError e) {
            return "{\"error\":\"JSON_SERIALIZE_STACK_OVERFLOW\"}";
        } catch (Exception e) {
            return "{\"error\":\"JSON_SERIALIZE_FAILED\",\"message\":\"" + escapeJson(e.getMessage()) + "\"}";
        }
    }

    /**
     * 将异常信息嵌入日志序列化失败提示前转义反斜杠和双引号。
     *
     * @param value 异常消息
     * @return 转义后的文本，null 按空串处理
     */
    private String escapeJson(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * 仅本地模式可用。立即拉取指定编码的规则，刷新结果须服从更新的推送。
     *
     * @param ruleCode 希望重新拉取的规则编码
     */
    public void refreshRule(String ruleCode) {
        if (config.isServerSideExecution()) {
            throw new IllegalStateException("serverSideExecution=true 时规则由服务端统一管理，不能刷新本地缓存");
        }
        l1Cache.refresh(ruleCode, () -> httpSyncClient.fetchRule(ruleCode));
    }

    /** 仅本地模式可用。按启动时的顺序同步函数、规则与结果码映射。 */
    public void refreshAll() {
        if (config.isServerSideExecution()) {
            throw new IllegalStateException("serverSideExecution=true 时规则由服务端统一管理，不能刷新本地缓存");
        }
        fullSync();
    }

    /**
     * 本机执行前检查规则是否依赖服务端能力，避免跳过来源解析或状态恢复。
     *
     * @param cached 待执行的规则快照
     * @throws com.hengshucredit.rule.model.PlatformException 本机模式无法执行该规则
     */
    private void ensureLocalPureRule(CachedRule cached) {
        if (config.isServerSideExecution() || cached == null || !cached.isRequiresServerExecution()) return;
        String reason = cached.getServerExecutionReason();
        throw new com.hengshucredit.rule.model.PlatformException(com.hengshucredit.rule.model.PlatformCode.LOCAL_EXECUTION_UNSUPPORTED,
                "规则依赖服务端运行能力，当前为本地纯计算模式；请配置 serverSideExecution=true"
                + (reason == null || reason.isBlank() ? "" : "（" + reason + "）"));
    }

    /**
     * 只读本地缓存，缺失时返回 null，不触发 HTTP 请求。请勿修改返回的共享对象。
     *
     * @param ruleCode 规则调用编码
     * @return 已缓存的最新版或 null
     */
    public CachedRule getRuleInfo(String ruleCode) {
        return l1Cache.get(ruleCode);
    }

    /**
     * 返回当前本地规则缓存数量，供全局同步运行时健康检查使用。
     *
     * @return 当前缓存条目数，包含已缓存的固定版本
     */
    public int cachedRuleCount() {
        return l1Cache.size();
    }

    /**
     * 获取内部 QLExpress 引擎实例，用于注册自定义函数等扩展操作
     *
     * @return 此客户端独有的引擎实例，预解析句柄只能交给该实例执行
     */
    public QLExpressEngine getEngine() {
        return engine;
    }

    /**
     * 获取客户端函数注册器，用于手动注册函数
     *
     * @return 绑定到本地引擎的注册器
     */
    public ClientFunctionRegistrar getFunctionRegistrar() {
        return functionRegistrar;
    }

    /**
     * 按客户端身份同步函数，成功取得完整列表后才替换快照。仅有项目编码但没有正数项目 ID 时跳过。
     *
     * @throws ProjectClientAuthenticationException 上游拒绝本次同步身份
     */
    private boolean syncFunctions() {
        boolean global = config.getProjectId() <= 0
                && (config.getProjectCode() == null || config.getProjectCode().isBlank());
        if (!global && config.getProjectId() <= 0) return true;
        try {
            List<JSONObject> functions = global ? httpSyncClient.fetchFunctionsAll()
                    : httpSyncClient.fetchFunctions(config.getProjectId());
            if (functions == null) return false;
            functionRegistrar.replaceRemoteSnapshot(functions);
            log.info("Function sync completed, {} functions registered", functions.size());
            return true;
        } catch (ProjectClientAuthenticationException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Function sync failed: {}", e.getMessage());
            return false;
        }
    }

    /** 首次未就绪时缩短等待，不在完整同步后新增常驻轮询任务。 */
    private void scheduleInitialRetry(ScheduledExecutorService current) {
        current.schedule(() -> {
            if (lastSuccessfulSyncMs != 0 || current.isShutdown()) return;
            syncOnHeartbeat();
            if (lastSuccessfulSyncMs == 0 && !current.isShutdown()) scheduleInitialRetry(current);
        }, 5, TimeUnit.SECONDS);
    }

    /**
     * 在心跳线程执行全量校准，认证失败时保留下一周期重试机会。
     */
    private void syncOnHeartbeat() {
        try {
            fullSync();
        } catch (ProjectClientAuthenticationException error) {
            log.warn("SDK 心跳同步鉴权失败，将在下一周期重试", error);
        }
    }

    /**
     * 先同步函数，记录缓存修订号后再发起规则请求。合并期间保留其间生效的推送，
     * 只有接受了规则快照才拉取新的结果码映射。
     */
    private synchronized void fullSync() {
        boolean functionsLoaded = syncFunctions();
        try {
            long start = l1Cache.revision();
            List<CachedRule> rules = httpSyncClient.fetchAll();
            if (rules == null) return;
            if (!l1Cache.replaceSnapshot(rules, start)) {
                log.warn("规则全量请求期间的变更超过缓存记录范围，保留当前缓存并等待下一次同步");
                return;
            }
            // 空目录是有效快照，不以缓存条数推断同步是否成功。短暂断网时沿用最后一次成功状态。
            if (functionsLoaded) lastSuccessfulSyncMs = System.currentTimeMillis();
            try { codeMapping = httpSyncClient.fetchCodeMapping(); }
            catch (RuntimeException error) { log.warn("结果码映射同步失败，保留上一生效版本: {}", error.getMessage()); }
            log.debug("Full sync completed, {} rules", rules.size());
        } catch (ProjectClientAuthenticationException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Full sync failed: {}", e.getMessage());
        }
    }

    /**
     * 从真实项目编码生成 Redis 订阅标识，应用名不参与路由。
     *
     * @param config 当前客户端配置
     * @return 去除首尾空白的项目编码，未配置时为 null
     */
    private static String resolvePushSubscriptionKey(RuleEngineClientConfig config) {
        if (config.getProjectCode() != null && !config.getProjectCode().trim().isEmpty()) {
            return config.getProjectCode().trim();
        }
        return null;
    }

    /**
     * 选择上游身份，显式配置优先于旧版项目令牌。
     *
     * @param config 当前客户端配置
     * @return 请求认证配置，未设置凭据时为 null
     */
    private static ClientAuthConfig resolveAuthConfig(RuleEngineClientConfig config) {
        if (config.getAuthConfig() != null) return config.getAuthConfig();
        return config.getToken() == null || config.getToken().isEmpty()
                ? null : ClientAuthConfig.legacyToken(config.getToken());
    }

    /**
     * 启动中途失败时停止已创建的心跳、订阅和自有上报器，恢复可重新启动状态。
     */
    private void rollbackStart() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        if (redisSubscriber != null) redisSubscriber.stop();
        closeOwnedLogReporter();
        lifecycleState = LifecycleState.STOPPED;
    }

    /**
     * 仅关闭客户端自建的上报器，记录关闭异常以便继续清理其他资源。
     */
    private void closeOwnedLogReporter() {
        if (!ownsLogReporter) return;
        try {
            logReporter.close();
        } catch (Exception e) {
            log.warn("Log reporter close failed: {}", e.getMessage());
        }
    }

    /**
     * 随客户端启动自建上报器，外部注入的实例交由其创建方管理。
     */
    private void startOwnedLogReporter() {
        if (ownsLogReporter) {
            logReporter.start();
        }
    }

    /**
     * SDK 客户端的生命周期阶段，供并发启动、关闭及启动失败回滚时协调后台资源。
     */
    private enum LifecycleState {
        STOPPED, STARTING, STARTED, CLOSING
    }

    /** 手工创建客户端的链式配置。每实例使用一种上游身份，先确定执行位置，再配置本地同步或日志依赖。 */
    public static class Builder {
        private final RuleEngineClientConfig config = new RuleEngineClientConfig();
        private RedisConnectionFactory connectionFactory;
        private ExecutionLogReporter logReporter;
        private ApplicationContext applicationContext;

        /**
         * 指定同步或远程执行的上游。
         *
         * @param serverUrl 服务根地址，例如 {@code http://127.0.0.1:8080}，无需附加接口路径
         * @return 当前构造器
         */
        public Builder serverUrl(String serverUrl) { config.setServerUrl(serverUrl); return this; }
        /**
         * 设置调用记录中的应用名。
         *
         * @param appName 调用方应用标识，例如 order-service
         * @return 当前构造器
         */
        public Builder appName(String appName) { config.setAppName(appName); return this; }
        /**
         * 项目级订阅使用服务端签发凭据对应的真实项目编码。appName 只标识调用应用。
         *
         * @param projectCode 项目编码，仅全局接入时按全局配置省略
         * @return 当前构造器
         */
        public Builder projectCode(String projectCode) { config.setProjectCode(projectCode); return this; }
        /**
         * 使用兼容项目令牌。若另设 authConfig，优先使用显式身份配置。
         *
         * @param token 服务端签发的项目令牌，从部署环境读取
         * @return 当前构造器
         */
        public Builder token(String token) { config.setToken(token); return this; }
        /**
         * 传入完整的访问身份，替换之前选择的鉴权方式。
         *
         * @param authConfig 与服务端授权方式一致的身份配置
         * @return 当前构造器
         */
        public Builder authConfig(ClientAuthConfig authConfig) { config.setAuthConfig(authConfig); return this; }
        /**
         * 配置 HTTP Basic 身份。
         *
         * @param username 项目鉴权账户名
         * @param password 对应鉴权口令
         * @return 当前构造器
         */
        public Builder basicAuth(String username, String password) {
            return authConfig(ClientAuthConfig.basic(username, password));
        }
        /**
         * 按项目约定传递 API Key。
         *
         * @param parameterName 请求头或查询参数名称
         * @param apiKey 由上游签发的密钥
         * @param placement HEADER 放在请求头，QUERY 放在查询参数中
         * @return 当前构造器
         */
        public Builder apiKeyAuth(String parameterName, String apiKey, String placement) {
            return authConfig(ClientAuthConfig.apiKey(parameterName, apiKey, placement));
        }
        /**
         * 为上游请求配置 HMAC 签名。
         *
         * @param accessKey 上游分配的访问标识
         * @param hmacSecret 与访问标识配对的签名密钥
         * @return 当前构造器
         */
        public Builder hmacAuth(String accessKey, String hmacSecret) {
            return authConfig(ClientAuthConfig.hmac(accessKey, hmacSecret));
        }
        /**
         * 配置全局访问签名，服务端用匹配的公钥验签。
         *
         * @param keyId 服务端配置的密钥标识
         * @param privateKey 从密钥管理系统注入的 Ed25519 私钥
         * @return 当前构造器
         */
        public Builder globalKeyAuth(String keyId, String privateKey) {
            return authConfig(ClientAuthConfig.globalKey(keyId, privateKey));
        }
        /**
         * 使用默认密钥标识 default 配置全局访问签名。
         *
         * @param privateKey 与默认公钥匹配的 Ed25519 私钥
         * @return 当前构造器
         */
        public Builder globalKeyAuth(String privateKey) {
            return authConfig(ClientAuthConfig.globalKey(privateKey));
        }
        /**
         * 限定本地规则缓存容量。
         *
         * @param size 正整数条目数，默认 1000
         * @return 当前构造器
         */
        public Builder l1CacheMaxSize(int size) { config.setL1CacheMaxSize(size); return this; }
        /**
         * 设置上游 HTTP 等待时间。超时后需结合订单状态判断是否已经执行。
         *
         * @param ms 超时时间，单位为毫秒，默认 3000
         * @return 当前构造器
         */
        public Builder httpTimeoutMs(int ms) { config.setHttpTimeoutMs(ms); return this; }
        /**
         * 控制本地执行日志上报。服务端执行时由服务端记录。
         *
         * @param enabled 是否上报，手工构建默认开启
         * @return 当前构造器
         */
        public Builder logReportEnabled(boolean enabled) { config.setLogReportEnabled(enabled); return this; }
        /**
         * 选择本地日志传输方式。
         *
         * @param transport 默认为 HTTP，手工启用 KAFKA 时还要注入对应的上报器
         * @return 当前构造器
         */
        public Builder logReportTransport(LogReportTransport transport) { config.setLogReportTransport(transport); return this; }
        /**
         * 设置内置 HTTP 上报器的缓冲容量。
         *
         * @param size 可排队的日志条数，默认 500
         * @return 当前构造器
         */
        public Builder logBufferSize(int size) { config.setLogBufferSize(size); return this; }
        /**
         * 设置内置 HTTP 上报器一次提交的日志条数上限。
         *
         * @param size 每批条数，默认 50
         * @return 当前构造器
         */
        public Builder logBatchSize(int size) { config.setLogBatchSize(size); return this; }
        /**
         * 控制内置 HTTP 上报器等待凑批的时间。
         *
         * @param ms 等待毫秒数，默认 5000
         * @return 当前构造器
         */
        public Builder logFlushIntervalMs(int ms) { config.setLogFlushIntervalMs(ms); return this; }
        /**
         * 项目函数同步用项目主键。未提供正数 ID 且没有项目编码时，会尝试同步全局函数。
         *
         * @param projectId 与项目编码对应的数据库主键
         * @return 当前构造器
         */
        public Builder projectId(long projectId) { config.setProjectId(projectId); return this; }
        /**
         * 设置是否开启表达式追踪，默认 true
         *
         * @param traceEnabled 是否采集表达式轨迹，可由单次请求覆盖
         * @return 当前构造器
         */
        public Builder traceEnabled(boolean traceEnabled) { config.setTraceEnabled(traceEnabled); return this; }
        /**
         * true 委托服务端执行。涉及服务端变量来源或分流实验时选用此模式。
         *
         * @param serverSideExecution 手工构建默认 false，本地模式还需配置 connectionFactory
         * @return 当前构造器
         */
        public Builder serverSideExecution(boolean serverSideExecution) { config.setServerSideExecution(serverSideExecution); return this; }

        /**
         * 提供本地模式的推送订阅连接。
         *
         * @param connectionFactory 由应用管理、连接到服务端所用 Redis 实例的连接工厂
         * @return 当前构造器
         */
        public Builder connectionFactory(RedisConnectionFactory connectionFactory) {
            this.connectionFactory = connectionFactory;
            return this;
        }

        /**
         * 使用由调用方管理生命周期的上报器。关闭上报或委托服务端执行时不使用。
         *
         * @param logReporter 客户端本地执行日志的接收方
         * @return 当前构造器
         */
        public Builder logReporter(ExecutionLogReporter logReporter) {
            this.logReporter = logReporter;
            return this;
        }

        /**
         * 设置 Spring ApplicationContext，用于 BEAN 类型函数注册
         *
         * @param applicationContext 包含已授权函数实现的 Spring 容器
         * @return 当前构造器
         */
        public Builder applicationContext(ApplicationContext applicationContext) {
            this.applicationContext = applicationContext;
            return this;
        }

        /**
         * 构造尚未启动的客户端。手工创建本地客户端还需配置与服务端同实例的 Redis 连接工厂。
         *
         * @return 由调用方负责启动和关闭的实例
         * @throws IllegalStateException 缺少本地 Redis 连接工厂，或本地启用了 Kafka 上报却未提供上报器
         */
        public RuleEngineClient build() {
            if (connectionFactory == null && !config.isServerSideExecution()) {
                throw new IllegalStateException("RedisConnectionFactory is required. " +
                        "Please provide it via builder.connectionFactory(redisConnectionFactory)");
            }
            return new RuleEngineClient(config, connectionFactory, logReporter, applicationContext);
        }
    }
}
