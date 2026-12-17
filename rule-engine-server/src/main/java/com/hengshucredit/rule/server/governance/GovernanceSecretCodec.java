package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.auth.CredentialCipher;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 管理资源快照中的敏感字段。公开配置只保留配置状态，真实值独立加密存储，使用稳定摘要判断是否改变。
 */
@Component
public class GovernanceSecretCodec {

    public static final String SECRET_STATE_KEY = "_secretConfigured";

    private final CredentialCipher cipher;

    /**
     * 接入服务端加解密能力，保护审批快照中的凭据字段。
     *
     * @param cipher 用于保存与还原敏感内容的密码组件
     */
    public GovernanceSecretCodec(CredentialCipher cipher) {
        this.cipher = cipher;
    }

    /**
     * 从公开配置移出凭据并合并保留、替换、显式清除三种意图。仅凭据发生变化时重算摘要与密文。
     *
     * @param draft 待处理的资源草稿快照
     * @param sensitiveKeys 需保护的敏感字段名
     * @return 含公开状态标记、独立密文和稳定摘要的快照
     */
    public ResourceSnapshot normalize(ResourceSnapshot draft,
                                      Set<String> sensitiveKeys) {
        Map<String, Object> publicValue =
                new LinkedHashMap<>(CanonicalJson.readMap(
                        draft.snapshotJson()));
        Set<String> cleared = CredentialChanges.clearFields(publicValue.remove(CredentialChanges.CLEAR_FIELD),
                sensitiveKeys == null ? Set.of() : sensitiveKeys, publicValue::get);
        String ciphertext = draft.secretPayloadCiphertext();
        Map<String, Object> previousSecrets = ciphertext == null || ciphertext.isBlank()
                ? Map.of() : readSecrets(cipher.decrypt(ciphertext));
        Map<String, Object> secrets = new LinkedHashMap<>(previousSecrets);
        // A removed nested configuration must not regain its former credentials.
        secrets.keySet().removeIf(path -> !hasParent(publicValue, path));
        Map<String, Boolean> configured = new LinkedHashMap<>();
        extract(publicValue, "", normalizeKeys(sensitiveKeys),
                secrets);
        // Empty strings survive entity updates (SQL NULL would be skipped by updateById).
        cleared.forEach(field -> secrets.put("/" + escape(field), ""));
        secrets.forEach((path, value) -> configured.put(path, isConfigured(value)));

        String digest = draft.secretDigest();
        if (!secrets.equals(previousSecrets)) {
            String secretJson = secrets.isEmpty() ? null : CanonicalJson.write(secrets);
            ciphertext = secretJson == null ? null : cipher.encrypt(secretJson);
            digest = secretJson == null ? null : Sha256Digests.text(secretJson);
        }
        publicValue.remove(SECRET_STATE_KEY);
        if (!configured.isEmpty()) {
            publicValue.put(SECRET_STATE_KEY, configured);
        }
        return new ResourceSnapshot(
                CanonicalJson.write(publicValue),
                draft.effectiveStatus(),
                ciphertext,
                digest);
    }

    /**
     * 在内部校验或应用前按原始路径还原敏感值，返回内容仅供服务内部使用。
     *
     * @param snapshot 本次操作的资源快照
     * @return 包含实际凭据值的业务配置
     */
    public Map<String, Object> restore(ResourceSnapshot snapshot) {
        Map<String, Object> value = new LinkedHashMap<>(
                CanonicalJson.readMap(snapshot.snapshotJson()));
        value.remove(SECRET_STATE_KEY);
        if (snapshot.secretPayloadCiphertext() == null
                || snapshot.secretPayloadCiphertext().isBlank()) {
            return value;
        }
        Map<String, Object> secrets = readSecrets(cipher.decrypt(snapshot.secretPayloadCiphertext()));
        for (Map.Entry<String, Object> entry : secrets.entrySet()) {
            restorePath(value, entry.getKey(), entry.getValue());
        }
        return value;
    }

    /**
     * 解析解密后的凭据映射，兼容带大体积模型文件的历史记录。
     *
     * @param json 已解密的凭据 JSON
     * @return 按转义路径索引的受保护值
     */
    private static Map<String,Object> readSecrets(String json) {
        // 历史模型治理只加密 /modelContent；其 Base64 原件可能超过常规 JSON 单字段预算。
        return json.startsWith("{\"/modelContent\":") ? CanonicalJson.readModelSnapshot(json) : CanonicalJson.readMap(json);
    }

