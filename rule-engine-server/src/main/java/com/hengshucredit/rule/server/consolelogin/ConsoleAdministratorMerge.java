package com.hengshucredit.rule.server.consolelogin;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.server.security.ConsolePermissionCodes;
import com.hengshucredit.rule.server.sftp.EngineSftpAccounts;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** 将历史重复超管合并为唯一身份，归档重复账户并保留原账户主键和业务归属名称，业务内容继续可追溯。 */
public final class ConsoleAdministratorMerge {
    private static final int ADMIN_SFTP_VERSION = 2;

    /** 仅通过静态入口执行账户兼容处理，不保存跨连接状态。 */
    private ConsoleAdministratorMerge() { }

    /**
     * 在独立事务中合并重复超管，保留当前权限目录。
     *
     * @param connection 当前业务数据库的 JDBC 连接
     * @throws SQLException 更新账户或授权记录失败
     */
    public static void consolidate(Connection connection) throws SQLException {
        consolidate(connection, false);
    }

    /**
     * 将超管身份整理和旧授权升级放在同一安全锁与事务中完成。
     *
     * @param connection 当前业务数据库的 JDBC 连接
     * @throws SQLException 更新账户或授权记录失败
     */
    public static void upgradeAuthorization(Connection connection) throws SQLException {
        consolidate(connection, true);
    }

