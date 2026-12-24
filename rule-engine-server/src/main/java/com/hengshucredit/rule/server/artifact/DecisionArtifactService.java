package com.hengshucredit.rule.server.artifact;

import com.hengshucredit.rule.server.service.ModelFileStore;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.dto.RulePreflightReport;
import com.hengshucredit.rule.model.entity.DecisionArtifact;
import com.hengshucredit.rule.model.entity.DecisionArtifactComponent;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.server.mapper.DecisionArtifactComponentMapper;
import com.hengshucredit.rule.server.mapper.DecisionArtifactMapper;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import com.hengshucredit.rule.server.service.FunctionRegistrar;
import com.hengshucredit.rule.server.service.RuleDefinitionService;
import com.hengshucredit.rule.server.service.RuleFieldAnalyzer;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 在规则审批时封装模型原文、脚本、接口契约、字段快照和依赖。持久化时分别记录逻辑制品摘要与实际 ZIP 摘要。 */
@Service
public class DecisionArtifactService {
    @Resource private ModelFileStore modelFiles;
    @Resource
    private RuleRevisionMapper revisionMapper;
    @Resource
    private DecisionArtifactMapper artifactMapper;
    @Resource
    private DecisionArtifactComponentMapper componentMapper;
    @Resource
    private RulePreflightValidationService preflightService;
    @Resource
    private RuleDependencyClosureService dependencyClosureService;
    @Resource
    private FunctionRegistrar functionRegistrar;
    @Resource
    private RuleDefinitionService definitionService;

    private final DecisionArtifactPackageCodec codec = new DecisionArtifactPackageCodec();

    /**
     * 按修订主键重新预检并组装审批制品，不接受外部预检结论。
     *
     * @param revisionId 规则修订主键
     * @param actor 记录本次操作的操作者标识
     * @return 新生成或复用的不可变制品
     */
    @Transactional
    public DecisionArtifact buildApprovedArtifact(Long revisionId, String actor) {
        return buildApprovedArtifact(revisionId, actor, null);
    }

    /**
     * 复用同一审批事务已完成的分析，组装前复核修订主键、锁版本和内容摘要。
     *
     * @param revisionId 规则修订主键
     * @param actor 记录本次操作的操作者标识
     * @param prepared 仅当前审批事务产生的预检结果，空时重新分析
     * @return 包含包内容的审批制品
     */
    @Transactional
    public DecisionArtifact buildApprovedArtifact(Long revisionId, String actor,
            RulePreflightValidationService.Analysis prepared) {
        return buildApprovedArtifact(revisionId, actor, prepared, true);
    }

    /**
     * 核对审批状态和预检证据，冻结运行脚本、字段与依赖并写入组件索引。相同逻辑摘要只在包摘要也匹配时复用。
     *
     * @param revisionId 规则修订主键
     * @param actor 记录本次操作的操作者标识
     * @param prepared 仅当前审批事务产生的预检结果，空时重新分析
     * @param returnPackageBytes 是否要求返回完整归档字节
     * @return 保存后的制品及其内容或共享存储引用
     */
    @Transactional
    public DecisionArtifact buildApprovedArtifact(Long revisionId, String actor,
            RulePreflightValidationService.Analysis prepared, boolean returnPackageBytes) {
        return buildArtifact(revisionId, actor, prepared, returnPackageBytes, false);
    }

    /** 跟随上游重建有效业务版本，包括已退出生产但仍可指定执行的版本。 */
    @Transactional
    public DecisionArtifact rebuildPublished(Long revisionId, String actor) {
        return buildArtifact(revisionId, actor, null, false, true);
    }

