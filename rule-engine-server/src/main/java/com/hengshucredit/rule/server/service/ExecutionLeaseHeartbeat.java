package com.hengshucredit.rule.server.service;

import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** 仅为本进程实际运行中的尝试续约。宕机后自然到期，旧实例不能续已失效的租约。 */
@Component
public class ExecutionLeaseHeartbeat {
    private static final Logger log = LoggerFactory.getLogger(ExecutionLeaseHeartbeat.class);
    @Resource private JdbcTemplate jdbc;
    @Resource private ExecutionOrderLifetime lifetime = ExecutionOrderLifetime.DEFAULT;
    private static final class Lease {
        final boolean experiment;
        final long id;
        final String owner;
        final int seconds;
        final Thread worker = Thread.currentThread();
        long nextRenewal;
        boolean closed;

        Lease(boolean experiment, long id, String owner, int seconds) {
            this.experiment = experiment;
            this.id = id;
            this.owner = owner;
            this.seconds = seconds;
            nextRenewal = System.nanoTime();
        }

        synchronized void close() { closed = true; }

        synchronized void interruptIfRunning() {
            // 同步关闭和中断，避免中断已被线程池分配给下一笔订单的线程。
            if (!closed) worker.interrupt();
        }
    }
    private final Set<Lease> executing = ConcurrentHashMap.newKeySet();

    interface Scope extends AutoCloseable {
        @Override void close();
    }

    Scope track(boolean experiment, long id, String owner, int seconds) {
        Lease lease = new Lease(experiment, id, owner, seconds);
        executing.add(lease);
        return () -> { lease.close(); executing.remove(lease); };
    }

    @Scheduled(fixedDelay = 10000)
    public void renew() {
        for (Lease lease : executing) {
            if (System.nanoTime() - lease.nextRenewal < 0) continue;
            String table = lease.experiment ? "rule_experiment_execution_state" : "rule_execution_state";
            try {
                int renewed = jdbc.update("UPDATE " + table + " SET lease_until=DATE_ADD(NOW(6),INTERVAL ? SECOND) "
                                + "WHERE id=? AND lease_owner=?" + lifetime.liveLease()
                                + (lease.experiment ? "" : " AND NOT " + ExecutionOrderLifetime.STOPPED_PARENT),
                        lease.seconds, lease.id, lease.owner);
                if (renewed == 0) {
                    executing.remove(lease);
                    lease.interruptIfRunning();
                } else {
                    lease.nextRenewal = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(
                            Math.max(1, Math.min(30, lease.seconds / 3)));
                }
            } catch (RuntimeException error) {
                log.warn("执行租约续期失败，仍以数据库当前租约决定写入权", error);
            }
        }
    }
}
