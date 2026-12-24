package com.hengshucredit.rule.server.transfer;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.auth.CredentialCipher;
import com.hengshucredit.rule.server.governance.ConnectionRequirements;
import com.hengshucredit.rule.server.governance.GovernanceSecretCodec;
import com.hengshucredit.rule.server.governance.ResourceSnapshot;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.*;

/** 归档只包含口令加密的可移植凭据。审批只封存目标安装密钥保护的逐项选择。 */
@Service
public final class TransferEnvironment {
    static final String META = "_transferEnvironment";
    static final String PERMISSION = "transfer:export-credentials";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String PURPOSE = "tianshu-transfer-v1";
    private final CredentialCipher cipher;
    private final GovernanceSecretCodec secrets;
    private final ConsoleResourceAccess access;

    public TransferEnvironment(CredentialCipher cipher, GovernanceSecretCodec secrets, ConsoleResourceAccess access) {
        this.cipher = cipher;
        this.secrets = secrets;
        this.access = access;
    }

    public record Export(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String passphrase,
                         @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) Map<String,Map<String,String>> rows) {
        @Override public String toString() { return "加密导出"; }
    }
    public record Binding(String member, String key, String salt, List<String> usePackage, Map<String,String> values,
                          String previous, List<String> retain) {
        public Binding(String member,String key,String salt,List<String> usePackage,Map<String,String> values) {
            this(member,key,salt,usePackage,values,null,List.of());
        }
        @Override public String toString() { return "目标环境配置"; }
    }
    public record BindRequest(String passphrase, List<Binding> rows) {
        @Override public String toString() { return "配置迁移凭据"; }
    }

    static boolean supported(TransferResourceType type) { return ConnectionRequirements.supports(type.name()); }

    private static byte[] random(int size) {
        byte[] bytes = new byte[size];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static String encode(byte[] value) { return Base64.getEncoder().encodeToString(value); }
    private static byte[] decode(Object value) { return Base64.getDecoder().decode(String.valueOf(value)); }

    private static byte[] derive(String passphrase, String salt) {
        if (passphrase == null || passphrase.isBlank() || passphrase.length() < 12 || passphrase.length() > 256)
            throw new IllegalArgumentException("迁移口令须为 12 至 256 个字符");
        if (salt == null || salt.length()!=24 || decode(salt).length!=16) throw new IllegalArgumentException("加密配置格式无效");
        PBEKeySpec spec = new PBEKeySpec(passphrase.toCharArray(),decode(salt),600_000,256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("迁移口令处理失败",error);
        } finally { spec.clearPassword(); }
    }

    private static byte[] crypt(int mode, byte[] key, byte[] iv, String identity, byte[] data) {
        try {
            if (iv.length!=12) throw new IllegalArgumentException("加密配置格式无效");
            Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
            aes.init(mode,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,iv));
            aes.updateAAD((PURPOSE+"|"+identity).getBytes(StandardCharsets.UTF_8));
            return aes.doFinal(data);
        } catch (GeneralSecurityException failure) {
            throw new IllegalArgumentException("迁移口令错误或加密配置已变化");
        }
    }

    /** 每个导出请求只派生一次密钥，每项使用独立随机 IV。空值表示取所选版本内的原值。 */
    final class Writer {
        private final String salt = encode(random(16));
        private final byte[] key;
        private final Map<String,Map<String,String>> remaining;

        Writer(Export request) {
            if (request.rows()==null || request.rows().isEmpty()) throw new IllegalArgumentException("请勾选需导出的敏感字段");
            remaining = new HashMap<>(request.rows());
            key = derive(request.passphrase(),salt);
        }

        void attach(TransferKey source, String packed, ResourceSnapshot snapshot, Map<String,Object> config) {
            var selected = remaining.remove(packed);
            if (selected==null) return;
            if (!supported(source.type()) || selected.isEmpty()) throw new IllegalArgumentException("导出字段无效");
            access.requirePermission(source.type().name(),source.id(),PERMISSION);
            var restored = secrets.restore(snapshot);
            var values = new LinkedHashMap<String,String>();
            var allowed = ConnectionRequirements.fields(source.type().name(),config);
            selected.forEach((name,edit) -> {
                if (!allowed.contains(name)) throw new IllegalArgumentException("导出字段与所选版本不匹配");
                Object value = edit==null || edit.isBlank() ? read(restored,name) : edit;
                if (value==null || value.toString().isBlank()) throw new IllegalArgumentException("所选字段未配置，请填写替代值或取消勾选");
                values.put(name,value instanceof String text ? text : CanonicalJson.write(value));
            });
            byte[] iv = random(12);
            var body = crypt(Cipher.ENCRYPT_MODE,key,iv,packed,CanonicalJson.writeBytes(values));
            config.put(META,Map.of("version",1,"fields",values.keySet(),"salt",salt,"iv",encode(iv),"body",encode(body)));
        }

        void finish() {
            Arrays.fill(key,(byte)0);
            if (!remaining.isEmpty()) throw new IllegalArgumentException("导出范围发生变化，请重新配置敏感字段");
        }
    }

    Writer writer(Export request) { return request == null ? null : new Writer(request); }

    /** 仅返回公开字段名、配置状态与派生用盐，不返回任何值、密文或口令。 */
    static void describe(TransferBundle.Resource resource, Map<String,Object> row) {
        var type = TransferKey.parse(resource.key()).type();
        if (!supported(type)) return;
        var config = resource.configuration();
        var fields = ConnectionRequirements.fields(type.name(),config);
        row.put("credentialFields",fields);
        row.put("sourceConfigured",fields.stream().filter(name -> resource.requiredEnvironmentFields()
                .contains(ConnectionRequirements.path(name))).toList());
        if (config.get(META) instanceof Map<?,?> envelope) {
            if (!(envelope.get("fields") instanceof List<?> names) || !fields.containsAll(names)
                    || !"1".equals(String.valueOf(envelope.get("version"))))
                throw new IllegalArgumentException("加密配置字段无效");
            row.put("packageFields",names);
            row.put("credentialSalt",envelope.get("salt"));
        }
    }

    /** 先把人工录入和解包选择封存在本机。审批跨会话执行时无需保存用户口令。 */
    public Map<String,String> bind(BindRequest request) {
        if (request.rows()==null || request.rows().size()>10000) throw new IllegalArgumentException("迁移凭据行数无效");
        var keys = new HashMap<String,byte[]>();
        var result = new LinkedHashMap<String,String>();
        try {
            for (var binding : request.rows()) {
                var type = TransferKey.parse(binding.key()).type();
                if (!supported(type)) throw new IllegalArgumentException("不支持配置该资源的凭据");
                String id = Objects.toString(binding.member(),"")+"|"+binding.key();
                var data = new LinkedHashMap<String,Object>();
                data.put("purpose",PURPOSE);
                data.put("id",id);
                var edits = new LinkedHashMap<String,String>();
                var selected = new LinkedHashSet<String>();
                if (binding.retain()!=null && !binding.retain().isEmpty()) {
                    var previous = unseal(binding.previous(),id);
                    for (String field : binding.retain()) {
                        if (previous.get("values") instanceof Map<?,?> saved && saved.get(field) instanceof String value)
                            edits.put(field,value);
                        else if (previous.get("fields") instanceof List<?> names && names.contains(field)) {
                            selected.add(field);
                            data.put("key",previous.get("key"));
                        } else throw new IllegalArgumentException("原凭据字段已变化，请重新配置");
                    }
                }
                if (binding.usePackage()!=null && !binding.usePackage().isEmpty()) {
                    if (!keys.containsKey(binding.salt()) && keys.size()>=32) throw new IllegalArgumentException("请分批配置加密子包");
                    byte[] key = keys.computeIfAbsent(binding.salt(),salt -> derive(request.passphrase(),salt));
                    data.put("key",encode(key));
                    selected.addAll(binding.usePackage());
                    binding.usePackage().forEach(edits::remove);
                }
                if (binding.values()!=null) {
                    edits.putAll(binding.values());
                    selected.removeAll(binding.values().keySet());
                }
                if (!selected.isEmpty()) data.put("fields",selected);
                else data.remove("key");
                data.put("values",edits);
                if (result.putIfAbsent(id,cipher.encrypt(CanonicalJson.write(data)))!=null)
                    throw new IllegalArgumentException("重复的迁移凭据");
            }
            return result;
        } finally { keys.values().forEach(bytes -> Arrays.fill(bytes,(byte)0)); }
    }

    private Map<String,Object> unseal(String token, String id) {
        try {
            var data = CanonicalJson.readMap(cipher.decrypt(token));
            if (PURPOSE.equals(data.get("purpose")) && id.equals(data.get("id"))) return data;
        } catch (RuntimeException invalid) {
            // 不回传密文、口令或原始解析异常。
        }
        throw new IllegalArgumentException("原凭据与当前资源不匹配，请重新配置");
    }

    /** 用目标配置打底后再合并明确选中的包内字段与人工输入。 */
    void apply(TransferBundle.Resource resource, TransferImportDecisions.Row choice, Map<String,Object> incoming) {
        var type = TransferKey.parse(resource.key()).type();
        if (!supported(type)) return;
        incoming.remove(META);
        incoming.remove(ConnectionRequirements.KEY);
        var allowed = ConnectionRequirements.fields(type.name(),incoming);
        incoming.put(ConnectionRequirements.KEY,allowed.stream().map(ConnectionRequirements::path)
                .filter(resource.requiredEnvironmentFields()::contains).toList());
        if (choice==null || choice.protectedEnvironment()==null) return;
        try {
            var data = unseal(choice.protectedEnvironment(),choice.member()+"|"+resource.key());
            if (data.get("fields") instanceof List<?> selected) {
                var envelope = (Map<?,?>)resource.configuration().get(META);
                byte[] plain = crypt(Cipher.DECRYPT_MODE,decode(data.get("key")),decode(envelope.get("iv")),
                        resource.key(),decode(envelope.get("body")));
                var values = CanonicalJson.readMap(new String(plain,StandardCharsets.UTF_8));
                Arrays.fill(plain,(byte)0);
                for (Object name : selected) write(incoming,allowed,name.toString(),values.get(name));
            }
            if (data.get("values") instanceof Map<?,?> edits)
                edits.forEach((name,value) -> write(incoming,allowed,name.toString(),value));
        } catch (RuntimeException failure) {
            throw TransferPlanIssue.resource(choice,Map.of(),"credentials",
                    "迁移口令错误、字段与资源不匹配或鉴权 JSON 无效，请重新配置目标环境");
        }
    }

    static void preserveCallbacks(Map<String,Object> incoming,Map<String,Object> baseline) {
        var current = ConnectionRequirements.fields("EXTERNAL_API",baseline);
        for (var path : ConnectionRequirements.fields("EXTERNAL_API",incoming)) {
            if (!path.startsWith("/") || !current.contains(path)) continue;
            Object secret = read(baseline,path);
            if (secret!=null) callback(incoming,path).put("signatureSecret",secret);
        }
    }

    private static Object read(Map<String,Object> restored,String name) {
        if (!name.startsWith("/")) return restored.get(name);
        return callback(restored,name).get("signatureSecret");
    }

    private static void write(Map<String,Object> incoming,List<String> allowed,String name,Object value) {
        if (!allowed.contains(name) || !(value instanceof String text) || text.isBlank() || text.length()>262144)
            throw new IllegalArgumentException();
        if (name.startsWith("/")) callback(incoming,name).put("signatureSecret",text);
        else {
            if (name.endsWith("Config")) {
                var parsed = com.alibaba.fastjson.JSON.parse(text);
                if (!(parsed instanceof Map<?,?> map && !map.isEmpty()
                        || "headerConfig".equals(name) && parsed instanceof List<?> list && !list.isEmpty()))
                    throw new IllegalArgumentException();
            }
            incoming.put(name,text);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String,Object> callback(Map<String,Object> config,String name) {
        Object plan = config.get("executionConfig");
        if (plan instanceof String json) {
            plan = CanonicalJson.readMap(json);
            config.put("executionConfig",plan);
        }
        var steps = (List<?>)((Map<?,?>)plan).get("steps");
        return (Map<String,Object>)((Map<?,?>)steps.get(Integer.parseInt(name.split("/")[3]))).get("callback");
    }
}
