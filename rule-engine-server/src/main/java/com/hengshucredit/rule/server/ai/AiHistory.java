package com.hengshucredit.rule.server.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.hengshucredit.rule.server.auth.CredentialCipher;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;

/** 仅保存已完成的可见问答。不保存附件、OAuth、工具参数、模型密钥或内部执行上下文。 */
@Service
final class AiHistory {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int LIMIT = 120;
    private static final Duration RETENTION = Duration.ofDays(30);
    private static final int MAX_VERSION_STATE = 2_000_000;
    private static final Pattern SECRET = Pattern.compile(
            "(?i)\\bsk-[a-z0-9_-]{12,}|\\bbearer\\s+\\S+|(?:password|secret|api[_-]?key|密码|密钥|令牌)\\s*[=:：]\\s*\\S+");
    private static final DefaultRedisScript<Long> APPEND = new DefaultRedisScript<>("""
            local state = redis.call('GET',KEYS[2])
            if state == 'deleted' or state == 'archived' then return 0 end
            redis.call('LPUSH',KEYS[1],ARGV[1])
            redis.call('LTRIM',KEYS[1],0,ARGV[2])
            return redis.call('EXPIRE',KEYS[1],ARGV[3])
            """, Long.class);
    private static final DefaultRedisScript<Long> ARCHIVE = new DefaultRedisScript<>("""
            if redis.call('GET',KEYS[1]) == 'deleted' then return 0 end
            if ARGV[1] == 'archived' then
              redis.call('SET',KEYS[1],ARGV[1],'EX',ARGV[2])
            else
              redis.call('DEL',KEYS[1])
            end
            return 1
            """, Long.class);
    private final StringRedisTemplate redis;
    private final CredentialCipher cipher;
    private final String namespace;

    // 变更与原问答一起过期和删除。仅以密文原值作比较交换，避免并发问答改变列表下标。
    private static final DefaultRedisScript<Long> REPLACE = new DefaultRedisScript<>("""
            local state = redis.call('GET',KEYS[2])
            if state == 'deleted' or state == 'archived' then return 0 end
            local idx = redis.call('LPOS',KEYS[1],ARGV[1])
            if not idx then return 0 end
            redis.call('LSET',KEYS[1],idx,ARGV[2])
            return 1
            """, Long.class);

    record Entry(String conversation, String text, String answer, String modelId, String model,
                 String effort, long time, long elapsedMs, boolean archived, List<AiFiles.Delivery> deliveries,
                 String turnId, List<JsonNode> changes, JsonNode versions) {}
    record Record(String scope, Entry entry) {}
    record VersionRecord(String scope, String conversation, long time, JsonNode state) {}

    AiHistory(StringRedisTemplate redis, CredentialCipher cipher,
              @Value("${spring.session.redis.namespace:tianshu:session}") String namespace) {
        this.redis = redis;
        this.cipher = cipher;
        this.namespace = namespace;
    }

    String scope(long user, Object version) {
        if (user <= 0 || !(version instanceof Number)) throw new IllegalArgumentException("缺少会话授权版本");
        return namespace + ":ai:history:" + user + ":" + version;
    }

    static String redact(String value) {
        return SECRET.matcher(value).replaceAll("[敏感内容已隐藏]");
    }

    private Entry decode(String scope, String encrypted) {
        try {
            Record record = JSON.readValue(cipher.decrypt(encrypted), Record.class);
            if (!scope.equals(record.scope) || record.entry.time < System.currentTimeMillis() - RETENTION.toMillis()) return null;
            return record.entry;
        } catch (Exception invalid) {
            return null;
        }
    }

    List<Entry> read(String scope) {
        var records = redis.opsForList().range(scope, 0, LIMIT - 1);
        List<Entry> result = new ArrayList<>();
        if (records != null) for (String record : records) {
            var entry = decode(scope, record);
            if (entry != null) result.add(entry);
        }
        if (result.isEmpty()) return result;
        Collections.reverse(result);
        var ids = result.stream().map(Entry::conversation).distinct().toList();
        var states = redis.opsForValue().multiGet(ids.stream().map(id -> stateKey(scope,id)).toList());
        if (states == null || states.size() != ids.size()) throw new IllegalStateException("会话状态读取失败");
        var visible = new ArrayList<Entry>();
        var attached = new HashSet<String>();
        var versionStates = new HashMap<String, JsonNode>();
        for (var e : result) {
            String state = states.get(ids.indexOf(e.conversation()));
            if (!"deleted".equals(state)) {
                JsonNode versions = null;
                if (attached.add(e.conversation())) {
                    versions = versionStates.computeIfAbsent(e.conversation(), id -> readVersions(scope, id));
                }
                visible.add(new Entry(e.conversation(), e.text(), e.answer(),
                        e.modelId(), e.model(), e.effort(), e.time(), e.elapsedMs(), "archived".equals(state),
                        e.deliveries(),e.turnId(),e.changes(),versions));
            }
        }
        return visible;
    }

