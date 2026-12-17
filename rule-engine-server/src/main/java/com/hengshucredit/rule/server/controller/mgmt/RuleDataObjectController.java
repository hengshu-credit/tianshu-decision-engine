package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.hengshucredit.rule.model.entity.RuleDataObject;
import com.hengshucredit.rule.model.dto.RuleValidationIssue;
import com.hengshucredit.rule.server.service.DataObjectFieldReferenceValidator;
import com.hengshucredit.rule.model.entity.RuleDataObjectField;
import com.hengshucredit.rule.model.entity.RuleDataObjectFieldOption;
import com.hengshucredit.rule.server.governance.GovernanceBatchImportService;
import com.hengshucredit.rule.server.governance.GovernedProjectionMutation;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import com.hengshucredit.rule.server.service.RuleDataObjectService;
import com.hengshucredit.rule.server.service.SchemaSyncService;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import jakarta.annotation.Resource;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** 维护结构化数据对象和字段树。导入保留原字段名称并生成审批草稿，现有对象通过主键关联字段及枚举项。 */
@RestController
@RequestMapping("/api/rule/dataobject")
public class RuleDataObjectController {

    @Resource
    private RuleDataObjectService dataObjectService;
    @Resource private com.hengshucredit.rule.server.security.ConsoleResourceAccess resourceAccess;

    @Resource
    private SchemaSyncService schemaSyncService;

    @Resource
    private GovernanceBatchImportService governanceBatchImportService;

    @Resource
    private ConsoleOperatorResolver operatorResolver;

    @Resource
    private DataObjectFieldReferenceValidator fieldReferenceValidator;

    /**
     * 校验编辑权限后检查候选字段的引用关系，不写入字段。
     *
     * @param objectId 所属数据对象主键
     * @param field 包含原始字段名和引用主键的对象字段配置
     * @return 引用缺失、类型不兼容等校验问题列表
     */
    @PostMapping("/{objectId:\\d+}/field/validate-reference")
    @RequirePermission(value="object:edit",anyOf="builtin-object:edit")
    public ApiResponse<List<RuleValidationIssue>> validateFieldReference(
            @PathVariable Long objectId, @RequestBody RuleDataObjectField field) {
        if (resourceAccess != null) resourceAccess.require("DATA_OBJECT",objectId,"edit");
        return ApiResponse.ok(fieldReferenceValidator.validateCandidate(objectId, field));
    }

    /**
     * 从 Java 源码解析原始属性并创建对象导入草稿。需 {@code object:upload} 权限。
     *
     * @param body 含 javaSource、projectId、scope 和 objectType 的导入内容
     * @return 批量解析与草稿创建结果
     */
    @PostMapping("/import/java")
    @RequirePermission("object:upload")
    public ApiResponse<Map<String, Object>> importJava(@RequestBody Map<String, String> body) {
        String pidStr = body.get("projectId");
        Long projectId = pidStr != null && !pidStr.isEmpty() ? Long.valueOf(pidStr) : null;
        String scope = body.getOrDefault("scope", "PROJECT");
        String objectType = body.getOrDefault("objectType", "INPUT");
        String javaSource = body.get("javaSource");
        Map<String, Object> result =
                governanceBatchImportService.importDataObjectsFromJava(
                        projectId, scope, javaSource, objectType,
                        operatorResolver.resolve());
        return ApiResponse.ok(result);
    }

    /**
     * 以 UTF-8 读取上传的 Java 源文件并走对象草稿导入流程。需 {@code object:upload} 权限。
     *
     * @param projectId 所属项目主键
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param objectType 对象用途，默认 INPUT
     * @param file 含实体定义的 Java 源文件
     * @return 解析生成的对象及其审批草稿信息
     * @throws Exception 读取导入的Java文件失败
     */
    @PostMapping("/import/java-file")
    @RequirePermission("object:upload")
    public ApiResponse<Map<String, Object>> importJavaFile(
            @RequestParam(required = false) Long projectId,
            @RequestParam(defaultValue = "PROJECT") String scope,
            @RequestParam(defaultValue = "INPUT") String objectType,
            @RequestParam("file") MultipartFile file) throws Exception {
        String javaSource = new String(file.getBytes(), StandardCharsets.UTF_8);
        Map<String, Object> result =
                governanceBatchImportService.importDataObjectsFromJava(
                        projectId, scope, javaSource, objectType,
                        operatorResolver.resolve());
        return ApiResponse.ok(result);
    }

