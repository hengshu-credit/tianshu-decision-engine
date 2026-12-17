package com.hengshucredit.rule.server.service.onnx;

import com.hengshucredit.rule.core.engine.ExecutionCapacityException;

import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtProvider;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;
import ai.onnxruntime.providers.OrtCUDAProviderOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.annotation.PreDestroy;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/** 按模型内容摘要和设备配置复用 ONNX 会话。并发首次加载共享一个任务，推理与元数据读取通过租约防止使用中的会话被淘汰。 */
@Service
public class OnnxRuntimeSessionManager {

    private static final Logger log = LoggerFactory.getLogger(OnnxRuntimeSessionManager.class);
    // 8 种任务各保留 CPU 检查和一种运行配置；这是数量护栏，不代表 native/显存字节预算。
    private static final int DEFAULT_MAX_SESSIONS = 16;
    private final EnvironmentLoader environmentLoader;
    private final int maxSessions;

    @Value("${rule-engine.onnx.intra-op-threads:1}")
    private int intraOpThreads = 1;

    private volatile OrtEnvironment environment;
    private volatile Throwable environmentFailure;
    private final Map<String, CachedSession> sessions = new LinkedHashMap<>(16, 0.75F, true);
    private final Set<CachedSession> retiredSessions = new HashSet<>();
    private final Map<String, LoadingSession> loadingSessions = new LinkedHashMap<>();
    private final Set<LoadingSession> pendingLoads = new HashSet<>();
    private final Map<String, String> cpuFallbacks = new LinkedHashMap<>(16, 0.75F, true);
    private long capacityRejections;
    private long evictions;
    private boolean closed;
    private boolean jvmShutdown;

    /** 为独立调用者采用默认的 16 个会话容量，首次使用时才加载原生库。 */
    public OnnxRuntimeSessionManager() {
        this(DEFAULT_MAX_SESSIONS);
    }

    /**
     * 由 Spring 注入缓存数量上限，按需获取进程内的运行环境。
     *
     * @param maxSessions 加载中、已缓存和等待释放的会话总数上限
     */
    @Autowired
    public OnnxRuntimeSessionManager(
            @Value("${rule-engine.onnx.session-cache-max-entries:16}") int maxSessions) {
        this(() -> OrtEnvironment.getEnvironment(), maxSessions);
    }

    /**
     * 使用可替换的环境加载器与默认容量，便于独立验证延迟初始化。
     *
     * @param environmentLoader 延迟取得原生运行环境的加载器
     */
    OnnxRuntimeSessionManager(EnvironmentLoader environmentLoader) {
        this(environmentLoader, DEFAULT_MAX_SESSIONS);
    }

    /**
     * 指定原生环境来源和缓存容量，非正数上限会在构造时被拒绝。
     *
     * @param environmentLoader 延迟取得原生运行环境的加载器
     * @param maxSessions 加载中、已缓存和等待释放的会话总数上限
     */
    OnnxRuntimeSessionManager(EnvironmentLoader environmentLoader, int maxSessions) {
        if (maxSessions <= 0) throw new IllegalArgumentException("ONNX 会话缓存数量上限必须大于 0");
        this.environmentLoader = environmentLoader;
        this.maxSessions = maxSessions;
    }

    /** 把原生库初始化延迟到首次实际使用，便于部署启动时按需加载。 */
    @FunctionalInterface
    interface EnvironmentLoader {
        /**
         * 在管理器首次需要运行环境时调用。
         *
         * @return 供创建会话与张量共享的原生环境
         */
        OrtEnvironment load();
    }

    /**
     * 封装一次依赖设备的操作，允许管理器在 CUDA 提供方失败后用 CPU 配置重新执行。
     *
     * @param <T> 会话操作的返回类型
     */
    @FunctionalInterface
    interface RuntimeOperation<T> {
        /**
         * 在传入的实际设备上完成本次读取、加载或推理。
         *
         * @param runtimeConfig 运行设备与CUDA参数
         * @return 本次设备操作的结果
         */
        T execute(OnnxRuntimeConfig runtimeConfig);
    }

    /**
     * 创建原生输入张量前取得共享环境。
     *
     * @return 按需初始化并缓存的 ONNX Runtime 环境
     */
    public OrtEnvironment getEnvironment() {
        return environment();
    }

    /**
     * 仅需要 CPU 预热时使用，正式推理须另行取得租约。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @return 预热完成时的缓存会话引用，不附带租约
     */
    public OrtSession session(byte[] modelBytes) {
        return session(modelBytes, OnnxRuntimeConfig.cpu());
    }

