package com.hengshucredit.rule.server.auth;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.security.EncryptedCredentialTypeHandler;
import com.hengshucredit.rule.model.security.EncryptedJsonCredentialTypeHandler;
import org.apache.ibatis.session.Configuration;
import org.springframework.stereotype.Component;

/** 为业务库注册凭据字段的文本和 JSON 转换器，其他普通字符串列保持原值。 */
@Component
public class StoredCredentialCodec {
    private static final String JSON_KEY = "_credentialCiphertext";
    private final CredentialCipher cipher;

    /**
     * 绑定当前部署的凭据加密服务。
     *
     * @param cipher 持有主密钥配置的文本加解密组件
     */
    public StoredCredentialCodec(CredentialCipher cipher) { this.cipher = cipher; }

    /**
     * 按处理器类型为当前 MyBatis 配置注册转换器，避免影响未声明凭据处理的字符串列。
     *
     * @param configuration 当前会话工厂使用的 MyBatis 配置
     */
    public void register(Configuration configuration) {
        // Register by handler class only: ordinary String columns must never be encrypted.
        configuration.getTypeHandlerRegistry().register((Class<String>) null,
                new EncryptedCredentialTypeHandler(cipher::encrypt, cipher::decrypt));
        configuration.getTypeHandlerRegistry().register((Class<String>) null,
                new EncryptedJsonCredentialTypeHandler(this::encryptJson, this::decryptJson));
    }

    /**
     * 将敏感配置加密后包入单字段 JSON 对象，保持数据库列类型。
     *
     * @param value 写入前的 JSON 配置原文
     * @return 密文封装文本，传入 null 时返回 null
     */
    public String encryptJson(String value) {
        if (value == null) return null;
        JSONObject envelope = new JSONObject();
        envelope.put(JSON_KEY, cipher.encrypt(value));
        return envelope.toJSONString();
    }

    /**
     * 识别仅含凭据密文字段且值为字符串的对象，内容有效性还需解密验证。
     *
     * @param value 数据库读取的 JSON 值
     * @return 符合密文对象外形时为 true
     */
    public boolean isEncryptedJson(String value) {
        if (value == null || !JSON.isValidObject(value)) return false;
        JSONObject object = JSON.parseObject(value);
        return object.size() == 1 && object.get(JSON_KEY) instanceof String;
    }

    /**
     * 检查存储封装并解密凭据配置，尚未迁移的原文直接报错。
     *
     * @param value 受保护 JSON 列中的文本
     * @return 还原的配置 JSON，null 保持为空
     */
    public String decryptJson(String value) {
        if (value == null) return null;
        if (!isEncryptedJson(value)) throw new IllegalArgumentException("敏感配置尚未完成加密迁移");
        return cipher.decrypt(JSON.parseObject(value).getString(JSON_KEY));
    }
}
