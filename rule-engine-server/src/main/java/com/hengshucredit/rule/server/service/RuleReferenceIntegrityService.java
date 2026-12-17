package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.server.mapper.RuleDefinitionContentMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 规则模型稳定引用审计与人工迁移服务。编码和标签仅供定位，资源关联必须由明确的类型和主键建立。 */
@Service
public class RuleReferenceIntegrityService {

    @Resource
    private RuleDefinitionMapper definitionMapper;

    @Resource
    private RuleDefinitionContentMapper contentMapper;

    @Resource
    private RuleVariableService variableService;

    @Resource
    private RuleFunctionService functionService;

    @Resource
    private com.hengshucredit.rule.server.mapper.RuleExternalApiConfigMapper externalApiMapper;

    @Resource
    private com.hengshucredit.rule.server.mapper.RuleExternalDatasourceMapper externalDatasourceMapper;

    @Resource
    private RuleFieldAnalyzer fieldAnalyzer;

    // 仅复用通过校验的结果。每次均按当前权限读取模型摘要，以及用于判断引用存在性的资源键集合。
    /**
     * 只缓存通过检查的模型身份，项目、目录或内容变化后重新审计。
     *
     * @param projectId 业务所属项目主键，空值表示全局
     * @param catalogDigest 可用引用键集合的摘要
     * @param modelDigest 模型原文摘要
     */
    private record VerifiedModel(Long projectId, String catalogDigest, String modelDigest) {}
    /**
     * 单次工作台扫描中复用同一项目的有效引用及其摘要。
     *
     * @param keys 类型与主键构成的可用目录
     * @param digest 按稳定顺序计算的键集合摘要
     */
    private record Catalog(Map<String, String> keys, String digest) {}
    private final Cache<Long, VerifiedModel> verifiedModels = Caffeine.newBuilder().maximumSize(8192).build();

    /**
     * 读取指定规则当前保存的设计内容，按所属项目检查引用。
     *
     * @param definitionId 规则定义主键
     * @return 该规则的完整性报告
     */
    public AuditReport scan(Long definitionId) {
        RuleDefinition definition = definitionMapper.selectById(definitionId);
        if (definition == null) {
            throw new IllegalArgumentException("规则定义不存在，definitionId=" + definitionId);
        }
        RuleDefinitionContent content = contentMapper.selectOne(
                new LambdaQueryWrapper<RuleDefinitionContent>()
                        .eq(RuleDefinitionContent::getDefinitionId, definitionId));
        return audit(definitionId, definition.getProjectId(),
                content == null ? null : content.getModelJson());
    }

    /**
     * 逐条检查现有规则，仅保留包含问题的报告。
     *
     * @return 需要人工核对的规则审计列表
     */
    public List<AuditReport> scanAll() {
        List<RuleDefinition> definitions = definitionMapper.selectList(null);
        if (definitions == null || definitions.isEmpty()) return Collections.emptyList();
        List<AuditReport> reports = new ArrayList<>();
        for (RuleDefinition definition : definitions) {
            AuditReport report = scan(definition.getId());
            if (!report.isValid()) reports.add(report);
        }
        return reports;
    }

    /**
     * 为当前项目构建可用资源目录，再审计传入的模型原文。
     *
     * @param definitionId 规则定义主键
     * @param projectId 业务所属项目主键，空值表示全局
     * @param modelJson 规则设计内容JSON
     * @return 本次模型的引用问题及有效性
     */
    public AuditReport audit(Long definitionId, Long projectId, String modelJson) {
        Map<String, String> validRefs = referenceCatalog(projectId);
        return auditWithCatalog(definitionId, modelJson, validRefs);
    }

