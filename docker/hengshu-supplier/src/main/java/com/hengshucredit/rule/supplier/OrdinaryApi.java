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

    private OrdinaryApi(SupplierContext ctx) throws IOException {
        this.ctx = ctx;
        try (var input =
                Objects.requireNonNull(
                        getClass().getResourceAsStream("/ordinary-responses.json"))) {
            scenarios = ctx.json().readValue(input, new TypeReference<>() {});
        }
    }

    static void register(HttpServer server, SupplierContext ctx) throws Exception {
        OrdinaryApi api = new OrdinaryApi(ctx);
        server.createContext("/oauth/token", x -> api.handle(x, "income", true));
        server.createContext("/credit/login", x -> api.handle(x, "credit", true));
        for (String source : api.scenarios.keySet()) {
            server.createContext("/data/" + source, x -> api.handle(x, source, false));
        }
    }

    private static class Invalid extends RuntimeException {
        private final int status;

        Invalid(int status, String code) {
            super(code);
            this.status = status;
        }
    }

    private static void require(boolean ok, int status, String code) {
        if (!ok) throw new Invalid(status, code);
    }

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

    private static String string(Map<String, Object> body, String key) {
        return body.get(key) instanceof String value ? value : "";
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] mac(String key, String text) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(bytes(key), "HmacSHA256"));
        return mac.doFinal(bytes(text));
    }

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

    private String tokenSignature(String tenant, String source, String claims)
            throws GeneralSecurityException {
        return HexFormat.of()
                .formatHex(
                        mac(
                                ctx.secret(tenant, "receipt"),
                                "session\n" + tenant + "\n" + source + "\n" + claims));
    }

    private boolean validSession(String tenant, String source, String token)
            throws GeneralSecurityException {
        if (!token.matches("[0-9]{10}\\.[0-9a-f-]{36}\\.[0-9a-f]{64}")) return false;
        String[] parts = token.split("\\.");
        long expires = Long.parseLong(parts[0]);
        return expires > Instant.now().getEpochSecond()
                && SupplierHttp.equal(
                        tokenSignature(tenant, source, parts[0] + "." + parts[1]), parts[2]);
    }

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

    private record Receipt(String id, boolean billable, Map<String, Object> payload) {}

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
