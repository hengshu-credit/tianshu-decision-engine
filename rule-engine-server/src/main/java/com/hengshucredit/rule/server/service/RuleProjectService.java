package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.dto.ApiDocDTO;
import com.hengshucredit.rule.model.dto.ProjectAuthDTO;
import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.core.trace.TraceIdGenerator;
import com.hengshucredit.rule.model.entity.*;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.artifact.PublishedRuleFieldSnapshotResolver;
import com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService;
import com.hengshucredit.rule.server.openapi.OpenApiContractCodec;
import com.hengshucredit.rule.server.artifact.RuleSchemaService;
import com.hengshucredit.rule.server.mapper.*;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import jakarta.annotation.Resource;
import java.util.*;

/** 管理项目、历史访问令牌与项目接口说明。对外规则契约按已发布制品的字段快照投影，保留同版本的依赖和诊断。 */
@Slf4j
@Service
public class RuleProjectService extends ServiceImpl<RuleProjectMapper, RuleProject> {
    @Resource private com.hengshucredit.rule.server.security.ConsoleProjectAccess consoleProjects;

    @Resource
    private ProjectAuthService projectAuthService;

    /**
     * 在机构调用前检查凭据授予的项目范围，非全局目标还须处于启用状态。
     *
     * @param caller 本次请求的鉴权上下文
     * @param projectId 目标项目主键，零或空表示全局
     * @return 机构是否可以使用该目标项目
     */
    public boolean isInstitutionProjectAvailable(ProjectAuthContext caller, Long projectId) {
        if (!caller.isInstitutionAccess() || !caller.canAccessResourceProject(projectId)) return false;
        if (projectId == null || projectId == 0) return true;
        RuleProject project = getById(projectId);
        return project != null && Integer.valueOf(1).equals(project.getStatus());
    }

    /**
     * 排除已删除项目后按编码、名称、状态和创建时间组合过滤。
     *
     * @param pageNum 从1开始的页码
     * @param pageSize 每页记录数，最大100条
     * @param keyword 可选的检索关键词
     * @param projectCode 项目编码筛选
     * @param projectName 项目名称筛选
     * @param status 待筛选的启用状态
     * @param createBeginTime 创建时间下界
     * @param createEndTime 创建时间上界
     * @return 匹配条件的项目分页数据
     */
    public IPage<RuleProject> pageList(int pageNum, int pageSize, String keyword, String projectCode, String projectName, Integer status, String createBeginTime, String createEndTime) {
        LambdaQueryWrapper<RuleProject> wrapper = new LambdaQueryWrapper<>();
        wrapper.ne(RuleProject::getStatus, -1);
        // 关键字搜索（模糊匹配编码或名称）
        if (keyword != null && !keyword.isEmpty()) {
            wrapper.and(w -> w
                    .like(RuleProject::getProjectCode, keyword)
                    .or()
                    .like(RuleProject::getProjectName, keyword));
        }
        // 项目编码精确匹配
        if (projectCode != null && !projectCode.isEmpty()) {
            wrapper.like(RuleProject::getProjectCode, projectCode);
        }
        // 项目名称模糊匹配
        if (projectName != null && !projectName.isEmpty()) {
            wrapper.like(RuleProject::getProjectName, projectName);
        }
        // 启用状态筛选
        if (status != null) {
            wrapper.eq(RuleProject::getStatus, status);
        }
        // 创建时间范围
        if (createBeginTime != null && !createBeginTime.isEmpty()) {
            wrapper.ge(RuleProject::getCreateTime, createBeginTime + " 00:00:00");
        }
        if (createEndTime != null && !createEndTime.isEmpty()) {
            wrapper.le(RuleProject::getCreateTime, createEndTime + " 23:59:59");
        }
        wrapper.orderByDesc(RuleProject::getCreateTime);
        return page(new Page<>(pageNum, pageSize), wrapper);
    }
    
    /**
     * 新建项目并为创建者补充项目访问权，生成追踪范围码并通过凭据服务保存访问令牌。
     *
     * @param project 已填写编码和名称的项目实体
     * @return 新项目的原始访问令牌，调用方应按凭据保护
     */
    @Transactional
    public String createProjectWithToken(RuleProject project) {
        ReservedContentCode.requireAllowed(project.getProjectCode());
        // 生成UUID Token
        String token = UUID.randomUUID().toString().replace("-", "");
        
        // Token 仅保存到加密鉴权配置，旧字段保持为空
        project.setAccessToken(null);
        
        // 保存项目
        save(project);
        if (consoleProjects != null) consoleProjects.grantCreatedProject(project.getId());
        project.setTraceScopeCode(TraceIdGenerator.projectScopeCode(project.getId()));
        updateById(project);
        projectAuthService.saveLegacyToken(project, token);
        
        log.info("Created project with access token: {}", project.getProjectCode());
        return token;
    }
    
    /**
     * 通过项目鉴权服务验证历史令牌后按返回的项目主键加载配置。
     *
     * @param token 待核对的历史项目访问令牌
     * @return 验证成功的项目，无效或空令牌返回空
     */
    public RuleProject validateToken(String token) {
        if (!StringUtils.hasText(token)) {
            return null;
        }
        
        ProjectAuthContext context = projectAuthService.authenticateLegacyToken(token);
        if (context == null) {
            log.warn("Token not found for any project");
            return null;
        }
        return getById(context.getProjectId());
    }
    
    /**
     * 在管理列表中只展示现有项目令牌的遮蔽形式。
     *
     * @param projectId 目标项目主键
     * @return 已脱敏的访问令牌
     */
    public String getMaskedToken(Long projectId) {
        return maskToken(projectAuthService.getLegacyToken(projectId));
    }

    /**
     * 由完成登录及查看授权的调用方获取项目完整凭据，返回内容不得写入日志。
     *
     * @param projectId 目标项目主键
     * @return 凭据服务恢复的完整历史令牌
     */
    public String getFullToken(Long projectId) {
        return projectAuthService.getLegacyToken(projectId);
    }

    /**
     * 生成替换令牌，找到对应项目时交给凭据服务更新，支持原令牌停用后重新生成。
     *
     * @param projectId 目标项目主键
     * @return 本次生成的新令牌
     */
    @Transactional
    public String regenerateToken(Long projectId) {
        String newToken = UUID.randomUUID().toString().replace("-", "");
        RuleProject project = getById(projectId);
        if (project != null) {
            projectAuthService.saveLegacyToken(project, newToken);
        }
        return newToken;
    }

    /**
     * 兼容历史调用入口，先尝试令牌校验，未命中时再按启用项目编码查询。
     *
     * @param tokenOrCode 历史访问令牌或项目编码
     * @return 匹配的项目，找不到时为空
     */
    public RuleProject validateTokenOrCode(String tokenOrCode) {
        if (!StringUtils.hasText(tokenOrCode)) {
            return null;
        }
        RuleProject project = validateToken(tokenOrCode);
        if (project != null) {
            return project;
        }
        // 尝试按 projectCode 匹配
        LambdaQueryWrapper<RuleProject> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(RuleProject::getProjectCode, tokenOrCode)
               .eq(RuleProject::getStatus, 1);
        return getOne(wrapper);
    }
    