    /**
     * 按项目复用引用目录，分批校验缓存中的模型摘要，只重新读取和检查未命中的模型正文。
     *
     * @param definitions 工作台本轮可见的规则定义
     * @return 与输入定义顺序对应的逐规则报告
     */
    public List<AuditReport> scanDefinitions(List<RuleDefinition> definitions) {
        if (definitions == null || definitions.isEmpty()) return Collections.emptyList();
        Map<Long, Catalog> catalogs = new LinkedHashMap<>();
        Map<Long, VerifiedModel> candidates = new LinkedHashMap<>();
        for (RuleDefinition rule : definitions) {
            Catalog catalog = catalogs.computeIfAbsent(rule.getProjectId(), project -> {
                Map<String, String> keys = referenceCatalog(project);
                // 键由平台引用类型和整数 ID 构成；校验只依赖 containsKey，不依赖展示名称。
                return new Catalog(keys, Sha256Digests.text(String.join("\n", new java.util.TreeSet<>(keys.keySet()))));
            });
            VerifiedModel prior = verifiedModels.getIfPresent(rule.getId());
            if (prior != null && java.util.Objects.equals(rule.getProjectId(), prior.projectId())
                    && catalog.digest().equals(prior.catalogDigest())) candidates.put(rule.getId(), prior);
        }
        Set<Long> verified = new LinkedHashSet<>();
        List<Long> ids = new ArrayList<>(candidates.keySet());
        for (int start = 0; start < ids.size(); start += 500) {
            for (var current : contentMapper.modelDigests(ids.subList(start, Math.min(start + 500, ids.size())))) {
                if (candidates.get(current.definitionId()).modelDigest().equals(current.digest())) verified.add(current.definitionId());
            }
        }
        List<Long> missing = definitions.stream().map(RuleDefinition::getId).filter(id -> !verified.contains(id)).toList();
        Map<Long, String> models = new LinkedHashMap<>();
        for (int start = 0; start < missing.size(); start += 500) {
            List<RuleDefinitionContent> contents = contentMapper.selectList(new QueryWrapper<RuleDefinitionContent>()
                    .select("definition_id", "model_json")
                    .in("definition_id", missing.subList(start, Math.min(start + 500, missing.size()))));
            contents.forEach(content -> models.put(content.getDefinitionId(), content.getModelJson()));
        }
        List<AuditReport> reports = new ArrayList<>();
        for (RuleDefinition definition : definitions) {
            Long id = definition.getId();
            if (verified.contains(id)) {
                reports.add(new AuditReport(id, List.of()));
                continue;
            }
            Catalog catalog = catalogs.get(definition.getProjectId());
            String model = models.get(id);
            AuditReport report = auditWithCatalog(id, model, catalog.keys());
            reports.add(report);
            if (report.isValid()) verifiedModels.put(id, new VerifiedModel(definition.getProjectId(), catalog.digest(), Sha256Digests.text(model)));
        }
        return reports;
    }

