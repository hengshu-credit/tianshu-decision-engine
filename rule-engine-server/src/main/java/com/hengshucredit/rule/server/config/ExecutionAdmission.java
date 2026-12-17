package com.hengshucredit.rule.server.config;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 在占用项目执行许可和产生可计费操作前限制服务端并发，等待人数与等待时间均有上限。 */
@Component
public final class ExecutionAdmission {
    private final Semaphore executing;
    private final Semaphore waiting;
    private final long waitMillis;
    private java.util.Set<Long> callbackProjects = java.util.Set.of();
    private ExecutionAdmission callbacks;

    /**
     * 按项目清单建立独立回调执行队列，未配置项目时沿用主队列。
     *
     * @param ids 逗号分隔的正整数项目主键
     * @param parallelism 回调队列允许同时运行的请求数
     */
    @org.springframework.beans.factory.annotation.Autowired
    void configureCallbacks(
            @Value("${rule-engine.execution-admission.callback-project-ids:}") String ids,
            @Value("${rule-engine.execution-admission.callback-parallelism:4}") int parallelism) {
        if (ids.isBlank()) return;
        var projects = new java.util.HashSet<Long>();
        for (String id : ids.split(",")) {
            long value = Long.parseLong(id.trim());
            if (value <= 0) throw new IllegalArgumentException("回调项目必须是有效项目 ID");
            projects.add(value);
        }
        if (parallelism <= 0) throw new IllegalArgumentException("回调执行并发数必须大于零");
        callbacks = new ExecutionAdmission(parallelism, waiting.availablePermits(), waitMillis);
        callbackProjects = java.util.Set.copyOf(projects);
    }

    /**
     * 在发起排队前为请求选择对应并发控制器。
     *
     * @param projectId 所属项目主键
     * @return 命中回调项目时返回独立控制器，其余返回当前实例
     */
    public ExecutionAdmission forProject(Long projectId) {
        return projectId != null && callbackProjects.contains(projectId) ? callbacks : this;
    }

    /**
     * 创建公平的执行信号量及有限等待队列，拒绝负数配置。
     *
     * @param parallelism 执行并发数，0 时按处理器数量自动计算
     * @param queueCapacity 允许同时等待的最大请求数
     * @param waitMillis 等待执行名额的毫秒上限
     */
    ExecutionAdmission(@Value("${rule-engine.execution-admission.parallelism:0}") int parallelism,
                       @Value("${rule-engine.execution-admission.queue-capacity:256}") int queueCapacity,
                       @Value("${rule-engine.execution-admission.wait-ms:90000}") long waitMillis) {
        if (parallelism < 0 || queueCapacity < 0 || waitMillis < 0) throw new IllegalArgumentException("执行并发数、排队容量或等待时间无效");
        int slots = parallelism == 0 ? Math.max(4, Runtime.getRuntime().availableProcessors() * 4) : parallelism;
        executing = new Semaphore(slots, true);
        waiting = new Semaphore(queueCapacity);
        this.waitMillis = waitMillis;
    }

    /**
     * 优先立即获取名额，繁忙时在排队上限与项目剩余预算内等待。成功后调用方须归还名额。
     *
     * @param started 请求进入时的单调纳秒时间
     * @param projectBudgetMillis 项目请求时限毫秒数，非正时仅按队列时限等待
     * @return 取得许可时为 true，队列已满、超时或线程中断时为 false
     */
    public boolean enter(long started, int projectBudgetMillis) {
        try {
            if (executing.tryAcquire(0, TimeUnit.MILLISECONDS)) return true;
            if (!waiting.tryAcquire()) return false;
            try {
                long left = waitMillis;
                if (projectBudgetMillis > 0) left = Math.min(left, projectBudgetMillis -
                        TimeUnit.NANOSECONDS.toMillis(com.hengshucredit.rule.server.service.RequestDeadlineContext.currentNanoTime() - started));
                return left > 0 && executing.tryAcquire(left, TimeUnit.MILLISECONDS);
            } finally { waiting.release(); }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 读取当前等待执行名额的队列深度。
     *
     * @return 信号量估算的等待线程数
     */
    int depth() { return executing.getQueueLength(); }
    /**
     * 查询排队时间上限。
     *
     * @return 单次请求的最长等待毫秒数
     */
    public long waitMillis() { return waitMillis; }

    /**
     * 后台工作线程尝试立即取得执行名额，不占用等待队列。
     *
     * @return 成功取得许可时为 true，中断时恢复中断标记并返回 false
     */
    public boolean tryEnterWorker() {
        try {
            return executing.tryAcquire(0, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
    /** 已获准的请求完成或异常退出时归还一个并发名额。 */
    public void leave() { executing.release(); }
}
