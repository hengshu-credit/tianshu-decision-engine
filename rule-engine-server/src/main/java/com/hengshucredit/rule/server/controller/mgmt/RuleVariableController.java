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

/** 管理引擎变量和常量的目录、导入及测试。在线预览会校验引用权限，可接入当前项目的真实取值来源。 */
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

    /**
     * 分析衍生变量依赖，供填写测试输入。
     *
     * @param variable 变量原始编码、字段类型和取值配置
     * @return 该衍生配置需要的测试结构
     */
    @PostMapping("/derived-schema")
    @RequirePermission(value="variable:view", anyOf={"builtin-variable:view","constant:view","builtin-constant:view"})
    public ApiResponse<com.hengshucredit.rule.model.dto.RuleTestSchema> derivedSchema(@RequestBody RuleVariable variable) {
        sourceReferenceValidator.validateOrThrow(variable);
        return ApiResponse.ok(ruleTestSchemaService.buildDerivedDraft(variable));
    }

    /**
     * 检查变量管理接口可用性。
     *
     * @return 固定健康检查文本 ok
     */
    @GetMapping("/health")
    @RequirePermission(value="variable:view", anyOf={"builtin-variable:view","constant:view","builtin-constant:view"})
    public ApiResponse<String> health() {
        return ApiResponse.ok("ok");
    }

    /**
     * 分页检索变量与常量。仅浏览普通变量且未指定来源时排除常量。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param projectId 所属项目主键
     * @param varType 字段值类型
     * @param keyword 用于匹配资源编码或名称的关键词
     * @param standaloneOnly 是否只列独立变量
     * @param varSource 变量来源，CONSTANT 表示常量
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param projectCode 项目编码筛选值
     * @param projectName 项目名称筛选值
     * @param varCode 变量原始编码筛选值
     * @param varLabel 变量展示名称筛选值
     * @return 筛选后的字段页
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

    /**
     * 从 Java 常量类提取原始常量名和值，批量创建审批草稿。需 {@code constant:upload} 权限。
     *
     * @param body 含 javaSource、projectId 和 scope 的对象
     * @return 导入常量和草稿创建情况
     */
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

    /**
     * 解析 JSON 输入字段，按原名提交输入变量草稿。需 {@code variable:upload} 权限。
     *
     * @param body 含 jsonContent、项目主键和作用域的对象
     * @return 批量解析与申请创建结果
     */
    @PostMapping("/import/inputs/json")
    @RequirePermission("variable:upload")
    public ApiResponse<Map<String, Object>> importInputsJson(@RequestBody Map<String, String> body) {
        String id = body.get("projectId");
        return ApiResponse.ok(governanceBatchImportService.importInputVariablesFromJson(
                id == null || id.isEmpty() ? null : Long.valueOf(id), body.getOrDefault("scope", "PROJECT"),
                body.get("jsonContent"), operatorResolver.resolve()));
    }

    /**
     * 从扁平 JSON 批量生成常量审批草稿。需 {@code constant:upload} 权限。
     *
     * @param body 含 jsonContent、项目主键和作用域的常量对象
     * @return 按原始键名生成的导入结果
     */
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

    /**
     * 加载项目可用的变量或常量，为选择器附上当前版本。
     *
     * @param projectId 所属项目主键
     * @param varSource 变量来源，CONSTANT 表示常量
     * @return 带版本信息的非分页变量目录
     */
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

    /**
     * 为变量编辑页加载选定作用域可引用的来源。
     *
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param projectId 所属项目主键
     * @return 可供来源配置使用的资源目录
     */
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

    /**
     * 核对新建或编辑权限及来源依赖后，预览未保存配置的实际取值。
     *
     * @param request 当前变量草稿及测试输入
     * @return 来源解析结果或字段和引用校验错误
     */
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

    /**
     * 查询单个变量或常量的定义。
     *
     * @param id 变量或常量主键
     * @return 指定主键的字段详情
     */
    @GetMapping("/{id:\\d+}")
    @RequirePermission(value="variable:view", anyOf={"builtin-variable:view","constant:view","builtin-constant:view"})
    public ApiResponse<RuleVariable> get(@PathVariable Long id) {
        return ApiResponse.ok(variableService.getById(id));
    }

    @jakarta.annotation.Resource
    private com.hengshucredit.rule.server.service.RuleDefinitionService historyRuleService;

    @jakarta.annotation.Resource
    private com.hengshucredit.rule.server.security.ConsoleProjectAccess caseProjectAccess;

    /**
     * 以给定输入测试已保存变量。传入历史根规则时要求同一可见项目，并仅在调用期间安装规则上下文。
     *
     * @param variableId 目标变量主键
     * @param rootDefinitionId 可选的历史统计根规则主键
     * @param params 本次取值所需的业务输入
     * @return 变量来源的执行结果及诊断
     */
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

    /**
     * 旧入口用于创建变量，历史保存逻辑在脚本名为空时复用变量原始编码。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param variable 变量原始编码、字段类型和取值配置
     * @return 通过 HTTP 访问时返回 409，方法本身返回保存后的变量配置或参数校验错误
     */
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

    /**
     * 旧入口用于修改变量的字段属性与取值来源。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param variable 变量原始编码、字段类型和取值配置
     * @return 通过 HTTP 访问时返回 409，方法本身返回变量更新结果
     */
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

    /**
     * 旧入口用于将项目变量或常量转入全局作用域。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 变量或常量主键
     * @return 通过 HTTP 访问时返回 409，方法本身返回转换结果或约束错误
     */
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

    /**
     * 旧入口用于删除变量及其枚举选项。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 变量或常量主键
     * @return 通过 HTTP 访问时返回 409，方法本身返回删除结果
     */
    @DeleteMapping("/{id:\\d+}")
    @GovernedProjectionMutation
    public ApiResponse<Void> delete(@PathVariable Long id) {
        variableService.deleteWithOptions(id);
        return ApiResponse.ok();
    }

    /**
     * 按变量主键读取枚举值及其标签。
     *
     * @param variableId 目标变量主键
     * @return 可选值列表
     */
    @GetMapping("/{variableId:\\d+}/options")
    @RequirePermission(value="variable:view", anyOf={"builtin-variable:view","constant:view","builtin-constant:view"})
    public ApiResponse<List<RuleVariableOption>> getOptions(@PathVariable Long variableId) {
        return ApiResponse.ok(variableService.getOptions(variableId));
    }

    /**
     * 旧入口用于保存指定变量的枚举选项。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param variableId 目标变量主键
     * @param options 该变量新的候选值和展示顺序
     * @return 通过 HTTP 访问时返回 409，方法本身返回选项保存结果
     */
    @PostMapping("/{variableId:\\d+}/options")
    @GovernedProjectionMutation
    public ApiResponse<Void> saveOptions(@PathVariable Long variableId, @RequestBody List<RuleVariableOption> options) {
        variableService.saveOptions(variableId, options);
        return ApiResponse.ok();
    }

    /**
     * 为项目设计器加载可引用字段的树形目录。
     *
     * @param projectId 所属项目主键
     * @return 变量及对象层级信息
     */
    @GetMapping("/tree/{projectId:\\d+}")
    @RequirePermission(value="variable:view", anyOf={"builtin-variable:view","constant:view","builtin-constant:view"})
    public ApiResponse<Map<String, Object>> tree(@PathVariable Long projectId) {
        return ApiResponse.ok(dataObjectService.getVariableTree(projectId));
    }

    /**
     * 使用项目范围内的默认参数批量编译并试运行规则。需 {@code rule:edit} 权限。
     *
     * @param projectId 所属项目主键
     * @return 逐条规则的编译、执行状态和失败原因
     */
    @PostMapping("/batch-validate/{projectId:\\d+}")
    @RequirePermission("rule:edit")
    public ApiResponse<List<RuleValidationResult>> batchValidate(@PathVariable Long projectId) {
        return ApiResponse.ok(batchTestService.validateProjectRules(projectId));
    }

    /**
     * 在可访问范围内跨项目执行批量规则校验。需 {@code rule:edit} 权限。
     *
     * @return 各条规则的校验结果
     */
    @PostMapping("/batch-validate")
    @RequirePermission("rule:edit")
    public ApiResponse<List<RuleValidationResult>> batchValidateAll() {
        return ApiResponse.ok(batchTestService.validateAllRules());
    }

    /** 变更后尝试同步字段结构，出现同步异常时不影响原业务返回。 */
    private void trySyncSchema() {
        try {
            schemaSyncService.syncAndGetStatus();
        } catch (Exception ignored) {
        }
    }
    @jakarta.annotation.Resource
    private org.springframework.jdbc.core.JdbcTemplate testCaseJdbc;

    /**
     * 查询变量对应的测试用例并保留大整数标识精度。
     *
     * @param id 变量或常量主键
     * @return 用例编号、测试参数及预期内容
     */
    @GetMapping("/{id}/test-cases")
    @RequirePermission(value="variable:view", anyOf={"builtin-variable:view","constant:view","builtin-constant:view"})
    public ApiResponse<java.util.List<Map<String,Object>>> testCases(@PathVariable Long id) {
        if (variableService.getById(id) == null) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "测试资源不存在");
        return ApiResponse.ok(testCaseJdbc.queryForList("SELECT CAST(id AS CHAR) AS id, context_definition_id AS contextDefinitionId, case_code AS code, case_name AS name, params_json AS paramsJson, expected_json AS expectedJson FROM rule_variable_test_case WHERE variable_id=? ORDER BY id", id));
    }
}
