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

/** 管理控制台与合作方 SFTP 身份，按真实账户、项目权限和认证版本划分收件目录，并在已登录连接上复核授权。 */
@Service
public final class EngineSftpAccounts {
    private static final Pattern LOGIN = Pattern.compile("u([1-9][0-9]{0,17})(?:-p([1-9][0-9]{0,17}))?");
    private static final String SFTP_HASH = "{sha256-bcrypt}";
    private static final String CONSOLE_HASH = "{bcrypt}";
    private final JdbcTemplate db;

    /**
     * 注入账户、角色及项目凭据的数据库查询入口。
     *
     * @param db 账户与访问状态查询模板
     */
    public EngineSftpAccounts(JdbcTemplate db) {
        this.db = db;
    }

    /**
     * 兼容仅设置 SSH 公钥或关闭访问的配置请求，未传新凭据时保留现有认证方式。
     *
     * @param account 待配置的控制台账户主键
     * @param publicKey 单行OpenSSH公钥
     * @param disable 是否关闭该账户的SFTP登录
     */
    public void configure(long account, String publicKey, boolean disable) {
        configure(account, publicKey, disable, null, null);
    }

    /**
     * 开通、切换或撤销 SFTP 身份，检查凭据与认证方式是否匹配，变更时生成新的认证修订。
     *
     * @param account 待配置的控制台账户主键
     * @param publicKey 单行OpenSSH公钥
     * @param disable 是否关闭该账户的SFTP登录
     * @param authMode 控制台跟随密码、独立密码或公钥认证模式
     * @param password 待设置或核验的密码
     */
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

    /**
     * 控制台改密前读取当前 SFTP 登录方式。
     *
     * @param id 控制台账户主键
     * @return 当前模式，未开通时为空
     */
    public AuthMode authMode(long id) {
        var modes = db.query("SELECT auth_mode FROM engine_sftp_account WHERE account_id=?",
                (row, i) -> AuthMode.valueOf(row.getString(1)), id);
        return modes.isEmpty() ? null : modes.get(0);
    }

    /**
     * 在控制台密码修改事务及账户安全锁内调用。选择保留旧密码时存入其原始 BCrypt 摘要，切换后刷新认证修订。
     *
     * @param id 控制台账户主键
     * @param oldConsoleHash 变更前的控制台BCrypt摘要
     * @param action 保留旧密码或另设密码或跟随控制台
     * @param password 仅独立模式填写的新密码
     */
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

    /**
     * 限制独立密码长度为 8 至 256 个字符，再生成带格式标记的密码摘要。
     *
     * @param password 待设置或核验的密码
     * @return 供独立登录核验的摘要
     */
    private static String independentHash(String password) {
        if (password == null || password.isBlank() || password.length() < 8 || password.length() > 256)
            throw new IllegalArgumentException("SFTP 独立密码必须为 8 至 256 位");
        return SFTP_HASH + EngineSftpCredentials.hashPassword(password);
    }

    /**
     * 每次更新身份时生成随机修订，防止重开同一账户后旧连接恢复有效。
     *
     * @return 本次认证配置的唯一版本标识
     */
    private static String newRevision() {
        // 使用随机版本，避免撤销后重新开通同一账户时旧连接重新有效。
        return UUID.randomUUID().toString();
    }

    /**
     * 解析不含附加登录选项的单行公钥，供登记和认证时比对。
     *
     * @param publicKey 单行OpenSSH公钥
     * @return SSH 公钥的 SHA-256 指纹
     */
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

    /** 区分跟随控制台密码、独立密码及仅公钥三种互斥的认证方式。 */
    public enum AuthMode { CONSOLE_PASSWORD, INDEPENDENT_PASSWORD, PUBLIC_KEY }
    /** 限定 SFTP 账户读写权限上限，实际文件操作还需核对控制台授权。 */
    public enum AccessMode { READ_WRITE, READ_ONLY, SUSPENDED }

