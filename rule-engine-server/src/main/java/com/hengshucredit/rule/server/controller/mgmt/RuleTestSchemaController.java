package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.model.dto.RuleTestSchemaRequest;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.RuleTestSchemaService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.annotation.Resource;

/** 为规则、模型、变量或实验的测试页统一解析字段、依赖和示例输入。 */
@RestController
@RequestMapping("/api/rule")
public class RuleTestSchemaController {

    @Resource
    private RuleTestSchemaService ruleTestSchemaService;

    /**
     * 按目标和执行来源生成测试结构，调用方可要求同时返回本次解析的设计内容。需 {@code rule:view} 权限。
     *
     * @param request 目标类型和主键、项目及可选的测试来源或模型文本
     * @return 外部输入、运行时节点、输出、示例与来源信息
     */
    @PostMapping("/test-schema")
    @RequirePermission("rule:view")
    public ApiResponse<RuleTestSchema> build(@RequestBody RuleTestSchemaRequest request) {
        return ApiResponse.ok(ruleTestSchemaService.build(request));
    }
}
