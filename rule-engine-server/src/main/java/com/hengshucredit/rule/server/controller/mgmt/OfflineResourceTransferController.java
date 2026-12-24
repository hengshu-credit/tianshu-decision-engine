package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.transfer.OfflineResourceTransferService;
import com.hengshucredit.rule.server.transfer.TransferRootRequest;
import com.hengshucredit.rule.server.transfer.TransferImportOptions;
import com.hengshucredit.rule.server.transfer.TransferExportRequest;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import com.hengshucredit.rule.server.service.RuleLineageService;
import com.hengshucredit.rule.server.service.OfflineTransferLogService;
import com.hengshucredit.rule.model.entity.OfflineTransferLog;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.alibaba.fastjson.JSON;
import jakarta.annotation.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

/** 处理配置迁移包的资源选择、导出、预检、提交和回查。名单记录另走内容导出，导入请求提交的是执行计划。 */
@RestController
@RequestMapping("/api/rule/transfer")
public class OfflineResourceTransferController {
    /** 生产切换与迁移执行分离，作用范围、版本和回滚点均使用服务端审批记录。 */
    @PostMapping("/plans/{id}/{action:verify|activate|rollback}")
    @RequirePermission("transfer:import")
    public ApiResponse<Map<String,Object>> changeProduction(@PathVariable long id, @PathVariable String action,
            @RequestBody Map<String,String> body) {
        return ApiResponse.ok(importPlans.changeProduction(id,action,body.get("comment"),operatorResolver.resolve()));
    }

    @Resource private com.hengshucredit.rule.server.transfer.TransferVersionService versionTransfers;

    /**
     * 查询所选资源可随迁移包导出的版本。需 {@code transfer:view} 权限。
     *
     * @param refType 迁移资源引用类型
     * @param resourceId 业务资源主键
     * @return 供选择的资源版本目录
     */
    @GetMapping("/version-candidates")
    @RequirePermission("transfer:view")
    public ApiResponse<List<Map<String, Object>>> versionCandidates(@RequestParam String refType, @RequestParam Long resourceId) {
        return ApiResponse.ok(versionTransfers.candidates(refType, resourceId));
    }
    @Resource private OfflineResourceTransferService service;
    @Resource private ConsoleOperatorResolver operatorResolver;
    @Resource private RuleLineageService lineageService;
    @Resource private OfflineTransferLogService logService;