    /** 控制台通过服务通道访问个人 AI 文件时也必须遵守 SFTP 的开通、停用及只读设置。 */
    public boolean permitsPersonalFiles(long accountId, boolean write) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM engine_sftp_account s JOIN console_user u ON u.id=s.account_id
                  WHERE u.id=? AND u.status=1 AND u.registration_status='ACTIVE' AND u.merged_into_user_id IS NULL
                    AND (s.access_mode='READ_WRITE' OR (?=0 AND s.access_mode='READ_ONLY')))
                """, Boolean.class, accountId, write ? 1 : 0));
    }
    /**
     * 提供管理页所需的账户状态，避免返回凭据内容。
     *
     * @param id 控制台账户主键
     * @param username 控制台用户名
     * @param displayName 账户展示名称
     * @param active 控制台账户是否已启用并激活
     * @param mode 文件读写或暂停访问模式
     * @param revision 账户权限版本号
     * @param authMode 控制台跟随密码、独立密码或公钥认证模式
     */
    public record Account(long id, String username, String displayName, boolean active, AccessMode mode, long revision,
                          AuthMode authMode) {}
    /** 统一描述登录后用于目录隔离、账户限流和操作授权的身份。 */
    sealed interface Identity permits ConsoleIdentity, CredentialIdentity {
        /**
         * 为已认证主体解析虚拟文件系统的起始位置。
         *
         * @param storage 文件服务的数据根目录
         * @return 限定在该身份下的本地目录
         */
        Path home(Path storage);
        /**
         * 按真实身份归并多个连接的失败次数和传输请求。
         *
         * @return 供认证与限流共用的稳定主体键
         */
        String subject();
        /**
         * 进行文件操作前读取本次会话的访问级别。
         *
         * @return 登录时实际授予的访问模式
         */
        AccessMode mode();
    }
    /**
     * 保存控制台账户的登录范围和授权快照，文件请求期间按两类版本检查失效。
     *
     * @param user 稳定账户主键
     * @param project 可选的项目主键
     * @param authRevision SFTP认证修订
     * @param version 控制台权限版本
     * @param mode 文件读写或暂停访问模式
     * @param download 是否允许下载
     * @param upload 是否允许上传
     */
    record ConsoleIdentity(long user, Long project, String authRevision, long version, AccessMode mode, boolean download, boolean upload) implements Identity {
        /**
         * 将同一账户的个人与项目登录归并到统一限流主体。
         *
         * @return 由账户主键组成的主体键
         */
        public String subject() { return "USER:" + user; }
        /**
         * 按项目与账户两级隔离文件，未指定项目时进入个人收件区。
         *
         * @param storage 文件服务的数据根目录
         * @return 当前用户独占的收件目录
         */
        public Path home(Path storage) {
            Path scope = project == null ? storage.resolve("private") : storage.resolve("projects").resolve(project.toString());
            return scope.resolve("u" + user);
        }
    }
    /**
     * 表示已通过授权的项目或机构凭据，各凭据独占收件目录。
     *
     * @param id 项目鉴权记录主键
     * @param project 项目主键，机构凭据为空
     * @param institution 机构主键，项目凭据为空
     * @param version 该凭据的SFTP授权修订
     */
    record CredentialIdentity(long id, Long project, Long institution, long version) implements Identity {
        /**
         * 将同一合作方凭据的不同连接合并统计。
         *
         * @return 由鉴权记录主键组成的主体键
         */
        public String subject() { return "AUTH:" + id; }
        /**
         * 确定合作方凭据在专属收件目录内的操作模式。
         *
         * @return 读写访问模式
         */
        public AccessMode mode() { return AccessMode.READ_WRITE; }
        /**
         * 在数据根下定位合作方专属收件区。
         *
         * @param storage 文件服务的数据根目录
         * @return 该鉴权凭据的隔离目录
         */
        public Path home(Path storage) { return storage.resolve(directory()); }
        /**
         * 为 SSH 会话和业务读取共用相同的目录规则。
         *
         * @return 由项目或机构及凭据主键组成的相对目录
         */
        String directory() {
            return (institution == null ? "projects/" + project : "organizations/i" + institution) + "/a" + id;
        }
    }
    private static final String ACTIVE_CREDENTIAL = " FROM rule_project_auth a "
            + "LEFT JOIN rule_project p ON p.id=a.project_id LEFT JOIN rule_auth_institution i ON i.id=a.institution_id "
            + "WHERE a.status=1 AND a.sftp_enabled=1 AND ("
            + "(a.institution_id IS NULL AND p.status=1) OR (a.project_id IS NULL AND i.status=1)) ";
    private static final TrustedClientAddressResolver ADDRESSES = new TrustedClientAddressResolver(null);

    /**
     * 按账号或展示名搜索未合并的控制台账户，同时展示是否开通 SFTP。
     *
     * @param search 账号或展示名称关键字
     * @param page 从1开始的页码
     * @param size 每页记录数，最多100条
     * @return 按账户主键排序的分页结果
     */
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

    /**
     * 修改已开通账户的文件操作模式，实际变更时刷新认证修订使旧连接失效。
     *
     * @param id 控制台账户主键
     * @param mode 文件读写或暂停访问模式
     */
    public void setMode(long id, AccessMode mode) {
        if (mode == null) throw new IllegalArgumentException("请选择 SFTP 账户权限");
        if (!Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM engine_sftp_account WHERE account_id=?)",Boolean.class,id)))
            throw new IllegalArgumentException("请先开通该账户的 SFTP 访问");
        db.update("UPDATE engine_sftp_account SET access_mode=?, auth_revision=? WHERE account_id=? AND access_mode<>?",
                mode.name(), newRevision(), id, mode.name());
    }

    /**
     * 解析控制台登录名或精确查询唯一的合作方凭据，供登录前限流。
     *
     * @param login 客户端提交的登录名
     * @return 可识别的主体键，无法唯一定位时为空
     */
    String subject(String login) {
        var match=LOGIN.matcher(login);
        if (match.matches()) return "USER:" + match.group(1);
        if (login.length() > 128) return null;
        var matches = db.query("SELECT id FROM rule_project_auth WHERE sftp_login_hash=? AND sftp_enabled=1",
                (r,i) -> "AUTH:" + r.getLong(1), EngineSftpCredentials.loginHash(login));
        return matches.size() == 1 ? matches.get(0) : null;
    }

    /**
     * 以公钥方式核验控制台账户及所选项目。
     *
     * @param login 客户端提交的登录名
     * @param key SSH客户端提供的公钥
     * @return 具备文件权限的控制台身份，失败时为空
     */
    ConsoleIdentity authenticate(String login, PublicKey key) {
        return authenticate(login, key, null);
    }

    /**
     * 按登记模式核验登录信息，再结合角色、账户和项目覆盖分别计算下载与上传权限。
     *
     * @param login 客户端提交的登录名
     * @param key SSH客户端提供的公钥
     * @param password 待设置或核验的密码
     * @return 至少拥有一种文件操作权限的身份，拒绝时为空
     */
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

    /**
     * 依据已保存的摘要前缀核验独立密码或历史保留的控制台密码。
     *
     * @param raw 提交的密码
     * @param stored 带格式前缀的原摘要
     * @return 凭据与对应摘要是否一致
     */
    private static boolean matchesIndependentPassword(String raw, String stored) {
        if (stored == null || raw == null) return false;
        if (stored.startsWith(SFTP_HASH)) return raw.length() <= 256
                && EngineSftpCredentials.matchesPassword(raw, stored.substring(SFTP_HASH.length()));
        return stored.startsWith(CONSOLE_HASH) && matchesConsolePassword(raw, stored.substring(CONSOLE_HASH.length()));
    }

    /**
     * 复用控制台 BCrypt 摘要验证密码，空值或摘要异常时拒绝认证。
     *
     * @param raw 提交的控制台密码
     * @param hash 控制台保存的密码摘要
     * @return 密码核验是否成功
     */
    private static boolean matchesConsolePassword(String raw, String hash) {
        if (raw == null || raw.isEmpty() || hash == null || hash.isBlank()) return false;
        try {
            return BCrypt.checkpw(raw, hash);
        } catch (RuntimeException invalidHash) {
            return false;
        }
    }

    /**
     * 核验合作方凭据状态、精确登录名、来源地址限制与密码。
     *
     * @param login 客户端提交的登录名
     * @param subject 按实际身份归并的限流对象标识
     * @param address 连接对端的实际IP地址
     * @param password 待设置或核验的密码
     * @return 唯一匹配的项目或机构身份，失败时为空
     */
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

    /**
     * 按项目或机构核验指定凭据仍处于有效状态，两类归属只能填写一种。
     *
     * @param id 鉴权记录主键
     * @param project 登录或执行所属项目主键
     * @param institution 机构主键，项目凭据为空
     * @return 匹配当前授权版本的凭据身份，不匹配时为空
     */
    CredentialIdentity activeCredential(long id, Long project, Long institution) {
        if ((project == null) == (institution == null)) return null;
        var matches = db.query("SELECT a.project_id,a.institution_id,a.sftp_revision" + ACTIVE_CREDENTIAL + "AND a.id=?",
                (r,i) -> new CredentialIdentity(id,r.getObject(1,Long.class),r.getObject(2,Long.class),r.getLong(3)), id);
        if (matches.size() != 1) return null;
        var found = matches.get(0);
        return Objects.equals(project, found.project()) && Objects.equals(institution, found.institution()) ? found : null;
    }

    /**
     * 每次受控文件操作前复核会话中的权限及认证修订，阻止撤权后的旧连接继续使用。
     *
     * @param principal 会话中保存的控制台或合作方身份
     * @return 登录身份是否仍有效
     */
    boolean active(Identity principal) {
        if (principal instanceof CredentialIdentity c) return c.equals(activeCredential(c.id(), c.project(), c.institution()));
        if (!(principal instanceof ConsoleIdentity identity)) return false;
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM engine_sftp_account s JOIN console_user u ON u.id=s.account_id "
                + "WHERE u.id=? AND u.status=1 AND u.registration_status='ACTIVE' AND u.merged_into_user_id IS NULL AND u.permission_version=? AND s.auth_revision=? AND s.access_mode=?)",
                Boolean.class, identity.user(), identity.version(), identity.authRevision(), identity.mode().name()));
    }
}