    private String stateKey(String scope, String conversation) {
        return scope + ":state:" + conversation;
    }

    void requireActive(String scope, String conversation) {
        String state = redis.opsForValue().get(stateKey(scope,conversation));
        if ("deleted".equals(state)) throw new IllegalArgumentException("会话已删除，请新建会话");
        if ("archived".equals(state)) throw new IllegalArgumentException("请先恢复归档会话");
    }

    void archive(String scope, String conversation, boolean archived) {
        if (read(scope).stream().noneMatch(e -> conversation.equals(e.conversation())) ||
                !Long.valueOf(1).equals(redis.execute(ARCHIVE, List.of(stateKey(scope,conversation)),
                        archived ? "archived" : "active", String.valueOf(RETENTION.toSeconds()))))
            throw new IllegalArgumentException("会话不存在或已过期");
    }

    // 显式链接读取全部已保存问答，和同会话自动续聊的摘要窗口分开处理。
    List<List<String>> linked(String scope, String conversation) {
        var turns = read(scope).stream().filter(e -> conversation.equals(e.conversation()))
                .map(e -> List.of(e.text(),e.answer())).toList();
        if (turns.isEmpty()) throw new IllegalArgumentException("引用的会话不存在、已删除或无权访问");
        return turns;
    }

    void append(String scope, AiController.Chat chat, AiCatalog.ModelAccess model, AiRuntime.Reply reply) {
        append(scope,chat,model,reply,null);
    }

    void append(String scope, AiController.Chat chat, AiCatalog.ModelAccess model, AiRuntime.Reply reply, String turnId) {
        String question = chat.question();
        if (question == null || question.isBlank() || !chat.text().startsWith(question)) question = chat.text();
        if (reply.answer() == null || reply.answer().isBlank()) return;
        var entry = new Entry(chat.conversation(), redact(question), redact(reply.answer()), model.id(), model.model(),
                model.reasoningEffort(), System.currentTimeMillis(), reply.elapsedMs(), false,
                reply.deliveries().stream().map(AiFiles.Delivery::metadata).toList(),turnId,List.of(),null);
        try {
            String encrypted = cipher.encrypt(JSON.writeValueAsString(new Record(scope,entry)));
            redis.execute(APPEND, List.of(scope,stateKey(scope,chat.conversation())), encrypted,
                    String.valueOf(LIMIT - 1), String.valueOf(RETENTION.toSeconds()));
        } catch (Exception failure) {
            // 模型或工具调用已经完成，历史写入故障不能导致客户端重复执行。
            org.slf4j.LoggerFactory.getLogger(AiHistory.class).warn("AI 会话记录暂时无法保存");
        }
    }

