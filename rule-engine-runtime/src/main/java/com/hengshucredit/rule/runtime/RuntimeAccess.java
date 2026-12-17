package com.hengshucredit.rule.runtime;

import com.hengshucredit.rule.client.auth.ClientAuthConfig;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import org.springframework.core.env.Environment;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * 校验进入独立运行时的请求。RUNTIME_ACCESS_TOKEN 用于下游业务调用，
 * SDK 向服务端拉取规则使用另一套上游身份，二者应分别管理。
 */
final class RuntimeAccess {
    private final List<String> allowedCodes;
    private final boolean global;
    private final byte[] authorization;

    /**
     * 启动时读取规则范围并预生成用于比对的 Bearer 请求头。
     *
     * @param env 提供接入令牌和上游鉴权方式的运行环境
     * @throws IllegalArgumentException 令牌过短或配置值不合法
     */
    RuntimeAccess(Environment env) {
        allowedCodes = RuntimeConfiguration.allowedCodes(env);
        global = ClientAuthConfig.GLOBAL_KEY.equalsIgnoreCase(env.getProperty("RULE_AUTH_TYPE", ClientAuthConfig.LEGACY_TOKEN));
        String token = RuntimeConfiguration.required(env, "RUNTIME_ACCESS_TOKEN");
        if (token.length() < 32) throw new IllegalArgumentException("RUNTIME_ACCESS_TOKEN 至少 32 位");
        authorization = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 在执行规则或操作订单之前比对完整的接入凭据。
     *
     * @param header 请求中的 Authorization 值，缺失时传空串
     * @throws PlatformException 令牌不匹配，状态为 TOKEN_INVALID
     */
    void authenticate(String header) {
        if (!MessageDigest.isEqual(authorization, header.getBytes(StandardCharsets.UTF_8))) {
            throw new PlatformException(PlatformCode.TOKEN_INVALID, "接入令牌无效");
        }
    }

    /**
     * 项目方式限制允许的规则编码。全局密钥方式免查此列表，仍须先完成接入令牌验证。
     *
     * @param rule 执行请求或订单回执中的规则编码，区分大小写
     * @throws PlatformException 项目方式下规则未列入允许范围
     */
    void authorize(String rule) {
        if (!global && !allowedCodes.contains(rule)) {
            throw new PlatformException(PlatformCode.PRODUCT_UNAUTHORIZED, "规则不在允许执行的列表中");
        }
    }
}
