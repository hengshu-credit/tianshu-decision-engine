package com.hengshucredit.rule.server.sftp;

import cn.hutool.crypto.digest.BCrypt;
import com.hengshucredit.rule.server.artifact.Sha256Digests;

/** 管理节点生成合作方密码摘要，独立 SFTP 节点使用摘要验证原始凭据。 */
public final class EngineSftpCredentials {
    /** 供管理端与独立 SFTP 节点共享静态凭据处理规则。 */
    private EngineSftpCredentials() {}

    /**
     * 为合作方登录名生成精确检索标识，保留原始大小写。
     *
     * @param raw 原样传入的登录名
     * @return 登录名 UTF-8 原文的 SHA-256 摘要
     */
    public static String loginHash(String raw) {
        return Sha256Digests.text(raw);
    }

    /**
     * 先覆盖密码的全部 UTF-8 字节计算摘要，再使用 BCrypt，避免较长凭据被截断。
     *
     * @param raw 提交的原始密码
     * @return 供 SFTP 节点核验的密码摘要
     */
    public static String hashPassword(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("SFTP 密码不能为空");
        // 先摘要全部 UTF-8 字节，避免 BCrypt 截断较长的 API Key。
        return BCrypt.hashpw(Sha256Digests.text(raw));
    }

    /**
     * 使用与登记时相同的处理顺序验证密码，缺失或损坏的摘要一律拒绝。
     *
     * @param raw 提交的原始密码
     * @param hash 登记时保存的BCrypt摘要
     * @return 凭据核验是否通过
     */
    public static boolean matchesPassword(String raw, String hash) {
        if (raw == null || raw.isBlank() || hash == null || hash.isBlank()) return false;
        try {
            return BCrypt.checkpw(Sha256Digests.text(raw), hash);
        } catch (IllegalArgumentException invalidHash) {
            return false;
        }
    }

    /**
     * 创建合作方登录名时排除控制字符、首尾空白及引擎和控制台保留名称。
     *
     * @param login 客户端提交的登录名
     * @param serviceUsername 当前部署的服务账户名称
     */
    public static void validateLogin(String login, String serviceUsername) {
        if (login == null || login.isBlank() || !login.equals(login.strip()) || login.length() > 128
                || login.codePoints().anyMatch(Character::isISOControl)
                || login.equalsIgnoreCase(serviceUsername) || login.equalsIgnoreCase("engine-storage")
                || login.matches("(?i)u[0-9]+(-p[0-9]+)?")) {
            throw new IllegalArgumentException("SFTP 登录名无效或已保留给引擎和控制台账户");
        }
    }
}
