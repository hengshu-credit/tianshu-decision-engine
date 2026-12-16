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

/** 迁移包只处理配置；名单记录另走名单内容导出接口。 */
@RestController
@RequestMapping("/api/rule/transfer")
public class OfflineResourceTransferController {
    @Resource private com.hengshucredit.rule.server.transfer.TransferVersionService versionTransfers;

    @GetMapping("/version-candidates")
    @RequirePermission("transfer:view")
    public ApiResponse<List<Map<String, Object>>> versionCandidates(@RequestParam String refType, @RequestParam Long resourceId) {
        return ApiResponse.ok(versionTransfers.candidates(refType, resourceId));
    }
    @Resource private OfflineResourceTransferService service;
    @Resource private ConsoleOperatorResolver operatorResolver;
    @Resource private RuleLineageService lineageService;
    @Resource private OfflineTransferLogService logService;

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

    @PostMapping(value = "/project-set/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @RequirePermission("transfer:import")
    public ApiResponse<com.hengshucredit.rule.server.transfer.TransferProjectSetService.Result> previewSet(
            @RequestPart("file") MultipartFile file, @RequestParam(defaultValue = "false") boolean updateFunctions,
            @RequestParam(defaultValue = "false") boolean skipTestCases,
            @RequestPart(value = "setTargets", required = false) String setTargets,
            @RequestPart(value = "setOverwriteSelections", required = false) String selections) {
        return ApiResponse.ok(projectSets.preview(file, updateFunctions, parseSetTargets(setTargets), parseSetSelections(selections), skipTestCases));
    }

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

    @GetMapping("/plans")
    @RequirePermission("transfer:view")
    public ApiResponse<Page<Map<String,Object>>> applicantHistory(@RequestParam(defaultValue = "1") int pageNum,
                                                                  @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.ok(importPlans.applicantHistory(pageNum, pageSize));
    }

    @GetMapping("/plans/{id}")
    @RequirePermission("transfer:view")
    public ApiResponse<Map<String,Object>> importPlan(@PathVariable long id) { return ApiResponse.ok(importPlans.detail(id)); }

    @PostMapping("/plans/{id}/retry")
    @RequirePermission("transfer:import")
    public ApiResponse<Map<String,Object>> retryPlan(@PathVariable long id) {
        return ApiResponse.ok(importPlans.retry(id,operatorResolver.resolve()));
    }

    private static Map<String,Long> parseSetTargets(String json) {
        if (json == null || json.isBlank()) return Map.of();
        return JSON.parseObject(json, new com.alibaba.fastjson.TypeReference<Map<String,Long>>() {});
    }

    private static Map<String,Map<String,String>> parseSetSelections(String json) {
        if (json == null) return null;
        var parsed = JSON.parseObject(json, new com.alibaba.fastjson.TypeReference<Map<String,Map<String,String>>>() {});
        if (parsed == null) throw new IllegalArgumentException("合集覆盖选择须为项目和资源的映射");
        return parsed;
    }

    @GetMapping("/resource-fields")
    @RequirePermission("transfer:view")
    public ApiResponse<List<Map<String, Object>>> resourceFields(@RequestParam String resourceType,
                                                        @RequestParam Long resourceId) {
        return ApiResponse.ok(service.resourceFields(resourceType, resourceId));
    }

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

    @GetMapping("/logs/{id}")
    @RequirePermission("transfer:view")
    public ApiResponse<OfflineTransferLog> logDetail(@PathVariable Long id) {
        OfflineTransferLog log = logService.getById(id);
        return log == null ? ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "迁移日志不存在") : ApiResponse.ok(log);
    }

    @GetMapping("/logs/{id}/lineage")
    @RequirePermission("transfer:view")
    public ApiResponse<Map<String, Object>> logLineage(@PathVariable Long id) {
        if (logService.getById(id) == null) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "迁移日志不存在");
        return ApiResponse.ok(logService.lineage(id));
    }
}
