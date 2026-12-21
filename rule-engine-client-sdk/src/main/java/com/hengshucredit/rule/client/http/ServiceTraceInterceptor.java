package com.hengshucredit.rule.client.http;

import com.hengshucredit.rule.core.trace.ServiceTrace;
import java.io.IOException;
import okhttp3.Interceptor;
import okhttp3.Response;

/** SDK 的业务鉴权完成后，向受管引擎传递诊断头。连接失败也会记录，且不会重发请求。 */
public final class ServiceTraceInterceptor implements Interceptor {
    @Override public Response intercept(Chain chain) throws IOException {
        var request = chain.request();
        if (!ServiceTrace.enabled()) return chain.proceed(request);
        try (var scope = ServiceTrace.order(null, null)) {
            long start = System.nanoTime();
            Response response = null;
            String failure = null;
            try {
                response = chain.proceed(request.newBuilder().header(ServiceTrace.HEADER, ServiceTrace.requestId())
                        .header(ServiceTrace.PARENT, ServiceTrace.spanId()).build());
                return response;
            } catch (IOException | RuntimeException error) {
                failure = error.getClass().getName();
                throw error;
            } finally {
                ServiceTrace.event("http_out", response == null || !response.isSuccessful() ? "ERROR" : "INFO",
                        "http_method", request.method(), "destination", ServiceTrace.destination(request.url().toString()),
                        "status_code", response == null ? null : response.code(), "exception_type", failure,
                        "root_trace_id", response == null ? null : response.header("X-Trace-Id"),
                        "elapsed_ms", (System.nanoTime()-start)/1_000_000);
            }
        }
    }
}
