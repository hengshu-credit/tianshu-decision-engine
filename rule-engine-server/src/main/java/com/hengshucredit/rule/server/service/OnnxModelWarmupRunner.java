package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelVersion;
import com.hengshucredit.rule.server.health.OnnxWarmupStatus;
import com.hengshucredit.rule.server.health.OnnxWarmupState;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.mapper.RuleModelMapper;
import com.hengshucredit.rule.server.mapper.RuleModelVersionMapper;
import jakarta.annotation.Resource;
import com.hengshucredit.rule.server.service.onnx.OnnxModelExecutionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.Base64;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Map;

/** 在服务就绪前预热需要的 ONNX 模型并汇报结果。 */
@Component
public class OnnxModelWarmupRunner implements ApplicationRunner {
    @Resource private ModelFileStore modelFiles;

    private static final Logger log = LoggerFactory.getLogger(OnnxModelWarmupRunner.class);

    private final RuleModelMapper modelMapper;
    private final OnnxModelExecutionService executionService;
    private final OnnxWarmupStatus warmupStatus;
    @Resource private RuleModelVersionMapper versionMapper;
    private final java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * 初始化ONNX模型预热运行器所需的协作组件。
     *
     * @param modelMapper 模型数据访问接口
     * @param executionService ONNX模型执行业务服务
     * @param warmupStatus 预热状态
     */
    public OnnxModelWarmupRunner(RuleModelMapper modelMapper,
                                 OnnxModelExecutionService executionService,
                                 OnnxWarmupStatus warmupStatus) {
        this.modelMapper = modelMapper;
        this.executionService = executionService;
        this.warmupStatus = warmupStatus;
    }

    /**
     * 运行ONNX模型预热运行器。
     *
     * @param args 调用参数，按目标方法声明的顺序传入
     */
    @Override
    public void run(ApplicationArguments args) {
        warmup(false);
    }

    /**
     * 对预热失败的模型重新发起准备。
     *
     * @return 本轮模型预热的状态和诊断
     */
    public Map<String, Object> retryWarmup() {
        return warmup(true);
    }

    /**
     * 加载需要预热的模型并记录执行结果。供 {@code run} 使用。
     *
     * @param retry 是否重试
     * @return 本轮模型预热的状态和诊断
     */
    private Map<String, Object> warmup(boolean retry) {
        if (!running.compareAndSet(false, true)) return warmupStatus.details();
        try {
            if (retry) warmupStatus.resetForRetry();
            else if (warmupStatus.getState() != OnnxWarmupState.NOT_STARTED) return warmupStatus.details();
            preloadPublishedModels();
            return warmupStatus.details();
        } finally {
            running.set(false);
        }
    }