    /**
     * 兼容按设备配置预热的入口。推理和元数据读取必须使用租约，不能长期持有这里返回的裸会话。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param runtimeConfig 运行设备与CUDA参数
     * @return 已初始化的会话，必要时为 CPU 回退会话
     */
    public OrtSession session(byte[] modelBytes, OnnxRuntimeConfig runtimeConfig) {
        return withCpuFallback(modelBytes, runtimeConfig,
                config -> sessionExact(modelBytes, config));
    }

    /**
     * 在所选设备执行操作，仅对可识别的提供方故障尝试 CPU 并记住成功回退。容量不足或等待中断时直接报告失败。
     *
     * @param <T> 会话操作的返回类型
     * @param modelBytes ONNX模型文件的完整字节
     * @param runtimeConfig 运行设备与CUDA参数
     * @param operation 按实际设备配置执行且允许重新调用的操作
     * @return 原设备或回退设备上的操作结果
     */
    <T> T withCpuFallback(byte[] modelBytes, OnnxRuntimeConfig runtimeConfig,
                          RuntimeOperation<T> operation) {
        if (modelBytes == null || modelBytes.length == 0) {
            throw new IllegalArgumentException("ONNX 模型内容为空");
        }
        OnnxRuntimeConfig effectiveConfig = runtimeConfig == null ? OnnxRuntimeConfig.cpu() : runtimeConfig;
        synchronized (sessions) {
            ensureOpen();
        }
        if (!effectiveConfig.isCuda()) return operation.execute(effectiveConfig);
        String fallbackKey = sha256(modelBytes) + ':' + effectiveConfig.cacheKey();
        if (cpuFallbackReason(fallbackKey) != null) return operation.execute(OnnxRuntimeConfig.cpu());
        try {
            T cudaResult = operation.execute(effectiveConfig);
            if (cpuFallbackReason(fallbackKey) != null) retireSession(modelBytes, effectiveConfig);
            return cudaResult;
        } catch (ExecutionCapacityException | SessionWaitInterruptedException controlFailure) {
            throw controlFailure;
        } catch (RuntimeException | LinkageError cudaFailure) {
            if (!isProviderFailure(cudaFailure)) throw cudaFailure;
            synchronized (sessions) {
                if (closed || Thread.currentThread().isInterrupted()) throw cudaFailure;
            }
            retireSession(modelBytes, effectiveConfig);
            try {
                T cpuResult = operation.execute(OnnxRuntimeConfig.cpu());
                String reason = failureMessage(cudaFailure);
                boolean newFallback = rememberCpuFallback(fallbackKey, reason);
                if (newFallback) {
                    log.warn("ONNX CUDA 执行失败，已自动回退 CPU；回退记录按会话缓存上限保留。原因: {}", reason);
                }
                return cpuResult;
            } catch (ExecutionCapacityException | SessionWaitInterruptedException controlFailure) {
                controlFailure.addSuppressed(cudaFailure);
                throw controlFailure;
            } catch (RuntimeException | LinkageError cpuFailure) {
                IllegalArgumentException combined = new IllegalArgumentException(
                        "ONNX CUDA 执行失败且 CPU 自动回退也失败；CUDA: " + failureMessage(cudaFailure)
                                + "；CPU: " + failureMessage(cpuFailure), cpuFailure);
                combined.addSuppressed(cudaFailure);
                throw combined;
            }
        }
    }

    /**
     * 根据异常诊断中的 CUDA 或执行提供方标识判断能否尝试 CPU。
     *
     * @param failure 运行时或原生库抛出的异常
     * @return 是否识别为设备提供方故障
     */
    private boolean isProviderFailure(Throwable failure) {
        String message = failureMessage(failure).toLowerCase(java.util.Locale.ROOT);
        return message.contains("cuda") || message.contains("cudnn")
                || message.contains("cublas") || message.contains("execution provider")
                || message.contains("provider");
    }

    /**
     * 检查同一模型与 CUDA 配置最近是否已成功切换到 CPU。
     *
     * @param key 模型摘要与设备配置组成的缓存键
     * @return 保存的失败原因，未发生或已淘汰时为空
     */
    private String cpuFallbackReason(String key) {
        synchronized (sessions) {
            return cpuFallbacks.get(key);
        }
    }

    /**
     * 仅在 CPU 重试成功后保存原始故障原因，按最近访问顺序限制记录总数。
     *
     * @param key 模型摘要与设备配置组成的缓存键
     * @param reason CUDA执行失败的诊断信息
     * @return 本次是否首次写入该回退记录
     */
    private boolean rememberCpuFallback(String key, String reason) {
        synchronized (sessions) {
            if (closed) return false;
            boolean added = cpuFallbacks.putIfAbsent(key, reason) == null;
            while (cpuFallbacks.size() > maxSessions) {
                Iterator<String> oldest = cpuFallbacks.keySet().iterator();
                oldest.next();
                oldest.remove();
            }
            return added;
        }
    }