    /**
     * 汇集项目字段、函数和可访问的外数接口等主键，供多处引用共同校验。
     *
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 稳定引用键到展示信息的查找表
     */
    private Map<String, String> referenceCatalog(Long projectId) {
        Map<String, String> catalog = new LinkedHashMap<>(variableService.buildRefScriptNameMap(projectId));
        if (functionService != null) {
            functionService.buildFunctionCodeMap(projectId).forEach((id, code) -> catalog.put("FUNCTION:" + id, code));
        }
        if (externalApiMapper != null && externalDatasourceMapper != null) {
            var sources = new LambdaQueryWrapper<RuleExternalDatasource>()
                    .select(RuleExternalDatasource::getId,
                            RuleExternalDatasource::getScope,
                            RuleExternalDatasource::getProjectId,
                            RuleExternalDatasource::getStatus)
                    .eq(RuleExternalDatasource::getStatus, 1)
                    .and(scope -> scope.eq(RuleExternalDatasource::getScope, "GLOBAL")
                            .or(projectId != null).eq(projectId != null,
                                    RuleExternalDatasource::getProjectId, projectId));
            List<Long> ids = externalDatasourceMapper.selectList(sources).stream()
                    .filter(source -> Integer.valueOf(1).equals(source.getStatus()) && ("GLOBAL".equals(source.getScope())
                            || projectId != null && projectId.equals(source.getProjectId())))
                    .map(RuleExternalDatasource::getId).distinct().toList();
            Set<Long> available = new LinkedHashSet<>(ids);
            for (int offset = 0; offset < ids.size(); offset += 500) {
                var query = new LambdaQueryWrapper<RuleExternalApiConfig>()
                        .select(RuleExternalApiConfig::getId,
                                RuleExternalApiConfig::getDatasourceId,
                                RuleExternalApiConfig::getStatus,
                                RuleExternalApiConfig::getApiCode)
                        .eq(RuleExternalApiConfig::getStatus, 1)
                        .in(RuleExternalApiConfig::getDatasourceId,
                                ids.subList(offset, Math.min(offset + 500, ids.size())));
                for (var api : externalApiMapper.selectList(query)) {
                    if (Integer.valueOf(1).equals(api.getStatus()) && available.contains(api.getDatasourceId()))
                        catalog.put("EXTERNAL_API:" + api.getId(), api.getApiCode() == null ? String.valueOf(api.getId()) : api.getApiCode());
                }
            }
        }
        return catalog;
    }

    /**
     * 解析原文并递归检查各类引用，内容为空或 JSON 损坏时生成诊断。
     *
     * @param definitionId 规则定义主键
     * @param modelJson 规则设计内容JSON
     * @param validRefs 按资源类型和稳定主键索引的可用引用
     * @return 与定义主键关联的审计结果
     */
    private AuditReport auditWithCatalog(Long definitionId, String modelJson, Map<String, String> validRefs) {
        List<ReferenceIssue> issues = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (modelJson == null || modelJson.trim().isEmpty()) {
            addIssue(issues, seen, definitionId, "$", null, null, null,
                    null, null, "EMPTY_MODEL", "规则模型内容为空");
            return new AuditReport(definitionId, issues);
        }
        Object root;
        try {
            root = JSON.parse(modelJson);
        } catch (RuntimeException e) {
            addIssue(issues, seen, definitionId, "$", null, null, null,
                    null, null, "INVALID_JSON", "规则模型 JSON 无法解析");
            return new AuditReport(definitionId, issues);
        }
        inspect(root, "$", definitionId, validRefs, issues, seen);
        return new AuditReport(definitionId, issues);
    }

    /**
     * 在编译或发布前强制检查引用，失败时报告问题数和首项具体原因。
     *
     * @param definitionId 规则定义主键
     * @param projectId 业务所属项目主键，空值表示全局
     * @param modelJson 规则设计内容JSON
     */
    public void assertValid(Long definitionId, Long projectId, String modelJson) {
        AuditReport report = audit(definitionId, projectId, modelJson);
        if (!report.isValid()) {
            ReferenceIssue first = report.getIssues().get(0);
            throw new IllegalArgumentException("规则引用完整性校验失败，共 " + report.getIssueCount()
                    + " 项；首项 " + first.getPath() + "：" + first.getMessage());
        }
    }