    /**
     * 为控制台遮蔽令牌中段，空值或短令牌使用固定掩码。
     *
     * @param token 待核对的历史项目访问令牌
     * @return 可展示的脱敏文本
     */
    private String maskToken(String token) {
        if (!StringUtils.hasText(token) || token.length() < 8) {
            return "****";
        }
        return token.substring(0, 4) + "****" + token.substring(token.length() - 4);
    }

    @Resource
    private com.hengshucredit.rule.server.mapper.RuleDefinitionMapper definitionMapper;

    @Resource
    private com.hengshucredit.rule.server.mapper.RuleDefinitionContentMapper contentMapper;

    @Resource
    private com.hengshucredit.rule.server.mapper.RuleVariableMapper variableMapper;

    @Resource
    private com.hengshucredit.rule.server.mapper.RuleDataObjectMapper dataObjectMapper;

    @Resource
    private com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper fieldMapper;

    @Resource
    private com.hengshucredit.rule.server.mapper.RuleFunctionMapper functionMapper;

    @Resource
    private RuleDefinitionInputFieldMapper inputFieldMapper;

    @Resource
    private RuleDefinitionOutputFieldMapper outputFieldMapper;

    @Resource
    private RuleModelVarParser ruleModelVarParser;

    @Resource
    private RuleApiDocScenarioService apiDocScenarioService;

    @Resource
    private RuleExperimentMapper experimentMapper;

    @Resource
    @org.springframework.context.annotation.Lazy
    private RuleExperimentService experimentService;

    @Resource
    private RulePublishedMapper publishedMapper;

    @Resource
    private PublishedRuleFieldSnapshotResolver publishedFieldSnapshotResolver;

    @Resource
    private ArtifactRuntimeSnapshotService artifactRuntimeSnapshotService;

    @Resource
    @org.springframework.context.annotation.Lazy
    private RuleFieldAnalyzer ruleFieldAnalyzer;

