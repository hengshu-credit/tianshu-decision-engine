package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;
import com.hengshucredit.rule.model.entity.RuleSftpDatasource;
import com.hengshucredit.rule.server.governance.GovernedProjectionMutation;
import com.hengshucredit.rule.server.service.RuleRuntimeCallLogService;
import com.hengshucredit.rule.server.service.RuleSftpDatasourceService;
import com.hengshucredit.rule.server.service.RuntimeTraceService;
import com.hengshucredit.rule.server.service.SftpConnectPools;
import com.hengshucredit.rule.server.service.SftpFileCache;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import com.hengshucredit.rule.server.security.RequirePermission;
import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 管理外部 SFTP 连接和文件读取。按日志预览时重新校验项目及数据源的下载权限，区分引擎内置和外部 SFTP。 */
@RestController
@RequestMapping("/api/rule/sftp")
public class SftpDatasourceController {
    @Resource private com.hengshucredit.rule.server.sftp.EngineSftpFiles engineSftpFiles;
    @Resource private RuleSftpDatasourceService datasourceService;
    @Resource private SftpConnectPools sftpConnectPools;
    @Resource private SftpFileCache sftpFileCache;
    @Resource private RuleRuntimeCallLogService runtimeCallLogService;
    @Resource private ConsoleProjectAccess projectAccess;
    @Resource private ConsoleResourceAccess resourceAccess;
    @Resource private RuntimeTraceService runtimeTraceService;

