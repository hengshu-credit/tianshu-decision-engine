package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.core.script.QLScriptAnalysis;
import com.hengshucredit.rule.core.script.QLScriptAnalyzer;
import com.hengshucredit.rule.model.dto.RuleDraftSaveRequest;
import com.hengshucredit.rule.model.dto.RuleDraftSaveResponse;
import com.hengshucredit.rule.model.dto.RuleRevisionRepairRequest;
import com.hengshucredit.rule.model.dto.RuleValidationIssue;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import com.hengshucredit.rule.model.entity.RuleLifecycleEvent;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.common.RuleGovernanceException;
import com.hengshucredit.rule.server.mapper.RuleDefinitionContentMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionInputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionOutputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleLifecycleEventMapper;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** 为 QL 脚本从同一规则的冻结历史恢复稳定引用。先预览，执行时加锁重新核验摘要，只修改草稿并保存生命周期事件。 */
@Service
public class RuleRevisionRepairService {
    private static final Set<String> FROZEN_STATES =
            Set.of("REVIEW", "APPROVED", "PUBLISHED", "OFFLINE");

    @Resource
    private RuleDefinitionMapper definitionMapper;
    @Resource
    private RuleDefinitionContentMapper contentMapper;
    @Resource
    private RuleRevisionMapper revisionMapper;
    @Resource
    private RuleDefinitionInputFieldMapper inputFieldMapper;
    @Resource
    private RuleDefinitionOutputFieldMapper outputFieldMapper;
    @Resource
    private RuleLifecycleEventMapper eventMapper;
    @Resource
    private QLScriptFieldResolver fieldResolver;
    @Resource
    private RuleLifecycleService lifecycleService;
    @Resource
    private RuleDraftService draftService;
    @Resource
    private ConsoleOperatorResolver operatorResolver;

    private final QLScriptAnalyzer scriptAnalyzer =
            new QLScriptAnalyzer();

    /**
     * 只读分析当前工作区与历史引用，供用户确认可恢复项和阻断原因。
     *
     * @param definitionId 规则定义主键
     * @return 本次修复的候选、诊断及预览摘要
     */
    public RepairPreview preview(Long definitionId) {
        return buildPlan(definitionId).preview;
    }

    /**
     * 锁定规则后重新核对预览摘要，缺少唯一绑定时阻止写入。保存后复核诊断并登记事件，失败回滚。
     *
     * @param definitionId 规则定义主键
     * @param request 含最新预览摘要的修复请求
     * @return 已补齐引用的规则草稿
     */
    @Transactional
    public RuleRevision repair(
            Long definitionId, RuleRevisionRepairRequest request) {
        if (request == null
                || trimToNull(request.getPreviewDigest()) == null) {
            throw governance(400, "REPAIR_REQUEST_INVALID",
                    "previewDigest 为必填项",
                    Collections.singletonList(RuleValidationIssue.error(
                            "REPAIR_REQUEST_INVALID", "$",
                            "修复请求不完整")));
        }
        RuleDefinition lockedDefinition =
                lockDefinition(definitionId);
        RepairPlan plan = buildPlan(
                definitionId, lockedDefinition);
        RepairPreview preview = plan.preview;
        if (!Objects.equals(request.getSourceRevisionId(),
                preview.getSourceRevisionId())
                || !request.getPreviewDigest().equals(
                preview.getPreviewDigest())) {
            throw new RepairPreviewChangedException(
                    "修复预览已变化，请重新预览后执行");
        }
        List<RuleValidationIssue> blockingIssues =
                preview.getIssues().stream()
                        .filter(this::isRepairBlocking)
                        .collect(Collectors.toList());
        if (!preview.getUnresolvedInputs().isEmpty()) {
            for (String input : preview.getUnresolvedInputs()) {
                if (blockingIssues.stream().noneMatch(issue ->
                        "SCRIPT_INPUT_REF_MISSING".equals(
                                issue.getCode())
                                && Objects.equals(input,
                                issue.getDetails().get(
                                        "fieldPath")))) {
                    blockingIssues.add(missingInputIssue(input,
                            preview.getSourceRevisionId()));
                }
            }
        }
        if (!blockingIssues.isEmpty()) {
            String blockingCode =
                    preview.getUnresolvedInputs().isEmpty()
                            ? blockingIssues.get(0).getCode()
                            : "SCRIPT_INPUT_REF_MISSING";
            throw governance(422,
                    blockingCode,
                    "历史稳定 ID 无法覆盖全部脚本输入",
                    blockingIssues);
        }

        RuleRevision draft = plan.draftSnapshot;
        if (draft == null) {
            draft = createDraft(definitionId,
                    preview.getSourceRevisionId());
        }
        RuleDraftSaveRequest saveRequest =
                new RuleDraftSaveRequest();
        saveRequest.setDefinitionId(definitionId);
        saveRequest.setRevisionId(draft.getId());
        saveRequest.setLockVersion(
                draft.getLockVersion() == null
                        ? 0 : draft.getLockVersion());
        saveRequest.setModelJson(plan.repairedModelJson);
        saveRequest.setUpdateOpenApiConfig(false);
        RuleDraftSaveResponse saved = saveDraft(saveRequest);
        List<RuleValidationIssue> saveIssues =
                saved == null || saved.getIssues() == null
                        ? Collections.emptyList()
                        : saved.getIssues();
        List<RuleValidationIssue> unresolvedAfterSave =
                saveIssues.stream()
                        .filter(issue ->
                                "SCRIPT_INPUT_REF_MISSING".equals(
                                        issue.getCode()))
                        .collect(Collectors.toList());
        if (!unresolvedAfterSave.isEmpty()) {
            throw governance(422,
                    "SCRIPT_INPUT_REF_MISSING",
                    "修复后仍有脚本输入缺少稳定 ID",
                    unresolvedAfterSave);
        }
        RuleRevision repaired = saved == null
                ? null : saved.getRevision();
        if (repaired == null) {
            throw new IllegalStateException(
                    "规则草稿修复保存未返回修订");
        }
        insertRepairEvent(repairEvent(
                repaired, preview, plan.recoveredReferences));
        return repaired;
    }