    /**
     * 汇集项目的鉴权方式、已发布规则契约和可见资源，生成对外接口说明。
     *
     * @param projectId 目标项目主键
     * @return 当前项目可导出的接口资料
     */
    public ApiDocDTO exportApiDoc(Long projectId) {
        ApiDocDTO doc = new ApiDocDTO();

        // 项目信息
        RuleProject project = getById(projectId);
        if (project == null) {
            return doc;
        }
        ApiDocDTO.ProjectInfo projectInfo = new ApiDocDTO.ProjectInfo();
        projectInfo.setId(project.getId());
        projectInfo.setProjectCode(project.getProjectCode());
        projectInfo.setProjectName(project.getProjectName());
        projectInfo.setDescription(project.getDescription());
        projectInfo.setStatus(project.getStatus());
        doc.setProject(projectInfo);

        List<ApiDocDTO.AuthenticationInfo> authenticationInfos = new ArrayList<>();
        List<ProjectAuthDTO> authentications = projectAuthService.listAuths(projectId);
        if (authentications != null) {
            for (ProjectAuthDTO authentication : authentications) {
                if (authentication == null || !Integer.valueOf(1).equals(authentication.getStatus())) continue;
                ApiDocDTO.AuthenticationInfo info = new ApiDocDTO.AuthenticationInfo();
                info.setAuthName(authentication.getAuthName());
                info.setAuthType(authentication.getAuthType());
                info.setPlacement(authentication.getPlacement());
                info.setParameterName(authentication.getParameterName());
                info.setTokenTtlSeconds(authentication.getTokenTtlSeconds());
                info.setTokenGraceSeconds(authentication.getTokenGraceSeconds());
                authenticationInfos.add(info);
            }
        }
        doc.setAuthentications(authenticationInfos);

        // ========== 1. 先构建变量列表和 Map ==========
        List<RuleVariable> variables = variableMapper.selectList(
                new LambdaQueryWrapper<RuleVariable>()
                        .and(w -> w
                                .eq(RuleVariable::getScope, "GLOBAL")
                                .or()
                                .eq(RuleVariable::getScope, "PROJECT")
                                .eq(RuleVariable::getProjectId, projectId))
                        .eq(RuleVariable::getStatus, 1)
                        .orderByAsc(RuleVariable::getSortOrder));
        List<ApiDocDTO.VariableInfo> varInfos = new ArrayList<>();
        java.util.Map<String, ApiDocDTO.VariableInfo> varCodeMap = new java.util.HashMap<>();
        java.util.Map<Long, ApiDocDTO.VariableInfo> varIdMap = new java.util.HashMap<>();
        for (RuleVariable var : variables) {
            ApiDocDTO.VariableInfo varInfo = new ApiDocDTO.VariableInfo();
            varInfo.setId(var.getId());
            varInfo.setVarCode(var.getVarCode());
            varInfo.setVarLabel(var.getVarLabel());
            varInfo.setVarType(var.getVarType());
            varInfo.setVarTypeLabel(getVarTypeLabel(var.getVarType()));
            varInfo.setVarSource(var.getVarSource());
            varInfo.setVarSourceLabel(getVarSourceLabel(var.getVarSource()));
            varInfo.setDefaultValue(var.getDefaultValue());
            varInfo.setValueRange(var.getValueRange());
            varInfo.setExampleValue(var.getExampleValue());
            varInfo.setDescription(var.getDescription());
            varInfo.setScriptName(var.getScriptName());
            varInfos.add(varInfo);
            varIdMap.put(var.getId(), varInfo);
            varCodeMap.put(var.getVarCode(), varInfo);
            if (var.getScriptName() != null && !var.getScriptName().trim().isEmpty()) {
                varCodeMap.put(var.getScriptName(), varInfo);
            }
        }
        doc.setVariables(varInfos);

        // ========== 2. 构建数据对象列表和 Map ==========
        List<RuleDataObject> dataObjects = dataObjectMapper.selectList(
                new LambdaQueryWrapper<RuleDataObject>()
                        .and(w -> w
                                .eq(RuleDataObject::getScope, "GLOBAL")
                                .or()
                                .eq(RuleDataObject::getScope, "PROJECT")
                                .eq(RuleDataObject::getProjectId, projectId))
                        .eq(RuleDataObject::getStatus, 1)
                        .orderByAsc(RuleDataObject::getCreateTime));
        List<ApiDocDTO.DataObjectInfo> doInfos = new ArrayList<>();
        java.util.Map<Long, ApiDocDTO.DataObjectInfo> dataObjectIdMap = new java.util.HashMap<>();
        java.util.Map<Long, RuleDataObjectField> dataObjectFieldIdMap = new java.util.HashMap<>();
        for (RuleDataObject obj : dataObjects) {
            ApiDocDTO.DataObjectInfo doInfo = new ApiDocDTO.DataObjectInfo();
            doInfo.setId(obj.getId());
            doInfo.setObjectCode(obj.getObjectCode());
            doInfo.setObjectLabel(obj.getObjectLabel());
            doInfo.setObjectType(obj.getObjectType());
            doInfo.setObjectTypeLabel(getObjectTypeLabel(obj.getObjectType()));
            doInfo.setSourceType(obj.getSourceType());
            doInfo.setSourceTypeLabel(getSourceTypeLabel(obj.getSourceType()));
            doInfo.setScriptName(obj.getScriptName());

            // 获取字段列表
            List<RuleDataObjectField> fields = fieldMapper.selectList(
                    new LambdaQueryWrapper<RuleDataObjectField>()
                            .eq(RuleDataObjectField::getObjectId, obj.getId())
                            .eq(RuleDataObjectField::getStatus, 1)
                            .orderByAsc(RuleDataObjectField::getSortOrder));
            List<ApiDocDTO.FieldInfo> fieldInfos = new ArrayList<>();
            for (RuleDataObjectField field : fields) {
                dataObjectFieldIdMap.put(field.getId(), field);
                ApiDocDTO.FieldInfo fieldInfo = new ApiDocDTO.FieldInfo();
                fieldInfo.setId(field.getId());
                fieldInfo.setVarCode(field.getVarCode());
                fieldInfo.setVarLabel(field.getVarLabel());
                fieldInfo.setVarType(field.getVarType());
                fieldInfo.setVarTypeLabel(getVarTypeLabel(field.getVarType()));
                fieldInfo.setScriptName(field.getScriptName());
                fieldInfo.setRefObjectCode(field.getRefObjectCode());
                fieldInfo.setParentVarCode(field.getParentFieldId() != null ? getParentVarCode(field.getParentFieldId()) : null);
                fieldInfos.add(fieldInfo);
            }
            doInfo.setFields(fieldInfos);
            doInfos.add(doInfo);
            dataObjectIdMap.put(obj.getId(), doInfo);
        }
        doc.setDataObjects(doInfos);

        // ========== 3. 处理规则列表 ==========
        LambdaQueryWrapper<RuleDefinition> definitionWrapper = new LambdaQueryWrapper<RuleDefinition>()
                .eq(RuleDefinition::getStatus, 1);
        appendProjectRuleScope(definitionWrapper, projectId);
        definitionWrapper.orderByDesc(RuleDefinition::getCreateTime);
        List<RuleDefinition> definitions = definitionMapper.selectList(definitionWrapper);
        Map<Long, RulePublished> publishedByDefinition = null;
        if (publishedMapper != null) {
            publishedByDefinition = new LinkedHashMap<>();
            List<RulePublished> publishedRows = publishedMapper.selectList(
                    new LambdaQueryWrapper<RulePublished>().eq(RulePublished::getStatus, 1));
            for (RulePublished published : publishedRows == null ? Collections.<RulePublished>emptyList() : publishedRows) {
                if (published != null && published.getDefinitionId() != null) {
                    publishedByDefinition.put(published.getDefinitionId(), published);
                }
            }
        }
        List<ApiDocDTO.RuleInfo> ruleInfos = new ArrayList<>();
        for (RuleDefinition def : definitions) {
            RulePublished published = publishedByDefinition == null ? null : publishedByDefinition.get(def.getId());
            // In production the export must describe executable published assets only.
            // A null mapper is retained solely for lightweight legacy unit fixtures.
            if (publishedByDefinition != null && published == null) continue;
            ApiDocDTO.RuleInfo ruleInfo = new ApiDocDTO.RuleInfo();
            ruleInfo.setId(def.getId());
            ruleInfo.setRuleCode(def.getRuleCode());
            ruleInfo.setRuleName(def.getRuleName());
            ruleInfo.setModelType(def.getModelType());
            ruleInfo.setModelTypeLabel(getModelTypeLabel(def.getModelType()));
            ruleInfo.setDescription(def.getDescription());
            ruleInfo.setCurrentVersion(def.getCurrentVersion());
            ruleInfo.setPublishedVersion(def.getPublishedVersion());
            if (published != null) {
                ruleInfo.setPublishedVersion(published.getVersion());
                ruleInfo.setPublishedRevisionId(published.getRevisionId());
                ruleInfo.setPublishedArtifactDigest(published.getArtifactDigest());
                ruleInfo.setOpenApiEnabled(openApiEnabled(published.getOpenApiConfigJson()));
                ruleInfo.setOpenApiContract(openApiContractProjection(published.getOpenApiConfigJson()));
            }
            ruleInfo.setStatus(def.getStatus());
            ruleInfo.setStatusLabel(getStatusLabel(def.getStatus()));

            if (published != null && publishedFieldSnapshotResolver != null) {
                populatePublishedContract(ruleInfo, published, projectId, varIdMap, dataObjectIdMap,
                        dataObjectFieldIdMap);
            } else {
            // Legacy fixture path: only used when no published mapper/snapshot resolver is available.
            // Production exports always enter the immutable published contract path above.

            // 获取模型JSON
            RuleDefinitionContent content = contentMapper.selectOne(
                    new LambdaQueryWrapper<RuleDefinitionContent>()
                            .eq(RuleDefinitionContent::getDefinitionId, def.getId()));
            String modelJson = null;
            if (content != null) {
                modelJson = content.getModelJson();
            }

            // 解析模型的出入参变量代码
            RuleModelVarParser.ParseResult parseResult = ruleModelVarParser.parse(modelJson, def.getModelType());
            Set<String> inputCodes = parseResult.getInputCodes();
            Set<String> outputCodes = parseResult.getOutputCodes();
            List<RuleDefinitionInputField> persistedInputFields = inputFieldMapper.selectList(
                    new LambdaQueryWrapper<RuleDefinitionInputField>()
                            .eq(RuleDefinitionInputField::getDefinitionId, def.getId())
                            .orderByAsc(RuleDefinitionInputField::getSortOrder));
            boolean resolvedInputs = ruleFieldAnalyzer != null && modelJson != null && !modelJson.isBlank();
            if (resolvedInputs) {
                persistedInputFields = ruleFieldAnalyzer.resolveFields(def.getId(), modelJson,
                        def.getModelType(), projectId).getInputFields();
            }
            if (persistedInputFields != null && (resolvedInputs || !persistedInputFields.isEmpty())) {
                inputCodes = new LinkedHashSet<>();
                for (RuleDefinitionInputField field : persistedInputFields) {
                    ApiDocDTO.VariableInfo fieldInfo = toVariableInfo(field, varCodeMap);
                    addFieldCodes(inputCodes, field.getScriptName(), field.getFieldName());
                    putFieldInfo(varCodeMap, field.getScriptName(), fieldInfo);
                    putFieldInfo(varCodeMap, field.getFieldName(), fieldInfo);
                }
            }
            List<RuleDefinitionOutputField> persistedOutputFields = outputFieldMapper.selectList(
                    new LambdaQueryWrapper<RuleDefinitionOutputField>()
                            .eq(RuleDefinitionOutputField::getDefinitionId, def.getId())
                            .orderByAsc(RuleDefinitionOutputField::getSortOrder));
            if (persistedOutputFields != null && !persistedOutputFields.isEmpty()) {
                outputCodes = new LinkedHashSet<>();
                for (RuleDefinitionOutputField field : persistedOutputFields) {
                    ApiDocDTO.VariableInfo fieldInfo = toVariableInfo(field, varCodeMap);
                    addFieldCodes(outputCodes, field.getScriptName(), field.getFieldName());
                    putFieldInfo(varCodeMap, field.getScriptName(), fieldInfo);
                    putFieldInfo(varCodeMap, field.getFieldName(), fieldInfo);
                }
            }

            // 根据代码匹配完整的变量信息（输入）
            List<ApiDocDTO.VariableInfo> inputVars = new ArrayList<>();
            for (String code : inputCodes) {
                ApiDocDTO.VariableInfo vi = varCodeMap.get(code);
                if (vi != null) {
                    inputVars.add(vi);
                }
            }
            ruleInfo.setInputVariables(inputVars);

            // 根据代码匹配完整的变量信息（输出）
            List<ApiDocDTO.VariableInfo> outputVars = new ArrayList<>();
            for (String code : outputCodes) {
                ApiDocDTO.VariableInfo vi = varCodeMap.get(code);
                if (vi != null) {
                    outputVars.add(vi);
                }
            }
            ruleInfo.setOutputVariables(outputVars);

            // 根据变量代码推断输入/输出数据对象
            List<ApiDocDTO.DataObjectInfo> inputDOs = new ArrayList<>();
            List<ApiDocDTO.DataObjectInfo> outputDOs = new ArrayList<>();
            for (ApiDocDTO.DataObjectInfo doi : doInfos) {
                String objType = doi.getObjectType();
                if ("INPUT".equals(objType) || "INOUT".equals(objType)) {
                    boolean hasInputField = false;
                    boolean hasOutputField = false;
                    List<ApiDocDTO.FieldInfo> fields = doi.getFields();
                    if (fields != null) {
                        for (ApiDocDTO.FieldInfo f : fields) {
                            if (inputCodes.contains(f.getVarCode())) hasInputField = true;
                            if (outputCodes.contains(f.getVarCode())) hasOutputField = true;
                        }
                    }
                    if (hasInputField) inputDOs.add(doi);
                    if (hasOutputField) outputDOs.add(doi);
                } else if ("OUTPUT".equals(objType) || "INOUT".equals(objType)) {
                    boolean hasOutputField = false;
                    List<ApiDocDTO.FieldInfo> fields = doi.getFields();
                    if (fields != null) {
                        for (ApiDocDTO.FieldInfo f : fields) {
                            if (outputCodes.contains(f.getVarCode())) hasOutputField = true;
                        }
                    }
                    if (hasOutputField) outputDOs.add(doi);
                }
            }
            ruleInfo.setInputDataObjects(inputDOs);
            ruleInfo.setOutputDataObjects(outputDOs);
            }

            List<ApiDocDTO.ScenarioInfo> scenarioInfos = new ArrayList<>();
            List<RuleApiDocScenario> scenarios = apiDocScenarioService.listExportable(
                    def.getId(), def.getPublishedVersion(),
                    published == null ? null : published.getRevisionId(),
                    published == null ? null : published.getArtifactDigest());
            if (scenarios != null) {
                for (RuleApiDocScenario scenario : scenarios) {
                    ApiDocDTO.ScenarioInfo scenarioInfo = new ApiDocDTO.ScenarioInfo();
                    scenarioInfo.setId(scenario.getId());
                    scenarioInfo.setScenarioName(scenario.getScenarioName());
                    scenarioInfo.setDescription(scenario.getDescription());
                    scenarioInfo.setRequestJson(scenario.getRequestJson());
                    scenarioInfo.setResponseJson(scenario.getResponseJson());
                    scenarioInfo.setOuterCode(scenario.getOuterCode());
                    scenarioInfo.setBusinessCodePath(scenario.getBusinessCodePath());
                    scenarioInfo.setBusinessCode(scenario.getBusinessCode());
                    scenarioInfo.setSortOrder(scenario.getSortOrder());
                    scenarioInfo.setRevisionId(scenario.getRevisionId());
                    scenarioInfo.setArtifactDigest(scenario.getArtifactDigest());
                    scenarioInfos.add(scenarioInfo);
                }
            }
            ruleInfo.setScenarios(scenarioInfos);

            ruleInfos.add(ruleInfo);
        }
        doc.setRules(ruleInfos);

        // 自定义函数列表
        List<RuleFunction> functions = functionMapper.selectList(
                new LambdaQueryWrapper<RuleFunction>()
                        .and(w -> w
                                .eq(RuleFunction::getScope, "GLOBAL")
                                .or()
                                .eq(RuleFunction::getScope, "PROJECT")
                                .eq(RuleFunction::getProjectId, projectId))
                        .eq(RuleFunction::getStatus, 1)
                        .orderByAsc(RuleFunction::getCreateTime));
        List<ApiDocDTO.FunctionInfo> funcInfos = new ArrayList<>();
        for (RuleFunction func : functions) {
            ApiDocDTO.FunctionInfo funcInfo = new ApiDocDTO.FunctionInfo();
            funcInfo.setId(func.getId());
            funcInfo.setFuncCode(func.getFuncCode());
            funcInfo.setFuncName(func.getFuncName());
            funcInfo.setDescription(func.getDescription());
            funcInfo.setParamsJson(func.getParamsJson());
            funcInfo.setReturnType(func.getReturnType());
            funcInfo.setImplType(func.getImplType());
            funcInfo.setImplTypeLabel(getImplTypeLabel(func.getImplType()));
            funcInfos.add(funcInfo);
        }
        doc.setFunctions(funcInfos);
        doc.setExperiments(exportExperiments(projectId, varIdMap, dataObjectFieldIdMap));

        return doc;
    }

