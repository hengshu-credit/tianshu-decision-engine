package com.hengshucredit.rule.runtime;

import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** GitHub Pages/本地静态示例调用运行时；生产必须把来源收敛到实际文档域名。 */
@Configuration
public class RuntimeWebConfiguration implements WebMvcConfigurer {
    private final Environment environment;

    /**
     * 在注册跨域规则前保存部署环境，供读取允许的来源。
     *
     * @param environment 提供 RUNTIME_CORS_ALLOWED_ORIGINS 的环境
     */
    public RuntimeWebConfiguration(Environment environment) {
        this.environment = environment;
    }

    /**
     * 为 /api 下的浏览器请求注册允许的来源、方法和请求头，并暴露追踪、重试和映射信息。
     *
     * @param registry Spring MVC 提供的跨域规则注册表
     */
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        String configured = environment.getProperty("RUNTIME_CORS_ALLOWED_ORIGINS",
                "https://hengshu-credit.github.io,http://localhost:*,http://127.0.0.1:*");
        registry.addMapping("/api/**")
                .allowedOriginPatterns(configured.split(","))
                .allowedMethods("GET", "POST", "OPTIONS")
                .allowedHeaders("Authorization", "Content-Type", "X-Auth-Code", "Idempotency-Key")
                .exposedHeaders("X-Trace-Id", "Retry-After", "X-Rule-Standard-Code", "X-Rule-Code-Mapping-Version")
                .allowCredentials(false)
                .maxAge(600);
    }
}