    /**
     * 按人工选择的路径补入稳定引用，重置编译状态、推进设计版本、重建字段并返回复查结果。
     *
     * @param request 明确指定规则及修补条目的迁移申请
     * @return 实际应用的修补数和剩余引用问题
     */
    @Transactional
    public MigrationResult migrate(MigrationRequest request) {
        if (request == null || request.getDefinitionId() == null) {
            throw new IllegalArgumentException("definitionId 不能为空");
        }
        RuleDefinition definition = definitionMapper.selectById(request.getDefinitionId());
        if (definition == null) throw new IllegalArgumentException("规则定义不存在");
        RuleDefinitionContent content = contentMapper.selectOne(
                new LambdaQueryWrapper<RuleDefinitionContent>()
                        .eq(RuleDefinitionContent::getDefinitionId, request.getDefinitionId()));
        if (content == null || content.getModelJson() == null) {
            throw new IllegalArgumentException("规则内容不存在");
        }
        Object root = JSON.parse(content.getModelJson());
        int applied = 0;
        for (MigrationPatch patch : request.getPatches() == null
                ? Collections.<MigrationPatch>emptyList() : request.getPatches()) {
            if (applyPatch(root, patch)) applied++;
        }
        String migratedJson = JSON.toJSONString(root);
        AuditReport report = audit(definition.getId(), definition.getProjectId(), migratedJson);
        content.setModelJson(migratedJson);
        content.setCompileStatus(0);
        contentMapper.updateById(content);
        definition.setCurrentVersion((definition.getCurrentVersion() == null ? 0 : definition.getCurrentVersion()) + 1);
        definitionMapper.updateById(definition);
        fieldAnalyzer.analyzeAndPersist(definition.getId(), migratedJson,
                definition.getModelType(), definition.getProjectId());
        return new MigrationResult(applied, report);
    }

    /**
     * 仅对信息齐全且能定位到对象的修补项写入主键和类型，并按需要标记已解析。
     *
     * @param root 可写的模型根对象
     * @param patch 用户提交的单项修补内容
     * @return 本次是否成功修改指定节点
     */
    private boolean applyPatch(Object root, MigrationPatch patch) {
        if (patch == null || patch.getRefId() == null || blank(patch.getRefType())
                || blank(patch.getPath()) || blank(patch.getIdField()) || blank(patch.getRefTypeField())) {
            return false;
        }
        Object node = resolvePath(root, patch.getPath());
        if (!(node instanceof JSONObject)) return false;
        JSONObject object = (JSONObject) node;
        object.put(patch.getIdField(), patch.getRefId());
        object.put(patch.getRefTypeField(), patch.getRefType().trim().toUpperCase());
        if ("refId".equals(patch.getIdField())) object.put("resolved", true);
        return true;
    }

    /**
     * 按属性名及数组下标逐段定位待处理对象，路径不合法时停止查找。
     *
     * @param root 已解析的模型根对象
     * @param path 引用节点在模型JSON中的路径
     * @return 路径对应的节点，无法定位时为空
     */
    private Object resolvePath(Object root, String path) {
        if ("$".equals(path)) return root;
        if (path == null || !path.startsWith("$")) return null;
        Object current = root;
        int index = 1;
        while (index < path.length()) {
            if (path.charAt(index) == '.') {
                int nextDot = path.indexOf('.', index + 1);
                int nextArray = path.indexOf('[', index + 1);
                int end = minPositive(nextDot, nextArray, path.length());
                if (!(current instanceof JSONObject)) return null;
                current = ((JSONObject) current).get(path.substring(index + 1, end));
                index = end;
            } else if (path.charAt(index) == '[') {
                int end = path.indexOf(']', index + 1);
                if (end < 0 || !(current instanceof JSONArray)) return null;
                int arrayIndex;
                try {
                    arrayIndex = Integer.parseInt(path.substring(index + 1, end));
                } catch (NumberFormatException e) {
                    return null;
                }
                JSONArray array = (JSONArray) current;
                if (arrayIndex < 0 || arrayIndex >= array.size()) return null;
                current = array.get(arrayIndex);
                index = end + 1;
            } else {
                return null;
            }
        }
        return current;
    }

    /**
     * 从候选分隔位置中选择下一个路径边界，忽略未找到的负下标。
     *
     * @param first 点号位置
     * @param second 数组下标起始位置
     * @param fallback 路径末尾位置
     * @return 最靠前的有效下标或默认终点
     */
    private int minPositive(int first, int second, int fallback) {
        int result = fallback;
        if (first >= 0) result = Math.min(result, first);
        if (second >= 0) result = Math.min(result, second);
        return result;
    }