    /**
     * 先读取目标定义再构造只读计划，供预览使用。
     *
     * @param definitionId 规则定义主键
     * @return 包含候选与预期草稿状态的修复计划
     */
    private RepairPlan buildPlan(Long definitionId) {
        return buildPlan(definitionId,
                loadDefinition(definitionId));
    }

    /**
     * 对照当前脚本和历史稳定绑定，排除无效、冲突或无权限的资源，并检查工作区字段投影是否漂移。
     *
     * @param definitionId 规则定义主键
     * @param definition 规则定义及其项目归属
     * @return 可以在同一上下文中复核和执行的计划
     */
    private RepairPlan buildPlan(
            Long definitionId, RuleDefinition definition) {
        if (definition == null) {
            throw new IllegalArgumentException("规则定义不存在");
        }
        if (!"SCRIPT".equalsIgnoreCase(
                trimToNull(definition.getModelType()))) {
            throw new IllegalArgumentException(
                    "仅 QL 脚本规则支持历史引用修复");
        }
        RuleDefinitionContent content =
                loadContent(definitionId);
        String currentModelJson = content == null
                ? null : trimToNull(content.getModelJson());
        if (currentModelJson == null) {
            throw new IllegalArgumentException(
                    "规则当前脚本内容不存在");
        }
        JSONObject currentModel;
        try {
            currentModel = JSON.parseObject(currentModelJson);
        } catch (RuntimeException error) {
            throw new IllegalArgumentException(
                    "规则当前脚本模型不是有效 JSON", error);
        }
        if (currentModel == null) {
            throw new IllegalArgumentException(
                    "规则当前脚本模型不能为空");
        }

        QLScriptAnalysis analysis = scriptAnalyzer.analyze(
                currentModel.getString("script"));
        List<RuleValidationIssue> issues =
                analysisIssues(analysis);
        List<RuleRevision> revisions =
                safeRevisions(loadRevisions(definitionId));
        if (revisions.stream().filter(Objects::nonNull)
                .filter(revision -> definitionId.equals(revision.getDefinitionId())
                        && "DRAFT".equals(revision.getState()))
                .limit(2).count() > 1) {
            throw governance(409, "DRAFT_ID_REQUIRED",
                    "存在多份草稿，历史修复无法自动选择目标，请打开指定草稿处理",
                    Collections.singletonList(RuleValidationIssue.error(
                            "DRAFT_ID_REQUIRED", "$",
                            "多草稿规则不能通过规则级历史修复入口隐式覆盖")));
        }
        Map<String, CandidateReference> historicalCandidates =
                new LinkedHashMap<>();
        for (RuleRevision revision : revisions) {
            if (revision == null || revision.getId() == null
                    || !definitionId.equals(
                    revision.getDefinitionId())
                    || !FROZEN_STATES.contains(
                    normalize(revision.getState()))) {
                continue;
            }
            JSONObject historicalModel =
                    parseHistoricalModel(revision, issues);
            if (historicalModel == null) {
                continue;
            }
            Map<String, CandidateReference> revisionCandidates =
                    readCandidates(historicalModel.getJSONArray(
                                    "scriptVarRefs"),
                            definition.getProjectId(),
                            revision.getId(), issues);
            for (Map.Entry<String, CandidateReference> entry
                    : revisionCandidates.entrySet()) {
                historicalCandidates.putIfAbsent(
                        entry.getKey(), entry.getValue());
            }
        }

        Map<String, CandidateReference> selected =
                new LinkedHashMap<>();
        Set<String> recoveredKeys = new LinkedHashSet<>();
        List<String> unresolvedInputs = new ArrayList<>();
        for (String input : analysis.getDirectInputs()) {
            List<CandidateReference> historicalMatches =
                    matching(historicalCandidates.values(), input);
            if (historicalMatches.size() == 1) {
                CandidateReference candidate =
                        historicalMatches.get(0);
                selected.put(candidate.identity, candidate);
                recoveredKeys.add(candidate.identity);
                continue;
            }
            if (historicalMatches.size() > 1) {
                issues.add(conflictIssue(input,
                        newestRevisionId(historicalMatches)));
            }
            issues.add(missingInputIssue(input,
                    newestRevisionId(historicalMatches)));
            unresolvedInputs.add(input);
        }
        List<String> recoverableReferenceKeys =
                new ArrayList<>(recoveredKeys);
        Collections.sort(recoverableReferenceKeys);
        unresolvedInputs = unresolvedInputs.stream()
                .distinct().sorted().collect(Collectors.toList());
        Long sourceRevisionId =
                sourceRevisionId(selected.values());
        String repairedModelJson =
                repairedModelJson(currentModel, selected.values());
        boolean projectionDrift = projectionDrift(
                currentModelJson, sourceRevisionId, revisions,
                loadInputFields(definitionId),
                loadOutputFields(definitionId),
                analysis, selected);
        if (projectionDrift) {
            issues.add(RuleValidationIssue.warning(
                            "REVISION_PROJECTION_DRIFT", "$",
                            "历史修订、兼容内容或字段投影存在差异")
                    .withRevisionId(sourceRevisionId)
                    .withSafeDetail("revisionId",
                            sourceRevisionId));
        }
        RuleRevision draftSnapshot =
                currentDraft(definitionId);
        boolean willCreateDraft =
                draftSnapshot == null;
        String previewDigest = previewDigest(
                definitionId, currentModelJson, revisions,
                recoverableReferenceKeys, unresolvedInputs,
                willCreateDraft);
        RepairPreview preview = new RepairPreview(
                sourceRevisionId, recoverableReferenceKeys,
                unresolvedInputs, issues, projectionDrift,
                willCreateDraft, previewDigest);
        List<CandidateReference> recovered =
                selected.values().stream()
                        .filter(candidate -> recoveredKeys.contains(
                                candidate.identity))
                        .sorted(Comparator.comparing(
                                candidate -> candidate.identity))
                        .collect(Collectors.toList());
        return new RepairPlan(preview, repairedModelJson,
                recovered, draftSnapshot);
    }

