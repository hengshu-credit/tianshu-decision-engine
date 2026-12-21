package com.hengshucredit.rule.core.trace;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;
import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;

/** 进程内的诊断关联。只输出声明过的元数据，绝不序列化业务对象、入参或异常消息。 */
public final class ServiceTrace {
    public static final String HEADER = "X-Tianshu-Request-Id";
    public static final String PARENT = "X-Tianshu-Parent-Span";
    private static final Pattern ID = Pattern.compile("[a-f0-9]{32}");
    private static final ThreadLocal<Context> CURRENT = new ThreadLocal<>();
    private static final boolean ENABLED = Boolean.parseBoolean(System.getenv("TIANSHU_SERVICE_LOGS"));

    private ServiceTrace() {}

    public record Context(String request, String origin, String span, String parent, String root) {}

    public static String id() { return UUID.randomUUID().toString().replace("-", ""); }
    public static boolean valid(String value) { return value != null && ID.matcher(value).matches(); }
    public static boolean enabled() { return ENABLED || CURRENT.get() != null; }
    public static String requestId() { return CURRENT.get() == null ? null : CURRENT.get().request(); }
    public static String spanId() { return CURRENT.get() == null ? null : CURRENT.get().span(); }

    /** 工作线程退出时恢复原上下文，避免复用线程时混入其他订单。 */
    public interface Scope extends AutoCloseable { @Override void close(); }

    public static Scope install(Context next) {
        Context previous = CURRENT.get();
        if (next == null) CURRENT.remove(); else CURRENT.set(next);
        return () -> {
            if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
        };
    }

    public static Scope inbound(String request, String parent) {
        return install(new Context(valid(request) ? request : id(), null, id(), valid(parent) ? parent : null, null));
    }

    /** 手工恢复保留本次请求号，后台接管沿用首次受理号。两者通过根追踪号关联。 */
    public static Scope order(String origin, String root) {
        if (!enabled()) return () -> {};
        Context previous = CURRENT.get();
        String first = valid(origin) ? origin : previous == null ? null : previous.origin();
        String request = previous != null ? previous.request() : first == null ? id() : first;
        return install(new Context(request, first, id(), spanId(), root == null && previous != null ? previous.root() : root));
    }

    public static <T> Callable<T> wrap(Callable<T> task) {
        Context snapshot = CURRENT.get();
        if (snapshot == null) return task;
        return () -> { try (var scope = install(snapshot)) { return task.call(); } };
    }

    public static Runnable wrap(Runnable task) {
        Context snapshot = CURRENT.get();
        if (snapshot == null) return task;
        return () -> { try (var scope = install(snapshot)) { task.run(); } };
    }

    /** 统一时间、事件身份、因果关系。服务与实例由宿主采集器独立核实。 */
    public static void event(String type, String level, Object... fields) {
        if (!enabled()) return;
        try {
            var doc = new LinkedHashMap<String,Object>();
            doc.put("@timestamp", Instant.now().toString());
            doc.put("event_id", id());
            doc.put("event_type", type);
            doc.put("level", level);
            var c = CURRENT.get();
            if (c != null) {
                doc.put("request_id", c.request());
                doc.put("origin_request_id", c.origin());
                doc.put("span_id", c.span());
                doc.put("parent_span_id", c.parent());
                doc.put("root_trace_id", c.root());
            }
            doc.put("rule_trace_id", RuntimeContextBridge.currentTraceIdIfPresent());
            for (int i = 0; i < fields.length; i += 2) {
                if (fields[i+1] != null) doc.put((String) fields[i], fields[i+1]);
            }
            System.out.println("TIANSHU_EVENT " + JSON.toJSONString(doc));
        } catch (RuntimeException invalid) {
            System.err.println("TIANSHU_EVENT_FORMAT_ERROR");
        }
    }

    public static void error(Throwable failure) {
        if (!enabled() || failure == null) return;
        var stack = failure.getStackTrace();
        StringBuilder frames = new StringBuilder();
        for (int i = 0; i < Math.min(12, stack.length); i++) {
            var frame = stack[i];
            if (i != 0) frames.append(' ');
            frames.append(frame.getClassName()).append('.').append(frame.getMethodName()).append(':').append(frame.getLineNumber());
        }
        event("service_error", "ERROR", "exception_type", failure.getClass().getName(), "stack_frame", frames.toString());
    }

    public static void lifecycle(String stage, String root, Long project, int attempt, String status) {
        if (!enabled()) return;
        boolean failed = status != null && (status.contains("FAIL") || status.contains("UNKNOWN")
                || status.contains("CONFLICT") || status.contains("INTERRUPT") || status.contains("ERROR"));
        event("order", failed ? "ERROR" : "WAITING_EXTERNAL".equals(status) ? "WARN" : "INFO",
                "stage", stage, "root_trace_id", root, "project_id", project,
                "attempt_no", attempt, "execution_status", status);
    }

