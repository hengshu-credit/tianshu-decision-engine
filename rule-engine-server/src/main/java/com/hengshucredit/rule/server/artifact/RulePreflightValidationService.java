package com.hengshucredit.rule.server.artifact;

import com.hengshucredit.rule.server.service.ReservedContentCode;

import com.hengshucredit.rule.server.governance.ResourceCodeValidation;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.core.compiler.CompileResult;
import com.hengshucredit.rule.model.dto.RulePreflightReport;
import com.hengshucredit.rule.model.dto.RuleValidationIssue;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import com.hengshucredit.rule.server.service.RuleCompileService;
import com.hengshucredit.rule.server.service.RuleDefinitionService;
import com.hengshucredit.rule.server.service.RuleFieldAnalyzer;
import com.hengshucredit.rule.server.service.RuleReferenceIntegrityService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 把画布解析成可审核的字段契约、脚本与依赖清单。设计器可预览同一份报告， 正式送审与发布还须读取持久化修订并校验固定用例证据。 */
@Service
public class RulePreflightValidationService {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(RulePreflightValidationService.class);
    @Resource
    private RuleRevisionMapper revisionMapper;
    @Resource
    private RulePublishedMapper publishedMapper;
    @Resource
    private RuleDefinitionService definitionService;
    @Resource
    private RuleReferenceIntegrityService referenceIntegrityService;
    @Resource
    private RuleCompileService compileService;
    @Resource
    private RuleDependencyClosureService dependencyClosureService;
    @Resource
    private RuleFieldAnalyzer ruleFieldAnalyzer;
    @Resource
    private com.hengshucredit.rule.server.service.RuleRegressionEvidenceService regressionEvidence;

    private final RuleSchemaService schemaService = new RuleSchemaService();
    private final RuleSchemaCompatibilityService compatibilityService =
            new RuleSchemaCompatibilityService();

    /**
     * 读取修订后预检。基础检查通过才追加固定用例门禁。
     *
     * @param revisionId 规则修订主键
     * @return 供调用方展示的报告，错误和警告分别存放
     */
    public RulePreflightReport validate(Long revisionId) {
        RuleRevision revision = loadRevision(revisionId);
        RulePreflightReport report = validatePreview(revision);
        report.setRevisionId(revisionId);
        if (report.isValid()) regressionEvidence.appendGate(revision.getDefinitionId(), report);
        return report;
    }

    /**
     * 与持久化预检共享校验，但绝不插入临时修订。
     *
     * @param revision 待检查的内存修订
     * @return 包含回归摘要检查的预览报告
     */
    public RulePreflightReport validatePreview(RuleRevision revision) {
        return validatePreview(revision, true);
    }

    /**
     * 预览内存中的修订，无需先插入草稿。
     *
     * @param revision 可以是由当前画布构造的临时修订
     * @param includeRegressionSummary 是否在基础检查通过时附加用例摘要
     * @return 当前分析报告，不能用作后续发布的授权依据
     */
    public RulePreflightReport validatePreview(RuleRevision revision, boolean includeRegressionSummary) {
        return analyze(revision, includeRegressionSummary).report();
    }

    /**
     * 一次操作内共享的解析结果。提前失败时字段、依赖和模型摘要可能为空。
     *
     * @param report 记录编译与校验结论的报告
     * @param fields 从本次修订解析出的字段及属性约束
     * @param dependencies 本次编译脚本引用的冻结依赖闭包
     * @param modelDigest 模型JSON原文的SHA-256摘要
     */
    public record Analysis(RulePreflightReport report, RuleFieldAnalyzer.ResolvedFields fields,
                           RuleDependencyClosureService.DependencyClosure dependencies, String modelDigest) { }

    /**
     * 从数据库重新读取待发布修订，避免沿用设计器编译时的旧依赖或用例结论。
     *
     * @param revisionId 待校验的持久化修订主键
     * @return 包含固定用例门禁结论的分析结果，调用方仍须检查报告有效性
     */
    public Analysis analyzeForPublication(Long revisionId) {
        RuleRevision revision = loadRevision(revisionId);
        Analysis analysis = analyze(revision, true);
        if (analysis.report().isValid()) regressionEvidence.appendGate(revision.getDefinitionId(), analysis.report());
        return analysis;
    }