    /**
     * 将脚本解析阶段发现的问题归入修复诊断。
     *
     * @param analysis 当前脚本的输入输出分析结果
     * @return 用于后续阻断判断的问题列表
     */
    private List<RuleValidationIssue> analysisIssues(
            QLScriptAnalysis analysis) {
        List<RuleValidationIssue> issues =
                new ArrayList<>();
        for (QLScriptAnalysis.Diagnostic diagnostic
                : analysis.getDiagnostics()) {
            issues.add(new RuleValidationIssue(
                    diagnostic.getSeverity(),
                    diagnostic.getCode(),
                    diagnostic.getPath(), null, null,
                    diagnostic.getMessage()));
        }
        return issues;
    }

    /**
     * 解析历史引用中的精确主键、类型和脚本根，按实际项目资源校验，异常位置写入诊断。
     *
     * @param refs 历史模型保存的引用数组
     * @param projectId 业务所属项目主键，空值表示全局
     * @param revisionId 规则修订主键
     * @param issues 本次修复涉及的诊断集合
     * @return 按稳定身份索引的合法候选
     */
    private Map<String, CandidateReference> readCandidates(
            JSONArray refs, Long projectId, Long revisionId,
            List<RuleValidationIssue> issues) {
        Map<String, CandidateReference> candidates =
                new LinkedHashMap<>();
        if (refs == null) {
            return candidates;
        }
        for (int index = 0; index < refs.size(); index++) {
            Object raw = refs.get(index);
            if (!(raw instanceof JSONObject)) {
                issues.add(RuleValidationIssue.error(
                                "SCRIPT_REFERENCE_INVALID",
                                "$.scriptVarRefs[" + index + "]",
                                "历史脚本稳定引用必须是对象")
                        .withRevisionId(revisionId));
                continue;
            }
            JSONObject ref = (JSONObject) raw;
            Object rawId = ref.get("varId");
            Long refId = exactPositiveLong(rawId);
            String refType = normalize(
                    ref.getString("refType"));
            String historicalRefCode = trimToNull(
                    ref.getString("refCode"));
            if (refId == null || refType == null
                    || historicalRefCode == null) {
                issues.add(RuleValidationIssue.error(
                                "SCRIPT_REFERENCE_INVALID",
                                "$.scriptVarRefs[" + index + "]",
                                "历史稳定引用缺少 varId、refType 或 refCode")
                        .withRevisionId(revisionId));
                continue;
            }
            String identity = refType + ":" + refId;
            if (candidates.containsKey(identity)) {
                continue;
            }
            QLScriptFieldResolver.ValidatedScriptReference validated =
                    validateReference(projectId, refId, refType);
            if (validated == null) {
                issues.add(invalidReferenceIssue(
                        projectId, refId, refType,
                        historicalRefCode, revisionId));
                continue;
            }
            String scriptRoot = trimToNull(
                    validated.getScriptRoot());
            if (scriptRoot == null) {
                issues.add(RuleValidationIssue.error(
                                "REFERENCE_TYPE_MISMATCH",
                                "$.script." + historicalRefCode,
                                "稳定 ID 对应实体没有可用脚本根")
                        .withReference(refType, refId)
                        .withRevisionId(revisionId));
                continue;
            }
            candidates.put(identity,
                    new CandidateReference(
                            identity, refId, refType,
                            scriptRoot, revisionId));
        }
        return candidates;
    }

    /**
     * 读取历史设计 JSON，损坏时保留带修订号的提示并跳过该来源。
     *
     * @param revision 供回溯的规则修订
     * @param issues 本次修复涉及的诊断集合
     * @return 历史模型对象，无法解析时为空
     */
    private JSONObject parseHistoricalModel(
            RuleRevision revision,
            List<RuleValidationIssue> issues) {
        try {
            JSONObject model =
                    JSON.parseObject(revision.getModelJson());
            if (model != null) {
                return model;
            }
        } catch (RuntimeException ignored) {
            // 统一转为结构化诊断，不能用损坏快照继续恢复。
        }
        issues.add(RuleValidationIssue.warning(
                        "REVISION_MODEL_INVALID", "$",
                        "历史规则修订模型不是有效 JSON")
                .withRevisionId(revision.getId())
                .withSafeDetail("revisionId",
                        revision.getId()));
        return null;
    }

