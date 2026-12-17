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

    /**
     * 装配 Python 环境清单导出、目标授权与可用性检测。
     *
     * @param environments 受管Python环境注册服务
     * @param runtime 目标Python运行时客户端
     * @param models 模型管理与原生权限校验服务
     * @param access 当前操作人的访问控制服务
     * @param transfer 负责核对环境和依赖的模型迁移服务
     */
    TransferPythonController(PythonEnvironmentRegistry environments, PythonRuntimeClient runtime, RuleModelService models,
                             ConsoleProjectAccess access, TransferPythonModel transfer) {
        this.environments = environments;
        this.runtime = runtime;
        this.models = models;
        this.access = access;
        this.transfer = transfer;
    }

    /**
     * 核验 Python 管理权限后导出已发布环境的可迁移定义。
     *
     * @param id 已发布的环境版本标识
     * @return 通过字段筛选并计算校验值的环境清单
     */
    @GetMapping("/{id}")
    @RequirePermission("transfer:export")
    public ApiResponse<Map<String, Object>> export(@PathVariable String id) {
        models.requirePythonManagement();
        return ApiResponse.ok(portable(environments.publishedTransferManifest(id)));
    }

    /**
     * 按允许字段重建环境定义，附版本和摘要后计算清单校验值。
     *
     * @param manifest 受管环境的原始清单
     * @return 带格式标识与校验值的公开配置
     */
    static Map<String, Object> portable(Map<?, ?> manifest) {
        var output = TransferPythonModel.definition(manifest);
        output.put("format", FORMAT);
        for (String field : java.util.List.of("id", "envDigest", "baseProfileDigest"))
            output.put(field, TransferPythonModel.digest(manifest, field));
        output.put("checksum", Sha256Digests.bytes(CanonicalJson.writeBytes(output)));
        return output;
    }

    /**
     * 检查目标范围、清单完整性和已部署的兼容版本，不创建环境。
     *
     * @param projectId 所属项目主键
     * @param input 由导出端计算校验值的环境清单
     * @return 可用版本、运行时状态与依赖缺口
     */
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