    /**
     * 在对象和数组间递归检查结构化引用，对同一位置重复发现的问题只记录一次。
     *
     * @param node 当前模型节点
     * @param path 引用节点在模型JSON中的路径
     * @param definitionId 规则定义主键
     * @param validRefs 按资源类型和稳定主键索引的可用引用
     * @param issues 当前规则累计的引用问题
     * @param seen 已报告问题的去重键集合
     */
    private void inspect(Object node, String path, Long definitionId, Map<String, String> validRefs,
                         List<ReferenceIssue> issues, Set<String> seen) {
        if (node instanceof JSONObject) {
            JSONObject object = (JSONObject) node;
            String kind = object.getString("kind");
            if ("LITERAL".equals(kind)) return; // 字面对象中的业务字段不是配置引用。
            if (("PATH".equals(kind) || "REFERENCE".equals(kind))
                    && !blank(firstText(object.getString("code"), object.getString("value")))) {
                checkPair(object, path, definitionId, "refId", "refType",
                        firstText(object.getString("code"), object.getString("value")),
                        validRefs, issues, seen);
            }
            boolean operandVariable = object.getJSONObject("operand") != null
                    && (path.endsWith(".rowVar") || path.endsWith(".colVar") || path.endsWith(".resultVar")
                    || path.endsWith(".levelVar") || path.matches(".*\\.(rowDimensions|colDimensions|dimensions)\\[\\d+\\]"));
            if (!operandVariable && object.getJSONObject("leftOperand") == null && !blank(object.getString("varCode"))) {
                checkPair(object, path, definitionId, "_varId", "_refType", object.getString("varCode"),
                        validRefs, issues, seen);
            }
            if (!blank(object.getString("refCode"))) {
                checkPair(object, path, definitionId, "varId", "refType", object.getString("refCode"),
                        validRefs, issues, seen);
            }
            checkNamedField(object, path, definitionId, "leftVar", "leftVarId", "leftRefType",
                    validRefs, issues, seen);
            checkNamedField(object, path, definitionId, "rightVar", "rightVarId", "rightRefType",
                    validRefs, issues, seen);
            if (!isGraphEdge(object)) {
                checkNamedField(object, path, definitionId, "target", "_targetVarId", "_targetRefType",
                        validRefs, issues, seen);
            }
            if (object.getJSONObject("leftOperand") == null) {
                // 评分卡旧模型采用 _varId/_refType；有 Operand 时只审计实际参与编译的引用。
                boolean scorecardItem = path.matches(".*\\.scoreItems\\[\\d+\\]");
                checkNamedField(object, path, definitionId, "condVar",
                        scorecardItem ? "_varId" : "_condVarId",
                        scorecardItem ? "_refType" : "_condVarRefType", validRefs, issues, seen);
            }
            checkNamedField(object, path, definitionId, "matchVar", "_matchVarId", "_matchVarRefType",
                    validRefs, issues, seen);
            checkNamedField(object, path, definitionId, "checkVar", "_checkVarId", "_checkVarRefType",
                    validRefs, issues, seen);
            for (Map.Entry<String, Object> entry : object.entrySet()) {
                inspect(entry.getValue(), path + "." + entry.getKey(), definitionId,
                        validRefs, issues, seen);
            }
        } else if (node instanceof JSONArray) {
            JSONArray array = (JSONArray) node;
            for (int i = 0; i < array.size(); i++) {
                inspect(array.get(i), path + "[" + i + "]", definitionId, validRefs, issues, seen);
            }
        }
    }

