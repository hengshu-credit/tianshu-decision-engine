package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelVersion;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import com.hengshucredit.rule.server.governance.GovernanceSecretCodec;
import com.hengshucredit.rule.server.governance.ResourceSnapshot;
import com.hengshucredit.rule.server.mapper.RuleModelMapper;
import com.hengshucredit.rule.server.mapper.RuleModelVersionMapper;
import com.hengshucredit.rule.server.security.PublishedDependencyRead;
import jakarta.annotation.Resource;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 用尚未发布的模型配置试算，避免直接替换线上模型。 */
@Service
public class ModelDraftTestService {
    @Resource @Lazy private GovernanceApprovalService approvals;
    @Resource private GovernanceSecretCodec secrets;
    @Resource private RuleModelMapper models;
    @Resource private RuleModelVersionMapper versions;

    /**
     * 封装模型草稿测试使用的草稿。
     *
     * @param requestId 请求标识
     * @param snapshotDigest 快照摘要
     * @param model 模型配置与文件信息
     */
    public record Draft(Long requestId, String snapshotDigest, RuleModel model) {}

    /**
     * 同一读事务中绑定申请和文件；长时间推理在事务外进行。
     *
     * @param modelId 模型主键
     * @param requestId 请求标识
     * @param actor 操作人标识
     * @return 草稿
     */
    @Transactional(readOnly = true)
    public Draft load(Long modelId, Long requestId, String actor) {
        var request = approvals.requireModelTrialDraft(modelId, requestId, actor);
        if (!Sha256Digests.text(request.getDraftSnapshotJson()).equals(request.getSnapshotDigest())) {
            throw new IllegalArgumentException("模型草稿快照摘要不匹配");
        }
        var value = secrets.restore(new ResourceSnapshot(request.getDraftSnapshotJson(), null,
                request.getSecretPayloadCiphertext(), request.getSecretDigest()));
        String content = (String) value.remove("modelContent");
        Object fileVersionId = value.remove("_modelContentVersionId");
        RuleModel model = JSON.parseObject(CanonicalJson.write(value), RuleModel.class);
        if (model.getId() != null && !modelId.equals(model.getId())
                || owner(request.getProjectId()) != owner(model.getProjectId())
                || model.getInputFields() == null || model.getOutputFields() == null
                || model.getModelDigest() == null || !model.getModelDigest().matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("模型草稿缺少可验证的文件、归属或字段配置");
        }
        model.setId(modelId);
        if (content == null || content.isBlank()) {
            content = "CREATE".equals(request.getAction()) ? workspaceFile(model) : versionFile(model, fileVersionId);
        }
        if (content == null || content.isBlank() || !model.getModelDigest().equals(ModelFileStore.contentDigest(content)))
            throw new IllegalArgumentException("模型草稿文件与摘要不一致");
        model.setModelContent(content);
        // 0 仅用作内存中根组件的标识，不占用或冒充业务版本。
        model.setCurrentVersion(0);
        return new Draft(requestId, request.getSnapshotDigest(), model);
    }

    /**
     * 定位待测试草稿关联的工作区文件。供 {@code load} 使用。
     *
     * @param model 模型配置与文件信息
     * @return 待测试草稿关联的工作区文件
     * @throws IllegalArgumentException 新增模型草稿的工作区文件已变化
     */
    private String workspaceFile(RuleModel model) {
        // 首次上传只有未发布工作区持有文件，字段和配置仍全部来自所选申请。
        RuleModel row = models.selectOne(new LambdaQueryWrapper<RuleModel>()
                .select(RuleModel::getId, RuleModel::getProjectId, RuleModel::getModelContent,
                        RuleModel::getModelDigest, RuleModel::getStatus, RuleModel::getPublishedVersion)
                .eq(RuleModel::getId, model.getId()));
        if (row == null || !model.getId().equals(row.getId()) || !Integer.valueOf(0).equals(row.getStatus())
                || row.getPublishedVersion() != null || owner(row.getProjectId()) != owner(model.getProjectId())
                || !model.getModelDigest().equals(row.getModelDigest())) {
            throw new IllegalArgumentException("新增模型草稿的工作区文件已变化");
        }
        return row.getModelContent();
    }

    /**
     * 获取历史模型版本所绑定的文件。供 {@code load} 使用。
     *
     * @param model 模型配置与文件信息
     * @param fileVersionId 文件版本主键
     * @return 历史模型版本所绑定的文件
     */
    private String versionFile(RuleModel model, Object fileVersionId) {
        if (fileVersionId == null && model.getCurrentVersion() == null)
            throw new IllegalArgumentException("模型草稿缺少文件版本");
        var query = new LambdaQueryWrapper<RuleModelVersion>()
                .select(RuleModelVersion::getModelId, RuleModelVersion::getModelContent, RuleModelVersion::getModelDigest)
                .eq(RuleModelVersion::getModelId, model.getId());
        if (fileVersionId == null) query.eq(RuleModelVersion::getVersion, model.getCurrentVersion());
        else query.eq(RuleModelVersion::getId, Long.valueOf(fileVersionId.toString()));
        var version = PublishedDependencyRead.readPublished(() -> versions.selectOne(query));
        if (version == null || !model.getId().equals(version.getModelId()) || !model.getModelDigest().equals(version.getModelDigest()))
            throw new IllegalArgumentException("模型草稿文件版本不属于当前模型或摘要不一致");
        return version.getModelContent();
    }

    /**
     * 确定测试草稿的归属。供 {@code load} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @return 测试草稿的归属
     */
    private static long owner(Long projectId) {
        return projectId == null ? 0L : projectId;
    }
}
