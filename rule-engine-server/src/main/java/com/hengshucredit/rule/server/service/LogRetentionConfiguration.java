package com.hengshucredit.rule.server.service;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 配置日志保留任务及其运行条件。 */
@Configuration
@EnableConfigurationProperties(LogRetentionProperties.class)
public class LogRetentionConfiguration {
}
