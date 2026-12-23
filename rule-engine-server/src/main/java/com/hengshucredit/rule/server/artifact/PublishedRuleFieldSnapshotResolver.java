package com.hengshucredit.rule.server.artifact;

import static com.hengshucredit.rule.server.security.PublishedDependencyRead.readPublished;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.model.dto.RuleValidationIssue;
import com.hengshucredit.rule.model.entity.DecisionArtifact;
import com.hengshucredit.rule.model.entity.ArtifactDeployment;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.server.mapper.ArtifactDeploymentMapper;
import com.hengshucredit.rule.server.mapper.DecisionArtifactMapper;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import com.hengshucredit.rule.server.service.RuleFieldAnalyzer;
import com.hengshucredit.rule.server.service.ModelFileStore;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 解析发布版本或指定修订的冻结字段。核对归属、部署及两种摘要，缺失或损坏时只返回诊断，禁止从当前工作区补齐。 */
@Service
public class PublishedRuleFieldSnapshotResolver {
    static final String INPUT_FIELDS_PATH = "rule/input-fields.json";
    static final String OUTPUT_FIELDS_PATH = "rule/output-fields.json";
    static final String FIELD_RESOLUTION_PATH = "rule/field-resolution.json";
    private static final ObjectMapper STRICT_JSON = strictJsonMapper();

    @Resource
    private RulePublishedMapper publishedMapper;
    @Resource
    private DecisionArtifactMapper artifactMapper;
    @Resource
    private ArtifactDeploymentMapper deploymentMapper;
    @Resource
    private RuleRevisionMapper revisionMapper;
    @Resource
    @org.springframework.context.annotation.Lazy
    private com.hengshucredit.rule.server.service.RuleVersionBindingService versionService;

    @Resource
    private ArtifactRuntimeSnapshotService runtimeSnapshots = new ArtifactRuntimeSnapshotService();

    /**
     * 按规则主键查找当前生效发布，再从对应制品读取字段。
     *
     * @param definitionId 规则定义主键
     * @return 冻结字段或缺少生效发布的诊断
     */
    public RuleFieldAnalyzer.ResolvedFields resolve(Long definitionId) {
        RulePublished published = loadPublishedRule(definitionId);
        if (published == null) {
            return missing(definitionId, null, "未找到生效的已发布规则");
        }
        return resolve(published);
    }

    /**
     * 选择指定的发布版本绑定，未指定时读取当前发布，绑定失效时保留失败原因。
     *
     * @param definitionId 规则定义主键
     * @param versionBindingId 可选的规则版本绑定主键
     * @return 选定版本的冻结字段及诊断
     */
    public RuleFieldAnalyzer.ResolvedFields resolve(Long definitionId, Long versionBindingId) {
        if (versionBindingId == null) return resolve(definitionId);
        RulePublished published = loadPublishedRule(definitionId);
        if (published == null) return missing(definitionId, null, "未找到生效的已发布规则");
        try {
            return resolve(versionService.resolvePublished(published, versionBindingId));
        } catch (IllegalArgumentException | IllegalStateException failure) {
            return missing(definitionId, null, failure.getMessage());
        }
    }

    /**
     * 接受调用方已选定的发布记录，按其中的制品主键加载字段快照。
     *
     * @param published 包含修订与制品标识的发布记录
     * @return 与该发布记录相符的字段或阻断诊断
     */
    public RuleFieldAnalyzer.ResolvedFields resolve(RulePublished published) {
        return resolve(published, published == null || published.getDefinitionId() == null
                || published.getRevisionId() == null || published.getArtifactId() == null
                ? null : loadArtifact(published.getArtifactId()), null);
    }

    /** 复用测试已读取的生产制品，同时核验发布身份和内容摘要。 */
    public RuleFieldAnalyzer.ResolvedFields resolvePublication(RulePublished published, DecisionArtifact artifact) {
        return resolve(published, artifact, null);
    }

    /**
     * 精确修订读取，不通过当前已发布规则替换历史修订身份。
     *
     * @param revision 待分析的规则修订
     * @param artifact 对应的不可变制品实体
     * @return 精确修订的冻结字段及校验结果
     */
    public RuleFieldAnalyzer.ResolvedFields resolveRevision(RuleRevision revision, DecisionArtifact artifact) {
        if (revision == null) return missing(null, null, "规则修订不存在");
        RulePublished binding = new RulePublished();
        binding.setDefinitionId(revision.getDefinitionId());
        binding.setRevisionId(revision.getId());
        binding.setArtifactId(revision.getArtifactId());
        binding.setArtifactDigest(artifact == null ? null : artifact.getArtifactDigest());
        return resolve(binding, artifact, revision);
    }

