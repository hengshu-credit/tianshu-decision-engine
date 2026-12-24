package com.hengshucredit.rule.server.service;

import static com.hengshucredit.rule.server.security.PublishedDependencyRead.readPublished;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.core.compiler.ConstantValueCodec;
import com.hengshucredit.rule.core.engine.RequestContext;
import com.hengshucredit.rule.core.engine.ResourceVersionCall;
import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.model.entity.*;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.governance.GovernanceResourceBootstrapService;
import com.hengshucredit.rule.server.governance.GovernanceSecretCodec;
import com.hengshucredit.rule.server.governance.ResourceSnapshot;
import com.hengshucredit.rule.server.governance.ResourceVersionLines;
import com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper;
import com.hengshucredit.rule.server.mapper.RuleModelVersionMapper;
import com.hengshucredit.rule.server.mapper.RuleFunctionVersionMapper;
import jakarta.annotation.Resource;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 字段引用的版本身份与资源身份分别校验，历史配置不回退到当前主表。 */
@Service
public class ResourceVersionService {
    @Resource private com.hengshucredit.rule.server.mapper.RuleExternalDatasourceMapper versionDatasourceMapper;

    /**
     * 检查引用版本及关联数据源是否允许在目标项目使用。
     *
     * @param call 调用
     * @param projectId 业务所属项目的主键
     * @throws IllegalArgumentException 目标 API 版本不属于导入项目或全局范围
     */
    public void validateScope(ResourceVersionCall call, Long projectId) {
        JSONObject version = snapshot(call, projectId);
        if ("EXTERNAL_API".equals(call.refType())) {
            var owner = versionDatasourceMapper.selectById(version.getJSONObject("payload").getLong("datasourceId"));
            if (owner == null || !Integer.valueOf(1).equals(owner.getStatus()) || !"GLOBAL".equals(owner.getScope())
                    && (projectId == null || !Objects.equals(projectId, owner.getProjectId())))
                throw new IllegalArgumentException("目标 API 版本不属于导入项目或全局范围");
        }
    }
    private final ThreadLocal<Set<String>> activeVersions = ThreadLocal.withInitial(LinkedHashSet::new);
    @Resource private GovernedResourceVersionMapper versionMapper;
    @Resource private RuleModelVersionMapper modelVersionMapper;
    @Resource private RuleFunctionVersionMapper functionVersionMapper;
    @Resource @Lazy private GovernanceResourceBootstrapService bootstrap;
    @Resource private GovernanceSecretCodec secretCodec;
    @Resource @Lazy private ModelVersionTestService modelVersions;
    @Resource @Lazy private RuleFunctionService functionService;
    @Resource @Lazy private VariableSourceResolver variableResolver;
    @Resource @Lazy private DataObjectSourceResolver objectResolver;
    @Resource @Lazy private ExternalApiConsumerService apiConsumer;

    /**
     * 为当前执行安装指定版本的资源取值回调。调用入口见 {@code RuleExperimentService.execute}。
     *
     * @param projectId 业务所属项目的主键
     * @param values 按字段名或资源键组织的取值
     * @param options 控制本次取值范围、来源和调用缓存的选项
     * @return 资源版本作用域
     * @throws IllegalArgumentException 固定版本引用存在循环
     */
    public RequestContext.ResourceVersionScope bind(Long projectId, Map<String, Object> values, VariableResolveOptions options) {
        VariableResolveOptions executionOptions = options == null ? VariableResolveOptions.defaults() : options;
        return RuntimeContextBridge.currentContext().bindResourceVersions(call -> {
            if (!executionOptions.isOfflineReplay())
                com.hengshucredit.rule.server.governance.BusinessReferencePolicy.requireBusiness(
                        call.refType(), call.versionSource(), call.refType() + "#" + call.refId());
            Set<String> resolving = activeVersions.get();
            if (!resolving.add(call.bindingKey())) throw new IllegalArgumentException("固定版本引用存在循环：" + call.bindingKey());
            try { return resolve(call, projectId, values, executionOptions); }
            finally { resolving.remove(call.bindingKey()); if (resolving.isEmpty()) activeVersions.remove(); }
        });
    }

    /**
     * 校验模型树中显式指定的历史资源版本。调用入口见 {@code RuleExpressionTestService.directField}。
     *
     * @param tree 当前要解析的结构树
     * @param projectId 业务所属项目的主键
     */
    public void validate(Object tree, Long projectId) {
        for (var reference : OperandDependencyCollector.collectReferences(tree)) {
            if (reference.getVersionId() != null) snapshot(new ResourceVersionCall(reference.getRefType(), reference.getRefId(),
                    reference.getVersionId(), "", List.of(), null, null, reference.getVersionSource()), projectId);
        }
    }

    /** 描述无法解析的版本引用，供上层转换为可定位的诊断。 */
    public static final class InvalidReference extends IllegalArgumentException {
        private final com.hengshucredit.rule.model.dto.RuleValidationIssue issue;
        /**
         * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
         *
         * @param path 需要定位的路径
         * @param call 调用
         * @param cause 捕获的{@code RuntimeException}，用于保留原始失败原因
         */
        InvalidReference(String path, ResourceVersionCall call, RuntimeException cause) {
            super(cause.getMessage(), cause);
            this.issue = com.hengshucredit.rule.model.dto.RuleValidationIssue.error("RESOURCE_VERSION_INVALID", path,
                    call.refType(), call.refId(), cause.getMessage()).withSafeDetail("versionId", call.versionId());
        }
        /**
         * 根据问题构造规则校验问题。
         *
         * @return 规则校验问题
         */
        public com.hengshucredit.rule.model.dto.RuleValidationIssue issue() { return issue; }
    }

