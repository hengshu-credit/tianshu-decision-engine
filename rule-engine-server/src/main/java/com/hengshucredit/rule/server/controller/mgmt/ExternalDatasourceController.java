package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.server.governance.GovernedProjectionMutation;
import com.hengshucredit.rule.server.service.DatasourceAuthPreviewService;
import com.hengshucredit.rule.server.service.ExternalApiInvokeService;
import com.hengshucredit.rule.server.service.ExternalStepResponsePreview;
import com.hengshucredit.rule.server.service.RuleExternalApiConfigService;
import com.hengshucredit.rule.server.service.RuleExternalDatasourceService;
import org.springframework.web.bind.annotation.*;

import jakarta.annotation.Resource;
import java.util.Collections;
import java.util.Map;

/** 管理供应商数据源与外数接口。区分只生成预览、调用已存配置以及用编辑中配置实际试运行，恢复任务须属于当前操作人。 */
@RestController
@RequestMapping("/api/rule/datasource")
public class ExternalDatasourceController {

    @Resource private com.hengshucredit.rule.server.service.ExternalApiTrialService trialService;
    @Resource private com.hengshucredit.rule.server.service.ConsoleOperatorResolver operatorResolver;
    @Resource private com.hengshucredit.rule.server.governance.VariableSourceReferenceValidator sourceReferenceValidator;

