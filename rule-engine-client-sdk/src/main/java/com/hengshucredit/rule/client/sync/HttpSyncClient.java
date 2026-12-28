package com.hengshucredit.rule.client.sync;

import com.hengshucredit.rule.client.auth.ClientAuthConfig;
import com.hengshucredit.rule.client.auth.ClientRequestAuthenticator;
import com.hengshucredit.rule.client.auth.ProjectClientAuthenticationException;
import com.hengshucredit.rule.client.cache.CachedRule;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleExperimentExecuteRequest;
import com.hengshucredit.rule.model.dto.RuleExperimentExecuteResult;
import com.hengshucredit.rule.model.dto.RuleExecutionStatus;
import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.client.http.PlatformHttpResponses;
import com.hengshucredit.rule.client.http.RuleHttpException;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * SDK 与上游规则服务的 HTTP 客户端，统一处理资源同步、远程执行和可靠订单请求，禁用连接故障后的自动重放。
 */
public class HttpSyncClient {

    private static final Logger log = LoggerFactory.getLogger(HttpSyncClient.class);
    private static final MediaType JSON_MEDIA_TYPE = MediaType.parse("application/json; charset=utf-8");
    private final OkHttpClient httpClient;
    private final OkHttpClient syncClient;
    private final String serverUrl;
    private final HttpUrl baseUrl;
    private final ClientRequestAuthenticator authenticator;
    private volatile boolean codeMappingAvailable;

    /**
     * 提交订单时未能取得连接的异常，供投递器确认本次业务 POST 尚未发出。
     */
    public static final class OrderNotSentException extends java.io.IOException {
        /**
         * 标志首次 POST 尚未取得连接，允许投递器撤销预记的首次发送时间。
         *
         * @param cause 建立连接前的网络异常
         */
        private OrderNotSentException(java.io.IOException cause) { super("订单尚未建立上游连接", cause); }
    }

    /**
     * 单次订单提交的连接状态标记，供异常处理区分未发送与回执未知。
     */
    private static final class OrderExchange {
        private volatile boolean connected;
    }

    /**
     * 创建不附带认证信息的同步与执行客户端。
     *
     * @param serverUrl 服务根地址
     * @param timeoutMs 连接、读取及总调用超时毫秒数
     */
    public HttpSyncClient(String serverUrl, int timeoutMs) {
        this(serverUrl, timeoutMs, (ClientRequestAuthenticator) null);
    }
    
    /**
     * 使用兼容的项目令牌认证同步与执行请求。
     *
     * @param serverUrl 服务根地址
     * @param timeoutMs 请求超时毫秒数
     * @param token 项目令牌，空值表示不添加认证
     */
    public HttpSyncClient(String serverUrl, int timeoutMs, String token) {
        this(serverUrl, timeoutMs, token == null || token.isEmpty() ? null
                : new ClientRequestAuthenticator(serverUrl, timeoutMs, ClientAuthConfig.legacyToken(token)));
    }

    /**
     * 同步与执行共用请求配置，分开管理连接池，禁用自动重试和重定向以防业务请求被重放。
     *
     * @param serverUrl 不含凭据、查询串或片段的 HTTP(S) 根地址
     * @param timeoutMs 连接、读取及总调用超时毫秒数
     * @param authenticator 发送前附加凭据的认证器，可为空
     */
    public HttpSyncClient(String serverUrl, int timeoutMs, ClientRequestAuthenticator authenticator) {
        this.serverUrl = serverUrl.endsWith("/") ? serverUrl.substring(0, serverUrl.length() - 1) : serverUrl;
        this.baseUrl = HttpUrl.parse(this.serverUrl);
        if (this.baseUrl == null || !this.baseUrl.username().isEmpty() || !this.baseUrl.password().isEmpty()
                || this.baseUrl.query() != null || this.baseUrl.fragment() != null) {
            throw new IllegalArgumentException("serverUrl 必须是无凭据、查询串及片段的 HTTP(S) 地址");
        }
        this.authenticator = authenticator;
        this.httpClient = new OkHttpClient.Builder()
                .addInterceptor(new com.hengshucredit.rule.client.http.ServiceTraceInterceptor())
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .addNetworkInterceptor(chain -> {
                    var exchange = chain.request().tag(OrderExchange.class);
                    if (exchange != null) exchange.connected = true;
                    return chain.proceed(chain.request());
                })
                // 规则执行可能产生外部调用和计费，不能让 OkHttp 在连接失败时自动重放请求。
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
        // 默认五分钟的空闲寿命与全量心跳周期相同，下一轮可能借到上游已关闭的连接。
        // 只读同步在本轮内复用连接，提前回收空闲连接，不改变执行和投递通道的连接策略。
        this.syncClient = httpClient.newBuilder()
                .connectionPool(new okhttp3.ConnectionPool(5, 5, TimeUnit.SECONDS))
                .build();
    }

