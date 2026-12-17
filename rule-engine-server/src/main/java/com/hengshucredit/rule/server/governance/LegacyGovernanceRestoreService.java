package com.hengshucredit.rule.server.governance;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;
import com.hengshucredit.rule.model.entity.RuleExperiment;
import com.hengshucredit.rule.model.entity.RuleExperimentGroup;
import com.hengshucredit.rule.model.entity.RuleExperimentVersion;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.model.entity.RuleFunctionVersion;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.service.RuleExperimentService;
import com.hengshucredit.rule.server.service.RuleFunctionService;
import com.hengshucredit.rule.server.service.RuleModelService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 将旧模块版本表中的历史快照转换为统一生命周期恢复审批。
 */
@Service
public class LegacyGovernanceRestoreService {

    @Resource
    private GovernanceApprovalService approvalService;
    @Resource
    private RuleModelService modelService;
    @Resource
    private RuleFunctionService functionService;
    @Resource
    private RuleExperimentService experimentService;

    /**
     * 从旧模型历史发起审批，默认以新业务版本恢复。
     *
     * @param modelId 模型主键
     * @param version 原模块模型版本号
     * @param actor 当前操作人标识
     * @return 本次操作后的审批申请记录
     */
    public GovernanceApprovalRequest restoreModel(Long modelId,
                                                  Integer version,
                                                  String actor) {
        return restoreModel(modelId, version, "NEW", actor);
    }

    /**
     * 根据模型历史构建恢复快照，保留旧表主键与业务版本的对应关系。
     *
     * @param modelId 模型主键
     * @param version 原模块模型版本号
     * @param mode 历史版本恢复策略
     * @param actor 当前操作人标识
     * @return 本次操作后的审批申请记录
     */
    public GovernanceApprovalRequest restoreModel(Long modelId, Integer version, String mode, String actor) {
        RuleModel snapshot = modelService.buildRestoreSnapshot(
                modelId, version, true);
        var source = modelService.getVersion(modelId, version);
        return approvalService.createLegacyRestoreDraft(GovernanceResourceTypes.MODEL, modelId, "MODEL_VERSION", source.getId(),
                source.getDisplayVersion(), ResourceSnapshot.ofJson(JSON.toJSONString(snapshot)), mode, actor);
    }

    /**
     * 将旧函数定义按新增版本方式恢复到草稿。
     *
     * @param functionId 函数主键
     * @param version 原模块函数版本号
     * @param actor 当前操作人标识
     * @return 本次操作后的审批申请记录
     */
    public GovernanceApprovalRequest restoreFunction(Long functionId,
                                                     Integer version,
                                                     String actor) {
        return restoreFunction(functionId, version, "NEW", actor);
    }

    /**
     * 读取函数历史并将快照绑定到当前函数，再发起恢复审批。
     *
     * @param functionId 函数主键
     * @param version 原模块函数版本号
     * @param mode 历史版本恢复策略
     * @param actor 当前操作人标识
     * @return 本次操作后的审批申请记录
     */
    public GovernanceApprovalRequest restoreFunction(Long functionId, Integer version, String mode, String actor) {
        RuleFunctionVersion source = functionService.getVersion(
                functionId, version);
        if (source == null) {
            throw new IllegalArgumentException("Version not found");
        }
        RuleFunction snapshot = JSON.parseObject(
                source.getFunctionJson(), RuleFunction.class);
        if (snapshot == null) {
            throw new IllegalArgumentException("历史函数快照无效");
        }
        snapshot.setId(functionId);
        return approvalService.createLegacyRestoreDraft(GovernanceResourceTypes.FUNCTION, functionId, "FUNCTION_VERSION", source.getId(),
                source.getDisplayVersion(), ResourceSnapshot.ofJson(JSON.toJSONString(snapshot)), mode, actor);
    }

    /**
     * 使用旧实验版本创建默认新增版本的恢复申请。
     *
     * @param experimentId 分流实验主键
     * @param version 原模块实验版本号
     * @param actor 当前操作人标识
     * @return 本次操作后的审批申请记录
     */
    public GovernanceApprovalRequest restoreExperiment(
            Long experimentId, Integer version, String actor) {
        return restoreExperiment(experimentId, version, "NEW", actor);
    }

    /**
     * 同时还原实验配置和分组，保留旧版本来源后发起审批。
     *
     * @param experimentId 分流实验主键
     * @param version 原模块实验版本号
     * @param mode 历史版本恢复策略
     * @param actor 当前操作人标识
     * @return 本次操作后的审批申请记录
     */
    public GovernanceApprovalRequest restoreExperiment(Long experimentId, Integer version, String mode, String actor) {
        RuleExperimentVersion source = experimentService.getVersion(
                experimentId, version);
        if (source == null) {
            throw new IllegalArgumentException("Version not found");
        }
        RuleExperiment snapshot = JSON.parseObject(
                source.getExperimentJson(), RuleExperiment.class);
        if (snapshot == null) {
            throw new IllegalArgumentException("历史分流实验快照无效");
        }
        List<RuleExperimentGroup> groups = JSON.parseArray(
                source.getGroupsJson(), RuleExperimentGroup.class);
        snapshot.setId(experimentId);
        snapshot.setGroups(groups == null ? List.of() : groups);
        return approvalService.createLegacyRestoreDraft(GovernanceResourceTypes.EXPERIMENT, experimentId, "EXPERIMENT_VERSION", source.getId(),
                source.getDisplayVersion(), ResourceSnapshot.ofJson(JSON.toJSONString(snapshot)), mode, actor);
    }
}