    /**
     * 对当前输入筛选可覆盖路径的历史候选，按稳定资源身份去重。
     *
     * @param candidates 从历史修订核验得到的候选绑定
     * @param input 脚本中尚需核对的输入路径
     * @return 可能用于该输入的不同资源绑定
     */
    private List<CandidateReference> matching(
            Iterable<CandidateReference> candidates,
            String input) {
        Map<String, CandidateReference> matches =
                new TreeMap<>();
        for (CandidateReference candidate : candidates) {
            if (covers(candidate, input)) {
                matches.put(candidate.identity, candidate);
            }
        }
        return new ArrayList<>(matches.values());
    }

    /**
     * 判断候选脚本根能否覆盖输入，只有变量类型可延伸到子属性路径。
     *
     * @param candidate 已核验的历史候选
     * @param input 脚本中尚需核对的输入路径
     * @return 当前引用是否可解释此输入
     */
    private boolean covers(
            CandidateReference candidate, String input) {
        if (input.equals(candidate.scriptRoot)) {
            return true;
        }
        return "VARIABLE".equals(candidate.refType)
                && input.startsWith(
                candidate.scriptRoot + ".");
    }

    /**
     * 多条历史冲突时选择最近的修订标识用于错误定位。
     *
     * @param candidates 从历史修订核验得到的候选绑定
     * @return 最大有效修订主键，缺失时为空
     */
    private Long newestRevisionId(
            List<CandidateReference> candidates) {
        return candidates.stream()
                .map(candidate -> candidate.revisionId)
                .filter(Objects::nonNull)
                .max(Long::compareTo).orElse(null);
    }

    /**
     * 为最终选择的引用确定最近的历史来源，供建立修复草稿使用。
     *
     * @param selected 本次决定采用的候选集合
     * @return 已选引用中的最新来源修订主键
     */
    private Long sourceRevisionId(
            Iterable<CandidateReference> selected) {
        Long selectedSource = null;
        for (CandidateReference candidate : selected) {
            if (candidate.revisionId != null
                    && (selectedSource == null
                    || candidate.revisionId
                    > selectedSource)) {
                selectedSource = candidate.revisionId;
            }
        }
        if (selectedSource != null) {
            return selectedSource;
        }
        return null;
    }

    /**
     * 复制当前模型并按稳定顺序补写引用清单，保留原脚本文本。
     *
     * @param currentModel 解析出的工作区模型
     * @param selected 已核验的输入到候选绑定映射
     * @return 供草稿保存的修复后模型 JSON
     */
    private String repairedModelJson(
            JSONObject currentModel,
            Iterable<CandidateReference> selected) {
        JSONObject repaired =
                JSON.parseObject(currentModel.toJSONString());
        JSONArray refs = new JSONArray();
        List<CandidateReference> ordered =
                new ArrayList<>();
        selected.forEach(ordered::add);
        ordered.sort(Comparator.comparing(
                candidate -> candidate.identity));
        for (CandidateReference candidate : ordered) {
            JSONObject ref = new JSONObject(true);
            ref.put("varId", candidate.refId);
            ref.put("refType", candidate.refType);
            ref.put("refCode", candidate.scriptRoot);
            refs.add(ref);
        }
        repaired.put("scriptVarRefs", refs);
        return repaired.toJSONString();
    }

    /**
     * 比较当前设计与历史来源、输入绑定及输出投影，识别重建字段的必要性。
     *
     * @param currentModelJson 当前工作区的模型原文
     * @param sourceRevisionId 本次回溯选中的历史修订主键
     * @param revisions 本规则可用于比对的修订记录
     * @param inputFields 已解析的输入字段
     * @param outputFields 已解析的输出字段
     * @param analysis 当前脚本的输入输出分析结果
     * @param selected 已选定的历史绑定
     * @return 工作区内容或字段投影是否与可恢复状态不一致
     */
    private boolean projectionDrift(
            String currentModelJson, Long sourceRevisionId,
            List<RuleRevision> revisions,
            List<RuleDefinitionInputField> inputFields,
            List<RuleDefinitionOutputField> outputFields,
            QLScriptAnalysis analysis,
            Map<String, CandidateReference> selected) {
        RuleRevision source = revisions.stream()
                .filter(revision -> revision != null
                        && Objects.equals(sourceRevisionId,
                        revision.getId()))
                .findFirst().orElse(null);
        if (source != null && !Objects.equals(
                modelDigest(currentModelJson),
                modelDigest(source.getModelJson()))) {
            return true;
        }
        List<String> expectedInputs =
                new ArrayList<>();
        for (String input : analysis.getDirectInputs()) {
            List<CandidateReference> matches =
                    matching(selected.values(), input);
            CandidateReference match = matches.size() == 1
                    ? matches.get(0) : null;
            expectedInputs.add(input + "|"
                    + (match == null ? ""
                    : match.identity));
        }
        Collections.sort(expectedInputs);
        List<String> actualInputs =
                safeInputFields(inputFields).stream()
                        .map(field -> trimToEmpty(
                                firstNonBlank(field.getScriptName(),
                                        field.getFieldName()))
                                + "|" + referenceKey(
                                field.getRefType(),
                                field.getVarId()))
                        .sorted()
                        .collect(Collectors.toList());
        if (!expectedInputs.equals(actualInputs)) {
            return true;
        }
        List<String> expectedOutputs =
                analysis.getPublicOutputs().stream()
                        .map(QLScriptAnalysis.OutputField::getName)
                        .sorted()
                        .collect(Collectors.toList());
        List<String> actualOutputs =
                safeOutputFields(outputFields).stream()
                        .map(field -> trimToEmpty(
                                firstNonBlank(field.getScriptName(),
                                        field.getFieldName())))
                        .sorted()
                        .collect(Collectors.toList());
        return !expectedOutputs.equals(actualOutputs);
    }

