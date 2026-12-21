package com.hengshucredit.rule.server.billing;

import com.alibaba.fastjson.JSON;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;

import static org.junit.Assert.*;

public class BillingBindingsTest {
    @Test public void checkAllRatesAtBindingAndRepricing() {
        var policy = JSON.parseObject("{\"scope\":0,\"priceMode\":\"percent\",\"percent\":49}");
        var jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:bindingPrices;MODE=MySQL")) {
            @Override public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
                assertTrue(sql.contains("kind='POLICY'"));
                assertArrayEquals(new Object[]{17L}, args);
                return super.query("SELECT ? AS config_json", mapper, policy.toJSONString());
            }
        };
        var bindings = new BillingBindings(jdbc, null, null);
        for (String method : List.of("tiered", "period")) {
            var plan = JSON.parseObject("""
                    {"method":"%s","tiers":[{"price":"0.2"}],"timed":true,"timedPrice":"0"}
                    """.formatted(method));
            if (method.equals("period")) plan.put("stages", JSON.parseArray("[{\"price\":\"0.000001\"}]"));
            else plan.getJSONArray("tiers").add(JSON.parseObject("{\"price\":\"0.000001\"}"));
            policy.put("percent", 49);
            assertThrows(IllegalArgumentException.class, () -> bindings.validatePolicy(policy, plan));
            assertThrows(IllegalArgumentException.class, () -> bindings.validatePlan(17, plan));
            policy.put("percent", 50);
            bindings.validatePolicy(policy, plan);
            bindings.validatePlan(17, plan);
        }
    }
}