    /**
     * 取得安全锁并按需合并和升级，成功提交，异常回滚，最后恢复连接原有设置。
     *
     * @param connection 当前业务数据库的 JDBC 连接
     * @param upgrade 是否同时执行历史授权目录升级
     * @throws SQLException 更新账户或授权记录失败
     */
    private static void consolidate(Connection connection, boolean upgrade) throws SQLException {
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            Long preferredId;
            int version;
            try (var statement = connection.prepareStatement("SELECT administrator_user_id,permission_catalog_version FROM console_security_lock WHERE id=1 FOR UPDATE");
                 var row = statement.executeQuery()) {
                if (!row.next()) throw new IllegalStateException("账户安全锁未初始化");
                long id = row.getLong(1); preferredId = row.wasNull() ? null : id;
                version = row.getInt(2);
            }
            Owner owner = mergeLocked(connection, preferredId);
            if (upgrade && version < ADMIN_SFTP_VERSION) {
                if (version < 1) resetLegacyGrants(connection, owner);
                provisionMissingAdministratorSftp(connection, owner);
                try (var mark = connection.prepareStatement("UPDATE console_security_lock SET permission_catalog_version=? WHERE id=1")) {
                    mark.setInt(1, ADMIN_SFTP_VERSION);
                    mark.executeUpdate();
                }
            }
            connection.commit();
        } catch (SQLException | RuntimeException error) { connection.rollback(); throw error; }
        finally { connection.setAutoCommit(autoCommit); }
    }

    /**
     * 仅补开旧版首次注册遗漏的账户。旧账户编辑也能关闭 SFTP，但只记录 ACCOUNT_UPDATE，
     * 无法确认是否主动关闭时保留原状。升级标记与开通同事务提交，之后撤销不会被重启覆盖。
     */
    private static void provisionMissingAdministratorSftp(Connection connection, Owner owner) {
        if (owner == null || !owner.active()) return;
        var db = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
        boolean missing = Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM console_security_audit_log WHERE user_id=? AND action='INITIALIZE_SUPER_ADMIN')
                   AND NOT EXISTS(SELECT 1 FROM engine_sftp_account WHERE account_id=?)
                   AND NOT EXISTS(SELECT 1 FROM console_security_audit_log WHERE user_id=?
                                  AND action IN ('SFTP_ACCESS_REVOKE','ACCOUNT_UPDATE'))
                """, Boolean.class, owner.id(), owner.id(), owner.id()));
        if (missing) new EngineSftpAccounts(db).configure(owner.id(), null, false);
    }

    /**
     * 在账户安全锁内一次性重建旧权限目录和授权，更新会话版本，仅为保留超管恢复完整范围。
     *
     * @param connection 当前业务数据库的 JDBC 连接
     * @param owner 合并后的主账户，尚无初始化账户时可为空
     * @throws SQLException 更新账户或授权记录失败
     */
    private static void resetLegacyGrants(Connection connection, Owner owner) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM console_user_project_permission");
            statement.executeUpdate("DELETE FROM console_user_project");
            statement.executeUpdate("DELETE FROM console_user_permission_override");
            statement.executeUpdate("DELETE FROM console_role_permission");
            statement.executeUpdate("DELETE FROM console_permission");
            statement.executeUpdate("DELETE FROM console_user_role WHERE role_id NOT IN (SELECT id FROM console_role WHERE role_code='SUPER_ADMIN')");
            statement.executeUpdate("UPDATE console_user SET permission_version=COALESCE(permission_version,0)+1, project_access_mode='SELECTED', global_accessible=0, global_editable=0");
        }
        try (var insert = connection.prepareStatement("""
                INSERT INTO console_permission(permission_code,permission_name,permission_group,permission_type,menu_path,sort_order)
                VALUES(?,?,?,?,?,?)
                """)) {
            for (var definition : ConsolePermissionCodes.catalog()) {
                insert.setString(1, definition.code());
                insert.setString(2, definition.name());
                insert.setString(3, definition.group());
                insert.setString(4, definition.type());
                insert.setString(5, definition.menuPath());
                insert.setInt(6, definition.sortOrder());
                insert.addBatch();
            }
            insert.executeBatch();
        }
        if (owner != null) {
            try (var restore = connection.prepareStatement("UPDATE console_user SET project_access_mode='ALL', global_accessible=1, global_editable=1 WHERE id=?")) {
                restore.setLong(1, owner.id());
                restore.executeUpdate();
            }
            try (var grant = connection.createStatement()) {
                grant.executeUpdate("""
                        INSERT INTO console_role_permission(role_id,permission_id,create_by)
                        SELECT r.id,p.id,'SYSTEM' FROM console_role r CROSS JOIN console_permission p WHERE r.role_code='SUPER_ADMIN'
                        """);
            }
        }
    }

    /**
     * 调用方须持有账户安全锁并负责事务提交或回滚。确定主超管，归档其余身份并撤销旧令牌。
     *
     * @param connection 当前业务数据库的 JDBC 连接
     * @param preferredId 控制行已登记的优先主账户主键
     * @return 保留的主账户，尚无候选时为空
     * @throws SQLException 更新账户或授权记录失败
     */
    static Owner mergeLocked(Connection connection, Long preferredId) throws SQLException {
        List<Owner> candidates = new ArrayList<>();
        try (var statement = connection.prepareStatement("""
                SELECT DISTINCT u.id,u.username,u.operator_name,u.status,u.registration_status
                FROM console_user u JOIN console_user_role ur ON ur.user_id=u.id
                JOIN console_role r ON r.id=ur.role_id
                WHERE r.role_code='SUPER_ADMIN' AND u.merged_into_user_id IS NULL ORDER BY u.id
                """); var rows = statement.executeQuery()) {
            while (rows.next()) candidates.add(new Owner(rows.getLong(1), rows.getString(2), rows.getString(3),
                    rows.getInt(4) == 1 && (rows.getString(5) == null || "ACTIVE".equals(rows.getString(5)))));
        }
        if (candidates.isEmpty()) return null;
        Owner owner = candidates.stream().filter(value -> Objects.equals(value.id(), preferredId) && value.active()).findFirst()
                .orElseGet(() -> candidates.stream().filter(Owner::active).findFirst()
                        .orElseGet(() -> candidates.stream().filter(value -> Objects.equals(value.id(), preferredId)).findFirst().orElse(candidates.get(0))));
        try (var statement = connection.prepareStatement("UPDATE console_security_lock SET administrator_user_id=? WHERE id=1")) {
            statement.setLong(1, owner.id()); statement.executeUpdate();
        }
        boolean merged = false;
        for (Owner duplicate : candidates) {
            if (duplicate.id().equals(owner.id())) continue;
            merged = true;
            String archiveName = "__merged_" + duplicate.id() + "_" + UUID.randomUUID().toString().replace("-", "");
            try (var statement = connection.prepareStatement("""
                    UPDATE console_user SET operator_name=?,username=?,merged_into_user_id=?,merged_username=?,status=0,
                    registration_status='MERGED',permission_version=COALESCE(permission_version,0)+1,
                    update_by='SYSTEM_ADMIN_MERGE',update_time=CURRENT_TIMESTAMP WHERE id=?
                    """)) {
                statement.setString(1, duplicate.operatorName() == null ? duplicate.username() : duplicate.operatorName());
                statement.setString(2, archiveName); statement.setLong(3, owner.id()); statement.setString(4, duplicate.username()); statement.setLong(5, duplicate.id()); statement.executeUpdate();
            }
            try (var statement = connection.prepareStatement("UPDATE console_user SET merged_into_user_id=? WHERE merged_into_user_id=?")) {
                statement.setLong(1, owner.id()); statement.setLong(2, duplicate.id()); statement.executeUpdate();
            }
            revokeTokens(connection, duplicate.id());
            try (var statement = connection.prepareStatement("INSERT INTO console_security_audit_log (user_id,username,action,target_type,target_id,details_json) VALUES (?,?,'ADMIN_ACCOUNT_MERGED','CONSOLE_USER',?,?)")) {
                statement.setLong(1, duplicate.id()); statement.setString(2, duplicate.username()); statement.setString(3, String.valueOf(owner.id()));
                statement.setString(4, JSON.toJSONString(Map.of("canonicalUserId", owner.id(), "mergedUserId", duplicate.id(), "previousUsername", duplicate.username())));
                statement.executeUpdate();
            }
        }
        try (var statement = connection.prepareStatement("DELETE FROM console_user_role WHERE role_id IN (SELECT id FROM console_role WHERE role_code='SUPER_ADMIN') AND user_id<>?")) {
            statement.setLong(1, owner.id()); statement.executeUpdate();
        }
        if (merged) {
            try (var statement = connection.prepareStatement("UPDATE console_user SET permission_version=COALESCE(permission_version,0)+1 WHERE id=?")) {
                statement.setLong(1, owner.id()); statement.executeUpdate();
            }
            revokeTokens(connection, owner.id());
        }
        return owner;
    }

    /**
     * 将被合并账户名下仍可使用的一次性令牌标为已消费。
     *
     * @param connection 当前业务数据库的 JDBC 连接
     * @param userId 控制台账户主键
     * @throws SQLException 更新账户或授权记录失败
     */
    private static void revokeTokens(Connection connection, Long userId) throws SQLException {
        try (var statement = connection.prepareStatement("UPDATE console_account_token SET consumed_at=CURRENT_TIMESTAMP WHERE user_id=? AND consumed_at IS NULL")) {
            statement.setLong(1, userId); statement.executeUpdate();
        }
    }

    /**
     * 合并期间的候选账户身份，保存业务归属供迁移后核对。
     *
     * @param id 账户主键
     * @param username 当前登录名
     * @param operatorName 历史业务归属名称
     * @param active 账户是否处于可用状态
     */
    record Owner(Long id, String username, String operatorName, boolean active) { }
}
