package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.core.trace.ServiceRequestFilter;
import com.hengshucredit.rule.core.trace.ServiceTrace;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.junit.Assert.*;

public class ServiceTraceTest {
    @Test public void forgedHeaderAndPoolReuseCannotReplaceTheActiveRequest() throws Exception {
        var input = new MockHttpServletRequest("GET", "/test");
        var output = new MockHttpServletResponse();
        var forged = ServiceTrace.id();
        input.addHeader(ServiceTrace.HEADER, forged);
        var pool = Executors.newSingleThreadExecutor();
        try {
            new ServiceRequestFilter(false).doFilter(input, output, (req, res) -> {
                var id = ServiceTrace.requestId();
                assertNotEquals(forged, id);
                assertEquals(id, output.getHeader(ServiceTrace.HEADER));
                try {
                    Callable<String> get = ServiceTrace::requestId;
                    assertEquals(id, pool.submit(ServiceTrace.wrap(get)).get());
                    assertNull(pool.submit(get).get());
                } catch (Exception error) { throw new AssertionError(error); }
            });
            assertNull(ServiceTrace.requestId());
        } finally { pool.shutdownNow(); }
    }

    @Test public void dispatchPreservesOriginalIdAcrossWorkersAndAcceptsHistoricalJson() throws Exception {
        var input = new MockHttpServletRequest();
        var id = ServiceTrace.id();
        input.addHeader(ServiceTrace.HEADER, id);
        new ServiceRequestFilter(true).doFilter(input, new MockHttpServletResponse(), (req,res) -> {
            var saved = new ExecutionDispatch(3L, null, null, "app", true, true, false, null);
            var json = CanonicalJson.write(saved);
            assertEquals(id, ExecutionDispatch.originalRequest(json));
            assertEquals(id, JSON.parseObject(json, ExecutionDispatch.class).diagnosticRequestId());
            assertNull(JSON.parseObject("{\"authId\":3}", ExecutionDispatch.class).diagnosticRequestId());
            String span = ServiceTrace.spanId();
            try (var scope = ServiceTrace.order(id, "root")) {
                assertNotEquals(span, ServiceTrace.spanId());
                assertEquals(id, ServiceTrace.requestId());
            }
            assertEquals(span, ServiceTrace.spanId());
        });
        assertNull(ServiceTrace.requestId());
    }

    @Test public void noCredentialsOrPathParametersInDestinations() {
        var dest = ServiceTrace.destination("https://alice:SECRET@provider.test:8081/data/123456/token/secretValue?q=SECRET#SECRET");
        assertEquals("provider.test",dest.get("destination_host"));
        assertEquals("/data/{param}/token/{param}",dest.get("url_path"));
        assertFalse(dest.toString().contains("SECRET"));
        assertEquals("/{file}",ServiceTrace.destination("sftp://sftp/private/person.csv").get("url_path"));
        assertTrue(ServiceTrace.destination("no valid url").isEmpty());
    }
}