    /**
     * 递归分离对象与列表中的敏感字段，空白值保留已有凭据。
     *
     * @param node 正在遍历的配置节点，原地移除敏感值
     * @param path 配置字段路径
     * @param sensitiveKeys 需保护的敏感字段名
     * @param secrets 按路径累积的凭据映射
     */
    private void extract(Object node,
                         String path,
                         Set<String> sensitiveKeys,
                         Map<String, Object> secrets) {
        if (node instanceof Map<?, ?> rawMap) {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) rawMap;
            List<String> keys = new ArrayList<>(map.keySet());
            for (String key : keys) {
                if (SECRET_STATE_KEY.equals(key)) {
                    continue;
                }
                Object value = map.get(key);
                String childPath = path + "/" + escape(key);
                if (sensitiveKeys.contains(
                        key.toLowerCase(Locale.ROOT))) {
                    if (!secrets.containsKey(childPath) || isConfigured(value)) {
                        secrets.put(childPath, value);
                    }
                    map.remove(key);
                } else {
                    extract(value, childPath, sensitiveKeys, secrets);
                }
            }
        } else if (node instanceof List<?> list) {
            for (int index = 0; index < list.size(); index++) {
                extract(list.get(index), path + "/" + index,
                        sensitiveKeys, secrets);
            }
        }
    }

    /**
     * 检查旧凭据的父配置是否还存在，避免恢复已经删除的嵌套配置。
     *
     * @param root 当前公开配置根对象
     * @param path 配置字段路径
     * @return 路径的父节点仍是映射时为 true
     */
    private boolean hasParent(Map<String, Object> root, String path) {
        String[] parts = path.split("/");
        Object current = root;
        for (int i = 1; i < parts.length - 1; i++) {
            String part = unescape(parts[i]);
            if (current instanceof Map<?, ?> map) {
                current = map.get(part);
            } else if (current instanceof List<?> list) {
                int index = Integer.parseInt(part);
                current = index < list.size() ? list.get(index) : null;
            } else {
                return false;
            }
        }
        return current instanceof Map<?, ?>;
    }

    /**
     * 逐段还原凭据路径并写入实际字段，路径与快照不一致时拒绝恢复。
     *
     * @param root 接收凭据的配置对象
     * @param path 配置字段路径
     * @param secret 已解密的字段值
     */
    private void restorePath(Map<String, Object> root,
                             String path,
                             Object secret) {
        String[] parts = path.split("/");
        Object current = root;
        for (int i = 1; i < parts.length; i++) {
            String part = unescape(parts[i]);
            boolean last = i == parts.length - 1;
            if (current instanceof Map<?, ?> rawMap) {
                @SuppressWarnings("unchecked")
                Map<String, Object> map =
                        (Map<String, Object>) rawMap;
                if (last) {
                    map.put(part, secret);
                    return;
                }
                current = map.get(part);
            } else if (current instanceof List<?> list) {
                int index = Integer.parseInt(part);
                if (last) {
                    @SuppressWarnings("unchecked")
                    List<Object> values = (List<Object>) list;
                    values.set(index, secret);
                    return;
                }
                current = list.get(index);
            }
            if (current == null) {
                throw new IllegalArgumentException(
                        "敏感字段路径与资源快照不匹配: " + path);
            }
        }
    }

    /**
     * 为忽略大小写的敏感字段匹配统一字段名。
     *
     * @param keys 受保护的字段名称
     * @return 只读小写字段名集合
     */
    private Set<String> normalizeKeys(Set<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return Set.of();
        }
        return keys.stream()
                .map(key -> key.toLowerCase(Locale.ROOT))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * 判断本次是否提供了非空白的凭据内容。
     *
     * @param value 待检查的字段值
     * @return 存在有效内容时为 true
     */
    private boolean isConfigured(Object value) {
        return value != null && !String.valueOf(value).isBlank();
    }

    /**
     * 对凭据路径片段中的波浪号和斜杠进行转义。
     *
     * @param value 原始字段名
     * @return 可安全放入路径的片段
     */
    private String escape(String value) {
        return value.replace("~", "~0").replace("/", "~1");
    }

    /**
     * 还原凭据路径中转义的斜杠与波浪号。
     *
     * @param value 已转义的字段片段
     * @return 原始字段名
     */
    private String unescape(String value) {
        return value.replace("~1", "/").replace("~0", "~");
    }
}
