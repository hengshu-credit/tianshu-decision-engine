package com.hengshucredit.rule.server.service.python;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.dto.GovernanceDraftRequest;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.common.RuleGovernanceException;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import com.hengshucredit.rule.server.governance.GovernanceRequestView;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.*;
import com.hengshucredit.rule.server.sftp.EngineSftpFiles;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/api/rule/model")
public class PythonPackageController {
    @Resource private RuleModelService models;
    @Resource private ModelDraftTestService drafts;
    @Resource private PythonRuntimeClient runtime;
    @Resource private GovernanceApprovalService approvals;
    @Resource private ConsoleProjectAccess access;
    @Resource private ConsoleOperatorResolver operator;
    @Resource private EngineSftpFiles sftp;
    @Resource private PythonUploadStore uploads;
    @Value("${rule-engine.model.max-file-size-bytes:268435456}") private long maxBytes;

    @PostMapping("/python-inspect")
    @RequirePermission("model:python-code")
    public ApiResponse<JSONObject> inspect(@RequestParam(required=false) Long projectId, @RequestParam(required=false) MultipartFile file,
                                          @RequestParam(required=false) String sftpPath) throws IOException {
        models.requirePythonManagement();
        access.requirePermission("model:upload", projectId);
        MultipartFile source = sftp.input(file, sftpPath);
        var scanned = uploads.accept(source, maxBytes);
        return ApiResponse.ok(runtime.inspect(projectId, source.getOriginalFilename(), scanned.digest()));
    }

    @PostMapping("/{id}/python-draft")
    @RequirePermission("model:python-code")
    public ApiResponse<GovernanceRequestView> open(@PathVariable Long id) {
        models.requirePythonManagement();
        var model = models.getDetail(id);
        access.requirePermission("model:edit", model.getProjectId());
        return ApiResponse.ok(approvals.openPythonFileWorkspace(id, operator.resolve()));
    }
    @GetMapping("/{id}/runtime-status")
    @RequirePermission("model:view")
    public ApiResponse<Map<String,Object>> status(@PathVariable Long id) {
        RuleModel model = models.getDetail(id);
        access.requirePermission("model:view", model.getProjectId());
        if (model.getPublishedVersion() == null || !Integer.valueOf(1).equals(model.getStatus())) models.requirePythonManagement();
        if (!runtime.enabled()) return ApiResponse.ok(Map.of("enabled", false));
        return ApiResponse.ok(runtime.status(model));
    }
    @GetMapping("/draft/{id}/{draftId}/python-file")
    @RequirePermission("model:python-code")
    public ResponseEntity<?> draftFile(@PathVariable Long id, @PathVariable Long draftId, @RequestParam String path,
                                       @RequestParam(defaultValue = "false") boolean download) throws IOException {
        models.requirePythonManagement();
        return file(drafts.load(id, draftId, operator.resolve()).model(), path, download);
    }
    @GetMapping("/version/{id}/{version}/python-file")
    @RequirePermission("model:python-code")
    public ResponseEntity<?> versionFile(@PathVariable Long id, @PathVariable Integer version, @RequestParam String path,
                                         @RequestParam(defaultValue = "false") boolean download) throws IOException {
        models.requirePythonManagement();
        return file(models.executableVersion(id, version), path, download);
    }

    @GetMapping("/draft/{id}/{draftId}/python-controls")
    @RequirePermission("model:python-code")
    public ApiResponse<JSONObject> draftControls(@PathVariable Long id, @PathVariable Long draftId) {
        models.requirePythonManagement();
        return ApiResponse.ok(runtime.managementControls(drafts.load(id,draftId,operator.resolve()).model()));
    }

