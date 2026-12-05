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

@Service
public class ModelDraftTestService {
    @Resource @Lazy private GovernanceApprovalService approvals;
    @Resource private GovernanceSecretCodec secrets;
    @Resource private RuleModelMapper models;
    @Resource private RuleModelVersionMapper versions;

    public record Draft(Long requestId, String snapshotDigest, RuleModel model) {}

    /** 同一读事务中绑定申请和文件；长时间推理在事务外进行。 */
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

    private static long owner(Long projectId) {
        return projectId == null ? 0L : projectId;
    }
}