    /**
     * 按原始规则编码向上游查询最新可访问的发布内容。
     *
     * @param ruleCode 作为单个路径段发送的规则编码
     * @return 供本地缓存准备的规则，未找到时为 null
     * @throws ProjectClientAuthenticationException 上游拒绝当前身份
     */
    public CachedRule fetchRule(String ruleCode) {
        requiredPathSegment(ruleCode, "ruleCode");
        return fetchRulePath(ruleUrl(ruleCode, null));
    }

    /**
     * 全量同步发现映射版本头后再拉取对外码表。
     *
     * @return 当前映射，未声明支持或接口返回 404 时为默认映射
     */
    public com.hengshucredit.rule.model.ExternalCodeMapping fetchCodeMapping() {
        if (!codeMappingAvailable) return com.hengshucredit.rule.model.ExternalCodeMapping.DEFAULT;
        try {
            try (Response response = syncGet(serverUrl + "/api/rule/sync/system-code-mapping")) {
                if (response.code() == 404) return com.hengshucredit.rule.model.ExternalCodeMapping.DEFAULT;
                JSONObject body = PlatformHttpResponses.read(response);
                PlatformHttpResponses.requireSuccess(response, body);
                JSONObject data = body.getJSONObject("data");
                if (data == null) throw PlatformHttpResponses.invalid(response.code());
                return com.hengshucredit.rule.model.ExternalCodeMapping.from(data.getLongValue("version"), data);
            }
        } catch (java.io.IOException error) { throw new IllegalStateException("结果码映射同步失败", error); }
    }

    /**
     * 按定义主键查询子规则，指定绑定时将返回对象标为固定版本。
     *
     * @param ruleId 正数规则定义 ID
     * @param bindingId 正数版本绑定 ID，传 null 查询最新版
     * @return 同步到的规则，未找到时为 null
     * @throws IllegalArgumentException 传入的 ID 不是正数
     */
    public CachedRule fetchRuleById(Long ruleId, Long bindingId) {
        if (ruleId == null || ruleId <= 0) throw new IllegalArgumentException("ruleId 必须为正数");
        HttpUrl.Builder url = baseUrl.newBuilder().addPathSegment("api").addPathSegment("rule")
                .addPathSegment("sync").addPathSegment("by-id").addPathSegment(String.valueOf(ruleId));
        if (bindingId != null) {
            if (bindingId <= 0) throw new IllegalArgumentException("bindingId 必须为正数");
            url.addQueryParameter("versionBindingId", String.valueOf(bindingId));
        }
        CachedRule rule = fetchRulePath(url.build().toString());
        if (rule != null) rule.setFixedVersion(bindingId != null);
        return rule;
    }

