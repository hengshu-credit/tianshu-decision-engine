package com.hengshucredit.rule.runtime;

import com.hengshucredit.rule.core.util.LocalEnvironmentProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.nio.file.Path;

/**
 * 在 Spring 解析应用配置前补充 .env.client 环境文件，保留系统环境变量的优先级。
 */
public class RuntimeEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {
    /**
     * 解析应用配置前加载 .env.client，放在系统环境变量之后以允许部署环境覆盖。
     *
     * @param environment 接收本地属性源的 Spring 环境
     * @param application 触发启动回调的应用
     */
    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        environment.getPropertySources().addAfter(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new MapPropertySource("runtimeLocalEnvironment",
                        LocalEnvironmentProperties.load(Path.of(""), ".env.client")));
    }

    /**
     * 确定本地环境文件相对于 Spring 配置数据的加载顺序。
     *
     * @return 比配置数据处理器提前一位的顺序值
     */
    @Override
    public int getOrder() {
        return ConfigDataEnvironmentPostProcessor.ORDER - 1;
    }
}