    public static void result(RuleResult result, Long project) {
        if (!enabled() || result == null) return;
        event("rule_result", result.isSuccess() ? "INFO" : "ERROR",
                "root_trace_id", result.getTraceId(), "project_id", project,
                "success", result.isSuccess(), "elapsed_ms", result.getExecuteTimeMs(),
                "execution_status", result.getExecutionStatus(), "error_code", result.getPlatformCode(),
                "attempt_no", Math.max(1,result.getAttemptNo()), "resumed", result.isResumed(),
                "reused_count", result.getReusedCount(), "reexecuted_count", result.getReexecutedCount(),
                "revision_id", result.getRevisionId());
    }

    /** 只保留协议、主机和无查询串的路径，采集器再按受管路由过滤动态路径段。 */
    public static Map<String,Object> destination(String url) {
        if (url == null) return Map.of();
        try {
            URI uri = URI.create(url);
            if (uri.getHost() == null) return Map.of();
            var target = new LinkedHashMap<String,Object>();
            target.put("destination_host", uri.getHost());
            target.put("protocol", uri.getScheme());
            if (uri.getPort() >= 0) target.put("destination_port", uri.getPort());
            target.put("url_path", "sftp".equalsIgnoreCase(uri.getScheme()) ? "/{file}" : safePath(uri.getRawPath()));
            return target;
        } catch (IllegalArgumentException invalid) { return Map.of(); }
    }

    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z][A-Za-z_-]{0,30}|v[0-9]{1,3}");
    private static final Pattern PRIVATE = Pattern.compile("(?i)token|reset|secret|password|download|file|auth|key|callback");

    static String safePath(String path) {
        if (path == null || path.length() > 1024) return "/{other}";
        boolean hidden = false;
        StringBuilder out = new StringBuilder();
        for (String part : path.split("/")) {
            if (part.isEmpty()) continue;
            out.append('/').append(!hidden && SEGMENT.matcher(part).matches() ? part : "{param}");
            hidden = PRIVATE.matcher(part).matches();
        }
        return out.length() == 0 ? "/" : out.toString();
    }

    private static String failureKind(RuleRuntimeCallLog log) {
        if (log.getErrorType() != null || !Integer.valueOf(0).equals(log.getSuccess())) return log.getErrorType();
        String error = String.valueOf(log.getErrorMessage()).toLowerCase(java.util.Locale.ROOT);
        if (error.contains("timeout") || error.contains("timed out") || error.contains("超时")) return "TIMEOUT";
        if (error.contains("connection") || error.contains("连接")) return "CONNECTION_FAILED";
        if (error.contains("拒绝") || error.contains("denied")) return "ACCESS_DENIED";
        return "MODULE_FAILED";
    }

    public static void call(RuleRuntimeCallLog log) {
        if (!enabled()) return;
        boolean http = "DATASOURCE".equals(log.getModuleType()) && Integer.valueOf(1).equals(log.getProviderRequest())
                && ("API_ATTEMPT".equals(log.getActionType()) || "API_DRAFT_ATTEMPT".equals(log.getActionType())
                    || "TOKEN_FETCH".equals(log.getActionType()) || "TOKEN_FETCH_FAILED".equals(log.getActionType())
                    || "TOKEN_REFRESH".equals(log.getActionType()));
        event(http ? "http_out" : "module_call", Integer.valueOf(0).equals(log.getSuccess()) ? "ERROR" : "INFO",
                "root_trace_id", log.getRootTraceId(), "rule_trace_id", log.getRuleTraceId(),
                "trace_id", log.getTraceId(), "call_id", log.getCallId(), "project_id", log.getProjectId(),
                "module_type", log.getModuleType(), "action_type", log.getActionType(),
                "datasource_id", log.getDatasourceId(), "target_ref_id", log.getTargetRefId(),
                "attempt_no", log.getAttemptNo(), "cache_status", log.getCacheStatus(),
                "circuit_state", log.getCircuitState(), "provider_request", flag(log.getProviderRequest()),
                "success", flag(log.getSuccess()), "request_success", flag(log.getRequestSuccess()),
                "http_method", log.getRequestMethod(), "destination", destination(log.getRequestUrl()),
                "status_code", log.getResponseStatus(), "elapsed_ms", log.getCostTimeMs(),
                "execution_status", log.getExecutionStatus(), "error_type", failureKind(log));
    }

    private static Boolean flag(Integer value) { return value == null ? null : value == 1; }
}
