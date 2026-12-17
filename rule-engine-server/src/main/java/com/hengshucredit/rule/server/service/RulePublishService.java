package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.compiler.CompileResult;
import com.hengshucredit.rule.model.dto.RulePushMessage;
import com.hengshucredit.rule.model.dto.RuleLifecycleActionRequest;
import com.hengshucredit.rule.model.entity.*;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import com.hengshucredit.rule.model.entity.RuleDefinitionVersion;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.server.mapper.RuleDefinitionContentMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionVersionMapper;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import com.hengshucredit.rule.server.openapi.OpenApiContract;
import com.hengshucredit.rule.server.openapi.OpenApiContractCodec;
import com.hengshucredit.rule.server.openapi.OpenRequestMapper;
import com.hengshucredit.rule.server.publish.RulePushService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.context.annotation.Lazy;

import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** 将规则发布与下线委托给生命周期流程，兼容未接入该服务时的脚本准备和版本同步。 */
@Service
public class RulePublishService {
    @Resource
    private RuleScriptPreparationService scriptPreparationService;

    @Resource
    private RuleDefinitionService definitionService;

    @Resource
    private RuleProjectService projectService;

    @Resource
    private RuleVariableService variableService;

    @Resource
    private RuleDefinitionContentMapper contentMapper;

    @Resource
    private RuleDefinitionVersionMapper versionMapper;

    @Resource
    private RulePublishedMapper publishedMapper;

    @Resource
    private RulePushService pushService;

    @Resource
    private RuleCompileService compileService;

    @Resource
    private RuleFunctionService functionService;

    @Resource
    private FunctionRegistrar functionRegistrar;

    @Resource
    private RuleCallCycleService ruleCallCycleService;

    @Resource
    private RuleReferenceIntegrityService referenceIntegrityService;

    @Resource
    @Lazy
    private RuleLifecycleService lifecycleService;

    /**
     * 在编译脚本前加入当前项目可用的脚本函数定义，供客户端同步后直接执行。
     *
     * @param compiledScript 规则编译结果文本
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 完整脚本，无需追加时返回原脚本
     */
    private String buildFullScript(String compiledScript, Long projectId) {
        List<RuleFunction> allFuncs = functionService.listByProject(projectId);
        List<RuleFunction> scriptFuncs = allFuncs.stream()
                .filter(f -> "SCRIPT".equals(f.getImplType()))
                .collect(Collectors.toList());
        String funcPrefix = functionRegistrar.buildScriptFunctionPrefix(scriptFuncs);
        if (funcPrefix.isEmpty()) {
            return compiledScript;
        }
        return funcPrefix + compiledScript;
    }