    /**
     * 发送单规则请求，明确区分规则不存在、鉴权失败和同步异常。
     *
     * @param path 已经编码的完整同步地址
     * @return 解析后的缓存对象，未找到或数据为空时为 null
     * @throws RuleHttpException 远端响应无效或请求失败
     */
    private CachedRule fetchRulePath(String path) {
        try {
            try (Response response = syncGet(path)) {
                throwIfAuthenticationFailure(response);
                JSONObject json = PlatformHttpResponses.read(response);
                if (PlatformCode.RULE_NOT_FOUND.code().equals(json.getString("code"))
                        || PlatformCode.RESOURCE_NOT_FOUND.code().equals(json.getString("code"))) return null;
                PlatformHttpResponses.requireSuccess(response, json);
                return json.get("data") == null ? null : toCachedRule(json.getJSONObject("data"));
            }
        } catch (ProjectClientAuthenticationException e) {
            throw e;
        } catch (RuleHttpException e) {
            throw e;
        } catch (Exception e) {
            throw new RuleHttpException("规则同步失败", 0, PlatformCode.UPSTREAM_CALL_FAILED.code(), "REJECTED", null, null);
        }
    }

    /**
     * 获取全部规则并记录上游是否提供结果码映射。同步失败时调用方应保留原缓存。
     *
     * @return 完整快照，空列表表示无规则，普通同步失败返回 null
     * @throws ProjectClientAuthenticationException 上游拒绝当前身份
     */
    public List<CachedRule> fetchAll() {
        try {
            try (Response response = syncGet(serverUrl + "/api/rule/sync/all")) {
                codeMappingAvailable = response.header(com.hengshucredit.rule.model.ExternalCodeMapping.VERSION_HEADER) != null;
                throwIfAuthenticationFailure(response);
                if (!response.isSuccessful() || response.body() == null) {
                    log.warn("Failed to fetch all rules: HTTP {}", response.code());
                    return null;
                }
                JSONObject json = PlatformHttpResponses.read(response);
                if (json == null || !PlatformCode.SUCCESS.code().equals(json.getString("code"))) {
                    log.warn("Failed to fetch all rules: invalid response");
                    return null;
                }
                JSONArray arr = json.getJSONArray("data");
                if (arr == null) {
                    log.warn("Failed to fetch all rules: missing data");
                    return null;
                }
                List<CachedRule> rules = new ArrayList<>();
                for (int i = 0; i < arr.size(); i++) {
                    CachedRule r = toCachedRule(arr.getJSONObject(i));
                    if (r == null || r.getRuleCode() == null || r.getRuleCode().isBlank())
                        throw new IllegalStateException("全量规则快照缺少规则编码");
                    rules.add(r);
                }
                return rules;
            }
        } catch (ProjectClientAuthenticationException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Failed to fetch all rules: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 从服务端拉取项目函数列表（JAVA/BEAN/SCRIPT 类型）
     *
     * @param projectId 项目 ID
     * @return 函数元数据 JSON 列表
     */
    public List<JSONObject> fetchFunctions(long projectId) {
        try {
            try (Response response = syncGet(serverUrl + "/api/rule/sync/functions/" + projectId)) {
                throwIfAuthenticationFailure(response);
                if (!response.isSuccessful() || response.body() == null) {
                    log.warn("Failed to fetch functions for project {}: HTTP {}", projectId, response.code());
                    return null;
                }
                JSONObject json = PlatformHttpResponses.read(response);
                if (json == null || !PlatformCode.SUCCESS.code().equals(json.getString("code"))) {
                    log.warn("Failed to fetch functions for project {}: invalid response", projectId);
                    return null;
                }
                JSONArray arr = json.getJSONArray("data");
                if (arr == null) {
                    log.warn("Failed to fetch functions for project {}: missing data", projectId);
                    return null;
                }
                List<JSONObject> functions = new ArrayList<>();
                for (int i = 0; i < arr.size(); i++) {
                    functions.add(arr.getJSONObject(i));
                }
                return functions;
            }
        } catch (ProjectClientAuthenticationException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Failed to fetch functions for project {}: {}", projectId, e.getMessage());
        }
        return null;
    }

    /**
     * 从服务端拉取全局鉴权客户端可见的全部启用函数。
     *
     * @return 完整函数列表，普通同步失败返回 null，应保留现有快照
     * @throws ProjectClientAuthenticationException 上游拒绝当前身份
     */
    public List<JSONObject> fetchFunctionsAll() {
        try {
            try (Response response = syncGet(serverUrl + "/api/rule/sync/functions/all")) {
                throwIfAuthenticationFailure(response);
                if (!response.isSuccessful() || response.body() == null) {
                    log.warn("Failed to fetch all functions: HTTP {}", response.code());
                    return null;
                }
                JSONObject json = PlatformHttpResponses.read(response);
                if (json == null || !PlatformCode.SUCCESS.code().equals(json.getString("code"))) return null;
                JSONArray arr = json.getJSONArray("data");
                if (arr == null) return null;
                List<JSONObject> functions = new ArrayList<>();
                for (int i = 0; i < arr.size(); i++) functions.add(arr.getJSONObject(i));
                return functions;
            }
        } catch (ProjectClientAuthenticationException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Failed to fetch all functions: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 默认开启表达式追踪，委托服务端执行一次规则。
     *
     * @param ruleCode 规则调用编码
     * @param params 业务字段映射或对象
     * @param clientAppName 调用应用标识
     * @return 远端执行结果
     */
    public RuleResult executeRule(String ruleCode, Object params, String clientAppName) {
        return executeRule(ruleCode, params, clientAppName, true);
    }

    /**
     * 发送包含单次追踪选项的规则执行请求，通信失败时按执行状态未知处理。
     *
     * @param ruleCode 规则调用编码
     * @param params 业务字段映射或对象，null 按空映射处理
     * @param clientAppName 调用应用标识
     * @param traceEnabled 本次是否采集表达式追踪
     * @return 经平台响应校验的规则结果
     */
    public RuleResult executeRule(String ruleCode, Object params, String clientAppName, boolean traceEnabled) {
        requiredPathSegment(ruleCode, "ruleCode");
        JSONObject body = new JSONObject();
        body.put("params", params == null ? java.util.Map.of() : params);
        body.put("clientAppName", clientAppName);
        body.put("traceEnabled", traceEnabled);
        try (Response response = executeRequest(executionUrl(ruleCode), body, false)) {
            return PlatformHttpResponses.ruleResult(response, PlatformHttpResponses.read(response));
        } catch (java.io.IOException e) {
            throw unknown(null);
        }
    }

    /**
     * 将分流和规则执行交给上游实验入口。
     *
     * @param experimentCode 实验调用编码
     * @param request 分组依据和业务输入
     * @return 包含分组及执行信息的实验结果
     */
    public RuleExperimentExecuteResult executeExperiment(String experimentCode, RuleExperimentExecuteRequest request) {
        requiredPathSegment(experimentCode, "experimentCode");
        String url = baseUrl.newBuilder().addPathSegments("api/rule/runtime/experiment/execute")
                .addPathSegment(experimentCode).build().toString();
        try (Response response = executeRequest(url, request, false)) {
            return PlatformHttpResponses.experimentResult(response, PlatformHttpResponses.read(response));
        } catch (java.io.IOException e) {
            throw unknown(null);
        }
    }

    /**
     * 使用原追踪号查询执行进度，通信失败时在异常中保留该追踪号。
     *
     * @param traceId 上游签发的根追踪号
     * @return 当前执行状态及可能已有的结果
     */
    public RuleExecutionStatus getExecutionStatus(String traceId) {
        requiredPathSegment(traceId, "traceId");
        try (Response response = executeRequest(stateUrl(traceId, false), null, true)) {
            JSONObject envelope = PlatformHttpResponses.read(response);
            return PlatformHttpResponses.executionStatus(response, envelope);
        } catch (java.io.IOException e) {
            throw unknown(traceId);
        }
    }

    /**
     * 向原执行记录的恢复入口提交业务输入。
     *
     * @param traceId 待恢复请求的根追踪号
     * @param params 原业务参数，直接作为恢复正文
     * @return 恢复后的执行结果
     */
    public RuleResult resumeExecution(String traceId, Object params) {
        requiredPathSegment(traceId, "traceId");
        try (Response response = executeRequest(stateUrl(traceId, true), params, false)) {
            return PlatformHttpResponses.ruleResult(response, PlatformHttpResponses.read(response));
        } catch (java.io.IOException e) {
            throw unknown(traceId);
        }
    }

    /**
     * 生成指定执行记录的状态查询或恢复地址。
     *
     * @param traceId 根追踪号
     * @param resume 是否追加恢复路径
     * @return 完整的上游请求地址
     */
    private String stateUrl(String traceId, boolean resume) {
        HttpUrl.Builder url = baseUrl.newBuilder().addPathSegments("api/rule/runtime/executions").addPathSegment(traceId);
        if (resume) url.addPathSegment("resume");
        return url.build().toString();
    }

    /**
     * 经订单专用接口提交原始幂等键，避免旧服务端忽略键后重复执行。
     *
     * @param ruleCode 规则调用编码
     * @param orderKey 重试时保持不变的订单号
     * @param body 已持久化的请求 JSON
     * @return 核验追踪号后的订单业务数据
     * @throws OrderNotSentException 尚未取得上游连接
     * @throws java.io.IOException 建立连接后发送或读取失败
     */
    public JSONObject submitOrder(String ruleCode, String orderKey, String body) throws java.io.IOException {
        requiredPathSegment(ruleCode, "ruleCode");
        var url = baseUrl.newBuilder().addPathSegments("api/rule/sync/orders").addPathSegment(ruleCode).build();
        var exchange = new OrderExchange();
        var request = new Request.Builder().url(url).header("Idempotency-Key", orderKey).tag(OrderExchange.class, exchange)
                .post(RequestBody.create(body, JSON_MEDIA_TYPE)).build();
        try {
            return readOrderResponse(httpClient.newCall(authenticate(request)).execute());
        } catch (java.io.IOException error) {
            if (!exchange.connected) throw new OrderNotSentException(error);
            throw error;
        }
    }

    /**
     * 按上游回执追踪号分别读取订单状态或完整结果。
     *
     * @param traceId 上游已确认的追踪号
     * @param result true 取结果，false 查进度
     * @return 已核验的订单业务数据
     * @throws java.io.IOException 通信或响应读取失败
     */
    public JSONObject readOrder(String traceId, boolean result) throws java.io.IOException {
        requiredPathSegment(traceId, "traceId");
        String url = stateUrl(traceId, false) + (result ? "/result" : "");
        return readOrderResponse(executeRequest(url, null, true));
    }

    /**
     * 消费并关闭订单响应，HTTP/1.0 未约定连接复用时清理空闲连接。
     *
     * @param response 本次订单操作的 HTTP 响应
     * @return 解析后的订单数据
     * @throws java.io.IOException 读取回执失败
     */
    private JSONObject readOrderResponse(Response response) throws java.io.IOException {
        try (response) {
            return orderData(response);
        } finally {
            // HTTP/1.0 没有协商长连接时，上游可在回执后关闭。旧空闲连接会使下一笔投递误入网络退避。
            if (response.protocol() == Protocol.HTTP_1_0 && !"keep-alive".equalsIgnoreCase(response.header("Connection"))) {
                httpClient.connectionPool().evictAll();
            }
        }
    }

    /**
     * 比对响应头、平台响应和业务数据中的追踪号，并将确认的追踪号写入业务数据。
     *
     * @param response 尚未读取正文的订单响应
     * @return 成功响应中的订单数据
     * @throws RuleHttpException 追踪号矛盾、请求失败或缺少数据
     * @throws java.io.IOException 读取回执失败
     */
    private JSONObject orderData(Response response) throws java.io.IOException {
        var envelope = PlatformHttpResponses.read(response);
        JSONObject data = envelope.get("data") instanceof JSONObject object ? object : null;
        String trace = response.header("X-Trace-Id");
        for (Object candidate : new Object[]{envelope.get("traceId"), data == null ? null : data.get("traceId")}) {
            if (candidate == null) continue;
            if (!(candidate instanceof String value) || trace != null && !trace.equals(value)) {
                throw new RuleHttpException("上游回执追踪号不一致", response.code(),
                        PlatformCode.UPSTREAM_RESPONSE_INVALID.code(), "REVIEW", null, null);
            }
            trace = value;
        }
        PlatformHttpResponses.requireSuccess(response, envelope);
        if (data == null) throw PlatformHttpResponses.invalid(response.code());
        if (trace != null) data.put("traceId", trace);
        return data;
    }

    /**
     * 使用统一凭据发送查询或 JSON 提交请求，响应由调用方关闭。
     *
     * @param url 完整请求地址
     * @param body POST 正文对象，GET 时忽略
     * @param get 是否使用 GET
     * @return 尚未读取的上游响应
     * @throws java.io.IOException 发送请求失败
     */
    private Response executeRequest(String url, Object body, boolean get) throws java.io.IOException {
        Request.Builder builder = new Request.Builder().url(url);
        if (get) builder.get();
        else builder.post(RequestBody.create(body == null ? new byte[0] : JSON.toJSONBytes(body), JSON_MEDIA_TYPE));
        return httpClient.newCall(authenticate(builder.build())).execute();
    }

    /**
     * 通信异常时保留执行状态未知的语义，供调用方核实后再决定是否重试。
     *
     * @param traceId 已知的执行追踪号，首次请求可为空
     * @return 传输状态为零的 EXECUTION_UNKNOWN 异常
     */
    private RuleHttpException unknown(String traceId) {
        return new RuleHttpException(null, 0, PlatformCode.EXECUTION_UNKNOWN.code(), "UNKNOWN", traceId, null);
    }

    /**
     * 将规则编码作为单一路径段拼接同步地址。
     *
     * @param ruleCode 规则调用编码
     * @param bindingId 可选的业务版本绑定 ID
     * @return 规则同步地址
     */
    private String ruleUrl(String ruleCode, Long bindingId) {
        HttpUrl.Builder builder = baseUrl.newBuilder().addPathSegment("api").addPathSegment("rule")
                .addPathSegment("sync").addPathSegment(ruleCode);
        if (bindingId != null) builder.addQueryParameter("versionBindingId", String.valueOf(bindingId));
        return builder.build().toString();
    }

    /**
     * 为远程执行编码规则路径段，保留服务根路径。
     *
     * @param ruleCode 原始规则调用编码
     * @return 单次执行地址
     */
    private String executionUrl(String ruleCode) {
        return baseUrl.newBuilder().addPathSegment("api").addPathSegment("rule")
                .addPathSegment("sync").addPathSegment("execute").addPathSegment(ruleCode)
                .build().toString();
    }

    /**
     * 拼接资源地址前拒绝空值、点目录名和路径分隔符。
     *
     * @param value 规则编码、实验编码或追踪号
     * @param name 校验失败时展示的参数名
     * @throws IllegalArgumentException 输入不能作为独立路径段
     */
    private static void requiredPathSegment(String value, String name) {
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException(name + " 不能为空");
        if (".".equals(value) || "..".equals(value) || value.contains("/") || value.contains("\\")) {
            throw new IllegalArgumentException(name + " 不能包含路径段");
        }
    }

    /**
     * 只读同步 GET 遇到响应头到达前的断连时重新签名并重试一次。
     * 连接池可能尚未发现服务端已关闭的空闲连接。执行、恢复及订单 POST 不经过此路径。
     */
    private Response syncGet(String url) throws java.io.IOException {
        Request original = new Request.Builder().url(url).get().build();
        try {
            return syncClient.newCall(authenticate(original)).execute();
        } catch (java.io.InterruptedIOException | javax.net.ssl.SSLException | java.net.ProtocolException failure) {
            throw failure;
        } catch (java.io.IOException disconnected) {
            if (Thread.currentThread().isInterrupted()) throw disconnected;
            // 不复用另一个可能已过期的空闲连接，也不影响其他并发业务请求的连接池。
            var retry = syncClient.newBuilder()
                    .connectionPool(new okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS)).build();
            return retry.newCall(authenticate(original)).execute();
        }
    }

    /**
     * 发送前应用认证方式，转换令牌交换错误时保留上游平台分类与外部码映射。
     *
     * @param request 已构造的业务请求
     * @return 可发送的请求，未配置认证时返回原对象
     * @throws ProjectClientAuthenticationException 令牌交换或签名失败
     */
    private Request authenticate(Request request) {
        try {
            return authenticator == null ? request : authenticator.authenticate(request);
        } catch (java.io.IOException e) {
            if (e instanceof com.hengshucredit.rule.client.auth.ProjectTokenExchangeException token) {
                var mapped = new ProjectClientAuthenticationException(token.platformStatus(), null);
                mapped.mapExternal(token.mapping()); throw mapped;
            }
            throw new ProjectClientAuthenticationException(PlatformCode.UPSTREAM_CALL_FAILED,
                    "Project authentication failed: " + e.getMessage(), e);
        }
    }

    /**
     * 同步请求遇到 401 或 403 时读取错误信息并中断，防止调用方误将认证失败视为数据缺失。
     *
     * @param response 待检查且未消费正文的同步响应
     * @throws ProjectClientAuthenticationException 收到平台认证或权限错误
     */
    private void throwIfAuthenticationFailure(Response response) {
        if (response.code() != 401 && response.code() != 403) {
            return;
        }
        try {
            JSONObject body = PlatformHttpResponses.read(response);
            var mapped = new ProjectClientAuthenticationException(PlatformCode.find(body.getString("code")), body.getString("detail"));
            mapped.mapExternal(PlatformHttpResponses.mapping(body)); throw mapped;
        } catch (java.io.IOException e) {
            throw new ProjectClientAuthenticationException(PlatformCode.UPSTREAM_CALL_FAILED, "读取鉴权响应失败", e);
        }
    }

    /**
     * 从同步数据恢复版本绑定、导入映射、冻结函数、执行限制及根输出字段，并记录本地接收时间。
     *
     * @param obj 单个规则的同步数据
     * @return 待预解析的缓存条目，输入为 null 时返回 null
     */
    private CachedRule toCachedRule(JSONObject obj) {
        if (obj == null) return null;
        CachedRule rule = new CachedRule();
        rule.setRuleCode(obj.getString("ruleCode"));
        rule.setDefinitionId(obj.getLong("definitionId"));
        rule.setVersionBindingId(obj.getLong("versionBindingId"));
        rule.setBindingGeneration(obj.getLong("bindingGeneration"));
        rule.setProductionSelection(true);
        rule.setImported(obj.getBooleanValue("imported"));
        JSONObject bindings = obj.getJSONObject("importBindings");
        if (bindings != null) {
            java.util.Map<String, Long> ids = new java.util.LinkedHashMap<>();
            for (String key : bindings.keySet()) ids.put(key, bindings.getLong(key));
            rule.setImportBindings(ids);
        }
        rule.setProjectCode(obj.getString("projectCode"));
        rule.setProjectId(obj.getLong("projectId"));
        rule.setRequiresServerExecution(obj.getBooleanValue("requiresServerExecution"));
        rule.setServerExecutionReason(obj.getString("serverExecutionReason"));
        rule.setVersion(obj.getIntValue("version"));
        rule.setRevisionId(obj.getLong("revisionId"));
        rule.setArtifactDigest(obj.getString("artifactDigest"));
        JSONArray frozenFunctions = obj.getJSONArray("frozenFunctions");
        if (frozenFunctions != null) rule.setFrozenFunctions(frozenFunctions.toJavaList(JSONObject.class));
        rule.setModelType(obj.getString("modelType"));
        rule.setCompiledScript(obj.getString("compiledScript"));
        rule.setCompiledType(obj.getString("compiledType"));
        rule.setModelJson(obj.getString("modelJson"));
        JSONArray inputFields = obj.getJSONArray("inputFields");
        if (inputFields != null) rule.setInputFields(inputFields.toJavaList(com.hengshucredit.rule.model.dto.SdkInputField.class));
        JSONArray outputScriptNames = obj.getJSONArray("outputScriptNames");
        if (outputScriptNames != null) {
            rule.setOutputScriptNames(outputScriptNames.toJavaList(String.class));
        }
        rule.setLastUpdateTime(System.currentTimeMillis());
        return rule;
    }


}