    /**
     * 将当前模型、历史修订依据和恢复结论共同编码，防止用户按过期预览写入。
     *
     * @param definitionId 规则定义主键
     * @param currentModelJson 当前工作区的模型原文
     * @param revisions 本规则可用于比对的修订记录
     * @param recoverableReferenceKeys 可唯一恢复的稳定引用键
     * @param unresolvedInputs 未能确定唯一引用的脚本输入
     * @param willCreateDraft 是否需新建草稿
     * @return 执行修复请求必须回传的 SHA-256 摘要
     */
    private String previewDigest(
            Long definitionId, String currentModelJson,
            List<RuleRevision> revisions,
            List<String> recoverableReferenceKeys,
            List<String> unresolvedInputs,
            boolean willCreateDraft) {
        Map<String, Object> source =
                new LinkedHashMap<>();
        source.put("definitionId", definitionId);
        source.put("currentModelDigest",
                modelDigest(currentModelJson));
        List<Map<String, Object>> revisionDigests =
                revisions.stream()
                        .filter(Objects::nonNull)
                        .filter(revision ->
                                revision.getId() != null)
                        .sorted(Comparator.comparing(
                                RuleRevision::getId))
                        .map(revision -> {
                            Map<String, Object> item =
                                    new LinkedHashMap<>();
                            item.put("revisionId",
                                    revision.getId());
                            item.put("contentDigest",
                                    firstNonBlank(
                                            revision.getContentDigest(),
                                            modelDigest(
                                                    revision.getModelJson())));
                            return item;
                        })
                        .collect(Collectors.toList());
        source.put("revisionDigests", revisionDigests);
        source.put("recoverableReferences",
                recoverableReferenceKeys);
        source.put("unresolvedInputs",
                unresolvedInputs);
        source.put("willCreateDraft",
                willCreateDraft);
        return Sha256Digests.bytes(
                CanonicalJson.writeBytes(source));
    }

    /**
     * 为成功修复的草稿记录来源、预览摘要和已恢复引用，供审计追溯。
     *
     * @param repaired 修复后的草稿
     * @param preview 供操作者核对的修复预览
     * @param recoveredReferences 实际选定的稳定引用集合
     * @return 待写入的规则生命周期事件
     */
    private RuleLifecycleEvent repairEvent(
            RuleRevision repaired, RepairPreview preview,
            List<CandidateReference> recoveredReferences) {
        RuleLifecycleEvent event =
                new RuleLifecycleEvent();
        event.setDefinitionId(repaired.getDefinitionId());
        event.setRevisionId(repaired.getId());
        event.setAction("REPAIR_DRAFT");
        event.setFromState("DRAFT");
        event.setToState("DRAFT");
        event.setActor(actor());
        event.setContentDigest(repaired.getContentDigest());
        event.setValidationReportDigest(
                repaired.getValidationReportDigest());
        event.setRequestSource("CONSOLE");
        event.setCreateTime(LocalDateTime.now());
        Map<String, Object> details =
                new LinkedHashMap<>();
        details.put("sourceRevisionId",
                preview.getSourceRevisionId());
        details.put("targetRevisionId", repaired.getId());
        details.put("previewDigest",
                preview.getPreviewDigest());
        List<Map<String, Object>> references =
                new ArrayList<>();
        for (CandidateReference candidate
                : recoveredReferences) {
            Map<String, Object> reference =
                    new LinkedHashMap<>();
            reference.put("referenceId",
                    candidate.refId);
            reference.put("refType",
                    candidate.refType);
            references.add(reference);
        }
        details.put("referenceSummary", references);
        event.setDetailsJson(JSON.toJSONString(details));
        return event;
    }

    /**
     * 同一脚本输入存在不同稳定身份时构造冲突诊断。
     *
     * @param input 脚本中尚需核对的输入路径
     * @param revisionId 规则修订主键
     * @return 附带输入路径和历史修订的阻断错误
     */
    private RuleValidationIssue conflictIssue(
            String input, Long revisionId) {
        return RuleValidationIssue.error(
                        "SCRIPT_REFERENCE_CONFLICT",
                        "$.script." + input,
                        "同一脚本输入在历史中绑定了多个稳定 ID")
                .withRevisionId(revisionId)
                .withSafeDetail("fieldPath", input);
    }

    /**
     * 为缺少合法历史引用的输入生成定位信息。
     *
     * @param input 脚本中尚需核对的输入路径
     * @param revisionId 规则修订主键
     * @return 指出缺失稳定主键的诊断
     */
    private RuleValidationIssue missingInputIssue(
            String input, Long revisionId) {
        return RuleValidationIssue.error(
                        "SCRIPT_INPUT_REF_MISSING",
                        "$.script." + input,
                        "脚本外部输入缺少可恢复的稳定 ID")
                .withRevisionId(revisionId)
                .withSafeDetail("fieldPath", input);
    }

    /**
     * 判定解析失败、空脚本、引用冲突或缺失等错误是否阻止修复。
     *
     * @param issue 当前待分类的问题
     * @return 该条诊断是否要求停止修复
     */
    private boolean isRepairBlocking(RuleValidationIssue issue) {
        if (!"ERROR".equals(issue.getSeverity())) {
            return false;
        }
        return "SCRIPT_INPUT_REF_MISSING".equals(issue.getCode())
                || "SCRIPT_REFERENCE_CONFLICT".equals(issue.getCode())
                || "QL_PARSE_ERROR".equals(issue.getCode())
                || "SCRIPT_EMPTY".equals(issue.getCode());
    }