    /**
     * 将 JSON 的字段和嵌套层级解析为数据对象草稿。需 {@code object:upload} 权限。
     *
     * @param body 含 jsonContent、objectCode、项目范围和对象用途的配置
     * @return 对象和子字段的导入结果
     */
    @PostMapping("/import/json")
    @RequirePermission("object:upload")
    public ApiResponse<Map<String, Object>> importJson(@RequestBody Map<String, String> body) {
        String pidStr = body.get("projectId");
        Long projectId = pidStr != null && !pidStr.isEmpty() ? Long.valueOf(pidStr) : null;
        String scope = body.getOrDefault("scope", "PROJECT");
        String objectType = body.getOrDefault("objectType", "INPUT");
        String objectCode = body.get("objectCode");
        String jsonContent = body.get("jsonContent");
        Map<String, Object> result =
                governanceBatchImportService.importDataObjectsFromJson(
                        projectId, scope, jsonContent, objectCode,
                        objectType, operatorResolver.resolve());
        return ApiResponse.ok(result);
    }

    /**
     * 从建表 DDL 解析数据对象与字段并生成审批草稿，不执行源 SQL。需 {@code object:upload} 权限。
     *
     * @param body 含 ddlSource、项目范围和对象用途的配置
     * @return 表结构解析和草稿创建结果
     */
    @PostMapping("/import/ddl")
    @RequirePermission("object:upload")
    public ApiResponse<Map<String, Object>> importDdl(@RequestBody Map<String, String> body) {
        String pidStr = body.get("projectId");
        Long projectId = pidStr != null && !pidStr.isEmpty() ? Long.valueOf(pidStr) : null;
        String scope = body.getOrDefault("scope", "PROJECT");
        String objectType = body.getOrDefault("objectType", "INPUT");
        String ddlSource = body.get("ddlSource");
        Map<String, Object> result =
                governanceBatchImportService.importDataObjectsFromDdl(
                        projectId, scope, ddlSource, objectType,
                        operatorResolver.resolve());
        return ApiResponse.ok(result);
    }

    /**
     * 旧入口用于按对象是否已有主键选择新增或更新，并尝试同步字段结构。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param obj 对象的原始编码、作用域和来源定义
     * @return 通过 HTTP 访问时返回 409，方法本身返回写入的数据对象主键
     */
    @PostMapping
    @GovernedProjectionMutation
    public ApiResponse<Long> createOrUpdate(@RequestBody RuleDataObject obj) {
        if (obj.getId() != null) {
            dataObjectService.updateById(obj);
            trySyncSchema();
            return ApiResponse.ok(obj.getId());
        } else {
            dataObjectService.save(obj);
            trySyncSchema();
            return ApiResponse.ok(obj.getId());
        }
    }

    /**
     * 旧入口用于使用路径主键更新对象并尝试同步结构。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 数据对象主键
     * @param obj 对象的原始编码、作用域和来源定义
     * @return 通过 HTTP 访问时返回 409，方法本身返回对象更新结果
     */
    @PutMapping("/{id:\\d+}")
    @GovernedProjectionMutation
    public ApiResponse<Void> update(@PathVariable Long id, @RequestBody RuleDataObject obj) {
        obj.setId(id);
        dataObjectService.updateById(obj);
        trySyncSchema();
        return ApiResponse.ok();
    }

