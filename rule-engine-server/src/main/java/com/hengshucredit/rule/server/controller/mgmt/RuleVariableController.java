package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.model.dto.RuleValidationResult;
import com.hengshucredit.rule.model.dto.VariableSourcePreviewRequest;
import com.hengshucredit.rule.server.governance.VersionedCatalogEntry;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.model.entity.RuleVariableOption;
import com.hengshucredit.rule.server.governance.GovernanceBatchImportService;
import com.hengshucredit.rule.server.governance.GovernedProjectionMutation;
import com.hengshucredit.rule.server.governance.VariableSourceCatalog;
import com.hengshucredit.rule.server.governance.VariableSourceReferenceValidator;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.BatchTestService;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import com.hengshucredit.rule.server.service.RuleDataObjectService;
import com.hengshucredit.rule.server.service.RuleVariableService;
import com.hengshucredit.rule.server.service.SchemaSyncService;
import com.hengshucredit.rule.server.service.VariableSourceResolver;
import com.baomidou.mybatisplus.core.metadata.IPage;
import org.springframework.web.bind.annotation.*;

import jakarta.annotation.Resource;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/rule/variable")
public class RuleVariableController {

    @Resource private com.hengshucredit.rule.server.mapper.GovernedResourceMapper governedResources;
    @Resource
    private RuleVariableService variableService;
    @Resource private com.hengshucredit.rule.server.security.ConsoleResourceAccess resourceAccess;

    @Resource
    private RuleDataObjectService dataObjectService;

    @Resource
    private BatchTestService batchTestService;

    @Resource
    private SchemaSyncService schemaSyncService;

    @Resource
    private VariableSourceResolver variableSourceResolver;

    @Resource
    private GovernanceBatchImportService governanceBatchImportService;

    @Resource
    private ConsoleOperatorResolver operatorResolver;

    @Resource
    private VariableSourceReferenceValidator sourceReferenceValidator;

    @Resource
    private com.hengshucredit.rule.server.service.RuleTestSchemaService ruleTestSchemaService;

    @PostMapping("/derived-schema")
    @RequirePermission(value="variable:view", anyOf={"builtin-variable:view","constant:view","builtin-constant:view"})
    public ApiResponse<com.hengshucredit.rule.model.dto.RuleTestSchema> derivedSchema(@RequestBody RuleVariable variable) {
        sourceReferenceValidator.validateOrThrow(variable);
        return ApiResponse.ok(ruleTestSchemaService.buildDerivedDraft(variable));
    }

    /** 健康检查，用于验证变量管理接口是否正常注册 */
    @GetMapping("/health")
    @RequirePermission(value="variable:view", anyOf={"builtin-variable:view","constant:view","builtin-constant:view"})
    public ApiResponse<String> health() {
        return ApiResponse.ok("ok");
    }