    /**
     * 按当前定义解析字段与引用，编译后用本次脚本计算依赖，再与历史版本比较接口兼容性。
     * <p>新增诊断时保留路径、资源类型和资源主键。错误使报告失效，破坏性接口变化另记警告
     * 及是否需要说明原因，不能只看脚本是否生成。
     *
     * @param revision 包含 definitionId、modelJson 和来源信息的修订
     * @param includeRegressionSummary 为 true 时在有效报告中补充回归摘要，不在此处执行用例
     * @return 本次分析使用的报告、字段、依赖及模型原文摘要
     */
    public Analysis analyze(RuleRevision revision, boolean includeRegressionSummary) {
        long started = System.nanoTime();
        Map<String, Long> durations = new LinkedHashMap<>();
        RulePreflightReport report = new RulePreflightReport();
        report.setRevisionId(revision == null ? null : revision.getId());
        if (revision == null) {
            report.getErrors().add(RuleValidationIssue.error("REVISION_NOT_FOUND", "$", "规则修订不存在"));
            report.setValid(false);
            return new Analysis(report, null, null, null);
        }
        RuleDefinition definition = loadDefinition(revision.getDefinitionId());
        report.setLockVersion(revision.getLockVersion());
        if (definition == null) {
            report.getErrors().add(RuleValidationIssue.error("DEFINITION_NOT_FOUND", "$", "规则定义不存在"));
            report.setValid(false);
            return new Analysis(report, null, null, null);
        }

        String ruleCodeError = ReservedContentCode.error(definition.getRuleCode());
        if (ruleCodeError != null) report.getErrors().add(RuleValidationIssue.error("RESERVED_CONTENT_CODE", "$.ruleCode", ruleCodeError));
        for (var issue : ResourceCodeValidation.designer(definition.getModelType(), revision.getModelJson()))
            report.getErrors().add(RuleValidationIssue.error("RESERVED_CONTENT_CODE", issue.path(), issue.message()));

        long stage = System.nanoTime();
        RuleFieldAnalyzer.ResolvedFields fields;
        try { fields = resolveFields(definition, revision); }
        catch (com.hengshucredit.rule.server.service.ResourceVersionService.InvalidReference invalid) {
            report.getErrors().add(invalid.issue().withRevisionId(revision.getId()));
            report.setValid(false);
            return new Analysis(report, null, null, null);
        }
        stage = recordDuration(durations, "fields", stage);
        fields.getDiagnostics().forEach(issue -> issue.setRevisionId(revision.getId()));
        fields.getDiagnostics().forEach(issue -> addIssue(report, issue));

        RuleReferenceIntegrityService.AuditReport audit = auditReferences(definition, revision);
        stage = recordDuration(durations, "references", stage);
        for (RuleReferenceIntegrityService.ReferenceIssue issue : audit.getIssues()) {
            report.getErrors().add(RuleValidationIssue.error("REFERENCE_" + issue.getReason(),
                    issue.getPath(), issue.getRefType(), issue.getRefId(), issue.getMessage()));
        }

        CompileResult compileResult = compile(definition, revision);
        stage = recordDuration(durations, "compile", stage);
        if (!compileResult.isSuccess()) {
            report.getErrors().add(RuleValidationIssue.error("COMPILE_FAILED",
                    compileResult.getErrorPath() == null ? "$" : compileResult.getErrorPath(), compileResult.getErrorMessage()));
        } else {
            report.setCompiledScript(compileResult.getCompiledScript());
            report.setCompiledType(compileResult.getCompiledType());
        }

        RuleRevision compiledRevision = new RuleRevision();
        org.springframework.beans.BeanUtils.copyProperties(revision, compiledRevision);
        compiledRevision.setCompiledScript(report.getCompiledScript());
        RuleDependencyClosureService.DependencyClosure closure =
                resolveDependencies(definition, compiledRevision, fields);
        stage = recordDuration(durations, "dependencies", stage);
        report.setDependencyDigest(closure.getDependencyDigest());
        for (RuleValidationIssue issue : closure.getIssues()) {
            addIssue(report, issue);
        }

        RuleSchemaService.SchemaSnapshot schemas;
        try {
            schemas = schemaService.build(fields.getInputFields(), fields.getOutputFields(),
                    propertySchemas(fields.getInputPropertySchemas()),
                    propertySchemas(fields.getOutputPropertySchemas()));
            report.setInputSchemaJson(schemas.getInputSchemaJson());
            report.setOutputSchemaJson(schemas.getOutputSchemaJson());
            report.setFieldDigest(fieldDigest(fields));
        } catch (IllegalArgumentException e) {
            report.getErrors().add(RuleValidationIssue.error("SCHEMA_INVALID", "$", e.getMessage()));
            schemas = schemaService.build(Collections.emptyList(), Collections.emptyList(),
                    Collections.emptyMap(), Collections.emptyMap());
            report.setInputSchemaJson(schemas.getInputSchemaJson());
            report.setOutputSchemaJson(schemas.getOutputSchemaJson());
        }

        RuleRevision previous = loadPreviousPublishedRevision(revision);
        RuleSchemaCompatibilityService.CompatibilityReport compatibility = null;
        if (previous != null && !blank(previous.getInputSchemaJson())
                && !blank(previous.getOutputSchemaJson())) {
            try {
                compatibility = compatibilityService.compare(previous.getInputSchemaJson(),
                        previous.getOutputSchemaJson(), report.getInputSchemaJson(),
                        report.getOutputSchemaJson());
                report.setSchemaCompatibilityJson(CanonicalJson.write(compatibility));
                report.setBreakingSchemaChange(compatibility.hasBreakingChanges());
                if (compatibility.hasBreakingChanges()) {
                    for (var change : compatibility.getChanges()) {
                        if (change.isBreaking()) {
                            String path = (change.getChangeType().contains("INPUT") ? "input." : "output.") + change.getFieldName();
                            report.getWarnings().add(RuleValidationIssue.warning("BREAKING_SCHEMA_CHANGE",
                                    path, change.getMessage() + "：" + change.getFieldName()));
                        }
                    }
                    report.setBreakingChangeReasonRequired(blank(revision.getForcePublishReason()));
                }
            } catch (IllegalArgumentException e) {
                report.getErrors().add(RuleValidationIssue.error("SCHEMA_COMPARISON_FAILED", "$", e.getMessage()));
            }
        }
        if (compatibility == null) {
            report.setSchemaCompatibilityJson(CanonicalJson.write(Map.of("changes", Collections.emptyList())));
        }

        if ("FLOW".equals(definition.getModelType()) || "TREE".equals(definition.getModelType())) {
            deduplicateCanvasCopies(report.getErrors(), revision.getModelJson());
            deduplicateCanvasCopies(report.getWarnings(), revision.getModelJson());
        }

        Map<String, Object> digestSource = new LinkedHashMap<>();
        digestSource.put("definitionId", definition.getId());
        digestSource.put("revisionId", revision.getId());
        digestSource.put("modelJson", revision.getModelJson());
        digestSource.put("compiledScript", report.getCompiledScript());
        digestSource.put("compiledType", report.getCompiledType());
        digestSource.put("inputSchema", schemas.getInputSchema());
        digestSource.put("outputSchema", schemas.getOutputSchema());
        digestSource.put("dependencyDigest", closure.getDependencyDigest());
        report.setContentDigest(Sha256Digests.bytes(CanonicalJson.writeBytes(digestSource)));
        report.setValid(report.getErrors().isEmpty());
        stage = recordDuration(durations, "schemasAndDigests", stage);
        if (includeRegressionSummary && report.isValid()) regressionEvidence.appendSummary(definition.getId(), report);
        recordDuration(durations, "regression", stage);
        recordDuration(durations, "total", started);
        LOG.info("Rule analysis definitionId={} revisionId={} valid={} durationMs={}",
                revision.getDefinitionId(), revision.getId(), report.isValid(), durations);
        return new Analysis(report, fields, closure, Sha256Digests.text(revision.getModelJson()));
    }