    /**
     * 按精确设备配置租用会话，首次加载共享创建结果。容量已满时先淘汰最久未使用的空闲会话，无可淘汰项则立即拒绝。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param runtimeConfig 运行设备与CUDA参数
     * @return 调用方须在操作结束时关闭的会话租约
     */
    SessionLease acquireSession(byte[] modelBytes, OnnxRuntimeConfig runtimeConfig) {
        if (modelBytes == null || modelBytes.length == 0) {
            throw new IllegalArgumentException("ONNX 模型内容为空");
        }
        OnnxRuntimeConfig effectiveConfig = runtimeConfig == null ? OnnxRuntimeConfig.cpu() : runtimeConfig;
        String key = sha256(modelBytes) + ':' + effectiveConfig.cacheKey();
        while (true) {
            LoadingSession loading;
            CachedSession evicted = null;
            boolean startsLoading = false;
            synchronized (sessions) {
                ensureOpen();
                CachedSession cached = sessions.get(key);
                if (cached != null) return cached.acquire();
                loading = loadingSessions.get(key);
                if (loading == null) {
                    retiredSessions.removeIf(CachedSession::isClosed);
                    if (loadedSessionCount() >= maxSessions) {
                        evicted = detachIdleSession();
                    } else {
                        loading = new LoadingSession(key);
                        loadingSessions.put(key, loading);
                        pendingLoads.add(loading);
                        startsLoading = true;
                    }
                }
                if (loading != null) loading.waiters++;
            }
            if (evicted != null) {
                // native 关闭期间仍保留退役名额，其他热 key 可以继续获取租约。
                evicted.retire();
                continue;
            }
            if (startsLoading) createAndPublish(loading, modelBytes, effectiveConfig);
            return awaitLease(loading);
        }
    }

    /**
     * 在缓存锁外创建原生会话，再向等待者发布成功或异常。已被退役的加载结果不再进入缓存。
     *
     * @param loading 该缓存键共享的加载任务
     * @param bytes 模型文件字节
     * @param config 创建本次会话的实际设备配置
     */
    private void createAndPublish(LoadingSession loading, byte[] bytes, OnnxRuntimeConfig config) {
        CachedSession created;
        try {
            created = createCachedSession(bytes, config);
        } catch (Throwable failure) {
            synchronized (sessions) {
                pendingLoads.remove(loading);
                loadingSessions.remove(loading.key, loading);
                loading.future.completeExceptionally(failure);
            }
            return;
        }
        boolean retire;
        boolean skipNativeClose;
        synchronized (sessions) {
            pendingLoads.remove(loading);
            retire = closed || loading.retired || loadingSessions.get(loading.key) != loading;
            skipNativeClose = jvmShutdown;
            loadingSessions.remove(loading.key, loading);
            if (retire) {
                if (!skipNativeClose) retiredSessions.add(created);
                loading.future.completeExceptionally(new IllegalStateException("ONNX 会话创建完成前已退役或关闭"));
            } else {
                sessions.put(loading.key, created);
                // 发布与各等待者取得真实租约之间，临时租约阻止空闲淘汰。
                loading.pin = created.acquire();
                loading.future.complete(created);
            }
        }
        if (retire && !skipNativeClose) created.retire();
    }

    /**
     * 等待共享加载结果后复核会话仍可用。最后一名等待者负责释放发布期间的临时租约。
     *
     * @param loading 该缓存键共享的加载任务
     * @return 当前调用者独立持有的租约
     */
    private SessionLease awaitLease(LoadingSession loading) {
        try {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            CachedSession cached = loading.future.get();
            synchronized (sessions) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                ensureOpen();
                if (loading.retired || sessions.get(loading.key) != cached) {
                    throw new IllegalStateException("ONNX 会话已退役，请重新获取");
                }
                return cached.acquire();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SessionWaitInterruptedException(interrupted);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException("ONNX 会话创建失败", cause);
        } finally {
            SessionLease pin = null;
            synchronized (sessions) {
                loading.waiters--;
                if (loading.waiters == 0) {
                    pin = loading.pin;
                    loading.pin = null;
                }
            }
            if (pin != null) pin.close();
        }
    }

    /**
     * CUDA 故障后按具体配置撤下已加载及加载中的会话，让已有租约正常用完再释放。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param runtimeConfig 运行设备与CUDA参数
     */
    void retireSession(byte[] modelBytes, OnnxRuntimeConfig runtimeConfig) {
        if (modelBytes == null || modelBytes.length == 0 || runtimeConfig == null || !runtimeConfig.isCuda()) return;
        String key = sha256(modelBytes) + ':' + runtimeConfig.cacheKey();
        CachedSession cached;
        synchronized (sessions) {
            cached = sessions.remove(key);
            if (cached != null) retiredSessions.add(cached);
            LoadingSession loading = loadingSessions.remove(key);
            if (loading != null) loading.retire();
        }
        if (cached != null) cached.retire();
    }