    /**
     * 存在展示字段时检查与之配对的主键和引用类型，跳过未使用的可选配置。
     *
     * @param object 包含引用属性的设计节点
     * @param path 引用节点在模型JSON中的路径
     * @param definitionId 规则定义主键
     * @param codeField 用于判断是否填写的展示属性名
     * @param idField 保存资源主键的属性名
     * @param typeField 保存引用类型的属性名
     * @param validRefs 按资源类型和稳定主键索引的可用引用
     * @param issues 当前规则累计的引用问题
     * @param seen 已报告问题的去重键集合
     */
    private void checkNamedField(JSONObject object, String path, Long definitionId,
                                 String codeField, String idField, String typeField,
                                 Map<String, String> validRefs, List<ReferenceIssue> issues, Set<String> seen) {
        String code = object.getString(codeField);
        if (blank(code)) return;
        checkPair(object, path, definitionId, idField, typeField, code, validRefs, issues, seen);
    }

    /**
     * 识别画布连线，避免把连线起止信息误判为业务字段引用。
     *
     * @param object 包含引用属性的设计节点
     * @return 是否同时包含连接来源和目标属性
     */
    private boolean isGraphEdge(JSONObject object) {
        return object.containsKey("source") && object.containsKey("target");
    }

    /**
     * 先检查类型与主键是否齐全，再核对其稳定组合是否仍在当前可用目录中。
     *
     * @param object 包含引用属性的设计节点
     * @param path 引用节点在模型JSON中的路径
     * @param definitionId 规则定义主键
     * @param idField 保存资源主键的属性名
     * @param typeField 保存引用类型的属性名
     * @param code 仅供定位的展示编码
     * @param validRefs 按资源类型和稳定主键索引的可用引用
     * @param issues 当前规则累计的引用问题
     * @param seen 已报告问题的去重键集合
     */
    private void checkPair(JSONObject object, String path, Long definitionId,
                           String idField, String typeField, String code,
                           Map<String, String> validRefs, List<ReferenceIssue> issues, Set<String> seen) {
        Long refId = object.getLong(idField);
        String refType = object.getString(typeField);
        if (refId == null || blank(refType)) {
            addIssue(issues, seen, definitionId, path, code, refId, refType,
                    idField, typeField, "MISSING_CONTRACT", "引用缺少 ID 或 ref_type，禁止通过 code/label 关联");
            return;
        }
        String key = refType.trim().toUpperCase() + ":" + refId;
        if (!validRefs.containsKey(key)) {
            addIssue(issues, seen, definitionId, path, code, refId, refType,
                    idField, typeField, "DANGLING_REFERENCE", "引用不存在或已停用：" + key);
        }
    }

    /**
     * 对引用问题去重，保存可供人工修复的 JSON 位置、实际引用及对应的字段名。
     *
     * @param issues 当前规则累计的引用问题
     * @param seen 已报告问题的去重键集合
     * @param definitionId 规则定义主键
     * @param path 引用节点在模型JSON中的路径
     * @param code 仅供定位的展示编码
     * @param refId 资源稳定主键
     * @param refType 主键所属的资源类型
     * @param idField 保存资源主键的属性名
     * @param refTypeField 保存引用类型的属性名
     * @param reason 缺失契约或悬空引用等问题编码
     * @param message 面向调用方的问题说明
     */
    private void addIssue(List<ReferenceIssue> issues, Set<String> seen, Long definitionId,
                          String path, String code, Long refId, String refType,
                          String idField, String refTypeField, String reason, String message) {
        String signature = path + "|" + idField + "|" + refTypeField + "|" + reason;
        if (!seen.add(signature)) return;
        issues.add(new ReferenceIssue(definitionId, path, code, refId, refType,
                idField, refTypeField, reason, message));
    }

    /**
     * 为问题定位选择可读的展示文本。
     *
     * @param first 首选展示文字
     * @param second 后备文字
     * @return 优先文本非空时返回原文，否则返回备用文本
     */
    private String firstText(String first, String second) {
        return blank(first) ? second : first;
    }

    /**
     * 在检查可选展示字段和修补参数时识别空白值。
     *
     * @param value 待检查的文本
     * @return 文本是否缺失或只包含空白
     */
    private boolean blank(String value) {
        return value == null || value.trim().isEmpty();
    }

