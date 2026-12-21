package com.hengshucredit.rule.core.trace;

import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

/** 在鉴权前生成关联号。只记录 Spring 匹配的路由模板，避免未匹配路径和查询参数泄露。 */
public final class ServiceRequestFilter implements Filter {
    private static final String ROUTE = "org.springframework.web.servlet.HandlerMapping.bestMatchingPattern";
    private final boolean trusted;

    public ServiceRequestFilter(boolean trusted) { this.trusted = trusted; }

    @Override public void doFilter(ServletRequest req, ServletResponse res, FilterChain chain)
            throws IOException, ServletException {
        var request = (HttpServletRequest) req;
        var response = (HttpServletResponse) res;
        try (var scope = ServiceTrace.inbound(trusted ? request.getHeader(ServiceTrace.HEADER) : null,
                trusted ? request.getHeader(ServiceTrace.PARENT) : null)) {
            response.setHeader(ServiceTrace.HEADER, ServiceTrace.requestId());
            var access = new Access(request, response);
            try {
                chain.doFilter(request, response);
            } catch (IOException | ServletException | RuntimeException | Error failure) {
                ServiceTrace.error(failure);
                access.finish("EXCEPTION");
                throw failure;
            } finally {
                if (!access.done.get()) {
                    try {
                        if (request.isAsyncStarted()) request.getAsyncContext().addListener(access);
                        else access.finish(null);
                    } catch (IllegalStateException completed) { access.finish(null); }
                }
            }
        }
    }

    private static final class Access implements AsyncListener {
        private final HttpServletRequest request;
        private final HttpServletResponse response;
        private final long started = System.nanoTime();
        private final AtomicBoolean done = new AtomicBoolean();
        private final Runnable complete;
        private volatile String failure;

        Access(HttpServletRequest request, HttpServletResponse response) {
            this.request = request;
            this.response = response;
            complete = ServiceTrace.wrap(this::emit);
        }

        void finish(String problem) {
            if (done.compareAndSet(false,true)) {
                failure = problem;
                complete.run();
            }
        }

        private void emit() {
            Object route = request.getAttribute(ROUTE);
            int status = failure == null || response.getStatus() >= 400 ? response.getStatus() : 500;
            ServiceTrace.event("http_in", status >= 500 ? "ERROR" : status >= 400 ? "WARN" : "INFO",
                    "url_path", route == null ? "/{unmatched}" : route.toString(),
                    "http_method", request.getMethod(), "status_code", status, "error_type", failure,
                    "root_trace_id", response.getHeader("X-Trace-Id"),
                    "elapsed_ms", (System.nanoTime()-started)/1_000_000,
                    "input_bytes", request.getContentLengthLong() >= 0 ? request.getContentLengthLong() : null);
        }

        @Override public void onComplete(AsyncEvent event) { finish(null); }
        @Override public void onTimeout(AsyncEvent event) { finish("TIMEOUT"); }
        @Override public void onError(AsyncEvent event) { finish("ASYNC_ERROR"); }
        @Override public void onStartAsync(AsyncEvent event) { event.getAsyncContext().addListener(this); }
    }
}