    /**
     * 旧入口用于将项目级对象及其字段转为全局并尝试同步结构。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 数据对象主键
     * @return 通过 HTTP 访问时返回 409，方法本身返回转换结果或约束错误
     */
    @PostMapping("/toGlobal/{id:\\d+}")
    @GovernedProjectionMutation
    public ApiResponse<Void> toGlobal(@PathVariable Long id) {
        try {
            dataObjectService.toGlobal(id);
            trySyncSchema();
            return ApiResponse.ok();
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 列出当前项目中可选择的数据对象。
     *
     * @param projectId 所属项目主键
     * @return 供选择器使用的对象清单
     */
    @GetMapping("/project/{projectId:\\d+}")
    @RequirePermission(value="object:view", anyOf={"builtin-object:view"})
    public ApiResponse<List<RuleDataObject>> listByProject(@PathVariable Long projectId) {
        return ApiResponse.ok(dataObjectService.listByProject(projectId));
    }

    /**
     * 按项目、来源及对象编码筛选对象列表。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param projectId 所属项目主键
     * @param projectCode 项目编码筛选值
     * @param projectName 项目名称筛选值
     * @param sourceType 对象来源类型筛选值
     * @param objectCode 对象编码筛选值
     * @return 满足条件的数据对象页
     */
    @GetMapping("/page")
    @RequirePermission(value="object:view", anyOf={"builtin-object:view"})
    public ApiResponse<IPage<RuleDataObject>> page(
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) String projectName,
            @RequestParam(required = false) String sourceType,
            @RequestParam(required = false) String objectCode) {
        return ApiResponse.ok(dataObjectService.pageList(pageNum, pageSize, scope, projectId, projectCode, projectName, sourceType, objectCode));
    }

    /**
     * 按筛选条件加载对象及嵌套字段，供跨项目浏览。
     *
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param projectId 所属项目主键
     * @param projectCode 项目编码筛选值
     * @param projectName 项目名称筛选值
     * @param sourceType 对象来源类型筛选值
     * @param objectCode 对象编码筛选值
     * @return 按对象组织的字段树
     */
    @GetMapping("/tree")
    @RequirePermission(value="object:view", anyOf={"builtin-object:view"})
    public ApiResponse<Map<String, Object>> treeAll(
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) String projectName,
            @RequestParam(required = false) String sourceType,
            @RequestParam(required = false) String objectCode) {
        return ApiResponse.ok(dataObjectService.getVariableTreeAll(scope, projectId, projectCode, projectName, sourceType, objectCode));
    }

