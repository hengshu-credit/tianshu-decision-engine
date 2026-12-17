package com.hengshucredit.rule.runtime;

import com.hengshucredit.rule.client.delivery.ReliableRuleDelivery;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;

/**
 * 在可靠投递模式下装配加密本地订单库与上游访问配置，容器退出时关闭后台任务。
 */
@Configuration
@Profile("delivery")
class DeliveryConfiguration {
    /**
     * 在 delivery 模式启动时打开本地订单库并启动后台投递，容器销毁时关闭。
     *
     * @param env 提供服务地址、上游身份、调用方范围、存储目录、密钥和期限的运行环境
     * @return 使用 Base64 解码后的存储密钥管理订单的投递器
     */
    @Bean(destroyMethod = "close")
    ReliableRuleDelivery reliableRuleDelivery(Environment env) {
        return new ReliableRuleDelivery(RuntimeConfiguration.required(env, "RULE_SERVER_URL"), RuntimeConfiguration.projectAuth(env),
                RuntimeConfiguration.required(env, "DELIVERY_CALLER_SCOPE"), Path.of(env.getRequiredProperty("DELIVERY_STORE_DIR")),
                Base64.getDecoder().decode(RuntimeConfiguration.required(env, "DELIVERY_STORE_KEY")),
                Duration.ofSeconds(env.getProperty("DELIVERY_MAX_AGE_SECONDS", Long.class, 86400L)),
                env.getProperty("DELIVERY_HTTP_TIMEOUT_MS", Integer.class, 5000));
    }
}
