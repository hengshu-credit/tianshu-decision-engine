package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.model.dto.ApiDocScenarioCopyRequest;
import com.hengshucredit.rule.model.dto.ApiDocScenarioSaveRequest;
import com.hengshucredit.rule.model.dto.ApiDocScenarioSortRequest;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.ApiScenarioExecutionRequest;
import com.hengshucredit.rule.model.dto.ApiScenarioExecutionResponse;
import com.hengshucredit.rule.model.dto.ResolvedField;
import com.hengshucredit.rule.model.dto.RuleTestSchemaRequest;
import com.hengshucredit.rule.model.dto.TestExpectationResult;
import com.hengshucredit.rule.model.entity.RuleApiDocScenario;
import com.hengshucredit.rule.server.service.RuleApiDocScenarioService;
import com.hengshucredit.rule.server.service.RuleExecuteService;
import com.hengshucredit.rule.server.service.RuleTestExpectationService;
import com.hengshucredit.rule.server.service.RuleTestSchemaService;
import com.hengshucredit.rule.server.security.RequirePermission;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.annotation.Resource;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** 按规则维护接口场景和固定用例。普通试跑只返回执行结果，带预期的试跑另行生成校验结论及回归凭据。 */
@RestController
@RequestMapping("/api/rule/definition/{definitionId:\\d+}/api-scenarios")
public class RuleApiDocScenarioController {

    @Resource
    private RuleApiDocScenarioService scenarioService;

    @Resource
    private RuleExecuteService executeService;
    @Resource
    private RuleTestExpectationService expectationService;
    @Resource
    private RuleTestSchemaService testSchemaService;
    @Resource
    private com.hengshucredit.rule.server.service.RuleRegressionEvidenceService regressionEvidence;

