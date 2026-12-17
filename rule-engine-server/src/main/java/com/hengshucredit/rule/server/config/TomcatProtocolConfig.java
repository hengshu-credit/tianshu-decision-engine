package com.hengshucredit.rule.server.config;

import org.apache.coyote.http11.Http11Nio2Protocol;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Configuration;

/** 选择 NIO2 协议，避免受限 Windows 环境中 JDK Selector 初始化依赖回环管道而无法启动。 */
@Configuration
public class TomcatProtocolConfig
        implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

    /**
     * 在嵌入式服务器启动前将 HTTP 连接器协议设为 NIO2。
     *
     * @param factory Spring Boot 提供的 Tomcat 工厂
     */
    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        factory.setProtocol(Http11Nio2Protocol.class.getName());
    }
}