    /**
     * 补充实验路由和测试字段，按请求来源筛选可供调用方填写的参数。
     *
     * @param projectId 目标项目主键
     * @param variables 按变量主键保存的展示信息
     * @param objectFields 按对象字段主键保存的展示信息
     * @return 项目下实验的接口条目列表
     */
    private List<ApiDocDTO.ExperimentInfo> exportExperiments(Long projectId, Map<Long, ApiDocDTO.VariableInfo> variables,
                                                            Map<Long, RuleDataObjectField> objectFields) {
        List<RuleExperiment> experiments = experimentMapper.selectList(new LambdaQueryWrapper<RuleExperiment>()
                .eq(RuleExperiment::getProjectId, projectId).eq(RuleExperiment::getStatus, 1)
                .orderByAsc(RuleExperiment::getExperimentCode));
        List<ApiDocDTO.ExperimentInfo> result = new ArrayList<>();
        for (RuleExperiment experiment : experiments) {
            ApiDocDTO.ExperimentInfo info = new ApiDocDTO.ExperimentInfo();
            info.setExperimentCode(experiment.getExperimentCode());
            info.setExperimentName(experiment.getExperimentName());
            info.setDescription(experiment.getDescription());
            info.setRoutingMode(experiment.getRoutingMode());
            info.setRoutingErrorPolicy(Objects.requireNonNullElse(experiment.getRoutingErrorPolicy(), "FALLBACK"));
            try {
                var fields = experimentService.resolveTestFields(experiment.getId()).getInputFields();
                info.setInputVariables(fields.stream().filter(field -> isPublishedRequestField(field, variables))
                        .map(field -> toFrozenInputInfo(field, variables, objectFields)).toList());
                info.setInputFieldsAvailable(true);
            } catch (IllegalArgumentException | IllegalStateException unavailable) {
                // 某组的绑定版本或字段快照不可用时，只标记该实验。
                log.warn("Experiment {} input fields unavailable for API export", experiment.getId(), unavailable);
                info.setInputVariables(List.of());
            }
            result.add(info);
        }
        return result;
    }

