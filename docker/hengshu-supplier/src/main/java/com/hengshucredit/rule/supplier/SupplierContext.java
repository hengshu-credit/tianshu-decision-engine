package com.hengshucredit.rule.supplier;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.digest.BuiltinDigests;
import org.apache.sshd.common.keyprovider.FileKeyPairProvider;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Installation-specific identities. Only the provision process creates persistent keys. */
public final class SupplierContext {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final List<String> ORDINARY =
            List.of("court", "black", "late", "income", "credit", "multi", "fraud");
    private static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {};
    private final Path state;
    private final Map<String, Map<String, String>> secrets;
    private final String dbPassword;
    private final FileService files;

    SupplierContext(
            Path state, Path inbox, Path reports, int sftpPort, String tenants, boolean provision)
            throws Exception {
        this.state = state;
        this.secrets = new LinkedHashMap<>();
        for (String field : tenants.split(",", -1)) {
            String tenant = field.trim();
            if (!tenant.matches("[a-z][a-z0-9-]{0,31}") || secrets.containsKey(tenant)) {
                throw new IllegalArgumentException(
                        "Invalid or duplicate tenant in SUPPLIER_TENANTS");
            }
            Path path = state.resolve(tenant + ".json");
            if (provision && !Files.exists(path)) createIdentity(path);
            secrets.put(tenant, Map.copyOf(JSON.readValue(path.toFile(), STRINGS)));
        }
        if (!secrets.containsKey(tenant()))
            throw new IllegalArgumentException("The demo institution must be configured");
        this.dbPassword = Files.readString(state.resolve("db_state")).strip();
        Path hostKey = state.resolve("sftp-host-key");
        if (provision && !Files.exists(hostKey)) {
            Path pending = Files.createTempDirectory(state, ".host-").resolve("key");
            try {
                var generator = new SimpleGeneratorHostKeyProvider(pending);
                generator.setAlgorithm("EC");
                if (generator.loadKeys(null).isEmpty())
                    throw new IllegalStateException("Failed to generate SFTP host key");
                Files.move(pending, hostKey, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(pending);
                Files.deleteIfExists(pending.getParent());
            }
        }
        files = new FileService(this, inbox, reports, new FileKeyPairProvider(hostKey), sftpPort);
    }

    private static void createIdentity(Path path) throws Exception {
        var generated = new LinkedHashMap<String, String>();
        for (String key :
                List.of("pboc", "receipt", "sftp_upload", "sftp_reader", "sftp_reports")) {
            generated.put(key, password());
        }
        for (String key : ORDINARY) generated.put(key, password());
        var rsa = KeyPairGenerator.getInstance("RSA");
        rsa.initialize(3072);
        for (String use : List.of("sign", "encrypt")) {
            var pair = rsa.generateKeyPair();
            generated.put(
                    "fraud_" + use + "_private",
                    Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()));
            generated.put(
                    "fraud_" + use + "_public",
                    Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()));
        }
        Path pending = Files.createTempFile(path.getParent(), ".identity-", ".tmp");
        try {
            JSON.writeValue(pending.toFile(), generated);
            Files.move(pending, path, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private static String password() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public String tenant() {
        return "demo";
    }

    public Set<String> tenantIds() {
        return Set.copyOf(secrets.keySet());
    }

    public String secret(String name) {
        return secret(tenant(), name);
    }

    public String secret(String tenant, String name) {
        var entries = secrets.get(tenant);
        if (entries == null || !entries.containsKey(name))
            throw new IllegalArgumentException("Unknown credential");
        return entries.get(name);
    }

    public Connection db() throws SQLException {
        return DriverManager.getConnection(
                "jdbc:mysql://127.0.0.1:3306/hengshu_state?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC&connectTimeout=3000&socketTimeout=15000",
                "hs_state",
                dbPassword);
    }

    public FileService files() {
        return files;
    }

    public Path stateDir() {
        return state;
    }

    public ObjectMapper json() {
        return JSON;
    }

    /**
     * Export only operator bindings. Supplier decryption, receipt, and internal reader keys stay
     * private.
     */
    Map<String, Object> bindings(String tenant) throws Exception {
        var values = new LinkedHashMap<String, Object>();
        String host = "hengshu-supplier";
        values.put("tenant", tenant);
        values.put("pboc", secret(tenant, "pboc"));
        values.put(
                "pboc_username", tenant.equals(tenant()) ? "pboc_client" : tenant + "_pboc_client");
        values.put("http_url", "http://" + host + ":28084");
        values.put("sftp_host", host);
        values.put("sftp_port", files.port());
        values.put("sftp_username", tenant + "_reports");
        values.put("sftp_password", secret(tenant, "sftp_reports"));
        values.put("sftp_upload_username", tenant + "_upload");
        values.put("sftp_upload_password", secret(tenant, "sftp_upload"));
        var publicKey = files.hostKey();
        String publicLine = PublicKeyEntry.toString(publicKey);
        values.put(
                "sftp_host_fingerprint", KeyUtils.getFingerPrint(BuiltinDigests.sha256, publicKey));
        values.put("sftp_host_key", publicLine);
        values.put("sftp_known_hosts", "[" + host + "]:" + files.port() + " " + publicLine);
        for (String key : ORDINARY) values.put(key, secret(tenant, key));
        values.put("fraud_sign_private", secret(tenant, "fraud_sign_private"));
        values.put("fraud_encrypt_public", secret(tenant, "fraud_encrypt_public"));
        if (tenant.equals(tenant())) {
            values.put("db_host", host);
            values.put("db_port", 3306);
            values.put("db_database", "hengshu_demo");
            values.put("db_username", "hs_demo_ro");
            values.put("db_ro", Files.readString(state.resolve("db_ro")).strip());
        }
        return values;
    }
}
