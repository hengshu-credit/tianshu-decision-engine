package com.hengshucredit.rule.server.system;

import com.hengshucredit.rule.model.entity.ConsoleOperationLog;
import com.hengshucredit.rule.server.audit.ConsoleOperationLogService;
import com.hengshucredit.rule.server.consolelogin.ConsoleMailService;
import jakarta.annotation.PreDestroy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** 提交成功后异步通知已验证邮箱的有效超管，并记录邮件是否成功提交。 */
@Component
public class SystemNotificationListener {
    private final JdbcTemplate jdbc;
    private final ConsoleMailService mail;
    private final ConsoleOperationLogService logs;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 60, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), task -> { Thread thread = new Thread(task, "system-notification-mail"); thread.setDaemon(true); return thread; });
    /**
     * 接入收件人目录、邮件发送器和投递审计记录。
     *
     * @param jdbc 查询和写入业务库的JDBC模板
     * @param mail 通知邮件服务
     * @param logs 控制台操作日志服务
     */
    public SystemNotificationListener(JdbcTemplate jdbc, ConsoleMailService mail, ConsoleOperationLogService logs) { this.jdbc = jdbc; this.mail = mail; this.logs = logs; }
    /**
     * 在事务提交后将通知交给后台线程，队列拒绝时记录发送失败。
     *
     * @param event 提交后的系统配置变更通知
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void changed(SystemNotification event) {
        try { executor.execute(() -> send(event)); }
        catch (java.util.concurrent.RejectedExecutionException error) { record(event.title(), false); }
    }
    /**
     * 仅在邮箱已配置时向有效超管发送脱敏通知，发送异常记为失败。
     *
     * @param event 提交后的系统配置变更通知
     */
    private void send(SystemNotification event) {
        try {
            if (!mail.configured()) return;
            var recipients = jdbc.queryForList("SELECT DISTINCT u.email FROM console_user u JOIN console_user_role ur ON ur.user_id = u.id JOIN console_role r ON r.id = ur.role_id WHERE r.role_code = 'SUPER_ADMIN' AND r.status = 1 AND u.status = 1 AND u.merged_into_user_id IS NULL AND u.email_verified_at IS NOT NULL AND u.email IS NOT NULL", String.class);
            for (String email : recipients) mail.sendSystemNotification(email, event.title(), event.text());
            if (!recipients.isEmpty()) record(event.title(), true);
        } catch (RuntimeException error) { record(event.title(), false); }
    }
    /**
     * 写入内部通知操作日志，记录 SMTP 提交结果，日志写入异常仅打印告警。
     *
     * @param title 已脱敏的通知标题
     * @param success 是否成功提交至邮件服务
     */
    private void record(String title, boolean success) {
        var log = new ConsoleOperationLog(); log.setUsername("SYSTEM"); log.setModule("system"); log.setAction("NOTIFY");
        log.setTargetType("SYSTEM_SETTING"); log.setTargetId("1"); log.setTargetName("系统邮件通知");
        log.setRequestMethod("INTERNAL"); log.setRequestPath("/api/rule/system/settings/notifications");
        log.setChangeSummary(title + (success ? "：邮件已提交 SMTP 服务" : "：邮件发送失败，请检查通知邮箱配置"));
        log.setOutcome(success ? "SUCCESS" : "FAILED"); log.setResultCode(success ? 200 : 502); log.setDurationMs(0L);
        try { logs.append(log); } catch (RuntimeException error) { org.slf4j.LoggerFactory.getLogger(getClass()).warn("系统通知结果记录失败"); }
    }
    /** 服务关闭时停止通知线程，避免继续接收发送任务。 */
    @PreDestroy public void close() { executor.shutdownNow(); }
}
