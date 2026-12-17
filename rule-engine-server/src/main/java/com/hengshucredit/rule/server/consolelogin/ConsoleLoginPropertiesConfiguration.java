package com.hengshucredit.rule.server.consolelogin;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 独立注册控制台登录属性，供认证流程和配置查询在不同登录模式下读取。 */
@Configuration
@EnableConfigurationProperties(RuleEngineConsoleLoginProperties.class)
public class ConsoleLoginPropertiesConfiguration {
}
