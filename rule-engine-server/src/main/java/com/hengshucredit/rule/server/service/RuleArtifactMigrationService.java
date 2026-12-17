package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.DecisionArtifact;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import com.hengshucredit.rule.model.entity.RuleLifecycleEvent;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.server.artifact.DecisionArtifactService;
import com.hengshucredit.rule.server.mapper.RuleDefinitionContentMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionMapper;
import com.hengshucredit.rule.server.mapper.RuleLifecycleEventMapper;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import jakarta.annotation.Resource;
import lombok.Data;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/** 为历史规则补齐制品关联，保留迁移结果供后续排查。 */
@Service
public class RuleArtifactMigrationService {
    private static final String MIGRATION_ACTOR = "SYSTEM_MIGRATION";

    @Resource
    private RuleDefinitionMapper definitionMapper;
    @Resource
    private RuleDefinitionContentMapper contentMapper;
    @Resource
    private RulePublishedMapper publishedMapper;
    @Resource
    private RuleRevisionMapper revisionMapper;
    @Resource
    private RuleLifecycleEventMapper eventMapper;
    @Resource
    private DecisionArtifactService artifactService;

    /**
     * 遍历存量规则，跳过已有有效修订的定义，仅对符合条件的未完成迁移重试。
     *
     * @return 本轮迁移、跳过和待处理情况
     */
    public MigrationReport migrateAll() {
        MigrationReport report = new MigrationReport();
        for (RuleDefinition definition : loadDefinitions()) {
            RuleRevision existing = loadExistingRevision(definition.getId());
            RulePublished published = loadPublished(definition.getId());
            if (existing != null && !canResume(existing, published)) {
                report.skipped++;
                continue;
            }
            migrateDefinition(definition, published, existing, report);
        }
        return report;
    }

    /**
     * 结合迁移操作人和线上制品状态判断能否继续上次迁移。
     *
     * @param revision 操作所针对的规则修订
     * @param published 已发布规则及其执行内容
     * @return 允许修复尚未完成制品绑定的旧迁移时为 true
     */
    private boolean canResume(RuleRevision revision, RulePublished published) {
        return revision != null
                && MIGRATION_ACTOR.equals(revision.getCreateBy())
                && published != null
                && Integer.valueOf(1).equals(published.getStatus())
                && published.getArtifactId() == null
                && !"PUBLISHED".equals(revision.getState());
    }

    /**
     * 迁移单条规则，区分线上与草稿内容。新制品与线上脚本不一致时保留原运行内容并记录问题。
     *
     * @param definition 目标规则定义及其项目归属
     * @param published 已发布规则及其执行内容
     * @param existingRevision 上次迁移已写出的修订，首次处理为空
     * @param report 累积本次迁移计数与失败信息的报告
     */
    private void migrateDefinition(RuleDefinition definition, RulePublished published,
                                   RuleRevision existingRevision, MigrationReport report) {
        RuleDefinitionContent content = loadContent(definition.getId());
        boolean online = published != null && Integer.valueOf(1).equals(published.getStatus());
        RuleRevision revision = existingRevision == null
                ? migrationRevision(definition, content, published, online) : existingRevision;
        if (existingRevision == null) {
            insertRevision(revision);
        } else {
            revision.setState("REVIEW");
            revision.setUpdateBy(MIGRATION_ACTOR);
            revision.setUpdateTime(LocalDateTime.now());
            updateRevision(revision);
        }

        if (!online) {
            insertMigrationEvent(revision, "MIGRATE_DRAFT", "Legacy draft revision created");
            report.draftCreated++;
            return;
        }

        try {
            DecisionArtifact artifact = buildArtifact(revision.getId(), definition.getId());
            DecisionArtifactService.RuntimeProjection projection =
                    loadRuntimeProjection(artifact, published);
            verifySameRuntimeProjection(projection, published);
            LocalDateTime now = LocalDateTime.now();
            revision.setState("PUBLISHED");
            revision.setArtifactId(artifact.getId());
            revision.setApproveBy(MIGRATION_ACTOR);
            revision.setApproveTime(now);
            revision.setPublishBy(MIGRATION_ACTOR);
            revision.setPublishTime(now);
            revision.setUpdateBy(MIGRATION_ACTOR);
            revision.setUpdateTime(now);
            updateRevision(revision);

            published.setRevisionId(revision.getId());
            published.setArtifactId(artifact.getId());
            published.setArtifactDigest(artifact.getArtifactDigest());
            updatePublished(published);
            insertMigrationEvent(revision, "MIGRATE_PUBLISHED_ARTIFACT",
                    artifact.getArtifactDigest());
            report.publishedArtifactCreated++;
        } catch (RuntimeException error) {
            revision.setState("DRAFT");
            revision.setArtifactId(null);
            revision.setUpdateBy(MIGRATION_ACTOR);
            revision.setUpdateTime(LocalDateTime.now());
            updateRevision(revision);
            String details = error.getMessage() == null ? error.getClass().getSimpleName()
                    : error.getMessage();
            insertMigrationEvent(revision, "MIGRATE_UNRESOLVED", details);
            report.unresolved++;
            report.issues.add("definitionId=" + definition.getId() + ": " + details);
        }
    }

