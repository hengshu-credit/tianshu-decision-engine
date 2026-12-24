package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.server.service.ModelFileStore;
import com.hengshucredit.rule.server.service.ModelExternalBindings;
import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelInputField;
import com.hengshucredit.rule.model.entity.RuleModelOutputField;
import com.hengshucredit.rule.server.mapper.RuleModelInputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleModelOutputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper;
import com.hengshucredit.rule.server.service.RuleModelService;
import com.hengshucredit.rule.server.model.ModelFileFormat;
import jakarta.annotation.Resource;
import org.springframework.context.annotation.Lazy;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 模型治理适配器，维护模型文件和输入输出契约的版本关系，发布前核验文件归属、Python 运行环境及字段身份。
 */
public class ModelGovernedResourceAdapter
        extends AggregateEntityGovernedResourceAdapter<RuleModel> {
    @Resource private ModelFileStore modelFiles;
    @Resource @Lazy private ModelExternalBindings externalBindings;

    /**
     * 统一模型格式，验证项目内的文件引用或接收上传内容，再保护模型草稿。
     *
     * @param draft 待处理的资源草稿快照
     * @return 供审批比对和应用的配置快照
     */
    @Override public ResourceSnapshot normalizeDraft(ResourceSnapshot draft) {
        Map<String,Object> value = CanonicalJson.readModelSnapshot(draft.snapshotJson());
        if (value.get("modelFormat") instanceof String format && !format.equals(format.trim().toUpperCase(java.util.Locale.ROOT))) {
            value.put("modelFormat", format.trim().toUpperCase(java.util.Locale.ROOT));
            draft = new ResourceSnapshot(CanonicalJson.write(value), draft.effectiveStatus(), draft.secretPayloadCiphertext(), draft.secretDigest());
        }
        if (modelFiles == null) return super.normalizeDraft(draft);
        String content = (String) value.get("modelContent");
        if (content == null || content.isBlank()) return super.normalizeDraft(draft);
        Long owner = value.get("projectId") == null ? null : Long.valueOf(value.get("projectId").toString());
        if (ModelFileStore.isReference(content)) {
            if ("PYTHON_PACKAGE".equals(value.get("modelFormat"))) modelFiles.verifyPythonReference(owner, content, (String) value.get("modelDigest"));
            else modelFiles.model(owner, (String) value.get("modelFileName"), content, (String) value.get("modelDigest"));
        } else {
            modelFiles.ingestConfiguration(value, owner);
        }
        return super.normalizeDraft(new ResourceSnapshot(CanonicalJson.write(value), draft.effectiveStatus(),
                draft.secretPayloadCiphertext(), draft.secretDigest()));
    }

    private final RuleModelInputFieldMapper inputMapper;
    private final RuleModelOutputFieldMapper outputMapper;
    @Resource private RuleDataObjectFieldMapper dataObjectFieldMapper;
    @Resource @Lazy private RuleModelService modelService;
    @Resource private com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper governanceVersions;
    @Resource private com.hengshucredit.rule.server.mapper.RuleModelMapper modelMapper;
    @Resource private com.hengshucredit.rule.server.mapper.RuleModelVersionMapper modelVersions;

    /**
     * 仅读取模型元数据和字段契约，通过不可变文件版本 ID 恢复正文，避免在快照中复制大文件。
     *
     * @param resourceId 业务资源主键
     * @return 供审批比对和应用的配置快照
     */
    @Override public ResourceSnapshot loadEffective(Long resourceId) {
        if (modelMapper == null) return super.loadEffective(resourceId);
        RuleModel model = modelMapper.selectOne(new LambdaQueryWrapper<RuleModel>()
                .select(RuleModel.class, field -> !"modelContent".equals(field.getProperty())).eq(RuleModel::getId, resourceId));
        if (model == null) throw new IllegalArgumentException("模型不存在");
        var version = com.hengshucredit.rule.server.security.PublishedDependencyRead.readPublished(() -> modelVersions.selectOne(new LambdaQueryWrapper<com.hengshucredit.rule.model.entity.RuleModelVersion>()
                .select(com.hengshucredit.rule.model.entity.RuleModelVersion.class,
                        field -> !Set.of("modelContent", "executionSnapshotJson").contains(field.getProperty()))
                .eq(com.hengshucredit.rule.model.entity.RuleModelVersion::getModelId, resourceId)
                .eq(com.hengshucredit.rule.model.entity.RuleModelVersion::getVersion, model.getCurrentVersion())));
        if (version == null && Integer.valueOf(1).equals(model.getStatus())) throw new IllegalArgumentException("模型缺少不可变文件版本，请先保存模型文件");
        Map<String, Object> snapshot = com.hengshucredit.rule.server.artifact.CanonicalJson.readMap(JSON.toJSONString(model));
        if (version != null) snapshot.put("_modelContentVersionId", version.getId());
        enrichSnapshot(resourceId, snapshot);
        return normalizeDraft(new ResourceSnapshot(com.hengshucredit.rule.server.artifact.CanonicalJson.write(snapshot),
                Integer.valueOf(1).equals(model.getStatus()) ? "ACTIVE" : Integer.valueOf(-1).equals(model.getStatus()) ? "DELETED" : "DISABLED", null, null));
    }

    /**
     * 写入前验证 Python 绑定和文件版本归属，恢复内容时在数据库内部复制。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override public AppliedResource apply(ApprovalApplyContext context) {
        var snapshot = JSON.parseObject(context.snapshot().snapshotJson());
        if (ModelFileFormat.PYTHON.equals(snapshot.getString("modelFormat"))
                && !Set.of("DRAFT_CREATE", "DRAFT_DELETE", "DELETE", "DISABLE").contains(context.action())) {
            var candidate = JSON.toJavaObject(snapshot, RuleModel.class);
            candidate.setId(context.resourceId());
            modelService.verifyPythonBinding(candidate);
        }
        Long fileVersionId = snapshot.getLong("_modelContentVersionId");
        if (fileVersionId != null && !Set.of("DELETE", "DISABLE", "DRAFT_DELETE").contains(context.action())) {
            var version = modelVersions.selectOne(new LambdaQueryWrapper<com.hengshucredit.rule.model.entity.RuleModelVersion>()
                    .select(com.hengshucredit.rule.model.entity.RuleModelVersion::getId, com.hengshucredit.rule.model.entity.RuleModelVersion::getModelId)
                    .eq(com.hengshucredit.rule.model.entity.RuleModelVersion::getId, fileVersionId));
            if (version == null || !java.util.Objects.equals(context.resourceId(), version.getModelId()))
                throw new IllegalArgumentException("模型文件版本不属于当前模型");
            // Copy inside the database instead of duplicating large base64 model files in governance JSON.
            modelMapper.restoreVersionContent(context.resourceId(), fileVersionId);
        }
        var applied = super.apply(context);
        if (context.selectingLatest()) modelService.selectPublishedVersion(context.resourceId(), context.nextVersionNo());
        return applied;
    }

    /**
     * 默认按更新方式检查模型配置和发布条件。
     *
     * @param draft 待处理的资源草稿快照
     * @return 预检问题列表，通过时为空
     */
    @Override
    public List<GovernanceIssue> validate(ResourceSnapshot draft) { return validate(draft, "UPDATE"); }

    /**
     * 在聚合校验后检查模型是否可发布，删除和停用跳过发布校验。
     *
     * @param draft 待处理的资源草稿快照
     * @param action 本次申请的生命周期动作
     * @return 预检问题列表，通过时为空
     */
    @Override
    public List<GovernanceIssue> validate(ResourceSnapshot draft, String action) {
        var issues = new java.util.ArrayList<>(super.validate(draft));
        if ("DELETE".equals(action) || "DISABLE".equals(action) || modelService == null) return issues;
        try {
            RuleModel model = JSON.parseObject(draft.snapshotJson(), RuleModel.class);
            modelService.validateDraftForPublication(model);
            if (externalBindings != null) externalBindings.validate(model);
        } catch (IllegalArgumentException error) {
            issues.add(GovernanceIssue.error("MODEL_PUBLICATION_INVALID", error.getMessage(),
                    GovernanceResourceTypes.MODEL, null, "$.inputFields"));
        }
        return issues;
    }

    /**
     * 按恢复策略发布或复用模型版本，并以实际发布的业务版本号更新结果。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @param applied 主记录的实际写入结果
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    protected AppliedResource afterAggregateApplied(ApprovalApplyContext context, AppliedResource applied) {
        if (context.reuseVersion()) {
            var source = governanceVersions.selectById(context.sourceVersionId());
            if (source == null || !"MODEL".equals(source.getResourceType()) || !applied.resourceId().equals(source.getResourceId()))
                throw new IllegalArgumentException("模型恢复来源不匹配");
            String summary = "审批恢复 #" + context.requestId();
            if (context.isolatedPublication())
                modelService.publishReusingVersion(applied.resourceId(), context.nextVersionNo(), summary, context.actor(), false);
            else modelService.publishReusingVersion(applied.resourceId(), context.nextVersionNo(), summary, context.actor());
        } else if (context.isolatedPublication()) {
            modelService.publishIndependent(applied.resourceId(), "审批发布 #" + context.requestId(), context.actor());
        } else if (Set.of("ENABLE", "CREATE", "UPDATE", "RESTORE").contains(context.action())) {
            modelService.publish(applied.resourceId(), "审批发布 #" + context.requestId(), context.actor());
        }
        Integer number = modelService.publishedBusinessVersion(applied.resourceId());
        return new AppliedResource(applied.resourceId(), number == null ? applied.versionNo() : number, applied.effectiveStatus(), applied.artifactId());
    }

    /**
     * 提取模型依赖并将数据对象子字段指向所属治理对象。
     *
     * @param draft 待处理的资源草稿快照
     * @return 带引用路径和目标主键的依赖列表
     */
    @Override public List<ResourceDependencyRef> collectDependencies(ResourceSnapshot draft) {
        var dependencies = DataObjectGovernanceReferences.owners(super.collectDependencies(draft), dataObjectFieldMapper);
        if (dependencies.stream().noneMatch(dep -> "MODEL_OUTPUT".equals(dep.refType()))) return dependencies;
        var snapshot = CanonicalJson.readModelSnapshot(draft.snapshotJson());
        var outputs = new java.util.HashSet<String>();
        if (snapshot.get("outputFields") instanceof List<?> rows)
            for (var raw : rows) if (raw instanceof Map<?,?> field && field.get("id")!=null)
                outputs.add(field.get("id").toString());
        return dependencies.stream().filter(dep -> !("MODEL_OUTPUT".equals(dep.refType())
                && dep.versionSelection()==null && dep.referencePath().contains(".transformOperand")
                && outputs.contains(dep.targetResourceId().toString()))).toList();
    }

    /**
     * 为模型文件与输入输出字段绑定同一审批写入流程。
     *
     * @param store 业务实体读写接口
     * @param inputMapper 输入字段读写接口
     * @param outputMapper 输出字段读写接口
     * @param secretCodec 快照凭据加解密组件
     */
    public ModelGovernedResourceAdapter(
            SimpleEntityGovernedResourceAdapter.EntityStore<RuleModel>
                    store,
            RuleModelInputFieldMapper inputMapper,
            RuleModelOutputFieldMapper outputMapper,
            GovernanceSecretCodec secretCodec) {
        super(new SimpleEntityGovernedResourceAdapter<>(
                GovernanceResourceTypes.MODEL,
                RuleModel.class,
                store,
                RuleModel::getId,
                RuleModel::setId,
                RuleModel::getStatus,
                RuleModel::setStatus,
                Set.of("modelCode", "modelName", "modelType",
                        "modelFormat"),
                Set.of("modelContent"),
                secretCodec));
        this.inputMapper = inputMapper;
        this.outputMapper = outputMapper;
    }

    /**
     * 按排序号和主键将模型的输入、输出字段补入快照。
     *
     * @param resourceId 业务资源主键
     * @param snapshot 本次操作的资源快照
     */
    @Override
    protected void enrichSnapshot(Long resourceId,
                                  Map<String, Object> snapshot) {
        snapshot.put("inputFields", inputMapper.selectList(
                new LambdaQueryWrapper<RuleModelInputField>()
                        .eq(RuleModelInputField::getModelId, resourceId)
                        .orderByAsc(RuleModelInputField::getSortOrder)
                        .orderByAsc(RuleModelInputField::getId)));
        snapshot.put("outputFields", outputMapper.selectList(
                new LambdaQueryWrapper<RuleModelOutputField>()
                        .eq(RuleModelOutputField::getModelId, resourceId)
                        .orderByAsc(RuleModelOutputField::getSortOrder)
                        .orderByAsc(RuleModelOutputField::getId)));
    }

    /**
     * 判断模型输入输出字段的归属关系。
     *
     * @param dependency 待判断的资源引用
     * @return 仅回指本模型的 modelId 路径返回 true
     */
    @Override
    protected boolean isOwnershipReference(
            ResourceDependencyRef dependency) {
        return isCollectionOwnershipReference(
                dependency, "inputFields", "modelId")
                || isCollectionOwnershipReference(
                dependency, "outputFields", "modelId");
    }

    /**
     * 用普通写入策略同步快照中提供的模型字段。
     *
     * @param resourceId 业务资源主键
     * @param snapshot 本次操作的资源快照
     */
    @Override
    protected void applyAggregate(Long resourceId,
                                  Map<String, Object> snapshot) {
        applyFields(resourceId, snapshot, false);
    }

    /**
     * 新建 Python 工作区时先准备真实字段绑定，其余动作按版本策略写入契约。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @param applied 主记录的实际写入结果
     * @param snapshot 本次操作的资源快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    protected AppliedResource applyAggregateWithResult(ApprovalApplyContext context, AppliedResource applied, Map<String, Object> snapshot) {
        if ("DRAFT_CREATE".equals(context.action()) && ModelFileFormat.PYTHON.equals(snapshot.get("modelFormat"))) {
            var importedBindings = JSON.parseObject(CanonicalJson.write(snapshot), RuleModel.class);
            RuleModel prepared = modelService.prepareNewPythonWorkspace(applied.resourceId(), importedBindings);
            applyFields(applied.resourceId(), Map.of("modelFormat", ModelFileFormat.PYTHON, "inputFields", prepared.getInputFields(),
                    "outputFields", prepared.getOutputFields()), false);
            return applied;
        }
        applyFields(applied.resourceId(), snapshot, context.reuseVersion());
        return applied;
    }

    /**
     * 按模型归属与字段 ID 增改并删除已移除的字段，Python 字段还须匹配原契约路径。
     *
     * @param resourceId 业务资源主键
     * @param snapshot 本次操作的资源快照
     * @param reuse 是否保留历史版本中的主键
     */
    private void applyFields(Long resourceId, Map<String, Object> snapshot, boolean reuse) {
        boolean python = ModelFileFormat.PYTHON.equals(snapshot.get("modelFormat"));
        List<RuleModelInputField> inputs = JSON.parseArray(
                JSON.toJSONString(snapshot.get("inputFields")),
                RuleModelInputField.class);
        if (inputs != null) {
            var existing = inputMapper.selectList(new LambdaQueryWrapper<RuleModelInputField>()
                    .eq(RuleModelInputField::getModelId, resourceId));
            Set<Long> retained = new java.util.HashSet<>();
            for (int index = 0; index < inputs.size(); index++) {
                RuleModelInputField input = inputs.get(index);
                if (input.getId()==null && input.getVarId()!=null && input.getRefType()!=null) {
                    var same = existing.stream().filter(f -> input.getVarId().equals(f.getVarId())
                            && input.getRefType().equals(f.getRefType())
                            && java.util.Objects.equals(input.getFieldType(),f.getFieldType())
                            && java.util.Objects.equals(input.getFieldName(),f.getFieldName())).toList();
                    if (same.size()==1) input.setId(same.get(0).getId());
                }
                input.setModelId(resourceId);
                input.setSortOrder(index);
                if (input.getId() != null && existing.stream().anyMatch(field -> field.getId().equals(input.getId()))) {
                    if (python && existing.stream().anyMatch(field -> field.getId().equals(input.getId()) && !java.util.Objects.equals(field.getFieldName(),input.getFieldName())))
                        throw new IllegalArgumentException("Python 输入字段 ID 与原契约路径不匹配");
                    retained.add(input.getId());
                    inputMapper.updateById(input);
                } else {
                    if (input.getId() != null && inputMapper.selectById(input.getId()) != null) throw new IllegalArgumentException("模型输入字段不属于当前模型");
                    if (!reuse) input.setId(null);
                    inputMapper.insert(input);
                }
            }
            List<Long> removed = existing.stream().map(RuleModelInputField::getId).filter(id -> !retained.contains(id)).toList();
            if (!removed.isEmpty()) inputMapper.delete(new LambdaQueryWrapper<RuleModelInputField>().eq(RuleModelInputField::getModelId, resourceId).in(RuleModelInputField::getId, removed));
        }
        List<RuleModelOutputField> outputs = JSON.parseArray(
                JSON.toJSONString(snapshot.get("outputFields")),
                RuleModelOutputField.class);
        if (outputs != null) {
            var existing = outputMapper.selectList(new LambdaQueryWrapper<RuleModelOutputField>()
                    .eq(RuleModelOutputField::getModelId, resourceId));
            Set<Long> retained = new java.util.HashSet<>();
            for (int index = 0; index < outputs.size(); index++) {
                RuleModelOutputField output = outputs.get(index);
                // 替换模型原件后，按同一模型内的稳定业务引用与原件字段契约复用字段身份。
                if (output.getId()==null && output.getVarId()!=null && output.getRefType()!=null) {
                    var same = existing.stream().filter(f -> output.getVarId().equals(f.getVarId())
                            && output.getRefType().equals(f.getRefType())
                            && java.util.Objects.equals(output.getFieldType(),f.getFieldType())
                            && java.util.Objects.equals(output.getFieldName(),f.getFieldName())
                            && java.util.Objects.equals(output.getFeatureName(),f.getFeatureName())).toList();
                    if (same.size()==1) output.setId(same.get(0).getId());
                }
                output.setModelId(resourceId);
                output.setSortOrder(index);
                if (output.getId() != null && existing.stream().anyMatch(field -> field.getId().equals(output.getId()))) {
                    if (python && existing.stream().anyMatch(field -> field.getId().equals(output.getId()) && !java.util.Objects.equals(field.getFieldName(),output.getFieldName())))
                        throw new IllegalArgumentException("Python 输出字段 ID 与原契约路径不匹配");
                    retained.add(output.getId());
                    outputMapper.updateById(output);
                } else {
                    if (output.getId() != null && outputMapper.selectById(output.getId()) != null) throw new IllegalArgumentException("模型输出字段不属于当前模型");
                    if (!reuse) output.setId(null);
                    outputMapper.insert(output);
                }
            }
            Map<Long,Long> localIds = new java.util.HashMap<>();
            for (int i=0; i<outputs.size(); i++) localIds.put(-(i+1L),outputs.get(i).getId());
            for (var output : outputs) {
                String remapped = com.hengshucredit.rule.server.service.ModelLocalOutputs.rebind(output.getTransformOperand(),localIds);
                if (!java.util.Objects.equals(remapped,output.getTransformOperand())) {
                    output.setTransformOperand(remapped);
                    outputMapper.updateById(output);
                }
            }
            List<Long> removed = existing.stream().map(RuleModelOutputField::getId).filter(id -> !retained.contains(id)).toList();
            if (!removed.isEmpty()) outputMapper.delete(new LambdaQueryWrapper<RuleModelOutputField>().eq(RuleModelOutputField::getModelId, resourceId).in(RuleModelOutputField::getId, removed));
        }
    }
}
