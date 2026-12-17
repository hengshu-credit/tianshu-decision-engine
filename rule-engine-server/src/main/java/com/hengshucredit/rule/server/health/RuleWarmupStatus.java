package com.hengshucredit.rule.server.health;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.time.Instant;
import java.util.UUID;

/**
 * 保存每轮生产规则预热的执行标识、时间、统计和失败建议，供健康检查与人工重试使用。
 */
@Component
public class RuleWarmupStatus {
    private RuleWarmupState state = RuleWarmupState.NOT_STARTED;
    private int targetCount;
    private int preparedCount;
    private int failureCount;
    private String runId;
    private Instant startedAt;
    private Instant completedAt;
    private final List<Map<String, Object>> failures = new ArrayList<>();

    /**
     * 校验初始化状态和目标数量后开始首次规则预热。
     *
     * @param targets 待预热的生产规则数量
     */
    public synchronized void start(int targets) {
        if (targets < 0) throw new IllegalArgumentException("规则预热目标数不能为负数");
        if (state != RuleWarmupState.NOT_STARTED) {
            throw new IllegalStateException("规则预热已经开始");
        }
        begin(targets);
    }

    /**
     * 允许修复规则/函数后在不重启进程的情况下重新执行预热。
     *
     * @param targets 本次重新预热的规则总数
     */
    public synchronized void retry(int targets) {
        if (targets < 0) throw new IllegalArgumentException("规则预热目标数不能为负数");
        if (state == RuleWarmupState.WARMING) {
            throw new IllegalStateException("规则预热正在进行中");
        }
        begin(targets);
    }

    /**
     * 清空历史失败信息并为本轮规则预热分配新的运行标识和开始时间。
     *
     * @param targets 本次需要准备的规则数量
     */
    private void begin(int targets) {
        targetCount = targets;
        preparedCount = 0;
        failureCount = 0;
        failures.clear();
        runId = UUID.randomUUID().toString();
        startedAt = Instant.now();
        completedAt = null;
        state = RuleWarmupState.WARMING;
    }

    /**
     * 在预热阶段登记一条已成功准备的规则。
     */
    public synchronized void recordPrepared() {
        requireWarming();
        preparedCount++;
    }

    /**
     * 在没有制品身份时按规则定义和版本记录预热失败。
     *
     * @param definitionId 规则定义主键
     * @param version 业务版本
     * @param failure 准备失败原因
     */
    public synchronized void recordFailure(Long definitionId, Integer version, Throwable failure) {
        recordFailure(definitionId, version, null, null, failure);
    }

    /**
     * 累计规则预热失败并保存前二十项的可定位诊断和修复建议。
     *
     * @param definitionId 规则定义主键
     * @param version 规则版本号
     * @param revisionId 待准备的修订主键
     * @param artifactDigest 发布制品摘要
     * @param failure 预热时捕获的异常
     */
    public synchronized void recordFailure(Long definitionId, Integer version, Long revisionId,
                                           String artifactDigest, Throwable failure) {
        requireWarming();
        failureCount++;
        if (failures.size() >= 20) return;
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("definitionId", definitionId);
        detail.put("version", version);
        detail.put("revisionId", revisionId);
        detail.put("artifactDigest", artifactDigest);
        String message = failure == null ? "未知预热错误" : failure.getMessage();
        detail.put("message", message);
        detail.put("code", failureCode(message));
        detail.put("title", failureTitle(message));
        detail.put("nextAction", failureNextAction(message));
        failures.add(detail);
    }

    /**
     * 从预热错误中区分函数未绑定、脚本错误和制品失效。
     *
     * @param message 诊断提示
     * @return 稳定的问题分类编码
     */
    private static String failureCode(String message) {
        if (message == null) return "WARMUP_FAILED";
        if (message.contains("函数未绑定") || message.contains("FUNCTION_NOT_BOUND")) return "FUNCTION_NOT_BOUND";
        if (message.contains("语法") || message.contains("SYNTAX_ERROR") || message.contains("编译脚本")) return "INVALID_SCRIPT";
        if (message.contains("制品") || message.contains("artifact") || message.contains("绑定")) return "ARTIFACT_INVALID";
        return "WARMUP_FAILED";
    }

    /**
     * 将规则预热错误类别转换为界面标题。
     *
     * @param message 诊断提示
     * @return 面向操作人的错误标题
     */
    private static String failureTitle(String message) {
        return switch (failureCode(message)) {
            case "FUNCTION_NOT_BOUND" -> "脚本函数未绑定";
            case "INVALID_SCRIPT" -> "发布脚本无法编译";
            case "ARTIFACT_INVALID" -> "发布制品不可用";
            default -> "规则预热失败";
        };
    }

    /**
     * 按预热失败原因提示修正函数、脚本或依赖并重新发布。
     *
     * @param message 诊断提示
     * @return 与当前错误对应的修复建议
     */
    private static String failureNextAction(String message) {
        return switch (failureCode(message)) {
            case "FUNCTION_NOT_BOUND" -> "在规则设计器中重新选择对应函数，保存并重新编译发布";
            case "INVALID_SCRIPT" -> "打开规则设计器修复配置或脚本，编译通过后重新发布";
            case "ARTIFACT_INVALID" -> "检查制品依赖和固定版本绑定，生成新制品后重新发布";
            default -> "打开规则详情查看错误，修复后重新发布并点击预热重试";
        };
    }

    /**
     * 根据失败计数结束规则预热并记录完成时间。
     */
    public synchronized void complete() {
        requireWarming();
        state = failureCount == 0 ? RuleWarmupState.READY : RuleWarmupState.FAILED;
        completedAt = Instant.now();
    }

    /**
     * 为健康指示器读取当前规则预热阶段。
     *
     * @return 当前规则预热状态
     */
    public synchronized RuleWarmupState getState() {
        return state;
    }

    /**
     * 汇总生产规则本次预热的运行身份、时间和失败原因。
     *
     * @return 可供运维页面查看的进度及错误快照
     */
    public synchronized Map<String, Object> details() {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("targetScope", "PRODUCTION_ACTIVE");
        details.put("state", state.name());
        details.put("targetCount", targetCount);
        details.put("preparedCount", preparedCount);
        details.put("failureCount", failureCount);
        details.put("runId", runId);
        details.put("startedAt", startedAt);
        details.put("completedAt", completedAt);
        details.put("failures", List.copyOf(failures));
        return details;
    }

    /**
     * 防止在未开始或已结束的预热轮次中修改统计值。
     */
    private void requireWarming() {
        if (state != RuleWarmupState.WARMING) {
            throw new IllegalStateException("规则预热不在进行中");
        }
    }
}
