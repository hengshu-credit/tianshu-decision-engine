package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.core.compiler.CompileResult;
import com.hengshucredit.rule.model.dto.RuleExecuteResult;
import com.hengshucredit.rule.model.dto.RuleExpressionRequest;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.server.service.RuleCompileService;
import com.hengshucredit.rule.server.service.RuleExpressionTestService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.annotation.Resource;

/** 对当前表达式节点单独编译、分析测试输入和试算，不保存整个规则模型。 */
@RestController
@RequestMapping("/api/rule/expression")
public class RuleExpressionController {

    @Resource
    private RuleCompileService compileService;

    @Resource
    private RuleExpressionTestService expressionTestService;

    /**
     * 在所属规则上下文中编译单个表达式。
     *
     * @param request 规则主键、表达式节点、依赖解析模式和可选测试参数
     * @return 编译结果，缺少规则主键时返回编译诊断
     */
    @PostMapping("/compile")
    public ApiResponse<CompileResult> compile(@RequestBody(required = false) RuleExpressionRequest request) {
        if (request == null || request.getRuleId() == null) {
            return ApiResponse.ok(CompileResult.fail("规则 ID 不能为空"));
        }
        return ApiResponse.ok(compileService.compileExpression(request.getRuleId(), request.getOperand()));
    }

    /**
     * 按直接或深层依赖分析表达式的输入字段。
     *
     * @param request 规则主键、表达式节点、依赖解析模式和可选测试参数
     * @return 测试输入结构、样本及依赖诊断
     */
    @PostMapping("/schema")
    public ApiResponse<RuleTestSchema> schema(@RequestBody(required = false) RuleExpressionRequest request) {
        try {
            return ApiResponse.ok(expressionTestService.buildSchema(request));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 用当前测试值执行表达式。
     *
     * @param request 规则主键、表达式节点、依赖解析模式和可选测试参数
     * @return 试算结果及运行耗时、错误信息
     */
    @PostMapping("/test")
    public ApiResponse<RuleExecuteResult> test(@RequestBody(required = false) RuleExpressionRequest request) {
        return ApiResponse.ok(expressionTestService.execute(request));
    }
}