    /** 记录一条规则的引用审计结论，调用方可据此决定是否允许发布或需要迁移。 */
    public static class AuditReport {
        private final Long definitionId;
        private final List<ReferenceIssue> issues;

        /**
         * 绑定规则主键与本次发现的问题，未提供问题集合时使用空列表。
         *
         * @param definitionId 规则定义主键
         * @param issues 当前规则累计的引用问题
         */
        public AuditReport(Long definitionId, List<ReferenceIssue> issues) {
            this.definitionId = definitionId;
            this.issues = issues == null ? Collections.<ReferenceIssue>emptyList() : issues;
        }

        /**
         * 在批量扫描结果中定位所属规则。
         *
         * @return 被审计的规则定义主键
         */
        public Long getDefinitionId() { return definitionId; }
        /**
         * 判断当前设计是否还需要修复资源引用。
         *
         * @return 没有任何审计问题时为真
         */
        public boolean isValid() { return issues.isEmpty(); }
        /**
         * 在工作台汇总异常引用规模。
         *
         * @return 本条规则的问题总数
         */
        public int getIssueCount() { return issues.size(); }
        /**
         * 读取可定位到字段或动作的全部诊断。
         *
         * @return 本次发现的引用问题
         */
        public List<ReferenceIssue> getIssues() { return issues; }
    }

    /** 标识设计内容中一个缺失或失效的稳定引用，保存位置和属性名供用户重新选择。 */
    public static class ReferenceIssue {
        private final Long definitionId;
        private final String path;
        private final String displayCode;
        private final Long refId;
        private final String refType;
        private final String idField;
        private final String refTypeField;
        private final String reason;
        private final String message;

        /**
         * 将归属规则、节点位置、现有类型与资源主键一并固定到诊断中。
         *
         * @param definitionId 规则定义主键
         * @param path 引用节点在模型JSON中的路径
         * @param displayCode 便于用户定位的展示文字
         * @param refId 资源稳定主键
         * @param refType 主键所属的资源类型
         * @param idField 保存资源主键的属性名
         * @param refTypeField 保存引用类型的属性名
         * @param reason 缺失契约或悬空引用等问题编码
         * @param message 面向调用方的问题说明
         */
        public ReferenceIssue(Long definitionId, String path, String displayCode, Long refId,
                              String refType, String idField, String refTypeField,
                              String reason, String message) {
            this.definitionId = definitionId;
            this.path = path;
            this.displayCode = displayCode;
            this.refId = refId;
            this.refType = refType;
            this.idField = idField;
            this.refTypeField = refTypeField;
            this.reason = reason;
            this.message = message;
        }

        /**
         * 跳转到问题所属规则时取用。
         *
         * @return 规则定义主键
         */
        public Long getDefinitionId() { return definitionId; }
        /**
         * 在画布或源码中定位需要核对的节点。
         *
         * @return 问题对应的 JSON 路径
         */
        public String getPath() { return path; }
        /**
         * 供人工核对原设计中看到的字段，不能据此重新绑定。
         *
         * @return 原有展示编码
         */
        public String getDisplayCode() { return displayCode; }
        /**
         * 展示待核验的稳定资源编号。
         *
         * @return 原引用主键，缺失时为空
         */
        public Long getRefId() { return refId; }
        /**
         * 解释原始主键指向哪类业务资源。
         *
         * @return 原始引用类型
         */
        public String getRefType() { return refType; }
        /**
         * 准备修补请求时确定主键写入位置。
         *
         * @return 主键字段名
         */
        public String getIdField() { return idField; }
        /**
         * 定位与主键配对的资源类型属性。
         *
         * @return 类型字段名
         */
        public String getRefTypeField() { return refTypeField; }
        /**
         * 对缺失契约和引用失效等问题分类。
         *
         * @return 机器可识别的原因编码
         */
        public String getReason() { return reason; }
        /**
         * 向编辑人员说明无法通过审计的原因。
         *
         * @return 当前问题的诊断文本
         */
        public String getMessage() { return message; }
    }