    /**
     * 在指定设备取得并立即归还预热租约，供兼容接口确认会话可创建。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param runtimeConfig 运行设备与CUDA参数
     * @return 预热时获取的裸会话引用
     */
    OrtSession sessionExact(byte[] modelBytes, OnnxRuntimeConfig runtimeConfig) {
        try (SessionLease lease = acquireSession(modelBytes, runtimeConfig)) {
            return lease.session();
        }
    }

    /** 持有会话集合锁时检查管理器状态，关闭后拒绝创建或分配会话。 */
    private void ensureOpen() {
        if (closed) throw new IllegalStateException("ONNX 会话管理器已关闭");
    }

    /**
     * 计算当前已经占用或预留的容量，包含退役中及尚未创建完成的会话。
     *
     * @return 计入容量上限的会话数量
     */
    private int loadedSessionCount() {
        return sessions.size() + retiredSessions.size() + pendingLoads.size();
    }

    /**
     * 在缓存锁内摘除最久未使用的空闲会话，先转入待释放集合，全部在用时计入容量拒绝。
     *
     * @return 交由锁外执行原生资源回收的缓存项
     */
    private CachedSession detachIdleSession() {
        Iterator<CachedSession> candidates = sessions.values().iterator();
        while (candidates.hasNext()) {
            CachedSession candidate = candidates.next();
            if (!candidate.isIdle()) continue;
            candidates.remove();
            retiredSessions.add(candidate);
            evictions++;
            return candidate;
        }
        capacityRejections++;
        throw new SessionCapacityException(maxSessions);
    }

    /**
     * 清理已结束的退役记录并采集会话容量快照，供运行能力监控使用。
     *
     * @return 缓存、加载、退役、淘汰和拒绝计数
     */
    public Map<String, Object> sessionCacheMetrics() {
        synchronized (sessions) {
            retiredSessions.removeIf(CachedSession::isClosed);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("maxEntries", maxSessions);
            result.put("cachedSessions", sessions.size());
            result.put("retiredSessions", retiredSessions.size());
            result.put("loadingSessions", pendingLoads.size());
            result.put("loadedSessions", loadedSessionCount());
            result.put("evictions", evictions);
            result.put("capacityRejections", capacityRejections);
            return result;
        }
    }

    /** 标明会话缓存已满且没有安全可淘汰项，调用方按容量限制处理。 */
    public static final class SessionCapacityException extends ExecutionCapacityException {
        /**
         * 在拒绝新会话时提供当前配置上限。
         *
         * @param maximum 允许同时占用的最大会话数
         */
        private SessionCapacityException(int maximum) {
            super(Resource.ONNX_SESSION_CACHE, "ONNX 会话数量已达上限（" + maximum
                    + "），当前会话正在加载、使用或等待释放，请稍后重试或调整 rule-engine.onnx.session-cache-max-entries");
        }
    }

    /** 区分等待线程中断和设备失败，防止等待者取消时触发无关的 CPU 重试。 */
    private static final class SessionWaitInterruptedException extends IllegalStateException {
        /**
         * 封装等待共享会话期间的中断原因。
         *
         * @param cause 阻塞等待收到的原始中断异常
         */
        private SessionWaitInterruptedException(InterruptedException cause) {
            super("等待 ONNX 会话创建被中断", cause);
        }
    }

    /** 为同一缓存键的并发请求保留一个加载名额和共享结果，从发布到全部等待者取得租约期间保护新会话。 */
    private static final class LoadingSession {
        private final String key;
        private final CompletableFuture<CachedSession> future = new CompletableFuture<>();
        private int waiters;
        private SessionLease pin;
        private boolean retired;

        /**
         * 在开始原生创建前登记要加载的模型和设备组合。
         *
         * @param key 模型摘要与设备配置组成的缓存键
         */
        private LoadingSession(String key) { this.key = key; }

        /** 停止分发本次加载结果并唤醒等待者，稍后才完成的原生会话由创建方回收。 */
        private void retire() {
            retired = true;
            future.completeExceptionally(new IllegalStateException("ONNX 会话创建任务已退役或关闭"));
        }
    }

    /**
     * 用模型内容和设备选项创建缓存项，构造失败时释放已申请的原生配置。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param config 创建本次会话的实际设备配置
     * @return 共同持有会话、基础选项和 CUDA 选项的缓存项
     */
    CachedSession createCachedSession(byte[] modelBytes, OnnxRuntimeConfig config) {
        SessionResources resources = null;
        try {
            resources = createOptions(config);
            OrtSession created = environment().createSession(modelBytes, resources.options);
            return new CachedSession(created, resources.options, resources.cudaOptions);
        } catch (OrtException | LinkageError e) {
            if (resources != null) resources.close();
            String prefix = config.isCuda()
                    ? "无法使用 CUDA 加载 ONNX 模型，请检查 CUDA、cuDNN 与 ONNX Runtime 版本: "
                    : "无法加载 ONNX 模型: ";
            throw new IllegalArgumentException(prefix + e.getMessage(), e);
        } catch (RuntimeException e) {
            if (resources != null) resources.close();
            throw e;
        }
    }