    /**
     * 校验规则访问范围后分页查询固定用例执行证据。需 {@code rule:view} 权限。
     *
     * @param definitionId 规则定义主键
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @return 回归报告摘要列表
     */
    @GetMapping("/reports")
    @RequirePermission("rule:view")
    public ApiResponse<com.baomidou.mybatisplus.core.metadata.IPage<com.hengshucredit.rule.model.entity.RuleRegressionEvidence>> reports(
            @PathVariable Long definitionId,
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "1") int pageNum,
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "20") int pageSize) {
        return execute(() -> { scenarioService.requireDefinitionAccess(definitionId); return regressionEvidence.history(definitionId, pageNum, pageSize); });
    }

    /**
     * 按规则及报告主键核对一次回归的实际来源。需 {@code rule:view} 权限。
     *
     * @param definitionId 规则定义主键
     * @param reportId 回归证据主键
     * @return 完整回归报告和校验信息
     */
    @GetMapping("/reports/{reportId:\\d+}")
    @RequirePermission("rule:view")
    public ApiResponse<com.hengshucredit.rule.model.entity.RuleRegressionEvidence> reportDetail(
            @PathVariable Long definitionId, @PathVariable Long reportId) {
        return execute(() -> { scenarioService.requireDefinitionAccess(definitionId); return regressionEvidence.detail(definitionId, reportId); });
    }

    /**
     * 指定要检查回归证据的已保存修订。
     *
     * @param revisionId 所选规则修订的主键
     */
    public record RegressionCheckRequest(Long revisionId) { }

    /**
     * 检查指定修订的启用用例是否均有有效通过证据。需 {@code rule:edit} 权限。
     *
     * @param definitionId 规则定义主键
     * @param request 包含已保存修订主键的请求
     * @return 能否继续发布及缺失、过期或失败的场景
     */
    @PostMapping("/reports/check")
    @RequirePermission("rule:edit")
    public ApiResponse<com.hengshucredit.rule.model.dto.RuleRegressionGate> checkReports(
            @PathVariable Long definitionId, @RequestBody RegressionCheckRequest request) {
        return execute(() -> {
            scenarioService.requireDefinitionAccess(definitionId);
            if (request == null || request.revisionId() == null) throw new IllegalArgumentException("请选择已保存的草稿或版本");
            return regressionEvidence.checkRevision(definitionId, request.revisionId());
        });
    }

    /**
     * 解析场景输入和预期后执行规则，核对实际响应并记录执行证据。需 {@code rule:edit} 权限。
     *
     * @param definitionId 规则定义主键
     * @param request 已存场景标识及本次覆盖的报文、预期和执行来源
     * @return 执行快照、预期校验明细及可用的报告标识
     */
    @PostMapping("/execute-validated")
    @RequirePermission("rule:edit")
    public ApiResponse<ApiScenarioExecutionResponse> executeValidated(@PathVariable Long definitionId,
            @RequestBody ApiScenarioExecutionRequest request) {
        return execute(() -> {
            return new com.hengshucredit.rule.server.service.RuleScenarioRunner(scenarioService,executeService,expectationService,
                    testSchemaService,regressionEvidence).run(definitionId,request);
        });
    }

    /**
     * 列出规则下的已保存场景，供编辑或选择固定用例。
     *
     * @param definitionId 规则定义主键
     * @return 该规则的场景清单
     */
    @GetMapping
    public ApiResponse<List<RuleApiDocScenario>> list(@PathVariable Long definitionId) {
        return execute(() -> scenarioService.listByDefinition(definitionId));
    }

    /**
     * 保存一组请求和响应报文作为新的测试场景。
     *
     * @param definitionId 规则定义主键
     * @param request 场景名称、报文、预期与文档收录选项
     * @return 新增场景与提取的响应码
     */
    @PostMapping
    public ApiResponse<RuleApiDocScenario> create(@PathVariable Long definitionId,
                                        @RequestBody ApiDocScenarioSaveRequest request) {
        return execute(() -> scenarioService.create(definitionId, request));
    }

    /**
     * 校验场景所属规则后更新其内容和收录设置。
     *
     * @param definitionId 规则定义主键
     * @param scenarioId 当前规则下的场景主键
     * @param request 要保存的场景报文和设置
     * @return 更新后的场景，未提交的预期配置保留原值
     */
    @PutMapping("/{scenarioId:\\d+}")
    public ApiResponse<RuleApiDocScenario> update(@PathVariable Long definitionId,
                                        @PathVariable Long scenarioId,
                                        @RequestBody ApiDocScenarioSaveRequest request) {
        return execute(() -> scenarioService.update(definitionId, scenarioId, request));
    }

    /**
     * 将现有场景复制为同一规则下的新用例。
     *
     * @param definitionId 规则定义主键
     * @param scenarioId 当前规则下的场景主键
     * @param request 副本的新场景名称
     * @return 默认不纳入接口文档的场景副本
     */
    @PostMapping("/{scenarioId:\\d+}/copy")
    public ApiResponse<RuleApiDocScenario> copy(@PathVariable Long definitionId,
                                      @PathVariable Long scenarioId,
                                      @RequestBody(required = false) ApiDocScenarioCopyRequest request) {
        return execute(() -> scenarioService.copy(definitionId, scenarioId,
                request == null ? null : request.getScenarioName()));
    }

    /**
     * 按提交的场景主键顺序调整展示位置。
     *
     * @param definitionId 规则定义主键
     * @param request 同一规则下按目标顺序排列的场景主键
     * @return 排序完成的空响应或参数错误
     */
    @PutMapping("/sort")
    public ApiResponse<Void> sort(@PathVariable Long definitionId,
                        @RequestBody(required = false) ApiDocScenarioSortRequest request) {
        return executeVoid(() -> scenarioService.sort(definitionId,
                request == null ? null : request.getScenarioIds()));
    }

    /**
     * 核对归属后删除指定规则下的场景。
     *
     * @param definitionId 规则定义主键
     * @param scenarioId 当前规则下的场景主键
     * @return 删除成功的空响应或参数错误
     */
    @DeleteMapping("/{scenarioId:\\d+}")
    public ApiResponse<Void> delete(@PathVariable Long definitionId, @PathVariable Long scenarioId) {
        return executeVoid(() -> scenarioService.delete(definitionId, scenarioId));
    }

    /**
     * 用临时参数执行规则，不做场景预期比较。
     *
     * @param definitionId 规则定义主键
     * @param body 可含 params 及执行项目 projectId，未提供参数时使用空映射
     * @return 本次规则运行结果
     */
    @PostMapping("/execute")
    @SuppressWarnings("unchecked")
    public ApiResponse<RuleResult> execute(@PathVariable Long definitionId,
                                 @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> params = body != null && body.get("params") instanceof Map
                ? (Map<String, Object>) body.get("params") : Collections.emptyMap();
        Long projectId = body == null || body.get("projectId") == null
                ? null : Long.valueOf(body.get("projectId").toString());
        return ApiResponse.ok(executeService.testExecute(
                definitionId, params, projectId));
    }

    /**
     * 运行带返回值的场景操作并把输入异常归为参数错误。
     *
     * @param <T> 场景操作返回的数据类型
     * @param action 待调用的场景服务操作
     * @return 业务结果或保留异常说明的失败响应
     */
    private <T> ApiResponse<T> execute(Supplier<T> action) {
        try {
            return ApiResponse.ok(action.get());
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PARAMETER_INVALID, e.getMessage());
        }
    }

    /**
     * 运行排序或删除等无数据返回的操作。
     *
     * @param action 已绑定目标的场景写入操作
     * @return 成功时无数据，参数异常时返回错误说明
     */
    private ApiResponse<Void> executeVoid(Runnable action) {
        try {
            action.run();
            return ApiResponse.ok();
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PARAMETER_INVALID, e.getMessage());
        }
    }
}
