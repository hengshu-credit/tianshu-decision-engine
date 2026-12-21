package com.hengshucredit.rule.server.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.filter.CorsFilter;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.Arrays;

/** 配置控制台和业务 API 的跨域访问规则，只注册来自部署配置的有效源模式。 */
@Configuration
public class CorsConfig implements WebMvcConfigurer {

    private final String[] allowedOriginPatterns;

    /**
     * 清理允许来源列表中的空项和首尾空白。
     *
     * @param allowedOriginPatterns 部署指定的跨域来源模式数组
     */
    public CorsConfig(@Value("${rule-engine.cors.allowed-origin-patterns:*}") String[] allowedOriginPatterns) {
        this.allowedOriginPatterns = Arrays.stream(allowedOriginPatterns)
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .toArray(String[]::new);
    }

    /** Actuator 使用独立的处理器。只允许部署白名单内的无凭据 GET 读取就绪状态。 */
    @Bean
    FilterRegistrationBean<CorsFilter> readinessCors() {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOriginPatterns(Arrays.asList(allowedOriginPatterns));
        config.addAllowedMethod("GET");
        config.setAllowCredentials(false);
        var registration = new FilterRegistrationBean<>(new CorsFilter(request -> config));
        registration.addUrlPatterns("/actuator/health/readiness");
        return registration;
    }

    /**
     * 为 API 路径注册带凭据的跨域访问及可读取的响应头，预检结果可缓存一小时。
     *
     * @param registry Spring MVC 的跨域规则注册表
     */
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                .allowedOriginPatterns(allowedOriginPatterns)
                .allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .exposedHeaders("X-Trace-Id", "Retry-After", "X-Rule-Standard-Code", "X-Rule-Code-Mapping-Version")
                .allowCredentials(true)
                .maxAge(3600);
    }
}