    /**
     * 为项目规则查询同时纳入直属规则和已关联规则，全局查询仅选全局定义。
     *
     * @param wrapper 待加入范围条件的规则查询
     * @param projectId 项目主键，非正数或空表示全局
     */
    private void appendProjectRuleScope(LambdaQueryWrapper<RuleDefinition> wrapper, Long projectId) {
        if (projectId != null && projectId > 0) {
            wrapper.and(w -> w.eq(RuleDefinition::getProjectId, projectId)
                    .or()
                    .exists("SELECT 1 FROM rule_definition_ref rdr WHERE rdr.definition_id = rule_definition.id AND rdr.project_id = " + projectId));
        } else {
            wrapper.eq(RuleDefinition::getProjectId, 0L);
        }
    }

    /**
     * 按已发布制品的字段和依赖快照投影对外契约，校验失败时返回诊断。禁止用工作稿或名称回查覆盖历史配置。
     *
     * @param ruleInfo 接收契约和可信度诊断的规则条目
     * @param published 生效的规则发布记录
     * @param projectId 目标项目主键
     * @param variableById 按稳定主键索引的变量资料
     * @param dataObjectById 按对象主键索引的数据对象资料
     * @param dataObjectFieldById 按字段主键索引的数据对象成员
     */
    private void populatePublishedContract(ApiDocDTO.RuleInfo ruleInfo, RulePublished published,
                                           Long projectId,
                                           Map<Long, ApiDocDTO.VariableInfo> variableById,
                                           Map<Long, ApiDocDTO.DataObjectInfo> dataObjectById,
                                           Map<Long, RuleDataObjectField> dataObjectFieldById) {
        RuleFieldAnalyzer.ResolvedFields resolved = publishedFieldSnapshotResolver.resolve(published);
        List<String> diagnostics = new ArrayList<>();
        if (resolved.getDiagnostics() != null) {
            resolved.getDiagnostics().forEach(issue -> {
                if (issue != null) {
                    String text = issue.getMessage();
                    diagnostics.add((issue.getCode() == null ? "" : issue.getCode() + ": ")
                            + (text == null ? "字段快照校验失败" : text));
                }
            });
        }
        if (!diagnostics.isEmpty()) {
            ruleInfo.setSchemaTrust("UNVERIFIED");
            ruleInfo.setSchemaDiagnostics(diagnostics);
            ruleInfo.setInputVariables(Collections.emptyList());
            ruleInfo.setOutputVariables(Collections.emptyList());
            ruleInfo.setInputDataObjects(Collections.emptyList());
            ruleInfo.setOutputDataObjects(Collections.emptyList());
            ruleInfo.setInputSchema(Collections.emptyMap());
            ruleInfo.setOutputSchema(Collections.emptyMap());
            return;
        }

        Map<Long, ApiDocDTO.VariableInfo> frozenVariableById = variableById;
        Map<Long, RuleDataObjectField> frozenDataObjectFieldById = dataObjectFieldById;
        if (artifactRuntimeSnapshotService != null) {
            try {
                ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot = artifactRuntimeSnapshotService.load(
                        published.getArtifactId(), published.getDefinitionId(), projectId);
                frozenVariableById = new LinkedHashMap<>();
                for (RuleVariable variable : snapshot.getVariables()) {
                    if (variable != null && variable.getId() != null) {
                        frozenVariableById.put(variable.getId(), toVariableInfo(variable));
                    }
                }
                frozenDataObjectFieldById = new LinkedHashMap<>();
                for (RuleDataObjectField field : snapshot.getDataObjectFields()) {
                    if (field != null && field.getId() != null) {
                        frozenDataObjectFieldById.put(field.getId(), field);
                    }
                }
            } catch (RuntimeException e) {
                ruleInfo.setSchemaTrust("UNVERIFIED");
                ruleInfo.setSchemaDiagnostics(Collections.singletonList(
                        "ARTIFACT_SNAPSHOT_INVALID: " + (e.getMessage() == null
                                ? "已发布制品依赖快照无法加载" : e.getMessage())));
                ruleInfo.setInputVariables(Collections.emptyList());
                ruleInfo.setOutputVariables(Collections.emptyList());
                ruleInfo.setInputDataObjects(Collections.emptyList());
                ruleInfo.setOutputDataObjects(Collections.emptyList());
                ruleInfo.setInputSchema(Collections.emptyMap());
                ruleInfo.setOutputSchema(Collections.emptyMap());
                return;
            }
        }

        for (RuleDefinitionInputField field : resolved.getInputFields()) {
            if (missingFrozenReference(field.getRefType(), field.getVarId(),
                    frozenVariableById, frozenDataObjectFieldById)) {
                diagnostics.add("FROZEN_REFERENCE_MISSING: 输入字段引用未包含在制品依赖快照中: "
                        + field.getRefType() + ":" + field.getVarId());
            }
        }
        for (RuleDefinitionOutputField field : resolved.getOutputFields()) {
            if (missingFrozenReference(field.getRefType(), field.getVarId(),
                    frozenVariableById, frozenDataObjectFieldById)) {
                diagnostics.add("FROZEN_REFERENCE_MISSING: 输出字段引用未包含在制品依赖快照中: "
                        + field.getRefType() + ":" + field.getVarId());
            }
        }
        if (!diagnostics.isEmpty()) {
            ruleInfo.setSchemaTrust("UNVERIFIED");
            ruleInfo.setSchemaDiagnostics(diagnostics);
            ruleInfo.setInputVariables(Collections.emptyList());
            ruleInfo.setOutputVariables(Collections.emptyList());
            ruleInfo.setInputDataObjects(Collections.emptyList());
            ruleInfo.setOutputDataObjects(Collections.emptyList());
            ruleInfo.setInputSchema(Collections.emptyMap());
            ruleInfo.setOutputSchema(Collections.emptyMap());
            return;
        }

        List<RuleDefinitionInputField> requestFields = new ArrayList<>();
        for (RuleDefinitionInputField field : resolved.getInputFields()) {
            if (isPublishedRequestField(field, frozenVariableById)) {
                requestFields.add(field);
            }
        }
        List<RuleDefinitionOutputField> responseFields = new ArrayList<>();
        for (RuleDefinitionOutputField field : resolved.getOutputFields()) {
            if (field != null && !resolved.isLocalOutput(field)) {
                responseFields.add(field);
            }
        }

        List<ApiDocDTO.VariableInfo> inputs = new ArrayList<>();
        List<ApiDocDTO.VariableInfo> outputs = new ArrayList<>();
        Set<Long> inputObjectIds = new LinkedHashSet<>();
        Set<Long> outputObjectIds = new LinkedHashSet<>();
        for (RuleDefinitionInputField field : requestFields) {
            inputs.add(toFrozenInputInfo(field, frozenVariableById, frozenDataObjectFieldById));
            Long objectId = objectId(field, frozenDataObjectFieldById);
            if (objectId != null) inputObjectIds.add(objectId);
        }
        for (RuleDefinitionOutputField field : responseFields) {
            outputs.add(toFrozenOutputInfo(field, frozenVariableById, frozenDataObjectFieldById));
            Long objectId = objectId(field, frozenDataObjectFieldById);
            if (objectId != null) outputObjectIds.add(objectId);
        }
        RuleSchemaService schemaService = new RuleSchemaService();
        RuleSchemaService.SchemaSnapshot schemas = schemaService.build(requestFields, responseFields);
        ruleInfo.setSchemaTrust("VERIFIED");
        ruleInfo.setSchemaDiagnostics(Collections.emptyList());
        ruleInfo.setInputVariables(inputs);
        ruleInfo.setOutputVariables(outputs);
        ruleInfo.setInputSchema(schemas.getInputSchema());
        ruleInfo.setOutputSchema(schemas.getOutputSchema());
        ruleInfo.setInputDataObjects(selectDataObjects(inputObjectIds, dataObjectById));
        ruleInfo.setOutputDataObjects(selectDataObjects(outputObjectIds, dataObjectById));
    }

