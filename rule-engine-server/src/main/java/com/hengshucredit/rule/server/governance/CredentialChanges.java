package com.hengshucredit.rule.server.governance;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * 凭据编辑的清除意图校验器。空白输入保留已存凭据，只有明确指定可清除的字段才执行清除。
 */
public final class CredentialChanges {
    public static final String CLEAR_FIELD = "clearCredentials";
    public static final Set<String> DATABASE_FIELDS = Set.of("password", "sshPassword", "sshPrivateKey", "sshPassphrase");
    public static final Set<String> SFTP_FIELDS = Set.of("password", "privateKey", "passphrase", "knownHosts");

    /**
     * 限制实例化，凭据清除请求共用静态校验入口。
     */
    private CredentialChanges() { }

    /**
     * 校验显式清除的凭据字段，拒绝未知字段或同时提供替换值。
     *
     * @param raw 原始清除字段列表
     * @param allowed 允许清除的凭据字段集合
     * @param suppliedValue 读取同名替换值的函数
     * @return 去重后的清除字段集合，未指定时为空
     */
    public static Set<String> clearFields(Object raw, Set<String> allowed, Function<String, Object> suppliedValue) {
        if (raw == null) return Set.of();
        if (!(raw instanceof List<?> fields)) throw new IllegalArgumentException("待清除凭据必须为字段列表");
        Set<String> result = new LinkedHashSet<>();
        for (Object item : fields) {
            if (!(item instanceof String field) || !allowed.contains(field))
                throw new IllegalArgumentException("不能清除非凭据字段");
            Object value = suppliedValue.apply(field);
            if (value != null && !value.toString().isBlank())
                throw new IllegalArgumentException("同一凭据不能同时替换和清除: " + field);
            result.add(field);
        }
        return result;
    }
}