    /**
     * 在可见血缘资源中分页查找导出入口。需 {@code transfer:view} 权限。
     *
     * @param nodeType 血缘图中的资源类型
     * @param keyword 用于匹配资源编码或名称的关键词
     * @param projectId 所属项目主键
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @return 可作为迁移根节点的资源页
     */
    @GetMapping("/resources")
    @RequirePermission("transfer:view")
    public ApiResponse<Page<Map<String, Object>>> resources(@RequestParam String nodeType,
                                                 @RequestParam(required = false) String keyword,
                                                 @RequestParam(required = false) Long projectId,
                                                 @RequestParam(defaultValue = "1") int pageNum,
                                                 @RequestParam(defaultValue = "20") int pageSize) {
        try {
            return ApiResponse.ok(lineageService.pageOptions(nodeType, keyword, projectId, pageNum, pageSize));
        } catch (com.hengshucredit.rule.server.security.ConsoleAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException error) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.REQUEST_REJECTED, error.getMessage());
        }
    }

    /**
     * 按根资源清单生成配置迁移包，失败时保留原异常。需 {@code transfer:export} 权限。
     *
     * @param roots 每个导出入口的资源类型与主键
     * @return 可下载的 ZIP 附件
     */
    @PostMapping(value = "/export", produces = "application/zip")
    @RequirePermission("transfer:export")
    public ResponseEntity<byte[]> export(@RequestBody List<TransferRootRequest> roots) {
        String operator = operatorResolver == null ? ConsoleOperatorResolver.SYSTEM_CONSOLE : operatorResolver.resolve();
        try {
            var exported = service.exportPackage(roots, true);
            byte[] bytes = exported.bytes();
            if (logService != null) logService.recordExport(roots, exported, operator);
            return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=tianshu-resource-transfer.zip")
                .header("X-Transfer-Package", "TIANSHU_RESOURCE_TRANSFER")
                .contentType(MediaType.parseMediaType("application/zip"))
                .contentLength(bytes.length)
                .body(bytes);
        } catch (RuntimeException error) {
            if (logService != null) logService.recordFailure("EXPORT", roots, operator, error.getMessage());
            throw error;
        }
    }

    /**
     * 按明确选择的资源版本和导出选项创建压缩包。需 {@code transfer:export} 权限。
     *
     * @param request 根资源、版本与依赖选择
     * @return 包含所选配置的 ZIP 附件
     */
    @PostMapping(value = "/export/options", produces = "application/zip")
    @RequirePermission("transfer:export")
    public ResponseEntity<byte[]> exportWithOptions(@RequestBody TransferExportRequest request) {
        String operator = operatorResolver == null ? ConsoleOperatorResolver.SYSTEM_CONSOLE : operatorResolver.resolve();
        List<TransferRootRequest> roots = request == null ? List.of() : request.roots();
        try {
            if (request == null) throw new IllegalArgumentException("请选择导出资源");
            var exported = service.exportPackage(request);
            byte[] bytes = exported.bytes();
            if (logService != null) logService.recordExport(roots, exported, operator);
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=tianshu-resource-transfer.zip")
                    .header("X-Transfer-Package", "TIANSHU_RESOURCE_TRANSFER")
                    .contentType(MediaType.parseMediaType("application/zip"))
                    .contentLength(bytes.length)
                    .body(bytes);
        } catch (RuntimeException error) {
            if (logService != null) logService.recordFailure("EXPORT", roots, operator, error.getMessage());
            throw error;
        }
    }

    /**
     * 检查上传包并预览导入影响，空文件直接拒绝。需 {@code transfer:import} 权限。
     *
     * @param file 上传的离线迁移 ZIP 文件
     * @return 包结构、依赖和冲突检查结果
     */
    @PostMapping(value = "/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @RequirePermission("transfer:import")
    public ApiResponse<Map<String, Object>> preview(@RequestPart("file") MultipartFile file) {
        try {
            if (file == null || file.isEmpty()) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.REQUEST_REJECTED, "离线迁移包不能为空");
            return ApiResponse.ok(service.preview(file.getBytes()));
        } catch (com.hengshucredit.rule.server.security.ConsoleAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException error) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.REQUEST_REJECTED, error.getMessage());
        } catch (Exception error) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.SYSTEM_ERROR, "读取离线迁移包失败: " + error.getMessage());
        }
    }

    /**
     * 按指定目标和处理选项预览迁移结果。需 {@code transfer:import} 权限。
     *
     * @param file 上传的离线迁移 ZIP 文件
     * @param options 包含目标、绑定及冲突处理意图的导入选项 JSON
     * @return 纳入目标映射后的预检信息
     */
    @PostMapping(value = "/preview/options", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @RequirePermission("transfer:import")
    public ApiResponse<Map<String, Object>> previewWithOptions(@RequestPart("file") MultipartFile file,
                                                     @RequestPart(value = "options", required = false) String options) {
        try {
            if (file == null || file.isEmpty()) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.REQUEST_REJECTED, "离线迁移包不能为空");
            TransferImportOptions parsed = options == null || options.isBlank()
                    ? new TransferImportOptions(null, "PROJECT", "REUSE", "SUFFIX", "_imported", false, null, null, Map.of())
                    : JSON.parseObject(options, TransferImportOptions.class);
            parsed.requireSinglePackageOptions();
            return ApiResponse.ok(service.preview(file.getBytes(), parsed));
        } catch (com.hengshucredit.rule.server.security.ConsoleAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException error) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.REQUEST_REJECTED, error.getMessage());
        } catch (Exception error) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.SYSTEM_ERROR, "读取离线迁移包失败: " + error.getMessage());
        }
    }

    @Resource private com.hengshucredit.rule.server.transfer.TransferProjectSetService projectSets;

    /**
     * 按目标项目及覆盖选项逐项预检项目集，供提交前核对。需 {@code transfer:import} 权限。
     *
     * @param file 上传的离线迁移 ZIP 文件
     * @param updateFunctions 是否允许更新已存在的函数
     * @param skipTestCases 是否跳过包内测试用例
     * @param setTargets 项目集中的目标项目映射 JSON
     * @param selections 逐项目选择要覆盖的资源配置 JSON
     * @return 各项目检查结果和待确认的摘要
     */
    @PostMapping(value = "/project-set/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @RequirePermission("transfer:import")
    public ApiResponse<com.hengshucredit.rule.server.transfer.TransferProjectSetService.Result> previewSet(
            @RequestPart("file") MultipartFile file, @RequestParam(defaultValue = "false") boolean updateFunctions,
            @RequestParam(defaultValue = "false") boolean skipTestCases,
            @RequestPart(value = "setTargets", required = false) String setTargets,
            @RequestPart(value = "setOverwriteSelections", required = false) String selections) {
        return ApiResponse.ok(projectSets.preview(file, updateFunctions, parseSetTargets(setTargets), parseSetSelections(selections), skipTestCases));
    }

    /**
     * 根据项目集预检摘要和覆盖选择提交导入计划。需 {@code transfer:import} 权限。
     *
     * @param file 上传的离线迁移 ZIP 文件
     * @param digest 预检确认的项目集摘要
     * @param updateFunctions 是否允许更新已存在的函数
     * @param skipTestCases 是否跳过包内测试用例
     * @param setTargets 项目集中的目标项目映射 JSON
     * @param selections 逐项目选择要覆盖的资源配置 JSON
     * @return 供继续审批和跟踪的计划信息
     */
    @PostMapping(value = {"/project-set/import", "/project-set/plans/submit"}, consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @RequirePermission("transfer:import")
    public ApiResponse<Map<String,Object>> importSet(
            @RequestPart("file") MultipartFile file, @RequestPart("digest") String digest,
            @RequestParam(defaultValue = "false") boolean updateFunctions,
            @RequestParam(defaultValue = "false") boolean skipTestCases,
            @RequestPart(value = "setTargets", required = false) String setTargets,
            @RequestPart(value = "setOverwriteSelections", required = false) String selections) {
        var options = new com.hengshucredit.rule.server.transfer.TransferImportOptions(null,"PROJECT","REUSE","REUSE","",true,null,null,
                Map.of(),false,java.util.List.of(),Map.of(),Map.of(),Map.of(),Map.of(),updateFunctions,parseSetTargets(setTargets),
                null,parseSetSelections(selections),skipTestCases);
        return ApiResponse.ok(stage(file,true,digest,options));
    }

    @jakarta.annotation.Resource private com.hengshucredit.rule.server.transfer.TransferImportPlanService importPlans;

    /**
     * 校验包非空且未超过 512 MiB，暂存后提交导入计划，退出时清理临时文件。业务失败时尝试追加失败日志。
     *
     * @param file 上传的离线迁移 ZIP 文件
     * @param set 是否为多项目集合包
     * @param digest 预检确认的项目集摘要
     * @param options 已解析的单包或项目集处理选项
     * @return 已提交的导入计划信息
     */
    private Map<String,Object> stage(MultipartFile file, boolean set, String digest, TransferImportOptions options) {
        java.nio.file.Path archive = null;
        try {
            if (file == null || file.isEmpty() || file.getSize() > com.hengshucredit.rule.server.transfer.TransferTaskStore.MAX_SIZE)
                throw new IllegalArgumentException("迁移制品为空或超过 512 MiB");
            archive = java.nio.file.Files.createTempFile("import-review-", ".zip");
            file.transferTo(archive);
            return importPlans.submit(archive,file.getOriginalFilename(),set,digest,options,operatorResolver.resolve());
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException("无法读取导入制品",e);
        } catch (com.hengshucredit.rule.server.security.ConsoleAccessDeniedException denied) {
            throw denied;
        } catch (RuntimeException failure) {
            if (logService != null && archive != null) try {
                var decoded = set ? null : new com.hengshucredit.rule.server.transfer.TransferBundleCodec().decodeDeferred(archive);
                logService.recordDecodedImport(decoded,decoded == null ? null : decoded.packageDigest(),Map.of(),operatorResolver.resolve(),failure.getMessage());
            } catch (RuntimeException unreadable) {
                try { logService.recordFailure("IMPORT",List.of(),operatorResolver.resolve(),failure.getMessage()); }
                catch (RuntimeException logging) { failure.addSuppressed(logging); }
            }
            throw failure;
        } finally {
            if (archive!=null) try { java.nio.file.Files.deleteIfExists(archive); } catch (java.io.IOException e) { archive.toFile().deleteOnExit(); }
        }
    }

    /**
     * 查看当前申请人提交的导入计划。需 {@code transfer:view} 权限。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @return 按申请人筛选的历史计划页
     */
    @GetMapping("/plans")
    @RequirePermission("transfer:view")
    public ApiResponse<Page<Map<String,Object>>> applicantHistory(@RequestParam(defaultValue = "1") int pageNum,
                                                                  @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.ok(importPlans.applicantHistory(pageNum, pageSize));
    }

    /**
     * 读取一份可见导入计划的内容和处理情况。需 {@code transfer:view} 权限。
     *
     * @param id 导入计划主键
     * @return 计划详情及当前状态
     */
    @GetMapping("/plans/{id}")
    @RequirePermission("transfer:view")
    public ApiResponse<Map<String,Object>> importPlan(@PathVariable long id) { return ApiResponse.ok(importPlans.detail(id)); }

    /**
     * 由当前操作人重试指定导入计划。需 {@code transfer:import} 权限。
     *
     * @param id 允许重试的导入计划主键
     * @return 重试后的计划状态
     */
    @PostMapping("/plans/{id}/retry")
    @RequirePermission("transfer:import")
    public ApiResponse<Map<String,Object>> retryPlan(@PathVariable long id) {
        return ApiResponse.ok(importPlans.retry(id,operatorResolver.resolve()));
    }

    /**
     * 解析项目集的导入目标对应关系。
     *
     * @param json 表单中的 setTargets 文本
     * @return 源标识到目标项目主键的映射，空白时为空映射
     */
    private static Map<String,Long> parseSetTargets(String json) {
        if (json == null || json.isBlank()) return Map.of();
        return JSON.parseObject(json, new com.alibaba.fastjson.TypeReference<Map<String,Long>>() {});
    }

    /**
     * 还原按项目分组的覆盖选择，区分未提供和显式传入空内容。
     *
     * @param json 表单中的 setOverwriteSelections 文本
     * @return 每个项目下的选择映射，未传时为 null
     */
    private static Map<String,Map<String,String>> parseSetSelections(String json) {
        if (json == null) return null;
        var parsed = JSON.parseObject(json, new com.alibaba.fastjson.TypeReference<Map<String,Map<String,String>>>() {});
        if (parsed == null) throw new IllegalArgumentException("合集覆盖选择须为项目和资源的映射");
        return parsed;
    }

    /**
     * 查询迁移资源可进行绑定的字段信息。需 {@code transfer:view} 权限。
     *
     * @param resourceType 所选迁移资源类型
     * @param resourceId 业务资源主键
     * @return 供字段映射页面使用的目录
     */
    @GetMapping("/resource-fields")
    @RequirePermission("transfer:view")
    public ApiResponse<List<Map<String, Object>>> resourceFields(@RequestParam String resourceType,
                                                        @RequestParam Long resourceId) {
        return ApiResponse.ok(service.resourceFields(resourceType, resourceId));
    }

    /**
     * 校验单包导入选项并暂存制品，提交审核计划，区分配置错误、资源冲突和访问拒绝。需 {@code transfer:import} 权限。
     *
     * @param file 上传的离线迁移 ZIP 文件
     * @param options 包含目标、绑定及冲突处理意图的导入选项 JSON
     * @return 提交后的计划信息或失败说明
     */
    @PostMapping(value = {"/import", "/plans/submit"}, consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @RequirePermission("transfer:import")
    public ApiResponse<Map<String, Object>> importPackage(@RequestPart("file") MultipartFile file,
                                                @RequestPart("options") String options) {
        try {
            if (file == null || file.isEmpty()) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.REQUEST_REJECTED, "离线迁移包不能为空");
            TransferImportOptions parsed = JSON.parseObject(options, TransferImportOptions.class);
            parsed.requireSinglePackageOptions();
            return ApiResponse.ok(stage(file,false,null,parsed));
        } catch (com.hengshucredit.rule.server.security.ConsoleAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException error) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.REQUEST_REJECTED, error.getMessage());
        } catch (IllegalStateException error) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_CONFLICT, error.getMessage());
        } catch (Exception error) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.SYSTEM_ERROR, "导入离线配置失败: " + error.getMessage());
        }
    }

    /**
     * 按操作、状态和关键词查询迁移历史。需 {@code transfer:view} 权限。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param operationType 导入或导出操作
     * @param status 要筛选的状态
     * @param keyword 用于匹配资源编码或名称的关键词
     * @param summaryOnly 是否省略完整迁移内容
     * @return 可见迁移日志页
     */
    @GetMapping("/logs")
    @RequirePermission("transfer:view")
    public ApiResponse<com.baomidou.mybatisplus.core.metadata.IPage<OfflineTransferLog>> logs(
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "20") int pageSize,
            @RequestParam(required = false) String operationType,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "false") boolean summaryOnly) {
        return ApiResponse.ok(logService.page(pageNum, pageSize, operationType, status, keyword, summaryOnly));
    }

    /**
     * 查看一次迁移的配置清单和处理结果。需 {@code transfer:view} 权限。
     *
     * @param id 离线迁移日志主键
     * @return 迁移详情，日志不存在时返回资源错误
     */
    @GetMapping("/logs/{id}")
    @RequirePermission("transfer:view")
    public ApiResponse<OfflineTransferLog> logDetail(@PathVariable Long id) {
        OfflineTransferLog log = logService.getById(id);
        return log == null ? ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "迁移日志不存在") : ApiResponse.ok(log);
    }

    /**
     * 确认日志可见后读取当次迁移的依赖关系。需 {@code transfer:view} 权限。
     *
     * @param id 离线迁移日志主键
     * @return 本次迁移的血缘节点及关联
     */
    @GetMapping("/logs/{id}/lineage")
    @RequirePermission("transfer:view")
    public ApiResponse<Map<String, Object>> logLineage(@PathVariable Long id) {
        if (logService.getById(id) == null) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "迁移日志不存在");
        return ApiResponse.ok(logService.lineage(id));
    }
}