    private DecisionArtifact buildArtifact(Long revisionId, String actor, RulePreflightValidationService.Analysis prepared,
            boolean returnPackageBytes, boolean refresh) {
        RuleRevision revision = loadRevision(revisionId);
        if (revision == null) throw new IllegalArgumentException("规则修订不存在");
        if (refresh ? !("PUBLISHED".equals(revision.getState()) || "OFFLINE".equals(revision.getState()))
                : !"REVIEW".equals(revision.getState()) && !"APPROVED".equals(revision.getState())) {
            throw new IllegalStateException("仅 REVIEW 修订可生成审批制品");
        }
        RuleDefinition definition = loadDefinition(revision.getDefinitionId());
        if (definition == null) throw new IllegalArgumentException("规则定义不存在");
        if (prepared != null && (!java.util.Objects.equals(revisionId, prepared.report().getRevisionId())
                || !java.util.Objects.equals(revision.getLockVersion(), prepared.report().getLockVersion())
                || !java.util.Objects.equals(Sha256Digests.text(revision.getModelJson()), prepared.modelDigest())
                || !java.util.Objects.equals(revision.getContentDigest(), prepared.report().getContentDigest())))
            throw new IllegalStateException("批准分析与当前修订不一致");
        RulePreflightValidationService.Analysis analysis = prepared == null ? analyzeRevision(revisionId) : prepared;
        RulePreflightReport report = analysis.report();
        if (!report.isValid()) {
            throw new IllegalStateException("发布前验证未通过: "
                    + (report.getErrors().isEmpty() ? "未知错误" : report.getErrors().get(0).getMessage()));
        }
        if (report.isBreakingChangeReasonRequired()) {
            throw new IllegalStateException("破坏性 Schema 变更必须填写原因");
        }
        if (refresh && new RuleSchemaCompatibilityService().compare(revision.getInputSchemaJson(), revision.getOutputSchemaJson(),
                report.getInputSchemaJson(), report.getOutputSchemaJson()).hasBreakingChanges())
            throw new IllegalStateException("上游版本变化会破坏已发布规则的字段契约，请先调整下游规则");
        RuleFieldAnalyzer.ResolvedFields fields = analysis.fields();
        RuleDependencyClosureService.DependencyClosure closure = analysis.dependencies();
        if (closure.hasErrors()) {
            throw new IllegalStateException("依赖闭包校验未通过");
        }

        DecisionArtifactPackage artifactPackage = new DecisionArtifactPackage();
        artifactPackage.putMetadata("definitionId", revision.getDefinitionId());
        artifactPackage.putMetadata("revisionId", revision.getId());
        if (definition.getModelType() != null) {
            artifactPackage.putMetadata("modelType", definition.getModelType());
        }
        artifactPackage.putMetadata("contentDigest", report.getContentDigest());
        artifactPackage.putMetadata("dependencyDigest", closure.getDependencyDigest());
        artifactPackage.putMetadata("javaMajor", 17);
        artifactPackage.putMetadata("qlExpressVersion", "4.1.3");
        artifactPackage.putMetadata("jpmmlVersion", "1.7.7");
        artifactPackage.putMetadata("onnxRuntimeVersion", "1.26.0");
        addText(artifactPackage, "rule/model.json", "application/json", revision.getModelJson());
        addText(artifactPackage, "rule/compiled.ql", "text/plain", report.getCompiledScript());
        addText(artifactPackage, "runtime/compiled.ql", "text/plain",
                buildRuntimeScript(report.getCompiledScript(), closure.getDependencies()));
        addText(artifactPackage, "schemas/input.schema.json", "application/schema+json",
                report.getInputSchemaJson());
        addText(artifactPackage, "schemas/output.schema.json", "application/schema+json",
                report.getOutputSchemaJson());
        List<RuleDefinitionInputField> inputFields = fields.getInputFields();
        addText(artifactPackage, "rule/input-fields.json", "application/json",
                CanonicalJson.write(inputFields));
        List<RuleDefinitionOutputField> outputFields = fields.getOutputFields();
        addText(artifactPackage, "rule/output-fields.json", "application/json",
                CanonicalJson.write(outputFields));
        Map<String, Object> fieldResolution = new LinkedHashMap<>();
        fieldResolution.put("localOutputNames", fields.getLocalOutputNames());
        fieldResolution.put("inputPropertySchemas", fields.getInputPropertySchemas());
        fieldResolution.put("outputPropertySchemas", fields.getOutputPropertySchemas());
        addText(artifactPackage, "rule/field-resolution.json", "application/json",
                CanonicalJson.write(fieldResolution));
        if (revision.getOpenApiConfigJson() != null && !revision.getOpenApiConfigJson().isBlank()) {
            addText(artifactPackage, "rule/open-api.json", "application/json",
                    revision.getOpenApiConfigJson());
        }
        Map<String, Object> validation = new LinkedHashMap<>();
        validation.put("valid", report.isValid());
        validation.put("errors", report.getErrors());
        validation.put("warnings", report.getWarnings());
        validation.put("schemaCompatibility", CanonicalJson.readMap(report.getSchemaCompatibilityJson()));
        addText(artifactPackage, "validation/report.json", "application/json",
                CanonicalJson.write(validation));
        for (ArtifactDependency dependency : closure.getDependencies()) {
            Map<String, Object> portableMetadata = new LinkedHashMap<>(dependency.getMetadata());
            portableMetadata.put("componentId", dependency.getComponentId());
            portableMetadata.put("resourceType", dependency.getResourceType());
            portableMetadata.put("resourceId", dependency.getResourceId());
            portableMetadata.put("version", dependency.getVersion());
            portableMetadata.put("embeddingMode", dependency.getEmbeddingMode());
            if ("EXPLICIT_BINDING".equals(dependency.getEmbeddingMode())) {
                portableMetadata.putAll(CanonicalJson.readMap(dependency.getContent()));
            }
            dependency.addTo(artifactPackage, portableMetadata);
        }

        var encoded = codec.encodePackage(artifactPackage, true, returnPackageBytes ? null : modelFiles);
        byte[] packageContent = encoded.bytes();
        String packageDigest = encoded.packageDigest();
        DecisionArtifact existing = findByDigest(encoded.artifactDigest());
        if (existing != null) {
            if (!packageDigest.equals(existing.getPackageDigest())) {
                throw new IllegalStateException("相同制品摘要对应不同包内容");
            }
            return existing;
        }

        DecisionArtifact artifact = new DecisionArtifact();
        artifact.setDefinitionId(revision.getDefinitionId());
        artifact.setRevisionId(revisionId);
        artifact.setArtifactDigest(encoded.artifactDigest());
        artifact.setPackageDigest(packageDigest);
        artifact.setFormatVersion(DecisionArtifactPackage.FORMAT_VERSION);
        artifact.setManifestJson(buildManifestJson(artifactPackage, encoded.artifactDigest()));
        artifact.setValidationReportJson(CanonicalJson.write(validation));
        artifact.setRuntimeConstraintsJson(runtimeConstraints(closure.getDependencies()));
        artifact.setPackageContent(encoded.stored() || modelFiles == null ? packageContent : modelFiles.artifactContent(artifactPackage, packageContent));
        artifact.setPackageSize(encoded.size());
        artifact.setCreateBy(actor);
        artifact.setCreateTime(LocalDateTime.now());
        insertArtifact(artifact);
        if (returnPackageBytes) artifact.setPackageContent(packageContent);

        Map<String, ArtifactDependency> byPath = new HashMap<>();
        for (ArtifactDependency dependency : closure.getDependencies()) {
            byPath.put(dependency.getComponentPath(), dependency);
        }
        for (DecisionArtifactPackage.Component component : artifactPackage.getComponents().values()) {
            ArtifactDependency dependency = byPath.get(component.getPath());
            DecisionArtifactComponent record = new DecisionArtifactComponent();
            record.setArtifactId(artifact.getId());
            record.setComponentId(dependency == null ? "RULE_COMPONENT:" + component.getPath()
                    : dependency.getComponentId());
            record.setComponentType(dependency == null ? "RULE" : dependency.getResourceType());
            record.setSourceType(dependency == null ? "RULE_REVISION" : dependency.getResourceType());
            record.setSourceId(dependency == null ? revision.getId() : dependency.getResourceId());
            record.setSourceVersion(dependency == null ? revision.getRevisionNo() : dependency.getVersion());
            record.setPackagePath(component.getPath());
            record.setMediaType(component.getMediaType());
            record.setContentDigest(component.digest());
            record.setContentSize((long) component.size());
            record.setMetadataJson(PythonArtifactModels.storedComponentMetadata(component, dependency == null ? null : dependency.getMetadata()));
            record.setCreateTime(LocalDateTime.now());
            insertComponent(record);
        }
        return artifact;
    }