    /**
     * 发布已批准的规则，兼容旧流程时核对开放接口、引用和调用环后再生成发布记录。
     *
     * @param definitionId 规则定义主键
     * @param changeLog 发布说明
     * @return 成功时为空，可报告的发布错误返回原因文本
     */
    @Transactional
    public String publish(Long definitionId, String changeLog) {
        if (lifecycleService != null) {
            RuleLifecycleActionRequest request = new RuleLifecycleActionRequest();
            request.setComment(changeLog);
            try {
                lifecycleService.publishApproved(definitionId, request);
                return null;
            } catch (IllegalArgumentException | IllegalStateException e) {
                return e.getMessage();
            }
        }
        RuleDefinition definition = definitionService.getById(definitionId);
        if (definition == null) {
            return "规则定义不存在";
        }

        RuleDefinitionContent content = definitionService.getContent(definitionId);
        if (content == null) {
            return "规则内容不存在";
        }

        String openApiConfigJson;
        try {
            openApiConfigJson = validateOpenApiContract(definitionId, content.getOpenApiConfigJson());
        } catch (IllegalArgumentException e) {
            return "开放接口配置无效: " + e.getMessage();
        }

        if (referenceIntegrityService != null) {
            try {
                referenceIntegrityService.assertValid(definitionId, definition.getProjectId(), content.getModelJson());
            } catch (IllegalArgumentException e) {
                return e.getMessage();
            }
        }

        String cycleError = ruleCallCycleService.validateNoCycle(definitionId, content.getModelJson());
        if (cycleError != null) {
            return cycleError;
        }

        if (content.getCompileStatus() != 1) {
            CompileResult compileResult = compileService.compile(definitionId);
            if (!compileResult.isSuccess()) {
                return "编译失败: " + compileResult.getErrorMessage();
            }
            content = definitionService.getContent(definitionId);
            try {
                openApiConfigJson = validateOpenApiContract(definitionId, content.getOpenApiConfigJson());
            } catch (IllegalArgumentException e) {
                return "开放接口配置无效: " + e.getMessage();
            }
        }

        int newVersion = (definition.getPublishedVersion() != null ? definition.getPublishedVersion() : 0) + 1;

        String fullScript = buildFullScript(content.getCompiledScript(), definition.getProjectId());
        scriptPreparationService.prepareProject(fullScript, definition.getProjectId());

        String projectCode = null;
        if (definition.getProjectId() != null) {
            RuleProject project = projectService.getById(definition.getProjectId());
            if (project != null) {
                projectCode = project.getProjectCode();
            }
        }

        RuleDefinitionVersion version = new RuleDefinitionVersion();
        version.setDefinitionId(definitionId);
        version.setVersion(newVersion);
        version.setModelJson(content.getModelJson());
        version.setCompiledScript(content.getCompiledScript());
        version.setCompiledType(content.getCompiledType());
        version.setOpenApiConfigJson(openApiConfigJson);
        version.setChangeLog(changeLog);
        versionMapper.insert(version);

        RulePublished existing = publishedMapper.selectOne(
                new LambdaQueryWrapper<RulePublished>().eq(RulePublished::getRuleCode, definition.getRuleCode()));
        if (existing != null) {
            existing.setVersion(newVersion);
            existing.setModelType(definition.getModelType());
            existing.setCompiledScript(fullScript);
            existing.setCompiledType(content.getCompiledType());
            existing.setModelJson(content.getModelJson());
            existing.setProjectCode(projectCode);
            existing.setStatus(1);
            existing.setPublishTime(LocalDateTime.now());
            existing.setOfflineTime(null);
            publishedMapper.updateById(existing);
        } else {
            RulePublished published = new RulePublished();
            published.setRuleCode(definition.getRuleCode());
            published.setDefinitionId(definitionId);
            published.setProjectCode(projectCode);
            published.setVersion(newVersion);
            published.setModelType(definition.getModelType());
            published.setCompiledScript(fullScript);
            published.setCompiledType(content.getCompiledType());
            published.setModelJson(content.getModelJson());
            published.setStatus(1);
            publishedMapper.insert(published);
        }
        publishedMapper.updateOpenApiConfigByDefinitionId(definitionId, openApiConfigJson);

        definition.setPublishedVersion(newVersion);
        definition.setStatus(1);
        definitionService.updateById(definition);

        RulePushMessage pushMessage = new RulePushMessage();
        pushMessage.setRuleCode(definition.getRuleCode());
        pushMessage.setVersion(newVersion);
        pushMessage.setModelType(definition.getModelType());
        pushMessage.setCompiledScript(fullScript);
        pushMessage.setCompiledType(content.getCompiledType());
        pushMessage.setModelJson(content.getModelJson());
        List<RuleDefinitionOutputField> outputFields = definitionService.listOutputFields(definitionId);
        if (outputFields != null) {
            pushMessage.setOutputScriptNames(outputFields.stream()
                    .map(RuleDefinitionOutputField::getScriptName)
                    .filter(name -> name != null && !name.trim().isEmpty())
                    .map(String::trim)
                    .collect(Collectors.toList()));
        }
        pushMessage.setProjectCode(projectCode);
        pushMessage.setPublishTime(System.currentTimeMillis());
        pushMessage.setAction("PUBLISH");
        pushService.push(pushMessage);

        return null;
    }

