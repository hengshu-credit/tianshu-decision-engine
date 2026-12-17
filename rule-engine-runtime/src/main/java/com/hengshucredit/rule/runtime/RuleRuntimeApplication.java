package com.hengshucredit.rule.runtime;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 独立规则运行时的 Spring Boot 启动入口，实际服务由启用的部署配置决定。
 */
@SpringBootApplication
public class RuleRuntimeApplication {
    /**
     * 启动独立运行时，由 Spring 按激活的配置选择本机执行或可靠投递入口。
     *
     * @param args 传给 Spring Boot 的启动参数
     */
    public static void main(String[] args) {
        SpringApplication.run(RuleRuntimeApplication.class, args);
    }
}