    /**
     * 读取所选版本声明的输入字段。调用入口见 {@code RuleExpressionTestService.buildSchema}。
     *
     * @param tree 当前要解析的结构树
     * @param projectId 业务所属项目的主键
     * @return 规则输入字段列表
     */
    public List<RuleDefinitionInputField> inputs(Object tree, Long projectId) {
        Map<String, RuleDefinitionInputField> inputs = new LinkedHashMap<>();
        for (var reference : OperandDependencyCollector.collectReferences(tree)) {
            if (reference.getVersionId() == null) continue;
            var call = new ResourceVersionCall(reference.getRefType(), reference.getRefId(), reference.getVersionId(), "", List.of(), null, null, reference.getVersionSource());
            JSONObject stored;
            try { stored = snapshot(call, projectId); }
            catch (IllegalArgumentException | IllegalStateException failure) {
                throw new InvalidReference(reference.getPath(), call, failure);
            }
            JSONObject payload = stored.getJSONObject("payload");
            if (call.refType().startsWith("MODEL")) {
                var context = modelVersions.context(payload.toJavaObject(RuleModelVersion.class));
                var schema = (com.hengshucredit.rule.model.dto.RuleTestSchema) context.get("schema");
                for (var field : schema.getInputs()) {
                    addInput(inputs, field.getScriptName(), field.getLabel(), field.getValueType(), field.getRefType(), field.getRefId());
                }
            } else if ("VARIABLE".equals(call.refType())) {
                RuleVariable variable = payload.toJavaObject(RuleVariable.class);
                if ("INPUT".equals(variable.getVarSource())) addInput(inputs, first(variable.getScriptName(), variable.getVarCode()), variable.getVarLabel(), variable.getVarType(),call.refType(),call.refId());
                else if (!"CONSTANT".equals(variable.getVarSource())) {
                    for (String path : variableResolver.versionDependencies(variable, projectId)) addInput(inputs, path, path, "OBJECT");
                }
            } else if ("DATA_OBJECT_ROOT".equals(call.refType()) && !Set.of("API", "DB", "DATABASE").contains(first(payload.getString("sourceType"), "INPUT"))) {
                addInput(inputs, first(payload.getString("scriptName"), payload.getString("objectCode")), payload.getString("objectLabel"), "OBJECT",call.refType(),call.refId());
            } else if ("DATA_OBJECT".equals(call.refType()) && !Set.of("API", "DB", "DATABASE").contains(first(payload.getString("sourceType"), "INPUT"))) {
                RuleDataObjectField field = payload.getJSONArray("fields").toJavaList(RuleDataObjectField.class).stream().filter(item -> call.refId().equals(item.getId())).findFirst().orElseThrow();
                addInput(inputs, objectPath(payload, field), field.getVarLabel(), field.getVarType(),call.refType(),call.refId());
            }
        }
        return new ArrayList<>(inputs.values());
    }

    /**
     * 将当前依赖的输入字段加入清单。供 {@code inputs} 使用。
     *
     * @param inputs 输入值集合
     * @param path 需要定位的路径
     * @param label 对外展示的标签
     * @param type 用于选择处理分支的类型
     */
    private static void addInput(Map<String, RuleDefinitionInputField> inputs, String path, String label, String type) {
        addInput(inputs, path, label, type, "PATH", null);
    }

    /**
     * 将当前依赖的输入字段加入清单。供 {@code inputs} 使用。
     *
     * @param inputs 输入值集合
     * @param path 需要定位的路径
     * @param label 对外展示的标签
     * @param type 用于选择处理分支的类型
     * @param refType 与引用主键配套的资源类型
     * @param refId 被引用资源的主键
     * @throws IllegalArgumentException 指定版本对同一路径声明了不兼容的引用或类型
     */
    private static void addInput(Map<String, RuleDefinitionInputField> inputs, String path, String label, String type,
                                 String refType, Long refId) {
        if (path == null || path.isBlank()) return;
        RuleDefinitionInputField field = new RuleDefinitionInputField();
        // 受管模型输入沿用冻结字段的身份；原始路径仍是 PATH，不通过当前名称猜测 ID。
        field.setRefType(refId == null ? "PATH" : refType); field.setVarId(refId);
        field.setFieldName(path); field.setScriptName(path);
        field.setFieldLabel(label); field.setFieldType(type); field.setStatus(1);
        RuleDefinitionInputField previous = inputs.putIfAbsent(path, field);
        if (previous != null && (!Objects.equals(previous.getFieldType(), type)
                || !Objects.equals(previous.getRefType(), field.getRefType()) || !Objects.equals(previous.getVarId(), refId))) {
            throw new IllegalArgumentException("指定版本对同一路径声明了不兼容的引用或类型：" + path);
        }
    }