    /**
     * 设置算子线程数、图优化及设备选项，CUDA 模式将配置的显存上限换算为字节。
     *
     * @param config 创建本次会话的实际设备配置
     * @return 须跟随会话一起管理的选项资源
     * @throws OrtException 初始化ONNX会话参数失败
     */
    private SessionResources createOptions(OnnxRuntimeConfig config) throws OrtException {
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        OrtCUDAProviderOptions cudaOptions = null;
        try {
            options.setIntraOpNumThreads(Math.max(1, intraOpThreads));
            options.addConfigEntry("session.intra_op.allow_spinning", "0");
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            if (config.isCuda()) {
                ensureCudaProviderCompiled();
                cudaOptions = new OrtCUDAProviderOptions(config.getCudaDeviceId());
                if (config.getCudaGpuMemLimitMb() > 0L) {
                    cudaOptions.add("gpu_mem_limit", String.valueOf(config.getCudaGpuMemLimitMb() * 1024L * 1024L));
                }
                cudaOptions.add("arena_extend_strategy", config.getCudaArenaExtendStrategy());
                cudaOptions.add("cudnn_conv_algo_search", config.getCudaCudnnConvAlgoSearch());
                cudaOptions.add("do_copy_in_default_stream", config.isCudaDoCopyInDefaultStream() ? "1" : "0");
                options.addCUDA(cudaOptions);
            }
            return new SessionResources(options, cudaOptions);
        } catch (OrtException | RuntimeException | LinkageError e) {
            if (cudaOptions != null) cudaOptions.close();
            options.close();
            throw e;
        }
    }

    /** 装配 CUDA 参数前检查当前运行库是否编译了相应提供方，缺少时报告设备错误。 */
    private void ensureCudaProviderCompiled() {
        environment();
        if (!OrtEnvironment.getAvailableProviders().contains(OrtProvider.CUDA)) {
            throw new IllegalArgumentException("当前 ONNX Runtime 未包含 CUDA Execution Provider");
        }
    }