    /**
     * 对各阶段累计记录毫秒耗时，使用同一次单调时钟读数作为下一阶段起点。
     *
     * @param durations 按阶段名保存耗时的映射
     * @param stage 当前阶段名称
     * @param started 当前阶段的起始纳秒值
     * @return 当前单调时钟纳秒值
     */
    private long recordDuration(Map<String, Long> durations, String stage, long started) {
        long now = System.nanoTime();
        durations.put(stage, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(now - started));
        return now;
    }

    /**
     * 树和流程可能同时保存业务节点与 LogicFlow 画布副本，仅当元素 ID、相对路径和诊断内容一致时移除重复提示。
     *
     * @param issues 需要处理的诊断列表
     * @param modelJson 同时包含业务结构和画布副本的设计内容
     */
    private static void deduplicateCanvasCopies(List<RuleValidationIssue> issues, String modelJson) {
        if (issues.size() < 2 || modelJson == null || modelJson.isBlank()) return;
        Object tree;
        try { tree = com.alibaba.fastjson.JSON.parse(modelJson); }
        catch (RuntimeException invalid) { return; }
        if (!(tree instanceof Map<?,?> root) || !(root.get("logicflow") instanceof Map<?,?> canvas)) return;
        var locations = new java.util.HashSet<List<String>>();
        for (var issue : issues) {
            var key = canvasIssueKey(root, issue, false);
            if (key != null) locations.add(key);
        }
        issues.removeIf(issue -> {
            var key = canvasIssueKey(canvas,issue,true);
            return key != null && locations.contains(key);
        });
    }