    /**
     * 核对逻辑摘要、整包摘要、来源和目标部署后严格解析字段组件，每次调用都重新生成字段对象。
     *
     * @param published 包含修订与制品标识的发布记录
     * @param artifact 对应的不可变制品实体
     * @param revision 按修订读取时必须复核内容摘要的目标修订，按发布读取时为空
     * @return 冻结字段、局部输出及属性约束，校验失败时仅含错误
     */
    private RuleFieldAnalyzer.ResolvedFields resolve(RulePublished published, DecisionArtifact artifact,
                                                      RuleRevision revision) {
        if (published == null || published.getDefinitionId() == null
                || published.getRevisionId() == null || published.getArtifactId() == null) {
            return missing(published == null ? null : published.getDefinitionId(),
                    published == null ? null : published.getRevisionId(),
                    "已发布规则未绑定完整的修订与制品标识");
        }
        if (artifact == null || artifact.getPackageContent() == null
                || artifact.getPackageContent().length == 0) {
            return missing(published.getDefinitionId(), published.getRevisionId(),
                    "已发布规则绑定的字段快照制品不存在");
        }
        if (artifact.getId() == null || !published.getArtifactId().equals(artifact.getId())) {
            return invalid(published, "制品实体与已发布规则的 artifactId 不一致");
        }

        DecisionArtifactPackageCodec.DecodedPackage decoded;
        try {
            // 复用执行路径已有的有界解包缓存；仍核对本次实际字节，字段对象在下方重新解析。
            decoded = runtimeSnapshots.decodeVerified(artifact, Set.of(INPUT_FIELDS_PATH, OUTPUT_FIELDS_PATH, FIELD_RESOLUTION_PATH));
        } catch (ModelFileStore.LocalArtifactUnavailable missing) {
            return invalid(published, missing.getMessage());
        } catch (IllegalArgumentException | IllegalStateException e) {
            return invalid(published, "字段快照制品包校验失败");
        }
        if (!same(decoded.getArtifactDigest(), artifact.getArtifactDigest())
                || !same(decoded.getPackageDigest(), artifact.getPackageDigest())
                || !same(decoded.getArtifactDigest(), published.getArtifactDigest())) {
            return invalid(published, "字段快照制品摘要不一致");
        }

        DecisionArtifactPackage artifactPackage = decoded.getArtifactPackage();
        Long sourceDefinition = metadataId(artifactPackage.getMetadata(), "definitionId");
        Long sourceRevision = metadataId(artifactPackage.getMetadata(), "revisionId");
        if (sourceDefinition == null || sourceRevision == null) {
            return invalid(published, "制品清单缺少有效的源 definitionId/revisionId");
        }
        boolean localEntity = artifact.getDefinitionId() != null || artifact.getRevisionId() != null;
        if (localEntity && (!sourceDefinition.equals(artifact.getDefinitionId())
                || !sourceRevision.equals(artifact.getRevisionId()))) {
            return invalid(published, "制品实体与清单的源 definitionId/revisionId 不一致");
        }
        boolean directPublication = localEntity && sourceDefinition.equals(published.getDefinitionId())
                && sourceRevision.equals(published.getRevisionId());
        if (!directPublication && !matchesImportedTarget(published, artifact)) {
            return invalid(published, "字段快照制品缺少匹配的目标部署与修订绑定");
        }
        if (revision != null) {
            Object contentDigest = artifactPackage.getMetadata().get("contentDigest");
            String expectedDigest = directPublication && contentDigest instanceof String digest
                    ? digest : directPublication ? null : artifact.getArtifactDigest();
            if (!same(expectedDigest, revision.getContentDigest())) {
                return invalid(published, "修订内容摘要与字段快照制品的来源不一致");
            }
        }
        String snapshotModelType;
        try {
            snapshotModelType = snapshotModelType(artifactPackage.getMetadata());
        } catch (SnapshotFormatException e) {
            return invalid(published, "字段快照制品 modelType 元数据无效");
        }
        DecisionArtifactPackage.Component inputComponent =
                artifactPackage.getComponent(INPUT_FIELDS_PATH);
        DecisionArtifactPackage.Component outputComponent =
                artifactPackage.getComponent(OUTPUT_FIELDS_PATH);
        if (inputComponent == null || outputComponent == null) {
            return missing(published.getDefinitionId(), published.getRevisionId(),
                    "字段快照制品缺少输入或输出字段组件");
        }

        try {
            List<RuleDefinitionInputField> inputFields =
                    parseArray(inputComponent, RuleDefinitionInputField.class);
            List<RuleDefinitionOutputField> outputFields =
                    parseArray(outputComponent, RuleDefinitionOutputField.class);
            ResolutionMetadata metadata = readResolutionMetadata(
                    artifactPackage.getComponent(FIELD_RESOLUTION_PATH),
                    snapshotModelType, outputFields);
            return new RuleFieldAnalyzer.ResolvedFields(
                    inputFields, outputFields, Collections.emptyList(),
                    metadata.localOutputNames, metadata.inputPropertySchemas,
                    metadata.outputPropertySchemas, snapshotModelType);
        } catch (SnapshotFormatException e) {
            return invalid(published, "字段快照组件内容无效");
        }
    }

