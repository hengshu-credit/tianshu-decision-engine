package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.model.entity.RuleFunctionVersion;
import com.hengshucredit.rule.model.dto.FunctionMethodCatalog;
import com.hengshucredit.rule.server.governance.GovernanceRequestView;
import com.hengshucredit.rule.server.governance.GovernedProjectionMutation;
import com.hengshucredit.rule.server.governance.LegacyGovernanceRestoreService;
import com.hengshucredit.rule.server.publish.RuleFunctionPushService;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import com.hengshucredit.rule.server.service.RuleFunctionService;
import com.hengshucredit.rule.server.service.FunctionMethodCatalogService;
import com.baomidou.mybatisplus.core.metadata.IPage;
import org.springframework.web.bind.annotation.*;

import jakarta.annotation.Resource;
import java.util.List;
import java.util.Map;

/** 提供脚本和原生函数的目录、签名分析、试算及历史恢复。原生方法发现与执行分别处理，未保存实现受额外权限约束。 */
@RestController
@RequestMapping("/api/rule/function")
public class RuleFunctionController {

    @Resource private com.hengshucredit.rule.server.mapper.GovernedResourceMapper governedResources;
    @Resource
    private RuleFunctionService functionService;

    @Resource
    private RuleFunctionPushService functionPushService;

    @Resource
    private LegacyGovernanceRestoreService legacyRestoreService;

    @Resource
    private ConsoleOperatorResolver operatorResolver;

    @Resource
    private FunctionMethodCatalogService methodCatalogService;
    @Resource
    private com.hengshucredit.rule.server.security.ConsoleProjectAccess projectAccess;

    @Resource private com.hengshucredit.rule.server.security.ConsoleResourceAccess resourceAccess;

    /**
     * 编辑中的脚本函数及其试算输入，运行前按创建或编辑场景核对权限。
     *
     * @param function 实现类型为 SCRIPT 的函数
     * @param params 本次调用使用的参数映射
     */
    public record ScriptTestRequest(RuleFunction function, Map<String, Object> params) {}

    /**
     * 仅试运行脚本函数。全局配置需可编辑，项目函数核对项目及目标的创建或编辑权限。
     *
     * @param request 编辑中的脚本和本次测试值
     * @return 脚本返回值及错误诊断
     */
    @PostMapping("/script-test")
    @RequirePermission(value="function:edit",anyOf={"function:create","builtin-function:edit"})
    public ApiResponse<Map<String, Object>> testScript(@RequestBody ScriptTestRequest request) {
        RuleFunction function = request.function();
        if (function == null || !"SCRIPT".equals(function.getImplType())) throw new IllegalArgumentException("请选择脚本函数");
        boolean global = "GLOBAL".equals(function.getScope());
        if (!global && (!"PROJECT".equals(function.getScope()) || function.getProjectId() == null || function.getProjectId() <= 0))
            throw new IllegalArgumentException("请选择函数所属项目");
        Long project = global ? 0L : function.getProjectId();
        if (global) projectAccess.requireGlobalEditable();
        else projectAccess.requireProject(project);
        if (function.getId() != null && resourceAccess != null) {
            resourceAccess.require("FUNCTION",function.getId(),"edit");
            resourceAccess.checkModules("FUNCTION",function.getId(),null,"edit",project);
        } else projectAccess.requirePermission("function:create",project);
        return functionTestResponse(functionService.testScript(function, request.params()));
    }

    /**
     * 检查 Java 类或 Spring Bean 的候选方法和精确签名，不调用实现。
     *
     * @param function 待检查的函数实现和参数定义
     * @return 方法目录及当前绑定的可用性说明
     */
    @PostMapping("/methods")
    @RequirePermission(value="function:view", anyOf={"builtin-function:view"})
    public ApiResponse<FunctionMethodCatalog> inspectMethods(@RequestBody RuleFunction function) {
        return ApiResponse.ok(methodCatalogService.inspect(function));
    }

    /**
     * 保存前核对参数或返回类型变化会影响哪些引用。
     *
     * @param function 待检查的函数实现和参数定义
     * @return 签名差异和受影响调用方
     */
    @PostMapping("/signature-impact")
    @RequirePermission(value="function:view", anyOf={"builtin-function:view"})
    public ApiResponse<com.hengshucredit.rule.model.dto.FunctionSignatureImpact> signatureImpact(@RequestBody RuleFunction function) {
        return ApiResponse.ok(functionService.signatureImpact(function));
    }

