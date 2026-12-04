package com.hengshucredit.rule.server.sftp;

import cn.hutool.crypto.digest.BCrypt;
import com.hengshucredit.rule.server.auth.ProjectAccessPolicy;
import com.hengshucredit.rule.server.auth.ProjectAuthType;
import com.hengshucredit.rule.server.auth.TrustedClientAddressResolver;
import org.apache.sshd.common.config.keys.AuthorizedKeyEntry;
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.digest.BuiltinDigests;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.security.PublicKey;
import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public final class EngineSftpAccounts {
    private static final Pattern LOGIN = Pattern.compile("u([1-9][0-9]{0,17})(?:-p([1-9][0-9]{0,17}))?");
    private static final String SFTP_HASH = "{sha256-bcrypt}";
    private static final String CONSOLE_HASH = "{bcrypt}";
    private final JdbcTemplate db;

    public EngineSftpAccounts(JdbcTemplate db) {
        this.db = db;
    }

    public void configure(long account, String publicKey, boolean disable) {
        configure(account, publicKey, disable, null, null);
    }

    public void configure(long account, String publicKey, boolean disable, AuthMode authMode, String password) {
        boolean hasKey = publicKey != null && !publicKey.isBlank();
        boolean hasPassword = password != null && !password.isEmpty();
        if (disable) {
            if (hasKey || hasPassword || authMode != null) throw new IllegalArgumentException("关闭 SFTP 时不能同时设置认证方式或凭据");
            db.update("DELETE FROM engine_sftp_account WHERE account_id=?", account);
            return;
        }
        if (authMode == null && hasKey) authMode = AuthMode.PUBLIC_KEY;
        if (hasKey && authMode != AuthMode.PUBLIC_KEY || hasPassword && authMode != AuthMode.INDEPENDENT_PASSWORD)
            throw new IllegalArgumentException("SFTP 凭据与所选认证方式不符");
        if (authMode == null) {
            db.update("INSERT INTO engine_sftp_account(account_id,auth_mode,auth_revision) VALUES(?,?,?) "
                    + "ON DUPLICATE KEY UPDATE account_id=?", account, AuthMode.CONSOLE_PASSWORD.name(), newRevision(), account);
            return;
        }
        if (authMode == AuthMode.PUBLIC_KEY && !hasKey || authMode == AuthMode.INDEPENDENT_PASSWORD && !hasPassword) {
            if (authMode == authMode(account)) return;
            throw new IllegalArgumentException(authMode == AuthMode.PUBLIC_KEY ? "请填写 SSH 公钥" : "请填写 SFTP 独立密码");
        }
        String fingerprint = hasKey ? fingerprint(publicKey) : null;
        String hash = hasPassword ? independentHash(password) : null;
        String revision = newRevision();
        db.update("INSERT INTO engine_sftp_account(account_id,auth_mode,key_fingerprint,password_hash,auth_revision) VALUES(?,?,?,?,?) "
                        + "ON DUPLICATE KEY UPDATE auth_mode=?,key_fingerprint=?,password_hash=?,auth_revision=?",
                account, authMode.name(), fingerprint, hash, revision, authMode.name(), fingerprint, hash, revision);
    }

    public AuthMode authMode(long id) {
        var modes = db.query("SELECT auth_mode FROM engine_sftp_account WHERE account_id=?",
                (row, i) -> AuthMode.valueOf(row.getString(1)), id);
        return modes.isEmpty() ? null : modes.get(0);
    }

    /** 在控制台密码修改事务及账户安全锁内调用。保留旧密码时只有其原始 BCrypt 摘要可用。 */
    public void changePassword(long id, String oldConsoleHash, String action, String password) {
        if (!"INDEPENDENT".equals(action) && password != null && !password.isEmpty())
            throw new IllegalArgumentException("只有设置独立密码时才能填写 SFTP 密码");
        if (action == null) return;
        AuthMode current = authMode(id);
        if ("KEEP".equals(action) && current != AuthMode.CONSOLE_PASSWORD) return;
        if (current == null || current == AuthMode.PUBLIC_KEY)
            throw new IllegalArgumentException("该账户未启用 SFTP 密码登录");
        String hash;
        switch (action) {
            case "KEEP" -> {
                if (oldConsoleHash == null || oldConsoleHash.isBlank()) throw new IllegalStateException("缺少原控制台密码摘要");
                hash = CONSOLE_HASH + oldConsoleHash;
            }
            case "INDEPENDENT" -> hash = independentHash(password);
            case "FOLLOW" -> hash = null;
            default -> throw new IllegalArgumentException("未知的 SFTP 密码处理方式");
        }
        AuthMode next = hash == null ? AuthMode.CONSOLE_PASSWORD : AuthMode.INDEPENDENT_PASSWORD;
        if (db.update("UPDATE engine_sftp_account SET auth_mode=?,password_hash=?,key_fingerprint=NULL,auth_revision=? "
                        + "WHERE account_id=? AND auth_mode=?", next.name(), hash, newRevision(), id, current.name()) != 1)
            throw new IllegalStateException("SFTP 账户已变更，请刷新后重试");
    }

    private static String independentHash(String password) {
        if (password == null || password.isBlank() || password.length() < 8 || password.length() > 256)
            throw new IllegalArgumentException("SFTP 独立密码必须为 8 至 256 位");
        return SFTP_HASH + EngineSftpCredentials.hashPassword(password);
    }

    private static String newRevision() {
        // 使用随机版本，避免撤销后重新开通同一账户时旧连接重新有效。
        return UUID.randomUUID().toString();
    }

    private static String fingerprint(String publicKey) {
        if (publicKey.length() > 8192 || publicKey.strip().lines().count() != 1)
            throw new IllegalArgumentException("请填写单行 OpenSSH 公钥");
        try {
            var entry = AuthorizedKeyEntry.parseAuthorizedKeyEntry(publicKey.trim());
            if (entry == null || !entry.getLoginOptions().isEmpty()) throw new IllegalArgumentException();
            PublicKey key = entry.resolvePublicKey(null, PublicKeyEntryResolver.FAILING);
            return KeyUtils.getFingerPrint(BuiltinDigests.sha256, key);
        } catch (Exception e) { throw new IllegalArgumentException("不支持的 SSH 公钥"); }
    }

    public enum AuthMode { CONSOLE_PASSWORD, INDEPENDENT_PASSWORD, PUBLIC_KEY }
    public enum AccessMode { READ_WRITE, READ_ONLY, SUSPENDED }
    public record Account(long id, String username, String displayName, boolean active, AccessMode mode, long revision,
                          AuthMode authMode) {}
    sealed interface Identity permits ConsoleIdentity, CredentialIdentity {
        Path home(Path storage);
        String subject();
        AccessMode mode();
    }
    record ConsoleIdentity(long user, Long project, String authRevision, long version, AccessMode mode, boolean download, boolean upload) implements Identity {
        public String subject() { return "USER:" + user; }
        public Path home(Path storage) {
            Path scope = project == null ? storage.resolve("private") : storage.resolve("projects").resolve(project.toString());
            return scope.resolve("u" + user);
        }
    }
    record CredentialIdentity(long id, Long project, Long institution, long version) implements Identity {
        public String subject() { return "AUTH:" + id; }
        public AccessMode mode() { return AccessMode.READ_WRITE; }
        public Path home(Path storage) { return storage.resolve(directory()); }
        String directory() {
            return (institution == null ? "projects/" + project : "organizations/i" + institution) + "/a" + id;
        }
    }
    private static final String ACTIVE_CREDENTIAL = " FROM rule_project_auth a "
            + "LEFT JOIN rule_project p ON p.id=a.project_id LEFT JOIN rule_auth_institution i ON i.id=a.institution_id "
            + "WHERE a.status=1 AND a.sftp_enabled=1 AND ("
            + "(a.institution_id IS NULL AND p.status=1) OR (a.project_id IS NULL AND i.status=1)) ";
    private static final TrustedClientAddressResolver ADDRESSES = new TrustedClientAddressResolver(null);

    public com.baomidou.mybatisplus.extension.plugins.pagination.Page<Account> list(String search, int page, int size) {
        int current=Math.max(1,page), limit=Math.max(1,Math.min(100,size));
        String pattern="%" + (search == null ? "" : search.trim()) + "%";
        String where=" FROM console_user u LEFT JOIN engine_sftp_account s ON s.account_id=u.id "
                + "WHERE u.merged_into_user_id IS NULL AND (u.username LIKE ? OR u.display_name LIKE ?)";
        long count=db.queryForObject("SELECT COUNT(*)"+where,Long.class,pattern,pattern);
        var rows=db.query("SELECT u.id,u.username,u.display_name,u.status,u.registration_status,s.access_mode,u.permission_version,s.auth_mode"+where
                +" ORDER BY u.id LIMIT ? OFFSET ?", (r,i)->new Account(r.getLong(1),r.getString(2),r.getString(3),
                r.getInt(4)==1 && "ACTIVE".equals(r.getString(5)),r.getString(6)==null?null:AccessMode.valueOf(r.getString(6)),r.getLong(7),
                r.getString(8)==null?null:AuthMode.valueOf(r.getString(8))),
                pattern,pattern,limit,(long)(current-1)*limit);
        return new com.baomidou.mybatisplus.extension.plugins.pagination.Page<Account>(current,limit,count).setRecords(rows);
    }

    public void setMode(long id, AccessMode mode) {
        if (mode == null) throw new IllegalArgumentException("请选择 SFTP 账户权限");
        if (!Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM engine_sftp_account WHERE account_id=?)",Boolean.class,id)))
            throw new IllegalArgumentException("请先开通该账户的 SFTP 访问");
        db.update("UPDATE engine_sftp_account SET access_mode=?, auth_revision=? WHERE account_id=? AND access_mode<>?",
                mode.name(), newRevision(), id, mode.name());
    }

    String subject(String login) {
        var match=LOGIN.matcher(login);
        if (match.matches()) return "USER:" + match.group(1);
        if (login.length() > 128) return null;
        var matches = db.query("SELECT id FROM rule_project_auth WHERE sftp_login_hash=? AND sftp_enabled=1",
                (r,i) -> "AUTH:" + r.getLong(1), EngineSftpCredentials.loginHash(login));
        return matches.size() == 1 ? matches.get(0) : null;
    }

    ConsoleIdentity authenticate(String login, PublicKey key) {
        return authenticate(login, key, null);
    }

    ConsoleIdentity authenticate(String login, PublicKey key, String password) {
        var match = LOGIN.matcher(login);
        if (!match.matches()) return null;
        long user = Long.parseLong(match.group(1));
        Long project = match.group(2) == null ? null : Long.valueOf(match.group(2));
        var rows = db.query("SELECT s.auth_mode,s.key_fingerprint,s.password_hash AS independent_hash,u.password_hash AS console_hash,"
                        + "s.auth_revision,u.permission_version,s.access_mode FROM engine_sftp_account s JOIN console_user u ON u.id=s.account_id "
                        + "WHERE u.id=? AND u.status=1 AND u.registration_status='ACTIVE' AND u.merged_into_user_id IS NULL",
                (rs, i) -> {
                    AccessMode access = AccessMode.valueOf(rs.getString("access_mode"));
                    if (access == AccessMode.SUSPENDED) return null;
                    boolean verified = switch (AuthMode.valueOf(rs.getString("auth_mode"))) {
                        case PUBLIC_KEY -> key != null && KeyUtils.getFingerPrint(BuiltinDigests.sha256, key).equals(rs.getString("key_fingerprint"));
                        case CONSOLE_PASSWORD -> matchesConsolePassword(password, rs.getString("console_hash"));
                        case INDEPENDENT_PASSWORD -> matchesIndependentPassword(password, rs.getString("independent_hash"));
                    };
                    return verified ? new ConsoleIdentity(user, project, rs.getString("auth_revision"),
                            rs.getLong("permission_version"), access, false, false) : null;
                }, user);
        if (rows.isEmpty() || rows.get(0) == null) return null;
        if (project != null && !Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM rule_project p JOIN console_user u ON u.id=? WHERE p.id=? "
                        + "AND (u.project_access_mode='ALL' OR EXISTS(SELECT 1 FROM console_user_project a "
                        + "WHERE a.user_id=u.id AND a.project_id=p.id)))", Boolean.class, user, project))) return null;
        var account = rows.get(0);
        // 独立 SFTP 进程没有 Web 会话。使用同一权限目录、启用角色、账户及项目覆盖计算文件动作。
        var grants = db.queryForList("""
                SELECT p.permission_code FROM console_user u
                JOIN console_permission p ON p.status=1 AND p.permission_code IN ('builtin-sftp:download','builtin-sftp:upload')
                LEFT JOIN console_user_permission_override o ON o.user_id=u.id AND o.permission_id=p.id
                LEFT JOIN console_user_project_permission g ON g.user_id=u.id AND g.project_id=? AND g.permission_id=p.id
                WHERE u.id=? AND (? IS NOT NULL OR (u.global_accessible=1
                    AND (p.permission_code='builtin-sftp:download' OR u.global_editable=1)))
                AND COALESCE(g.effect,o.effect,CASE WHEN EXISTS(
                    SELECT 1 FROM console_user_role ur JOIN console_role r ON r.id=ur.role_id AND r.status=1
                    JOIN console_role_permission rp ON rp.role_id=r.id AND rp.permission_id=p.id
                    WHERE ur.user_id=u.id) THEN 'ALLOW' ELSE 'DENY' END)='ALLOW'
                """, String.class, project, user, project);
        boolean download = grants.contains("builtin-sftp:download");
        boolean upload = account.mode()==AccessMode.READ_WRITE && grants.contains("builtin-sftp:upload");
        return download || upload ? new ConsoleIdentity(user,project,account.authRevision(),account.version(),
                account.mode(),download,upload) : null;
    }

    private static boolean matchesIndependentPassword(String raw, String stored) {
        if (stored == null || raw == null) return false;
        if (stored.startsWith(SFTP_HASH)) return raw.length() <= 256
                && EngineSftpCredentials.matchesPassword(raw, stored.substring(SFTP_HASH.length()));
        return stored.startsWith(CONSOLE_HASH) && matchesConsolePassword(raw, stored.substring(CONSOLE_HASH.length()));
    }

    private static boolean matchesConsolePassword(String raw, String hash) {
        if (raw == null || raw.isEmpty() || hash == null || hash.isBlank()) return false;
        try {
            return BCrypt.checkpw(raw, hash);
        } catch (RuntimeException invalidHash) {
            return false;
        }
    }

    CredentialIdentity authenticateCredential(String login, String subject, String address, String password) {
        if (subject == null || !subject.startsWith("AUTH:")) return null;
        long id = Long.parseLong(subject.substring(5));
        var results = db.query("SELECT a.project_id,a.institution_id,a.sftp_revision,a.auth_type,"
                        + "a.sftp_password_hash,a.access_policy_json" + ACTIVE_CREDENTIAL + "AND a.id=? AND a.sftp_login_hash=?",
                (r,i) -> {
                    var allowed = ProjectAccessPolicy.parse(r.getString("access_policy_json")).getIpWhitelist();
                    if (!allowed.isEmpty() && !ADDRESSES.matchesIp(address, allowed)) return null;
                    boolean accepted = switch (r.getString("auth_type")) {
                        case ProjectAuthType.BASIC, ProjectAuthType.API_KEY, ProjectAuthType.HMAC_SHA256 ->
                                EngineSftpCredentials.matchesPassword(password, r.getString("sftp_password_hash"));
                        default -> false;
                    };
                    return accepted ? new CredentialIdentity(id, r.getObject("project_id", Long.class),
                            r.getObject("institution_id", Long.class), r.getLong("sftp_revision")) : null;
                }, id, EngineSftpCredentials.loginHash(login));
        return results.size() == 1 ? results.get(0) : null;
    }

    CredentialIdentity activeCredential(long id, Long project, Long institution) {
        if ((project == null) == (institution == null)) return null;
        var matches = db.query("SELECT a.project_id,a.institution_id,a.sftp_revision" + ACTIVE_CREDENTIAL + "AND a.id=?",
                (r,i) -> new CredentialIdentity(id,r.getObject(1,Long.class),r.getObject(2,Long.class),r.getLong(3)), id);
        if (matches.size() != 1) return null;
        var found = matches.get(0);
        return Objects.equals(project, found.project()) && Objects.equals(institution, found.institution()) ? found : null;
    }

    boolean active(Identity principal) {
        if (principal instanceof CredentialIdentity c) return c.equals(activeCredential(c.id(), c.project(), c.institution()));
        if (!(principal instanceof ConsoleIdentity identity)) return false;
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM engine_sftp_account s JOIN console_user u ON u.id=s.account_id "
                + "WHERE u.id=? AND u.status=1 AND u.registration_status='ACTIVE' AND u.merged_into_user_id IS NULL AND u.permission_version=? AND s.auth_revision=? AND s.access_mode=?)",
                Boolean.class, identity.user(), identity.version(), identity.authRevision(), identity.mode().name()));
    }
}