    /**
     * 按制品主键查询，必要时从共享存储恢复归档原件。
     *
     * @param artifactId 决策制品主键
     * @return 含实际内容的制品记录，缺失时为空
     */
    public DecisionArtifact getById(Long artifactId) {
        return ModelFileStore.hydrated(modelFiles, artifactMapper.selectById(artifactId));
    }

    /**
     * 从同一份经过校验的制品读取规则运行脚本和输入输出契约。
     *
     * @param artifactId 决策制品主键
     * @return 发布或执行需要的规则投影
     */
    public RuntimeProjection loadRuntimeProjection(Long artifactId) {
        DecisionArtifact artifact = getById(artifactId);
        if (artifact == null) throw new IllegalArgumentException("决策制品不存在");
        DecisionArtifactPackage decoded = codec.decode(artifact.getPackageContent()).getArtifactPackage();
        return new RuntimeProjection(text(decoded, "rule/model.json"),
                text(decoded, "runtime/compiled.ql"), text(decoded, "rule/open-api.json"),
                text(decoded, "schemas/input.schema.json"),
                text(decoded, "schemas/output.schema.json"));
    }

    /**
     * 按约定路径读取文本组件，兼容旧包缺少可选文件。
     *
     * @param artifactPackage 已组装的决策制品包
     * @param path 组件在制品包内的相对路径
     * @return 组件的 UTF-8 文本，不存在时为空
     */
    private String text(DecisionArtifactPackage artifactPackage, String path) {
        DecisionArtifactPackage.Component component = artifactPackage.getComponent(path);
        return component == null ? null : new String(component.getContent(), StandardCharsets.UTF_8);
    }