    /**
     * 按现有发布信息或工作区构造迁移修订，补充来源和版本元数据。
     *
     * @param definition 目标规则定义及其项目归属
     * @param content 旧工作区内容
     * @param published 已发布规则及其执行内容
     * @param online 当前是否有在用发布记录
     * @return 尚待保存的兼容修订
     */
    private RuleRevision migrationRevision(RuleDefinition definition,
                                           RuleDefinitionContent content,
                                           RulePublished published,
                                           boolean online) {
        RuleRevision revision = new RuleRevision();
        revision.setDefinitionId(definition.getId());
        Integer version = published == null ? definition.getCurrentVersion() : published.getVersion();
        revision.setRevisionNo(version == null || version <= 0 ? 1 : version);
        revision.setState(online ? "REVIEW" : "DRAFT");
        revision.setModelJson(published != null && published.getModelJson() != null
                ? published.getModelJson() : content == null ? "{}" : content.getModelJson());
        revision.setCompiledScript(published != null && published.getCompiledScript() != null
                ? published.getCompiledScript() : content == null ? null : content.getCompiledScript());
        revision.setCompiledType(published != null && published.getCompiledType() != null
                ? published.getCompiledType() : content == null ? null : content.getCompiledType());
        revision.setOpenApiConfigJson(content == null ? null : content.getOpenApiConfigJson());
        revision.setLockVersion(0);
        revision.setCreateBy(MIGRATION_ACTOR);
        revision.setCreateTime(LocalDateTime.now());
        revision.setUpdateBy(MIGRATION_ACTOR);
        revision.setUpdateTime(LocalDateTime.now());
        return revision;
    }

    /**
     * 为迁移任务枚举未逻辑删除的规则。
     *
     * @return 需要核对修订及制品归属的定义集合
     */
    protected List<RuleDefinition> loadDefinitions() {
        return definitionMapper.selectList(new LambdaQueryWrapper<RuleDefinition>()
                .and(wrapper -> wrapper.isNull(RuleDefinition::getStatus)
                        .or().ne(RuleDefinition::getStatus, -1))
                .orderByAsc(RuleDefinition::getId));
    }

    /**
     * 查询规则已有的最近修订，供判断是否需要恢复迁移。
     *
     * @param definitionId 规则定义主键
     * @return 最近修订，没有历史时为空
     */
    protected RuleRevision loadExistingRevision(Long definitionId) {
        return revisionMapper.selectOne(new LambdaQueryWrapper<RuleRevision>()
                .eq(RuleRevision::getDefinitionId, definitionId)
                .orderByDesc(RuleRevision::getRevisionNo)
                .last("LIMIT 1"));
    }

    /**
     * 加载旧版规则设计内容供迁移。
     *
     * @param definitionId 规则定义主键
     * @return 原工作区记录，缺失时为空
     */
    protected RuleDefinitionContent loadContent(Long definitionId) {
        return contentMapper.selectOne(new LambdaQueryWrapper<RuleDefinitionContent>()
                .eq(RuleDefinitionContent::getDefinitionId, definitionId)
                .last("LIMIT 1"));
    }

