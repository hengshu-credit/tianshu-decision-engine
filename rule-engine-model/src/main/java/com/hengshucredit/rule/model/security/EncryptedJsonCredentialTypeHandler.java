package com.hengshucredit.rule.model.security;

import java.util.function.UnaryOperator;

/** 保留 JSON 列类型，存储的是带版本标记的密文对象。 */
public class EncryptedJsonCredentialTypeHandler extends EncryptedCredentialTypeHandler {
    /** 为 MyBatis 保留构造入口，尚未绑定 JSON 转换器时禁止读写非空凭据。 */
    public EncryptedJsonCredentialTypeHandler() { super(); }
    /**
     * 注册 JSON 凭据列的转换方式，复用父类的 JDBC 读写和空值处理。
     *
     * @param encrypt 将原始配置封装为含密文的 JSON 对象
     * @param decrypt 验证密文对象并还原配置文本
     */
    public EncryptedJsonCredentialTypeHandler(UnaryOperator<String> encrypt, UnaryOperator<String> decrypt) { super(encrypt, decrypt); }
}
