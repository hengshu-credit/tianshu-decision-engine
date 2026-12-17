package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.*;
import com.hengshucredit.rule.model.dto.RuleDraftSaveRequest;
import com.hengshucredit.rule.model.dto.RuleDraftSaveResponse;
import com.hengshucredit.rule.model.dto.RuleDraftSourceRequest;
import com.hengshucredit.rule.model.enums.RuleDraftSourceType;
import com.hengshucredit.rule.model.dto.RuleValidationIssue;
import com.hengshucredit.rule.model.dto.RuleQueryDTO;
import com.hengshucredit.rule.server.common.RuleGovernanceException;
import com.hengshucredit.rule.server.mapper.*;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.alibaba.fastjson.JSON;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.context.annotation.Lazy;

import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** 维护规则定义、工作区内容、字段投影和版本查询。按定义主键读取关联记录，发布状态由生命周期服务管理。 */
@Service
public class RuleDefinitionService extends ServiceImpl<RuleDefinitionMapper, RuleDefinition> {

    @Resource
    private RuleDefinitionContentMapper contentMapper;

    @Resource
    @Lazy
    private RuleLifecycleService lifecycleService;

    @Resource
    @Lazy
    private RuleDraftService ruleDraftService;

    @Resource
    private RuleProjectService projectService;

    @Resource
    private RuleDefinitionRefMapper refMapper;

    @Resource
    private RuleDefinitionInputFieldMapper inputFieldMapper;

    @Resource
    private RuleDefinitionOutputFieldMapper outputFieldMapper;

    @Resource
    private RuleFieldAnalyzer fieldAnalyzer;

    @Resource
    private RuleFieldValidationService fieldValidationService;

    @Resource
    private RuleReferenceIntegrityService referenceIntegrityService;

    @Resource
    private RuleDefinitionVersionMapper versionMapper;

    @Resource
    private RuleCallCycleService ruleCallCycleService;

    @Resource
    private RuleApiDocScenarioService apiDocScenarioService;

    /**
     * 按项目范围和筛选条件查询规则列表，调用方通过分页对象获取总数和当前页。
     *
     * @param query 规则分页和可见范围筛选条件
     * @return 符合条件的规则及总数
     */
    public IPage<RuleDefinition> pageList(RuleQueryDTO query) {
        LambdaQueryWrapper<RuleDefinition> wrapper = buildWrapper(query);
        wrapper.orderByDesc(RuleDefinition::getCreateTime)
                .orderByDesc(RuleDefinition::getId);
        return page(new Page<>(query.getPageNumOrDefault(), query.getPageSizeOrDefault()), wrapper);
    }

