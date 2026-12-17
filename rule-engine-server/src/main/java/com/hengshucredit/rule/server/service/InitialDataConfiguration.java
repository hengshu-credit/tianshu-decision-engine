package com.hengshucredit.rule.server.service;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 组装可选的初始数据导入流程，正常启动不依赖业务样例。 */
@Configuration
@EnableConfigurationProperties(InitialDataProperties.class)
public class InitialDataConfiguration {
}
