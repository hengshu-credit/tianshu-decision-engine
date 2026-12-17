package com.hengshucredit.rule.server.auth;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 在 Spring 启动阶段启用项目鉴权配置绑定，供密钥校验、签名与访问保护组件共用。 */
@Configuration
@EnableConfigurationProperties(ProjectAuthProperties.class)
public class ProjectAuthConfiguration {
}