    /**
     * 根据节点或连线 ID、元素内路径和错误信息构造可比较的位置键，避免按数组下标误合并。
     *
     * @param tree 当前业务结构或画布副本
     * @param issue 当前校验问题
     * @param copy 是否解析LogicFlow副本路径
     * @return 用于比对同一问题的键，无法定位元素时为空
     */
    private static List<String> canvasIssueKey(Map<?,?> tree, RuleValidationIssue issue, boolean copy) {
        String path = issue.getPath();
        String prefix = copy ? "$.logicflow." : "$.";
        if (path == null || !path.startsWith(prefix)) return null;
        var match = GRAPH_ELEMENT.matcher(path.substring(prefix.length()));
        if (!match.matches() || !(tree.get(match.group(1)) instanceof List<?> items)) return null;
        int index;
        try { index = Integer.parseInt(match.group(2)); } catch (NumberFormatException invalid) { return null; }
        if (index >= items.size() || !(items.get(index) instanceof Map<?,?> element) || element.get("id") == null) return null;
        String tail = match.group(3);
        if (copy && tail.startsWith(".properties.")) tail = tail.substring(".properties".length());
        return List.of(match.group(1), element.get("id").toString(),tail,String.valueOf(issue.getCode()),
                String.valueOf(issue.getResourceType()),String.valueOf(issue.getResourceId()),String.valueOf(issue.getMessage()));
    }

    private static final java.util.regex.Pattern GRAPH_ELEMENT = java.util.regex.Pattern.compile("(nodes|edges)\\[(\\d+)\\](.*)");

    /**
     * 将字段和依赖诊断按严重程度追加到报告，非警告项计入错误。
     *
     * @param report 本次预检报告
     * @param issue 当前校验问题
     */
    private void addIssue(RulePreflightReport report, RuleValidationIssue issue) {
        if ("WARNING".equals(issue.getSeverity())) {
            report.getWarnings().add(issue);
        } else {
            report.getErrors().add(issue);
        }
    }

    /**
     * 对字段契约和属性 Schema 生成摘要。字段表行号、所属定义和写入时间会随重建改变，
     * 故不参与计算。新增字段属性时须确认它是否应影响发布差异判断。
     *
     * @param fields 本次模型解析出的输入、输出及属性约束
     * @return 字段契约的 SHA-256 摘要
     */
    public static String fieldDigest(RuleFieldAnalyzer.ResolvedFields fields) {
        return Sha256Digests.text(CanonicalJson.write(Map.of("inputs", fieldContracts(fields.getInputFields()),
                "outputs", fieldContracts(fields.getOutputFields()), "inputProperties", fields.getInputPropertySchemas(),
                "outputProperties", fields.getOutputPropertySchemas())));
    }