    /**
     * 识别应由接口调用方填写的数据对象字段和输入来源变量。
     *
     * @param field 待投影的规则字段
     * @param variableById 按稳定主键索引的变量资料
     * @return 是否应在请求字段中展示
     */
    private boolean isPublishedRequestField(RuleDefinitionInputField field,
                                             Map<Long, ApiDocDTO.VariableInfo> variableById) {
        if (field == null || field.getVarId() == null || field.getRefType() == null) return false;
        if ("DATA_OBJECT".equalsIgnoreCase(field.getRefType())) return true;
        if (!"VARIABLE".equalsIgnoreCase(field.getRefType())) return false;
        ApiDocDTO.VariableInfo variable = variableById.get(field.getVarId());
        return variable != null && "INPUT".equalsIgnoreCase(variable.getVarSource());
    }

    /**
     * 按类型和主键核对变量、常量或对象成员是否存在于冻结依赖中。
     *
     * @param refType 资源引用类型
     * @param refId 引用主键
     * @param variableById 按稳定主键索引的变量资料
     * @param dataObjectFieldById 按字段主键索引的数据对象成员
     * @return 指定引用是否缺少可核对的冻结对象
     */
    private boolean missingFrozenReference(String refType, Long refId,
                                           Map<Long, ApiDocDTO.VariableInfo> variableById,
                                           Map<Long, RuleDataObjectField> dataObjectFieldById) {
        if (refType == null || refId == null) return false;
        if ("VARIABLE".equalsIgnoreCase(refType) || "CONSTANT".equalsIgnoreCase(refType)) {
            return !variableById.containsKey(refId);
        }
        if ("DATA_OBJECT".equalsIgnoreCase(refType)) {
            return !dataObjectFieldById.containsKey(refId);
        }
        return false;
    }

    /**
     * 从输入字段引用定位其所属数据对象。
     *
     * @param field 待投影的规则字段
     * @param dataObjectFieldById 按字段主键索引的数据对象成员
     * @return 对象主键，非对象字段或查找失败时为空
     */
    private Long objectId(RuleDefinitionInputField field, Map<Long, RuleDataObjectField> dataObjectFieldById) {
        if (field == null || !"DATA_OBJECT".equalsIgnoreCase(field.getRefType())) return null;
        RuleDataObjectField dataField = dataObjectFieldById.get(field.getVarId());
        return dataField == null ? null : dataField.getObjectId();
    }

    /**
     * 从输出字段引用定位其所属数据对象。
     *
     * @param field 待投影的规则字段
     * @param dataObjectFieldById 按字段主键索引的数据对象成员
     * @return 对象主键，非对象字段或查找失败时为空
     */
    private Long objectId(RuleDefinitionOutputField field, Map<Long, RuleDataObjectField> dataObjectFieldById) {
        if (field == null || !"DATA_OBJECT".equalsIgnoreCase(field.getRefType())) return null;
        RuleDataObjectField dataField = dataObjectFieldById.get(field.getVarId());
        return dataField == null ? null : dataField.getObjectId();
    }

    /**
     * 按已收集的对象主键选出接口实际使用的对象，跳过不存在的资料。
     *
     * @param objectIds 待导出的数据对象主键
     * @param dataObjectById 按对象主键索引的数据对象资料
     * @return 按请求顺序筛选的对象说明
     */
    private List<ApiDocDTO.DataObjectInfo> selectDataObjects(Set<Long> objectIds,
                                                               Map<Long, ApiDocDTO.DataObjectInfo> dataObjectById) {
        List<ApiDocDTO.DataObjectInfo> result = new ArrayList<>();
        for (Long objectId : objectIds) {
            ApiDocDTO.DataObjectInfo info = dataObjectById.get(objectId);
            if (info != null) result.add(info);
        }
        return result;
    }

    /**
     * 以冻结输入元数据为基础补充字段原名、默认值和是否必填，避免改写共享资料。
     *
     * @param field 待投影的规则字段
     * @param variableById 按稳定主键索引的变量资料
     * @param dataObjectFieldById 按字段主键索引的数据对象成员
     * @return 当前接口专属的输入字段说明
     */
    private ApiDocDTO.VariableInfo toFrozenInputInfo(RuleDefinitionInputField field,
                                                       Map<Long, ApiDocDTO.VariableInfo> variableById,
                                                       Map<Long, RuleDataObjectField> dataObjectFieldById) {
        boolean object = "DATA_OBJECT".equalsIgnoreCase(field.getRefType());
        ApiDocDTO.VariableInfo base = object ? null : variableById.get(field.getVarId());
        RuleDataObjectField dataField = object ? dataObjectFieldById.get(field.getVarId()) : null;
        ApiDocDTO.VariableInfo info = copyVariableInfo(base);
        if (dataField != null) {
            info.setVarCode(firstNonBlank(field.getFieldName(), dataField.getVarCode()));
            info.setVarLabel(firstNonBlank(field.getFieldLabel(), dataField.getVarLabel()));
            info.setVarType(firstNonBlank(field.getFieldType(), dataField.getVarType()));
            info.setVarTypeLabel(getVarTypeLabel(info.getVarType()));
            info.setVarSource("DATA_OBJECT");
            info.setVarSourceLabel("数据对象字段");
        } else {
            info.setVarCode(firstNonBlank(field.getFieldName(), info.getVarCode()));
            info.setVarLabel(firstNonBlank(field.getFieldLabel(), info.getVarLabel()));
            info.setVarType(firstNonBlank(field.getFieldType(), info.getVarType()));
            info.setVarTypeLabel(getVarTypeLabel(info.getVarType()));
        }
        info.setId(field.getVarId());
        info.setScriptName(firstNonBlank(field.getScriptName(), info.getScriptName()));
        info.setDefaultValue(field.getDefaultValue());
        info.setRequired(field.getDefaultValue() == null || field.getDefaultValue().isBlank());
        return info;
    }

