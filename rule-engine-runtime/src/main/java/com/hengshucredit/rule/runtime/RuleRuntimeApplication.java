package com.hengshucredit.rule.runtime;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 独立规则运行时的 Spring Boot 启动入口，实际服务由启用的部署配置决定。
 */
@SpringBootApplication
public class RuleRuntimeApplication {
    /** 仅受信内网入口可以透传网关生成的请求号。 */
    @org.springframework.context.annotation.Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "tianshu.service.logs", havingValue = "true")
    public org.springframework.boot.web.servlet.FilterRegistrationBean<com.hengshucredit.rule.core.trace.ServiceRequestFilter>
            serviceRequestTrace(org.springframework.core.env.Environment env) {
        var filter = new com.hengshucredit.rule.core.trace.ServiceRequestFilter(
                env.getProperty("TIANSHU_TRUST_REQUEST_ID", Boolean.class, false));
        var registration = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(filter);
        registration.setOrder(org.springframework.core.Ordered.HIGHEST_PRECEDENCE);
        registration.setAsyncSupported(true);
        return registration;
    }

    /**
     * 启动独立运行时，由 Spring 按激活的配置选择本机执行或可靠投递入口。
     *
     * @param args 传给 Spring Boot 的启动参数
     */
    public static void main(String[] args) {
        SpringApplication.run(RuleRuntimeApplication.class, args);
    }
}