    /**
     * 查看单个数据对象及其字段。
     *
     * @param id 数据对象主键
     * @return 对象与关联字段信息，缺失时返回资源错误
     */
    @GetMapping("/{id:\\d+}")
    @RequirePermission(value="object:view", anyOf={"builtin-object:view"})
    public ApiResponse<Map<String, Object>> get(@PathVariable Long id) {
        Map<String, Object> data = dataObjectService.getObjectWithVariables(id);
        return data != null ? ApiResponse.ok(data) : ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "数据对象不存在");
    }

    /**
     * 为指定项目建立可选对象与字段的层级结构。
     *
     * @param projectId 所属项目主键
     * @return 包含项目可见字段的树形结果
     */
    @GetMapping("/tree/{projectId:\\d+}")
    @RequirePermission(value="object:view", anyOf={"builtin-object:view"})
    public ApiResponse<Map<String, Object>> tree(@PathVariable Long projectId) {
        return ApiResponse.ok(dataObjectService.getVariableTree(projectId));
    }

    /**
     * 旧入口用于修改数据对象的输入或输出用途。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 数据对象主键
     * @param body 包含 objectType 的请求
     * @return 通过 HTTP 访问时返回 409，方法本身返回对象用途调整结果
     */
    @PutMapping("/{id:\\d+}/type")
    @GovernedProjectionMutation
    public ApiResponse<Void> updateType(@PathVariable Long id, @RequestBody Map<String, String> body) {
        dataObjectService.updateObjectType(id, body.get("objectType"));
        return ApiResponse.ok();
    }

    /**
     * 旧入口用于更新数据对象的脚本引用名称，保留原始命名。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 数据对象主键
     * @param body 包含 scriptName 的请求
     * @return 通过 HTTP 访问时返回 409，方法本身返回脚本名更新结果
     */
    @PutMapping("/{id:\\d+}/script-name")
    @GovernedProjectionMutation
    public ApiResponse<Void> updateScriptName(@PathVariable Long id, @RequestBody Map<String, String> body) {
        dataObjectService.updateScriptName(id, body.get("scriptName"));
        return ApiResponse.ok();
    }

    /**
     * 旧入口用于删除指定对象及其关联字段，并尝试同步结构。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 数据对象主键
     * @return 通过 HTTP 访问时返回 409，方法本身返回删除结果
     */
    @DeleteMapping("/{id:\\d+}")
    @GovernedProjectionMutation
    public ApiResponse<Void> delete(@PathVariable Long id) {
        dataObjectService.deleteWithVariables(id);
        trySyncSchema();
        return ApiResponse.ok();
    }

    /**
     * 旧入口用于在指定数据对象下新增一项字段定义。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param objectId 所属数据对象主键
     * @param field 包含原始字段名和引用主键的对象字段配置
     * @return 通过 HTTP 访问时返回 409，方法本身返回写入的对象字段
     */
    @PostMapping("/{objectId:\\d+}/field")
    @GovernedProjectionMutation
    public ApiResponse<RuleDataObjectField> createField(@PathVariable Long objectId, @RequestBody RuleDataObjectField field) {
        return ApiResponse.ok(dataObjectService.createObjectField(objectId, field));
    }

    /**
     * 旧入口用于调整已有对象字段和引用配置并尝试同步结构。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param field 包含原始字段名和引用主键的对象字段配置
     * @return 通过 HTTP 访问时返回 409，方法本身返回字段更新结果
     */
    @PutMapping("/field")
    @GovernedProjectionMutation
    public ApiResponse<Void> updateField(@RequestBody RuleDataObjectField field) {
        dataObjectService.updateObjectField(field);
        trySyncSchema();
        return ApiResponse.ok();
    }

    /**
     * 旧入口用于删除对象字段及其枚举选项，并尝试同步结构。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param fieldId 对象字段主键
     * @return 通过 HTTP 访问时返回 409，方法本身返回字段删除结果
     */
    @DeleteMapping("/field/{fieldId:\\d+}")
    @GovernedProjectionMutation
    public ApiResponse<Void> deleteField(@PathVariable Long fieldId) {
        dataObjectService.deleteObjectField(fieldId);
        trySyncSchema();
        return ApiResponse.ok();
    }

    /**
     * 为对象字段加载已配置的候选取值。
     *
     * @param fieldId 对象字段主键
     * @return 字段枚举值及展示标签
     */
    @GetMapping("/field/{fieldId:\\d+}/options")
    @RequirePermission(value="object:view", anyOf={"builtin-object:view"})
    public ApiResponse<List<RuleDataObjectFieldOption>> getFieldOptions(@PathVariable Long fieldId) {
        return ApiResponse.ok(dataObjectService.getFieldOptions(fieldId));
    }

    /**
     * 旧入口用于按字段主键保存整组选项。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param fieldId 对象字段主键
     * @param options 该对象字段的候选值、标签及展示顺序
     * @return 通过 HTTP 访问时返回 409，方法本身返回选项保存结果
     */
    @PostMapping("/field/{fieldId:\\d+}/options")
    @GovernedProjectionMutation
    public ApiResponse<Void> saveFieldOptions(@PathVariable Long fieldId, @RequestBody List<RuleDataObjectFieldOption> options) {
        dataObjectService.saveFieldOptions(fieldId, options);
        trySyncSchema();
        return ApiResponse.ok();
    }

    /** 字段结构变更后尝试同步关联配置，同步异常不会覆盖原写入结果。 */
    private void trySyncSchema() {
        try {
            schemaSyncService.syncAndGetStatus();
        } catch (Exception ignored) {}
    }
}