    /**
     * 根据冻结输出配置生成响应字段说明，保留原始脚本名和类型。
     *
     * @param field 待投影的规则字段
     * @param variableById 按稳定主键索引的变量资料
     * @param dataObjectFieldById 按字段主键索引的数据对象成员
     * @return 当前接口专属的输出字段说明
     */
    private ApiDocDTO.VariableInfo toFrozenOutputInfo(RuleDefinitionOutputField field,
                                                        Map<Long, ApiDocDTO.VariableInfo> variableById,
                                                        Map<Long, RuleDataObjectField> dataObjectFieldById) {
        boolean object = "DATA_OBJECT".equalsIgnoreCase(field.getRefType());
        ApiDocDTO.VariableInfo base = object ? null : variableById.get(field.getVarId());
        RuleDataObjectField dataField = object ? dataObjectFieldById.get(field.getVarId()) : null;
        ApiDocDTO.VariableInfo info = copyVariableInfo(base);
        info.setVarCode(firstNonBlank(field.getFieldName(), dataField == null ? info.getVarCode() : dataField.getVarCode()));
        info.setVarLabel(firstNonBlank(field.getFieldLabel(), dataField == null ? info.getVarLabel() : dataField.getVarLabel()));
        info.setVarType(firstNonBlank(field.getFieldType(), dataField == null ? info.getVarType() : dataField.getVarType()));
        info.setId(field.getVarId());
        if (object) info.setVarSource("DATA_OBJECT");
        info.setVarTypeLabel(getVarTypeLabel(info.getVarType()));
        info.setScriptName(firstNonBlank(field.getScriptName(), info.getScriptName()));
        info.setRequired(true);
        return info;
    }

    /**
     * 将已有展示信息复制到新对象，允许调用方独立覆盖字段属性。
     *
     * @param source 用于读取的来源记录
     * @return 可单独修改的字段说明
     */
    private ApiDocDTO.VariableInfo copyVariableInfo(ApiDocDTO.VariableInfo source) {
        ApiDocDTO.VariableInfo target = new ApiDocDTO.VariableInfo();
        if (source == null) return target;
        target.setId(source.getId());
        target.setVarCode(source.getVarCode());
        target.setVarLabel(source.getVarLabel());
        target.setVarType(source.getVarType());
        target.setVarTypeLabel(source.getVarTypeLabel());
        target.setVarSource(source.getVarSource());
        target.setVarSourceLabel(source.getVarSourceLabel());
        target.setDefaultValue(source.getDefaultValue());
        target.setValueRange(source.getValueRange());
        target.setExampleValue(source.getExampleValue());
        target.setDescription(source.getDescription());
        target.setScriptName(source.getScriptName());
        target.setRequired(source.getRequired());
        return target;
    }

    /**
     * 将变量实体的展示、来源和约束信息投影为接口字段。
     *
     * @param variable 待处理的变量实体
     * @return 变量对应的对外说明
     */
    private ApiDocDTO.VariableInfo toVariableInfo(RuleVariable variable) {
        ApiDocDTO.VariableInfo info = new ApiDocDTO.VariableInfo();
        info.setId(variable.getId());
        info.setVarCode(variable.getVarCode());
        info.setVarLabel(variable.getVarLabel());
        info.setVarType(variable.getVarType());
        info.setVarTypeLabel(getVarTypeLabel(variable.getVarType()));
        info.setVarSource(variable.getVarSource());
        info.setVarSourceLabel(getVarSourceLabel(variable.getVarSource()));
        info.setDefaultValue(variable.getDefaultValue());
        info.setValueRange(variable.getValueRange());
        info.setExampleValue(variable.getExampleValue());
        info.setDescription(variable.getDescription());
        info.setScriptName(variable.getScriptName());
        return info;
    }