    /**
     * 抽取影响发布差异的字段属性，排除表主键、定义归属和写入时间。
     *
     * @param fields 规则输入或输出字段列表
     * @return 保留原顺序的字段契约集合
     */
    private static List<Map<String, Object>> fieldContracts(List<?> fields) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object field : fields) {
            var bean = new org.springframework.beans.BeanWrapperImpl(field);
            Map<String, Object> contract = new LinkedHashMap<>();
            for (var property : bean.getPropertyDescriptors()) {
                String name = property.getName();
                if (List.of("class", "id", "definitionId", "createTime", "updateTime").contains(name)) continue;
                contract.put(name, bean.getPropertyValue(name));
            }
            result.add(contract);
        }
        return result;
    }

    /**
     * 判断历史契约或强制发布说明是否缺失。
     *
     * @param value 待检查文本
     * @return 文本为空或仅含空白时返回真
     */
    private boolean blank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * 将字段的对象覆盖或规则类型简写转换为独立属性声明，拒绝空白名称及未知格式。
     *
     * @param schemas 分析器提取的字段级属性约束
     * @return 以原字段名为键的 Schema 覆盖映射
     */
    private Map<String, Map<String, Object>> propertySchemas(Map<String, Object> schemas) {
        if (schemas == null || schemas.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : schemas.entrySet()) {
            String fieldName = entry.getKey();
            if (fieldName == null || fieldName.isBlank()) {
                throw new IllegalArgumentException("Schema 覆盖字段名不能为空");
            }
            Object value = entry.getValue();
            if (value instanceof Map<?, ?> map) {
                result.put(fieldName, deepCopySchemaMap(map));
            } else if (value instanceof String type) {
                result.put(fieldName, schemaForRuleType(type));
            } else {
                throw new IllegalArgumentException("Schema 覆盖必须是对象或已知字段类型: " + fieldName);
            }
        }
        return result;
    }

    /**
     * 将类型简写映射为 JSON 类型，保留原始规则类型并补充日期格式。
     *
     * @param ruleType 字段类型简写
     * @return 可直接交给契约生成器的字段属性
     */
    private Map<String, Object> schemaForRuleType(String ruleType) {
        if (ruleType == null || ruleType.isBlank()) {
            throw new IllegalArgumentException("Schema 字段类型不能为空");
        }
        String normalized = ruleType.toUpperCase(java.util.Locale.ROOT);
        Map<String, Object> schema = new LinkedHashMap<>();
        String jsonType = switch (normalized) {
            case "INTEGER", "LONG", "SHORT", "BYTE" -> "integer";
            case "NUMBER", "DOUBLE", "FLOAT", "DECIMAL", "BIGDECIMAL" -> "number";
            case "BOOLEAN", "BOOL" -> "boolean";
            case "ARRAY", "LIST", "SET" -> "array";
            case "OBJECT", "MAP" -> "object";
            case "STRING", "DATE", "DATETIME", "LOCALDATETIME" -> "string";
            default -> throw new IllegalArgumentException("未知的 Schema 字段类型: " + ruleType);
        };
        schema.put("type", jsonType);
        if ("DATE".equals(normalized)) {
            schema.put("format", "date");
        } else if ("DATETIME".equals(normalized) || "LOCALDATETIME".equals(normalized)) {
            schema.put("format", "date-time");
        }
        schema.put("x-rule-type", ruleType);
        return schema;
    }

    /**
     * 校验嵌套对象的键全部为字符串，并递归复制各层值。
     *
     * @param source 原属性声明中的对象
     * @return 可独立修改的属性映射
     */
    private Map<String, Object> deepCopySchemaMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IllegalArgumentException("Schema 覆盖对象键必须是字符串");
            }
            copy.put(key, deepCopySchemaValue(entry.getValue()));
        }
        return copy;
    }

    /**
     * 深拷贝属性约束里的列表和映射，防止预检污染原配置。
     *
     * @param value 待复制的属性节点
     * @return 独立的容器副本或原标量
     */
    private Object deepCopySchemaValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            return deepCopySchemaMap(map);
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(deepCopySchemaValue(item));
            }
            return copy;
        }
        return value;
    }

    /**
     * 在持久化预检或发布前按主键重新读取修订。
     *
     * @param revisionId 规则修订主键
     * @return 数据库中的目标修订
     */
    protected RuleRevision loadRevision(Long revisionId) {
        return revisionMapper.selectById(revisionId);
    }

    /**
     * 取得修订所属规则的类型与项目范围，用作字段和引用解析依据。
     *
     * @param definitionId 规则定义主键
     * @return 当前规则定义
     */
    protected RuleDefinition loadDefinition(Long definitionId) {
        return definitionService.getById(definitionId);
    }

    /**
     * 优先使用已发布或下线的基础修订作比较基线，否则查找当前发布记录所指向的修订。
     *
     * @param current 正在预检的修订
     * @return 用于 Schema 对比的旧修订，首次发布可为空
     */
    protected RuleRevision loadPreviousPublishedRevision(RuleRevision current) {
        if (current.getBaseRevisionId() != null) {
            RuleRevision base = revisionMapper.selectById(current.getBaseRevisionId());
            if (base != null && ("PUBLISHED".equals(base.getState()) || "OFFLINE".equals(base.getState()))) {
                return base;
            }
        }
        RulePublished published = publishedMapper.selectOne(new LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getDefinitionId, current.getDefinitionId())
                .last("LIMIT 1"));
        return published == null || published.getRevisionId() == null
                ? null : revisionMapper.selectById(published.getRevisionId());
    }

    /**
     * 按定义和所属项目检查设计内容中的稳定资源引用。
     *
     * @param definition 规则定义及所属项目字段
     * @param revision 待分析的规则修订
     * @return 包含引用路径和问题原因的完整性报告
     */
    protected RuleReferenceIntegrityService.AuditReport auditReferences(
            RuleDefinition definition, RuleRevision revision) {
        return referenceIntegrityService.audit(definition.getId(), definition.getProjectId(),
                revision.getModelJson());
    }

    /**
     * 在原修订之外进行语法预编译，为后续依赖分析提供本次生成的脚本。
     *
     * @param definition 规则定义及所属项目字段
     * @param revision 待分析的规则修订
     * @return 脚本、编译类型或失败路径与原因
     */
    protected CompileResult compile(RuleDefinition definition, RuleRevision revision) {
        return compileService.compileSyntaxPreview(definition.getId(), revision.getModelJson(), definition.getModelType());
    }

    /**
     * 从本次修订原文提取输入输出，再恢复导入时保留的字段标签。
     *
     * @param definition 规则定义及所属项目字段
     * @param revision 待分析的规则修订
     * @return 预检和制品构建共同使用的字段结果
     */
    protected RuleFieldAnalyzer.ResolvedFields resolveFields(
            RuleDefinition definition, RuleRevision revision) {
        return com.hengshucredit.rule.server.service.ImportedRuleFieldLabels.apply(revision.getImportFieldLabelsJson(),
                ruleFieldAnalyzer.resolveFields(definition.getId(),revision.getModelJson(),definition.getModelType(),definition.getProjectId()));
    }

    /**
     * 用携带最新编译脚本的修订副本和已解析字段收集依赖，避免读取旧工作区引用。
     *
     * @param definition 所属规则定义，实际解析以修订内的定义主键为准
     * @param revision 附有最新脚本的修订副本
     * @param fields 从本次修订解析出的字段及属性约束
     * @return 供计算依赖摘要和校验引用的闭包
     */
    protected RuleDependencyClosureService.DependencyClosure resolveDependencies(
            RuleDefinition definition, RuleRevision revision,
            RuleFieldAnalyzer.ResolvedFields fields) {
        return dependencyClosureService.resolvePreview(revision, fields);
    }

    /**
     * 查询当前工作区的输入字段，审批分析以修订解析结果为准。
     *
     * @param definitionId 规则定义主键
     * @return 数据库当前保存的输入字段列表
     */
    protected List<RuleDefinitionInputField> loadInputFields(Long definitionId) {
        return definitionService.listInputFields(definitionId);
    }

    /**
     * 查询当前工作区的输出字段，审批分析以修订解析结果为准。
     *
     * @param definitionId 规则定义主键
     * @return 数据库当前保存的输出字段列表
     */
    protected List<RuleDefinitionOutputField> loadOutputFields(Long definitionId) {
        return definitionService.listOutputFields(definitionId);
    }
}