    /**
     * 按项目、范围和连接属性查找数据源。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param projectId 所属项目主键
     * @param projectCode 项目编码筛选值
     * @param projectName 项目名称筛选值
     * @param datasourceCode 数据源编码筛选值
     * @param datasourceName 数据源名称筛选值
     * @param status 要筛选的状态
     * @return 可见的 SFTP 配置页
     */
    @GetMapping("/list")
    public ApiResponse<IPage<RuleSftpDatasource>> list(
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) String projectName,
            @RequestParam(required = false) String datasourceCode,
            @RequestParam(required = false) String datasourceName,
            @RequestParam(required = false) Integer status) {
        return ApiResponse.ok(datasourceService.pageList(pageNum, pageSize, scope, projectId, projectCode, projectName,
                datasourceCode, datasourceName, status));
    }

    /**
     * 打开已保存的 SFTP 连接详情。
     *
     * @param id SFTP 数据源主键
     * @return 连接配置及已设置凭据标记
     */
    @GetMapping("/{id:\\d+}")
    public ApiResponse<RuleSftpDatasource> get(@PathVariable Long id) { return ApiResponse.ok(datasourceService.getDetail(id)); }

    /**
     * 旧入口用于补齐默认连接参数并新增远程文件数据源。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param datasource 目标服务器、连接方式及文件限制配置
     * @return 通过 HTTP 访问时返回 409，方法本身返回新增结果
     */
    @PostMapping
    @GovernedProjectionMutation
    public ApiResponse<Void> create(@RequestBody RuleSftpDatasource datasource) { datasourceService.saveWithDefaults(datasource); return ApiResponse.ok(); }

    /**
     * 旧入口用于调整连接和凭据配置。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param datasource 目标服务器、连接方式及文件限制配置
     * @return 通过 HTTP 访问时返回 409，方法本身返回更新结果
     */
    @PutMapping
    @GovernedProjectionMutation
    public ApiResponse<Void> update(@RequestBody RuleSftpDatasource datasource) { datasourceService.updateWithDefaults(datasource); return ApiResponse.ok(); }

    /**
     * 旧入口用于删除指定 SFTP 数据源。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id SFTP 数据源主键
     * @return 通过 HTTP 访问时返回 409，方法本身返回删除结果
     */
    @DeleteMapping("/{id:\\d+}")
    @GovernedProjectionMutation
    public ApiResponse<Void> delete(@PathVariable Long id) { datasourceService.deleteDatasource(id); return ApiResponse.ok(); }

    /**
     * 对已保存连接检查资源级测试权限后试连。需 {@code sftp:test} 权限。
     *
     * @param id SFTP 数据源主键
     * @return 连通性结论或错误说明
     */
    @PostMapping("/{id:\\d+}/test")
    @RequirePermission("sftp:test")
    public ApiResponse<String> testSaved(@PathVariable Long id) {
        RuleSftpDatasource datasource = datasourceService.getById(id);
        resourceAccess.requirePermission("SFTP", id, "sftp:test");
        return test(datasource, "TEST_CONNECTION");
    }

    /**
     * 使用未保存连接参数试连，编辑已有数据源时复核原资源权限。需 {@code sftp:test} 权限。
     *
     * @param datasource 目标服务器、连接方式及文件限制配置
     * @return 本次草稿试连的结果
     */
    @PostMapping("/test")
    @RequirePermission("sftp:test")
    public ApiResponse<String> testDraft(@RequestBody RuleSftpDatasource datasource) {
        if (datasource.getId() != null) resourceAccess.requirePermission("SFTP", datasource.getId(), "sftp:test");
        projectAccess.requirePermission("sftp:test", "GLOBAL".equals(datasource.getScope()) ? null : datasource.getProjectId());
        return test(datasource, "TEST_CONNECTION_DRAFT");
    }

    /**
     * 校验下载权限并读取远端文件，只返回路径、大小与媒体类型。需 {@code sftp:download} 权限。
     *
     * @param id SFTP 数据源主键
     * @param body 包含 remotePath 的请求对象
     * @return 文件元信息或读取错误
     */
    @PostMapping("/{id:\\d+}/read")
    @RequirePermission("sftp:download")
    public ApiResponse<Map<String, Object>> read(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        resourceAccess.requirePermission("SFTP", id, "sftp:download");
        RuleSftpDatasource datasource = datasourceService.getById(id);
        String path = body == null || body.get("remotePath") == null ? null : String.valueOf(body.get("remotePath"));
        return readFile(datasource, path, "QUERY");
    }

    /**
     * 从调用日志恢复文件路径，按内置或外部来源复核权限后重新读取。凭据不进入响应。
     *
     * @param logId SFTP 查询日志的主键
     * @param request 页面发起的预览请求，资源归属以日志为准
     * @return 带安全响应头的内联文件内容，读取失败时抛出平台异常
     */
    @GetMapping("/logs/{logId:\\d+}/content")
    @RequirePermission(value="sftp:download", anyOf="builtin-sftp:download")
    public ResponseEntity<byte[]> preview(@PathVariable Long logId, HttpServletRequest request) {
        RuleRuntimeCallLog log = runtimeCallLogService.getById(logId);
        if (log == null || !"SFTP".equals(log.getModuleType())) throw new com.hengshucredit.rule.model.PlatformException(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "文件查询日志不存在");
        Map<String, Object> payload = parseMap(log.getRequestBody());
        Object remotePath = payload.get("remotePath");
        boolean internal = "SFTP_VARIABLE_READ".equals(log.getActionType()) && Boolean.TRUE.equals(payload.get("engineSftp"));
        if ((!internal && log.getTargetRefId() == null) || remotePath == null) throw new com.hengshucredit.rule.model.PlatformException(com.hengshucredit.rule.model.PlatformCode.PARAMETER_INVALID, "文件日志缺少数据源或路径");
        if (internal) {
            projectAccess.requireProject(log.getProjectId());
            projectAccess.requirePermission("builtin-sftp:download", log.getProjectId());
        } else {
            projectAccess.requirePermission("sftp:download", log.getProjectId());
            resourceAccess.requirePermission("SFTP", log.getTargetRefId(), "sftp:download");
        }
        try {
            byte[] content = internal ? engineSftpFiles.readProject(log.getProjectId(), String.valueOf(remotePath))
                    : sftpConnectPools.readFile(log.getTargetRefId(), String.valueOf(remotePath));
            String contentType = contentType(String.valueOf(remotePath));
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType(contentType));
            headers.setContentLength(content.length);
            headers.set("Content-Security-Policy", "sandbox; default-src 'none'");
            headers.set("X-Content-Type-Options", "nosniff");
            headers.setContentDisposition(ContentDisposition.inline()
                    .filename(fileName(String.valueOf(remotePath)), StandardCharsets.UTF_8).build());
            return ResponseEntity.ok().headers(headers).body(content);
        } catch (com.hengshucredit.rule.server.security.ConsoleAccessDeniedException denied) {
            throw denied;
        } catch (Exception e) {
            throw new com.hengshucredit.rule.model.PlatformException(com.hengshucredit.rule.model.PlatformCode.SFTP_ERROR, e.getMessage(), e);
        }
    }

    /**
     * 获取连接池指标，文件缓存明细另按全局及全部项目的查看权限控制。
     *
     * @return 可展示的连接池及可选缓存快照
     */
    @GetMapping("/pool/snapshot")
    public ApiResponse<Map<String, Object>> poolSnapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>(sftpConnectPools.snapshot());
        var scope = projectAccess.current();
        if (scope == null || scope.globalCan("sftp:view") && scope.allProjectPermission("sftp:view"))
            snapshot.put("fileCache", sftpFileCache.snapshot());
        return ApiResponse.ok(snapshot);
    }

    /**
     * 试连并记录模块追踪及诊断日志，使用传入动作区分已存与草稿配置。
     *
     * @param datasource 目标服务器、连接方式及文件限制配置
     * @param action 区分连接测试、草稿试连或文件读取的动作编码
     * @return 连接成功提示或 SFTP 错误原因
     */
    private ApiResponse<String> test(RuleSftpDatasource datasource, String action) {
        long start = System.currentTimeMillis();
        RuntimeTraceService.ModuleTrace trace = runtimeTraceService.startModule("SFTP",
                datasource == null ? null : datasource.getProjectId(), datasource == null ? null : datasource.getId(),
                datasource == null ? null : datasource.getDatasourceCode());
        try {
            if (datasource == null) throw new IllegalArgumentException("SFTP数据源不存在");
            datasourceService.testConnection(datasource);
            runtimeTraceService.completeModule(trace, true, null, System.currentTimeMillis() - start);
            log(datasource, action, Map.of("operation", "pwd"), Map.of("status", "SUCCESS"), null, start, trace);
            return ApiResponse.ok("SFTP连接成功");
        } catch (com.hengshucredit.rule.server.security.ConsoleAccessDeniedException denied) {
            throw denied;
        } catch (Exception e) {
            runtimeTraceService.completeModule(trace, false, e.getMessage(), System.currentTimeMillis() - start);
            log(datasource, action, safeConfig(datasource), Map.of("status", "FAILED"), e.getMessage(), start, trace);
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.SFTP_ERROR, e.getMessage());
        }
    }

    /**
     * 从指定数据源读取文件，登记追踪及调用结果，不在日志中保存文件正文。
     *
     * @param datasource 目标服务器、连接方式及文件限制配置
     * @param path 远端文件路径
     * @param action 区分连接测试、草稿试连或文件读取的动作编码
     * @return 文件路径、字节数和类型，失败时返回文件服务错误
     */
    private ApiResponse<Map<String, Object>> readFile(RuleSftpDatasource datasource, String path, String action) {
        long start = System.currentTimeMillis();
        RuntimeTraceService.ModuleTrace trace = runtimeTraceService.startModule("SFTP",
                datasource == null ? null : datasource.getProjectId(), datasource == null ? null : datasource.getId(),
                datasource == null ? null : datasource.getDatasourceCode());
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("remotePath", path);
        try {
            if (datasource == null) throw new IllegalArgumentException("SFTP数据源不存在");
            byte[] content = sftpConnectPools.readFile(datasource.getId(), path);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("remotePath", path);
            result.put("size", content.length);
            result.put("contentType", contentType(path));
            runtimeTraceService.completeModule(trace, true, null, System.currentTimeMillis() - start);
            log(datasource, action, request, result, null, start, trace);
            return ApiResponse.ok(result);
        } catch (Exception e) {
            runtimeTraceService.completeModule(trace, false, e.getMessage(), System.currentTimeMillis() - start);
            log(datasource, action, request, Map.of("status", "FAILED"), e.getMessage(), start, trace);
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.SFTP_ERROR, e.getMessage());
        }
    }

    /**
     * 将测试或取件过程记录为运行时调用，关联模块追踪与时间。
     *
     * @param datasource 目标服务器、连接方式及文件限制配置
     * @param action 区分连接测试、草稿试连或文件读取的动作编码
     * @param request 测试属性或文件路径
     * @param response 处理状态及文件元信息
     * @param error 失败说明，成功时为空
     * @param start 请求开始的毫秒时间戳
     * @param trace 本次模块调用追踪信息
     */
    private void log(RuleSftpDatasource datasource, String action, Object request, Object response,
                     String error, long start, RuntimeTraceService.ModuleTrace trace) {
        RuleRuntimeCallLog log = new RuleRuntimeCallLog();
        if (trace != null) {
            log.setTraceId(trace.getTraceId());
            log.setRuleTraceId(trace.getRuleTraceId());
        }
        log.setModuleType("SFTP");
        log.setActionType(action);
        if (datasource != null) {
            log.setProjectId(datasource.getProjectId());
            log.setTargetRefId(datasource.getId());
            log.setTargetCode(datasource.getDatasourceCode());
            log.setTargetName(datasource.getDatasourceName());
            log.setRequestUrl(sftpUrl(datasource, request));
        }
        log.setRequestMethod("SFTP");
        log.setRequestBody(runtimeCallLogService.toJson(request));
        log.setResponseBody(runtimeCallLogService.toJson(response));
        log.setResponseStatus(error == null ? 200 : 502);
        log.setSuccess(error == null ? 1 : 0);
        log.setErrorMessage(error);
        log.setCostTimeMs(System.currentTimeMillis() - start);
        runtimeCallLogService.safeSave(log);
    }

    /**
     * 选择日志允许记录的连接属性，排除密码和私钥。
     *
     * @param datasource 目标服务器、连接方式及文件限制配置
     * @return 主机、端口、用户名和数据源编码组成的摘要
     */
    private Map<String, Object> safeConfig(RuleSftpDatasource datasource) {
        if (datasource == null) return Collections.emptyMap();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("host", datasource.getHost());
        result.put("port", datasource.getPort());
        result.put("username", datasource.getUsername());
        result.put("datasourceCode", datasource.getDatasourceCode());
        return result;
    }

    /**
     * 用主机、端口及远程路径为调用日志构造地址。
     *
     * @param datasource 目标服务器、连接方式及文件限制配置
     * @param request 可能含 remotePath 的请求信息
     * @return 不含凭据的 SFTP 地址
     */
    private String sftpUrl(RuleSftpDatasource datasource, Object request) {
        Map<String, Object> map = request instanceof Map<?, ?> raw ? castMap(raw) : Collections.emptyMap();
        String path = map.get("remotePath") == null ? "" : String.valueOf(map.get("remotePath"));
        return "sftp://" + datasource.getHost() + ":" + datasource.getPort() + (path.startsWith("/") ? path : "/" + path);
    }

    /**
     * 尝试解析历史日志中的请求 JSON，无法读取时按缺少参数处理。
     *
     * @param value 日志保存的请求内容
     * @return 字符串键的映射，空白或解析失败时为空映射
     */
    private Map<String, Object> parseMap(String value) {
        if (value == null || value.isBlank()) return Collections.emptyMap();
        try { return castMap(JSON.parseObject(value)); } catch (RuntimeException ignored) { return Collections.emptyMap(); }
    }

    /**
     * 复制日志对象并将非空键统一表示为文本。
     *
     * @param raw 从 JSON 或调用上下文取得的原始映射
     * @return 按原遍历顺序收集的字符串键映射
     */
    private Map<String, Object> castMap(Map<?, ?> raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (raw != null) raw.forEach((key, value) -> { if (key != null) result.put(String.valueOf(key), value); });
        return result;
    }

    /**
     * 识别正斜杠和反斜杠，提取供预览使用的文件名。
     *
     * @param path 远端文件路径
     * @return 最后一层路径分量
     */
    private String fileName(String path) { int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\')); return slash >= 0 ? path.substring(slash + 1) : path; }

    /**
     * 按扩展名选择内联预览媒体类型，文本类文件用纯文本返回。
     *
     * @param path 远端文件路径
     * @return 匹配的媒体类型，未知格式采用通用二进制类型
     */
    private String contentType(String path) {
        String value = path == null ? "" : path.toLowerCase();
        if (value.endsWith(".jpg") || value.endsWith(".jpeg")) return "image/jpeg";
        if (value.endsWith(".png")) return "image/png";
        if (value.endsWith(".gif")) return "image/gif";
        if (value.endsWith(".webp")) return "image/webp";
        if (value.endsWith(".pdf")) return "application/pdf";
        if (value.endsWith(".json")) return "application/json";
        if (value.endsWith(".txt") || value.endsWith(".csv") || value.endsWith(".xml")) return "text/plain;charset=UTF-8";
        return MediaType.APPLICATION_OCTET_STREAM_VALUE;
    }
}