    /**
     * 为历史候选构造跨版本去重依据。
     *
     * @param refType 历史引用的资源类型
     * @param refId 历史引用的实际资源主键
     * @return 由类型与主键组成的稳定键，缺失时为空串
     */
    private String referenceKey(
            String refType, Long refId) {
        String type = normalize(refType);
        return type == null || refId == null
                ? "" : type + ":" + refId;
    }

    /**
     * 精确读取历史数值主键，拒绝小数截断、溢出和非正值。
     *
     * @param rawId 历史记录保存的原始ID值
     * @return 可用的长整数主键，非法时为空
     */
    private Long exactPositiveLong(Object rawId) {
        if (!(rawId instanceof Number)) {
            return null;
        }
        try {
            long value;
            if (rawId instanceof BigInteger) {
                value = ((BigInteger) rawId).longValueExact();
            } else if (rawId instanceof BigDecimal) {
                value = ((BigDecimal) rawId).longValueExact();
            } else if (rawId instanceof Byte
                    || rawId instanceof Short
                    || rawId instanceof Integer
                    || rawId instanceof Long) {
                value = ((Number) rawId).longValue();
            } else {
                value = new BigDecimal(rawId.toString())
                        .longValueExact();
            }
            return value > 0 ? value : null;
        } catch (ArithmeticException
                 | NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * 优先对解析后的模型计算规范摘要，非法 JSON 则对整理后的原文计算。
     *
     * @param modelJson 规则设计内容JSON
     * @return 用于识别设计内容变化的模型摘要
     */
    private String modelDigest(String modelJson) {
        String normalized = trimToEmpty(modelJson);
        try {
            Object parsed = JSON.parse(normalized);
            if (parsed != null) {
                return Sha256Digests.bytes(
                        CanonicalJson.writeBytes(parsed));
            }
        } catch (RuntimeException ignored) {
            // 解析错误由预览诊断负责；此处仍需为损坏模型生成稳定摘要。
        }
        return Sha256Digests.text(normalized);
    }

    /**
     * 统一引用类型枚举的大小写以便比较。
     *
     * @param value 待整理的配置文本
     * @return 去除空白后的大写类型码或空值
     */
    private String normalize(String value) {
        String normalized = trimToNull(value);
        return normalized == null ? null
                : normalized.toUpperCase(Locale.ROOT);
    }

    /**
     * 按调用方声明的优先级寻找有效的候选名称。
     *
     * @param values 按优先级排列的候选文本
     * @return 首个非空白文本，无匹配时为空
     */
    private String firstNonBlank(String... values) {
        for (String value : values) {
            String normalized = trimToNull(value);
            if (normalized != null) {
                return normalized;
            }
        }
        return null;
    }

    /**
     * 在解析引用配置时将空白文本和空引用按同一缺失语义处理。
     *
     * @param value 待整理的配置文本
     * @return 整理后的有效文本或空值
     */
    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 比较字段投影时消除空引用与空串的表示差异。
     *
     * @param value 待整理的配置文本
     * @return 去除首尾空白后的文本，缺失时为空串
     */
    private String trimToEmpty(String value) {
        String trimmed = trimToNull(value);
        return trimmed == null ? "" : trimmed;
    }

    /**
     * 预览前复制已有修订列表，避免排序或筛选修改查询结果。
     *
     * @param revisions 本规则可用于比对的修订记录
     * @return 修订记录副本，缺失时为空列表
     */
    private List<RuleRevision> safeRevisions(
            List<RuleRevision> revisions) {
        return revisions == null
                ? Collections.emptyList()
                : new ArrayList<>(revisions);
    }

    /**
     * 为输入投影对比提供可遍历集合。
     *
     * @param fields 当前工作区入参
     * @return 原输入字段或空列表
     */
    private List<RuleDefinitionInputField> safeInputFields(
            List<RuleDefinitionInputField> fields) {
        return fields == null
                ? Collections.emptyList() : fields;
    }

    /**
     * 为输出投影对比提供可遍历集合。
     *
     * @param fields 当前工作区出参
     * @return 原输出字段或空列表
     */
    private List<RuleDefinitionOutputField> safeOutputFields(
            List<RuleDefinitionOutputField> fields) {
        return fields == null
                ? Collections.emptyList() : fields;
    }

    /**
     * 统一组织修复流程的参数错误和并发冲突。
     *
     * @param status 请求失败的状态码
     * @param code 修复错误编码
     * @param message 面向调用方的问题说明
     * @param issues 本次修复涉及的诊断集合
     * @return 带状态及定位诊断的治理异常
     */
    private RuleGovernanceException governance(
            int status, String code, String message,
            List<RuleValidationIssue> issues) {
        return new RuleGovernanceException(
                status, code, message, issues);
    }

    /**
     * 预览阶段查询修复对象，无需持有写锁。
     *
     * @param definitionId 规则定义主键
     * @return 规则定义记录
     */
    protected RuleDefinition loadDefinition(
            Long definitionId) {
        return definitionMapper.selectById(definitionId);
    }

    /**
     * 正式执行前锁定定义，保证预览复核和草稿保存使用同一规则。
     *
     * @param definitionId 规则定义主键
     * @return 当前事务持锁的规则定义
     */
    protected RuleDefinition lockDefinition(
            Long definitionId) {
        return definitionMapper.selectOne(
                new LambdaQueryWrapper<RuleDefinition>()
                        .eq(RuleDefinition::getId,
                                definitionId)
                        .last("FOR UPDATE"));
    }

    /**
     * 定位需要修复的当前脚本原文。
     *
     * @param definitionId 规则定义主键
     * @return 对应定义的工作区内容
     */
    protected RuleDefinitionContent loadContent(
            Long definitionId) {
        return contentMapper.selectOne(
                new LambdaQueryWrapper<RuleDefinitionContent>()
                        .eq(RuleDefinitionContent::getDefinitionId,
                                definitionId));
    }

    /**
     * 读取同一规则的可见修订，优先分析较新版本。
     *
     * @param definitionId 规则定义主键
     * @return 按修订号和主键倒序的历史记录
     */
    protected List<RuleRevision> loadRevisions(
            Long definitionId) {
        return revisionMapper.selectList(
                new LambdaQueryWrapper<RuleRevision>()
                        .eq(RuleRevision::getDefinitionId,
                                definitionId)
                        .orderByDesc(
                                RuleRevision::getRevisionNo)
                        .orderByDesc(RuleRevision::getId));
    }

    /**
     * 取得实际工作区输入映射以比较历史绑定。
     *
     * @param definitionId 规则定义主键
     * @return 按配置顺序排列的输入字段
     */
    protected List<RuleDefinitionInputField> loadInputFields(
            Long definitionId) {
        return inputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleDefinitionInputField>()
                        .eq(RuleDefinitionInputField::getDefinitionId,
                                definitionId)
                        .orderByAsc(
                                RuleDefinitionInputField::getSortOrder));
    }

    /**
     * 取得实际工作区输出映射以识别字段漂移。
     *
     * @param definitionId 规则定义主键
     * @return 按配置顺序排列的输出字段
     */
    protected List<RuleDefinitionOutputField> loadOutputFields(
            Long definitionId) {
        return outputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleDefinitionOutputField>()
                        .eq(RuleDefinitionOutputField::getDefinitionId,
                                definitionId)
                        .orderByAsc(
                                RuleDefinitionOutputField::getSortOrder));
    }

