package com.hengshucredit.rule.runtime;

import com.hengshucredit.rule.client.auth.ClientAuthConfig;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import org.springframework.core.env.Environment;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

final class RuntimeAccess {
    private final List<String> allowedCodes;
    private final boolean global;
    private final byte[] authorization;

    RuntimeAccess(Environment env) {
        allowedCodes = RuntimeConfiguration.allowedCodes(env);
        global = ClientAuthConfig.GLOBAL_KEY.equalsIgnoreCase(env.getProperty("RULE_AUTH_TYPE", ClientAuthConfig.LEGACY_TOKEN));
        String token = RuntimeConfiguration.required(env, "RUNTIME_ACCESS_TOKEN");
        if (token.length() < 32) throw new IllegalArgumentException("RUNTIME_ACCESS_TOKEN 至少 32 位");
        authorization = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
    }

    void authenticate(String header) {
        if (!MessageDigest.isEqual(authorization, header.getBytes(StandardCharsets.UTF_8))) {
            throw new PlatformException(PlatformCode.TOKEN_INVALID, "接入令牌无效");
        }
    }

    void authorize(String rule) {
        if (!global && !allowedCodes.contains(rule)) {
            throw new PlatformException(PlatformCode.PRODUCT_UNAUTHORIZED, "规则不在允许执行的列表中");
        }
    }
}