    /**
     * 分页查询变量；{@code varSource=CONSTANT} 用于常量列表；
     * {@code standaloneOnly=true} 且未指定 varSource 时排除常量（变量列表 Tab）。
     * @param scope 作用域筛选：GLOBAL/PROJECT，null 表示不限制
     */
    @GetMapping("/list")
    @RequirePermission(value="variable:view", anyOf={"builtin-variable:view","constant:view","builtin-constant:view"})
    public ApiResponse<IPage<RuleVariable>> list(
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String varType,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Boolean standaloneOnly,
            @RequestParam(required = false) String varSource,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) String projectName,
            @RequestParam(required = false) String varCode,
            @RequestParam(required = false) String varLabel) {
        return ApiResponse.ok(variableService.pageList(pageNum, pageSize, projectId, varType, keyword, standaloneOnly, varSource, scope, projectCode, projectName, varCode, varLabel));
    }

    /** 从 Java 常量类批量生成常量生命周期审批草稿。 */
    @PostMapping("/import/constants/java")
    @RequirePermission("constant:upload")
    public ApiResponse<Map<String, Object>> importConstantsJava(@RequestBody Map<String, String> body) {
        String pidStr = body.get("projectId");
        Long projectId = pidStr != null && !pidStr.isEmpty() ? Long.valueOf(pidStr) : null;
        String scope = body.getOrDefault("scope", "PROJECT");
        String javaSource = body.get("javaSource");
        Map<String, Object> result =
                governanceBatchImportService.importConstantsFromJava(
                        projectId, scope, javaSource,
                        operatorResolver.resolve());
        return ApiResponse.ok(result);
    }

    @PostMapping("/import/inputs/json")
    @RequirePermission("variable:upload")
    public ApiResponse<Map<String, Object>> importInputsJson(@RequestBody Map<String, String> body) {
        String id = body.get("projectId");
        return ApiResponse.ok(governanceBatchImportService.importInputVariablesFromJson(
                id == null || id.isEmpty() ? null : Long.valueOf(id), body.getOrDefault("scope", "PROJECT"),
                body.get("jsonContent"), operatorResolver.resolve()));
    }

    /** 从扁平 JSON 批量生成常量生命周期审批草稿。 */
    @PostMapping("/import/constants/json")
    @RequirePermission("constant:upload")
    public ApiResponse<Map<String, Object>> importConstantsJson(@RequestBody Map<String, String> body) {
        String pidStr = body.get("projectId");
        Long projectId = pidStr != null && !pidStr.isEmpty() ? Long.valueOf(pidStr) : null;
        String scope = body.getOrDefault("scope", "PROJECT");
        String jsonContent = body.get("jsonContent");
        Map<String, Object> result =
                governanceBatchImportService.importConstantsFromJson(
                        projectId, scope, jsonContent,
                        operatorResolver.resolve());
        return ApiResponse.ok(result);
    }

    @GetMapping("/project/{projectId:\\d+}")
    @RequirePermission(value="variable:view", anyOf={"builtin-variable:view","constant:view","builtin-constant:view"})
    public ApiResponse<List<VersionedCatalogEntry<RuleVariable>>> listByProject(@PathVariable Long projectId,
            @RequestParam(required = false) String varSource) {
        var variables = variableService.listByProject(projectId, varSource);
        var versions = governedResources.productionVersions("VARIABLE", variables.stream().map(RuleVariable::getId).toList());
        return ApiResponse.ok(variables.stream()
                .map(variable -> new VersionedCatalogEntry<>(variable, versions.get(variable.getId())))
                .toList());
    }

    @GetMapping("/source-options")
    @RequirePermission(value="variable:view", anyOf={"builtin-variable:view","constant:view","builtin-constant:view"})
    public ApiResponse<VariableSourceCatalog> sourceOptions(
            @RequestParam String scope,
            @RequestParam(required = false) Long projectId) {
        try {
            return ApiResponse.ok(sourceReferenceValidator.catalog(scope, projectId));
        } catch (IllegalArgumentException exception) {
            return ApiResponse.fail(exception);
        }
    }

    @PostMapping("/preview")
    @RequirePermission(value="variable:create",anyOf={"variable:edit","builtin-variable:edit"})
    public ApiResponse<Map<String, Object>> previewVariable(
            @RequestBody VariableSourcePreviewRequest request) {
        try {
            if (request == null || request.getVariable() == null) {
                return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.REQUIRED_FIELD_MISSING, "字段草稿不能为空");
            }
            var variable = request.getVariable();
            if (resourceAccess != null) {
                if (variable.getId() != null) resourceAccess.require("VARIABLE", variable.getId(), "edit");
                resourceAccess.checkModules("VARIABLE",variable.getId(),
                        com.alibaba.fastjson.JSON.parseObject(com.alibaba.fastjson.JSON.toJSONString(variable)),
                        variable.getId() == null ? "create" : "edit", "GLOBAL".equals(variable.getScope()) ? Long.valueOf(0) : variable.getProjectId());
            }
            sourceReferenceValidator.validateOrThrow(variable);
            return ApiResponse.ok(variableSourceResolver.previewVariable(
                    request.getVariable(), request.getParams()));
        } catch (IllegalArgumentException | IllegalStateException exception) {
            return ApiResponse.fail(exception);
        }
    }

    @GetMapping("/{id:\\d+}")
    @RequirePermission(value="variable:view", anyOf={"builtin-variable:view","constant:view","builtin-constant:view"})
    public ApiResponse<RuleVariable> get(@PathVariable Long id) {
        return ApiResponse.ok(variableService.getById(id));
    }

    @jakarta.annotation.Resource
    private com.hengshucredit.rule.server.service.RuleDefinitionService historyRuleService;

    @jakarta.annotation.Resource
    private com.hengshucredit.rule.server.security.ConsoleProjectAccess caseProjectAccess;

    @PostMapping("/{variableId:\\d+}/test")
    @RequirePermission(value="variable:edit",anyOf="builtin-variable:edit")
    public ApiResponse<Map<String, Object>> testVariable(@PathVariable Long variableId, @RequestParam(required = false) Long rootDefinitionId,
                                               @RequestBody(required = false) Map<String, Object> params) {
        try {
            if (resourceAccess != null) resourceAccess.require("VARIABLE",variableId,"edit");
            if (rootDefinitionId == null) return ApiResponse.ok(variableSourceResolver.testVariable(variableId, params));
            var variable = variableService.getById(variableId);
            var rule = historyRuleService.getById(rootDefinitionId);
            if (variable == null || rule == null || variable.getProjectId() == null || variable.getProjectId() <= 0
                    || !variable.getProjectId().equals(rule.getProjectId()))
                throw new IllegalArgumentException("历史规则与变量必须属于同一个可访问项目");
            caseProjectAccess.requirePermission("rule:view", rule.getProjectId());
            var context = new com.hengshucredit.rule.core.engine.RequestContext();
            context.setRuleContext(Map.of("id", rootDefinitionId, "projectId", rule.getProjectId()), java.util.List.of());
            try (var ignored = com.hengshucredit.rule.core.engine.RuntimeContextBridge.install(context)) {
                return ApiResponse.ok(variableSourceResolver.testVariable(variableId, params));
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ApiResponse.fail(e);
        }
    }

    @PostMapping
    @GovernedProjectionMutation
    public ApiResponse<RuleVariable> create(@RequestBody RuleVariable variable) {
        if (variable.getScriptName() == null || variable.getScriptName().isEmpty()) {
            variable.setScriptName(variable.getVarCode());
        }
        try {
            variableService.save(variable);
            return ApiResponse.ok(variable);
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    @PutMapping
    @GovernedProjectionMutation
    public ApiResponse<Void> update(@RequestBody RuleVariable variable) {
        try {
            variableService.updateById(variable);
            return ApiResponse.ok();
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /** 将项目级变量（含常量）转为全局变量。 */
    @PostMapping("/toGlobal/{id:\\d+}")
    @GovernedProjectionMutation
    public ApiResponse<Void> toGlobal(@PathVariable Long id) {
        try {
            variableService.toGlobal(id);
            return ApiResponse.ok();
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    @DeleteMapping("/{id:\\d+}")
    @GovernedProjectionMutation
    public ApiResponse<Void> delete(@PathVariable Long id) {
        variableService.deleteWithOptions(id);
        return ApiResponse.ok();
    }

    @GetMapping("/{variableId:\\d+}/options")
    @RequirePermission(value="variable:view", anyOf={"builtin-variable:view","constant:view","builtin-constant:view"})
    public ApiResponse<List<RuleVariableOption>> getOptions(@PathVariable Long variableId) {
        return ApiResponse.ok(variableService.getOptions(variableId));
    }

    @PostMapping("/{variableId:\\d+}/options")
    @GovernedProjectionMutation
    public ApiResponse<Void> saveOptions(@PathVariable Long variableId, @RequestBody List<RuleVariableOption> options) {
        variableService.saveOptions(variableId, options);
        return ApiResponse.ok();
    }

    @GetMapping("/tree/{projectId:\\d+}")
    @RequirePermission(value="variable:view", anyOf={"builtin-variable:view","constant:view","builtin-constant:view"})
    public ApiResponse<Map<String, Object>> tree(@PathVariable Long projectId) {
        return ApiResponse.ok(dataObjectService.getVariableTree(projectId));
    }

    @PostMapping("/batch-validate/{projectId:\\d+}")
    @RequirePermission("rule:edit")
    public ApiResponse<List<RuleValidationResult>> batchValidate(@PathVariable Long projectId) {
        return ApiResponse.ok(batchTestService.validateProjectRules(projectId));
    }

    /** 全局批量验证（不限定项目） */
    @PostMapping("/batch-validate")
    @RequirePermission("rule:edit")
    public ApiResponse<List<RuleValidationResult>> batchValidateAll() {
        return ApiResponse.ok(batchTestService.validateAllRules());
    }

    private void trySyncSchema() {
        try {
            schemaSyncService.syncAndGetStatus();
        } catch (Exception ignored) {
        }
    }
    @jakarta.annotation.Resource
    private org.springframework.jdbc.core.JdbcTemplate testCaseJdbc;

    @GetMapping("/{id}/test-cases")
    @RequirePermission(value="variable:view", anyOf={"builtin-variable:view","constant:view","builtin-constant:view"})
    public ApiResponse<java.util.List<Map<String,Object>>> testCases(@PathVariable Long id) {
        if (variableService.getById(id) == null) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "测试资源不存在");
        return ApiResponse.ok(testCaseJdbc.queryForList("SELECT CAST(id AS CHAR) AS id, context_definition_id AS contextDefinitionId, case_code AS code, case_name AS name, params_json AS paramsJson, expected_json AS expectedJson FROM rule_variable_test_case WHERE variable_id=? ORDER BY id", id));
    }
}
