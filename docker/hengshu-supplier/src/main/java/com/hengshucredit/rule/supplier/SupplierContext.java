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

/**
 * 管理本次供应商部署的机构身份、状态库连接和文件服务。仅初始化命令创建缺失的持久化密钥。
 */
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

    /**
     * 校验机构清单并按模式加载或初始化相互隔离的凭据、状态存储和文件服务。
     *
     * @param state 部署状态与凭据目录
     * @param inbox 上传收件根目录
     * @param reports 报告下载根目录
     * @param sftpPort SFTP 监听端口
     * @param tenants 逗号分隔的机构标识列表
     * @param provision 是否允许首次创建缺失身份
     * @throws Exception 配置非法、身份加载或密钥初始化失败
     */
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

    /**
     * 生成单机构所需的独立服务凭据及签名和加密密钥，通过临时文件原子保存。
     *
     * @param path 当前机构的身份文件路径
     * @throws Exception 密钥生成或文件写入失败
     */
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

    /**
     * 为独立服务身份生成随机口令。
     *
     * @return 32 个随机字节的无填充 URL 安全 Base64 文本
     */
    private static String password() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * 读取默认演示机构身份。
     *
     * @return 默认机构标识 demo
     */
    public String tenant() {
        return "demo";
    }

    /**
     * 枚举本机已加载的机构配置。
     *
     * @return 机构标识的只读集合
     */
    public Set<String> tenantIds() {
        return Set.copyOf(secrets.keySet());
    }

    /**
     * 兼容默认演示机构的凭据访问。
     *
     * @param name 机构凭据中的配置键
     * @return 默认机构对应的凭据值
     */
    public String secret(String name) {
        return secret(tenant(), name);
    }

    /**
     * 在指定机构作用域内读取命名凭据，机构或键不存在时直接报错。
     *
     * @param tenant 已验证的机构标识
     * @param name 机构凭据中的配置键
     * @return 该机构的配置值，仅限内部使用
     */
    public String secret(String tenant, String name) {
        var entries = secrets.get(tenant);
        if (entries == null || !entries.containsKey(name))
            throw new IllegalArgumentException("Unknown credential");
        return entries.get(name);
    }

    /**
     * 按当前安装的状态库参数建立 MySQL 连接。
     *
     * @return 调用方负责关闭的独立数据库连接
     * @throws SQLException 无法建立状态库连接
     */
    public Connection db() throws SQLException {
        return DriverManager.getConnection(
                "jdbc:mysql://127.0.0.1:3306/hengshu_state?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC&connectTimeout=3000&socketTimeout=15000",
                "hs_state",
                dbPassword);
    }

    /**
     * 取得使用当前机构目录和主机密钥初始化的文件服务。
     *
     * @return 当前供应商实例的 SFTP 服务
     */
    public FileService files() {
        return files;
    }

    /**
     * 定位当前部署的状态与机构配置目录。
     *
     * @return 本机状态目录路径
     */
    public Path stateDir() {
        return state;
    }

    /**
     * 为各接口和数据库 JSON 列提供一致的序列化配置。
     *
     * @return 服务共享的对象映射器
     */
    public ObjectMapper json() {
        return JSON;
    }

    /**
     * 仅导出指定机构的接入端绑定。供应商解密、回执和内部文件读取凭据保留在服务内。
     *
     * @param tenant 已验证的机构标识
     * @return 供授权部署使用的 HTTP、SFTP 等接入配置，包含敏感值
     * @throws Exception 读取接入配置或生成主机指纹失败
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
