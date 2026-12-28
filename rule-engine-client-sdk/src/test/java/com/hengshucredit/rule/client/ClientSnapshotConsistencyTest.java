package com.hengshucredit.rule.client;

import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.client.cache.CachedRule;
import com.hengshucredit.rule.client.cache.L1MemoryCache;
import com.hengshucredit.rule.client.sync.HttpSyncClient;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 故意使用没有制品冻结函数的旧协议脚本，结果的十位是规则版本，个位是函数版本。 */
public class ClientSnapshotConsistencyTest {
    private RuleEngineClient client;
    private L1MemoryCache cache;
    private final Server server = new Server();

    private static final class Server extends HttpSyncClient {
        List<JSONObject> functions;
        List<CachedRule> rules;
        Runnable beforeRules = () -> {};

        Server() { super("http://127.0.0.1", 1000); }
        @Override public List<JSONObject> fetchFunctionsAll() { return functions; }
        @Override public List<CachedRule> fetchAll() { beforeRules.run(); return rules; }
        @Override public CachedRule fetchRule(String code) { throw new AssertionError("不应回源：" + code); }
        void version(int n) {
            var function = new JSONObject();
            function.put("funcCode", "adjustScore");
            function.put("implType", "SCRIPT");
            function.put("implScript", "return " + n + ";");
            function.put("scope", "GLOBAL");
            functions = List.of(function);
            var rule = new CachedRule();
            rule.setDefinitionId(1L);
            rule.setRuleCode("DEMO");
            rule.setVersion(n);
            rule.setModelType("SCRIPT");
            rule.setCompiledScript("return " + (10 * n) + " + adjustScore();");
            rules = List.of(rule);
        }
    }

