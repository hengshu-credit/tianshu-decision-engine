package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.model.dto.ResourcePreflightReport;
import com.hengshucredit.rule.server.service.ResourcePreflightService;
import com.hengshucredit.rule.server.security.RequirePermission;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.*;

/** 按资源类型选择已保存配置的预检逻辑，先按实际资源校验查看权限。 */
@RestController
@RequestMapping("/api/rule/preflight")
public class ResourcePreflightController {
    @Resource private ResourcePreflightService service;
    @Resource private com.hengshucredit.rule.server.security.ConsoleAccessGuard accessGuard;

    /**
     * 对外数接口、数据库、变量或模型进行配置预检，不发起真实连通性测试。
     *
     * @param resourceType 目标资源类型
     * @param id 已保存资源的业务主键
     * @return 阻断项和风险提示，类型不受支持时返回参数错误
     */
    @GetMapping("/{resourceType}/{id:\\d+}")
    @RequirePermission("")
    public ApiResponse<ResourcePreflightReport> check(@PathVariable String resourceType, @PathVariable Long id) {
        accessGuard.requireResource(resourceType, "view");
        try {
            ResourcePreflightReport report = switch (resourceType.trim().toUpperCase(java.util.Locale.ROOT)) {
                case "API", "EXTERNAL_API" -> service.externalApi(id);
                case "DB", "DATABASE" -> service.database(id);
                case "VARIABLE" -> service.variable(id);
                case "MODEL" -> service.model(id);
                default -> throw new IllegalArgumentException("资源类型不受支持: " + resourceType);
            };
            return ApiResponse.ok(report);
        } catch (IllegalArgumentException error) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PARAMETER_INVALID, error.getMessage());
        }
    }
}
