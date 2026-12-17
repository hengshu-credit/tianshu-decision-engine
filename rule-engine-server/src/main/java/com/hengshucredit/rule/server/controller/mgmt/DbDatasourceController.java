package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.hengshucredit.rule.model.entity.RuleDbDatasource;
import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;
import com.hengshucredit.rule.server.governance.GovernedProjectionMutation;
import com.hengshucredit.rule.server.service.DBConnectPools;
import com.hengshucredit.rule.server.service.DatabaseQueryOptions;
import com.hengshucredit.rule.server.service.RuleDbDatasourceService;
import com.hengshucredit.rule.server.service.RuleRuntimeCallLogService;
import org.springframework.web.bind.annotation.*;

import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 管理外部数据库数据源。具备 database:test 权限的账户可测试连接或查询数据，成功和失败均记录调用日志。 */
@RestController
@RequestMapping("/api/rule/database")
public class DbDatasourceController {

    @Resource
    private RuleDbDatasourceService datasourceService;

    @Resource
    private DBConnectPools dbConnectPools;

    @Resource
    private RuleRuntimeCallLogService runtimeCallLogService;

    /**
     * 以数据库类型、项目和启停状态筛选连接配置。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param projectId 所属项目主键
     * @param projectCode 项目编码筛选值
     * @param projectName 项目名称筛选值
     * @param datasourceCode 数据源编码筛选值
     * @param datasourceName 数据源名称筛选值
     * @param dbType 数据库类型编码
     * @param status 要筛选的状态
     * @return 可见的数据库数据源页
     */
    @GetMapping("/list")
    public ApiResponse<IPage<RuleDbDatasource>> list(
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) String projectName,
            @RequestParam(required = false) String datasourceCode,
            @RequestParam(required = false) String datasourceName,
            @RequestParam(required = false) String dbType,
            @RequestParam(required = false) Integer status) {
        return ApiResponse.ok(datasourceService.pageList(pageNum, pageSize, scope, projectId, projectCode, projectName,
                datasourceCode, datasourceName, dbType, status));
    }

    /**
     * 查看指定数据库连接配置及已配置的凭据标记。
     *
     * @param id 数据库数据源主键
     * @return 供编辑的连接详情
     */
    @GetMapping("/{id:\\d+}")
    public ApiResponse<RuleDbDatasource> get(@PathVariable Long id) {
        return ApiResponse.ok(datasourceService.getDetail(id));
    }

    /**
     * 旧入口用于补齐数据库连接池默认值并创建数据源。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param datasource 数据库连接、认证和连接池配置
     * @return 通过 HTTP 访问时返回 409，方法本身返回新增配置的处理结果
     */
    @PostMapping
    @GovernedProjectionMutation
    public ApiResponse<Void> create(@RequestBody RuleDbDatasource datasource) {
        datasourceService.saveWithDefaults(datasource);
        return ApiResponse.ok();
    }

    /**
     * 旧入口用于按凭据变更意图更新数据库连接配置。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param datasource 数据库连接、认证和连接池配置
     * @return 通过 HTTP 访问时返回 409，方法本身返回更新配置的处理结果
     */
    @PutMapping
    @GovernedProjectionMutation
    public ApiResponse<Void> update(@RequestBody RuleDbDatasource datasource) {
        datasourceService.updateWithDefaults(datasource);
        return ApiResponse.ok();
    }

    /**
     * 旧入口用于删除指定数据库数据源并处理关联连接资源。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 数据库数据源主键
     * @return 通过 HTTP 访问时返回 409，方法本身返回删除配置的处理结果
     */
    @DeleteMapping("/{id:\\d+}")
    @GovernedProjectionMutation
    public ApiResponse<Void> delete(@PathVariable Long id) {
        datasourceService.deleteDatasource(id);
        return ApiResponse.ok();
    }

    /**
     * 测试已保存数据源的连通性并记录本次尝试。需 {@code database:test} 权限。
     *
     * @param id 数据库数据源主键
     * @return 连接成功提示或数据库错误说明
     */
    @PostMapping("/{id:\\d+}/test")
    @com.hengshucredit.rule.server.security.RequirePermission("database:test")
    public ApiResponse<String> testSavedConnection(@PathVariable Long id) {
        long start = System.currentTimeMillis();
        LocalDateTime startTime = LocalDateTime.now();
        RuleDbDatasource datasource = datasourceService.getById(id);
        try {
            datasourceService.testConnection(id);
            logDatabaseCall(datasource, "TEST_CONNECTION", buildDatabaseRequest(datasource, null, null, null, null, startTime),
                    buildDatabaseResponse("SUCCESS", "连接成功", null, null, null, startTime), true, null, System.currentTimeMillis() - start);
            return ApiResponse.ok("连接成功");
        } catch (Exception e) {
            logDatabaseCall(datasource, "TEST_CONNECTION", buildDatabaseRequest(datasource, null, null, null, null, startTime),
                    buildDatabaseResponse("FAILED", null, null, null, e.getMessage(), startTime), false, e.getMessage(), System.currentTimeMillis() - start);
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.DATABASE_ERROR, e.getMessage());
        }
    }

    /**
     * 用编辑中的参数试连数据库，记录草稿测试结果。需 {@code database:test} 权限。
     *
     * @param datasource 数据库连接、认证和连接池配置
     * @return 连接成功提示或数据库错误说明
     */
    @PostMapping("/test")
    @com.hengshucredit.rule.server.security.RequirePermission("database:test")
    public ApiResponse<String> testConnection(@RequestBody RuleDbDatasource datasource) {
        long start = System.currentTimeMillis();
        LocalDateTime startTime = LocalDateTime.now();
        try {
            datasourceService.testConnection(datasource);
            logDatabaseCall(datasource, "TEST_CONNECTION_DRAFT", buildDatabaseRequest(datasource, null, null, null, safeDatasourcePreview(datasource), startTime),
                    buildDatabaseResponse("SUCCESS", "连接成功", null, null, null, startTime), true, null, System.currentTimeMillis() - start);
            return ApiResponse.ok("连接成功");
        } catch (Exception e) {
            logDatabaseCall(datasource, "TEST_CONNECTION_DRAFT", buildDatabaseRequest(datasource, null, null, null, safeDatasourcePreview(datasource), startTime),
                    buildDatabaseResponse("FAILED", null, null, null, e.getMessage(), startTime), false, e.getMessage(), System.currentTimeMillis() - start);
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.DATABASE_ERROR, e.getMessage());
        }
    }

    /**
     * 在已保存的数据源上执行受限查询，记录参数、结果和耗时。需 {@code database:test} 权限。
     *
     * @param id 数据库数据源主键
     * @param body 含 sql、位置参数 params 及行数、超时和内容大小限制的请求
     * @return 按列名组织的结果行，异常时返回数据库错误
     */
    @PostMapping("/{id:\\d+}/query")
    @com.hengshucredit.rule.server.security.RequirePermission("database:test")
    public ApiResponse<List<Map<String, Object>>> query(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        long start = System.currentTimeMillis();
        LocalDateTime startTime = LocalDateTime.now();
        RuleDbDatasource datasource = datasourceService.getById(id);
        String sql = body.get("sql") == null ? null : String.valueOf(body.get("sql"));
        List<Object> params = new java.util.ArrayList<>();
        if (body.get("params") instanceof List<?> rawParams) params.addAll(rawParams);
        Integer maxRows = null;
        try {
            DatabaseQueryOptions options = DatabaseQueryOptions.from(body, 1000);
            maxRows = options.maxRows();
            List<Map<String, Object>> rows = dbConnectPools.query(id, sql, params, maxRows,
                    options.queryTimeoutSeconds(), options.maxContentBytes());
            Map<String, Object> request = buildDatabaseRequest(datasource, sql, params, maxRows, null, startTime);
            request.put("queryTimeoutSeconds", options.queryTimeoutSeconds());
            request.put("maxContentBytes", options.maxContentBytes());
            logDatabaseCall(datasource, "QUERY", request,
                    buildDatabaseResponse("SUCCESS", null, rows, null, null, startTime), true, null, System.currentTimeMillis() - start);
            return ApiResponse.ok(rows);
        } catch (Exception e) {
            logDatabaseCall(datasource, "QUERY", buildDatabaseRequest(datasource, sql, params, maxRows, null, startTime),
                    buildDatabaseResponse("FAILED", null, null, null, e.getMessage(), startTime), false, e.getMessage(), System.currentTimeMillis() - start);
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.DATABASE_ERROR, e.getMessage());
        }
    }

    /**
     * 组装数据库运行调用日志，区分查询、已保存配置测试及草稿试连。
     *
     * @param datasource 数据库连接、认证和连接池配置
     * @param actionType 调用动作编码
     * @param requestDetail 构造好的请求诊断信息
     * @param responseDetail 本次响应的诊断信息
     * @param success 调用是否成功
     * @param errorMessage 调用失败原因，成功时为空
     * @param costTimeMs 调用耗时毫秒数
     */
    private void logDatabaseCall(RuleDbDatasource datasource, String actionType, Object requestDetail,
                                 Object responseDetail, boolean success, String errorMessage, long costTimeMs) {
        if (runtimeCallLogService == null) {
            return;
        }
        RuleRuntimeCallLog log = new RuleRuntimeCallLog();
        log.setModuleType("DATABASE");
        log.setActionType(actionType);
        if (datasource != null) {
            log.setProjectId(datasource.getProjectId());
            log.setTargetRefId(datasource.getId());
            log.setTargetCode(datasource.getDatasourceCode());
            log.setTargetName(datasource.getDatasourceName());
            log.setRequestUrl(datasource.getJdbcUrl());
        } else {
            log.setRequestUrl(null);
        }
        log.setRequestMethod("SQL");
        log.setRequestBody(runtimeCallLogService.toJson(requestDetail));
        log.setResponseStatus(success ? 200 : 500);
        log.setResponseBody(runtimeCallLogService.toJson(responseDetail));
        log.setSuccess(success ? 1 : 0);
        log.setErrorMessage(errorMessage);
        log.setCostTimeMs(costTimeMs);
        runtimeCallLogService.safeSave(log);
    }

    /**
     * 为连接或查询日志整理数据源标识、参数顺序和查询限制。
     *
     * @param datasource 数据库连接、认证和连接池配置
     * @param sql 要执行的查询语句
     * @param params 按占位符顺序排列的查询参数
     * @param maxRows 最大返回行数
     * @param draftConfig 草稿试连时附带的已处理配置，可为空
     * @param startTime 本次测试开始时刻
     * @return 可写入调用日志的请求摘要
     */
    private Map<String, Object> buildDatabaseRequest(RuleDbDatasource datasource, String sql, List<Object> params,
                                                     Integer maxRows, Object draftConfig, LocalDateTime startTime) {
        LinkedHashMap<String, Object> request = new LinkedHashMap<>();
        request.put("connectionMode", datasource == null ? null : datasource.getConnectionMode());
        request.put("dbType", datasource == null ? null : datasource.getDbType());
        request.put("datasourceId", datasource == null ? null : datasource.getId());
        request.put("datasourceCode", datasource == null ? null : datasource.getDatasourceCode());
        request.put("datasourceName", datasource == null ? null : datasource.getDatasourceName());
        request.put("queryStatus", "RUNNING");
        request.put("startTime", startTime == null ? null : startTime.toString());
        request.put("sql", sql);
        request.put("params", params);
        request.put("paramFields", buildParamFields(params));
        request.put("maxRows", maxRows);
        request.put("draftConfig", draftConfig);
        return request;
    }

    /**
     * 汇总测试结果、数据行和错误，生成数据库调用的响应明细。
     *
     * @param status 调用的完成状态
     * @param message 连接测试提示等附加说明
     * @param rows 查询返回的数据行
     * @param extractedValue 从结果中提取的业务值，可为空
     * @param errorMessage 调用失败原因，成功时为空
     * @param startTime 本次测试开始时刻
     * @return 供调用日志序列化的响应对象
     */
    private Map<String, Object> buildDatabaseResponse(String status, Object message,
                                                      List<Map<String, Object>> rows, Object extractedValue,
                                                      String errorMessage, LocalDateTime startTime) {
        LinkedHashMap<String, Object> response = new LinkedHashMap<>();
        response.put("queryStatus", status);
        response.put("startTime", startTime == null ? null : startTime.toString());
        response.put("endTime", LocalDateTime.now().toString());
        response.put("message", message);
        response.put("rowCount", rows == null ? 0 : rows.size());
        response.put("rows", rows);
        response.put("extractedValue", extractedValue);
        if (errorMessage != null) {
            response.put("errorMessage", errorMessage);
        }
        return response;
    }

    /**
     * 给位置参数标注从 1 开始的索引和字段名，供日志逐项展示。
     *
     * @param params 按占位符顺序排列的查询参数
     * @return 按绑定顺序排列的字段，无参数时返回空列表
     */
    private List<Map<String, Object>> buildParamFields(List<Object> params) {
        if (params == null || params.isEmpty()) {
            return Collections.emptyList();
        }
        java.util.ArrayList<Map<String, Object>> fields = new java.util.ArrayList<>();
        for (int i = 0; i < params.size(); i++) {
            LinkedHashMap<String, Object> field = new LinkedHashMap<>();
            field.put("index", i + 1);
            field.put("field", "param" + (i + 1));
            field.put("value", params.get(i));
            fields.add(field);
        }
        return fields;
    }

    /**
     * 只选取草稿连接的展示属性，掩码密码字段。JDBC 地址和用户名按配置保留。
     *
     * @param datasource 数据库连接、认证和连接池配置
     * @return 用于试连日志的配置预览，无数据源时为空映射
     */
    private Map<String, Object> safeDatasourcePreview(RuleDbDatasource datasource) {
        if (datasource == null) {
            return Collections.emptyMap();
        }
        java.util.LinkedHashMap<String, Object> preview = new java.util.LinkedHashMap<>();
        preview.put("scope", datasource.getScope());
        preview.put("projectId", datasource.getProjectId());
        preview.put("datasourceCode", datasource.getDatasourceCode());
        preview.put("datasourceName", datasource.getDatasourceName());
        preview.put("dbType", datasource.getDbType());
        preview.put("connectionMode", datasource.getConnectionMode());
        preview.put("jdbcUrl", datasource.getJdbcUrl());
        preview.put("username", datasource.getUsername());
        preview.put("password", datasource.getPassword() == null || datasource.getPassword().isEmpty() ? "" : "******");
        return preview;
    }
}
