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

/** 管理冻结制品、迁移下载、导入和目标环境部署。制品导入后仍需显式选择目标规则和本地资源绑定。 */
@RestController
@RequestMapping("/api/rule/artifact")
public class DecisionArtifactController {
    @Resource
    private ArtifactDeploymentService deploymentService;
    @Resource
    private ConsoleOperatorResolver operatorResolver;
    @Resource
    private RulePublishOutboxService outboxService;

    /**
     * 读取制品元信息及其组成，供查看部署前的依赖情况。
     *
     * @param artifactId 决策制品主键
     * @return 制品详情与组件说明
     */
    @GetMapping("/{artifactId:\\d+}")
    public ApiResponse<Map<String, Object>> detail(@PathVariable Long artifactId) {
        return ApiResponse.ok(deploymentService.describeArtifact(artifactId));
    }

    /**
     * 查询一份制品在各目标环境的部署记录。
     *
     * @param artifactId 决策制品主键
     * @return 该制品的部署历史
     */
    @GetMapping("/{artifactId:\\d+}/deployments")
    public ApiResponse<List<ArtifactDeployment>> deployments(@PathVariable Long artifactId) {
        return ApiResponse.ok(deploymentService.listDeployments(artifactId));
    }

    /**
     * 为指定部署目标加载候选规则和资源绑定选项。
     *
     * @param artifactId 决策制品主键
     * @param targetProjectId 目标项目主键，0 表示全局范围
     * @return 当前环境可以选择的部署资源
     */
    @GetMapping("/{artifactId:\\d+}/deployment-options")
    public ApiResponse<Map<String, Object>> deploymentOptions(@PathVariable Long artifactId,
                                                    @RequestParam(required = false) Long targetProjectId) {
        return ApiResponse.ok(deploymentService.deploymentOptions(artifactId, targetProjectId));
    }

    /**
     * 查看一次部署中已落地的组件绑定。
     *
     * @param deploymentId 制品部署记录主键
     * @return 包内组件到本地资源主键的对应关系
     */
    @GetMapping("/deployments/{deploymentId:\\d+}/bindings")
    public ApiResponse<List<ArtifactResourceBinding>> bindings(@PathVariable Long deploymentId) {
        return ApiResponse.ok(deploymentService.listBindings(deploymentId));
    }

    /**
     * 为发布管理页面查询最近的通知投递情况，省略完整消息正文。
     *
     * @param definitionId 规则定义主键
     * @param limit 最多返回的最近记录数
     * @return 带消息摘要和重试状态的投递记录
     */
    @GetMapping("/outbox")
    public ApiResponse<List<RulePublishOutboxSummary>> outbox(@RequestParam Long definitionId,
                                            @RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.ok(outboxService.listRecentSummary(definitionId, limit));
    }

    /**
     * 下载原始决策制品，在响应头分别提供内容摘要和压缩包摘要。需 {@code rule:download} 权限。
     *
     * @param artifactId 决策制品主键
     * @return 包含 ZIP 字节、文件名和校验信息的附件响应
     */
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

    /**
     * 将制品封装成离线资源迁移包，供目标环境预检和导入。需 {@code rule:download} 权限。
     *
     * @param artifactId 决策制品主键
     * @param includeDependencies 是否同时打包关联依赖
     * @return 带迁移包类型标记的 ZIP 附件响应
     */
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

    /**
     * 读取非空制品包并校验预期摘要，登记当前导入人。需 {@code rule:upload} 权限。
     *
     * @param file 上传的制品 ZIP 文件
     * @param expectedPackageDigest 供核对整个压缩包的预期摘要
     * @return 兼容性、重复导入标记及部署所需组件，失败时返回拒绝原因
     */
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

    /**
     * 按申请中的目标和显式资源绑定部署制品，区分输入错误和部署冲突。需 {@code rule:deploy} 权限。
     *
     * @param request 制品、环境、新建或既有规则选择及组件绑定
     * @return 成功的部署记录或冲突及校验说明
     */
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

    /**
     * 解析本次制品写操作的审计归属。
     *
     * @return 当前操作人，未注入解析器时使用系统控制台标识
     */
    private String actor() {
        return operatorResolver == null ? ConsoleOperatorResolver.SYSTEM_CONSOLE : operatorResolver.resolve();
    }
}
