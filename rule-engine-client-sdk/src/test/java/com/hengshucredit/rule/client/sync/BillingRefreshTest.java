package com.hengshucredit.rule.client.sync;

import com.hengshucredit.rule.client.cache.CachedRule;
import com.hengshucredit.rule.client.cache.L1MemoryCache;
import org.junit.Test;
import static org.junit.Assert.*;

public class BillingRefreshTest {
    @Test public void refreshOnlyInvalidatesTheOwningProjectOrAGlobalChange() throws Exception {
        var cache = new L1MemoryCache(5);
        var subscriber = new RedisSubscriber(cache,null,"project-a");
        var message = RedisSubscriber.class.getDeclaredMethod("handleMessage",String.class);
        message.setAccessible(true);
        var rule = new CachedRule();
        rule.setRuleCode("ROOT");
        rule.setCompiledScript("return 1;");
        cache.put(rule);
        String refresh = """
                {"action":"BILLING_REFRESH","scope":"PROJECT","projectCode":"project-b"}
                """;
        message.invoke(subscriber,refresh);
        assertNotNull(cache.get("ROOT"));
        message.invoke(subscriber,refresh.replace("project-b","project-a"));
        assertNull(cache.get("ROOT"));
        cache.put(rule);
        message.invoke(subscriber,refresh.replace("PROJECT","GLOBAL"));
        assertNull(cache.get("ROOT"));
    }
}