    /**
     * 按项目、类型与主键核对历史资源是否仍可用于当前脚本。
     *
     * @param projectId 业务所属项目主键，空值表示全局
     * @param refId 历史引用的实际资源主键
     * @param refType 历史引用的资源类型
     * @return 已核对的资源身份与脚本根
     */
    protected QLScriptFieldResolver.ValidatedScriptReference
    validateReference(Long projectId, Long refId,
                      String refType) {
        return fieldResolver.validateReference(
                projectId, refId, refType);
    }

    /**
     * 恢复单条历史引用失败时复用脚本字段解析器提供的准确原因。
     *
     * @param projectId 业务所属项目主键，空值表示全局
     * @param refId 历史引用的实际资源主键
     * @param refType 历史引用的资源类型
     * @param historicalRefCode 历史保存的展示编码，仅供定位
     * @param revisionId 规则修订主键
     * @return 关联具体历史修订的错误
     */
    protected RuleValidationIssue invalidReferenceIssue(
            Long projectId, Long refId, String refType,
            String historicalRefCode, Long revisionId) {
        JSONObject probe = new JSONObject(true);
        probe.put("script", "_result = "
                + historicalRefCode);
        JSONArray refs = new JSONArray();
        JSONObject ref = new JSONObject(true);
        ref.put("varId", refId);
        ref.put("refType", refType);
        ref.put("refCode", historicalRefCode);
        refs.add(ref);
        probe.put("scriptVarRefs", refs);
        RuleValidationIssue issue = fieldResolver.resolve(
                        probe.toJSONString(), projectId)
                .getDiagnostics().stream()
                .filter(item ->
                        "REFERENCE_NOT_FOUND".equals(
                                item.getCode())
                                || "REFERENCE_TYPE_MISMATCH".equals(
                                item.getCode()))
                .findFirst().orElse(null);
        if (issue == null) {
            issue = RuleValidationIssue.error(
                            "REFERENCE_TYPE_MISMATCH",
                            "$.script." + historicalRefCode,
                            "历史稳定引用不可用")
                    .withReference(refType, refId);
        }
        issue.setRevisionId(revisionId);
        return issue;
    }

    /**
     * 确认当前规则是否已有可继续编辑的草稿。
     *
     * @param definitionId 规则定义主键
     * @return 可用草稿，无草稿时为空
     */
    protected RuleRevision currentDraft(
            Long definitionId) {
        return lifecycleService.currentDraft(definitionId);
    }

    /**
     * 无可用草稿时按指定基础修订新建，保持历史记录不可变。
     *
     * @param definitionId 规则定义主键
     * @param baseRevisionId 作为起点的历史修订主键
     * @return 供后续补写引用的草稿
     */
    protected RuleRevision createDraft(
            Long definitionId, Long baseRevisionId) {
        return lifecycleService.createDraft(
                definitionId, baseRevisionId);
    }

    /**
     * 复用正式草稿保存流程更新引用并重建字段投影。
     *
     * @param request 包含旧锁版本和修复后模型的草稿请求
     * @return 持久化结果及保存后的诊断
     */
    protected RuleDraftSaveResponse saveDraft(
            RuleDraftSaveRequest request) {
        return draftService.save(request);
    }

    /**
     * 保存修复生命周期事件，写入条数不符时终止事务。
     *
     * @param event 已完成修复的审计记录
     */
    protected void insertRepairEvent(
            RuleLifecycleEvent event) {
        if (eventMapper.insert(event) != 1) {
            throw new IllegalStateException(
                    "规则修复生命周期事件写入失败");
        }
    }