    /**
     * 探测运行库版本、已编译的设备和 CUDA 动态库是否可用，同时汇总缓存与回退状态。
     *
     * @return 运行环境能力、故障原因及缓存指标
     */
    public Map<String, Object> runtimeCapabilities() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessionCache", sessionCacheMetrics());
        EnumSet<OrtProvider> providers;
        try {
            result.put("onnxRuntimeVersion", environment().getVersion());
            providers = OrtEnvironment.getAvailableProviders();
        } catch (RuntimeException | LinkageError e) {
            result.put("onnxRuntimeVersion", null);
            result.put("availableProviders", new ArrayList<>());
            result.put("cudaAvailable", false);
            result.put("cudaError", failureMessage(e));
            result.put("cpuFallbackEnabled", true);
            result.put("activeCpuFallbackCount", getActiveCpuFallbackCount());
            return result;
        }
        List<String> providerNames = new ArrayList<>();
        for (OrtProvider provider : providers) providerNames.add(provider.name());
        result.put("availableProviders", providerNames);
        boolean cudaAvailable = providers.contains(OrtProvider.CUDA);
        String cudaError = null;
        if (cudaAvailable) {
            try (OrtSession.SessionOptions options = new OrtSession.SessionOptions();
                 OrtCUDAProviderOptions cudaOptions = new OrtCUDAProviderOptions(0)) {
                // 追加 provider 时才会加载 CUDA 共享库及其依赖；仅构造 provider options 无法验证环境。
                options.addCUDA(cudaOptions);
            } catch (RuntimeException | LinkageError | OrtException e) {
                cudaAvailable = false;
                cudaError = failureMessage(e);
            }
        } else {
            cudaError = "当前服务使用 CPU 版 ONNX Runtime；如需 CUDA，请使用 -Ponnx-gpu 构建后端";
        }
        result.put("cudaAvailable", cudaAvailable);
        result.put("cudaError", cudaError);
        result.put("cpuFallbackEnabled", true);
        result.put("activeCpuFallbackCount", getActiveCpuFallbackCount());
        return result;
    }

    /**
     * 不创建原生会话，按持久化的模型摘要与设备配置精确查询状态，区分未初始化和已回退。
     *
     * @param modelDigest 模型文件的SHA-256摘要
     * @param runtimeConfig 运行设备与CUDA参数
     * @return 当前状态、实际设备及可用的回退原因
     */
    public Map<String, Object> runtimeState(String modelDigest, OnnxRuntimeConfig runtimeConfig) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (modelDigest == null || modelDigest.trim().isEmpty() || runtimeConfig == null) {
            result.put("state", "UNKNOWN");
            result.put("effectiveProvider", null);
            result.put("reason", "模型摘要或运行配置缺失");
            return result;
        }
        if (!runtimeConfig.isCuda()) {
            result.put("state", "CPU");
            result.put("effectiveProvider", OnnxRuntimeConfig.CPU);
            result.put("reason", null);
            return result;
        }
        String key = modelDigest.trim() + ':' + runtimeConfig.cacheKey();
        String fallbackReason = cpuFallbackReason(key);
        if (fallbackReason != null) {
            result.put("state", "CPU_FALLBACK");
            result.put("effectiveProvider", OnnxRuntimeConfig.CPU);
            result.put("reason", fallbackReason);
            return result;
        }
        synchronized (sessions) {
            if (sessions.containsKey(key)) {
                result.put("state", "CUDA");
                result.put("effectiveProvider", OnnxRuntimeConfig.CUDA);
                result.put("reason", null);
                return result;
            }
        }
        result.put("state", "NOT_INITIALIZED");
        result.put("effectiveProvider", null);
        result.put("reason", null);
        return result;
    }

    /**
     * 首次请求时串行加载原生运行库，缓存成功结果或首次失败原因，后续调用复用同一状态。
     *
     * @return 共享运行环境，加载失败时抛出保留原始原因的异常
     */
    private OrtEnvironment environment() {
        OrtEnvironment current = environment;
        if (current != null) return current;
        Throwable failure = environmentFailure;
        if (failure != null) {
            throw new IllegalStateException("ONNX Runtime 加载失败: " + failureMessage(failure), failure);
        }
        synchronized (this) {
            if (environment != null) return environment;
            if (environmentFailure != null) {
                throw new IllegalStateException(
                        "ONNX Runtime 加载失败: " + failureMessage(environmentFailure), environmentFailure);
            }
            try {
                environment = environmentLoader.load();
                return environment;
            } catch (RuntimeException | LinkageError e) {
                environmentFailure = e;
                throw new IllegalStateException("ONNX Runtime 加载失败: " + failureMessage(e), e);
            }
        }
    }

    /**
     * 模型上传或校验时租用 CPU 会话读取实际输入输出，读完即归还租约。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @return 按 inputs 和 outputs 分组的节点元数据
     */
    public Map<String, Object> inspect(byte[] modelBytes) {
        try (SessionLease lease = acquireSession(modelBytes, OnnxRuntimeConfig.cpu())) {
            OrtSession session = lease.session();
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("inputs", nodeMetadata(session.getInputInfo()));
            result.put("outputs", nodeMetadata(session.getOutputInfo()));
            return result;
        } catch (OrtException e) {
            throw new IllegalArgumentException("读取 ONNX 节点元数据失败: " + e.getMessage(), e);
        }
    }

    /**
     * 保留模型原始节点名，提取张量类型及形状，其他结构记录其运行时类型。
     *
     * @param nodes 输入侧或输出侧的原生节点信息
     * @return 按原始节点名索引的类型描述
     */
    private Map<String, Object> nodeMetadata(Map<String, NodeInfo> nodes) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<String, NodeInfo> entry : nodes.entrySet()) {
            Map<String, Object> metadata = new LinkedHashMap<>();
            if (entry.getValue().getInfo() instanceof TensorInfo) {
                TensorInfo info = (TensorInfo) entry.getValue().getInfo();
                metadata.put("type", info.type.toString());
                metadata.put("shape", OnnxValueConverter.shape(info.getShape()));
            } else {
                metadata.put("type", entry.getValue().getInfo().getClass().getSimpleName());
            }
            result.put(entry.getKey(), metadata);
        }
        return result;
    }

    /**
     * 供缓存检查使用，只统计仍在索引内可复用的会话。
     *
     * @return 当前缓存条目数
     */
    public int getCachedSessionCount() {
        synchronized (sessions) {
            return sessions.size();
        }
    }

    /**
     * 读取当前保留的 CUDA 故障回退记录规模。
     *
     * @return 仍按 CPU 路径执行的配置记录数
     */
    int getActiveCpuFallbackCount() {
        synchronized (sessions) {
            return cpuFallbacks.size();
        }
    }

    /**
     * 预热后按模型内容与精确 CUDA 参数查询回退记录。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param runtimeConfig 运行设备与CUDA参数
     * @return 是否已为该模型与设备组合启用 CPU 回退
     */
    boolean usesCpuFallback(byte[] modelBytes, OnnxRuntimeConfig runtimeConfig) {
        if (modelBytes == null || modelBytes.length == 0
                || runtimeConfig == null || !runtimeConfig.isCuda()) {
            return false;
        }
        String key = sha256(modelBytes) + ':' + runtimeConfig.cacheKey();
        return cpuFallbackReason(key) != null;
    }

    /**
     * 为同包调用方提供当前配置的回退状态检查。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param runtimeConfig 运行设备与CUDA参数
     * @return 是否存在对应的 CPU 回退记录
     */
    public boolean hasCpuFallback(byte[] modelBytes, OnnxRuntimeConfig runtimeConfig) {
        return usesCpuFallback(modelBytes, runtimeConfig);
    }

    /**
     * 整理用于设备判断和故障提示的诊断文本。
     *
     * @param failure 运行时或原生库抛出的异常
     * @return 原始消息，缺失时使用异常类名或未知错误提示
     */
    private String failureMessage(Throwable failure) {
        if (failure == null) return "未知错误";
        String message = failure.getMessage();
        return message == null || message.trim().isEmpty() ? failure.getClass().getSimpleName() : message;
    }

    /**
     * 为缓存和回退记录计算与模型名称无关的内容标识。
     *
     * @param bytes ONNX文件字节
     * @return 小写十六进制 SHA-256 摘要
     */
    private String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte value : digest) result.append(String.format("%02x", value & 0xff));
            return result.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("当前 JVM 不支持 SHA-256", e);
        }
    }

    /** 容器释放管理器时检测 JVM 是否正在退出，选用与原生环境销毁顺序相容的关闭方式。 */
    @PreDestroy
    public void close() {
        close(isJvmShutdownInProgress());
    }

    /**
     * 拒绝新租约并使加载任务退役。正常停服等待最后一个租约归还后释放，JVM 退出时避免与原生环境关闭钩子竞争。
     *
     * @param jvmShutdownInProgress 是否已进入JVM关闭流程
     */
    void close(boolean jvmShutdownInProgress) {
        List<CachedSession> toRetire;
        synchronized (sessions) {
            closed = true;
            jvmShutdown |= jvmShutdownInProgress;
            for (LoadingSession loading : loadingSessions.values()) loading.retire();
            loadingSessions.clear();
            if (jvmShutdownInProgress) {
                // OrtEnvironment 会注册独立的 JVM shutdown hook。Java 不保证多个 hook 的执行顺序，
                // 此时主动关闭 CUDA session 可能与环境释放并发并触发原生访问冲突；进程退出时交由 OS 回收。
                for (CachedSession session : sessions.values()) session.abandonNativeClose();
                for (CachedSession session : retiredSessions) session.abandonNativeClose();
                sessions.clear();
                retiredSessions.clear();
                cpuFallbacks.clear();
                return;
            }
            retiredSessions.addAll(sessions.values());
            toRetire = new ArrayList<>(retiredSessions);
            sessions.clear();
            cpuFallbacks.clear();
        }
        for (CachedSession session : toRetire) session.retire();
        synchronized (sessions) { retiredSessions.removeIf(CachedSession::isClosed); }
    }

    /**
     * 临时注册并移除空的关闭钩子，探测失败时采用保守的资源释放策略。
     *
     * @return 是否应按 JVM 正在退出处理
     */
    private boolean isJvmShutdownInProgress() {
        Thread probe = new Thread(() -> { }, "onnx-shutdown-state-probe");
        try {
            Runtime.getRuntime().addShutdownHook(probe);
            Runtime.getRuntime().removeShutdownHook(probe);
            return false;
        } catch (IllegalStateException | SecurityException e) {
            return true;
        }
    }

    /** 暂存创建会话所需的原生选项，创建成功时随会话移交，失败时立即释放。 */
    private static final class SessionResources {
        private final OrtSession.SessionOptions options;
        private final OrtCUDAProviderOptions cudaOptions;

        /**
         * 记录本次加载已经取得的基础选项与可选设备选项。
         *
         * @param options 伴随会话持有的原生配置
         * @param cudaOptions CUDA专属选项，CPU模式下为空
         */
        private SessionResources(OrtSession.SessionOptions options, OrtCUDAProviderOptions cudaOptions) {
            this.options = options;
            this.cudaOptions = cudaOptions;
        }

        /** 创建失败时先释放 CUDA 选项，再释放通用会话选项。 */
        private void close() {
            if (cudaOptions != null) cudaOptions.close();
            options.close();
        }
    }

    /** 代表调用者对一个缓存会话的使用权。应在自动关闭块内使用，确保当前调用结束前会话不会被回收。 */
    static final class SessionLease implements AutoCloseable {
        private final CachedSession owner;
        private boolean closed;

        /**
         * 为已计入使用次数的缓存项创建一次租约。
         *
         * @param owner 负责维护当前会话引用计数的缓存项
         */
        private SessionLease(CachedSession owner) {
            this.owner = owner;
        }

        /**
         * 在租约有效期间获取实际运行对象，调用者只归还租约。
         *
         * @return 当前租用的原生会话
         */
        OrtSession session() {
            return owner.session;
        }

        /** 首次关闭时归还一次使用权，重复关闭同一租约不会再次减少计数。 */
        @Override
        public synchronized void close() {
            if (closed) return;
            closed = true;
            owner.release();
        }
    }

    /** 统一持有会话及其选项，通过使用计数协调缓存淘汰、故障退役和关闭。 */
    static final class CachedSession {
        private final OrtSession session;
        private final OrtSession.SessionOptions options;
        private final OrtCUDAProviderOptions cudaOptions;
        private final Runnable closeAction;
        private int activeUsers;
        private boolean retired;
        private boolean closing;
        private boolean abandoned;
        private volatile boolean closed;

        /**
         * 接管原生会话及其初始化资源，待最后一份租约释放后统一关闭。
         *
         * @param session 已创建的原生会话
         * @param options 伴随会话持有的原生配置
         * @param cudaOptions CUDA专属选项，CPU模式下为空
         */
        private CachedSession(OrtSession session, OrtSession.SessionOptions options,
                              OrtCUDAProviderOptions cudaOptions) {
            this.session = session;
            this.options = options;
            this.cudaOptions = cudaOptions;
            this.closeAction = this::closeNativeResources;
        }

        /**
         * 以可观察的关闭动作代替原生资源，供缓存生命周期测试验证关闭次序。
         *
         * @param closeAction 缓存项满足关闭条件后执行一次的回调
         */
        CachedSession(Runnable closeAction) {
            this.session = null;
            this.options = null;
            this.cudaOptions = null;
            this.closeAction = closeAction;
        }

        /**
         * 为仍可用的会话增加使用计数，退役或已关闭时拒绝借用。
         *
         * @return 调用方持有的独立会话租约
         */
        synchronized SessionLease acquire() {
            if (retired || closed) throw new IllegalStateException("ONNX 会话已停止使用");
            activeUsers++;
            return new SessionLease(this);
        }

        /** 归还租约时减少使用计数，若已退役且最后一位使用者离开则在锁外释放资源。 */
        void release() {
            boolean shouldClose;
            synchronized (this) {
                if (activeUsers > 0) activeUsers--;
                shouldClose = markForClose();
            }
            if (shouldClose) closeResources();
        }

        /** 禁止后续借用，空闲时立即释放，在用时由最后一份租约负责回收。 */
        void retire() {
            boolean shouldClose;
            synchronized (this) {
                retired = true;
                shouldClose = markForClose();
            }
            if (shouldClose) closeResources();
        }

        /**
         * 清理退役集合前判断关闭动作是否已结束。
         *
         * @return 资源关闭流程是否完成
         */
        boolean isClosed() {
            return closed;
        }

        /**
         * 淘汰前判断是否能安全撤下该缓存项。
         *
         * @return 是否无人持有且尚未退役、关闭或放弃主动回收
         */
        synchronized boolean isIdle() {
            return activeUsers == 0 && !retired && !closing && !abandoned;
        }

        /** JVM 结束时标记跳过主动关闭，避免与 ONNX 原生环境销毁并发。 */
        synchronized void abandonNativeClose() {
            abandoned = true;
        }

        /**
         * 在持有当前缓存项锁时为已退役且空闲的会话取得唯一的关闭资格。
         *
         * @return 当前调用者是否应在锁外执行实际关闭
         */
        private boolean markForClose() {
            if (!retired || activeUsers > 0 || closed || closing || abandoned) return false;
            closing = true;
            return true;
        }

        /** 执行一次资源清理，失败时记录诊断并标记关闭完成，避免多次释放同一原生句柄。 */
        private void closeResources() {
            try {
                closeAction.run();
            } catch (RuntimeException | LinkageError e) {
                log.warn("释放 ONNX 会话资源失败: {}", failureMessageOf(e));
            } finally {
                closed = true;
            }
        }

        /** 先关闭会话，再释放专属 CUDA 参数和通用选项，会话关闭异常不阻止后续清理。 */
        private void closeNativeResources() {
            try {
                session.close();
            } catch (OrtException ignored) {
                // 关闭阶段继续释放 provider options。
            }
            if (cudaOptions != null) cudaOptions.close();
            options.close();
        }

        /**
         * 为原生关闭失败日志取得可读的原因。
         *
         * @param failure 运行时或原生库抛出的异常
         * @return 异常消息，缺失时用异常类型名
         */
        private static String failureMessageOf(Throwable failure) {
            String message = failure.getMessage();
            return message == null || message.trim().isEmpty()
                    ? failure.getClass().getSimpleName() : message;
        }
    }
}