    /**
     * 将规则、项目及创建与更新时间条件转换为查询约束，关键词匹配名称或编码。
     *
     * @param query 规则分页和可见范围筛选条件
     * @return 可继续追加项目范围的查询条件
     */
    private LambdaQueryWrapper<RuleDefinition> buildWrapper(RuleQueryDTO query) {
        LambdaQueryWrapper<RuleDefinition> wrapper = new LambdaQueryWrapper<>();
        wrapper.ne(RuleDefinition::getStatus, -1);
        if (query.getProjectId() != null) {
            wrapper.eq(RuleDefinition::getProjectId, query.getProjectId());
        }
        if (query.getModelType() != null && !query.getModelType().isEmpty()) {
            wrapper.eq(RuleDefinition::getModelType, query.getModelType());
        }
        if (query.getProjectName() != null && !query.getProjectName().isEmpty()) {
            wrapper.like(RuleDefinition::getProjectName, query.getProjectName());
        }
        if (query.getScope() != null && !query.getScope().isEmpty()) {
            wrapper.eq(RuleDefinition::getScope, query.getScope());
        }
        if (query.getStatus() != null && !query.getStatus().isEmpty()) {
            wrapper.eq(RuleDefinition::getStatus, query.getStatus());
        }
        if (query.getRuleCode() != null && !query.getRuleCode().isEmpty()) {
            wrapper.like(RuleDefinition::getRuleCode, query.getRuleCode());
        }
        if (query.getRuleName() != null && !query.getRuleName().isEmpty()) {
            wrapper.like(RuleDefinition::getRuleName, query.getRuleName());
        }
        if (query.getProjectCode() != null && !query.getProjectCode().isEmpty()) {
            wrapper.like(RuleDefinition::getProjectCode, query.getProjectCode());
        }
        if (query.getPublishedVersion() != null && !query.getPublishedVersion().isEmpty()) {
            wrapper.eq(RuleDefinition::getPublishedVersion, query.getPublishedVersion());
        }
        if (query.getCreateBeginTime() != null && !query.getCreateBeginTime().isEmpty()) {
            wrapper.ge(RuleDefinition::getCreateTime, java.time.LocalDateTime.parse(query.getCreateBeginTime() + " 00:00:00", java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        }
        if (query.getCreateEndTime() != null && !query.getCreateEndTime().isEmpty()) {
            wrapper.le(RuleDefinition::getCreateTime, java.time.LocalDateTime.parse(query.getCreateEndTime() + " 23:59:59", java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        }
        if (query.getUpdateBeginTime() != null && !query.getUpdateBeginTime().isEmpty()) {
            wrapper.ge(RuleDefinition::getUpdateTime, java.time.LocalDateTime.parse(query.getUpdateBeginTime() + " 00:00:00", java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        }
        if (query.getUpdateEndTime() != null && !query.getUpdateEndTime().isEmpty()) {
            wrapper.le(RuleDefinition::getUpdateTime, java.time.LocalDateTime.parse(query.getUpdateEndTime() + " 23:59:59", java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        }
        if (query.getKeyword() != null && !query.getKeyword().isEmpty()) {
            wrapper.and(w -> w.like(RuleDefinition::getRuleName, query.getKeyword())
                              .or()
                              .like(RuleDefinition::getRuleCode, query.getKeyword()));
        }
        return wrapper;
    }

    /**
     * 新建规则定义及其工作区。项目主键为空或为零时创建全局规则，其他情况使用项目范围。
     *
     * @param definition 目标规则定义及其项目归属
     * @return 包含持久化主键的规则定义
     */
    @Transactional
    public RuleDefinition createWithContent(RuleDefinition definition) {
        ReservedContentCode.requireAllowed(definition.getRuleCode());
        // 全局规则 projectId 为 0，自动填充 scope
        if (definition.getProjectId() == null || definition.getProjectId() == 0) {
            definition.setProjectId(0L);
            definition.setScope("GLOBAL");
            definition.setProjectCode(null);
            definition.setProjectName(null);
        } else {
            definition.setScope("PROJECT");
            // 填充项目编码和名称
            RuleProject project = projectService.getById(definition.getProjectId());
            if (project == null || !Integer.valueOf(1).equals(project.getStatus())) {
                throw new IllegalArgumentException("所属项目尚未发布或已停用，请先发布项目");
            }
            if (project != null) {
                definition.setProjectCode(project.getProjectCode());
                definition.setProjectName(project.getProjectName());
            }
        }
        definition.setStatus(0);
        definition.setPublishedVersion(null);
        save(definition);
        RuleDefinitionContent content = new RuleDefinitionContent();
        content.setDefinitionId(definition.getId());
        content.setModelJson("{}");
        content.setCompileStatus(0);
        contentMapper.insert(content);

        // 创建时触发一次字段解析，确保规则详情页能正确展示出入参
        fieldAnalyzer.analyzeAndPersist(definition.getId(), "{}", definition.getModelType(), definition.getProjectId());

        return definition;
    }

    /**
     * 按项目主键更新规则资料，同时修正作用域和所属项目的展示信息。
     *
     * @param definition 目标规则定义及其项目归属
     */
    @Transactional
    public void updateWithProjectInfo(RuleDefinition definition) {
        ReservedContentCode.requireAllowed(definition.getRuleCode());
        if (lifecycleService != null && definition.getId() != null) {
            lifecycleService.requireEditableDraft(definition.getId());
        }
        populateProjectInfo(definition);
        updateById(definition);
    }

    /**
     * 依据实际项目主键填充作用域、项目编码与名称，全局规则清理项目展示字段。
     *
     * @param definition 目标规则定义及其项目归属
     */
    private void populateProjectInfo(RuleDefinition definition) {
        if (definition.getProjectId() == null || definition.getProjectId() == 0) {
            definition.setProjectId(0L);
            definition.setScope("GLOBAL");
            definition.setProjectCode(null);
            definition.setProjectName(null);
        } else {
            definition.setScope("PROJECT");
            RuleProject project = projectService.getById(definition.getProjectId());
            if (project != null) {
                definition.setProjectCode(project.getProjectCode());
                definition.setProjectName(project.getProjectName());
            }
        }
    }

    /**
     * 按定义主键清理输入输出字段和接口用例，删除规则定义及工作区内容。
     *
     * @param id 规则定义主键
     */
    @Transactional
    public void deleteWithContent(Long id) {
        inputFieldMapper.delete(new LambdaQueryWrapper<RuleDefinitionInputField>()
                .eq(RuleDefinitionInputField::getDefinitionId, id));
        outputFieldMapper.delete(new LambdaQueryWrapper<RuleDefinitionOutputField>()
                .eq(RuleDefinitionOutputField::getDefinitionId, id));
        apiDocScenarioService.deleteByDefinition(id);
        removeById(id);
        contentMapper.delete(new LambdaQueryWrapper<RuleDefinitionContent>()
                .eq(RuleDefinitionContent::getDefinitionId, id));
    }

    /**
     * 按定义主键读取当前工作区。查看某个历史版本时应改用版本查询。
     *
     * @param definitionId 规则定义主键
     * @return 指定规则的当前设计内容
     */
    public RuleDefinitionContent getContent(Long definitionId) {
        return contentMapper.selectOne(new LambdaQueryWrapper<RuleDefinitionContent>()
                .eq(RuleDefinitionContent::getDefinitionId, definitionId));
    }

    /**
     * 拒绝只提交模型的旧保存入口，调用方需提供带修订和锁版本的保存请求。
     *
     * @param definitionId 规则定义主键
     * @param modelJson 待解析的规则模型 JSON 原文
     */
    public void saveContent(Long definitionId, String modelJson) {
        throw draftContractRequired();
    }

    /**
     * 拒绝无草稿身份和锁版本的旧写入方式，接口配置随完整草稿一起保存。
     *
     * @param definitionId 规则定义主键
     * @param modelJson 待解析的规则模型 JSON 原文
     * @param openApiConfigJson 开放接口请求与响应映射配置 JSON
     */
    public void saveContent(Long definitionId, String modelJson, String openApiConfigJson) {
        throw draftContractRequired();
    }

    /**
     * 保存指定修订并刷新引用这条规则的上级字段。
     *
     * @param request 含定义、修订及锁版本的草稿保存请求
     * @return 最新草稿及编译和字段诊断
     */
    public RuleDraftSaveResponse saveContent(
            RuleDraftSaveRequest request) {
        RuleDraftSaveResponse saved =
                ruleDraftService.save(request);
        refreshParentFields(request.getDefinitionId());
        return saved;
    }

    /**
     * 将当前设计暂存为修订，再刷新引用它的上级规则字段。
     *
     * @param definitionId 规则定义主键
     * @param request 本次暂存的来源、模型副本及接口设置
     * @return 已暂存的修订及下一次编辑所需的锁版本
     */
    @Transactional
    public RuleDraftSaveResponse saveTemporaryDraft(Long definitionId,
            com.hengshucredit.rule.model.dto.RuleDraftSourceRequest request) {
        RuleDraftSaveResponse saved = lifecycleService.saveTemporaryDraft(definitionId, request);
        refreshParentFields(definitionId);
        return saved;
    }

    /**
     * 按历史序号倒序返回这条规则的发布快照。
     *
     * @param definitionId 规则定义主键
     * @return 按发布序号倒序的历史记录
     */
    public List<RuleDefinitionVersion> listVersions(Long definitionId) {
        return versionMapper.selectList(new LambdaQueryWrapper<RuleDefinitionVersion>()
                .eq(RuleDefinitionVersion::getDefinitionId, definitionId)
                .orderByDesc(RuleDefinitionVersion::getVersion));
    }

    @Resource @org.springframework.context.annotation.Lazy private RuleVersionBindingService publishedDesigns;

    /**
     * 供设计器打开历史内容。先查具体快照，不可见时再检查当前有效的业务版本绑定。
     *
     * @param definitionId 规则定义主键
     * @param versionId 不可变发布快照主键
     * @return 可用于恢复设计的快照，无法访问时为空
     */
    public RuleDefinitionVersion getDesignerVersion(Long definitionId,Long versionId) {
        var version=getVersionById(definitionId,versionId);
        return version!=null || publishedDesigns==null ? version : publishedDesigns.designSnapshot(definitionId,versionId);
    }

    /**
     * 按定义主键和快照主键共同定位发布记录，防止取到其他规则的同号版本。
     *
     * @param definitionId 规则定义主键
     * @param versionId 不可变发布快照主键
     * @return 与定义匹配的快照，未找到时为空
     */
    public RuleDefinitionVersion getVersionById(
            Long definitionId, Long versionId) {
        if (definitionId == null || versionId == null) {
            return null;
        }
        RuleDefinitionVersion snapshot = versionMapper.selectById(versionId);
        return snapshot != null
                && definitionId.equals(snapshot.getDefinitionId())
                ? snapshot : null;
    }

    /**
     * 读取指定规则的历史序号所对应的发布快照。
     *
     * @param definitionId 规则定义主键
     * @param version 要查看或恢复的历史版本号
     * @return 匹配的版本快照，未命中时为空
     */
    public RuleDefinitionVersion getVersion(Long definitionId, Integer version) {
        return versionMapper.selectOne(new LambdaQueryWrapper<RuleDefinitionVersion>()
                .eq(RuleDefinitionVersion::getDefinitionId, definitionId)
                .eq(RuleDefinitionVersion::getVersion, version));
    }

    /**
     * 对比同一规则两个历史版本的脚本和设计内容，供控制台展示差异。
     *
     * @param definitionId 规则定义主键
     * @param leftVersion 比较基准版本号
     * @param rightVersion 待比较的版本号
     * @return 双方版本信息及配置和脚本差异
     */
    public Map<String, Object> compareVersions(Long definitionId, Integer leftVersion, Integer rightVersion) {
        RuleDefinitionVersion left = getVersion(definitionId, leftVersion);
        RuleDefinitionVersion right = getVersion(definitionId, rightVersion);
        if (left == null || right == null) {
            throw new IllegalArgumentException("Version not found");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("left", left);
        result.put("right", right);
        result.put("modelJsonChanged", !equalsText(left.getModelJson(), right.getModelJson()));
        result.put("compiledScriptChanged", !equalsText(left.getCompiledScript(), right.getCompiledScript()));
        result.put("openApiConfigChanged", !equalsText(left.getOpenApiConfigJson(), right.getOpenApiConfigJson()));
        return result;
    }

    /**
     * 用选中的历史快照新建草稿并刷新上级规则字段。此操作不直接切换生产版本。
     *
     * @param definitionId 规则定义主键
     * @param version 要查看或恢复的历史版本号
     */
    @Transactional
    public void rollbackToVersion(Long definitionId, Integer version) {
        RuleDefinition definition = getById(definitionId);
        if (definition == null) {
            throw new IllegalArgumentException("Rule not found");
        }
        RuleDefinitionVersion snapshot = getVersion(definitionId, version);
        if (snapshot == null) {
            throw new IllegalArgumentException("Version not found");
        }

        RuleDraftSourceRequest source = new RuleDraftSourceRequest();
        source.setSourceType(RuleDraftSourceType.VERSION);
        source.setSourceId(snapshot.getId());
        lifecycleService.createDraftFromSource(definitionId, source);
        RuleDefinitionContent saved = getContent(definitionId);
        if (saved != null) {
            saved.setCompileMessage("rollback to v" + version);
            contentMapper.updateById(saved);
        }
        refreshParentFields(definitionId);
    }

    /**
     * 按原文比较可空的历史脚本或模型内容。
     *
     * @param left 基准文本
     * @param right 目标文本
     * @return 同为空或字符串相同时为 true
     */
    private boolean equalsText(String left, String right) {
        if (left == null) {
            return right == null;
        }
        return left.equals(right);
    }

    /**
     * 拒绝缺少草稿锁信息的旧字段刷新调用，改由完整草稿保存请求触发结构重算。
     *
     * @param definitionId 规则定义主键
     * @param modelJson 待解析的规则模型 JSON 原文
     * @param modelType 选择规则编译和字段分析方式的设计器类型
     */
    public void refreshFields(Long definitionId, String modelJson, String modelType) {
        throw draftContractRequired();
    }

    /**
     * 保存当前草稿并按模型重新分析输入和输出字段。
     *
     * @param request 含定义、修订及锁版本的草稿保存请求
     * @return 字段刷新后的修订和编译信息
     */
    public RuleDraftSaveResponse refreshFields(
            RuleDraftSaveRequest request) {
        return saveContent(request);
    }

    /**
     * 拒绝直接覆盖已编译脚本的旧入口，调用方须携带草稿主键和锁版本。
     *
     * @param definitionId 规则定义主键
     * @param script 待分析的脚本原文
     */
    @Transactional
    public void saveScript(Long definitionId, String script) {
        throw draftContractRequired();
    }

    /**
     * 将脚本设计内容送入统一草稿流程，不直接切换线上规则。
     *
     * @param request 含定义、修订及锁版本的草稿保存请求
     * @return 保存后的修订及脚本编译结论
     */
    @Transactional
    public RuleDraftSaveResponse saveScript(
            RuleDraftSaveRequest request) {
        return saveContent(request);
    }

    /**
     * 为缺少并发信息的旧保存接口生成明确的治理错误。
     *
     * @return 提示使用完整草稿保存契约的异常
     */
    private RuleGovernanceException draftContractRequired() {
        String code = "DRAFT_SAVE_CONTRACT_REQUIRED";
        String message = "写操作必须显式提供 revisionId、lockVersion 和 modelJson";
        return new RuleGovernanceException(
                400, code, message,
                Collections.singletonList(
                        RuleValidationIssue.error(
                                code, "$", message)));
    }

    /**
     * 根据当前草稿和编辑内容生成带锁版本的保存请求。
     *
     * @param draft 待修改的既有规则草稿
     * @param modelJson 待解析的规则模型 JSON 原文
     * @param openApiConfigJson 开放接口请求与响应映射配置 JSON
     * @param updateOpenApiConfig 是否明确写入接口配置
     * @return 可交给草稿服务处理的写入对象
     */
    private RuleDraftSaveRequest draftRequest(
            RuleRevision draft, String modelJson, String openApiConfigJson,
            boolean updateOpenApiConfig) {
        RuleDraftSaveRequest request = new RuleDraftSaveRequest();
        request.setDefinitionId(draft.getDefinitionId());
        request.setRevisionId(draft.getId());
        request.setLockVersion(draft.getLockVersion());
        request.setModelJson(modelJson);
        request.setOpenApiConfigJson(openApiConfigJson);
        request.setUpdateOpenApiConfig(updateOpenApiConfig);
        return request;
    }

    /**
     * 判断所选规则能否在指定项目中使用，包括项目与全局规则的关联。
     *
     * @param definitionId 规则定义主键
     * @param projectId 当前业务所属项目主键
     * @return 自有或已明确关联的规则返回 true
     */
    public boolean isDefinitionAvailableInProject(Long definitionId, Long projectId) {
        if (definitionId == null || projectId == null) return false;
        RuleDefinition definition = getById(definitionId);
        if (definition == null) return false;
        if (projectId.equals(definition.getProjectId())) return true;
        boolean global = "GLOBAL".equals(definition.getScope())
                || definition.getProjectId() == null
                || definition.getProjectId() == 0L;
        if (!global || projectId == 0L) return global && projectId == 0L;
        Long refCount = refMapper.selectCount(new LambdaQueryWrapper<RuleDefinitionRef>()
                .eq(RuleDefinitionRef::getDefinitionId, definitionId)
                .eq(RuleDefinitionRef::getProjectId, projectId));
        return refCount != null && refCount > 0;
    }

    /**
     * 在当前项目范围中合并自有规则和已关联的全局规则，按需加载字段与关联主键。
     *
     * @param projectId 当前业务所属项目主键
     * @param query 规则分页和可见范围筛选条件
     * @param includeFields 是否一并加载输入输出字段配置
     * @return 项目可用的规则页
     */
    public IPage<RuleDefinition> pageListForProject(Long projectId, RuleQueryDTO query, boolean includeFields) {
        // 路径中的项目限定可用范围。普通查询的 projectId 等值条件会排除已关联的全局规则。
        LambdaQueryWrapper<RuleDefinition> wrapper = buildWrapper(query);
        if (projectId != null && projectId > 0) {
            wrapper.and(w -> w.eq(RuleDefinition::getProjectId, projectId)
                    .or().exists("SELECT 1 FROM rule_definition_ref rdr WHERE rdr.definition_id = rule_definition.id AND rdr.project_id = {0}", projectId));
        }
        wrapper.orderByDesc(RuleDefinition::getCreateTime)
                .orderByDesc(RuleDefinition::getId);
        IPage<RuleDefinition> result = page(new Page<>(query.getPageNumOrDefault(), query.getPageSizeOrDefault()), wrapper);
        if (includeFields) {
            attachFieldMetadata(result.getRecords());
        }
        attachProjectBindings(result.getRecords(), projectId);
        return result;
    }

    /**
     * 按项目和定义主键批量查询关联记录，为全局规则补充绑定标识。
     *
     * @param definitions 当前页可见的规则定义
     * @param projectId 当前业务所属项目主键
     */
    private void attachProjectBindings(List<RuleDefinition> definitions,
                                       Long projectId) {
        if (definitions == null || definitions.isEmpty()
                || projectId == null || projectId <= 0) {
            return;
        }
        List<Long> definitionIds = definitions.stream()
                .filter(definition -> definition != null
                        && "GLOBAL".equals(definition.getScope())
                        && definition.getId() != null)
                .map(RuleDefinition::getId)
                .toList();
        if (definitionIds.isEmpty()) {
            return;
        }
        Map<Long, Long> bindingIds = refMapper.selectList(
                        new LambdaQueryWrapper<RuleDefinitionRef>()
                                .eq(RuleDefinitionRef::getProjectId,
                                        projectId)
                                .in(RuleDefinitionRef::getDefinitionId,
                                        definitionIds))
                .stream()
                .collect(Collectors.toMap(
                        RuleDefinitionRef::getDefinitionId,
                        RuleDefinitionRef::getId,
                        (left, right) -> left));
        definitions.forEach(definition -> definition.setProjectBindingId(
                bindingIds.get(definition.getId())));
    }

    /**
     * 按定义主键批量归集并回填输入与输出字段，避免逐条读取。
     *
     * @param definitions 当前页可见的规则定义
     */
    private void attachFieldMetadata(List<RuleDefinition> definitions) {
        if (definitions == null || definitions.isEmpty()) return;
        List<Long> definitionIds = new ArrayList<>();
        for (RuleDefinition definition : definitions) {
            if (definition != null && definition.getId() != null) definitionIds.add(definition.getId());
        }
        if (definitionIds.isEmpty()) return;

        List<RuleDefinitionInputField> inputFields = inputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleDefinitionInputField>()
                        .in(RuleDefinitionInputField::getDefinitionId, definitionIds)
                        .orderByAsc(RuleDefinitionInputField::getDefinitionId)
                        .orderByAsc(RuleDefinitionInputField::getSortOrder));
        Map<Long, List<RuleDefinitionInputField>> inputsByDefinition = new LinkedHashMap<>();
        for (RuleDefinitionInputField field : inputFields) {
            inputsByDefinition.computeIfAbsent(field.getDefinitionId(), key -> new ArrayList<>()).add(field);
        }

        List<RuleDefinitionOutputField> outputFields = outputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleDefinitionOutputField>()
                        .in(RuleDefinitionOutputField::getDefinitionId, definitionIds)
                        .orderByAsc(RuleDefinitionOutputField::getDefinitionId)
                        .orderByAsc(RuleDefinitionOutputField::getSortOrder));
        Map<Long, List<RuleDefinitionOutputField>> outputsByDefinition = new LinkedHashMap<>();
        for (RuleDefinitionOutputField field : outputFields) {
            outputsByDefinition.computeIfAbsent(field.getDefinitionId(), key -> new ArrayList<>()).add(field);
        }
        for (RuleDefinition definition : definitions) {
            definition.setInputFieldsJson(inputsByDefinition.getOrDefault(definition.getId(), Collections.emptyList()));
            definition.setOutputFieldsJson(outputsByDefinition.getOrDefault(definition.getId(), Collections.emptyList()));
        }
    }

    /**
     * 校验并更新工作区的编辑方式。
     *
     * @param definitionId 规则定义主键
     * @param scriptMode visual 可视化或 script 脚本模式
     */
    public void updateScriptMode(Long definitionId, String scriptMode) {
        if (lifecycleService != null) {
            lifecycleService.requireEditableDraft(definitionId);
        }
        RuleDefinitionContent content = getContent(definitionId);
        if (content != null) {
            content.setScriptMode(scriptMode);
            contentMapper.updateById(content);
        }
    }

    // ========== 规则字段管理 ==========

    /**
     * 查询规则定义并装配输入、输出字段。
     *
     * @param definitionId 规则定义主键
     * @return 带字段配置的详情，规则不存在时为空
     */
    public RuleDefinition getDetail(Long definitionId) {
        RuleDefinition definition = getById(definitionId);
        if (definition == null) return null;

        definition.setInputFieldsJson(inputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleDefinitionInputField>()
                        .eq(RuleDefinitionInputField::getDefinitionId, definitionId)
                        .orderByAsc(RuleDefinitionInputField::getSortOrder)));

        definition.setOutputFieldsJson(outputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleDefinitionOutputField>()
                        .eq(RuleDefinitionOutputField::getDefinitionId, definitionId)
                        .orderByAsc(RuleDefinitionOutputField::getSortOrder)));

        return definition;
    }

    /**
     * 按规则主键加载输入字段及其取值定义。
     *
     * @param definitionId 规则定义主键
     * @return 用于展示与编译的输入字段列表
     */
    public List<RuleDefinitionInputField> listInputFields(Long definitionId) {
        return inputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleDefinitionInputField>()
                        .eq(RuleDefinitionInputField::getDefinitionId, definitionId)
                        .orderByAsc(RuleDefinitionInputField::getSortOrder));
    }

    /**
     * 按规则主键查询已配置的输出映射。
     *
     * @param definitionId 规则定义主键
     * @return 按展示顺序排列的输出字段列表
     */
    public List<RuleDefinitionOutputField> listOutputFields(Long definitionId) {
        return outputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleDefinitionOutputField>()
                        .eq(RuleDefinitionOutputField::getDefinitionId, definitionId)
                        .orderByAsc(RuleDefinitionOutputField::getSortOrder));
    }

    /**
     * 更新规则输入的关联主键、引用类型及校验配置，必要时刷新上级规则。
     *
     * @param fieldId 规则输入字段主键
     * @param field 当前处理的字段定义
     */
    @Transactional
    public void updateInputField(Long fieldId, RuleDefinitionInputField field) {
        RuleDefinitionInputField existing = inputFieldMapper.selectById(fieldId);
        if (existing == null) {
            throw new IllegalArgumentException("输入字段不存在");
        }
        if (lifecycleService != null) {
            lifecycleService.requireEditableDraft(existing.getDefinitionId());
        }
        existing.setVarId(field.getVarId());
        existing.setRefType(field.getRefType());
        existing.setScriptName(field.getScriptName());
        existing.setFieldLabel(field.getFieldLabel());
        existing.setFieldType(field.getFieldType());
        existing.setMissingValue(field.getMissingValue());
        existing.setDefaultValue(field.getDefaultValue());
        existing.setTransformType(field.getTransformType());
        existing.setTransformParams(field.getTransformParams());
        existing.setValidValues(field.getValidValues());
        if (field.getValidationOverride() != null) {
            int override = Integer.valueOf(1).equals(field.getValidationOverride()) ? 1 : 0;
            existing.setValidationOverride(override);
            if (override == 1) {
                RuleDefinition definition = getById(existing.getDefinitionId());
                Long projectId = definition == null ? null : definition.getProjectId();
                existing.setValidationRuleIds(fieldValidationService.validateRuleIds(
                        projectId, field.getValidationRuleIds()));
            } else {
                existing.setValidationRuleIds(null);
            }
        }
        inputFieldMapper.updateById(existing);
        refreshParentFields(existing.getDefinitionId());
    }

    /**
     * 从被调用规则出发刷新依赖它的上层定义，初始化去重集合。
     *
     * @param childDefinitionId 所调用子规则的定义主键
     */
    private void refreshParentFields(Long childDefinitionId) {
        refreshParentFields(childDefinitionId, new LinkedHashSet<Long>());
    }

    /**
     * 递归定位父规则并刷新字段，使用访问集合避免重复更新。
     *
     * @param childDefinitionId 所调用子规则的定义主键
     * @param visited 已处理的节点集合，用于避免重复遍历
     */
    private void refreshParentFields(Long childDefinitionId, Set<Long> visited) {
        if (childDefinitionId == null || contentMapper == null || !visited.add(childDefinitionId)) return;
        List<RuleDefinitionContent> contents = contentMapper.selectList(
                new LambdaQueryWrapper<RuleDefinitionContent>());
        if (contents == null || contents.isEmpty()) return;
        for (RuleDefinitionContent content : contents) {
            if (content == null || content.getDefinitionId() == null
                    || Objects.equals(content.getDefinitionId(), childDefinitionId)
                    || !callsRule(content.getModelJson(), childDefinitionId)) {
                continue;
            }
            RuleDefinition parent = getById(content.getDefinitionId());
            if (parent == null) continue;
            fieldAnalyzer.analyzeAndPersist(parent.getId(), content.getModelJson(),
                    parent.getModelType(), parent.getProjectId());
            refreshParentFields(parent.getId(), visited);
        }
    }

    /**
     * 从模型引用检查是否直接调用给定规则。
     *
     * @param modelJson 待解析的规则模型 JSON 原文
     * @param definitionId 规则定义主键
     * @return 存在对应规则调用时为 true
     */
    private boolean callsRule(String modelJson, Long definitionId) {
        for (RuleCallCycleService.RuleCallRef ref : RuleCallCycleService.collectRuleCallRefs(modelJson)) {
            if (Objects.equals(ref.getRuleId(), definitionId)) return true;
        }
        return false;
    }

    /**
     * 更新规则输出字段的映射，保留目标类型和引用主键。
     *
     * @param fieldId 规则输出字段主键
     * @param field 当前处理的字段定义
     */
    public void updateOutputField(Long fieldId, RuleDefinitionOutputField field) {
        RuleDefinitionOutputField existing = outputFieldMapper.selectById(fieldId);
        if (existing == null) {
            throw new IllegalArgumentException("输出字段不存在");
        }
        if (lifecycleService != null) {
            lifecycleService.requireEditableDraft(existing.getDefinitionId());
        }
        existing.setVarId(field.getVarId());
        existing.setRefType(field.getRefType());
        existing.setScriptName(field.getScriptName());
        existing.setFieldLabel(field.getFieldLabel());
        existing.setFieldType(field.getFieldType());
        existing.setTransformType(field.getTransformType());
        existing.setTransformParams(field.getTransformParams());
        outputFieldMapper.updateById(existing);
    }

    /**
     * 删除指定规则的输入输出字段及关联定义。
     *
     * @param definitionId 规则定义主键
     */
    @Transactional
    public void deleteWithFields(Long definitionId) {
        inputFieldMapper.delete(new LambdaQueryWrapper<RuleDefinitionInputField>()
                .eq(RuleDefinitionInputField::getDefinitionId, definitionId));
        outputFieldMapper.delete(new LambdaQueryWrapper<RuleDefinitionOutputField>()
                .eq(RuleDefinitionOutputField::getDefinitionId, definitionId));
        deleteWithContent(definitionId);
    }



    }