    /**
     * 将脚本、字段或报告按 UTF-8 写入指定组件。
     *
     * @param artifactPackage 已组装的决策制品包
     * @param path 组件在制品包内的相对路径
     * @param mediaType 组件媒体类型
     * @param value 原始文本，空值按空串编码
     */
    private void addText(DecisionArtifactPackage artifactPackage, String path,
                         String mediaType, String value) {
        artifactPackage.addComponent(path, mediaType,
                (value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 从闭包中提取随包嵌入的脚本函数并生成前缀，置于规则脚本之前。
     *
     * @param compiledScript 本次编译得到的规则脚本
     * @param dependencies 预检通过的冻结依赖列表
     * @return 可直接执行的合并脚本，无前缀时返回原脚本
     */
    private String buildRuntimeScript(String compiledScript, List<ArtifactDependency> dependencies) {
        if (functionRegistrar == null) return compiledScript;
        List<RuleFunction> functions = new ArrayList<>();
        for (ArtifactDependency dependency : dependencies) {
            if (!"FUNCTION".equals(dependency.getResourceType())
                    || !"EMBEDDED".equals(dependency.getEmbeddingMode())) continue;
            Map<String, Object> source = CanonicalJson.readMap(dependency.getContent());
            RuleFunction function = new RuleFunction();
            function.setId(dependency.getResourceId());
            function.setFuncCode(textValue(source.get("funcCode")));
            function.setParamsJson(textValue(source.get("paramsJson")));
            function.setReturnType(textValue(source.get("returnType")));
            function.setImplType(textValue(source.get("implType")));
            function.setImplScript(textValue(source.get("implScript")));
            functions.add(function);
        }
        String prefix = functionRegistrar.buildScriptFunctionPrefix(functions);
        return prefix == null || prefix.isEmpty() ? compiledScript : prefix + compiledScript;
    }

    /**
     * 从冻结函数描述读取可选文本属性，保留空值。
     *
     * @param value 函数字段值
     * @return 属性的文本表示或空值
     */
    private String textValue(Object value) {
        return value == null ? null : value.toString();
    }

    /**
     * 仅列出未随包嵌入、需要目标环境提供或绑定的资源。
     *
     * @param dependencies 预检通过的冻结依赖列表
     * @return 包含组件标识与依赖方式的运行要求 JSON
     */
    private String runtimeConstraints(List<ArtifactDependency> dependencies) {
        List<Map<String, Object>> requirements = dependencies.stream()
                .filter(dependency -> !"EMBEDDED".equals(dependency.getEmbeddingMode()))
                .map(dependency -> Map.<String, Object>of(
                        "componentId", dependency.getComponentId(),
                        "mode", dependency.getEmbeddingMode()))
                .toList();
        return CanonicalJson.write(Map.of("requirements", requirements));
    }

    /**
     * 为制品主表生成可查询的清单，记录元数据及组件路径、类型、大小和摘要。
     *
     * @param artifactPackage 已组装的决策制品包
     * @param artifactDigest 按规范清单计算的逻辑制品摘要
     * @return 供审计查询的规范 JSON 清单
     */
    private String buildManifestJson(DecisionArtifactPackage artifactPackage, String artifactDigest) {
        List<Map<String, Object>> components = artifactPackage.getComponents().values().stream()
                .map(component -> Map.<String, Object>of(
                        "path", component.getPath(),
                        "mediaType", component.getMediaType(),
                        "size", component.size(),
                        "digest", component.digest()))
                .toList();
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("formatVersion", DecisionArtifactPackage.FORMAT_VERSION);
        manifest.put("artifactDigest", artifactDigest);
        manifest.put("metadata", artifactPackage.getMetadata());
        manifest.put("components", components);
        return CanonicalJson.write(manifest);
    }

    /**
     * 组包前重新取得待审批修订以复核状态和锁版本。
     *
     * @param revisionId 规则修订主键
     * @return 持久化修订记录
     */
    protected RuleRevision loadRevision(Long revisionId) {
        return revisionMapper.selectById(revisionId);
    }

    /**
     * 读取来源规则的设计器类型并核实定义存在。
     *
     * @param definitionId 规则定义主键
     * @return 规则定义，缺少服务或记录时为空
     */
    protected RuleDefinition loadDefinition(Long definitionId) {
        return definitionService == null ? null : definitionService.getById(definitionId);
    }

    /**
     * 按正式发布标准重新分析持久化修订。
     *
     * @param revisionId 规则修订主键
     * @return 带回归证据检查、字段和依赖闭包的分析结果
     */
    protected RulePreflightValidationService.Analysis analyzeRevision(Long revisionId) {
        return preflightService.analyzeForPublication(revisionId);
    }

    /**
     * 查阅当前定义的输入字段，冻结审批制品时以修订中的分析结果为准。
     *
     * @param definitionId 规则定义主键
     * @return 输入字段列表，缺少定义服务时为空列表
     */
    protected List<RuleDefinitionInputField> loadInputFields(Long definitionId) {
        return definitionService == null ? Collections.emptyList()
                : definitionService.listInputFields(definitionId);
    }

    /**
     * 查阅当前定义的输出字段，冻结审批制品时以修订中的分析结果为准。
     *
     * @param definitionId 规则定义主键
     * @return 输出字段列表，缺少定义服务时为空列表
     */
    protected List<RuleDefinitionOutputField> loadOutputFields(Long definitionId) {
        return definitionService == null ? Collections.emptyList()
                : definitionService.listOutputFields(definitionId);
    }

    /**
     * 按规则与修订主键独立解析依赖，供需要单独检查引用的调用方使用。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @return 已解析依赖和校验问题组成的闭包
     */
    protected RuleDependencyClosureService.DependencyClosure resolveDependencies(
            Long definitionId, Long revisionId) {
        return dependencyClosureService.resolve(definitionId, revisionId);
    }

    /**
     * 按逻辑摘要查找既有制品，恢复存储原件供包摘要复核。
     *
     * @param artifactDigest 按规范清单计算的逻辑制品摘要
     * @return 首条匹配记录，未命中时为空
     */
    protected DecisionArtifact findByDigest(String artifactDigest) {
        return ModelFileStore.hydrated(modelFiles, artifactMapper.selectOne(new LambdaQueryWrapper<DecisionArtifact>()
                .eq(DecisionArtifact::getArtifactDigest, artifactDigest).last("LIMIT 1")));
    }

    /**
     * 写入制品主记录，后续组件关联使用生成的主键。
     *
     * @param artifact 已填写归档信息及审核来源的制品
     */
    protected void insertArtifact(DecisionArtifact artifact) {
        artifactMapper.insert(artifact);
    }

    /**
     * 保存一项组件索引及来源版本，供制品审计和依赖检索。
     *
     * @param component 已绑定制品主键的组件记录
     */
    protected void insertComponent(DecisionArtifactComponent component) {
        componentMapper.insert(component);
    }

    /** 汇集同一不可变制品中的设计内容、可执行脚本和对外接口，供发布时整体使用。 */
    public static final class RuntimeProjection {
        private final String modelJson;
        private final String compiledScript;
        private final String openApiConfigJson;
        private final String inputSchemaJson;
        private final String outputSchemaJson;

        /**
         * 用同一归档解码出的五项文本构造运行投影。
         *
         * @param modelJson 冻结的规则设计JSON
         * @param compiledScript 包含脚本函数前缀的运行脚本
         * @param openApiConfigJson 可选的开放接口映射
         * @param inputSchemaJson 输入契约JSON
         * @param outputSchemaJson 输出契约JSON
         */
        public RuntimeProjection(String modelJson, String compiledScript, String openApiConfigJson,
                                 String inputSchemaJson, String outputSchemaJson) {
            this.modelJson = modelJson;
            this.compiledScript = compiledScript;
            this.openApiConfigJson = openApiConfigJson;
            this.inputSchemaJson = inputSchemaJson;
            this.outputSchemaJson = outputSchemaJson;
        }

        /**
         * 展示或恢复制品对应的设计内容。
         *
         * @return 冻结模型 JSON 原文
         */
        public String getModelJson() {
            return modelJson;
        }

        /**
         * 为规则执行提供已经合并内嵌函数的脚本。
         *
         * @return 运行时 QL 文本
         */
        public String getCompiledScript() {
            return compiledScript;
        }

        /**
         * 在开放接口执行时使用同版本的字段映射。
         *
         * @return 冻结配置 JSON，未声明时为空
         */
        public String getOpenApiConfigJson() {
            return openApiConfigJson;
        }

        /**
         * 校验外部请求时取得制品输入结构。
         *
         * @return 输入 Schema 文本
         */
        public String getInputSchemaJson() {
            return inputSchemaJson;
        }

        /**
         * 校验或展示响应字段时取得制品输出结构。
         *
         * @return 输出 Schema 文本
         */
        public String getOutputSchemaJson() {
            return outputSchemaJson;
        }
    }
}
