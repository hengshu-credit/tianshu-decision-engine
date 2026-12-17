package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.core.engine.QLExpressEngine;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionVersion;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.model.entity.RuleVersionBinding;
import com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService;
import com.hengshucredit.rule.server.health.RuleWarmupStatus;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionVersionMapper;
import com.hengshucredit.rule.server.mapper.RuleVersionBindingMapper;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 在规则激活前准备脚本，并在应用启动时预热有效发布及仍被引用的固定版本。 */
@Service
public class RuleScriptPreparationService implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(RuleScriptPreparationService.class);
    @Resource private QLExpressEngine engine;
    @Resource private FunctionRegistrar functionRegistrar;
    @Resource @Lazy private RuleRuntimeInvoker runtimeInvoker;
    @Resource @Lazy private RuleDefinitionService definitionService;
    @Resource private RuleVariableService variableService;
    @Resource private RuleFunctionService functionService;
    @Resource private ArtifactRuntimeSnapshotService snapshots;
    @Resource private RulePublishedMapper publishedMapper;
    @Resource private RuleVersionBindingMapper bindingMapper;
    @Resource private RuleDefinitionVersionMapper versionMapper;
    @Resource private RuleVersionBindingService versionService;
    @Resource private RuleWarmupStatus warmupStatus = new RuleWarmupStatus();
    private String lastWarmupFailureMessage;

    /**
     * 读取已验证的制品描述并预编译冻结脚本，准备阶段不需要加载模型权重。
     *
     * @param artifactId 规则制品主键
     * @param definitionId 规则定义主键
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 可复用的已准备脚本
     */
    public QLExpressEngine.PreparedScript prepareArtifact(Long artifactId, Long definitionId, Long projectId) {
        return prepareSnapshot(snapshots.loadVerifiedMetadata(artifactId, definitionId, projectId));
    }

    /**
     * 复用激活流程已取得的制品，完成脚本准备并交回同一冻结目录。
     *
     * @param artifact 待激活的制品记录
     * @param definitionId 规则定义主键
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 已经预编译的规则元数据快照
     */
    ArtifactRuntimeSnapshotService.RuntimeSnapshot prepareForActivation(com.hengshucredit.rule.model.entity.DecisionArtifact artifact,
                                                                       Long definitionId, Long projectId) {
        var snapshot = snapshots.loadVerifiedMetadata(artifact, definitionId, projectId);
        prepareSnapshot(snapshot);
        return snapshot;
    }

    /**
     * 按冻结函数和常量注册执行依赖，再准备运行脚本。
     *
     * @param snapshot 当前版本的冻结执行快照
     * @return 对应制品的预编译结果
     */
    private QLExpressEngine.PreparedScript prepareSnapshot(ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot) {
        runtimeInvoker.register(engine.getRunner());
        var bindings = functionRegistrar.prepareFunctions(snapshot.getFunctions(), engine.getRunner());
        var prepared = engine.prepare(snapshot.getCompiledScript(), constantNames(snapshot.getVariables()));
        functionRegistrar.validateFunctionBindings(prepared.functionNames(), bindings, engine.getRunner());
        return prepared;
    }

    /**
     * 在未提供冻结制品时按项目可用函数与常量预编译。
     *
     * @param script 待预编译的规则脚本
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 带项目运行依赖的脚本
     */
    public QLExpressEngine.PreparedScript prepareProject(String script, Long projectId) {
        runtimeInvoker.register(engine.getRunner());
        var bindings = functionRegistrar.prepareFunctions(functionService.listByProject(projectId), engine.getRunner());
        List<RuleVariable> variables = projectId != null && projectId > 0
                ? variableService.listByProject(projectId, null) : variableService.listGlobalOnly();
        var prepared = engine.prepare(script, constantNames(variables));
        functionRegistrar.validateFunctionBindings(prepared.functionNames(), bindings, engine.getRunner());
        return prepared;
    }

    /**
     * 从常量定义提取执行时需要识别的脚本根名称。
     *
     * @param variables 当前运行范围内的变量与常量
     * @return 用于准备阶段的常量名集合
     */
    static Set<String> constantNames(List<RuleVariable> variables) {
        Set<String> names = new LinkedHashSet<>();
        for (RuleVariable variable : variables == null ? Collections.<RuleVariable>emptyList() : variables) {
            if (!"CONSTANT".equals(variable.getVarSource())) continue;
            String name = variable.getScriptName();
            if (name == null || name.isBlank()) name = variable.getVarCode();
            if (name != null && !name.isBlank()) names.add(name.trim().split("\\.", 2)[0]);
        }
        return names;
    }

    /**
     * 为已发布规则选择制品或兼容项目路径，规则定义缺失时拒绝预热。
     *
     * @param published 生效的规则发布记录
     */
    private void preparePublished(RulePublished published) {
        RuleDefinition definition = definitionService.getById(published.getDefinitionId());
        if (definition == null) throw new IllegalStateException("预热规则缺少定义: " + published.getDefinitionId());
        if (published.getArtifactId() == null) {
            prepareProject(published.getCompiledScript(), definition.getProjectId());
        } else {
            prepareArtifact(published.getArtifactId(), published.getDefinitionId(), definition.getProjectId());
        }
    }

    /**
     * Spring 启动完成后触发生产版本预热。
     *
     * @param args 应用启动参数，本次预热无需单独参数
     */
    @Override
    public void run(ApplicationArguments args) {
        warmupPublishedRules();
    }

    /**
     * 只预热线上发布与仍处生产绑定状态的固定版本，排除草稿、审核中及下线版本。启动和运维重试共用此入口。
     *
     * @return 供就绪检查和运维查看的逐项预热状态
     */
    public synchronized java.util.Map<String, Object> warmupPublishedRules() {
        List<RulePublished> publishedRules = publishedMapper.selectList(
                new LambdaQueryWrapper<RulePublished>().eq(RulePublished::getStatus, 1));
        List<WarmupCandidate> targets = collectWarmupTargets(publishedRules);
        if (warmupStatus.getState() == com.hengshucredit.rule.server.health.RuleWarmupState.NOT_STARTED) {
            warmupStatus.start(targets.size());
        } else {
            warmupStatus.retry(targets.size());
        }
        int count = 0;
        int failed = 0;
        for (WarmupCandidate target : targets) {
            if (target.failure() != null) {
                failed++;
                warmupStatus.recordFailure(target.definitionId(), target.version(),
                        target.revisionId(), target.artifactDigest(), target.failure());
            } else if (warm(target.published())) {
                count++;
                warmupStatus.recordPrepared();
            } else {
                failed++;
                RulePublished published = target.published();
                warmupStatus.recordFailure(published.getDefinitionId(), published.getVersion(),
                        published.getRevisionId(), published.getArtifactDigest(),
                        new IllegalStateException(lastWarmupFailureMessage == null
                                ? "规则发布版本预热失败" : lastWarmupFailureMessage));
            }
        }
        warmupStatus.complete();
        log.info("QLExpress prepared {} active rule versions before readiness; {} rejected", count, failed);
        return warmupStatus.details();
    }

    /**
     * 合并当前发布与可执行的固定版本，无法解析的版本保留失败原因供展示。
     *
     * @param publishedRules 当前在线发布记录
     * @return 本轮需要检查的预热候选
     */
    private List<WarmupCandidate> collectWarmupTargets(List<RulePublished> publishedRules) {
        List<WarmupCandidate> targets = new java.util.ArrayList<>();
        for (RulePublished published : publishedRules) {
            targets.add(new WarmupCandidate(published, published.getDefinitionId(), published.getVersion(),
                    published.getRevisionId(), published.getArtifactDigest(), null));
            for (RuleVersionBinding binding : bindingMapper.selectList(new LambdaQueryWrapper<RuleVersionBinding>()
                    .eq(RuleVersionBinding::getDefinitionId, published.getDefinitionId())
                    .eq(RuleVersionBinding::getStatus, 1))) {
                if (java.util.Objects.equals(binding.getVersionNo(), published.getVersion())) continue;
                RuleDefinitionVersion version;
                try {
                    version = versionMapper.selectById(binding.getSnapshotId());
                } catch (RuntimeException invalid) {
                    targets.add(new WarmupCandidate(null, published.getDefinitionId(), binding.getVersionNo(),
                            null, null, invalid));
                    log.error("QLExpress warmup could not load rule id={} binding={} version={}: {}",
                            published.getDefinitionId(), binding.getId(), binding.getVersionNo(), invalid.getMessage());
                    continue;
                }
                if (version == null || version.getArtifactId() == null || version.getRevisionId() == null) {
                    log.info("Skipping non-executable legacy binding {} without an artifact", binding.getId());
                    continue;
                }
                try {
                    RulePublished selected = versionService.resolvePublished(published, binding.getId());
                    if (selected == null) {
                        targets.add(new WarmupCandidate(null, published.getDefinitionId(), binding.getVersionNo(),
                                version.getRevisionId(), version.getArtifactDigest(),
                                new IllegalStateException("固定版本未解析到发布制品")));
                    } else {
                        targets.add(new WarmupCandidate(selected, published.getDefinitionId(), binding.getVersionNo(),
                                selected.getRevisionId(), selected.getArtifactDigest(), null));
                    }
                } catch (RuntimeException invalid) {
                    targets.add(new WarmupCandidate(null, published.getDefinitionId(), binding.getVersionNo(),
                            version.getRevisionId(), version.getArtifactDigest(), invalid));
                    log.error("QLExpress warmup rejected rule id={} binding={} version={}: {}",
                            published.getDefinitionId(), binding.getId(), binding.getVersionNo(), invalid.getMessage());
                }
            }
        }
        return targets;
    }

    /**
     * 尝试准备单个发布版本，失败时保留错误供汇总并继续检查其他目标。
     *
     * @param published 生效的规则发布记录
     * @return 该版本是否完成预热
     */
    private boolean warm(RulePublished published) {
        lastWarmupFailureMessage = null;
        try {
            preparePublished(published);
            return true;
        } catch (RuntimeException invalid) {
            lastWarmupFailureMessage = invalid.getMessage();
            log.error("QLExpress warmup rejected rule id={} version={}: {}",
                    published.getDefinitionId(), published.getVersion(), invalid.getMessage());
            return false;
        }
    }

    /**
     * 记录预热目标的版本与制品身份，解析失败也保留诊断以便逐项追踪。
     *
     * @param published 生效的规则发布记录
     * @param definitionId 规则定义主键
     * @param version 指定的版本号
     * @param revisionId 规则修订主键
     * @param artifactDigest 冻结制品摘要
     * @param failure 无法解析预热目标时的原因
     */
    private record WarmupCandidate(RulePublished published, Long definitionId, Integer version,
                                   Long revisionId, String artifactDigest, Throwable failure) { }
}