    /**
     * 获取规则当前启用的发布记录，用作默认字段来源。
     *
     * @param definitionId 规则定义主键
     * @return 当前发布行，无法查询或不存在时为空
     */
    protected RulePublished loadPublishedRule(Long definitionId) {
        return publishedMapper == null || definitionId == null ? null
                : publishedMapper.selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getDefinitionId, definitionId)
                .eq(RulePublished::getStatus, 1)
                .last("LIMIT 1"));
    }

    /**
     * 按发布记录提供的主键取得用于摘要校验的制品。
     *
     * @param artifactId 决策制品主键
     * @return 对应制品实体，缺失时为空
     */
    protected DecisionArtifact loadArtifact(Long artifactId) {
        return artifactMapper == null || artifactId == null ? null
                : artifactMapper.selectById(artifactId);
    }

    /**
     * 跨环境制品须同时匹配已完成的目标部署和目标修订，避免仅凭来源主键认定归属。
     *
     * @param published 包含修订与制品标识的发布记录
     * @param artifact 对应的不可变制品实体
     * @return 目标规则、修订、制品及摘要是否全部吻合
     */
    private boolean matchesImportedTarget(RulePublished published, DecisionArtifact artifact) {
        ArtifactDeployment deployment = loadDeployment(artifact.getId(), published.getDefinitionId());
        if (deployment == null || deployment.getId() == null || !"DEPLOYED".equals(deployment.getStatus())
                || !artifact.getId().equals(deployment.getArtifactId())
                || !published.getDefinitionId().equals(deployment.getTargetDefinitionId())) return false;
        RuleRevision target = loadTargetRevision(published.getRevisionId());
        return target != null && published.getRevisionId().equals(target.getId())
                && published.getDefinitionId().equals(target.getDefinitionId())
                && artifact.getId().equals(target.getArtifactId())
                && same(artifact.getArtifactDigest(), target.getContentDigest());
    }

    /**
     * 查找指定制品在目标规则上最新一次成功部署。
     *
     * @param artifactId 决策制品主键
     * @param definitionId 规则定义主键
     * @return 最新的已部署记录，无匹配时为空
     */
    protected ArtifactDeployment loadDeployment(Long artifactId, Long definitionId) {
        return deploymentMapper == null ? null : deploymentMapper.selectOne(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<ArtifactDeployment>()
                        .eq(ArtifactDeployment::getArtifactId, artifactId)
                        .eq(ArtifactDeployment::getTargetDefinitionId, definitionId)
                        .eq(ArtifactDeployment::getStatus, "DEPLOYED")
                        .orderByDesc(ArtifactDeployment::getId).last("LIMIT 1"));
    }

    /**
     * 在已发布内容的读取范围内加载目标修订，用于核对导入制品来源。
     *
     * @param revisionId 规则修订主键
     * @return 保留的目标修订，无法读取时为空
     */
    protected RuleRevision loadTargetRevision(Long revisionId) {
        return revisionMapper == null ? null : readPublished(() -> revisionMapper.selectById(revisionId));
    }

    /**
     * 按指定字段类型严格解析数组，拒绝空根、空元素、重复属性和尾随内容。
     *
     * @param <T> 输入或输出字段类型
     * @param component 当前处理的制品组件
     * @param type 数组元素的目标类
     * @return 独立的字段对象列表
     */
    private <T> List<T> parseArray(DecisionArtifactPackage.Component component, Class<T> type) {
        JavaType listType = STRICT_JSON.getTypeFactory()
                .constructCollectionType(List.class, type);
        try {
            List<T> values = STRICT_JSON.readValue(component.getContent(), listType);
            if (values == null) {
                throw new SnapshotFormatException("field array root must not be null");
            }
            if (values.contains(null)) {
                throw new SnapshotFormatException("field array items must not be null");
            }
            return values;
        } catch (IOException e) {
            throw new SnapshotFormatException(e);
        }
    }

    /**
     * 从冻结说明读取局部输出和属性约束。旧包缺少说明时，仅脚本类型可从无引用输出推断局部名。
     *
     * @param component 可选的字段解析组件
     * @param snapshotModelType 从冻结清单读取的设计器类型
     * @param outputFields 快照中的输出字段列表
     * @return 经验证的字段解析元数据
     */
    private ResolutionMetadata readResolutionMetadata(
            DecisionArtifactPackage.Component component,
            String snapshotModelType,
            List<RuleDefinitionOutputField> outputFields) {
        if (component == null) {
            Set<String> localOutputs = new LinkedHashSet<>();
            if ("SCRIPT".equals(snapshotModelType)) {
                for (RuleDefinitionOutputField field : outputFields) {
                    if (field.getVarId() == null && field.getRefType() == null) {
                        String name = field.getScriptName() == null
                                ? field.getFieldName() : field.getScriptName();
                        if (name != null && !name.isBlank()) {
                            localOutputs.add(name);
                        }
                    }
                }
            }
            return new ResolutionMetadata(localOutputs,
                    Collections.emptyMap(), Collections.emptyMap());
        }
        Map<String, Object> source;
        try {
            source = STRICT_JSON.readValue(component.getContent(),
                    new TypeReference<LinkedHashMap<String, Object>>() {
                    });
        } catch (IOException e) {
            throw new SnapshotFormatException(e);
        }
        if (source == null) {
            throw new SnapshotFormatException("field resolution root must not be null");
        }
        Set<String> localOutputs = stringSet(source.get("localOutputNames"));
        validateLocalOutputs(snapshotModelType, localOutputs, outputFields);
        Map<String, Object> inputSchemas = stringKeyMap(source.get("inputPropertySchemas"));
        Map<String, Object> outputSchemas = stringKeyMap(source.get("outputPropertySchemas"));
        return new ResolutionMetadata(localOutputs, inputSchemas, outputSchemas);
    }

    /**
     * 检查局部输出声明全部为非空白文本并按出现顺序去重。
     *
     * @param value 快照中的局部输出名称数组
     * @return 有序名称集合，缺失时为空集合
     */
    private Set<String> stringSet(Object value) {
        if (value == null) return Collections.emptySet();
        if (!(value instanceof List<?> list)) {
            throw new SnapshotFormatException("localOutputNames 必须是数组");
        }
        Set<String> result = new LinkedHashSet<>();
        for (Object item : list) {
            if (!(item instanceof String text) || text.isBlank()) {
                throw new SnapshotFormatException("localOutputNames 元素无效");
            }
            result.add(text);
        }
        return result;
    }

    /**
     * 校验属性约束以字符串为键，并复制外层映射。
     *
     * @param value 输入或输出字段的属性声明
     * @return 保留原属性名的映射，缺失时为空映射
     */
    private Map<String, Object> stringKeyMap(Object value) {
        if (value == null) return Collections.emptyMap();
        if (!(value instanceof Map<?, ?> map)) {
            throw new SnapshotFormatException("字段 schema 元数据必须是对象");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new SnapshotFormatException("字段 schema 元数据键无效");
            }
            result.put(key, entry.getValue());
        }
        return result;
    }

    /**
     * 只有脚本制品的无引用输出才可声明为局部字段，逐项校验冻结名称与引用类型。
     *
     * @param snapshotModelType 从冻结清单读取的设计器类型
     * @param localOutputs 声明的脚本局部名称
     * @param outputFields 快照中的输出字段列表
     */
    private void validateLocalOutputs(
            String snapshotModelType,
            Set<String> localOutputs,
            List<RuleDefinitionOutputField> outputFields) {
        if (!localOutputs.isEmpty() && !"SCRIPT".equals(snapshotModelType)) {
            throw new SnapshotFormatException(
                    "非 SCRIPT 制品不得声明 localOutputNames");
        }
        for (String localName : localOutputs) {
            boolean matched = false;
            for (RuleDefinitionOutputField field : outputFields) {
                String outputName = field.getScriptName() == null
                        ? field.getFieldName() : field.getScriptName();
                if (localName.equals(outputName)
                        && field.getVarId() == null && field.getRefType() == null) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                throw new SnapshotFormatException(
                        "localOutputNames 必须对应无引用的冻结输出字段");
            }
        }
    }

    /**
     * 从制品本身读取设计器类型，避免当前规则类型变化影响历史解析。
     *
     * @param metadata 冻结制品的清单元数据
     * @return 规范化的类型码，旧清单未提供时为空
     */
    private String snapshotModelType(Map<String, Object> metadata) {
        Object value = metadata.get("modelType");
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text) || text.isBlank()) {
            throw new SnapshotFormatException("modelType 必须是非空字符串");
        }
        return text.trim().toUpperCase(Locale.ROOT);
    }

    /**
     * 以精确整数方式解析来源主键，拒绝小数截断、非正值和溢出。
     *
     * @param metadata 冻结制品的清单元数据
     * @param key 来源定义或修订主键的属性名
     * @return 有效的正长整型主键，非法时为空
     */
    private Long metadataId(Map<String, Object> metadata, String key) {
        Object value = metadata.get(key);
        if (!(value instanceof Number number)) {
            return null;
        }
        try {
            long id = new BigDecimal(number.toString()).longValueExact();
            return id > 0 ? id : null;
        } catch (ArithmeticException | NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * 创建字段快照专用解析器，启用重复键和尾随 JSON 检查。
     *
     * @return 支持已注册数据类型模块的严格解析器
     */
    private static ObjectMapper strictJsonMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        mapper.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        return mapper;
    }

    /**
     * 复核摘要时要求预期值存在且原文完全一致。
     *
     * @param expected 预期摘要
     * @param actual 实际读取的摘要
     * @return 两项标识是否明确匹配
     */
    private boolean same(String expected, String actual) {
        return expected != null && expected.equals(actual);
    }

    /**
     * 将缺少发布、制品或字段组件的问题定位到具体修订。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @param message 缺失原因
     * @return 只包含快照缺失错误的字段结果
     */
    private RuleFieldAnalyzer.ResolvedFields missing(
            Long definitionId, Long revisionId, String message) {
        RuleValidationIssue issue = RuleValidationIssue.error(
                "FROZEN_REVISION_FIELD_SNAPSHOT_MISSING", "$.ruleFields",
                "RULE", definitionId, message).withRevisionId(revisionId);
        return errorFields(issue);
    }

    /**
     * 将摘要、身份或格式不一致的问题定位到当前发布。
     *
     * @param published 包含修订与制品标识的发布记录
     * @param message 具体校验失败原因
     * @return 只包含快照无效错误的字段结果
     */
    private RuleFieldAnalyzer.ResolvedFields invalid(RulePublished published, String message) {
        RuleValidationIssue issue = RuleValidationIssue.error(
                "FROZEN_REVISION_FIELD_SNAPSHOT_INVALID", "$.ruleFields",
                "RULE", published.getDefinitionId(), message)
                .withRevisionId(published.getRevisionId());
        return errorFields(issue);
    }

    /**
     * 清空无法验证的字段与属性映射，保留调用者可展示的错误。
     *
     * @param issue 阻止读取快照的校验问题
     * @return 没有可用字段的诊断结果
     */
    private RuleFieldAnalyzer.ResolvedFields errorFields(RuleValidationIssue issue) {
        return new RuleFieldAnalyzer.ResolvedFields(
                Collections.emptyList(), Collections.emptyList(),
                Collections.singletonList(issue), Collections.emptySet(),
                Collections.emptyMap(), Collections.emptyMap());
    }

    /**
     * 将脚本局部名与两侧属性约束一起交给字段分析器。
     *
     * @param localOutputNames 无外部引用的脚本输出名称
     * @param inputPropertySchemas 按输入原名索引的属性结构
     * @param outputPropertySchemas 按输出原名索引的属性结构
     */
    private record ResolutionMetadata(
            Set<String> localOutputNames,
            Map<String, Object> inputPropertySchemas,
            Map<String, Object> outputPropertySchemas) {
    }

    /** 表示已取得组件但内容不满足冻结字段格式，外层统一转换为制品无效诊断。 */
    private static final class SnapshotFormatException extends IllegalArgumentException {
        /**
         * 报告结构校验定位到的非法声明。
         *
         * @param message 具体格式问题
         */
        private SnapshotFormatException(String message) {
            super(message);
        }

        /**
         * 保留严格 JSON 解析失败的原始异常。
         *
         * @param cause 组件反序列化失败原因
         */
        private SnapshotFormatException(IOException cause) {
            super(cause);
        }
    }
}