    /**
     * 显示公开字段时优先使用首个非空白名称。
     *
     * @param first 优先展示的文本
     * @param second 后备文本
     * @return 选中的文本或第二个后备值
     */
    private String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first : second;
    }

    /**
     * 读取接口启用开关，未配置或无法解析时按关闭处理。
     *
     * @param configJson 规则开放接口配置JSON
     * @return 当前配置是否明确启用开放接口
     */
    private boolean openApiEnabled(String configJson) {
        if (configJson == null || configJson.isBlank()) return false;
        try {
            return JSON.parseObject(configJson).getBooleanValue("enabled");
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /**
     * 输出可公开的请求映射与幂等要求，头部默认值仅展示是否存在，响应头只保留名称。
     *
     * @param configJson 规则开放接口配置JSON
     * @return 剔除敏感头值后的接口约定，非法配置返回空映射
     */
    private Map<String, Object> openApiContractProjection(String configJson) {
        if (configJson == null || configJson.isBlank()) return Collections.emptyMap();
        try {
            String normalized = OpenApiContractCodec.validateAndNormalize(configJson);
            com.alibaba.fastjson.JSONObject object = JSON.parseObject(normalized);
            if (object == null) return Collections.emptyMap();
            if (!object.getBooleanValue("enabled")) {
                return Map.of("idempotency", object.getJSONObject("idempotency"));
            }
            var mappings = object.getJSONArray("requestMappings");
            if (mappings != null) {
                for (int i = 0; i < mappings.size(); i++) {
                    var mapping = mappings.getJSONObject(i);
                    if ("HEADER".equalsIgnoreCase(mapping.getString("sourceType"))) {
                        // Header 默认值可能是合作方凭据。对调用方只说明是否可省略。
                        mapping.put("hasDefault", StringUtils.hasText(mapping.getString("defaultValue")));
                        mapping.remove("defaultValue");
                    }
                }
            }
            com.alibaba.fastjson.JSONObject headers = object.getJSONObject("responseHeaders");
            if (headers != null) {
                object.remove("responseHeaders");
                object.put("responseHeaderNames", new ArrayList<>(headers.keySet()));
            }
            return new LinkedHashMap<>(object);
        } catch (RuntimeException ignored) {
            return Collections.emptyMap();
        }
    }

    /**
     * 为旧版资料收集非空的脚本名和字段名候选。
     *
     * @param codes 累积名称的去重集合
     * @param scriptName 字段在脚本中的访问名
     * @param fieldName 对外字段原名
     */
    private void addFieldCodes(Set<String> codes, String scriptName, String fieldName) {
        if (scriptName != null && !scriptName.trim().isEmpty()) {
            codes.add(scriptName);
        }
        if (fieldName != null && !fieldName.trim().isEmpty()) {
            codes.add(fieldName);
        }
    }

    /**
     * 在展示索引中保留同名字段首次登记的说明，跳过空白键。
     *
     * @param map 字段说明索引
     * @param key 显示名称或脚本名
     * @param info 待登记的展示信息
     */
    private void putFieldInfo(java.util.Map<String, ApiDocDTO.VariableInfo> map, String key, ApiDocDTO.VariableInfo info) {
        if (key != null && !key.trim().isEmpty() && info != null && !map.containsKey(key)) {
            map.put(key, info);
        }
    }

    /**
     * 兼容旧版输入资料的展示索引，未匹配时根据输入字段本身创建说明。
     *
     * @param field 待投影的规则字段
     * @param varCodeMap 旧版展示元数据查找表
     * @return 输入字段的展示信息
     */
    private ApiDocDTO.VariableInfo toVariableInfo(RuleDefinitionInputField field,
            java.util.Map<String, ApiDocDTO.VariableInfo> varCodeMap) {
        ApiDocDTO.VariableInfo matched = firstMatchedVarInfo(varCodeMap, field.getScriptName(), field.getFieldName());
        if (matched != null) {
            return matched;
        }
        ApiDocDTO.VariableInfo info = new ApiDocDTO.VariableInfo();
        info.setId(field.getVarId());
        info.setVarCode(field.getFieldName());
        info.setVarLabel(field.getFieldLabel());
        info.setVarType(field.getFieldType());
        info.setVarTypeLabel(getVarTypeLabel(field.getFieldType()));
        info.setVarSource(field.getRefType());
        info.setVarSourceLabel(field.getRefType());
        info.setDefaultValue(field.getDefaultValue());
        info.setScriptName(field.getScriptName());
        return info;
    }

    /**
     * 兼容旧版输出资料的展示索引，未匹配时保留输出字段自身信息。
     *
     * @param field 待投影的规则字段
     * @param varCodeMap 旧版展示元数据查找表
     * @return 输出字段的展示信息
     */
    private ApiDocDTO.VariableInfo toVariableInfo(RuleDefinitionOutputField field,
            java.util.Map<String, ApiDocDTO.VariableInfo> varCodeMap) {
        ApiDocDTO.VariableInfo matched = firstMatchedVarInfo(varCodeMap, field.getScriptName(), field.getFieldName());
        if (matched != null) {
            return matched;
        }
        ApiDocDTO.VariableInfo info = new ApiDocDTO.VariableInfo();
        info.setId(field.getVarId());
        info.setVarCode(field.getFieldName());
        info.setVarLabel(field.getFieldLabel());
        info.setVarType(field.getFieldType());
        info.setVarTypeLabel(getVarTypeLabel(field.getFieldType()));
        info.setVarSource(field.getRefType());
        info.setVarSourceLabel(field.getRefType());
        info.setScriptName(field.getScriptName());
        return info;
    }

    /**
     * 仅为旧版展示资料优先按脚本名取值，再尝试字段名。
     *
     * @param varCodeMap 旧版展示元数据查找表
     * @param scriptName 字段在脚本中的访问名
     * @param fieldName 对外字段原名
     * @return 首个匹配的展示条目，未命中时为空
     */
    private ApiDocDTO.VariableInfo firstMatchedVarInfo(java.util.Map<String, ApiDocDTO.VariableInfo> varCodeMap,
            String scriptName, String fieldName) {
        if (scriptName != null && varCodeMap.containsKey(scriptName)) {
            return varCodeMap.get(scriptName);
        }
        if (fieldName != null && varCodeMap.containsKey(fieldName)) {
            return varCodeMap.get(fieldName);
        }
        return null;
    }

    /**
     * 为项目接口资料转换规则设计器名称。
     *
     * @param modelType 模型类型编码
     * @return 设计器中文名或原始类型码
     */
    private String getModelTypeLabel(String modelType) {
        if (modelType == null) return "";
        switch (modelType) {
            case "TABLE": return "决策表";
            case "TREE": return "决策树";
            case "FLOW": return "决策流";
            case "CROSS":
            case "CROSS_TABLE": return "交叉表";
            case "SCORE":
            case "SCORE_CARD": return "评分卡";
            case "CROSS_ADV":
            case "CROSS_TABLE_ADV": return "复杂交叉表";
            case "SCORE_ADV":
            case "SCORE_CARD_ADV": return "复杂评分卡";
            case "RULE_SET": return "规则集";
            case "SCRIPT": return "QL脚本";
            default: return modelType;
        }
    }

    /**
     * 将项目或资源状态转为可读标签。
     *
     * @param status 数据库状态
     * @return 启停状态说明，缺失时为空串
     */
    private String getStatusLabel(Integer status) {
        if (status == null) return "";
        return status == 1 ? "启用" : "禁用";
    }

    /**
     * 将字段类型转换为文档可读名称。
     *
     * @param varType 变量声明类型
     * @return 变量类型说明或原始类型码
     */
    private String getVarTypeLabel(String varType) {
        if (varType == null) return "";
        switch (varType) {
            case "STRING": return "字符串";
            case "INTEGER": return "整数";
            case "DECIMAL": return "小数";
            case "BOOLEAN": return "布尔";
            case "DATE": return "日期";
            case "DATETIME": return "日期时间";
            case "LIST": return "列表";
            case "MAP": return "对象";
            default: return varType;
        }
    }

    /**
     * 在接口中说明变量是如何取得的。
     *
     * @param varSource 变量取值来源编码
     * @return 变量来源说明或原始来源码
     */
    private String getVarSourceLabel(String varSource) {
        if (varSource == null) return "";
        switch (varSource) {
            case "INPUT": return "输入参数";
            case "COMPUTED": return "计算变量";
            case "DERIVED": return "衍生变量";
            case "CONSTANT": return "常量";
            case "DB": return "数据库查询";
            case "API": return "API调用";
            case "LIST": return "名单查询";
            default: return varSource;
        }
    }

    /**
     * 标注数据对象是单一对象还是数组。
     *
     * @param objectType 对象结构类型码
     * @return 对象结构的显示名称
     */
    private String getObjectTypeLabel(String objectType) {
        if (objectType == null) return "";
        switch (objectType) {
            case "OBJECT": return "对象";
            case "ARRAY": return "数组";
            default: return objectType;
        }
    }

    /**
     * 为对象导入来源补充展示文本。
     *
     * @param sourceType 对象来源类型
     * @return Java 实体、JSON Schema 或原始来源码
     */
    private String getSourceTypeLabel(String sourceType) {
        if (sourceType == null) return "";
        switch (sourceType) {
            case "JAVA": return "Java实体";
            case "JSON": return "JSON Schema";
            default: return sourceType;
        }
    }

    /**
     * 为函数说明标注实际实现方式。
     *
     * @param implType 函数实现类型码
     * @return 脚本、Java 类、Spring Bean 等显示文本
     */
    private String getImplTypeLabel(String implType) {
        if (implType == null) return "";
        switch (implType) {
            case "SCRIPT": return "QLExpress脚本";
            case "JAVA": return "Java类";
            case "BEAN": return "Spring Bean";
            default: return implType;
        }
    }

    /**
     * 根据父字段主键恢复层次展示需要的原始编码。
     *
     * @param parentFieldId 父字段的稳定主键
     * @return 父字段编码，根字段或找不到父级时为空
     */
    private String getParentVarCode(Long parentFieldId) {
        if (parentFieldId == null) return null;
        RuleDataObjectField parent = fieldMapper.selectById(parentFieldId);
        return parent != null ? parent.getVarCode() : null;
    }
}
