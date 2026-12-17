package com.hengshucredit.rule.server.auth;

import jakarta.annotation.PostConstruct;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.List;

/** 在 Mapper 和业务缓存初始化前，将历史凭据转换为加密存储。遇到密文损坏或旧密钥缺失时停止启动，避免按明文重复加密。 */
@Component
@DependsOn("initialDataInitializer")
public class CredentialStorageMigration {
    /**
     * 固定的迁移范围，逐表选择文本或 JSON 凭据转换。
     *
     * @param table 程序登记的业务表名
     * @param json 是否使用 JSON 密文封装
     * @param names 该表受保护的列名集合
     */
    private record Columns(String table, boolean json, List<String> names) { }
    private static final List<Columns> TABLES = List.of(
            new Columns("rule_db_datasource", false, List.of("password", "ssh_password", "ssh_private_key", "ssh_passphrase")),
            new Columns("rule_sftp_datasource", false, List.of("password", "private_key", "passphrase", "known_hosts")),
            new Columns("rule_external_datasource", true, List.of("auth_config")),
            new Columns("rule_external_api_config", true, List.of("auth_api_config", "header_config", "async_callback_config")));
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final CredentialCipher cipher;
    private final StoredCredentialCodec codec;

    /**
     * 使用同一数据源建立查询工具和分批事务，绑定两种凭据转换方式。
     *
     * @param dataSource 业务表所在数据源
     * @param cipher 文本凭据加解密器
     * @param codec JSON 凭据封装及还原工具
     */
    public CredentialStorageMigration(DataSource dataSource, CredentialCipher cipher, StoredCredentialCodec codec) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.cipher = cipher;
        this.codec = codec;
    }

    /** 启动时先检查并按需扩大文本凭据列，再按主键分批执行迁移，每批使用独立事务。 */
    @PostConstruct
    public void migrate() {
        for (Columns columns : TABLES) {
            // Base64/GCM expansion must not truncate former maximum-length passwords or private keys.
            if (!columns.json()) for (String column : columns.names()) {
                String type = jdbc.queryForObject("SELECT DATA_TYPE FROM information_schema.COLUMNS "
                        + "WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? AND COLUMN_NAME=?", String.class, columns.table(), column);
                if (!"longtext".equalsIgnoreCase(type)) jdbc.execute("ALTER TABLE `" + columns.table()
                        + "` MODIFY COLUMN `" + column + "` LONGTEXT DEFAULT NULL COMMENT '连接凭据的 AES-GCM 密文'");
            }
            long cursor = 0;
            while (true) {
                long after = cursor;
                Long next = transaction.execute(status -> migrateBatch(columns, after));
                if (next == null) break;
                cursor = next;
            }
        }
    }

    /**
     * 从游标之后锁定至多 200 行。已有密文仅试解密校验，历史原文加密后按主键写回。
     *
     * @param columns 目标表及凭据列白名单
     * @param cursor 上一批已处理的最大主键
     * @return 本批最后一行的主键，已无数据时为空
     */
    private Long migrateBatch(Columns columns, long cursor) {
        String names = columns.names().stream().map(name -> "`" + name + "`").collect(java.util.stream.Collectors.joining(","));
        var rows = jdbc.queryForList("SELECT id," + names + " FROM `" + columns.table() + "` WHERE id>? ORDER BY id LIMIT 200 FOR UPDATE", cursor);
        if (rows.isEmpty()) return null;
        for (var row : rows) for (String column : columns.names()) {
            Object raw = row.get(column);
            if (raw == null) continue;
            String value = raw instanceof byte[] bytes ? new String(bytes, java.nio.charset.StandardCharsets.UTF_8) : raw.toString();
            boolean encrypted = columns.json() ? codec.isEncryptedJson(value) : value.startsWith("v1:");
            if (encrypted) {
                // An unknown key or damaged ciphertext must never be re-encrypted as if it were plaintext.
                if (columns.json()) codec.decryptJson(value); else cipher.decrypt(value);
            } else {
                String stored = columns.json() ? codec.encryptJson(value) : cipher.encrypt(value);
                jdbc.update("UPDATE `" + columns.table() + "` SET `" + column + "`=? WHERE id=?", stored, row.get("id"));
            }
        }
        return ((Number) rows.get(rows.size() - 1).get("id")).longValue();
    }
}
