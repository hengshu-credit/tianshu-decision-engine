package com.hengshucredit.rule.server.system;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.ExternalCodeMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 使用现有项目凭证鉴权，只同步公开结果码配置，不同步邮件或账户配置。 */
@RestController
public class SystemCodeMappingSyncController {
    private final SystemResponseMapping mapping;
    /**
     * 注入与对外响应共用的生效映射读取组件。
     *
     * @param mapping 系统对外结果码映射服务
     */
    public SystemCodeMappingSyncController(SystemResponseMapping mapping) { this.mapping = mapping; }
    /**
     * 供项目凭据认证后的客户端同步当前版本。
     *
     * @return 仅含对外结果码映射的成功响应
     */
    @GetMapping("/api/rule/sync/system-code-mapping")
    public ApiResponse<ExternalCodeMapping> get() { return ApiResponse.ok(mapping.current()); }
}