    /**
     * 校验配置和参数均为对象后，为当前操作人创建外数试运行。需 {@code datasource:test} 权限。
     *
     * @param body 含 config、params 及可选 requestKey 的请求
     * @return 试运行标识和初始状态，结构错误时返回参数说明
     */
    @PostMapping("/api-config/trials")
    @com.hengshucredit.rule.server.security.RequirePermission("datasource:test")
    @SuppressWarnings("unchecked")
    public ApiResponse<Map<String, Object>> createTrial(@RequestBody Map<String, Object> body) {
        if (!(body.get("params") instanceof Map<?, ?>)) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PARAMETER_INVALID, "试运行参数必须是 JSON 对象");
        if (!(body.get("config") instanceof Map<?, ?>)) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PARAMETER_INVALID, "API接口配置必须是 JSON 对象");
        try {
            RuleExternalApiConfig config = JSON.parseObject(JSON.toJSONString(body.get("config")), RuleExternalApiConfig.class);
            return ApiResponse.ok(trialService.create(operatorResolver.resolve(), (String) body.get("requestKey"),
                    config, (Map<String, Object>) body.get("params")));
        } catch (IllegalArgumentException error) { return ApiResponse.fail(error); }
    }

    /**
     * 查询当前操作人的试运行历史。
     *
     * @return 可继续查看的试运行摘要列表
     */
    @GetMapping("/api-config/trials")
    public ApiResponse<java.util.List<Map<String, Object>>> listTrials() {
        return ApiResponse.ok(trialService.list(operatorResolver.resolve()));
    }

    /**
     * 按当前操作人和试运行标识读取进度。
     *
     * @param trialId 当前操作人名下的试运行标识
     * @return 试运行详情或标识无效的原因
     */
    @GetMapping("/api-config/trials/{trialId}")
    public ApiResponse<Map<String, Object>> getTrial(@PathVariable String trialId) {
        try { return ApiResponse.ok(trialService.get(operatorResolver.resolve(), trialId)); }
        catch (IllegalArgumentException error) { return ApiResponse.fail(error); }
    }

    /**
     * 在原试运行上恢复未完成的外数处理。需 {@code datasource:test} 权限。
     *
     * @param trialId 当前操作人名下的试运行标识
     * @return 恢复后的任务状态和可用结果
     */
    @PostMapping("/api-config/trials/{trialId}/resume")
    @com.hengshucredit.rule.server.security.RequirePermission("datasource:test")
    public ApiResponse<Map<String, Object>> resumeTrial(@PathVariable String trialId) {
        try { return ApiResponse.ok(trialService.resume(operatorResolver.resolve(), trialId)); }
        catch (IllegalArgumentException error) { return ApiResponse.fail(error); }
    }

    /**
     * 请求取消当前操作人的试运行。需 {@code datasource:test} 权限。
     *
     * @param trialId 当前操作人名下的试运行标识
     * @return 取消后的状态或无法取消的原因
     */
    @PostMapping("/api-config/trials/{trialId}/cancel")
    @com.hengshucredit.rule.server.security.RequirePermission("datasource:test")
    public ApiResponse<Map<String, Object>> cancelTrial(@PathVariable String trialId) {
        try { return ApiResponse.ok(trialService.cancel(operatorResolver.resolve(), trialId)); }
        catch (IllegalArgumentException error) { return ApiResponse.fail(error); }
    }

    @Resource
    private RuleExternalDatasourceService datasourceService;

    @Resource
    private DatasourceAuthPreviewService authPreview;

    @Resource
    private RuleExternalApiConfigService apiConfigService;
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.service.ResourceVersionService sourceVersions;

    @Resource
    private ExternalApiInvokeService externalApiInvokeService;

    /**
     * 按项目、鉴权方式和启停状态检索外数数据源。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param projectId 所属项目主键
     * @param projectCode 项目编码筛选值
     * @param projectName 项目名称筛选值
     * @param datasourceCode 数据源编码筛选值
     * @param datasourceName 数据源名称筛选值
     * @param authType 调用时使用的鉴权方式
     * @param status 要筛选的状态
     * @return 可见的供应商配置页
     */
    @GetMapping("/list")
    public ApiResponse<IPage<RuleExternalDatasource>> list(
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) String projectName,
            @RequestParam(required = false) String datasourceCode,
            @RequestParam(required = false) String datasourceName,
            @RequestParam(required = false) String authType,
            @RequestParam(required = false) Integer status) {
        return ApiResponse.ok(datasourceService.pageList(pageNum, pageSize, scope, projectId, projectCode, projectName,
                datasourceCode, datasourceName, authType, status));
    }

    /**
     * 打开供应商数据源详情。
     *
     * @param id 外数数据源主键
     * @return 指定数据源配置
     */
    @GetMapping("/{id:\\d+}")
    public ApiResponse<RuleExternalDatasource> get(@PathVariable Long id) {
        return ApiResponse.ok(datasourceService.getById(id));
    }

    /**
     * 旧入口用于应用默认值并新增供应商数据源。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param datasource 供应商地址、鉴权及默认策略
     * @return 通过 HTTP 访问时返回 409，方法本身返回新增结果
     */
    @PostMapping
    @GovernedProjectionMutation
    public ApiResponse<Void> create(@RequestBody RuleExternalDatasource datasource) {
        datasourceService.saveWithDefaults(datasource);
        return ApiResponse.ok();
    }

    /**
     * 旧入口用于更新供应商地址与默认鉴权策略。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param datasource 供应商地址、鉴权及默认策略
     * @return 通过 HTTP 访问时返回 409，方法本身返回配置更新结果
     */
    @PutMapping
    @GovernedProjectionMutation
    public ApiResponse<Void> update(@RequestBody RuleExternalDatasource datasource) {
        datasourceService.updateWithDefaults(datasource);
        return ApiResponse.ok();
    }

    /**
     * 旧入口用于先移除数据源下属接口，再删除供应商数据源。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 外数数据源主键
     * @return 通过 HTTP 访问时返回 409，方法本身返回删除结果
     */
    @DeleteMapping("/{id:\\d+}")
    @GovernedProjectionMutation
    public ApiResponse<Void> delete(@PathVariable Long id) {
        apiConfigService.deleteByDatasourceId(id);
        datasourceService.removeById(id);
        return ApiResponse.ok();
    }

    /**
     * 按供应商、项目和调用模式筛选外数接口。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param datasourceId 所属数据源主键
     * @param projectId 所属项目主键
     * @param projectCode 项目编码筛选值
     * @param projectName 项目名称筛选值
     * @param datasourceCode 数据源编码筛选值
     * @param apiCode 接口编码筛选值
     * @param apiName 接口名称筛选值
     * @param requestMode 同步或异步调用模式
     * @param status 要筛选的状态
     * @return 满足条件的接口配置页
     */
    @GetMapping("/api-config/list")
    public ApiResponse<IPage<RuleExternalApiConfig>> listApiConfigs(
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
            @RequestParam(required = false) Long datasourceId,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) String projectName,
            @RequestParam(required = false) String datasourceCode,
            @RequestParam(required = false) String apiCode,
            @RequestParam(required = false) String apiName,
            @RequestParam(required = false) String requestMode,
            @RequestParam(required = false) Integer status) {
        return ApiResponse.ok(apiConfigService.pageList(pageNum, pageSize, datasourceId, projectId, projectCode, projectName,
                datasourceCode, apiCode, apiName, requestMode, status));
    }

    /**
     * 为变量或对象的来源选择器查找当前项目可引用的接口。
     *
     * @param projectId 所属项目主键
     * @return 经过引用范围校验的接口目录
     */
    @GetMapping("/api-config/available")
    public ApiResponse<java.util.List<Map<String, Object>>> availableApiConfigs(@RequestParam Long projectId) {
        return ApiResponse.ok(sourceReferenceValidator.apiReferenceCatalog(projectId));
    }

    /**
     * 读取单个外数接口的配置。
     *
     * @param id 外数接口配置主键
     * @return 指定接口的调用协议和字段映射
     */
    @GetMapping("/api-config/{id:\\d+}")
    public ApiResponse<RuleExternalApiConfig> getApiConfig(@PathVariable Long id) {
        return ApiResponse.ok(apiConfigService.getById(id));
    }

    /**
     * 从已启用接口的 V2 配置汇集主请求与各分支字段。移除请求头取值及默认值并禁止覆盖。
     *
     * @param id 外数接口配置主键
     * @return 字段绑定契约、可用响应字段和步骤标识，未启用或旧协议时返回错误
     */
    @GetMapping("/api-config/{id:\\d+}/binding-contract")
    public ApiResponse<Map<String, Object>> bindingContract(@PathVariable Long id,
            @RequestParam(required = false) Long businessVersionId) {
        RuleExternalApiConfig api = apiConfigService.getById(id);
        if (api == null || !Integer.valueOf(1).equals(api.getStatus())) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "外数 API 不存在或未启用");
        if (businessVersionId != null) {
            var head = sourceVersions.configurationVersion("EXTERNAL_API", id, businessVersionId);
            api = JSON.parseObject(head.getSnapshotJson(), RuleExternalApiConfig.class);
        }
        var specification = com.hengshucredit.rule.server.service.ExternalApiRequestPlan.specification(api);
        if (specification == null) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PARAMETER_INVALID, "外数 API 必须使用 V2 executionConfig");
        var fields = new java.util.ArrayList<>(com.hengshucredit.rule.server.service.ExternalApiRequestPlan.fields(specification));
        if (specification != null && specification.getJSONArray("requestBranches") != null) {
            for (Object raw : specification.getJSONArray("requestBranches")) fields.addAll(
                    com.hengshucredit.rule.server.service.ExternalApiRequestPlan.fields(JSON.parseObject(JSON.toJSONString(raw))));
        }
        fields.forEach(field -> { field.put("overridable", field.getBooleanValue("overridable")); if ("HEADER".equals(field.getString("location"))) { field.remove("value"); field.remove("defaultValue"); field.put("overridable", false); } });
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("apiConfigId", String.valueOf(id)); result.put("apiName", api.getApiName()); result.put("apiCode", api.getApiCode());
        result.put("bindingMode", "FIELDS");
        result.put("requestFields", fields);
        result.put("resultFields", com.hengshucredit.rule.server.service.ExternalApiResponseSchema.catalog(api));
        result.put("steps", specification == null || specification.getJSONArray("steps") == null ? java.util.List.of()
                : specification.getJSONArray("steps").stream().map(raw -> {
                    var step = JSON.parseObject(JSON.toJSONString(raw));
                    Map<String, Object> metadata = new java.util.LinkedHashMap<>();
                    for (String key : java.util.List.of("id", "name", "type")) metadata.put(key, step.get(key));
                    return metadata;
                }).toList());
        return ApiResponse.ok(result);
    }

    public ApiResponse<Map<String, Object>> bindingContract(Long id) {
        return bindingContract(id, null);
    }

    /**
     * 使用样本验证响应映射，指定步骤时只预览该步骤的处理结果。需 {@code datasource:test} 权限。
     *
     * @param id 外数接口配置主键
     * @param body 含 config、响应 sample 及可选 stepId 的对象
     * @return 样本处理结果或配置校验错误
     */
    @PostMapping("/api-config/{id:\\d+}/response-preview")
    @com.hengshucredit.rule.server.security.RequirePermission("datasource:test")
    public ApiResponse<Map<String, Object>> previewResponse(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        try {
            RuleExternalApiConfig api = JSON.parseObject(JSON.toJSONString(body.get("config")), RuleExternalApiConfig.class);
            api.setId(id);
            Map<String, Object> sample = body.get("sample") == null ? Map.of()
                    : com.hengshucredit.rule.server.artifact.CanonicalJson.readMap(
                            com.hengshucredit.rule.server.artifact.CanonicalJson.write(body.get("sample")));
            if (body.containsKey("stepId")) {
                String stepId = body.get("stepId") instanceof String text ? text : null;
                return ApiResponse.ok(ExternalStepResponsePreview.preview(externalApiInvokeService, api, stepId, sample));
            }
            return ApiResponse.ok(externalApiInvokeService.previewResponse(api, sample));
        } catch (IllegalArgumentException e) { return ApiResponse.fail(e); }
    }

    /**
     * 旧入口用于按默认策略补全外数接口配置并保存。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param config 外数接口的协议、字段映射和调用策略
     * @return 通过 HTTP 访问时返回 409，方法本身返回已创建的接口配置
     */
    @PostMapping("/api-config")
    @GovernedProjectionMutation
    public ApiResponse<RuleExternalApiConfig> createApiConfig(@RequestBody RuleExternalApiConfig config) {
        return ApiResponse.ok(apiConfigService.saveWithDefaults(config));
    }

    /**
     * 旧入口用于更新指定接口的请求协议和执行策略。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param config 外数接口的协议、字段映射和调用策略
     * @return 通过 HTTP 访问时返回 409，方法本身返回保存后的接口配置
     */
    @PutMapping("/api-config")
    @GovernedProjectionMutation
    public ApiResponse<RuleExternalApiConfig> updateApiConfig(@RequestBody RuleExternalApiConfig config) {
        return ApiResponse.ok(apiConfigService.updateWithDefaults(config));
    }

    /**
     * 旧入口用于按主键移除外数接口及关联配置。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 外数接口配置主键
     * @return 通过 HTTP 访问时返回 409，方法本身返回删除结果
     */
    @DeleteMapping("/api-config/{id:\\d+}")
    @GovernedProjectionMutation
    public ApiResponse<Void> deleteApiConfig(@PathVariable Long id) {
        apiConfigService.removeApiConfig(id);
        return ApiResponse.ok();
    }

    /**
     * 使用已保存配置实际调用外数接口，计费落库失败时保留已取得的响应。需 {@code datasource:test} 权限。
     *
     * @param id 外数接口配置主键
     * @param params 本次请求使用的业务参数
     * @return 外数业务结果及诊断，异常时返回对应平台错误
     */
    @PostMapping("/api-config/{id:\\d+}/invoke")
    @com.hengshucredit.rule.server.security.RequirePermission("datasource:test")
    public ApiResponse<Map<String, Object>> invokeApiConfig(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> params) {
        try {
            return invocationResult(externalApiInvokeService.invoke(id, params));
        } catch (ExternalApiInvokeService.BillingPersistenceException e) {
            return billingFailure(e);
        } catch (Exception e) {
            return invocationFailure(e);
        }
    }

    /**
     * 以编辑中的配置实际调用接口，目标主键以路径为准。需 {@code datasource:test} 权限。
     *
     * @param id 外数接口配置主键
     * @param body 必填 config 和可选 params，参数缺省时使用空对象
     * @return 试调用结果，计费持久化失败时仍携带已观测响应
     */
    @PostMapping("/api-config/{id:\\d+}/invoke-preview")
    @com.hengshucredit.rule.server.security.RequirePermission("datasource:test")
    @SuppressWarnings("unchecked")
    public ApiResponse<Map<String, Object>> invokeApiConfigPreview(@PathVariable Long id,
                                                         @RequestBody Map<String, Object> body) {
        try {
            RuleExternalApiConfig config = JSON.parseObject(
                    JSON.toJSONString(body.get("config")), RuleExternalApiConfig.class);
            if (config == null) {
                return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.REQUIRED_FIELD_MISSING, "API接口配置不能为空");
            }
            config.setId(id);
            Map<String, Object> params = body.get("params") instanceof Map
                    ? (Map<String, Object>) body.get("params") : Collections.emptyMap();
            return invocationResult(externalApiInvokeService.invoke(config, params));
        } catch (ExternalApiInvokeService.BillingPersistenceException e) {
            return billingFailure(e);
        } catch (Exception e) {
            return invocationFailure(e);
        }
    }

    /**
     * 将外数调用结果包装为平台响应，保留明确标记失败的原始结果对象。
     *
     * @param data 外数服务产生的结果及成败说明
     * @return 成功响应或携带数据的外数错误
     */
    private ApiResponse<Map<String, Object>> invocationResult(Map<String, Object> data) {
        return Boolean.FALSE.equals(data.get("success"))
                ? ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.EXTERNAL_API_ERROR,
                        (String) data.get("errorMessage"), data) : ApiResponse.ok(data);
    }

    /**
     * 在供应商已返回但账单写入异常时保留可核对的响应。
     *
     * @param error 执行后抛出的计费持久化异常
     * @return 含已观测响应数据的计费失败结果
     */
    private ApiResponse<Map<String, Object>> billingFailure(ExternalApiInvokeService.BillingPersistenceException error) {
        ApiResponse<Map<String, Object>> result = ApiResponse.fail(error);
        result.setData(error.getObservedResponse());
        return result;
    }

    /**
     * 按异常类型生成调用失败响应，未细分的系统错误归入外数接口错误。
     *
     * @param error 接口调用抛出的异常
     * @return 保留具体原因的平台失败响应
     */
    private ApiResponse<Map<String, Object>> invocationFailure(Exception error) {
        var code = com.hengshucredit.rule.model.PlatformErrors.classify(error);
        if (code == com.hengshucredit.rule.model.PlatformCode.SYSTEM_ERROR) {
            code = com.hengshucredit.rule.model.PlatformCode.EXTERNAL_API_ERROR;
        }
        return ApiResponse.fail(code, com.hengshucredit.rule.model.PlatformErrors.detail(error));
    }

    /**
     * 根据未保存配置和参数构造请求预览，供发送前确认报文。需 {@code datasource:test} 权限。
     *
     * @param id 外数接口配置主键
     * @param body 包含 config、params 和可选 previewToken 的对象
     * @return 请求预览或配置解析错误
     */
    @PostMapping("/api-config/{id:\\d+}/request-preview")
    @com.hengshucredit.rule.server.security.RequirePermission("datasource:test")
    @SuppressWarnings("unchecked")
    public ApiResponse<Map<String, Object>> previewApiConfigRequest(@PathVariable Long id,
                                                          @RequestBody Map<String, Object> body) {
        try {
            RuleExternalApiConfig config = JSON.parseObject(
                    JSON.toJSONString(body.get("config")), RuleExternalApiConfig.class);
            if (config == null) {
                return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.REQUIRED_FIELD_MISSING, "API接口配置不能为空");
            }
            config.setId(id);
            Map<String, Object> params = body.get("params") instanceof Map
                    ? (Map<String, Object>) body.get("params") : Collections.emptyMap();
            String previewToken = body.get("previewToken") == null
                    ? "" : String.valueOf(body.get("previewToken"));
            return ApiResponse.ok(externalApiInvokeService.previewRequest(config, params, previewToken));
        } catch (Exception e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 读取指定数据源在所选接口版本或草稿中的鉴权预览。需 {@code datasource:view} 权限。
     *
     * @param id 数据源主键
     * @param apiVersionId 关联的接口版本主键
     * @param requestId 关联的治理草稿主键
     * @return 鉴权预览，目标不可用时返回错误
     */
    @GetMapping("/{id:\\d+}/auth-preview")
    @com.hengshucredit.rule.server.security.RequirePermission("datasource:view")
    public ApiResponse<Map<String, Object>> previewDatasourceAuth(@PathVariable Long id,
            @RequestParam(required = false) Long apiVersionId, @RequestParam(required = false) Long requestId) {
        var preview = authPreview.preview(id, apiVersionId, requestId);
        if (preview == null) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND,
                "数据源或对应的鉴权修订不可用");
        return ApiResponse.ok(preview);
    }

    /**
     * 按数据源和测试参数执行鉴权检查。需 {@code datasource:test} 权限。
     *
     * @param id 要试验鉴权的数据源主键
     * @param params 本次请求使用的业务参数
     * @return 鉴权测试结果或外数调用失败原因
     */
    @PostMapping("/{id:\\d+}/auth-test")
    @com.hengshucredit.rule.server.security.RequirePermission("datasource:test")
    public ApiResponse<Map<String, Object>> testDatasourceAuth(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> params) {
        try {
            return ApiResponse.ok(externalApiInvokeService.testDatasourceAuth(id, params));
        } catch (Exception e) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.EXTERNAL_API_ERROR, e.getMessage());
        }
    }
    @jakarta.annotation.Resource
    private org.springframework.jdbc.core.JdbcTemplate testCaseJdbc;

    /**
     * 确认接口存在后查询关联测试用例。需 {@code datasource:view} 权限。
     *
     * @param id 外数接口配置主键
     * @return 按主键排列的测试用例，含输入和预期信息
     */
    @GetMapping("/api-config/{id}/test-cases")
    @com.hengshucredit.rule.server.security.RequirePermission("datasource:view")
    public ApiResponse<java.util.List<Map<String,Object>>> testCases(@PathVariable Long id) {
        if (apiConfigService.getById(id) == null) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "测试资源不存在");
        return ApiResponse.ok(testCaseJdbc.queryForList("SELECT CAST(id AS CHAR) AS id, case_code AS code, case_name AS name, params_json AS paramsJson, expected_json AS expectedJson FROM rule_api_test_case WHERE api_id=? ORDER BY id", id));
    }
}
