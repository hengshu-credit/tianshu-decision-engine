package com.hengshucredit.rule.server.system;

/**
 * 系统配置提交后传递的脱敏通知，仅保留摘要，秘密和验证令牌不进入事件。
 *
 * @param title 通知主题
 * @param text 已脱敏的通知正文
 */
public record SystemNotification(String title, String text) { }
