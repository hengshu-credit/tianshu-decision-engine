package com.hengshucredit.rule.server.ruletest;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import java.util.concurrent.*;

/** 排队和执行共用同一段租约。心跳独立于测试线程，进程退出后由数据库时间判定中断。 */
@Component
final class TestRunLeases implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(TestRunLeases.class);
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(null,task,"rule-test-lease",0,false);
        thread.setDaemon(true);
        return thread;
    });
    private final TestRunStore store;

    TestRunLeases(TestRunStore store) {
        this.store = store;
        timer.setRemoveOnCancelPolicy(true);
    }

    ScheduledFuture<?> start(String id,String lease) {
        return timer.scheduleWithFixedDelay(() -> {
            try {
                if (!store.heartbeat(id,lease)) throw new CancellationException("测试任务已结束或租约失效");
            } catch (org.springframework.dao.DataAccessException unavailable) {
                LOG.warn("测试任务续租失败，恢复连接后重新核对执行权 task={}",id,unavailable);
            }
        },15,15,TimeUnit.SECONDS);
    }

    @Override @PreDestroy public void close() { timer.shutdownNow(); }
}