    /** 预先加载当前已发布且需要推理的模型。供 {@code warmup} 使用。 */
    private void preloadPublishedModels() {
        List<RuleModel> candidates;
        try {
            candidates = modelMapper.selectList(new QueryWrapper<RuleModel>()
                    .select("id", "model_code", "model_name", "model_format", "status", "preload_on_startup", "published_version", "project_id")
                    .eq("status", 1).eq("preload_on_startup", 1).gt("published_version", 0));
        } catch (RuntimeException | LinkageError e) {
            warmupStatus.fail(e);
            log.error("查询 ONNX 启动预热候选失败", e);
            return;
        }
        List<WarmupTarget> targets = new ArrayList<>();
        for (RuleModel candidate : candidates == null
                ? Collections.<RuleModel>emptyList() : candidates) {
            if (!requiresWarmup(candidate)) continue;
            try {
                // 先读发布快照元信息，避免一次载入所有大模型；不按主表编辑中的格式判断。
                RuleModelVersion version = versionMapper.selectOne(new QueryWrapper<RuleModelVersion>()
                        .select("id", "model_id", "version", "model_format", "status")
                        .eq("model_id", candidate.getId()).eq("version", candidate.getPublishedVersion()));
                validatePublishedVersion(candidate, version);
                if ("ONNX".equals(effectiveFormat(candidate, version))) {
                    targets.add(new WarmupTarget(candidate, version.getId(), null));
                }
            } catch (RuntimeException | LinkageError e) {
                targets.add(new WarmupTarget(candidate, null, e));
            }
        }
        warmupStatus.start(targets.size());
        for (WarmupTarget target : targets) {
            RuleModel candidate = target.model();
            try {
                if (target.failure() != null) throw new IllegalStateException("发布模型快照读取失败", target.failure());
                RuleModelVersion version = versionMapper.selectById(target.versionId());
                validatePublishedVersion(candidate, version);
                if (!"ONNX".equals(effectiveFormat(candidate, version))) {
                    throw new IllegalStateException("发布 ONNX 模型快照格式已变化");
                }
                byte[] modelBytes = ModelFileStore.bytes(modelFiles, candidate.getProjectId(), version.getModelFileName(), "ONNX", version.getModelContent(), version.getModelDigest());
                if (modelBytes.length == 0) throw new IllegalStateException("发布模型内容为空");
                if (version.getModelDigest() != null && !version.getModelDigest().isBlank()
                        && !version.getModelDigest().equalsIgnoreCase(Sha256Digests.bytes(modelBytes))) {
                    throw new IllegalStateException("发布模型摘要校验失败");
                }
                OnnxModelExecutionService.PreloadOutcome outcome =
                        executionService.preloadWithOutcome(modelBytes, version.getModelConfig());
                warmupStatus.recordSuccess(outcome == OnnxModelExecutionService.PreloadOutcome.CPU_FALLBACK);
                log.info("ONNX 发布模型启动预加载成功: {}({}) version={}",
                        candidate.getModelName(), candidate.getModelCode(), candidate.getPublishedVersion());
            } catch (RuntimeException | LinkageError e) {
                warmupStatus.recordFailure(e, candidate.getId(), candidate.getModelName(), candidate.getPublishedVersion());
                log.error("ONNX 发布模型启动预加载失败: {}({}) version={}",
                        candidate.getModelName(), candidate.getModelCode(), candidate.getPublishedVersion(), e);
            }
        }
        warmupStatus.complete();
    }

    /**
     * 判断当前模型是否需要启动预热。供 {@code preloadPublishedModels} 使用。
     *
     * @param candidate 待核对的候选项
     * @return 当前模型是否需要启动预热
     */
    private boolean requiresWarmup(RuleModel candidate) {
        return candidate != null && Integer.valueOf(1).equals(candidate.getStatus())
                && Integer.valueOf(1).equals(candidate.getPreloadOnStartup())
                && candidate.getPublishedVersion() != null && candidate.getPublishedVersion() > 0;
    }

    /**
     * 在加载前核对版本是否仍然生效。供 {@code preloadPublishedModels} 使用。
     *
     * @param candidate 待核对的候选项
     * @param version 当前操作的版本
     */
    private void validatePublishedVersion(RuleModel candidate, RuleModelVersion version) {
        if (version == null || version.getId() == null
                || !Objects.equals(candidate.getId(), version.getModelId())
                || !Objects.equals(candidate.getPublishedVersion(), version.getVersion())
                || !Integer.valueOf(1).equals(version.getStatus())) {
            throw new IllegalStateException("发布模型快照缺失或不可用，请重新发布: modelId="
                    + candidate.getId() + ", version=" + candidate.getPublishedVersion());
        }
    }

    /**
     * 确定实际加载的模型格式。供 {@code preloadPublishedModels} 使用。
     *
     * @param candidate 待核对的候选项
     * @param version 当前操作的版本
     * @return 实际加载的模型格式
     */
    private String effectiveFormat(RuleModel candidate, RuleModelVersion version) {
        if (version.getModelFormat() != null && !version.getModelFormat().isBlank()) {
            return version.getModelFormat();
        }
        // 早期发布快照没有保存格式；只用生产指针的格式做兼容判定，内容仍来自快照。
        return candidate.getModelFormat();
    }

    /**
     * 封装ONNX模型预热运行器使用的预热目标。
     *
     * @param model 模型配置与文件信息
     * @param versionId 版本记录主键
     * @param failure 捕获的{@code Throwable}，用于保留原始失败原因
     */
    private record WarmupTarget(RuleModel model, Long versionId, Throwable failure) { }
}
