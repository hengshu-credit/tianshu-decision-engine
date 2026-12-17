package com.hengshucredit.rule.server.health;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 跟踪当前 ONNX 预热的目标、成功、失败和 CPU 回退数量，限制错误明细规模并支持结束后重试。
 */
@Component
public class OnnxWarmupStatus {

    private OnnxWarmupState state = OnnxWarmupState.NOT_STARTED;
    private int targetCount;
    private int successCount;
    private int failureCount;
    private int cpuFallbackCount;
    private String lastErrorType;
    private final java.util.List<Map<String, Object>> failures = new java.util.ArrayList<>();

    /**
     * 清除上一轮 ONNX 预热统计和错误，预热进行中禁止重置。
     */
    public synchronized void resetForRetry() {
        if (state == OnnxWarmupState.WARMING) throw new IllegalStateException("ONNX 模型仍在预热中");
        state = OnnxWarmupState.NOT_STARTED;
        targetCount = 0;
        successCount = 0;
        failureCount = 0;
        cpuFallbackCount = 0;
        lastErrorType = null;
        failures.clear();
    }

    /**
     * 在尚未启动时登记本轮模型数并进入预热状态。
     *
     * @param targets 非负的预热目标数量
     */
    public synchronized void start(int targets) {
        if (targets < 0) {
            throw new IllegalArgumentException("ONNX warmup target count must not be negative");
        }
        if (state != OnnxWarmupState.NOT_STARTED) {
            throw new IllegalStateException("ONNX warmup has already started");
        }
        targetCount = targets;
        state = OnnxWarmupState.WARMING;
    }

    /**
     * 累计预热成功数量，并区分使用 CPU 回退的模型。
     *
     * @param cpuFallback 本次成功是否使用 CPU 回退
     */
    public synchronized void recordSuccess(boolean cpuFallback) {
        requireWarming();
        successCount++;
        if (cpuFallback) {
            cpuFallbackCount++;
        }
    }

    /**
     * 记录单次预热失败，仅保留最近异常类型。
     *
     * @param failure 模型准备阶段的异常
     */
    public synchronized void recordFailure(Throwable failure) {
        requireWarming();
        failureCount++;
        lastErrorType = failure == null ? "UnknownFailure" : failure.getClass().getSimpleName();
    }

    /**
     * 累计失败并保留前二十个错误模型的身份和版本信息。
     *
     * @param failure 模型准备异常
     * @param modelId 模型主键
     * @param modelName 模型显示名称
     * @param version 发生错误的模型版本
     */
    public synchronized void recordFailure(Throwable failure, Long modelId, String modelName, Integer version) {
        recordFailure(failure);
        if (failures.size() < 20) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("modelId", modelId);
            item.put("modelName", modelName == null || modelName.isBlank() ? "模型 #" + modelId : modelName);
            item.put("version", version);
            item.put("errorType", lastErrorType);
            failures.add(java.util.Collections.unmodifiableMap(item));
        }
    }

    /**
     * 预热流程整体异常时标记失败，禁止将已就绪状态反向改为失败。
     *
     * @param failure 中止本轮预热的异常
     */
    public synchronized void fail(Throwable failure) {
        if (state == OnnxWarmupState.READY) {
            throw new IllegalStateException("Ready ONNX warmup cannot transition to failed");
        }
        failureCount = Math.max(1, failureCount);
        lastErrorType = failure == null ? "UnknownFailure" : failure.getClass().getSimpleName();
        state = OnnxWarmupState.FAILED;
    }

    /**
     * 完成 ONNX 预热，只有没有失败记录时才进入就绪状态。
     */
    public synchronized void complete() {
        requireWarming();
        state = failureCount == 0 ? OnnxWarmupState.READY : OnnxWarmupState.FAILED;
    }

    /**
     * 为就绪检查读取 ONNX 组件当前阶段。
     *
     * @return 预热状态枚举
     */
    public synchronized OnnxWarmupState getState() {
        return state;
    }

    /**
     * 汇总本轮模型准备、失败与 CPU 回退情况。
     *
     * @return 当前预热阶段、统计数量和有限的错误明细
     */
    public synchronized Map<String, Object> details() {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("state", state.name());
        details.put("targetCount", targetCount);
        details.put("successCount", successCount);
        details.put("failureCount", failureCount);
        details.put("cpuFallbackCount", cpuFallbackCount);
        details.put("failures", java.util.List.copyOf(failures));
        if (lastErrorType != null) {
            details.put("lastErrorType", lastErrorType);
        }
        return details;
    }

    /**
     * 仅允许在预热进行中登记 ONNX 结果或结束本轮。
     */
    private void requireWarming() {
        if (state != OnnxWarmupState.WARMING) {
            throw new IllegalStateException("ONNX warmup is not in progress");
        }
    }
}
