package com.hengshucredit.rule.server.ai;

import com.hengshucredit.rule.server.auth.CredentialCipher;
import com.hengshucredit.rule.server.auth.ProjectAuthProperties;
import org.junit.Test;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import static org.junit.Assert.*;

public class AiHistoryTest {
    private static final class Records extends StringRedisTemplate {
        final List<String> items = new ArrayList<>();
        final java.util.Map<String,String> states = new java.util.HashMap<>();
        @Override @SuppressWarnings("unchecked")
        public ValueOperations<String,String> opsForValue() {
            return (ValueOperations<String,String>) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{ValueOperations.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "set" -> states.put(args[0].toString(), args[1].toString());
                        case "get" -> states.get(args[0]);
                        case "multiGet" -> ((List<?>) args[0]).stream().map(states::get).toList();
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
        }
        @Override @SuppressWarnings("unchecked")
        public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
            if (keys.size() == 1) {
                if ("deleted".equals(states.get(keys.get(0)))) return (T) Long.valueOf(0);
                if ("archived".equals(args[0])) states.put(keys.get(0),"archived");
                else states.remove(keys.get(0));
                return (T) Long.valueOf(1);
            }
            if (script.getScriptAsString().contains("LSET")) {
                int at=items.indexOf(args[0]);
                if(at<0) return (T)Long.valueOf(0);
                items.set(at,args[1].toString());
                return (T)Long.valueOf(1);
            }
            items.add(0, args[0].toString());
            return (T)Long.valueOf(1);
        }
        @Override public ListOperations<String,String> opsForList() {
            return operations(ListOperations.class,items);
        }
        @Override public Boolean delete(String key) {
            states.remove(key);
            return true;
        }
        @SuppressWarnings("unchecked")
        private static ListOperations<String,String> operations(Class<?> type, List<String> items) {
            return (ListOperations<String,String>) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "range" -> List.copyOf(items);
                        case "remove" -> items.remove(args[2]) ? 1L : 0L;
                        default -> throw new UnsupportedOperationException();
                    });
        }
    }
    @Test public void attachOnlyToOriginalTurnAndNeverFeedUndoDataToModel() {
        var properties = new ProjectAuthProperties();
        properties.getMasterKeys().put("test", UUID.randomUUID().toString());
        properties.setActiveKeyId("test");
        var records = new Records();
        var history = new AiHistory(records,new CredentialCipher(properties),"unit");
        String key=history.scope(1,5), conversation="test-session-01", turn="a".repeat(32);
        var chat = new AiController.Chat(conversation,"configured","first",null,null,
                null,null,null,"low","first",true,false);
        var model = new AiCatalog.ModelAccess("configured","flash","https://example.org","openai-completions",100,
                "private-credential",List.of("low"),"low","deepseek");
        var reply = new AiRuntime.Reply("回答","completed","configured",null,null,923,List.of());
        history.append(key,chat,model,reply,turn);
        history.append(key,chat,model,reply,"b".repeat(32));
        var row=EngineGuide.JSON.createObjectNode().put("id","c".repeat(32)).put("undo","before-value");
        history.recordChange(key,conversation,turn,row,false);
        history.recordChange(key,conversation,turn,row,false);
        assertEquals(1,history.read(key).get(0).changes().size());
        assertTrue(history.read(key).get(1).changes().isEmpty());
        assertFalse(history.recent(key,conversation,"configured").contains("before-value"));
        assertFalse(history.linked(key,conversation).toString().contains("before-value"));
        assertFalse(records.items.toString().contains("before-value"));
        assertThrows(IllegalArgumentException.class,()->history.recordChange(history.scope(2,5),conversation,turn,row,false));
        history.recordChange(key,conversation,turn,row.put("restored","已复原"),false);
        var restored=history.read(key).get(0).changes().get(0);
        assertFalse(restored.has("undo"));
        assertEquals("已复原",restored.path("restored").asText());
        history.remove(key,conversation);
        assertThrows(IllegalArgumentException.class,()->history.recordChange(key,conversation,turn,row,true));
    }
    @Test public void encryptedRecordsAreBoundToAccountAndPermissionVersion() {
        var properties = new ProjectAuthProperties();
        properties.getMasterKeys().put("test", UUID.randomUUID().toString());
        properties.setActiveKeyId("test");
        var records = new Records();
        var history = new AiHistory(records,new CredentialCipher(properties),"unit");
        var chat = new AiController.Chat("session-1010","configured","样本问题\n引用元素：隐私字段",null,null,
                null,null,null,"low","样本问题",true,false);
        var model = new AiCatalog.ModelAccess("configured","flash","https://example.org","openai-completions",100,
                "private-credential",List.of("low"),"low","deepseek");
        var delivery = new AiFiles.Delivery("结果.md","结果-1024.md","SAVED","GENERATED",100);
        var reply = new AiRuntime.Reply("结果 42，api_key=private-value","done","configured",null,null,923,List.of(delivery));
        var key = history.scope(1,5);
        history.append(key, chat, model, reply);
        assertFalse(records.items.get(0).contains("样本问题"));
        assertTrue(history.read(history.scope(1,6)).isEmpty());
        assertTrue(history.read(history.scope(2,5)).isEmpty());
        assertEquals("样本问题",history.read(key).get(0).text());
        assertEquals(List.of(delivery),history.read(key).get(0).deliveries());
        String prior = history.recent(key,chat.conversation(),chat.model());
        assertTrue(prior.contains("结果 42"));
        assertFalse(prior.contains("private-"));
        assertFalse(prior.contains("隐私字段"));
        assertEquals("",history.recent(key,chat.conversation(),"other"));
        for (int i = 1; i < 12; i++) history.append(key, chat, model,
                new AiRuntime.Reply("第"+i+"轮","done","configured",null,null,100));
        assertEquals(12, history.linked(key, chat.conversation()).size());
        assertFalse(history.linked(key, chat.conversation()).toString().contains("private-value"));
        assertThrows(IllegalArgumentException.class, () -> history.linked(history.scope(2,5),chat.conversation()));
        assertThrows(IllegalArgumentException.class, () -> history.linked(history.scope(1,6),chat.conversation()));
        history.archive(key, chat.conversation(), true);
        assertTrue(history.read(key).stream().allMatch(AiHistory.Entry::archived));
        assertEquals(12,history.linked(key,chat.conversation()).size());
        assertThrows(IllegalArgumentException.class, () -> history.requireActive(key,chat.conversation()));
        history.archive(key, chat.conversation(), false);
        history.requireActive(key,chat.conversation());
        assertFalse(history.read(key).get(0).archived());
        history.remove(history.scope(2,5),chat.conversation());
        assertEquals(12,history.read(key).size());
        history.remove(key,chat.conversation());
        assertTrue(history.read(key).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> history.linked(key,chat.conversation()));
        assertThrows(IllegalArgumentException.class, () -> history.archive(key,chat.conversation(),false));
        assertThrows(IllegalArgumentException.class, () -> history.requireActive(key,chat.conversation()));
    }

    @Test public void versionStateIsEncryptedAndBoundToConversationScope() {
        var properties = new ProjectAuthProperties();
        properties.getMasterKeys().put("test", UUID.randomUUID().toString());
        properties.setActiveKeyId("test");
        var records = new Records();
        var history = new AiHistory(records,new CredentialCipher(properties),"unit");
        String key=history.scope(1,5), conversation="session-version-01";
        var chat = new AiController.Chat(conversation,"configured","问题",null,null,
                null,null,null,"low","问题",true,false);
        var model = new AiCatalog.ModelAccess("configured","flash","https://example.org","openai-completions",100,
                "private-credential",List.of("low"),"low","deepseek");
        history.append(key, chat, model, new AiRuntime.Reply("回答","completed","configured",null,null,1,List.of()), "a".repeat(32));
        var state = EngineGuide.JSON.createObjectNode();
        state.putArray("visible").add("a".repeat(32));
        history.saveVersions(key, conversation, state);
        assertEquals(state, history.read(key).get(0).versions());
        assertNull(history.read(history.scope(2,5)).stream().findFirst().map(AiHistory.Entry::versions).orElse(null));
        history.remove(key, conversation);
        assertTrue(history.read(key).isEmpty());
    }
}
