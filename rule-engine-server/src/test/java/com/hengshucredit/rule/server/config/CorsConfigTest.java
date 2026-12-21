package com.hengshucredit.rule.server.config;

import org.junit.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockServletContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

public class CorsConfigTest {

    @Test
    public void readinessHonorsConfiguredOriginsAndDoesNotGrantCredentialedAccess() throws Exception {
        var filter = new CorsConfig(new String[]{"null"}).readinessCors();
        assertEquals(java.util.List.of("/actuator/health/readiness"), java.util.List.copyOf(filter.getUrlPatterns()));
        for (String origin : new String[]{"null", "https://other.example"}) {
            var request = new MockHttpServletRequest("GET", "/actuator/health/readiness");
            request.addHeader(HttpHeaders.ORIGIN, origin);
            var response = new MockHttpServletResponse();
            filter.getFilter().doFilter(request, response, new org.springframework.mock.web.MockFilterChain());
            assertEquals(origin.equals("null") ? 200 : 403, response.getStatus());
            assertEquals(origin.equals("null") ? origin : null, response.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
            assertNull(response.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS));
        }
    }

    @Test
    public void allowsCredentialedRequestFromDevelopmentOrigin() throws Exception {
        try (AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(TestWebConfig.class);
            context.refresh();
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();

            mvc.perform(get("/api/ping")
                            .header(HttpHeaders.ORIGIN, "http://localhost:9090"))
                    .andExpect(status().isOk())
                    .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN,
                            "http://localhost:9090"))
                    .andExpect(content().string("pong"));
        }
    }

    @Test
    public void rejectsCredentialedRequestFromUntrustedOrigin() throws Exception {
        try (AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(TestWebConfig.class);
            context.refresh();
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();

            mvc.perform(get("/api/ping")
                            .header(HttpHeaders.ORIGIN, "https://attacker.example"))
                    .andExpect(status().isForbidden())
                    .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
        }
    }

    @Configuration
    @EnableWebMvc
    static class TestWebConfig {
        @Bean
        CorsConfig corsConfig() {
            return new CorsConfig(new String[] {"http://localhost:9090", "http://127.0.0.1:9090"});
        }

        @Bean
        PingController pingController() {
            return new PingController();
        }
    }

    @RestController
    static class PingController {
        @GetMapping("/api/ping")
        String ping() {
            return "pong";
        }
    }
}
