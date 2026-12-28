package com.hengshucredit.rule.client.function;

import com.alibaba.fastjson.JSONObject;
import com.alibaba.qlexpress4.runtime.function.CustomFunction;
import com.alibaba.qlexpress4.runtime.function.QMethodFunction;
import com.hengshucredit.rule.core.engine.QLExpressEngine;
import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.core.function.AggregateBuiltinFunctionRegistry;
import com.hengshucredit.rule.core.function.FunctionParameterContract;
import com.hengshucredit.rule.core.function.ManagedFunctionInvoker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 客户端函数注册器。
 *
 * <p>QLExpress 4 的公开 API 不支持移除或替换已有函数。每个函数编码只注册一个稳定分发器，
 * 其目标函数按 GLOBAL / PROJECT 作用域保存，因此推送更新、删除和 HTTP 全量同步都能即时生效。
 * 手工 {@link #registerOne(JSONObject)} 注册的函数不属于远端快照，不会被远端删除。</p>
 */
public class ClientFunctionRegistrar {

    private static final Logger log = LoggerFactory.getLogger(ClientFunctionRegistrar.class);
    private static final String GLOBAL = "GLOBAL";
    private static final String PROJECT = "PROJECT";

    private final QLExpressEngine engine;
    private final ApplicationContext applicationContext;
    private final String configuredProjectCode;
    private final Object functionLock = new Object();
    private final Map<String, CustomFunction> manualFunctions = new ConcurrentHashMap<>();
    private final Map<String, CustomFunction> dispatchFunctions = new ConcurrentHashMap<>();
    // 所有写入均替换整个目录。即使删除的是尚未入缓存的函数，也要保留新的身份以拒绝迟到的全量响应。
    private volatile RemoteSnapshot current = new RemoteSnapshot(Map.of());
    private final ThreadLocal<RemoteSnapshot> executing = new ThreadLocal<>();

    /** 未冻结的旧脚本按选择规则时的目录分发。嵌套调用结束后恢复外层目录。 */
    public final class RemoteSnapshot {
        private final Map<RemoteFunctionKey, CustomFunction> functions;

        private RemoteSnapshot(Map<RemoteFunctionKey, CustomFunction> functions) {
            this.functions = functions;
        }

        public Binding bind() {
            var previous = executing.get();
            executing.set(this);
            return () -> {
                if (previous == null) executing.remove();
                else executing.set(previous);
            };
        }
    }

    @FunctionalInterface
    public interface Binding extends AutoCloseable {
        @Override void close();
    }

    /** 与规则快照发布使用同一把短锁，不在锁内回源或执行脚本。 */
    public RemoteSnapshot remoteSnapshot() {
        synchronized (functionLock) { return current; }
    }

    /** 仅在没有新函数推送时发布两份已准备完成的快照。调用者已持有规则缓存写锁。 */
    public boolean publishIfCurrent(RemoteSnapshot expected, RemoteSnapshot prepared, Runnable publishRules) {
        synchronized (functionLock) {
            if (current != expected) return false;
            publishRules.run();
            current = prepared;
            return true;
        }
    }
    private static final int MAX_FROZEN_TARGETS = 1024;
    private final Map<FrozenFunctionKey, CustomFunction> frozenTargets = new LinkedHashMap<>(16, 0.75f, true);

    /**
     * 为未绑定固定项目的客户端创建注册器，执行时从当前规则获取项目。
     *
     * @param engine 本地脚本引擎
     * @param applicationContext 可选的 Spring 容器
     */
    public ClientFunctionRegistrar(QLExpressEngine engine, ApplicationContext applicationContext) {
        this(engine, applicationContext, null);
    }

    /**
     * 为本机执行引擎配置远端函数的项目查找范围。
     *
     * @param engine 本地脚本引擎
     * @param applicationContext 供 Bean 函数解析实现的容器
     * @param projectCode 优先使用的项目编码，空白时按当前规则解析
     */
    public ClientFunctionRegistrar(QLExpressEngine engine, ApplicationContext applicationContext,
                                   String projectCode) {
        this.engine = engine;
        this.applicationContext = applicationContext;
        this.configuredProjectCode = trimToNull(projectCode);
    }

    /**
     * 仅准备本地类/Bean的冻结定义，不替换远端当前函数，也不发起服务端执行。
     *
     * @param definitions 制品内冻结的函数定义，脚本实现由编译产物承载
     * @return 按函数 ID 和无歧义的非内置编码索引的只读绑定表
     * @throws IllegalStateException 定义冲突、缺失或本机无法绑定
     */
    public Map<String, CustomFunction> prepareFrozen(List<JSONObject> definitions) {
        Map<String, CustomFunction> bindings = new LinkedHashMap<>();
        Map<String, FrozenFunctionKey> identities = new LinkedHashMap<>();
        Map<String, FrozenFunctionKey> legacyCodes = new LinkedHashMap<>();
        Set<String> ambiguousCodes = new HashSet<>();
        for (JSONObject definition : definitions == null ? List.<JSONObject>of() : definitions) {
            if (definition == null) throw new IllegalStateException("制品冻结函数定义缺失");
            String code = trimToNull(definition.getString("funcCode"));
            String type = trimToNull(definition.getString("implType"));
            if (code == null) throw new IllegalStateException("制品冻结函数缺少编码");
            // SCRIPT函数已经作为函数定义嵌入该规则的compiledScript。
            if ("SCRIPT".equals(type)) continue;
            if (!"JAVA".equals(type) && !"BEAN".equals(type)) throw new IllegalStateException("不支持的冻结函数类型: " + type);
            FrozenFunctionKey key = new FrozenFunctionKey(definition.getLong("id"), code, type,
                    definition.getString("implScript"), definition.getString("implClass"),
                    definition.getString("implBeanName"), definition.getString("implMethod"), definition.getString("paramsJson"),
                    supportsLegacyPdo(definition));
            String identity = key.id() == null ? "CODE:" + code : ManagedFunctionInvoker.bindingKey(key.id());
            FrozenFunctionKey previous = identities.putIfAbsent(identity, key);
            if (previous != null && !previous.equals(key)) throw new IllegalStateException("同一冻结函数 ID 对应多个定义: " + identity);
            FrozenFunctionKey sameCode = legacyCodes.putIfAbsent(code, key);
            if (sameCode != null && !sameCode.equals(key)) ambiguousCodes.add(code);
            boolean platformBuiltin = isPlatformBuiltin(definition);
            synchronized (functionLock) {
                if (!platformBuiltin && !ensureDispatcher(code)) throw new IllegalStateException("冻结函数编码与已有本地函数冲突: " + code);
            }
            CustomFunction target = frozenTarget(key, definition);
            if (key.id() != null) bindings.put(ManagedFunctionInvoker.bindingKey(key.id()), target);
            if (!platformBuiltin) bindings.put(code, target);
        }
        ambiguousCodes.forEach(bindings::remove);
        return Map.copyOf(bindings);
    }

    /**
     * 按完整冻结定义复用本机目标，构造后再次检查缓存，避免并发覆盖。
     *
     * @param key 包含实现与签名的冻结身份
     * @param definition 制品中的函数定义
     * @return 供请求绑定的本机函数
     * @throws IllegalStateException 本机实现缺失或无法准备
     */
    private CustomFunction frozenTarget(FrozenFunctionKey key, JSONObject definition) {
        synchronized (frozenTargets) {
            CustomFunction cached = frozenTargets.get(key);
            if (cached != null) return cached;
        }
        CustomFunction prepared;
        try {
            prepared = buildFunction(definition);
            if (prepared == null) throw new IllegalStateException("客户端没有对应实现类或Bean");
        } catch (Exception error) {
            throw new IllegalStateException("无法准备制品冻结函数 " + key.code() + "，请核对客户端本地实现", error);
        }
        synchronized (frozenTargets) {
            CustomFunction existing = frozenTargets.get(key);
            if (existing != null) return existing;
            if (frozenTargets.size() >= MAX_FROZEN_TARGETS) frozenTargets.remove(frozenTargets.keySet().iterator().next());
            frozenTargets.put(key, prepared);
        }
        return prepared;
    }

    /**
     * 冻结函数的缓存身份，区分同一函数 ID 在不同制品中的实现或签名变化。
     *
     * @param id 函数主键，历史定义可为空
     * @param code 脚本调用编码
     * @param type 函数实现方式
     * @param script 保存的脚本正文
     * @param className 原生实现类全名
     * @param beanName 本机 Spring Bean 名
     * @param method 目标方法名
     * @param params 有序参数声明 JSON
     * @param legacyPdo 是否启用历史 PDO 参数兼容
     */
    private record FrozenFunctionKey(Long id, String code, String type, String script,
                                     String className, String beanName, String method, String params, boolean legacyPdo) { }

    /**
     * 兼容原有手工批量注册语义；不会替换远端函数快照。
     *
     * @param functions 手工指定的函数定义列表，传 null 时跳过
     */
    public void registerAll(List<JSONObject> functions) {
        if (functions == null) {
            return;
        }
        for (JSONObject function : functions) {
            registerOne(function);
        }
        AggregateBuiltinFunctionRegistry.register(engine.getRunner());
    }

    /**
     * 注册手工函数，作为远端 PROJECT/GLOBAL 函数都不存在时的后备实现。
     *
     * @param function 包含函数编码、实现类型和参数声明的定义
     */
    public void registerOne(JSONObject function) {
        if (function == null) {
            return;
        }
        String funcCode = trimToNull(function.getString("funcCode"));
        if (funcCode == null) {
            return;
        }
        try {
            CustomFunction target = buildFunction(function);
            if (target != null) {
                registerManual(funcCode, target);
            }
        } catch (Exception e) {
            log.error("[ClientFuncReg] 注册手工函数 {} 失败: {}", funcCode, e.getMessage(), e);
        }
    }

    /**
     * 使用 HTTP 成功返回的完整函数列表替换远端函数快照。
     * PROJECT 条目未带 projectCode 时，接口上下文决定其属于当前配置项目。
     *
     * @param functions 当前可用的远端函数集合，空列表表示清空远端定义
     * @throws IllegalStateException 函数准备失败或与已有本机注册冲突
     */
    public void replaceRemoteSnapshot(List<JSONObject> functions) {
        var prepared = prepareRemoteSnapshot(functions);
        synchronized (functionLock) { current = prepared; }
    }

    /** 预先验证实现并安装稳定的函数分发入口，此时不会改变正在使用的目标目录。 */
    public RemoteSnapshot prepareRemoteSnapshot(List<JSONObject> functions) {
        if (functions == null) {
            throw new IllegalArgumentException("Remote function snapshot must not be null");
        }
        Map<RemoteFunctionKey, CustomFunction> snapshot = new ConcurrentHashMap<>();
        Set<RemoteFunctionKey> platformBuiltins = new HashSet<>();
        for (JSONObject function : functions) {
            String funcCode = function == null ? null : trimToNull(function.getString("funcCode"));
            if (funcCode == null) throw new IllegalStateException("全量函数快照缺少编码");
            RemoteFunctionKey key = remoteKey(function.getString("scope"),
                    function.getString("projectCode"), funcCode, true);
            if (key == null) throw new IllegalStateException("全量函数快照缺少有效归属: " + funcCode);
            try {
                CustomFunction target = buildRemoteFunction(function);
                if (target == null) throw new IllegalStateException("全量函数快照缺少实现: " + funcCode);
                snapshot.put(key, target);
                if (isPlatformBuiltin(function)) platformBuiltins.add(key); else platformBuiltins.remove(key);
            } catch (Exception e) {
                throw new IllegalStateException("Failed to prepare remote function " + funcCode, e);
            }
        }
        synchronized (functionLock) {
            for (RemoteFunctionKey key : snapshot.keySet()) {
                if (!platformBuiltins.contains(key) && !ensureDispatcher(key.funcCode)) {
                    throw new IllegalStateException("Function code conflicts with a non-client registration: "
                            + key.funcCode);
                }
            }
        }
        AggregateBuiltinFunctionRegistry.register(engine.getRunner());
        return new RemoteSnapshot(snapshot);
    }

    /**
     * 构建全量同步中的函数。Bean 暂时缺失时保留延迟绑定入口，在真正调用时重试查找。
     *
     * @param function 上游函数定义
     * @return 本机实现或延迟绑定入口，无法识别的定义可返回 null
     * @throws Exception 参数约定或本机方法绑定无效
     */
    private CustomFunction buildRemoteFunction(JSONObject function) throws Exception {
        if (!"BEAN".equals(function.getString("implType"))) return buildFunction(function);
        String beanName = trimToNull(function.getString("implBeanName"));
        if (beanName == null) return buildFunction(function);
        FunctionParameterContract.parse(function.getString("paramsJson"));
        try {
            CustomFunction target = buildBeanFunction(function);
            if (target != null) return target;
        } catch (Exception error) {
            if (!isMissingBeanFailure(error)) throw error;
        }
        // 同步目录也包含仅服务端部署的 Bean；它不能阻断其他函数的完整快照。
        // 保留明确的失败目标，不能落到旧实现或同名手工函数；冻结制品仍使用严格准备。
        JSONObject definition = new JSONObject(function);
        log.info("[ClientFuncReg] 函数 {} 等待本地 Bean {}，调用前须提供该实现或使用 HTTP 执行",
                function.getString("funcCode"), beanName);
        return (context, parameters) -> {
            CustomFunction target;
            try { target = buildBeanFunction(definition); }
            catch (Exception error) {
                if (!isMissingBeanFailure(error)) throw error;
                throw new IllegalStateException("客户端缺少函数 Bean " + beanName + "，请提供本地实现或使用 HTTP 执行", error);
            }
            if (target == null) throw new IllegalStateException("客户端缺少函数 Bean " + beanName + "，请提供本地实现或使用 HTTP 执行");
            return target.call(context, parameters);
        };
    }

    /**
     * 接收 Redis 函数更新；scope 缺失的旧消息按“有 projectCode 为 PROJECT，否则 GLOBAL”兼容。
     *
     * @param scope PROJECT 或 GLOBAL
     * @param projectCode 项目范围对应的项目编码
     * @param funcCode 脚本调用编码
     * @param implType SCRIPT、JAVA 或 BEAN
     * @param implScript 脚本正文
     * @param implClass Java 实现类全名
     * @param implMethod 原生方法名
     * @param implBeanName Spring Bean 名
     * @param paramsJson 有序参数声明 JSON
     */
    public void registerRemoteFromPush(String scope, String projectCode, String funcCode, String implType,
                                       String implScript, String implClass, String implMethod,
                                       String implBeanName, String paramsJson) {
        tryRegisterRemoteFromPush(scope, projectCode, funcCode, implType, implScript, implClass,
                implMethod, implBeanName, paramsJson);
    }

    /**
     * 接收 Redis 函数更新并返回处理结果，供消息幂等层判断是否可以消费 operationId。
     * 保留 {@link #registerRemoteFromPush(String, String, String, String, String, String, String, String, String)}
     * 的 void 签名，兼容已编译的旧客户端调用方。
     *
     * @param scope PROJECT 或 GLOBAL
     * @param projectCode 项目范围对应的项目编码
     * @param funcCode 脚本调用编码
     * @param implType SCRIPT、JAVA 或 BEAN
     * @param implScript 脚本正文
     * @param implClass Java 实现类全名
     * @param implMethod 原生方法名
     * @param implBeanName Spring Bean 名
     * @param paramsJson 有序参数声明 JSON
     * @return 已成功更新远端函数快照时为 true
     */
    public boolean tryRegisterRemoteFromPush(String scope, String projectCode, String funcCode, String implType,
                                       String implScript, String implClass, String implMethod,
                                       String implBeanName, String paramsJson) {
        RemoteFunctionKey key = remoteKey(scope, projectCode, funcCode, false);
        if (key == null) {
            return false;
        }
        JSONObject function = new JSONObject();
        function.put("scope", key.scope);
        if (GLOBAL.equals(key.scope)) function.put("projectId", 0);
        function.put("funcCode", funcCode);
        function.put("implType", implType);
        function.put("implScript", implScript);
        function.put("implClass", implClass);
        function.put("implMethod", implMethod);
        function.put("implBeanName", implBeanName);
        function.put("paramsJson", paramsJson);
        try {
            CustomFunction target = buildFunction(function);
            if (target == null) {
                return false;
            }
            synchronized (functionLock) {
                if (!isPlatformBuiltin(function) && !ensureDispatcher(key.funcCode)) {
                    log.warn("[ClientFuncReg] 函数 {} 与非客户端注册冲突，忽略远端更新", key.funcCode);
                    return false;
                }
                Map<RemoteFunctionKey, CustomFunction> next = new ConcurrentHashMap<>(current.functions);
                next.put(key, target);
                current = new RemoteSnapshot(next);
            }
            AggregateBuiltinFunctionRegistry.register(engine.getRunner());
            log.info("[ClientFuncReg] 注册/更新远端 {} 函数: {}", key.scope, key.funcCode);
            return true;
        } catch (Exception e) {
            if (isMissingBeanFailure(e)) {
                log.warn("[ClientFuncReg] 远端函数 {} 暂不可注册：Bean {} 尚未就绪，将在下一次推送或同步时重试",
                        funcCode, trimToNull(function.getString("implBeanName")));
            } else {
                log.error("[ClientFuncReg] 注册远端函数 {} 失败: {}", funcCode, e.getMessage(), e);
            }
            return false;
        }
    }

    /**
     * 遍历异常链，区分暂时缺失的 Bean 和其他注册故障。
     *
     * @param error 绑定失败时捕获的异常
     * @return 异常链含 NoSuchBeanDefinitionException 时为 true
     */
    private boolean isMissingBeanFailure(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if ("org.springframework.beans.factory.NoSuchBeanDefinitionException".equals(
                    current.getClass().getName())) return true;
            current = current.getCause();
        }
        return false;
    }

    /**
     * 核对当前定义是否符合平台坏账率 PDO 函数的旧签名兼容条件。
     *
     * @param function 含作用域及原生实现信息的函数定义
     * @return 可启用兼容调用时为 true
     */
    private boolean supportsLegacyPdo(JSONObject function) {
        return AggregateBuiltinFunctionRegistry.isCurrentBadRatePdo(function.getString("funcCode"), function.getString("scope"),
                function.getLong("projectId"), function.getString("implType"), function.getString("implClass"),
                function.getString("implMethod"), function.getString("implBeanName"), function.getString("paramsJson"));
    }

    /**
     * 校验 Java 函数编码、实现类、方法与参数签名是否精确匹配平台登记。
     *
     * @param function 待识别的函数定义
     * @return 命中平台内置方法时为 true
     */
    private boolean isPlatformBuiltin(JSONObject function) {
        try {
            return function != null && "JAVA".equals(function.getString("implType"))
                    && AggregateBuiltinFunctionRegistry.matchesManagementMethod(function.getString("funcCode"), function.getString("implClass"),
                    function.getString("implMethod"), function.getString("paramsJson"));
        } catch (IllegalArgumentException error) { throw new IllegalStateException("内置函数声明的签名无效", error); }
    }

    /**
     * 兼容旧版调用方：旧签名不携带 scope/projectCode，按全局远端函数处理。
     * 新的 Redis 推送路径必须调用带 scope/projectCode 的重载。
     *
     * @param funcCode 脚本调用编码
     * @param implType SCRIPT、JAVA 或 BEAN
     * @param implScript 脚本正文
     * @param implClass Java 实现类全名
     * @param implMethod 原生方法名
     * @param implBeanName Spring Bean 名
     * @param paramsJson 有序参数声明 JSON
     */
    public void registerFromPush(String funcCode, String implType, String implScript,
                                 String implClass, String implMethod, String implBeanName,
                                 String paramsJson) {
        registerRemoteFromPush(null, null, funcCode, implType, implScript, implClass,
                implMethod, implBeanName, paramsJson);
    }

    /**
     * 删除指定作用域的远端函数；同名另一作用域或手工函数会继续作为后备实现。
     *
     * @param scope 删除目标的作用域
     * @param projectCode 项目范围对应的项目编码
     * @param funcCode 待移除的函数编码
     */
    public void removeRemote(String scope, String projectCode, String funcCode) {
        tryRemoveRemote(scope, projectCode, funcCode);
    }

    /**
     * 删除远端函数并返回处理结果，供消息幂等层判断是否可以消费 operationId。
     *
     * @param scope 删除目标的作用域
     * @param projectCode 项目范围对应的项目编码
     * @param funcCode 待移除的函数编码
     * @return 已删除或原本不存在时为 true，无法定位作用域时为 false
     */
    public boolean tryRemoveRemote(String scope, String projectCode, String funcCode) {
        RemoteFunctionKey key = remoteKey(scope, projectCode, funcCode, false);
        if (key == null) {
            return false;
        }
        synchronized (functionLock) {
            if (!current.functions.containsKey(key)) {
                current = new RemoteSnapshot(current.functions);
                return true;
            }
            Map<RemoteFunctionKey, CustomFunction> next = new ConcurrentHashMap<>(current.functions);
            next.remove(key);
            current = new RemoteSnapshot(next);
        }
        log.info("[ClientFuncReg] 已移除远端 {} 函数: {}", key.scope, key.funcCode);
        return true;
    }

    /**
     * 兼容原有无 scope 的删除调用：按 GLOBAL 处理。
     *
     * @param funcCode 要从全局远端快照移除的函数编码
     */
    public void remove(String funcCode) {
        removeRemote(null, null, funcCode);
    }

    /**
     * 检查特定范围内的远端定义，不计入手工后备实现。
     *
     * @param scope 函数作用域
     * @param projectCode 项目范围对应的项目编码
     * @param funcCode 脚本调用编码
     * @return 当前远端快照包含该定义时为 true
     */
    public boolean hasRemoteFunction(String scope, String projectCode, String funcCode) {
        RemoteFunctionKey key = remoteKey(scope, projectCode, funcCode, false);
        return key != null && current.functions.containsKey(key);
    }

    /**
     * 在分发入口可用时保存手工实现，保留其他来源已注册的同名函数。
     *
     * @param funcCode 脚本调用编码
     * @param target 本机提供的后备实现
     */
    private void registerManual(String funcCode, CustomFunction target) {
        synchronized (functionLock) {
            if (!ensureDispatcher(funcCode)) {
                log.warn("[ClientFuncReg] 函数 {} 与非客户端注册冲突，忽略手工注册", funcCode);
                return;
            }
            manualFunctions.put(funcCode, target);
        }
        log.info("[ClientFuncReg] 注册/更新手工函数: {}", funcCode);
    }

    /**
     * 在注册锁内为函数编码安装唯一分发入口，实际实现到调用时再选择。
     *
     * @param funcCode 脚本调用编码
     * @return 入口已存在或安装成功时为 true
     */
    private boolean ensureDispatcher(String funcCode) {
        if (dispatchFunctions.containsKey(funcCode)) {
            return true;
        }
        CustomFunction dispatcher = (context, parameters) -> {
            CustomFunction target = resolveTarget(funcCode);
            if (target == null) {
                throw new IllegalStateException("函数不存在或已删除: " + funcCode);
            }
            return target.call(context, parameters);
        };
        if (!engine.getRunner().addFunction(funcCode, dispatcher)) {
            return false;
        }
        dispatchFunctions.put(funcCode, dispatcher);
        return true;
    }

    /**
     * 优先使用当前请求的冻结绑定。无冻结作用域时依次查项目、全局和手工实现。
     *
     * @param funcCode 脚本调用编码
     * @return 可调用的函数，普通查找未命中时为 null
     * @throws IllegalStateException 冻结快照不含被调用函数
     */
    private CustomFunction resolveTarget(String funcCode) {
        var request = RuntimeContextBridge.currentContext();
        if (request.hasFunctionBindings()) {
            CustomFunction frozen = request.function(funcCode);
            if (frozen == null) throw new IllegalStateException("调用函数不在当前规则的冻结快照中: " + funcCode);
            return frozen;
        }
        RemoteSnapshot pinned = executing.get();
        Map<RemoteFunctionKey, CustomFunction> remoteSnapshot = (pinned == null ? current : pinned).functions;
        String effectiveProjectCode = configuredProjectCode;
        if (effectiveProjectCode == null) {
            Map<String, Object> currentRule = RuntimeContextBridge.currentRule();
            Object currentProjectCode = currentRule == null ? null : currentRule.get("projectCode");
            if (currentProjectCode != null) {
                effectiveProjectCode = trimToNull(String.valueOf(currentProjectCode));
            }
        }
        if (effectiveProjectCode != null) {
            CustomFunction project = remoteSnapshot.get(new RemoteFunctionKey(PROJECT, effectiveProjectCode, funcCode));
            if (project != null) {
                return project;
            }
        }
        CustomFunction global = remoteSnapshot.get(new RemoteFunctionKey(GLOBAL, null, funcCode));
        return global != null ? global : manualFunctions.get(funcCode);
    }

    /**
     * 按实现类型分派到脚本、Java 类或 Spring Bean 的绑定逻辑。
     *
     * @param function 函数定义及参数声明
     * @return 本机函数，类型未知或配置不完整时可能为 null
     * @throws Exception 实现类、签名或脚本无法绑定
     */
    private CustomFunction buildFunction(JSONObject function) throws Exception {
        String implType = trimToNull(function.getString("implType"));
        if (implType == null) {
            return null;
        }
        switch (implType) {
            case "SCRIPT":
                return buildScriptFunction(function);
            case "JAVA":
                return buildJavaFunction(function);
            case "BEAN":
                return buildBeanFunction(function);
            default:
                log.warn("[ClientFuncReg] 未知函数类型: {}", implType);
                return null;
        }
    }

    /**
     * 预解析脚本，每次调用按声明顺序创建独立的参数映射，缺少的实参补为 null。
     *
     * @param function 含脚本和参数名的函数定义
     * @return 脚本调用入口，正文为空时为 null
     */
    private CustomFunction buildScriptFunction(JSONObject function) {
        String script = trimToNull(function.getString("implScript"));
        if (script == null) {
            return null;
        }
        List<String> paramNames = FunctionParameterContract.names(function.getString("paramsJson"));
        QLExpressEngine.PreparedScript prepared = engine.prepare(script);
        return (context, parameters) -> {
            Map<String, Object> scriptContext = new HashMap<>();
            for (int i = 0; i < paramNames.size(); i++) {
                scriptContext.put(paramNames.get(i), i < parameters.size() ? parameters.get(i).get() : null);
            }
            com.hengshucredit.rule.model.dto.RuleResult result = engine.execute(prepared, scriptContext, false);
            if (!result.isSuccess()) throw new IllegalStateException(result.getErrorMessage());
            return result.getResult();
        };
    }

    /**
     * 精确解析并校验原生方法授权，实例方法通过无参构造器创建目标。
     *
     * @param function 含类名、方法和签名的 Java 定义
     * @return 原生函数，类名为空时为 null
     * @throws Exception 类加载、授权校验或实例化失败
     */
    private CustomFunction buildJavaFunction(JSONObject function) throws Exception {
        String funcCode = function.getString("funcCode");
        String className = trimToNull(function.getString("implClass"));
        if (className == null) {
            log.warn("[ClientFuncReg] JAVA 函数 {} 未配置 implClass", funcCode);
            return null;
        }
        String methodName = trimToNull(function.getString("implMethod"));
        if (methodName == null) {
            methodName = funcCode;
        }
        Class<?> implementation = Class.forName(className, false, getClass().getClassLoader());
        Method method = FunctionParameterContract.resolveMethod(implementation, methodName, funcCode, function.getString("paramsJson"));
        com.hengshucredit.rule.core.function.NativeFunctionSecurity.requireAllowed(method, funcCode);
        Object instance = Modifier.isStatic(method.getModifiers()) ? null : implementation.getDeclaredConstructor().newInstance();
        return supportsLegacyPdo(function) ? AggregateBuiltinFunctionRegistry.bindNativeMethod(instance, method)
                : new QMethodFunction(instance, method);
    }

    /**
     * 在获取 Bean 前校验声明类型，获取后再次核对实际方法签名和脚本授权。
     *
     * @param function 含 Bean 名和方法声明的函数定义
     * @return 绑定到本机 Bean 的函数，缺少名称或容器时为 null
     * @throws Exception 类型、方法、授权或 Bean 查找异常
     */
    private CustomFunction buildBeanFunction(JSONObject function) throws Exception {
        String funcCode = function.getString("funcCode");
        String beanName = trimToNull(function.getString("implBeanName"));
        if (beanName == null || applicationContext == null) {
            log.warn("[ClientFuncReg] BEAN 函数 {} 无法注册", funcCode);
            return null;
        }
        String methodName = trimToNull(function.getString("implMethod"));
        if (methodName == null) {
            methodName = funcCode;
        }
        FunctionParameterContract.parse(function.getString("paramsJson"));
        Class<?> implementation = applicationContext.getType(beanName, false);
        if (implementation == null) throw new IllegalArgumentException("无法确认 Bean 方法的脚本授权");
        Method declared = FunctionParameterContract.resolveMethod(implementation, methodName, funcCode, function.getString("paramsJson"));
        com.hengshucredit.rule.core.function.NativeFunctionSecurity.requireAllowed(declared, funcCode);
        Object bean = applicationContext.getBean(beanName);
        Method method = FunctionParameterContract.resolveMethod(bean.getClass(), methodName, funcCode, function.getString("paramsJson"));
        com.hengshucredit.rule.core.function.NativeFunctionSecurity.requireAllowed(method, funcCode);
        return new QMethodFunction(bean, method);
    }

    /**
     * 统一全量同步与推送的作用域定位方式，仅在项目快照中允许补用配置的项目编码。
     *
     * @param scope 作用域，旧协议可缺省
     * @param projectCode 来源项目编码
     * @param funcCode 函数调用编码
     * @param projectSnapshotFallback 是否允许使用配置项目补全 PROJECT 范围
     * @return 作用域、项目与编码组成的键，信息无效时为 null
     */
    private RemoteFunctionKey remoteKey(String scope, String projectCode, String funcCode,
                                        boolean projectSnapshotFallback) {
        String code = trimToNull(funcCode);
        if (code == null) {
            return null;
        }
        String normalizedScope = trimToNull(scope);
        String normalizedProjectCode = trimToNull(projectCode);
        if (normalizedScope == null) {
            // 旧版消息未携带 scope：有项目编码即项目函数，缺失编码即全局函数。
            return normalizedProjectCode == null
                    ? new RemoteFunctionKey(GLOBAL, null, code)
                    : new RemoteFunctionKey(PROJECT, normalizedProjectCode, code);
        }
        if (GLOBAL.equals(normalizedScope)) {
            return new RemoteFunctionKey(GLOBAL, null, code);
        }
        if (PROJECT.equals(normalizedScope)) {
            String effectiveProjectCode = normalizedProjectCode;
            if (effectiveProjectCode == null && projectSnapshotFallback) {
                effectiveProjectCode = configuredProjectCode;
            }
            if (effectiveProjectCode == null) {
                log.warn("[ClientFuncReg] PROJECT 函数 {} 缺少 projectCode", code);
                return null;
            }
            return new RemoteFunctionKey(PROJECT, effectiveProjectCode, code);
        }
        log.warn("[ClientFuncReg] 未知函数 scope: {}", normalizedScope);
        return null;
    }

    /**
     * 规范化可选的注册配置文本，便于判断缺省项。
     *
     * @param value 原始配置值
     * @return 去除两端空白的值，无内容时为 null
     */
    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 按作用域、项目和函数编码区分当前远端定义，避免项目变更改写同名全局实现。
     */
    private static final class RemoteFunctionKey {
        private final String scope;
        private final String projectCode;
        private final String funcCode;

        /**
         * 区分不同项目和全局范围的同名函数。
         *
         * @param scope 全局或项目作用域
         * @param projectCode 所属项目编码，全局时为空
         * @param funcCode 函数调用编码
         */
        private RemoteFunctionKey(String scope, String projectCode, String funcCode) {
            this.scope = scope;
            this.projectCode = projectCode;
            this.funcCode = funcCode;
        }

        /**
         * 根据作用域、所属项目与函数编码判断是否指向同一远端入口。
         *
         * @param other 待比较的键
         * @return 三项均相同时为 true
         */
        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof RemoteFunctionKey)) return false;
            RemoteFunctionKey that = (RemoteFunctionKey) other;
            return scope.equals(that.scope) && java.util.Objects.equals(projectCode, that.projectCode)
                    && funcCode.equals(that.funcCode);
        }

        /**
         * 为远端函数快照提供与相等判断一致的哈希值。
         *
         * @return 作用域、所属项目与编码的组合哈希
         */
        @Override
        public int hashCode() {
            return java.util.Objects.hash(scope, projectCode, funcCode);
        }
    }
}
