package com.hengshucredit.rule.server.config;

import com.hengshucredit.rule.core.util.LocalEnvironmentProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.nio.file.Path;

/** 在加载服务端应用配置前接入本地环境文件，保留系统环境与命令行的优先级。 */
public class ServerEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {
    /**
     * 从工作目录读取 .env.server 并在系统环境变量之后注册属性源。
     *
     * @param environment 待加入本地属性的 Spring 环境
     * @param application 当前启动的 Spring 应用
     */
    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        environment.getPropertySources().addAfter(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new MapPropertySource("serverLocalEnvironment",
                        LocalEnvironmentProperties.load(Path.of(""), ".env.server")));
    }

    /**
     * 确定环境文件相对 Spring 配置加载的执行次序。
     *
     * @return 比配置数据后处理器提前一个顺序值
     */
    @Override
    public int getOrder() {
        return ConfigDataEnvironmentPostProcessor.ORDER - 1;
    }
}