    @Before public void setup() throws Exception {
        var redis = (RedisConnectionFactory) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{RedisConnectionFactory.class}, (proxy, method, args) -> null);
        client = RuleEngineClient.builder().connectionFactory(redis).logReportEnabled(false).build();
        var upstream = RuleEngineClient.class.getDeclaredField("httpSyncClient");
        upstream.setAccessible(true);
        upstream.set(client, server);
        var local = RuleEngineClient.class.getDeclaredField("l1Cache");
        local.setAccessible(true);
        cache = (L1MemoryCache) local.get(client);
    }

    @After public void close() { client.close(); }

    @Test public void firstFailureNeverPublishesHalfOfTheCatalog() {
        server.version(1);
        server.functions = null;
        client.refreshAll();
        assertNull(client.getRuleInfo("DEMO"));
        assertEquals(0, client.getLastSuccessfulSyncMs());
        server.version(1);
        server.rules = null;
        client.refreshAll();
        assertFalse(client.getFunctionRegistrar().hasRemoteFunction("GLOBAL", null, "adjustScore"));
        assertEquals(0, client.getLastSuccessfulSyncMs());
        load(1);
    }

    @Test public void transportAndPreparationFailuresPreserveLastCompletePair() {
        load(1);
        long accepted = client.getLastSuccessfulSyncMs();
        server.version(2);
        server.functions = null;
        assertRejected(accepted);
        server.version(2);
        server.rules = null;
        assertRejected(accepted);
        server.version(2);
        server.functions.get(0).put("implScript", "return (");
        assertRejected(accepted);
        server.version(2);
        server.functions.get(0).remove("implScript");
        assertRejected(accepted);
        server.version(2);
        server.rules.get(0).setCompiledScript("return (");
        assertRejected(accepted);
        load(2);
    }

    @Test public void rejectedRuleSnapshotDoesNotInstallNewFunctions() {
        load(1);
        long accepted = client.getLastSuccessfulSyncMs();
        server.version(2);
        server.beforeRules = cache::clear;
        client.refreshAll();
        assertNull(client.getRuleInfo("DEMO"));
        assertEquals(accepted, client.getLastSuccessfulSyncMs());
        assertEquals(1, client.getEngine().execute("adjustScore()", Map.of()).getResult());
    }

    @Test public void concurrentFunctionPushWinsOverBothFetchedCatalogs() {
        load(1);
        long accepted = client.getLastSuccessfulSyncMs();
        server.version(2);
        server.beforeRules = () -> client.getFunctionRegistrar().registerRemoteFromPush(
                "GLOBAL", null, "adjustScore", "SCRIPT", "return 3;", null, null, null, null);
        client.refreshAll();
        assertEquals(13, execute());
        assertEquals(accepted, client.getLastSuccessfulSyncMs());
        server.beforeRules = () -> client.getFunctionRegistrar().removeRemote("GLOBAL", null, "late");
        var late = new JSONObject(server.functions.get(0));
        late.put("funcCode", "late");
        server.functions = List.of(late);
        client.refreshAll();
        assertFalse(client.getFunctionRegistrar().hasRemoteFunction("GLOBAL", null, "late"));
        assertEquals(13, execute());
    }

    @Test(timeout = 10000) public void inFlightScriptKeepsOldFunctionWhileNextRequestSeesNewPair() throws Exception {
        var arrived = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        assertTrue(client.getEngine().getRunner().addFunction("waitForRefresh", (context, args) -> {
            arrived.countDown();
            if (!resume.await(5, TimeUnit.SECONDS)) throw new AssertionError("刷新等待了执行锁");
            return 0;
        }));
        server.version(1);
        server.rules.get(0).setCompiledScript("waitForRefresh(); return 10 + adjustScore();");
        client.refreshAll();
        var worker = Executors.newSingleThreadExecutor();
        try {
            var original = worker.submit(this::execute);
            assertTrue(arrived.await(3, TimeUnit.SECONDS));
            load(2);
            resume.countDown();
            assertEquals(Integer.valueOf(11), original.get(3, TimeUnit.SECONDS));
            assertEquals(Integer.valueOf(22), worker.submit(this::execute).get(3, TimeUnit.SECONDS));
        } finally {
            resume.countDown();
            worker.shutdownNow();
        }
    }

    @Test public void repeatedChildByIdKeepsItsRuleAndFunctionAndRestoresParentBinding() {
        assertTrue(client.getEngine().getRunner().addFunction("switchCatalog", (context, args) -> {
            server.version(2);
            client.refreshAll();
            return 0;
        }));
        server.version(1);
        var child = server.rules.get(0);
        child.setDefinitionId(2L);
        child.setRuleCode("CHILD");
        var parent = new CachedRule();
        parent.setDefinitionId(1L);
        parent.setRuleCode("DEMO");
        parent.setVersion(1);
        parent.setModelType("SCRIPT");
        parent.setCompiledScript("executeRuleById(\"2\"); switchCatalog(); return executeRuleById(\"2\") * 10 + adjustScore();");
        server.rules = List.of(parent, child);
        client.refreshAll();
        assertEquals(111, execute());
        assertEquals(22, execute());
    }

    @Test public void repeatedChangesDuringLookupCannotSpinOrExecuteAnUnverifiedPair() throws Exception {
        var field = RuleEngineClient.class.getDeclaredField("runtimeRuleInvoker");
        field.setAccessible(true);
        var invoker = (ClientRuleRuntimeInvoker) field.get(client);
        var changes = new java.util.concurrent.atomic.AtomicInteger();
        assertThrows(IllegalStateException.class, () -> invoker.select(() -> {
            client.getFunctionRegistrar().removeRemote("GLOBAL", null, "deleted" + changes.incrementAndGet());
            return new CachedRule();
        }));
        assertEquals(3, changes.get());
    }

    private int execute() {
        var result = client.execute("DEMO", Map.of());
        assertTrue(result.getErrorMessage(), result.isSuccess());
        return ((Number) result.getResult()).intValue();
    }

    private void assertRejected(long accepted) {
        client.refreshAll();
        assertEquals(11, execute());
        assertEquals(accepted, client.getLastSuccessfulSyncMs());
    }

    private void load(int n) {
        server.version(n);
        client.refreshAll();
        assertEquals(11 * n, execute());
        assertTrue(client.getLastSuccessfulSyncMs() > 0);
    }
}
