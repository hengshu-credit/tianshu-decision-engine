package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.core.compiler.CompileResult;
import com.hengshucredit.rule.model.dto.RuleValidationResult;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.server.mapper.RuleVariableMapper;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.util.*;

/** 对项目内或全部可访问规则做批量校验，供控制台定位配置问题。 */
@Service
public class BatchTestService {

    @Resource
    private RuleDefinitionService definitionService;

    @Resource
    private RuleCompileService compileService;

    @Resource
    private RuleExecuteService executeService;

    @Resource
    private RuleVariableMapper variableMapper;

    /**
     * 校验选定项目下的规则并汇总结果。
     * Compile and optionally test-execute all rules in a project.
     * Returns a validation result per rule.
     *
     * @param projectId 业务所属项目的主键
     * @return 规则校验结果列表
     */
    public List<RuleValidationResult> validateProjectRules(Long projectId) {
        List<RuleDefinition> definitions = definitionService.list(
                new LambdaQueryWrapper<RuleDefinition>()
                        .eq(RuleDefinition::getProjectId, projectId));
        Map<String, Object> defaultParams = buildDefaultParams(projectId);
        return doValidate(definitions, defaultParams);
    }

    /**
     * 为校验执行准备默认业务输入。供 {@code validateAllRules} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @return 根据字段生成的校验入参
     */
    private Map<String, Object> buildDefaultParams(Long projectId) {
        List<RuleVariable> vars = variableMapper.selectList(
                new LambdaQueryWrapper<RuleVariable>()
                        .eq(projectId != null, RuleVariable::getProjectId, projectId)
                        .eq(RuleVariable::getStatus, 1));

        Map<String, Object> params = new HashMap<>();
        for (RuleVariable v : vars) {
            String value = v.getDefaultValue() != null ? v.getDefaultValue()
                    : v.getExampleValue();
            if (value == null || value.isEmpty()) continue;

            switch (v.getVarType()) {
                case "NUMBER":
                    try { params.put(v.getVarCode(), Double.parseDouble(value)); } catch (NumberFormatException ignored) {}
                    break;
                case "BOOLEAN":
                    params.put(v.getVarCode(), Boolean.parseBoolean(value));
                    break;
                default:
                    params.put(v.getVarCode(), value);
                    break;
            }
        }
        return params;
    }

    /**
     * Compile and test-execute ALL rules (no project filter).
     * Used when user clicks "验证规则" without selecting a project.
     *
     * @return 规则校验结果列表
     */
    public List<RuleValidationResult> validateAllRules() {
        List<RuleDefinition> definitions = definitionService.list();
        Map<String, Object> defaultParams = buildDefaultParams(null);
        return doValidate(definitions, defaultParams);
    }

    /**
     * 执行单条规则校验并整理失败诊断。供 {@code validateAllRules} 使用。
     *
     * @param definitions 规则定义集合
     * @param defaultParams 默认参数
     * @return 规则校验结果列表
     */
    private List<RuleValidationResult> doValidate(List<RuleDefinition> definitions, Map<String, Object> defaultParams) {
        List<RuleValidationResult> results = new ArrayList<>();
        for (RuleDefinition def : definitions) {
            RuleValidationResult vr = new RuleValidationResult();
            vr.setDefinitionId(def.getId());
            vr.setRuleCode(def.getRuleCode());
            vr.setRuleName(def.getRuleName());
            vr.setModelType(def.getModelType());

            try {
                CompileResult cr = compileService.compile(def.getId());
                vr.setCompileOk(cr.isSuccess());
                if (!cr.isSuccess()) {
                    vr.setErrorMsg("编译失败: " + cr.getErrorMessage());
                    vr.setExecuteOk(false);
                    results.add(vr);
                    continue;
                }
            } catch (Exception e) {
                vr.setCompileOk(false);
                vr.setErrorMsg("编译异常: " + e.getMessage());
                vr.setExecuteOk(false);
                results.add(vr);
                continue;
            }

            try {
                RuleResult rr = executeService.consoleOffline(def.getId(), defaultParams, def.getProjectId(), null);
                vr.setExecuteOk(rr.isSuccess());
                if (!rr.isSuccess()) {
                    vr.setErrorMsg("执行失败: " + rr.getErrorMessage());
                }
            } catch (Exception e) {
                vr.setExecuteOk(false);
                vr.setErrorMsg("执行异常: " + e.getMessage());
            }
            results.add(vr);
        }
        return results;
    }
}