    // 只允许新增本轮条目或标明某条已复原。恢复数据不参与 linked/recent，不发给模型。
    void recordChange(String scope, String conversation, String turn, JsonNode change, boolean local) {
        if (conversation == null || !conversation.matches("[a-zA-Z0-9-]{12,64}") ||
                turn == null || !turn.matches("[a-f0-9]{32}") || change == null || !change.isObject()
                || !change.path("id").asText().matches("[a-f0-9]{32}") || change.toString().length()>2000000)
            throw new IllegalArgumentException("变更记录无效或过长");
        String key=stateKey(scope,conversation);
        for (int attempt=0; attempt<3; attempt++) {
            requireActive(scope, conversation);
            var records=redis.opsForList().range(scope,0,LIMIT-1);
            if(records==null) throw new IllegalStateException("历史记录不可用");
            String prior=null;
            Entry entry=null;
            for (String encrypted:records) {
                var e=decode(scope,encrypted);
                if(e!=null && conversation.equals(e.conversation()) && turn.equals(e.turnId())) {
                    prior=encrypted;
                    entry=e;
                    break;
                }
            }
            if (entry==null) {
                if(!local || change.hasNonNull("restored")) throw new IllegalArgumentException("原问答不存在或已过期");
                entry=new Entry(conversation,redact(change.path("label").asText("引擎操作")),"已执行引擎操作。",
                        "","天枢操作",null,System.currentTimeMillis(),0,false,List.of(),turn,List.of(),null);
            }
            var changes=new ArrayList<JsonNode>();
            if(entry.changes()!=null) changes.addAll(entry.changes());
            int index=-1;
            for(int i=0;i<changes.size();i++) if(changes.get(i).path("id").equals(change.get("id"))) index=i;
            if(index>=0) {
                if(!change.hasNonNull("restored") || changes.get(index).hasNonNull("restored")) return;
                var row=(com.fasterxml.jackson.databind.node.ObjectNode)changes.get(index);
                row.put("restored",redact(change.path("restored").asText()));
                row.remove("undo");
            } else {
                if(change.hasNonNull("restored") || changes.size()>=64) throw new IllegalArgumentException("变更记录不存在或已达上限");
                changes.add(change);
            }
            var updated=new Entry(entry.conversation(),entry.text(),entry.answer(),entry.modelId(),entry.model(),
                    entry.effort(),entry.time(),entry.elapsedMs(),false,entry.deliveries(),turn,changes,entry.versions());
            String encrypted;
            try {
                encrypted=cipher.encrypt(JSON.writeValueAsString(new Record(scope,updated)));
            } catch (Exception ex) { throw new IllegalStateException("变更记录加密失败",ex); }
            var keys=List.of(scope,key);
            Long saved=prior==null ? redis.execute(APPEND,keys,encrypted,String.valueOf(LIMIT-1),String.valueOf(RETENTION.toSeconds()))
                    : redis.execute(REPLACE,keys,prior,encrypted);
            if(Long.valueOf(1).equals(saved)) return;
        }
        throw new IllegalStateException("会话已变化，未保存变更记录");
    }

    void saveVersions(String scope, String conversation, JsonNode state) {
        if (conversation == null || !conversation.matches("[a-zA-Z0-9-]{12,64}") || state == null || !state.isObject()
                || state.toString().length() > MAX_VERSION_STATE)
            throw new IllegalArgumentException("会话版本记录无效或过长");
        requireActive(scope, conversation);
        try {
            String encrypted = cipher.encrypt(JSON.writeValueAsString(
                    new VersionRecord(scope, conversation, System.currentTimeMillis(), state)));
            redis.opsForValue().set(versionKey(scope, conversation), encrypted, RETENTION);
        } catch (Exception failure) {
            throw new IllegalStateException("会话版本记录加密失败", failure);
        }
    }

    private String versionKey(String scope, String conversation) {
        return scope + ":versions:" + conversation;
    }

    private JsonNode readVersions(String scope, String conversation) {
        String encrypted = redis.opsForValue().get(versionKey(scope, conversation));
        if (encrypted == null) return null;
        try {
            VersionRecord record = JSON.readValue(cipher.decrypt(encrypted), VersionRecord.class);
            if (!scope.equals(record.scope()) || !conversation.equals(record.conversation())
                    || record.time() < System.currentTimeMillis() - RETENTION.toMillis()
                    || record.state() == null || !record.state().isObject()
                    || record.state().toString().length() > MAX_VERSION_STATE) return null;
            return record.state();
        } catch (Exception invalid) {
            return null;
        }
    }

    void remove(String scope, String conversation) {
        // 先禁止迟到的运行结果重新写入，再清理实际密文。标志不含会话正文。
        redis.opsForValue().set(stateKey(scope,conversation), "deleted", RETENTION);
        redis.delete(versionKey(scope, conversation));
        var records = redis.opsForList().range(scope, 0, LIMIT - 1);
        if (records == null) return;
        for (String record : records) {
            var entry = decode(scope, record);
            if (entry != null && conversation.equals(entry.conversation)) redis.opsForList().remove(scope, 1, record);
        }
    }

    // 只在恢复同一模型的旧会话时补充最近的文本问答，不重放命令。
    String recent(String scope, String conversation, String modelId) {
        try {
            var entries = read(scope);
            var parts = new ArrayList<String>();
            int remaining = 12000;
            for (int i = entries.size() - 1; i >= 0 && parts.size() < 8; i--) {
                var e = entries.get(i);
                if (!conversation.equals(e.conversation) || !modelId.equals(e.modelId) || e.text.startsWith("/")) continue;
                String item = JSON.writeValueAsString(List.of(e.text, e.answer));
                if (item.length() > remaining) break;
                parts.add(item);
                remaining -= item.length();
            }
            Collections.reverse(parts);
            return String.join("\n", parts);
        } catch (Exception unavailable) {
            return "";
        }
    }
}
