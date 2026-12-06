package com.hengshucredit.rule.runtime;

import com.hengshucredit.rule.client.delivery.ReliableRuleDelivery;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;

@Configuration
@Profile("delivery")
class DeliveryConfiguration {
    @Bean(destroyMethod = "close")
    ReliableRuleDelivery reliableRuleDelivery(Environment env) {
        return new ReliableRuleDelivery(RuntimeConfiguration.required(env, "RULE_SERVER_URL"), RuntimeConfiguration.projectAuth(env),
                RuntimeConfiguration.required(env, "DELIVERY_CALLER_SCOPE"), Path.of(env.getRequiredProperty("DELIVERY_STORE_DIR")),
                Base64.getDecoder().decode(RuntimeConfiguration.required(env, "DELIVERY_STORE_KEY")),
                Duration.ofSeconds(env.getProperty("DELIVERY_MAX_AGE_SECONDS", Long.class, 86400L)),
                env.getProperty("DELIVERY_HTTP_TIMEOUT_MS", Integer.class, 5000));
    }
}