    /** 对一条规则提交人工确认的稳定引用修补列表。 */
    public static class MigrationRequest {
        private Long definitionId;
        private List<MigrationPatch> patches;
        /**
         * 进入迁移时定位目标定义。
         *
         * @return 待修补的规则主键
         */
        public Long getDefinitionId() { return definitionId; }
        /**
         * 指定所有修补项共同所属的规则。
         *
         * @param definitionId 规则定义主键
         */
        public void setDefinitionId(Long definitionId) { this.definitionId = definitionId; }
        /**
         * 按用户提交顺序逐项处理节点。
         *
         * @return 本次请求中的修补列表
         */
        public List<MigrationPatch> getPatches() { return patches; }
        /**
         * 绑定已由用户确认的修补项。
         *
         * @param patches 要应用到当前规则的路径和引用集合
         */
        public void setPatches(List<MigrationPatch> patches) { this.patches = patches; }
    }

    /** 描述一个待修补的节点和需要同时写入的主键、类型，禁止用显示名称推断目标。 */
    public static class MigrationPatch {
        private String path;
        private String idField;
        private String refTypeField;
        private Long refId;
        private String refType;
        /**
         * 获取修补所针对的具体对象。
         *
         * @return 目标节点的 JSON 路径
         */
        public String getPath() { return path; }
        /**
         * 指定需要写入引用的对象位置。
         *
         * @param path 引用节点在模型JSON中的路径
         */
        public void setPath(String path) { this.path = path; }
        /**
         * 获取被选中主键应写入的属性。
         *
         * @return 目标主键字段名
         */
        public String getIdField() { return idField; }
        /**
         * 记录目标对象中保存主键的属性。
         *
         * @param idField 保存资源主键的属性名
         */
        public void setIdField(String idField) { this.idField = idField; }
        /**
         * 获取引用类型应写入的属性。
         *
         * @return 目标类型字段名
         */
        public String getRefTypeField() { return refTypeField; }
        /**
         * 指定目标对象的资源类型属性。
         *
         * @param refTypeField 保存引用类型的属性名
         */
        public void setRefTypeField(String refTypeField) { this.refTypeField = refTypeField; }
        /**
         * 获取用户重新选择后的稳定身份。
         *
         * @return 目标资源主键
         */
        public Long getRefId() { return refId; }
        /**
         * 保存用户选定的资源主键，与引用类型配套使用。
         *
         * @param refId 资源稳定主键
         */
        public void setRefId(Long refId) { this.refId = refId; }
        /**
         * 确定目标主键应在哪一类资源中解释。
         *
         * @return 用户选定的资源类型
         */
        public String getRefType() { return refType; }
        /**
         * 保存人工确认的引用类型，供迁移时与主键一并写入。
         *
         * @param refType 主键所属的资源类型
         */
        public void setRefType(String refType) { this.refType = refType; }
    }

    /** 记录人工迁移实际生效的条目数及变更模型再次审计的结论。 */
    public static class MigrationResult {
        private final int appliedCount;
        private final AuditReport audit;
        /**
         * 保存修补数量与复查报告，调用方据此识别仍需处理的条目。
         *
         * @param appliedCount 成功写入的修补项数量
         * @param audit 修改后模型的审计结果
         */
        public MigrationResult(int appliedCount, AuditReport audit) {
            this.appliedCount = appliedCount;
            this.audit = audit;
        }
        /**
         * 统计路径和参数均有效且已执行的修补项。
         *
         * @return 实际应用数量
         */
        public int getAppliedCount() { return appliedCount; }
        /**
         * 复核迁移后是否仍有未解决的引用。
         *
         * @return 更新后的引用审计报告
         */
        public AuditReport getAudit() { return audit; }
    }
}