    /**
     * 发布前检查开放接口字段与规则契约，确认请求映射覆盖幂等键引用。
     *
     * @param definitionId 规则定义主键
     * @param configJson 待发布的开放接口配置
     * @return 规范化配置文本，没有配置时为空
     */
    private String validateOpenApiContract(Long definitionId, String configJson) {
        String normalized = OpenApiContractCodec.validateAndNormalize(configJson);
        if (normalized == null) return null;
        OpenApiContract contract = OpenApiContractCodec.parse(normalized);
        Set<String> availableInputReferences = new HashSet<>();
        List<RuleDefinitionInputField> fields = definitionService.listInputFields(definitionId);
        if (fields != null) {
            for (RuleDefinitionInputField field : fields) {
                if (Integer.valueOf(0).equals(field.getStatus())
                        || field.getScriptName() == null || field.getScriptName().trim().isEmpty()) {
                    continue;
                }
                String reference = OpenRequestMapper.referenceKey(field.getRefType(), field.getVarId());
                if (reference != null) availableInputReferences.add(reference);
            }
        }
        RuleDefinition definition = definitionService.getById(definitionId);
        if (definition != null && variableService != null) {
            availableInputReferences.addAll(variableService.buildRefConstantValueMap(definition.getProjectId()).keySet());
        }
        if (contract.isEnabled()) {
            OpenApiContractCodec.validateRequestReferences(contract, availableInputReferences);
        }
        OpenApiContractCodec.validateIdempotencyReferences(contract, availableInputReferences);
        if (contract.isEnabled()) {
            Set<String> requestTargets = new HashSet<>();
            for (OpenApiContract.RequestMapping mapping : contract.getRequestMappings()) {
                String reference = OpenRequestMapper.referenceKey(
                        mapping.getTargetRefType(), mapping.getTargetVarId());
                if (reference != null) requestTargets.add(reference);
            }
            for (String reference : OpenApiContractCodec.idempotencyReferences(contract)) {
                // 常量来自服务端固定上下文，不要求业务请求映射；其余引用必须能从开放接口入参获得。
                if (!reference.startsWith("CONSTANT:") && !requestTargets.contains(reference)) {
                    throw new IllegalArgumentException("开放接口幂等键引用未配置请求映射: " + reference);
                }
            }
        }
        Set<String> availableOutputReferences = new HashSet<>();
        List<RuleDefinitionOutputField> outputFields = definitionService.listOutputFields(definitionId);
        if (outputFields != null) {
            for (RuleDefinitionOutputField field : outputFields) {
                if (field.getScriptName() == null || field.getScriptName().trim().isEmpty()) continue;
                String reference = OpenRequestMapper.referenceKey(field.getRefType(), field.getVarId());
                if (reference != null) availableOutputReferences.add(reference);
            }
        }
        if (contract.isEnabled()) {
            OpenApiContractCodec.validateResponseReferences(contract, availableOutputReferences);
        }
        return normalized;
    }

    /**
     * 下线生效规则并同步客户端状态。
     *
     * @param definitionId 规则定义主键
     * @return 成功时为空，无法完成时返回原因文本
     */
    @Transactional
    public String unpublish(Long definitionId) {
        if (lifecycleService != null) {
            try {
                lifecycleService.offlinePublished(definitionId, new RuleLifecycleActionRequest());
                return null;
            } catch (IllegalArgumentException | IllegalStateException e) {
                return e.getMessage();
            }
        }
        RuleDefinition definition = definitionService.getById(definitionId);
        if (definition == null) return "规则定义不存在";

        RulePublished published = publishedMapper.selectOne(
                new LambdaQueryWrapper<RulePublished>().eq(RulePublished::getRuleCode, definition.getRuleCode()));
        if (published != null) {
            published.setStatus(0);
            published.setOfflineTime(LocalDateTime.now());
            publishedMapper.updateById(published);
        }

        definition.setStatus(2);
        definitionService.updateById(definition);

        RulePushMessage pushMessage = new RulePushMessage();
        pushMessage.setRuleCode(definition.getRuleCode());
        if (published != null) {
            pushMessage.setProjectCode(published.getProjectCode());
        }
        pushMessage.setAction("UNPUBLISH");
        pushMessage.setPublishTime(System.currentTimeMillis());
        pushService.push(pushMessage);

        return null;
    }
}