    /**
     * 生成修复事件时取得操作人。
     *
     * @return 当前控制台操作者名称
     */
    protected String actor() {
        return operatorResolver.resolve();
    }

    /** 展示一次只读修复分析的实际依据和未解决问题，调用方应将摘要带回执行请求。 */
    public static final class RepairPreview {
        private final Long sourceRevisionId;
        private final List<String> recoverableReferenceKeys;
        private final List<String> unresolvedInputs;
        private final List<RuleValidationIssue> issues;
        private final boolean projectionDrift;
        private final boolean willCreateDraft;
        private final String previewDigest;

        /**
         * 保存只读候选与诊断，防止预览后被外部修改。
         *
         * @param sourceRevisionId 本次回溯选中的历史修订主键
         * @param recoverableReferenceKeys 可唯一恢复的稳定引用键
         * @param unresolvedInputs 未能确定唯一引用的脚本输入
         * @param issues 本次修复涉及的诊断集合
         * @param projectionDrift 当前字段投影是否偏离可恢复内容
         * @param willCreateDraft 是否需新建草稿
         * @param previewDigest 绑定当前模型和候选结果的预览摘要
         */
        public RepairPreview(
                Long sourceRevisionId,
                List<String> recoverableReferenceKeys,
                List<String> unresolvedInputs,
                List<RuleValidationIssue> issues,
                boolean projectionDrift,
                boolean willCreateDraft,
                String previewDigest) {
            this.sourceRevisionId = sourceRevisionId;
            this.recoverableReferenceKeys =
                    List.copyOf(recoverableReferenceKeys);
            this.unresolvedInputs =
                    List.copyOf(unresolvedInputs);
            this.issues = List.copyOf(issues);
            this.projectionDrift = projectionDrift;
            this.willCreateDraft = willCreateDraft;
            this.previewDigest = previewDigest;
        }

        /**
         * 供预览标注可用引用来自哪一历史版本。
         *
         * @return 最近的来源修订主键
         */
        public Long getSourceRevisionId() {
            return sourceRevisionId;
        }

        /**
         * 供操作者核实将被恢复的实体。
         *
         * @return 可唯一确定的类型与主键列表
         */
        public List<String> getRecoverableReferenceKeys() {
            return recoverableReferenceKeys;
        }

        /**
         * 提示需要手动重新选择的脚本输入。
         *
         * @return 无法唯一恢复的输入路径列表
         */
        public List<String> getUnresolvedInputs() {
            return unresolvedInputs;
        }

        /**
         * 展示无效历史、冲突或脚本解析异常。
         *
         * @return 本次修复的诊断列表
         */
        public List<RuleValidationIssue> getIssues() {
            return issues;
        }

        /**
         * 判断现有字段投影是否需要依据脚本重新生成。
         *
         * @return 是否存在投影差异
         */
        public boolean isProjectionDrift() {
            return projectionDrift;
        }

        /**
         * 在确认前说明修复将复用现有草稿还是创建新草稿。
         *
         * @return 需要创建草稿时为真
         */
        public boolean isWillCreateDraft() {
            return willCreateDraft;
        }

        /**
         * 供正式修复请求携带，防止基于过期分析提交。
         *
         * @return 本次预览的稳定内容摘要
         */
        public String getPreviewDigest() {
            return previewDigest;
        }
    }

    /** 标识原预览已不再适用于当前内容，调用方应重新取得修复计划。 */
    public static final class RepairPreviewChangedException
            extends IllegalStateException {
        /**
         * 记录导致原预览不能继续使用的原因。
         *
         * @param message 面向调用方的问题说明
         */
        public RepairPreviewChangedException(String message) {
            super(message);
        }
    }

    /** 将用户可见的修复预览与事务内实际保存所需的模型、引用和草稿快照关联。 */
    private static final class RepairPlan {
        private final RepairPreview preview;
        private final String repairedModelJson;
        private final List<CandidateReference>
                recoveredReferences;
        private final RuleRevision draftSnapshot;

        /**
         * 固定当前分析得到的内容与唯一草稿，避免保存时再次选择目标。
         *
         * @param preview 供操作者核对的修复预览
         * @param repairedModelJson 补写引用后的模型JSON
         * @param recoveredReferences 实际选定的稳定引用集合
         * @param draftSnapshot 复核时锁定的目标草稿
         */
        private RepairPlan(
                RepairPreview preview,
                String repairedModelJson,
                List<CandidateReference> recoveredReferences,
                RuleRevision draftSnapshot) {
            this.preview = preview;
            this.repairedModelJson = repairedModelJson;
            this.recoveredReferences =
                    recoveredReferences;
            this.draftSnapshot = draftSnapshot;
        }
    }

    /** 记录一条经目标项目校验的历史引用，仅允许以类型和稳定主键决定实际绑定。 */
    private static final class CandidateReference {
        private final String identity;
        private final Long refId;
        private final String refType;
        private final String scriptRoot;
        private final Long revisionId;

        /**
         * 保存恢复依据和当前资源可用的脚本根，供路径覆盖检测。
         *
         * @param identity 用于去重的引用键
         * @param refId 历史引用的实际资源主键
         * @param refType 历史引用的资源类型
         * @param scriptRoot 经字段解析器核对的脚本根
         * @param revisionId 规则修订主键
         */
        private CandidateReference(
                String identity, Long refId,
                String refType, String scriptRoot,
                Long revisionId) {
            this.identity = identity;
            this.refId = refId;
            this.refType = refType;
            this.scriptRoot = scriptRoot;
            this.revisionId = revisionId;
        }
    }
}