    /**
     * 在管理页按项目及可选作用域筛选函数。
     *
     * @param projectId 所属项目主键
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param projectCode 项目编码筛选值
     * @param projectName 项目名称筛选值
     * @param funcCode 脚本调用的函数编码
     * @param funcLabel 函数名称筛选值
     * @param implType SCRIPT、JAVA 或 BEAN 实现类型
     * @return 匹配的函数页
     */
    @GetMapping("/project/{projectId}")
    @RequirePermission(value="function:view", anyOf={"builtin-function:view"})
    public ApiResponse<IPage<RuleFunction>> listByProject(
            @PathVariable Long projectId,
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "20") int pageSize,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) String projectName,
            @RequestParam(required = false) String funcCode,
            @RequestParam(required = false) String funcLabel,
            @RequestParam(required = false) String implType) {
        return ApiResponse.ok(functionService.pageByProject(projectId, pageNum, pageSize, scope, projectCode, projectName, funcCode, funcLabel, implType));
    }

    /**
     * 在未固定项目的列表中按项目资料、函数名及实现方式检索。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param projectId 所属项目主键
     * @param projectCode 项目编码筛选值
     * @param projectName 项目名称筛选值
     * @param funcCode 脚本调用的函数编码
     * @param funcLabel 函数名称筛选值
     * @param implType SCRIPT、JAVA 或 BEAN 实现类型
     * @return 当前可见的函数页
     */
    @GetMapping("/list")
    @RequirePermission(value="function:view", anyOf={"builtin-function:view"})
    public ApiResponse<IPage<RuleFunction>> pageAll(
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "20") int pageSize,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) String projectName,
            @RequestParam(required = false) String funcCode,
            @RequestParam(required = false) String funcLabel,
            @RequestParam(required = false) String implType) {
        return ApiResponse.ok(functionService.pageAll(pageNum, pageSize, scope, projectId, projectCode, projectName, funcCode, funcLabel, implType));
    }

    /**
     * 为项目设计器加载全部可选函数，并查找当前生产版本号。
     *
     * @param projectId 所属项目主键
     * @return 非分页函数目录及兼容信息
     */
    @GetMapping("/project/{projectId}/all")
    @RequirePermission(value="function:view", anyOf={"builtin-function:view"})
    public ApiResponse<List<FunctionPickerOption>> listAllByProject(@PathVariable Long projectId) {
        var functions = functionService.listByProject(projectId);
        var versions = governedResources.productionVersions("FUNCTION", functions.stream().map(RuleFunction::getId).toList());
        return ApiResponse.ok(functions.stream().map(function -> new FunctionPickerOption(function,
                RuleFunctionService.supportsLegacyPdo(function), versions.get(function.getId()))).toList());
    }

    /**
     * 函数选择器中的一项，序列化时展开函数属性并附带版本标识。
     *
     * @param function 可选函数的元信息
     * @param supportsLegacyPdo 是否支持旧版 PDO 调用方式
     * @param displayVersion 当前生效业务版本号，无可用指针时为空
     */
    public record FunctionPickerOption(@com.fasterxml.jackson.annotation.JsonUnwrapped RuleFunction function,
                                       boolean supportsLegacyPdo, Integer displayVersion) { }

    /**
     * 按主键查看函数配置。
     *
     * @param id 函数主键
     * @return 可见的函数详情
     */
    @GetMapping("/{id}")
    @RequirePermission(value="function:view", anyOf={"builtin-function:view"})
    public ApiResponse<RuleFunction> getById(@PathVariable Long id) {
        return ApiResponse.ok(functionService.getById(id));
    }

    /**
     * 旧入口用于创建函数并准备相应的客户端变更通知。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param func 含作用域、签名和实现方式的函数定义
     * @return 通过 HTTP 访问时返回 409，方法本身返回创建结果
     */
    @PostMapping
    @GovernedProjectionMutation
    public ApiResponse<Void> create(@RequestBody RuleFunction func) {
        var message = functionPushService.prepare(func, pushAction(func));
        functionService.create(func);
        functionPushService.push(message);
        return ApiResponse.ok();
    }

    /**
     * 旧入口用于变更函数实现并通知客户端更新或移除。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param func 含作用域、签名和实现方式的函数定义
     * @return 通过 HTTP 访问时返回 409，方法本身返回更新结果
     */
    @PutMapping
    @GovernedProjectionMutation
    public ApiResponse<Void> update(@RequestBody RuleFunction func) {
        var message = functionPushService.prepare(func, pushAction(func));
        functionService.update(func);
        functionPushService.push(message);
        return ApiResponse.ok();
    }

    /**
     * 旧入口用于移除函数并按删除前的归属准备推送。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 函数主键
     * @return 通过 HTTP 访问时返回 409，方法本身返回删除结果
     */
    @DeleteMapping("/{id}")
    @GovernedProjectionMutation
    public ApiResponse<Void> delete(@PathVariable Long id) {
        RuleFunction func = functionService.getById(id);
        var message = func == null ? null
                : functionPushService.prepare(func, "FUNC_DELETE");
        functionService.delete(id);
        if (message != null) {
            functionPushService.push(message);
        }
        return ApiResponse.ok();
    }

    /**
     * 根据函数启用状态确定客户端缓存动作。
     *
     * @param function 待检查的函数实现和参数定义
     * @return 停用时为 FUNC_DELETE，其他情况为 FUNC_UPDATE
     */
    private String pushAction(RuleFunction function) {
        return function != null && Integer.valueOf(0).equals(function.getStatus())
                ? "FUNC_DELETE" : "FUNC_UPDATE";
    }

    /**
     * 通过函数编辑权限核验后，以给定输入测试已保存函数。
     *
     * @param id 函数主键
     * @param params 按函数参数配置提供的测试值
     * @return 函数执行数据或带失败原因的响应
     */
    @PostMapping("/{id}/test")
    @RequirePermission(value="function:edit",anyOf="builtin-function:edit")
    public ApiResponse<Map<String, Object>> test(@PathVariable Long id,
                                            @RequestBody(required = false) Map<String, Object> params) {
        try {
            if (resourceAccess != null) resourceAccess.require("FUNCTION",id,"edit");
            Map<String, Object> result = functionService.testFunction(id, params);
            return functionTestResponse(result);
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 将函数试算的显式失败转为平台函数错误，同时保留原诊断。
     *
     * @param result 函数运行结果映射
     * @return 含执行数据的成功或失败响应
     */
    private ApiResponse<Map<String, Object>> functionTestResponse(Map<String, Object> result) {
        return Boolean.FALSE.equals(result.get("success"))
                ? ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.FUNCTION_EXECUTION_ERROR,
                        (String) result.get("errorMessage"), result) : ApiResponse.ok(result);
    }

    /**
     * 为历史查询列出指定函数的版本。
     *
     * @param functionId 函数定义主键
     * @return 函数快照清单
     */
    @GetMapping("/versions/{functionId}")
    @RequirePermission(value="function:view", anyOf={"builtin-function:view"})
    public ApiResponse<List<RuleFunctionVersion>> listVersions(@PathVariable Long functionId) {
        return ApiResponse.ok(functionService.listVersions(functionId));
    }

    /**
     * 按版本号查看函数的历史实现。
     *
     * @param functionId 函数定义主键
     * @param version 要读取的历史版本号
     * @return 函数快照或版本不存在的提示
     */
    @GetMapping("/version/{functionId}/{version}")
    @RequirePermission(value="function:view", anyOf={"builtin-function:view"})
    public ApiResponse<RuleFunctionVersion> getVersion(@PathVariable Long functionId, @PathVariable Integer version) {
        RuleFunctionVersion snapshot = functionService.getVersion(functionId, version);
        return snapshot == null ? ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "Version not found") : ApiResponse.ok(snapshot);
    }

    /**
     * 对比两个函数版本的签名和实现配置。
     *
     * @param functionId 函数定义主键
     * @param leftVersion 对比基准版本号
     * @param rightVersion 待比较的版本号
     * @return 两次快照的差异信息
     */
    @GetMapping("/versionCompare/{functionId}")
    @RequirePermission(value="function:view", anyOf={"builtin-function:view"})
    public ApiResponse<Map<String, Object>> compareVersions(@PathVariable Long functionId,
                                                       @RequestParam Integer leftVersion,
                                                       @RequestParam Integer rightVersion) {
        try {
            return ApiResponse.ok(functionService.compareVersions(functionId, leftVersion, rightVersion));
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 由当前操作人申请恢复历史函数版本。
     *
     * @param functionId 函数定义主键
     * @param version 要读取的历史版本号
     * @param restoreMode NEW 新建业务版本，REUSE 复用来源业务版本号
     * @return 恢复治理申请或版本错误
     */
    @PostMapping("/rollback/{functionId}/{version}")
    @RequirePermission(value="function:edit",anyOf="builtin-function:edit")
    public ApiResponse<GovernanceRequestView> rollback(
            @PathVariable Long functionId,
            @PathVariable Integer version,
            @RequestParam(defaultValue = "NEW") String restoreMode) {
        try {
            return ApiResponse.ok(GovernanceRequestView.from(
                    legacyRestoreService.restoreFunction(
                            functionId, version, restoreMode,
                            operatorResolver.resolve())));
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

}
