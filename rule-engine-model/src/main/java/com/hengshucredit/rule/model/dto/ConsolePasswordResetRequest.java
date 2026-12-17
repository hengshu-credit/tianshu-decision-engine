package com.hengshucredit.rule.model.dto;

import lombok.Data;
import lombok.ToString;

/** 管理员重置指定控制台账户的登录密码。关联 SFTP 密码时需明确是否保留、独立设置或跟随登录密码。 */
@Data
public class ConsolePasswordResetRequest {
    /** 将要设置的控制台登录密码，排除在对象文本输出之外。 */
    @ToString.Exclude
    private String password;
    /** 重置登录密码时的 SFTP 处理方式，KEEP 保留原密码，FOLLOW 跟随，INDEPENDENT 另设密码。 */
    private String sftpPasswordAction;
    /** 独立密码模式使用的 SFTP 新密码，排除在对象文本输出之外。 */
    @ToString.Exclude
    private String sftpPassword;
}
