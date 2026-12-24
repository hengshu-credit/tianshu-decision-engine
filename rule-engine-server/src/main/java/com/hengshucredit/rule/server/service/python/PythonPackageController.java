package com.hengshucredit.rule.server.service.python;

import com.hengshucredit.rule.server.model.ModelFileFormat;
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

/** 为管理端提供 Python 模型包检查、草稿与历史文件读取、上传暂存和编辑保存。文件替换通过草稿审批生效。 */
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
    @Value(ModelFileFormat.PYTHON_SIZE_PROPERTY) private long maxBytes;

    /**
     * 校验上传权限并扫描原件，再由运行时静态解析候选入口。
     *
     * @param projectId 所属项目主键，全局资源为空
     * @param file 直接上传的文件，与SFTP路径二选一
     * @param sftpPath 受管SFTP目录中的来源路径
     * @return 模型文件清单和可选入口
     * @throws IOException 读写模型包或工作区文件失败
     */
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

    public record FileWorkspace(Long sourceVersionId) {}

    /**
     * 校验模型实际所属项目的编辑权限，打开当前工作区或从指定治理快照创建独立草稿。
     *
     * @param id 模型主键
     * @return 可供继续编辑的模型草稿
     */
    @PostMapping("/{id}/python-draft")
    @RequirePermission("model:python-code")
    public ApiResponse<GovernanceRequestView> open(@PathVariable Long id, @RequestBody(required = false) FileWorkspace request) {
        models.requirePythonManagement();
        var model = models.getDetail(id);
        access.requirePermission("model:edit", model.getProjectId());
        if (request != null && request.sourceVersionId() != null) {
            access.requirePermission("model:replace", model.getProjectId());
            return ApiResponse.ok(approvals.openPythonVersionWorkspace(id, request.sourceVersionId(), operator.resolve()));
        }
        return ApiResponse.ok(approvals.openPythonFileWorkspace(id, operator.resolve()));
    }
    /**
     * 查询指定模型在运行时节点的准备状态，查看非发布状态还需代码管理权限。
     *
     * @param id 模型主键
     * @return 节点状态或运行时未启用标志
     */
    @GetMapping("/{id}/runtime-status")
    @RequirePermission("model:view")
    public ApiResponse<Map<String,Object>> status(@PathVariable Long id) {
        RuleModel model = models.getDetail(id);
        access.requirePermission("model:view", model.getProjectId());
        if (model.getPublishedVersion() == null || !Integer.valueOf(1).equals(model.getStatus())) models.requirePythonManagement();
        if (!runtime.enabled()) return ApiResponse.ok(Map.of("enabled", false));
        return ApiResponse.ok(runtime.status(model));
    }
    /**
     * 按当前操作者可访问的草稿取得模型包文件。
     *
     * @param id 模型主键
     * @param draftId 模型草稿所属审批单主键
     * @param path 相对于模型包根目录的路径
     * @param download 为真时下载原文件，否则预览文本
     * @return 文本预览数据或下载响应
     * @throws IOException 读写模型包或工作区文件失败
     */
    @GetMapping("/draft/{id}/{draftId}/python-file")
    @RequirePermission("model:python-code")
    public ResponseEntity<?> draftFile(@PathVariable Long id, @PathVariable Long draftId, @RequestParam String path,
                                       @RequestParam(defaultValue = "false") boolean download) throws IOException {
        models.requirePythonManagement();
        return file(drafts.load(id, draftId, operator.resolve()).model(), path, download);
    }
    /**
     * 以指定可执行版本的冻结身份读取包内文件。
     *
     * @param id 模型主键
     * @param version 模型内部版本号
     * @param path 相对于模型包根目录的路径
     * @param download 为真时下载原文件，否则预览文本
     * @return 历史文件的预览数据或下载响应
     * @throws IOException 读写模型包或工作区文件失败
     */
    @GetMapping("/version/{id}/{version}/python-file")
    @RequirePermission("model:python-code")
    public ResponseEntity<?> versionFile(@PathVariable Long id, @PathVariable Integer version, @RequestParam String path,
                                         @RequestParam(defaultValue = "false") boolean download) throws IOException {
        models.requirePythonManagement();
        return file(models.executableVersion(id, version), path, download);
    }

    /**
     * 读取当前草稿中供模型管理员编辑的完整执行控件。
     *
     * @param id 模型主键
     * @param draftId 模型草稿所属审批单主键
     * @return 草稿的原始预热与入口设置
     */
    @GetMapping("/draft/{id}/{draftId}/python-controls")
    @RequirePermission("model:python-code")
    public ApiResponse<JSONObject> draftControls(@PathVariable Long id, @PathVariable Long draftId) {
        models.requirePythonManagement();
        return ApiResponse.ok(runtime.managementControls(drafts.load(id,draftId,operator.resolve()).model()));
    }

    /**
     * 核对历史模型所属项目的查看权限后读取冻结配置。
     *
     * @param id 模型主键
     * @param version 模型内部版本号
     * @return 所选版本的管理端执行控件
     */
    @GetMapping("/version/{id}/{version}/python-controls")
    @RequirePermission("model:python-code")
    public ApiResponse<JSONObject> versionControls(@PathVariable Long id, @PathVariable Integer version) {
        models.requirePythonManagement();
        RuleModel model = models.executableVersion(id,version);
        access.requirePermission("model:view",model.getProjectId());
        return ApiResponse.ok(runtime.managementControls(model));
    }
    /**
     * 依据模型实际归属检查查看及下载权限，下载时从导出目录按摘要定位文件。
     *
     * @param model 绑定冻结执行身份的模型
     * @param path 相对于模型包根目录的路径
     * @param download 为真时下载原文件，否则预览文本
     * @return 包含预览内容的响应或带附件文件名的二进制响应
     * @throws IOException 读写模型包或工作区文件失败
     */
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

    /**
     * 为可编辑草稿暂存已扫描文件，签发绑定当前账户的 30 分钟上传凭证。
     *
     * @param id 模型主键
     * @param draftId 模型草稿所属审批单主键
     * @param file 直接上传的文件，与SFTP路径二选一
     * @param sftpPath 受管SFTP目录中的来源路径
     * @return 文件变更操作使用的 uploadId
     * @throws IOException 读写模型包或工作区文件失败
     */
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
    /**
     * 对账户、模型、草稿、摘要及到期时间统一签名，供上传与应用变更时复核。
     *
     * @param id 模型主键
     * @param draftId 模型草稿所属审批单主键
     * @param digest 上传文件的SHA-256摘要
     * @param expires 上传凭证到期的Unix时间戳，单位秒
     * @return 上传凭证的消息认证码
     */
    private String ticket(Long id, Long draftId, String digest, long expires) {
        return runtime.mac(List.of("tianshu.python.file-upload.v1", access.current().userId(), id, draftId, digest, expires));
    }
    /**
     * 清除调用者提供的来源摘要，校验新增与替换文件的上传凭证后写回可信摘要。
     *
     * @param id 模型主键
     * @param draftId 模型草稿所属审批单主键
     * @param changes 按顺序应用的文件变更列表
     */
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
    /**
     * 写入前确认草稿可由当前操作者编辑，并校验模型替换权限。
     *
     * @param id 模型主键
     * @param draftId 模型草稿所属审批单主键
     * @return 与目标模型匹配的可编辑审批草稿
     */
    private GovernanceRequestView edit(Long id, Long draftId) {
        models.requirePythonManagement();
        var draft = approvals.editableModelDraft(id, draftId, operator.resolve());
        access.requirePermission("model:replace", draft.projectId());
        return draft;
    }
    /**
     * 提交一次文件与契约的联合修改，未指定的配置项沿用原值。
     *
     * @param expectedSnapshotDigest 打开草稿时的快照摘要
     * @param changes 按顺序应用的文件变更列表
     * @param entrypoint 新的执行入口
     * @param pythonConfig 需要合并的执行配置
     * @param inputSchema 可选输入结构
     * @param outputSchema 可选输出结构
     */
    public record Edits(String expectedSnapshotDigest, List<JSONObject> changes, JSONObject entrypoint,
                        JSONObject pythonConfig, JSONObject inputSchema, JSONObject outputSchema) {}
    /**
     * 对照原快照应用文件和控件变更，重新扫描、核验并预热后保存草稿，版本冲突时提示重新加载。
     *
     * @param id 模型主键
     * @param draftId 模型草稿所属审批单主键
     * @param request 携带预期摘要的文件与执行契约修改
     * @return 变更后的审批草稿，无实际变化时返回原草稿
     * @throws IOException 读写模型包或工作区文件失败
     */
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
