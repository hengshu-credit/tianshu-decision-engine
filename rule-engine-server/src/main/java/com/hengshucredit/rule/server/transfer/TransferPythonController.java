package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.RuleModelService;
import com.hengshucredit.rule.server.service.python.PythonEnvironmentRegistry;
import com.hengshucredit.rule.server.service.python.PythonRuntimeClient;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/** 单独迁移环境时只交付白名单字段。构建、登记和发布仍走环境管理的鉴权与审批。 */
@RestController
@RequestMapping("/api/rule/transfer/python")
public class TransferPythonController {
    private static final String FORMAT = "TIANSHU_PYTHON_ENVIRONMENT_V1";
    private final PythonEnvironmentRegistry environments;
    private final PythonRuntimeClient runtime;
    private final RuleModelService models;
    private final ConsoleProjectAccess access;
    private final TransferPythonModel transfer;

    TransferPythonController(PythonEnvironmentRegistry environments, PythonRuntimeClient runtime, RuleModelService models,
                             ConsoleProjectAccess access, TransferPythonModel transfer) {
        this.environments = environments;
        this.runtime = runtime;
        this.models = models;
        this.access = access;
        this.transfer = transfer;
    }

    @GetMapping("/{id}")
    @RequirePermission("transfer:export")
    public ApiResponse<Map<String, Object>> export(@PathVariable String id) {
        models.requirePythonManagement();
        return ApiResponse.ok(portable(environments.publishedTransferManifest(id)));
    }

    static Map<String, Object> portable(Map<?, ?> manifest) {
        var output = TransferPythonModel.definition(manifest);
        output.put("format", FORMAT);
        for (String field : java.util.List.of("id", "envDigest", "baseProfileDigest"))
            output.put(field, TransferPythonModel.digest(manifest, field));
        output.put("checksum", Sha256Digests.bytes(CanonicalJson.writeBytes(output)));
        return output;
    }

    @PostMapping("/check")
    @RequirePermission("transfer:import")
    public ApiResponse<Map<String, Object>> check(@RequestParam(required = false) Long projectId,
                                                 @RequestBody Map<String, Object> input) {
        models.requirePythonManagement();
        if (projectId != null && projectId <= 0) throw new IllegalArgumentException("请选择有效的目标项目");
        access.requireScope(projectId == null ? "GLOBAL" : "PROJECT", projectId);
        access.requirePermission("transfer:import", projectId);
        access.requirePermission("model:view", projectId);
        var definition = portable(input);
        if (!definition.equals(input)) throw new IllegalArgumentException("环境定义或清单摘要不匹配，请重新导出");
        definition.put("projectId", projectId == null ? null : projectId.toString());
        definition.put("runtimeEnabled", runtime.enabled());
        if (runtime.enabled()) {
            String active = null;
            try {
                active = environments.transferEnvironment(projectId, (String) definition.get("id"),
                        (String) definition.get("envDigest"), (String) definition.get("baseProfileDigest"));
            } catch (IllegalArgumentException missing) {
                // 仍需识别该环境是否已经构建但尚未发布。
            }
            transfer.detect(definition, projectId, new LinkedHashMap<>(), active);
        }
        return ApiResponse.ok(definition);
    }
}