    /**
     * 按资源类型与版本标识执行固定版本取值。调用入口见 {@code bind}。
     *
     * @param call 调用
     * @param projectId 业务所属项目的主键
     * @param values 按字段名或资源键组织的取值
     * @param options 控制本次取值范围、来源和调用缓存的选项
     * @return 目标版本的字段取值或调用结果
     * @throws IllegalStateException 指定模型版本执行失败
     */
    public Object resolve(ResourceVersionCall call, Long projectId, Map<String, Object> values, VariableResolveOptions options) {
        JSONObject stored = stored(call, projectId, options);
        JSONObject payload = stored.getJSONObject("payload");
        var caller = options == null ? null : options.getProjectAuthContext();
        // 已发布快照可能直接命中冻结版本，不会再次经过在线版本的 snapshot()/checkScope()。
        // 导入制品已重绑定本地执行域，原环境的资源项目 ID 不参与本地归属判断。
        if (caller != null && caller.isInstitutionAccess()
                && (options.getRuntimeSnapshot() == null || !options.getRuntimeSnapshot().isImported())
                && !call.refType().startsWith("MODEL") && !"EXTERNAL_API".equals(call.refType())
                && !caller.allowsDependency(payload.getString("scope"), payload.getLong("projectId")))
            throw new IllegalArgumentException("指定资源版本超出本次执行范围");
        Map<String, Object> attribution = new LinkedHashMap<>();
        attribution.put("type", "RESOURCE_VERSION"); attribution.put("refType", call.refType()); attribution.put("refId", call.refId());
        attribution.put("versionSource", call.versionSource() == null ? "SNAPSHOT" : call.versionSource());
        attribution.put("versionId", call.versionId()); attribution.put("resolvedVersionId", stored.get("resolvedVersionId") == null ? call.versionId() : stored.get("resolvedVersionId"));
        attribution.put("version", stored.get("displayVersion")); attribution.put("revision", stored.get("version"));
        RuntimeContextBridge.addTraceEvent(attribution);
        VariableResolveOptions isolated = fork(options, projectId);
        if (call.statusDimension() != null) isolated.setStatusReferenceKeys(Set.of(call.refType() + ":" + call.refId()));
        Object value;
        switch (call.refType()) {
            case "MODEL", "MODEL_OUTPUT" -> {
                RuleModelVersion version = payload.toJavaObject(RuleModelVersion.class);
                RuleModel model = modelVersions.executableModel(version);
                if (options != null && options.getInvocationCache() == null) options.setInvocationCache(new VariableResolutionInvocationCache());
                Map<String, Object> result = options == null ? modelVersions.execute(version, values, isolated)
                        : options.getInvocationCache().resolve("MODEL_VERSION:" + version.getModelId() + "@" + version.getId(),
                        () -> modelVersions.execute(version, values, isolated));
                if (Boolean.FALSE.equals(result.get("success"))) throw new IllegalStateException("指定模型版本执行失败：" + result.get("errorMessage"));
                value = result.get("outputs");
                if ("MODEL_OUTPUT".equals(call.refType())) {
                    RuleModelOutputField field = model.getOutputFields().stream().filter(item -> call.refId().equals(item.getId())).findFirst()
                            .orElseThrow(() -> new IllegalArgumentException("字段不属于指定模型版本"));
                    value = read(value, first(field.getFieldName(), field.getFeatureName(), field.getScriptName()));
                }
            }
            case "FUNCTION" -> {
                RuleFunction function = payload.toJavaObject(RuleFunction.class);
                if (options != null && options.isApiExpression()) ExternalApiExecutionConfig.validateVersionFunction(function);
                value = functionService.invokeSnapshot(function, call.arguments());
            }
            case "VARIABLE", "CONSTANT" -> {
                RuleVariable variable = payload.toJavaObject(RuleVariable.class);
                if ("CONSTANT".equals(call.refType()) && !"CONSTANT".equals(variable.getVarSource()))
                    throw new IllegalArgumentException("指定历史字段不是常量");
                value = "CONSTANT".equals(variable.getVarSource())
                        ? ConstantValueCodec.toRuntimeValue(variable.getVarType(), variable.getDefaultValue())
                        : variableResolver.resolveVersion(variable, values, isolated);
            }
            case "DATA_OBJECT", "DATA_OBJECT_ROOT" -> {
                List<RuleDataObjectField> fields = payload.getJSONArray("fields").toJavaList(RuleDataObjectField.class);
                RuleDataObjectField field = "DATA_OBJECT_ROOT".equals(call.refType()) ? null : fields.stream().filter(item -> call.refId().equals(item.getId())).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("字段不属于指定数据对象版本"));
                for (RuleDataObjectField item : fields) {
                    item.setObjectSourceType(first(payload.getString("sourceType"), "INPUT"));
                    item.setObjectSourceContent(payload.getString("sourceContent"));
                    item.setObjectCode(payload.getString("objectCode"));
                    item.setObjectScriptName(first(payload.getString("scriptName"), payload.getString("objectCode")));
                }
                String path = field == null ? first(payload.getString("scriptName"), payload.getString("objectCode")) : objectPath(payload, field);
                Map<String, Object> resolved = new LinkedHashMap<>(values);
                if (field == null) objectResolver.resolveWholeObject(projectId, payload.toJavaObject(com.hengshucredit.rule.model.entity.RuleDataObject.class), resolved, isolated, fields);
                RuleDefinitionInputField direct = new RuleDefinitionInputField();
                direct.setVarId(call.refId()); direct.setRefType(call.refType()); direct.setScriptName(path);
                if (field != null) objectResolver.resolve(projectId, List.of(direct), resolved, isolated, fields);
                value = read(resolved, path);
                if (value == null && field != null && field.referencesValue()) {
                    value = variableResolver.resolveReferencedVariable(field.getRefVariableId(), values, isolated);
                }
            }
            case "EXTERNAL_API" -> {
                RuleExternalApiConfig api = payload.toJavaObject(RuleExternalApiConfig.class);
                Map<String, Object> response = apiConsumer.resolveVersion(projectId, api, values, options == null ? isolated : options, call.bindingKey());
                ExternalApiConsumerService.recordStatus(response, isolated, call.refType(), call.refId());
                value = ExternalApiConsumerService.select(response, call.relativePath());
            }
            default -> throw new IllegalArgumentException("不支持的固定版本类型");
        }
        if (call.statusDimension() != null) {
            Object state = isolated.getSourceStates().getOrDefault(call.refType() + ":" + call.refId(), Map.of()).get(call.statusDimension());
            return state != null && String.valueOf(state).equalsIgnoreCase(call.expectedStatus());
        }
        return "EXTERNAL_API".equals(call.refType()) ? value : read(value, call.relativePath());
    }

    /**
     * 发布制品携带无密钥的历史配置；本环境敏感配置仍从不可变版本记录恢复。
     *
     * @param call 调用
     * @param projectId 业务所属项目的主键
     * @return 快照
     */
    public JSONObject snapshot(ResourceVersionCall call, Long projectId) {
        return snapshot(call, projectId, null);
    }

    /**
     * 按选定资源版本载入不可变快照。供 {@code field} 使用。
     *
     * @param call 调用
     * @param projectId 业务所属项目的主键
     * @param capturedHeads 采集结果当前版本
     * @return 快照
     */
    private JSONObject snapshot(ResourceVersionCall call, Long projectId, Map<String, GovernedResourceVersion> capturedHeads) {
        return snapshot(call, projectId, capturedHeads, null);
    }

    /**
     * 按选定资源版本载入不可变快照。供 {@code field} 使用。
     *
     * @param call 调用
     * @param projectId 业务所属项目的主键
     * @param capturedHeads 采集结果当前版本
     * @param selectedGovernedVersion 所选受管版本
     * @return 包含{@code key}、{@code versionSource}、{@code versionId}、{@code resolvedVersionId}等字段的映射
     */
    private JSONObject snapshot(ResourceVersionCall call, Long projectId, Map<String, GovernedResourceVersion> capturedHeads,
                                GovernedResourceVersion selectedGovernedVersion) {
        if ("BUSINESS_VERSION".equals(call.versionSource())) {
            GovernedResourceVersion anchor = readPublished(() -> versionMapper.selectById(call.versionId()));
            String type = call.refType().startsWith("MODEL") ? "MODEL" : governanceType(call.refType());
            if (anchor == null) throw new IllegalArgumentException("业务版本 #" + call.versionId() + " 不存在或不在当前可见范围");
            if (!type.equals(anchor.getResourceType())) throw new IllegalArgumentException("业务版本来源不匹配：引用需要 " + type + "，实际为 " + anchor.getResourceType());
            String key = type + ":" + anchor.getResourceId() + ":" + anchor.getDisplayVersion();
            GovernedResourceVersion head = capturedHeads == null ? ResourceVersionLines.head(versionHistory(type, anchor.getResourceId()), anchor)
                    : capturedHeads.computeIfAbsent(key, ignored -> JSON.parseObject(JSON.toJSONString(
                            ResourceVersionLines.head(versionHistory(type, anchor.getResourceId()), anchor)), GovernedResourceVersion.class));
            validateBusinessHead(head);
            Long snapshotId = head.getId();
            if ("MODEL".equals(type)) {
                Integer number = JSON.parseObject(head.getSnapshotJson()).getInteger("publishedVersion");
                RuleModelVersion modelVersion = readPublished(() -> modelVersionMapper.selectOne(new LambdaQueryWrapper<RuleModelVersion>()
                        .eq(RuleModelVersion::getModelId, head.getResourceId()).eq(RuleModelVersion::getVersion, number)));
                if (modelVersion == null) throw new IllegalArgumentException("业务版本缺少模型执行快照");
                snapshotId = modelVersion.getId();
            }
            JSONObject result = snapshot(new ResourceVersionCall(call.refType(), call.refId(), snapshotId,
                    call.relativePath(), call.arguments(), call.statusDimension(), call.expectedStatus()), projectId, capturedHeads, head);
            result.put("key", call.bindingKey()); result.put("versionSource", call.versionSource());
            result.put("versionId", call.versionId()); result.put("resolvedVersionId", head.getId());
            result.put("displayVersion", head.getDisplayVersion()); result.put("version", head.getVersionNo());
            return result;
        }
        JSONObject result = new JSONObject(true);
        result.put("key", call.bindingKey()); result.put("refType", call.refType());
        result.put("refId", call.refId()); result.put("versionId", call.versionId());
        if ("FUNCTION_HISTORY".equals(call.versionSource())) {
            RuleFunctionVersion version = readPublished(() -> functionVersionMapper.selectById(call.versionId()));
            if (version == null || !call.refId().equals(version.getFunctionId()) || version.getFunctionJson() == null)
                throw new IllegalArgumentException("函数历史版本不存在或归属不匹配");
            assertNativeVersionAvailable("FUNCTION", version.getFunctionId(), version.getBusinessVersion(), version.getId());
            JSONObject payload = JSON.parseObject(version.getFunctionJson());
            if (!Integer.valueOf(1).equals(payload.getInteger("status"))) throw new IllegalArgumentException("函数历史版本尚未发布或已停用");
            if (!call.refId().equals(payload.getLong("id"))) throw new IllegalArgumentException("函数历史快照归属不匹配");
            checkScope(payload.getString("scope"), payload.getLong("projectId"), projectId);
            result.put("version", version.getVersion()); result.put("ownerId", version.getFunctionId());
            result.put("displayVersion", version.getDisplayVersion());
            result.put("versionSource", call.versionSource()); result.put("payload", payload);
        } else if (call.refType().startsWith("MODEL")) {
            var original = readPublished(() -> modelVersionMapper.selectById(call.versionId()));
            RuleModelVersion version = selectedGovernedVersion == null ? original : modelVersions.businessRuntime(original);
            RuleModel model = publishedModel(version);
            checkScope(model.getScope(), model.getProjectId(), projectId);
            if ("MODEL".equals(call.refType()) ? !call.refId().equals(version.getModelId())
                    : model.getOutputFields().stream().noneMatch(field -> call.refId().equals(field.getId())))
                throw new IllegalArgumentException("资源不属于指定模型版本");
            result.put("version", version.getVersion()); result.put("ownerId", version.getModelId());
            result.put("displayVersion", version.getDisplayVersion());
            result.put("payload", JSON.toJSON(version));
        } else {
            GovernedResourceVersion version = selectedGovernedVersion == null ? readPublished(() -> versionMapper.selectById(call.versionId())) : selectedGovernedVersion;
            String type = governanceType(call.refType());
            if (version == null || !type.equals(version.getResourceType())) throw new IllegalArgumentException("资源版本不存在或类型不匹配");
            if (!published(version)) throw new IllegalArgumentException("资源版本尚未发布或已停用，不能作为上游引用");
            if (!Objects.equals(Sha256Digests.text(version.getSnapshotJson()), version.getSnapshotDigest()))
                throw new IllegalArgumentException("资源版本快照摘要校验失败");
            JSONObject payload = JSON.parseObject(version.getSnapshotJson());
            if (!Objects.equals(payload.getLong("id"), version.getResourceId())) throw new IllegalArgumentException("版本快照资源归属不匹配");
            if ("DATA_OBJECT".equals(type) && !"DATA_OBJECT_ROOT".equals(call.refType())) {
                if (payload.getJSONArray("fields") == null || payload.getJSONArray("fields").stream().noneMatch(
                        field -> call.refId().equals(((JSONObject) JSON.toJSON(field)).getLong("id"))))
                    throw new IllegalArgumentException("字段不属于指定数据对象版本");
            } else if (!call.refId().equals(version.getResourceId())) throw new IllegalArgumentException("资源不属于指定版本");
            if (!"EXTERNAL_API".equals(type)) checkScope(payload.getString("scope"), payload.getLong("projectId"), projectId);
            result.put("version", version.getVersionNo()); result.put("ownerId", version.getResourceId());
            result.put("displayVersion", version.getDisplayVersion());
            result.put("payload", payload); result.put("digest", version.getSnapshotDigest());
            result.put("secretDigest", version.getSecretDigest());
            result.put("requiresSecrets", version.getSecretDigest() != null && !version.getSecretDigest().isBlank());
        }
        return result;
    }

    /**
     * 取得已保存资源版本的内容。供 {@code resolve} 使用。
     *
     * @param call 调用
     * @param projectId 业务所属项目的主键
     * @param options 控制本次取值范围、来源和调用缓存的选项
     * @return 包含{@code payload}字段的映射
     */
    private JSONObject stored(ResourceVersionCall call, Long projectId, VariableResolveOptions options) {
        var runtime = options == null ? null : options.getRuntimeSnapshot();
        boolean replay = options != null && options.isOfflineReplay();
        JSONObject stored = runtime == null || "BUSINESS_VERSION".equals(call.versionSource()) && !runtime.isImported() && !replay
                ? snapshot(call, projectId, options == null ? null : options.getBusinessVersionHeads()) : runtime.getResourceVersions().get(call.bindingKey());
        if (stored == null) throw new IllegalArgumentException("执行制品缺少指定资源版本：" + call.bindingKey());
        stored = JSON.parseObject(stored.toJSONString());
        JSONObject publicPayload = stored.getJSONObject("payload");
        if (runtime != null && runtime.isImported() && ("EXTERNAL_API".equals(call.refType())
                || "VARIABLE".equals(call.refType()) && Set.of("API", "DB", "LIST", "SFTP", "DERIVED").contains(publicPayload.getString("varSource") == null ? "" : publicPayload.getString("varSource"))
                || Set.of("DATA_OBJECT", "DATA_OBJECT_ROOT").contains(call.refType()) && Set.of("API", "DB", "DATABASE").contains(publicPayload.getString("sourceType") == null ? "" : publicPayload.getString("sourceType"))))
            throw new IllegalArgumentException("导入的固定版本含外部资源引用，请在目标环境重新绑定并发布；禁止按来源环境 ID 调用本地资源");
        if (stored.getBooleanValue("requiresSecrets")) {
            if (runtime != null && runtime.isImported()) throw new IllegalArgumentException("导入制品的历史敏感配置需要在目标环境重新选择并发布版本");
            Long selectedId = stored.getLong("resolvedVersionId") == null ? call.versionId() : stored.getLong("resolvedVersionId");
            GovernedResourceVersion version = readPublished(() -> versionMapper.selectById(selectedId));
            if (version == null || !Objects.equals(version.getSnapshotDigest(), stored.getString("digest"))
                    || !Objects.equals(version.getSecretDigest(), stored.getString("secretDigest")))
                throw new IllegalArgumentException("历史敏感配置不可用或摘要不匹配");
            stored.put("payload", JSON.toJSON(secretCodec.restore(new ResourceSnapshot(version.getSnapshotJson(),
                    version.getEffectiveStatus(), version.getSecretPayloadCiphertext(), version.getSecretDigest()))));
        }
        return stored;
    }

    /**
     * 日常配置只列出未删除、已发布的业务版本头，历史快照只供精确读取和回放。
     *
     * @param refType 与引用主键配套的资源类型
     * @param ownerId 所属主体主键
     * @return 目标资源可供引用的版本列表
     */
    public List<Map<String, Object>> catalog(String refType, Long ownerId) {
        List<Map<String, Object>> result = new ArrayList<>();
        String governedType = refType.startsWith("MODEL") ? "MODEL" : governanceType(refType);
        var resource = bootstrap.ensure(governedType, ownerId);
        List<GovernedResourceVersion> history = versionHistory(governedType, ownerId);
        for (GovernedResourceVersion head : ResourceVersionLines.heads(history)) {
            if (!ResourceVersionLines.published(head)) continue;
            Map<String, Object> item = versionOption(head.getId(), head.getVersionNo(), ownerId);
            item.put("displayVersion", head.getDisplayVersion()); item.put("versionSource", "BUSINESS_VERSION");
            item.put("latest", Objects.equals(head.getId(), resource.getEffectiveVersionId()));
            result.add(item);
        }
        return result;
    }

    /**
     * 返回白名单字段元信息，不返回脚本、文件、请求配置或敏感配置。
     *
     * @param type 用于选择处理分支的类型，分支判断包括{@code MODEL}、{@code DATA_OBJECT}
     * @param ownerId 所属主体主键
     * @param versionId 版本记录主键
     * @return 包含{@code displayVersion}、{@code ownerCode}、{@code ownerLabel}、{@code fields}字段的映射
     */
    public Map<String, Object> fields(String type, Long ownerId, Long versionId) {
        List<Map<String, Object>> fields = new ArrayList<>();
        Map<String, Object> result;
        if ("MODEL".equals(type)) {
            RuleModelVersion version = readPublished(() -> modelVersionMapper.selectById(versionId));
            RuleModel model = publishedModel(version);
            if (!ownerId.equals(version.getModelId())) throw new IllegalArgumentException("模型版本归属不匹配");
            result = versionOption(versionId, version.getVersion(), ownerId);
            result.put("displayVersion", version.getDisplayVersion());
            for (RuleModelOutputField output : model.getOutputFields()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("refId", String.valueOf(output.getId())); item.put("refType", "MODEL_OUTPUT");
                item.put("code", model.getModelCode() + "." + first(output.getFieldName(), output.getFeatureName(), output.getScriptName()));
                item.put("label", first(output.getFieldLabel(), output.getFieldName())); item.put("valueType", output.getFieldType());
                fields.add(item);
            }
            result.put("ownerCode", model.getModelCode()); result.put("ownerLabel", model.getModelName());
        } else if ("DATA_OBJECT".equals(type)) {
            GovernedResourceVersion version = readPublished(() -> versionMapper.selectById(versionId));
            if (version == null || !type.equals(version.getResourceType()) || !ownerId.equals(version.getResourceId()))
                throw new IllegalArgumentException("数据对象版本归属不匹配");
            if (!published(version)) throw new IllegalArgumentException("数据对象版本尚未发布或已停用");
            if (!Objects.equals(Sha256Digests.text(version.getSnapshotJson()), version.getSnapshotDigest())) throw new IllegalArgumentException("版本快照摘要校验失败");
            JSONObject owner = JSON.parseObject(version.getSnapshotJson());
            result = versionOption(versionId, version.getVersionNo(), ownerId);
            result.put("displayVersion", version.getDisplayVersion());
            var members = owner.getJSONArray("fields").toJavaList(RuleDataObjectField.class);
            var byId = DataObjectScriptPath.index(members);
            String root = first(owner.getString("scriptName"), owner.getString("objectCode"));
            for (RuleDataObjectField field : members) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("refId", String.valueOf(field.getId())); item.put("refType", type);
                item.put("code", DataObjectScriptPath.resolve(root, field, byId::get)); item.put("label", field.getVarLabel()); item.put("valueType", field.getVarType());
                item.put("parentFieldId", field.getParentFieldId() == null ? null : String.valueOf(field.getParentFieldId()));
                fields.add(item);
            }
            result.put("ownerCode", first(owner.getString("scriptName"), owner.getString("objectCode"))); result.put("ownerLabel", owner.getString("objectLabel"));
        } else throw new IllegalArgumentException("该分类没有历史子字段");
        result.put("fields", fields);
        return result;
    }

    /**
     * 读取当前版本的可选字段。
     *
     * @param type 用于选择处理分支的类型，分支判断包括{@code MODEL}
     * @param ownerId 所属主体主键
     * @param versionId 版本记录主键
     * @param source 原始数据，分支判断包括{@code BUSINESS_VERSION}
     * @return 包含{@code versionId}、{@code versionSource}、{@code displayVersion}、{@code version}字段的映射
     */
    public Map<String, Object> fields(String type, Long ownerId, Long versionId, String source) {
        if (source == null || source.isBlank()) return fields(type, ownerId, versionId);
        if (!"BUSINESS_VERSION".equals(source)) throw new IllegalArgumentException("资源版本来源不匹配");
        GovernedResourceVersion anchor = readPublished(() -> versionMapper.selectById(versionId));
        if (anchor == null || !type.equals(anchor.getResourceType()) || !ownerId.equals(anchor.getResourceId()))
            throw new IllegalArgumentException("资源版本归属不匹配");
        GovernedResourceVersion head = ResourceVersionLines.head(versionHistory(type, ownerId), anchor);
        validateBusinessHead(head);
        Long nativeId = head.getId();
        if ("MODEL".equals(type)) {
            Integer number = JSON.parseObject(head.getSnapshotJson()).getInteger("publishedVersion");
            var nativeVersion = readPublished(() -> modelVersionMapper.selectOne(new LambdaQueryWrapper<RuleModelVersion>()
                    .eq(RuleModelVersion::getModelId, ownerId).eq(RuleModelVersion::getVersion, number)));
            if (nativeVersion == null) throw new IllegalArgumentException("模型版本没有执行快照");
            nativeId = nativeVersion.getId();
        }
        Map<String, Object> result = fields(type, ownerId, nativeId);
        result.put("versionId", String.valueOf(versionId)); result.put("versionSource", source);
        result.put("displayVersion", head.getDisplayVersion()); result.put("version", head.getVersionNo());
        return result;
    }

    /**
     * 解析版本内的字段定义。
     *
     * @param type 用于选择处理分支的类型
     * @param refId 被引用资源的主键
     * @param versionId 版本记录主键
     * @return 版本内的字段定义
     */
    public Map<String, Object> field(String type, Long refId, Long versionId) {
        return field(type, refId, versionId, null);
    }

    /**
     * 解析版本内的字段定义。
     *
     * @param type 用于选择处理分支的类型，分支判断包括{@code MODEL_OUTPUT}、{@code FUNCTION}、{@code DATA_OBJECT_ROOT}、{@code DATA_OBJECT}、{@code EXTERNAL_API}、{@code CONSTANT}
     * @param refId 被引用资源的主键
     * @param versionId 版本记录主键
     * @param versionSource 版本来源
     * @return 包含{@code displayVersion}、{@code versionSource}、{@code refId}、{@code refType}等字段的映射
     */
    public Map<String, Object> field(String type, Long refId, Long versionId, String versionSource) {
        ResourceVersionCall call = new ResourceVersionCall(type, refId, versionId, "", List.of(), null, null, versionSource);
        JSONObject snapshot = snapshot(call, null);
        JSONObject payload = snapshot.getJSONObject("payload");
        Map<String, Object> field = versionOption(versionId, snapshot.getInteger("version"), snapshot.getLong("ownerId"));
        field.put("displayVersion", snapshot.getInteger("displayVersion"));
        if (versionSource != null) field.put("versionSource", versionSource);
        field.put("refId", String.valueOf(refId)); field.put("refType", type);
        field.put("ownerProjectId", payload.get("projectId"));
        if (type.startsWith("MODEL")) {
            RuleModel model = modelVersions.executableModel(payload.toJavaObject(RuleModelVersion.class));
            field.put("ownerCode", model.getModelCode());
            field.put("code", model.getModelCode()); field.put("label", model.getModelName()); field.put("valueType", "OBJECT");
            if ("MODEL_OUTPUT".equals(type)) {
                RuleModelOutputField output = model.getOutputFields().stream().filter(item -> refId.equals(item.getId())).findFirst().orElseThrow();
                field.put("fieldCode", first(output.getFieldName(), output.getFeatureName(), output.getScriptName()));
                field.put("code", model.getModelCode() + "." + first(output.getFieldName(), output.getFeatureName(), output.getScriptName()));
                field.put("label", first(output.getFieldLabel(), output.getFieldName())); field.put("valueType", output.getFieldType());
            }
        } else if ("FUNCTION".equals(type)) {
            field.put("ownerCode", payload.getString("funcCode"));
            for (String key : List.of("funcCode", "funcName", "paramsJson", "returnType")) field.put(key, payload.get(key));
            field.put("supportsLegacyPdo", RuleFunctionService.supportsLegacyPdo(payload.toJavaObject(RuleFunction.class)));
        } else if ("DATA_OBJECT_ROOT".equals(type)) {
            field.put("ownerCode", payload.getString("objectCode"));
            field.put("code", first(payload.getString("scriptName"), payload.getString("objectCode")));
            field.put("label", payload.getString("objectLabel")); field.put("valueType", "OBJECT");
        } else if ("DATA_OBJECT".equals(type)) {
            RuleDataObjectField data = payload.getJSONArray("fields").toJavaList(RuleDataObjectField.class).stream()
                    .filter(item -> refId.equals(item.getId())).findFirst().orElseThrow();
            field.put("ownerCode", payload.getString("objectCode"));
            field.put("fieldCode", objectPath(payload, data));
            field.put("code", objectPath(payload, data)); field.put("label", data.getVarLabel()); field.put("valueType", data.getVarType());
        } else if (!"EXTERNAL_API".equals(type)) {
            field.put("ownerCode", payload.getString("varCode"));
            field.put("code", first(payload.getString("scriptName"), payload.getString("varCode")));
            field.put("label", payload.getString("varLabel")); field.put("valueType", payload.getString("varType"));
            field.put("varSource", payload.getString("varSource"));
            if ("VARIABLE".equals(type) && "API".equals(payload.getString("varSource"))) {
                var config = JSON.parseObject(payload.getString("sourceConfig"));
                if (config != null && config.getLong("apiConfigId") != null)
                    field.put("externalApiId", config.getString("apiConfigId"));
            }
            if ("CONSTANT".equals(type)) field.put("constantValue", payload.get("defaultValue"));
        }
        return field;
    }

    /**
     * 将历史快照整理为选择器候选项。供 {@code field} 使用。
     *
     * @param id 目标记录主键
     * @param version 需要定位的版本号
     * @param ownerId 所属主体主键
     * @return 包含{@code versionId}、{@code version}、{@code versionOwnerId}字段的映射
     */
    private static Map<String, Object> versionOption(Long id, Integer version, Long ownerId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("versionId", String.valueOf(id)); result.put("version", version); result.put("versionOwnerId", String.valueOf(ownerId));
        return result;
    }

    /**
     * 判断指定版本是否已发布。供 {@code fields} 使用。
     *
     * @param version 当前操作的版本
     * @return 指定版本是否已发布
     */
    private static boolean published(GovernedResourceVersion version) {
        return ResourceVersionLines.published(version);
    }

    /**
     * 查询可供选择的资源版本历史。供 {@code fields} 使用。
     *
     * @param type 用于选择处理分支的类型
     * @param id 目标记录主键
     * @return 受管资源版本列表
     */
    private List<GovernedResourceVersion> versionHistory(String type, Long id) {
        return readPublished(() -> versionMapper.selectList(new LambdaQueryWrapper<GovernedResourceVersion>()
                .select(GovernedResourceVersion.class, field -> !"secretPayloadCiphertext".equals(field.getProperty()))
                .eq(GovernedResourceVersion::getResourceType, type).eq(GovernedResourceVersion::getResourceId, id)
                .orderByDesc(GovernedResourceVersion::getVersionNo)));
    }

    /**
     * 读取与当前选择相符的配置版本。调用入口见 {@code RuleExperimentService.execute}。
     *
     * @param type 用于选择处理分支的类型
     * @param id 版本主键
     * @param versionId 版本记录主键
     * @return 受管资源版本
     * @throws IllegalArgumentException 资源版本归属不匹配
     */
    public GovernedResourceVersion configurationVersion(String type, Long id, Long versionId) {
        GovernedResourceVersion anchor = readPublished(() -> versionMapper.selectById(versionId));
        if (anchor == null || !type.equals(anchor.getResourceType()) || !id.equals(anchor.getResourceId()))
            throw new IllegalArgumentException("资源版本归属不匹配");
        GovernedResourceVersion head = ResourceVersionLines.head(versionHistory(type, id), anchor);
        validateBusinessHead(head);
        return head;
    }

    public RuleExternalDatasource apiDatasource(RuleExternalApiConfig api, RuleExternalDatasource live,
            VariableResolveOptions options) {
        if (live == null) throw new IllegalArgumentException("外数数据源不存在");
        var config = com.hengshucredit.rule.server.governance.SourceVersions.apiConfig(api.getExecutionConfig());
        var selected = selectedSource(config, "EXTERNAL_DATASOURCE", api.getDatasourceId(), live.getProjectId(),
                options, RuleExternalDatasource.class);
        if (selected == null) return live;
        if (!Integer.valueOf(1).equals(live.getStatus()) || !Objects.equals(live.getScope(), selected.getScope())
                || !Objects.equals(live.getProjectId(), selected.getProjectId()))
            throw new IllegalArgumentException("外数数据源已停用或归属变化");
        return selected;
    }

    /** 解析来源配置的业务号。请求内固定同一修订，凭据只在服务端按该修订恢复。 */
    public <T> T selectedSource(Map<?, ?> config, String type, Long id, Long projectId,
            VariableResolveOptions options, Class<T> entity) {
        Long anchor = com.hengshucredit.rule.server.governance.SourceVersions.anchor(config, type, id);
        if (anchor == null) return null;
        var heads = options == null ? null : options.getBusinessVersionHeads();
        String key = "SOURCE:" + type + ":" + id + ":" + anchor;
        var head = heads == null ? configurationVersion(type, id, anchor)
                : heads.computeIfAbsent(key, ignored -> configurationVersion(type, id, anchor));
        var payload = JSON.parseObject(head.getSnapshotJson());
        if (!"EXTERNAL_API".equals(type)) checkScope(payload.getString("scope"), payload.getLong("projectId"), projectId);
        if (head.getSecretDigest() != null && !head.getSecretDigest().isBlank()) {
            var full = readPublished(() -> versionMapper.selectById(head.getId()));
            if (full == null || !Objects.equals(full.getSecretDigest(), head.getSecretDigest())
                    || !Objects.equals(full.getSnapshotDigest(), head.getSnapshotDigest()))
                throw new IllegalArgumentException("绑定来源的审批凭据不匹配");
            payload = (JSONObject) JSON.toJSON(secretCodec.restore(com.hengshucredit.rule.server.governance.ResourceVersionLines.snapshot(full)));
        }
        if (!Integer.valueOf(1).equals(payload.getInteger("status")) || !id.equals(payload.getLong("id")))
            throw new IllegalArgumentException("来源版本未启用或身份不匹配");
        return payload.toJavaObject(entity);
    }

    /**
     * 验证所选业务版本的当前快照。供 {@code fields} 使用。
     *
     * @param head 当前版本
     */
    private void validateBusinessHead(GovernedResourceVersion head) {
        if (!ResourceVersionLines.published(head)) throw new IllegalArgumentException("指定版本尚未发布或已停用");
        if (!Objects.equals(Sha256Digests.text(head.getSnapshotJson()), head.getSnapshotDigest()))
            throw new IllegalArgumentException("版本摘要校验失败");
        if (!Objects.equals(JSON.parseObject(head.getSnapshotJson()).getLong("id"), head.getResourceId()))
            throw new IllegalArgumentException("版本快照资源归属不匹配");
    }

    /**
     * 读取固定引用对应的模型发布记录。供 {@code fields} 使用。
     *
     * @param version 当前操作的版本
     * @return 模型配置与文件信息
     * @throws IllegalArgumentException 模型版本只有配置快照、尚未发布，不能作为上游引用
     */
    private RuleModel publishedModel(RuleModelVersion version) {
        if (version != null) assertNativeVersionAvailable("MODEL", version.getModelId(), version.getBusinessVersion(), version.getId());
        RuleModel model = modelVersions.executableModel(version);
        JSONObject metadata = JSON.parseObject(version.getExecutionSnapshotJson()).getJSONObject("model");
        if (!Integer.valueOf(1).equals(version.getStatus()) || metadata == null
                || !Objects.equals(version.getVersion(), metadata.getInteger("publishedVersion"))) {
            throw new IllegalArgumentException("模型版本只有配置快照、尚未发布，不能作为上游引用");
        }
        // 制品装载时会把模型标为 PROJECT，历史版本的原始作用域应取自已校验的模型元数据。
        var caller = VariableResolveOptions.currentProjectAuthContext();
        if (caller != null && caller.isInstitutionAccess()) model.setScope(metadata.getString("scope"));
        return model;
    }

    /**
     * 确认历史版本引用的原生实现仍然可用。调用入口见 {@code snapshot}。
     *
     * @param type 用于选择处理分支的类型
     * @param ownerId 所属主体主键
     * @param businessVersion 业务版本
     * @param nativeId 原生主键
     * @throws IllegalArgumentException 所属业务版本已删除，不能再执行、引用或恢复
     */
    public void assertNativeVersionAvailable(String type, Long ownerId, Integer businessVersion, Long nativeId) {
        if (nativeVersionDeleted(versionHistory(type, ownerId), type, ownerId, businessVersion, nativeId))
            throw new IllegalArgumentException("所属业务版本已删除，不能再执行、引用或恢复");
    }

    /**
     * 判断历史引用所对应的原生版本是否已移除。
     *
     * @param history 历史
     * @param type 用于选择处理分支的类型，分支判断包括{@code MODEL}
     * @param ownerId 所属主体主键
     * @param businessVersion 业务版本
     * @param nativeId 原生主键
     * @return 对应的原生版本是否已移除
     */
    private boolean nativeVersionDeleted(List<GovernedResourceVersion> history, String type, Long ownerId, Integer businessVersion, Long nativeId) {
        List<GovernedResourceVersion> owned = history.stream().filter(row -> type.equals(row.getResourceType()) && Objects.equals(ownerId, row.getResourceId())).toList();
        for (var head : ResourceVersionLines.heads(owned)) {
            if (!Boolean.TRUE.equals(head.getDeleted())) continue;
            if (businessVersion != null && Objects.equals(businessVersion, head.getDisplayVersion())) return true;
            if (nativeId != null && (type + "_VERSION").equals(head.getLegacySourceType()) && Objects.equals(nativeId, head.getLegacySourceId())) return true;
            if ("MODEL".equals(type) && nativeId != null && Objects.equals(nativeId, JSON.parseObject(head.getSnapshotJson()).getLong("_modelContentVersionId"))) return true;
        }
        return false;
    }
    /**
     * 将引用类型转换为审批资源类型。供 {@code catalog} 使用。
     *
     * @param type 用于选择处理分支的类型
     * @return 审批类型
     * @throws IllegalArgumentException 该分类不支持固定版本
     */
    private static String governanceType(String type) {
        return switch (type) {
            case "VARIABLE", "CONSTANT" -> "VARIABLE";
            case "DATA_OBJECT_ROOT" -> "DATA_OBJECT";
            case "DATA_OBJECT", "EXTERNAL_API", "FUNCTION" -> type;
            default -> throw new IllegalArgumentException("该分类不支持固定版本");
        };
    }
    /**
     * 验证资源与调用项目的作用域关系。供 {@code snapshot} 使用。
     *
     * @param scope 业务作用域，分支判断包括{@code GLOBAL}
     * @param ownerProject 所属项目
     * @param projectId 业务所属项目的主键
     */
    private static void checkScope(String scope, Long ownerProject, Long projectId) {
        var caller = VariableResolveOptions.currentProjectAuthContext();
        if (caller != null && caller.isInstitutionAccess() && !caller.allowsDependency(scope, ownerProject))
            throw new IllegalArgumentException("指定资源版本超出本次执行范围");
        if (projectId != null && !"GLOBAL".equals(scope) && !Objects.equals(projectId, ownerProject))
            throw new IllegalArgumentException("指定资源版本不属于当前项目可用范围");
    }
    /**
     * 为版本取值派生独立的调用选项。调用入口见 {@code resolve}。
     *
     * @param source 控制本次取值范围、来源和调用缓存的选项
     * @param projectId 业务所属项目的主键
     * @return 本次取值使用的选项
     */
    static VariableResolveOptions fork(VariableResolveOptions source, Long projectId) {
        VariableResolveOptions target = new VariableResolveOptions();
        if (source != null) org.springframework.beans.BeanUtils.copyProperties(source, target);
        target.setInvocationCache(new VariableResolutionInvocationCache());
        if (source != null && source.getInvocationCache() != null) target.getInvocationCache().shareOriginalCalls(source.getInvocationCache());
        target.setRequiredNamesUpstreamOnly(true); target.setExecutionProjectId(projectId);
        target.setSourceStates(new LinkedHashMap<>()); target.setHistoryFieldDefinitions(null);
        return target;
    }
    /**
     * 组装所选对象字段的完整路径。调用入口见 {@code field}。
     *
     * @param owner 资源归属方
     * @param field 数据对象的字段定义
     * @return 所选对象字段的完整路径
     */
    static String objectPath(JSONObject owner, RuleDataObjectField field) {
        String root = first(owner.getString("scriptName"), owner.getString("objectCode"));
        var fields = DataObjectScriptPath.index(owner.getJSONArray("fields").toJavaList(RuleDataObjectField.class));
        return DataObjectScriptPath.resolve(root, field, fields::get);
    }
    /**
     * 读取固定资源版本。供 {@code resolve} 使用。
     *
     * @param value 待处理的原值
     * @param path 需要定位的路径
     * @return 选定资源版本中目标路径的值
     */
    private static Object read(Object value, String path) {
        if (path == null || path.isBlank()) return value;
        if (value instanceof Map<?, ?> map && map.containsKey(path)) return map.get(path);
        return value == null ? null : com.alibaba.fastjson.JSONPath.eval(value, path.startsWith("$") ? path : path.startsWith(".") || path.startsWith("[") ? "$" + path : "$." + path);
    }
    /**
     * 按顺序选择第一个可用值。供 {@code field} 使用。
     *
     * @param values 同一上下文中的值集合
     * @return 第一个可用值
     * @throws IllegalArgumentException 历史资源缺少字段编码
     */
    private static String first(String... values) {
        for (String value : values) if (value != null && !value.isBlank()) return value;
        throw new IllegalArgumentException("历史资源缺少字段编码");
    }
}