    @GetMapping("/version/{id}/{version}/python-controls")
    @RequirePermission("model:python-code")
    public ApiResponse<JSONObject> versionControls(@PathVariable Long id, @PathVariable Integer version) {
        models.requirePythonManagement();
        RuleModel model = models.executableVersion(id,version);
        access.requirePermission("model:view",model.getProjectId());
        return ApiResponse.ok(runtime.managementControls(model));
    }
    private ResponseEntity<?> file(RuleModel model, String path, boolean download) throws IOException {
        access.requirePermission("model:view", model.getProjectId());
        if (download) access.requirePermission("model:download", model.getProjectId());
        var data = runtime.file(model, path, download);
        if (!download) return ResponseEntity.ok(ApiResponse.ok(data));
        var content = runtime.artifact("exports", data.getString("sha256"));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .contentLength(Files.size(content)).header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(Path.of(path).getFileName().toString(), StandardCharsets.UTF_8).build().toString())
                .body(new FileSystemResource(content));
    }

    @PostMapping("/draft/{id}/{draftId}/python-uploads")
    @RequirePermission("model:python-code")
    public ApiResponse<Map<String,String>> upload(@PathVariable Long id, @PathVariable Long draftId,
            @RequestParam(required=false) MultipartFile file, @RequestParam(required=false) String sftpPath) throws IOException {
        edit(id, draftId);
        String sha = uploads.accept(sftp.input(file, sftpPath), maxBytes).digest();
        long expires = Instant.now().plusSeconds(1800).getEpochSecond();
        String signature = ticket(id, draftId, sha, expires);
        return ApiResponse.ok(Map.of("uploadId", sha + "." + expires + "." + signature));
    }
    private String ticket(Long id, Long draftId, String digest, long expires) {
        return runtime.mac(List.of("tianshu.python.file-upload.v1", access.current().userId(), id, draftId, digest, expires));
    }
    private void authorizeUploads(Long id, Long draftId, List<JSONObject> changes) {
        for (JSONObject change : changes) {
            change.remove("sourceDigest");
            if (!Set.of("ADD_FILE", "REPLACE_FILE").contains(change.getString("op"))) continue;
            String token = Objects.toString(change.remove("uploadId"), "");
            if (!token.matches("[0-9a-f]{64}\\.[0-9]{1,12}\\.[0-9a-f]{64}")) throw new IllegalArgumentException("无效的文件上传引用");
            String[] parts = token.split("\\.");
            long expires = Long.parseLong(parts[1]);
            if (expires < Instant.now().getEpochSecond() || !MessageDigest.isEqual(parts[2].getBytes(StandardCharsets.US_ASCII),
                    ticket(id, draftId, parts[0], expires).getBytes(StandardCharsets.US_ASCII)))
                throw new IllegalArgumentException("暂存文件已过期或不属于此草稿及账户");
            change.put("sourceDigest", parts[0]);
        }
    }
    private GovernanceRequestView edit(Long id, Long draftId) {
        models.requirePythonManagement();
        var draft = approvals.editableModelDraft(id, draftId, operator.resolve());
        access.requirePermission("model:replace", draft.projectId());
        return draft;
    }
    public record Edits(String expectedSnapshotDigest, List<JSONObject> changes, JSONObject entrypoint,
                        JSONObject pythonConfig, JSONObject inputSchema, JSONObject outputSchema) {}
    @PostMapping("/draft/{id}/{draftId}/python-files")
    @RequirePermission("model:python-code")
    public ApiResponse<GovernanceRequestView> change(@PathVariable Long id, @PathVariable Long draftId, @RequestBody Edits request) throws IOException {
        var current = edit(id, draftId);
        if (!Objects.equals(current.snapshotDigest(), request.expectedSnapshotDigest()))
            throw new RuleGovernanceException(409, "DRAFT_CHANGED", "模型草稿已变化，请重新加载后合并", List.of());
        String actor = operator.resolve();
        RuleModel model = drafts.load(id, draftId, actor).model();
        JSONObject original = runtime.managementControls(model);
        if (original == null) throw new IllegalArgumentException("缺少已冻结的模型入口配置");
        JSONObject source = new JSONObject(new LinkedHashMap<>(original));
        if (request.pythonConfig() != null) source.putAll(request.pythonConfig());
        if (request.entrypoint() != null) source.put("entrypoint", request.entrypoint());
        if (request.inputSchema() != null) source.put("inputSchema", request.inputSchema());
        if (request.outputSchema() != null) source.put("outputSchema", request.outputSchema());
        String filename = model.getModelFileName(), sha = model.getModelDigest(), area = "incoming";
        if (request.changes() != null && !request.changes().isEmpty()) {
            authorizeUploads(id, draftId, request.changes());
            var result = runtime.change(model, request.changes());
            if (!result.getBooleanValue("noChange")) {
                sha = result.getString("packageDigest");
                area = "exports";
                filename = "model.zip";
            }
        }
        if (area.equals("incoming") && source.equals(original)) return ApiResponse.ok(current);
        Path artifact = runtime.artifact(area, sha);
        if (Files.size(artifact) > maxBytes) throw new IllegalArgumentException("更新后的模型包超过文件大小上限");
        PythonUploadStore.Verified verified;
        try (var input = Files.newInputStream(artifact)) { verified = uploads.accept(input, maxBytes); }
        if (!sha.equals(verified.digest())) throw new IllegalStateException("更新后的模型包摘要不符");
        models.preparePythonReplacement(model, filename, verified, source);
        var save = new GovernanceDraftRequest();
        save.setSnapshotJson(CanonicalJson.write(model));
        save.setExpectedSnapshotDigest(request.expectedSnapshotDigest());
        save.setChangeSummary("更新 Python 模型包文件及执行契约");
        return ApiResponse.ok(GovernanceRequestView.from(approvals.saveDraft(draftId, save, actor)));
    }
}
