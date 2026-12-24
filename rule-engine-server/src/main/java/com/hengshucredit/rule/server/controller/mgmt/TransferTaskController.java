package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.transfer.TransferTaskService;
import com.hengshucredit.rule.server.transfer.TransferTaskStore;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

/** 以控制台会话隔离分片上传、异步迁移任务和下载附件。上传标识与任务标识分别用于不同阶段。 */
@RestController
@RequestMapping("/api/rule/transfer")
@RequiredArgsConstructor
public class TransferTaskController {
    private final TransferTaskStore store;
    private final TransferTaskService tasks;
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.transfer.TransferEnvironment transferEnvironment;
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.transfer.OfflineResourceTransferService transfer;

    @PostMapping("/environment/export")
    @RequirePermission("transfer:export")
    public ApiResponse<java.util.List<Map<String,Object>>> environment(
            @RequestBody com.hengshucredit.rule.server.transfer.TransferExportRequest request) {
        return ApiResponse.ok(transfer.exportEnvironment(request));
    }

    @PostMapping("/environment/bind")
    @RequirePermission("transfer:import")
    public ApiResponse<Map<String,String>> bind(
            @RequestBody com.hengshucredit.rule.server.transfer.TransferEnvironment.BindRequest request,
            HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        return ApiResponse.ok(transferEnvironment.bind(request));
    }

    /**
     * 为满足服务端大小限制的迁移包建立分片上传记录。需 {@code transfer:import} 权限。
     *
     * @param size 整个配置包的字节数
     * @param name 可选的原始文件名
     * @param session 发起操作的控制台会话，用于确认任务归属
     * @return 后续上传使用的 uploadId 与分片大小
     */
    @PostMapping("/uploads")
    @RequirePermission("transfer:import")
    public ApiResponse<Map<String, Object>> upload(@RequestParam long size, @RequestParam(required=false) String name, HttpSession session) {
        if (size <= 0) throw new IllegalArgumentException("配置包为空");
        if (size > TransferTaskStore.MAX_SIZE)
            throw new IllegalArgumentException("配置包超过 " + (TransferTaskStore.MAX_SIZE >> 30) + " GiB");
        UUID id = UUID.randomUUID();
        store.createUpload(id, owner(session), size, name);
        return ApiResponse.ok(Map.of("uploadId", id, "partSize", TransferTaskStore.PART_SIZE));
    }

    /**
     * 核对会话归属并把请求体作为单个二进制分片保存。需 {@code transfer:import} 权限。
     *
     * @param id 已分配的上传标识
     * @param index 当前分片序号
     * @param request 携带会话和分片原始字节的请求
     * @return 分片接收成功的空响应
     * @throws IOException 传输迁移文件失败
     */
    @PutMapping(value = "/uploads/{id}/{index}", consumes = "application/octet-stream")
    @RequirePermission("transfer:import")
    public ApiResponse<Void> part(@PathVariable UUID id, @PathVariable int index, HttpServletRequest request) throws IOException {
        store.receive(id, owner(request.getSession()), index, request.getInputStream());
        return ApiResponse.ok(null);
    }

    /**
     * 以当前会话为归属提交异步迁移操作。
     *
     * @param request 操作类型、资源选择及可选上传信息
     * @param session 发起操作的控制台会话，用于确认任务归属
     * @return 用于查询进度和提取结果的任务标识
     */
    @PostMapping("/tasks")
    @RequirePermission(value = "transfer:export", anyOf = "transfer:import")
    public ApiResponse<UUID> submit(@RequestBody TransferTaskService.Request request, HttpSession session) {
        return ApiResponse.ok(tasks.submit(request, owner(session)));
    }

    /**
     * 查询当前会话名下的迁移进展。
     *
     * @param id 迁移任务的唯一标识
     * @param after 调用方已读取的进度位置，默认 0
     * @param session 发起操作的控制台会话，用于确认任务归属
     * @return 任务状态及指定位置之后的进度信息
     */
    @GetMapping("/tasks/{id}")
    @RequirePermission(value = "transfer:export", anyOf = "transfer:import")
    public ApiResponse<TransferTaskService.Status> status(@PathVariable UUID id, @RequestParam(defaultValue = "0") long after, HttpSession session) {
        return ApiResponse.ok(tasks.status(id, owner(session), after));
    }

    /**
     * 确认可下载后将导出的 ZIP 直接写入响应流，设置附件名称并禁用缓存。需 {@code transfer:export} 权限。
     *
     * @param id 迁移任务的唯一标识
     * @param versionFile 可选的版本管理附件名，仅接受资源类型、数字标识和版本号
     * @param session 发起操作的控制台会话，用于确认任务归属
     * @param response 用于写入响应头和响应体的 HTTP 响应
     * @throws IOException 传输迁移文件失败
     */
    @GetMapping("/tasks/{id}/download")
    @RequirePermission("transfer:export")
    public void download(@PathVariable UUID id, @RequestParam(required=false) String versionFile,
                         HttpSession session, HttpServletResponse response) throws IOException {
        var file = tasks.downloadable(id, owner(session));
        String filename = versionFile != null && versionFile.matches("[A-Z_]{1,40}-[0-9]{1,20}-v[0-9]{1,20}\\.zip")
                ? versionFile : "tianshu-resource-transfer.zip";
        response.setContentType("application/zip");
        response.setContentLengthLong(file.size());
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Content-Disposition", "attachment; filename=" + filename);
        store.writeFile(file, response.getOutputStream());
    }

    /**
     * 从会话标识派生上传与任务共用的归属键。
     *
     * @param session 发起操作的控制台会话，用于确认任务归属
     * @return 当前会话 ID 的 SHA-256 摘要
     */
    private static String owner(HttpSession session) { return Sha256Digests.text(session.getId()); }
}
