package com.hengshucredit.rule.server.governance;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.*;
import com.hengshucredit.rule.server.mapper.*;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

/**
 * 仅在规则从未通过审批且从未发布时允许直接丢弃，锁定定义后核对历史证据并记录删除事件。
 */
@Service
public class RuleDraftDeletionService {
    @Resource private RuleDefinitionMapper definitionMapper;
    @Resource private RuleRevisionMapper revisionMapper;
    @Resource private RulePublishedMapper publishedMapper;
    @Resource private RuleDefinitionVersionMapper versionMapper;
    @Resource private GovernanceApprovalRequestMapper requestMapper;
    @Resource private GovernedResourceVersionMapper governedVersionMapper;
    @Resource private RuleLifecycleEventMapper eventMapper;

    // 调用方负责开启事务。审批、提交和删除共用同一份规则定义行锁。
    /**
     * 删除前锁读规则定义，防止与提交或审批并发修改。
     *
     * @param id 规则定义主键
     * @return 未删除的规则定义
     */
    public RuleDefinition lock(Long id) {
        RuleDefinition definition = definitionMapper.selectOne(new LambdaQueryWrapper<RuleDefinition>()
                .eq(RuleDefinition::getId, id).last("FOR UPDATE"));
        if (definition == null || Integer.valueOf(-1).equals(definition.getStatus())) {
            throw new IllegalArgumentException("规则不存在或已删除，请刷新列表");
        }
        return definition;
    }

    /**
     * 综合审批、修订、制品及旧版发布证据识别从未批准的新增规则。
     *
     * @param definition 已锁定的规则定义
     * @return 无历史批准或发布证据时为 true
     */
    public boolean isUnapproved(RuleDefinition definition) {
        Long id = definition.getId();
        if (!Integer.valueOf(0).equals(definition.getStatus())
                || definition.getPublishedVersion() != null && definition.getPublishedVersion() > 0) return false;
        if (requestMapper.selectCount(new LambdaQueryWrapper<GovernanceApprovalRequest>()
                .eq(GovernanceApprovalRequest::getResourceType, "RULE")
                .eq(GovernanceApprovalRequest::getResourceId, id)
                .eq(GovernanceApprovalRequest::getStatus, "APPROVED")) > 0) return false;
        if (governedVersionMapper.selectCount(new LambdaQueryWrapper<GovernedResourceVersion>()
                .eq(GovernedResourceVersion::getResourceType, "RULE")
                .eq(GovernedResourceVersion::getResourceId, id)
                .isNotNull(GovernedResourceVersion::getApprovalRequestId)) > 0) return false;
        if (revisionMapper.selectCount(new LambdaQueryWrapper<RuleRevision>()
                .eq(RuleRevision::getDefinitionId, id)
                .and(q -> q.in(RuleRevision::getState, "APPROVED", "PUBLISHED", "OFFLINE")
                        .or().isNotNull(RuleRevision::getArtifactId)
                        .or().isNotNull(RuleRevision::getApproveTime)
                        .or().isNotNull(RuleRevision::getPublishTime))) > 0) return false;
        // Include offline and legacy publications; status=0 is not proof of never having shipped.
        return publishedMapper.selectCount(new LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getDefinitionId, id)) == 0
                && versionMapper.selectCount(new LambdaQueryWrapper<RuleDefinitionVersion>()
                .eq(RuleDefinitionVersion::getDefinitionId, id)) == 0;
    }

    /**
     * 将未获审批的草稿或评审中修订标记删除，写入生命周期事件并软删除定义。
     *
     * @param definition 已确认可直接丢弃的规则定义
     * @param actor 当前操作人标识
     */
    public void discard(RuleDefinition definition, String actor) {
        for (RuleRevision revision : revisionMapper.selectList(new LambdaQueryWrapper<RuleRevision>()
                .eq(RuleRevision::getDefinitionId, definition.getId())
                .in(RuleRevision::getState, "DRAFT", "REVIEW"))) {
            String fromState = revision.getState();
            revision.setState("DELETED");
            revision.setUpdateBy(actor);
            if (revisionMapper.updateById(revision) != 1) throw new IllegalStateException("草稿已变化，请刷新后重试");
            RuleLifecycleEvent event = new RuleLifecycleEvent();
            event.setDefinitionId(definition.getId());
            event.setRevisionId(revision.getId());
            event.setAction("DELETE_UNAPPROVED");
            event.setFromState(fromState);
            event.setToState("DELETED");
            event.setActor(actor);
            event.setComment("删除从未审批通过、从未发布的新增规则");
            if (eventMapper.insert(event) != 1) throw new IllegalStateException("删除草稿审计记录写入失败");
        }
        definition.setStatus(-1);
        definition.setUpdateBy(actor);
        if (definitionMapper.updateById(definition) != 1) throw new IllegalStateException("规则已变化，请刷新后重试");
    }
}
