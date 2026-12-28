package com.hengshucredit.rule.runtime;

import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.client.RuleEngineClient;
import com.hengshucredit.rule.client.cache.CachedRule;
import com.hengshucredit.rule.client.sync.HttpSyncClient;
import org.junit.Test;
import org.springframework.boot.actuate.health.Status;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.util.List;
import static org.junit.Assert.assertEquals;

public class SdkReadinessTest {
    @Test
    public void globalReadyOnlyAfterFirstCompleteSyncIncludingEmptyCatalogs() {
        var redis = (RedisConnectionFactory) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{RedisConnectionFactory.class}, (proxy, method, args) -> null);
        var client = RuleEngineClient.builder().connectionFactory(redis).logReportEnabled(false).build();
        try {
            var upstream = new HttpSyncClient("http://localhost", 1000) {
                boolean functionsAvailable;
                boolean rulesAvailable;
                @Override public List<JSONObject> fetchFunctionsAll() { return functionsAvailable ? List.of() : null; }
                @Override public List<CachedRule> fetchAll() { return rulesAvailable ? List.of() : null; }
            };
            ReflectionTestUtils.setField(client, "httpSyncClient", upstream);
            var health = new SdkRuntimeConfiguration().sdkRulesHealthIndicator(client,
                    new MockEnvironment().withProperty("RULE_AUTH_TYPE", "GLOBAL_KEY"));
            assertEquals(Status.DOWN, health.health().getStatus());
            upstream.functionsAvailable = true;
            client.refreshAll();
            assertEquals(Status.DOWN, health.health().getStatus());
            upstream.functionsAvailable = false;
            upstream.rulesAvailable = true;
            client.refreshAll();
            assertEquals(Status.DOWN, health.health().getStatus());
            upstream.functionsAvailable = true;
            client.refreshAll();
            assertEquals(Status.UP, health.health().getStatus());
            upstream.rulesAvailable = false;
            client.refreshAll();
            assertEquals(Status.UP, health.health().getStatus());
        } finally {
            client.close();
        }
    }
}
