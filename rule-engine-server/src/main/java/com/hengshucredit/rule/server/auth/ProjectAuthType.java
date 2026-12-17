package com.hengshucredit.rule.server.auth;

/** 汇集项目令牌、长期凭据及部署签名使用的类型编码，供鉴权分派与日志记录共用。 */
public final class ProjectAuthType {
    public static final String LEGACY_TOKEN = "LEGACY_TOKEN";
    public static final String API_KEY = "API_KEY";
    public static final String BASIC = "BASIC";
    public static final String HMAC_SHA256 = "HMAC_SHA256";
    public static final String BEARER_TOKEN = "BEARER_TOKEN";
    public static final String GLOBAL_KEY = "GLOBAL_KEY";

    /** 仅通过静态常量引用鉴权类型。 */
    private ProjectAuthType() {
    }
}