    /**
     * 检索规则在用的上线记录。
     *
     * @param definitionId 规则定义主键
     * @return 当前发布内容，没有上线版本时为空
     */
    protected RulePublished loadPublished(Long definitionId) {
        return publishedMapper.selectOne(new LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getDefinitionId, definitionId)
                .eq(RulePublished::getStatus, 1)
                .last("LIMIT 1"));
    }

    /**
     * 写入为历史规则补建的修订并取得新主键。
     *
     * @param revision 操作所针对的规则修订
     */
    protected void insertRevision(RuleRevision revision) {
        revisionMapper.insert(revision);
    }

    /**
     * 以修订主键回写制品和迁移状态。
     *
     * @param revision 操作所针对的规则修订
     */
    protected void updateRevision(RuleRevision revision) {
        revisionMapper.updateById(revision);
    }

    /**
     * 以系统迁移身份为已批准内容构建决策制品。
     *
     * @param revisionId 规则修订主键
     * @param definitionId 当前迁移规则的归属标识，制品构建按修订主键定位
     * @return 迁移后可核对的冻结制品
     */
    protected DecisionArtifact buildArtifact(Long revisionId, Long definitionId) {
        return artifactService.buildApprovedArtifact(revisionId, MIGRATION_ACTOR);
    }

    /**
     * 从新生成的制品读取可执行脚本和模型信息。
     *
     * @param artifact 待检查或加载的决策制品
     * @param published 同次迁移的原发布记录，实际读取以制品主键为准
     * @return 用于与原线上内容核对的运行投影
     */
    protected DecisionArtifactService.RuntimeProjection loadRuntimeProjection(
            DecisionArtifact artifact, RulePublished published) {
        return artifactService.loadRuntimeProjection(artifact.getId());
    }

    /**
     * 比较新制品运行内容与原发布记录，不一致时抛出冲突以保留原线上版本。
     *
     * @param projection 从新制品中提取的运行时投影
     * @param published 已发布规则及其执行内容
     */
    private void verifySameRuntimeProjection(DecisionArtifactService.RuntimeProjection projection,
                                             RulePublished published) {
        if (projection == null
                || !same(projection.getModelJson(), published.getModelJson())
                || !same(projection.getCompiledScript(), published.getCompiledScript())) {
            throw new IllegalStateException("迁移制品运行投影与当前线上规则不一致，已保留原运行版本");
        }
    }

    /**
     * 精确比较两份可空的运行内容。
     *
     * @param left 原运行内容
     * @param right 待核验的制品内容
     * @return 两者同为空或内容相同时为 true
     */
    private boolean same(String left, String right) {
        return left == null ? right == null : left.equals(right);
    }

    /**
     * 将核对通过的修订与制品身份回写到原发布记录。
     *
     * @param published 已发布规则及其执行内容
     */
    protected void updatePublished(RulePublished published) {
        publishedMapper.updateById(published);
    }

    /**
     * 写入来源为迁移的生命周期事件，保存所涉修订和处理信息。
     *
     * @param revision 操作所针对的规则修订
     * @param action 迁移操作编码
     * @param details 本次迁移的附加说明
     */
    protected void insertMigrationEvent(RuleRevision revision, String action, String details) {
        RuleLifecycleEvent event = new RuleLifecycleEvent();
        event.setDefinitionId(revision.getDefinitionId());
        event.setRevisionId(revision.getId());
        event.setAction(action);
        event.setToState(revision.getState());
        event.setActor(MIGRATION_ACTOR);
        event.setRequestSource("MIGRATION");
        event.setArtifactDigest("PUBLISHED".equals(revision.getState()) ? details : null);
        event.setDetailsJson(details);
        event.setCreateTime(LocalDateTime.now());
        eventMapper.insert(event);
    }

    /** 本轮存量规则迁移的汇总，用于核对已处理、跳过或需要人工处理的定义。 */
    @Data
    public static class MigrationReport {
        private int draftCreated;
        private int publishedArtifactCreated;
        private int unresolved;
        private int skipped;
        private List<String> issues = new ArrayList<>();
    }
}
