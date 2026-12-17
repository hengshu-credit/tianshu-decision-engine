package com.hengshucredit.rule.server.service;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 组装外数调用所需的共享组件及存储实现，供 Spring 启动时注入。 */
@Configuration
@EnableConfigurationProperties(ExternalCallProperties.class)
public class ExternalCallConfiguration {
}
