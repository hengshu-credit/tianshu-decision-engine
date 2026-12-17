package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.model.ApiResponse;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.hengshucredit.rule.model.entity.RuleFieldValidation;
import com.hengshucredit.rule.server.governance.GovernedProjectionMutation;
import com.hengshucredit.rule.server.service.RuleFieldValidationService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.annotation.Resource;
import java.util.List;

/** 维护可复用的字段约束，按项目列举输入字段可绑定的校验规则。 */
@RestController
@RequestMapping("/api/rule/field-validation")
public class RuleFieldValidationController {

    @Resource
    private RuleFieldValidationService service;

    /**
     * 按项目和校验类型筛选字段约束。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param projectId 所属项目主键
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param validationType 必填、正则、范围等校验类别
     * @param keyword 用于匹配资源编码或名称的关键词
     * @return 当前可见的校验规则页
     */
    @GetMapping("/list")
    @RequirePermission(value="validation:view", anyOf={"builtin-validation:view"})
    public ApiResponse<IPage<RuleFieldValidation>> list(
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "10") int pageSize,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) String validationType,
            @RequestParam(required = false) String keyword) {
        return ApiResponse.ok(service.pageList(pageNum, pageSize, projectId, scope, validationType, keyword));
    }

    /**
     * 为规则或实验字段选择可引用的约束。
     *
     * @param projectId 所属项目主键
     * @return 该项目可使用的字段校验规则
     */
    @GetMapping("/available")
    @RequirePermission(value="validation:view", anyOf={"builtin-validation:view"})
    public ApiResponse<List<RuleFieldValidation>> available(@RequestParam(required = false) Long projectId) {
        return ApiResponse.ok(service.listAvailable(projectId));
    }

    /**
     * 旧入口用于建立一条可复用的字段校验规则。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param rule 校验类型、约束值、作用范围与失败提示
     * @return 通过 HTTP 访问时返回 409，方法本身返回新建的约束配置
     */
    @PostMapping
    @GovernedProjectionMutation
    public ApiResponse<RuleFieldValidation> create(@RequestBody RuleFieldValidation rule) {
        return ApiResponse.ok(service.createRule(rule));
    }

    /**
     * 旧入口用于更新已有校验规则的约束和提示。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param rule 校验类型、约束值、作用范围与失败提示
     * @return 通过 HTTP 访问时返回 409，方法本身返回修改结果
     */
    @PutMapping
    @GovernedProjectionMutation
    public ApiResponse<Void> update(@RequestBody RuleFieldValidation rule) {
        service.updateRule(rule);
        return ApiResponse.ok();
    }

    /**
     * 旧入口用于删除选定的字段校验规则。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 校验规则主键
     * @return 通过 HTTP 访问时返回 409，方法本身返回删除结果
     */
    @DeleteMapping("/{id}")
    @GovernedProjectionMutation
    public ApiResponse<Void> delete(@PathVariable Long id) {
        service.deleteRule(id);
        return ApiResponse.ok();
    }
}
