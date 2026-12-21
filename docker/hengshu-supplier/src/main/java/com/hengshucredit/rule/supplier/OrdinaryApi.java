package com.hengshucredit.rule.supplier;

import com.fasterxml.jackson.core.type.TypeReference;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 普通外数模拟接口，依据机构与来源执行认证、选择响应场景，并保存可幂等复用的计费回执。
 */
final class OrdinaryApi {
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};
    private static final List<String> INPUTS =
            List.of("name", "idcard_no", "mobile_no", "request_id");
    private static final Set<String> CONTAINS = Set.of("income", "fraud", "credit");
    private static final Map<String, String> HIT_FLAGS =
            Map.of(
                    "court",
                    "matched",
                    "black",
                    "isHitData",
                    "income",
                    "found",
                    "credit",
                    "available",
                    "fraud",
                    "matched",
                    "multi",
                    "available");
    private static final int SESSION_SECONDS = 300;
    private static final String COOKIE = "hscredit_session=";
    private final SupplierContext ctx;
    private final Map<String, Map<String, Map<String, Object>>> scenarios;

    /**
     * 装载普通外数接口的模拟响应场景。
     *
     * @param ctx 供应商服务运行上下文
     * @throws IOException 读取内置场景 JSON 失败
     */
    private OrdinaryApi(SupplierContext ctx) throws IOException {
        this.ctx = ctx;
        try (var input =
                Objects.requireNonNull(
                        getClass().getResourceAsStream("/ordinary-responses.json"))) {
            scenarios = ctx.json().readValue(input, new TypeReference<>() {});
        }
    }

    /**
     * 注册认证入口和按场景清单开放的数据查询路径。
     *
     * @param server 接收接口路由的HTTP服务
     * @param ctx 供应商服务运行上下文
     * @throws Exception 加载响应配置或注册接口失败
     */
    static void register(HttpServer server, SupplierContext ctx) throws Exception {
        OrdinaryApi api = new OrdinaryApi(ctx);
        SupplierHttp.register(server, "/oauth/token", x -> api.handle(x, "income", true));
        SupplierHttp.register(server, "/credit/login", x -> api.handle(x, "credit", true));
        for (String source : api.scenarios.keySet()) {
            SupplierHttp.register(server, "/data/" + source, x -> api.handle(x, source, false));
        }
    }

    /**
     * 表示普通外数请求可以直接反馈给客户端的校验错误，保留对应的 HTTP 状态。
     */
    private static class Invalid extends RuntimeException {
        private final int status;

        /**
         * 保存可直接返回给调用方的模拟接口拒绝状态与错误标识。
         *
         * @param status 本次HTTP响应状态码
         * @param code 返回调用方的受控错误码
         */
        Invalid(int status, String code) {
            super(code);
            this.status = status;
        }
    }

    /**
     * 将未通过的协议条件转换为指定 HTTP 错误。
     *
     * @param ok 调用是否符合当前约束
     * @param status 本次HTTP响应状态码
     * @param code 返回调用方的受控错误码
     */
    private static void require(boolean ok, int status, String code) {
        if (!ok) throw new Invalid(status, code);
    }

    /**
     * 校验请求路径、方法、机构和来源身份，认证请求签发会话，业务查询返回带计费标记的幂等回执。
     *
     * @param x 当前HTTP请求与响应上下文
     * @param source 模拟接口来源标识
     * @param login 是否进入登录或令牌签发分支
     * @throws IOException 无法写出接口响应
     */
    private void handle(HttpExchange x, String source, boolean login) throws IOException {
        try {
            require(
                    x.getHttpContext().getPath().equals(x.getRequestURI().getRawPath()),
                    404,
                    "UNKNOWN_PATH");
            require("POST".equals(x.getRequestMethod()), 405, "METHOD_NOT_ALLOWED");
            Map<String, Object> body = SupplierHttp.body(x, ctx);
            String tenantHeader = x.getRequestHeaders().getFirst("X-Supplier-Tenant");
            String tenant = Objects.requireNonNullElse(tenantHeader, ctx.tenant());
            if ("fraud".equals(source)) {
                tenant = string(body, "tenant");
                require(
                        tenantHeader == null || tenantHeader.equals(tenant),
                        401,
                        "INVALID_SIGNATURE");
            }
            require(ctx.tenantIds().contains(tenant), 401, "INVALID_CREDENTIALS");
            Map<String, ?> response;
            if (login) {
                response = login(x, source, tenant, body);
            } else {
                String nonce = null;
                if ("fraud".equals(source)) {
                    nonce = string(body, "nonce");
                    body = decryptFraud(tenant, body);
                } else if ("multi".equals(source)) {
                    nonce = verifyMulti(x, tenant, body);
                } else {
                    require(authenticated(x, source, tenant), 401, "INVALID_CREDENTIALS");
                }
                var input = new LinkedHashMap<String, String>();
                for (String field : INPUTS) {
                    String value = string(body, field);
                    require(
                            !value.isBlank()
                                    && value.length() <= 128
                                    && value.codePoints().noneMatch(Character::isISOControl),
                            400,
                            "INVALID_INPUT");
                    input.put(field, value);
                }
                String key = x.getRequestHeaders().getFirst("Idempotency-Key");
                if (key == null) key = nonce == null ? UUID.randomUUID().toString() : nonce;
                require(key.matches("[A-Za-z0-9._:-]{1,160}"), 400, "INVALID_IDEMPOTENCY_KEY");
                var receipt = query(tenant, source, key, nonce, input);
                x.getResponseHeaders().set("X-Supplier-Receipt", receipt.id());
                x.getResponseHeaders()
                        .set("X-Supplier-Billable", Boolean.toString(receipt.billable()));
                response = receipt.payload();
            }
            SupplierHttp.send(x, ctx, 200, response);
        } catch (Invalid e) {
            SupplierHttp.send(x, ctx, e.status, Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            SupplierHttp.send(x, ctx, 400, Map.of("error", "INVALID_REQUEST"));
        } catch (SQLException | GeneralSecurityException e) {
            SupplierHttp.send(x, ctx, 503, Map.of("error", "SUPPLIER_UNAVAILABLE"));
        } catch (IOException e) {
            if (x.getResponseCode() < 0)
                SupplierHttp.send(x, ctx, 503, Map.of("error", "SUPPLIER_UNAVAILABLE"));
        } finally {
            x.close();
        }
    }

    /**
     * 从请求取出文本字段，非字符串输入按未提供处理。
     *
     * @param body 已解析的业务请求体
     * @param key 业务字段名
     * @return 原始字符串或空串
     */
    private static String string(Map<String, Object> body, String key) {
        return body.get(key) instanceof String value ? value : "";
    }

    /**
     * 将签名及摘要参与文本编码为 UTF-8。
     *
     * @param text 待编码文本
     * @return 原始字节序列
     */
    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 为普通接口认证或回执计算 HMAC-SHA256。
     *
     * @param key 本机构对应的用途密钥
     * @param text 规范化签名原文
     * @return 原始认证码字节
     * @throws GeneralSecurityException 运行环境无法完成认证所需的密码运算
     */
    private static byte[] mac(String key, String text) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(bytes(key), "HmacSHA256"));
        return mac.doFinal(bytes(text));
    }

    /**
     * 核验 OAuth 客户端或信用查询账户后签发限时令牌或只读会话 Cookie。
     *
     * @param x 当前HTTP请求与响应上下文
     * @param source 模拟接口来源标识
     * @param tenant 已验证的机构标识
     * @param body 已解析的业务请求体
     * @return 认证结果及有效秒数
     * @throws GeneralSecurityException 运行环境无法完成认证所需的密码运算
     */
    private Map<String, Object> login(
            HttpExchange x, String source, String tenant, Map<String, Object> body)
            throws GeneralSecurityException {
        if (source.equals("income")) {
            require(
                    "client_credentials".equals(body.get("grant_type"))
                            && "income_client".equals(body.get("client_id"))
                            && SupplierHttp.equal(
                                    ctx.secret(tenant, source), string(body, "client_secret")),
                    401,
                    "INVALID_CLIENT");
        } else {
            require(
                    "credit_client".equals(body.get("username"))
                            && SupplierHttp.equal(
                                    ctx.secret(tenant, source), string(body, "password")),
                    401,
                    "INVALID_LOGIN");
        }
        String claims =
                (Instant.now().getEpochSecond() + SESSION_SECONDS) + "." + UUID.randomUUID();
        String token = claims + "." + tokenSignature(tenant, source, claims);
        if (source.equals("income")) {
            return Map.of(
                    "access_token", token, "expires_in", SESSION_SECONDS, "token_type", "Bearer");
        }
        x.getResponseHeaders()
                .set(
                        "Set-Cookie",
                        COOKIE
                                + token
                                + "; HttpOnly; SameSite=Strict; Max-Age=300; Path=/data/credit");
        return Map.of("cookie", COOKIE + token, "expires_in", SESSION_SECONDS);
    }

    /**
     * 将会话的机构、接口和到期声明绑定到同一签名。
     *
     * @param tenant 已验证的机构标识
     * @param source 模拟接口来源标识
     * @param claims 到期秒数与会话随机标识
     * @return 小写十六进制会话签名
     * @throws GeneralSecurityException 运行环境无法完成认证所需的密码运算
     */
    private String tokenSignature(String tenant, String source, String claims)
            throws GeneralSecurityException {
        return HexFormat.of()
                .formatHex(
                        mac(
                                ctx.secret(tenant, "receipt"),
                                "session\n" + tenant + "\n" + source + "\n" + claims));
    }

    /**
     * 核对会话格式、到期时间和机构专属签名。
     *
     * @param tenant 已验证的机构标识
     * @param source 模拟接口来源标识
     * @param token 收到的短期会话令牌
     * @return 令牌可在当前接口使用时为 true
     * @throws GeneralSecurityException 运行环境无法完成认证所需的密码运算
     */
    private boolean validSession(String tenant, String source, String token)
            throws GeneralSecurityException {
        if (!token.matches("[0-9]{10}\\.[0-9a-f-]{36}\\.[0-9a-f]{64}")) return false;
        String[] parts = token.split("\\.");
        long expires = Long.parseLong(parts[0]);
        return expires > Instant.now().getEpochSecond()
                && SupplierHttp.equal(
                        tokenSignature(tenant, source, parts[0] + "." + parts[1]), parts[2]);
    }

    /**
     * 按普通外数来源选择项目约定的认证方式。
     *
     * @param x 当前HTTP请求与响应上下文
     * @param source 模拟接口来源标识
     * @param tenant 已验证的机构标识
     * @return 请求凭据与当前机构及接口匹配时为 true
     * @throws GeneralSecurityException 运行环境无法完成认证所需的密码运算
     */
    private boolean authenticated(HttpExchange x, String source, String tenant)
            throws GeneralSecurityException {
        var headers = x.getRequestHeaders();
        String auth = Objects.toString(headers.getFirst("Authorization"), "");
        return switch (source) {
            case "court" ->
                    SupplierHttp.basicUser(x, "court_client", ctx.secret(tenant, source)) != null;
            case "black" -> SupplierHttp.equal(auth, "Bearer " + ctx.secret(tenant, source));
            case "late" ->
                    SupplierHttp.equal(
                            headers.getFirst("X-Supplier-Key"), ctx.secret(tenant, source));
            case "income" ->
                    auth.startsWith("Bearer ") && validSession(tenant, source, auth.substring(7));
            case "credit" -> {
                String cookie =
                        Arrays.stream(Objects.toString(headers.getFirst("Cookie"), "").split(";"))
                                .map(String::strip)
                                .filter(c -> c.startsWith(COOKIE))
                                .findFirst()
                                .orElse(COOKIE);
                yield validSession(tenant, source, cookie.substring(COOKIE.length()));
            }
            default -> false;
        };
    }

    /**
     * 核对签名时间是否在允许窗口内，同时限制一次性标识的格式。
     *
     * @param ts 请求毫秒时间戳文本
     * @param nonce 本次签名请求的随机标识
     */
    private static void checkSigningTime(String ts, String nonce) {
        require(
                ts != null
                        && ts.matches("[0-9]{13}")
                        && Math.abs(System.currentTimeMillis() - Long.parseLong(ts)) <= 90_000
                        && nonce != null
                        && nonce.matches("[a-zA-Z0-9_-]{16,80}"),
                401,
                "INVALID_SIGNATURE");
    }

    /**
     * 对多头查询按约定字段顺序复核请求签名，供事务继续绑定防重放标识。
     *
     * @param x 当前HTTP请求与响应上下文
     * @param tenant 已验证的机构标识
     * @param body 已解析的业务请求体
     * @return 已通过校验的随机标识
     * @throws GeneralSecurityException 运行环境无法完成认证所需的密码运算
     */
    private String verifyMulti(HttpExchange x, String tenant, Map<String, Object> body)
            throws GeneralSecurityException {
        var headers = x.getRequestHeaders();
        String ts = headers.getFirst("X-Request-Time");
        String nonce = headers.getFirst("X-Request-Nonce");
        checkSigningTime(ts, nonce);
        String signed =
                String.join(
                        "\n",
                        "POST",
                        "/data/multi",
                        ts,
                        nonce,
                        string(body, "name"),
                        string(body, "idcard_no"),
                        string(body, "mobile_no"),
                        string(body, "request_id"));
        String expected =
                Base64.getEncoder().encodeToString(mac(ctx.secret(tenant, "multi"), signed));
        require(
                SupplierHttp.equal(headers.getFirst("X-Request-Signature"), expected),
                401,
                "INVALID_SIGNATURE");
        return nonce;
    }

    /**
     * 先核对模拟欺诈请求的签名及机构身份，再解码业务正文并校验内外请求号一致。
     *
     * @param tenant 已验证的机构标识
     * @param envelope 含机构、请求号和受保护正文的请求对象
     * @return 通过检查的业务字段
     * @throws GeneralSecurityException 运行环境无法完成认证所需的密码运算
     */
    private Map<String, Object> decryptFraud(String tenant, Map<String, Object> envelope)
            throws GeneralSecurityException {
        String request = string(envelope, "request_id");
        String ts = string(envelope, "timestamp");
        String nonce = string(envelope, "nonce");
        String encoded = string(envelope, "ciphertext");
        checkSigningTime(ts, nonce);
        require(
                envelope.keySet()
                                .equals(
                                        Set.of(
                                                "tenant",
                                                "request_id",
                                                "timestamp",
                                                "nonce",
                                                "ciphertext",
                                                "signature"))
                        && !request.isBlank()
                        && request.length() <= 128
                        && !encoded.isEmpty()
                        && encoded.length() <= 8192,
                401,
                "INVALID_SIGNATURE");
        String digest =
                HexFormat.of()
                        .formatHex(MessageDigest.getInstance("SHA-256").digest(bytes(encoded)));
        String signed =
                String.join("\n", "POST", "/data/fraud", tenant, request, ts, nonce, digest);
        var factory = KeyFactory.getInstance("RSA");
        var decoder = Base64.getDecoder();
        var publicKey =
                factory.generatePublic(
                        new X509EncodedKeySpec(
                                decoder.decode(ctx.secret(tenant, "fraud_sign_public"))));
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(publicKey);
        verifier.update(bytes(signed));
        try {
            require(
                    verifier.verify(decoder.decode(string(envelope, "signature"))),
                    401,
                    "INVALID_SIGNATURE");
        } catch (java.security.SignatureException | IllegalArgumentException e) {
            throw new Invalid(401, "INVALID_SIGNATURE");
        }

        var privateKey =
                (RSAPrivateKey)
                        factory.generatePrivate(
                                new PKCS8EncodedKeySpec(
                                        decoder.decode(
                                                ctx.secret(tenant, "fraud_encrypt_private"))));
        int blockSize = (privateKey.getModulus().bitLength() + 7) / 8;
        var cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.DECRYPT_MODE, privateKey);
        try {
            byte[] encrypted = decoder.decode(encoded);
            require(
                    encrypted.length > 0 && encrypted.length % blockSize == 0,
                    400,
                    "INVALID_ENVELOPE");
            var plain = new ByteArrayOutputStream();
            for (int start = 0; start < encrypted.length; start += blockSize) {
                plain.writeBytes(cipher.doFinal(encrypted, start, blockSize));
            }
            Map<String, Object> business =
                    ctx.json()
                            .readerFor(MAP)
                            .with(
                                    com.fasterxml.jackson.databind.DeserializationFeature
                                            .FAIL_ON_TRAILING_TOKENS)
                            .with(
                                    com.fasterxml.jackson.core.JsonParser.Feature
                                            .STRICT_DUPLICATE_DETECTION)
                            .readValue(plain.toByteArray());
            require(
                    business != null && request.equals(business.get("request_id")),
                    400,
                    "INVALID_ENVELOPE");
            return business;
        } catch (GeneralSecurityException | IOException | IllegalArgumentException invalid) {
            throw new Invalid(400, "INVALID_ENVELOPE");
        }
    }

    /**
     * 同机构、接口及幂等键下已确认的查询回执。
     *
     * @param id 由供应商生成的回执标识
     * @param billable 本次是否计费
     * @param payload 重试时沿用的原始业务响应
     */
    private record Receipt(String id, boolean billable, Map<String, Object> payload) {}

    /**
     * 按机构、接口及幂等键持久化模拟结果，重试时核对输入摘要并返回原回执。
     *
     * @param tenant 已验证的机构标识
     * @param source 模拟接口来源标识
     * @param key 幂等请求键
     * @param nonce 本次签名请求的随机标识
     * @param input 已校验并整理的业务输入
     * @return 包含唯一标识、计费标志与输出的回执
     * @throws SQLException 写入或查询回执失败
     * @throws IOException 业务结果序列化或反序列化失败
     * @throws GeneralSecurityException 运行环境无法完成认证所需的密码运算
     */
    private Receipt query(
            String tenant, String source, String key, String nonce, Map<String, String> input)
            throws SQLException, GeneralSecurityException, IOException {
        String digest =
                HexFormat.of()
                        .formatHex(
                                mac(
                                        ctx.secret(tenant, "receipt"),
                                        ctx.json().writeValueAsString(input)));
        Map<String, Object> result = outcome(source, input.get("request_id"));
        boolean billable =
                source.equals("late") || Boolean.TRUE.equals(result.get(HIT_FLAGS.get(source)));
        try (Connection db = ctx.db()) {
            // Prune in autocommit so expiry-range locks do not span a new nonce insertion.
            if (nonce != null) {
                try (var prune = db.createStatement()) {
                    prune.executeUpdate(
                            "DELETE FROM ordinary_signed_nonce WHERE expires_at < CURRENT_TIMESTAMP"
                                + " LIMIT 64");
                }
            }
            db.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            db.setAutoCommit(false);
            try {
                if (nonce != null) bindNonce(db, tenant, source, nonce, key);
                // The duplicate path waits on the unique index until the first transaction commits.
                try (var insert =
                        db.prepareStatement(
                                """
INSERT INTO ordinary_receipt
(tenant_id,api_code,idempotency_key,input_digest,receipt_id,billable,payload) VALUES (?,?,?,?,?,?,?)
""")) {
                    insert.setString(1, tenant);
                    insert.setString(2, source);
                    insert.setString(3, key);
                    insert.setString(4, digest);
                    insert.setString(5, UUID.randomUUID().toString());
                    insert.setBoolean(6, billable);
                    insert.setString(7, ctx.json().writeValueAsString(result));
                    try {
                        insert.executeUpdate();
                    } catch (SQLException duplicate) {
                        if (duplicate.getErrorCode() != 1062) throw duplicate;
                    }
                }
                Receipt stored;
                try (var select =
                        db.prepareStatement(
                                """
SELECT input_digest, receipt_id, billable, payload FROM ordinary_receipt
WHERE tenant_id=? AND api_code=? AND idempotency_key=?
""")) {
                    select.setString(1, tenant);
                    select.setString(2, source);
                    select.setString(3, key);
                    try (var rows = select.executeQuery()) {
                        if (!rows.next()) throw new SQLException("Missing ordinary receipt");
                        require(
                                SupplierHttp.equal(digest, rows.getString(1)),
                                409,
                                "IDEMPOTENCY_CONFLICT");
                        stored =
                                new Receipt(
                                        rows.getString(2),
                                        rows.getBoolean(3),
                                        ctx.json().readValue(rows.getString(4), MAP));
                    }
                }
                db.commit();
                return stored;
            } catch (SQLException | IOException | RuntimeException failure) {
                db.rollback();
                throw failure;
            }
        }
    }

    /**
     * 在查询事务内将签名随机标识与幂等键绑定，阻止同一标识用于另一笔请求。
     *
     * @param db 当前供应商状态库连接
     * @param tenant 已验证的机构标识
     * @param source 模拟接口来源标识
     * @param nonce 本次签名请求的随机标识
     * @param key 幂等请求键
     * @throws SQLException 无法写入或锁读随机标识
     */
    private void bindNonce(Connection db, String tenant, String source, String nonce, String key)
            throws SQLException {
        try (var save =
                db.prepareStatement(
                        """
INSERT INTO ordinary_signed_nonce(tenant_id,api_code,nonce,idempotency_key,expires_at)
VALUES(?,?,?,?,DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 4 MINUTE))
ON DUPLICATE KEY UPDATE nonce=ordinary_signed_nonce.nonce
""")) {
            save.setString(1, tenant);
            save.setString(2, source);
            save.setString(3, nonce);
            save.setString(4, key);
            save.executeUpdate();
        }
        try (var read =
                db.prepareStatement(
                        """
SELECT idempotency_key FROM ordinary_signed_nonce WHERE tenant_id=? AND api_code=? AND nonce=? FOR UPDATE
""")) {
            read.setString(1, tenant);
            read.setString(2, source);
            read.setString(3, nonce);
            try (var rows = read.executeQuery()) {
                require(rows.next() && key.equals(rows.getString(1)), 401, "REPLAYED_SIGNATURE");
            }
        }
    }

    /**
     * 根据来源与请求号选择模拟场景，未匹配时使用该来源的默认响应。
     *
     * @param source 模拟接口来源标识
     * @param request 业务请求号
     * @return 配置文件中的模拟业务输出
     */
    private Map<String, Object> outcome(String source, String request) {
        var responses = scenarios.get(source);
        if (CONTAINS.contains(source)) {
            for (var entry : responses.entrySet()) {
                if (!entry.getKey().equals("default") && request.contains(entry.getKey()))
                    return entry.getValue();
            }
        }
        return responses.getOrDefault(request, responses.get("default"));
    }
}
