package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.model.dto.ArtifactDeployRequest;
import com.hengshucredit.rule.model.dto.ArtifactImportResult;
import com.hengshucredit.rule.model.dto.RulePublishOutboxSummary;
import com.hengshucredit.rule.model.entity.ArtifactDeployment;
import com.hengshucredit.rule.model.entity.ArtifactResourceBinding;
import com.hengshucredit.rule.model.entity.DecisionArtifact;
import com.hengshucredit.rule.server.artifact.ArtifactDeploymentService;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import com.hengshucredit.rule.server.service.RulePublishOutboxService;
import jakarta.annotation.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/rule/artifact")
public class DecisionArtifactController {
    @Resource
    private ArtifactDeploymentService deploymentService;
    @Resource
    private ConsoleOperatorResolver operatorResolver;
    @Resource
    private RulePublishOutboxService outboxService;

    @GetMapping("/{artifactId:\\d+}")
    public ApiResponse<Map<String, Object>> detail(@PathVariable Long artifactId) {
        return ApiResponse.ok(deploymentService.describeArtifact(artifactId));
    }

    @GetMapping("/{artifactId:\\d+}/deployments")
    public ApiResponse<List<ArtifactDeployment>> deployments(@PathVariable Long artifactId) {
        return ApiResponse.ok(deploymentService.listDeployments(artifactId));
    }

    @GetMapping("/{artifactId:\\d+}/deployment-options")
    public ApiResponse<Map<String, Object>> deploymentOptions(@PathVariable Long artifactId,
                                                    @RequestParam(required = false) Long targetProjectId) {
        return ApiResponse.ok(deploymentService.deploymentOptions(artifactId, targetProjectId));
    }

    @GetMapping("/deployments/{deploymentId:\\d+}/bindings")
    public ApiResponse<List<ArtifactResourceBinding>> bindings(@PathVariable Long deploymentId) {
        return ApiResponse.ok(deploymentService.listBindings(deploymentId));
    }

    @GetMapping("/outbox")
    public ApiResponse<List<RulePublishOutboxSummary>> outbox(@RequestParam Long definitionId,
                                            @RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.ok(outboxService.listRecentSummary(definitionId, limit));
    }

    @GetMapping("/{artifactId:\\d+}/download")
    @com.hengshucredit.rule.server.security.RequirePermission("rule:download")
    public ResponseEntity<byte[]> download(@PathVariable Long artifactId) {
        DecisionArtifact artifact = deploymentService.getArtifact(artifactId);
        if (artifact == null || artifact.getPackageContent() == null) {
            throw new IllegalArgumentException("决策制品不存在");
        }
        String fileName = "artifact-" + artifactId + ".zip";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + fileName + "\"")
                .header("X-Artifact-Digest", artifact.getArtifactDigest())
                .header("X-Package-Digest", artifact.getPackageDigest())
                .contentLength(artifact.getPackageContent().length)
                .contentType(MediaType.parseMediaType("application/zip"))
                .body(artifact.getPackageContent());
    }

    @GetMapping("/{artifactId:\\d+}/migration-download")
    @com.hengshucredit.rule.server.security.RequirePermission("rule:download")
    public ResponseEntity<byte[]> migrationDownload(@PathVariable Long artifactId,
                                                    @RequestParam(defaultValue = "true") boolean includeDependencies) {
        byte[] content = deploymentService.migrationPackage(artifactId, includeDependencies);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=tianshu-resource-transfer.zip")
                .header("X-Transfer-Package", "TIANSHU_RESOURCE_TRANSFER")
                .contentLength(content.length)
                .contentType(MediaType.parseMediaType("application/zip"))
                .body(content);
    }

    @PostMapping("/import")
    @com.hengshucredit.rule.server.security.RequirePermission("rule:upload")
    public ApiResponse<ArtifactImportResult> importArtifact(@RequestPart("file") MultipartFile file,
                                                  @RequestParam(required = false)
                                                  String expectedPackageDigest) {
        try {
            if (file == null || file.isEmpty()) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.REQUEST_REJECTED, "制品文件不能为空");
            return ApiResponse.ok(deploymentService.importArtifact(file.getBytes(), expectedPackageDigest, actor()));
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.REQUEST_REJECTED, e.getMessage());
        } catch (Exception e) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.SYSTEM_ERROR, "读取制品文件失败: " + e.getMessage());
        }
    }

    @PostMapping("/deploy")
    @com.hengshucredit.rule.server.security.RequirePermission("rule:deploy")
    public ApiResponse<ArtifactDeployment> deploy(@RequestBody ArtifactDeployRequest request) {
        try {
            return ApiResponse.ok(deploymentService.deploy(request, actor()));
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.REQUEST_REJECTED, e.getMessage());
        } catch (IllegalStateException e) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_CONFLICT, e.getMessage());
        }
    }

    private String actor() {
        return operatorResolver == null ? ConsoleOperatorResolver.SYSTEM_CONSOLE : operatorResolver.resolve();
    }
}
