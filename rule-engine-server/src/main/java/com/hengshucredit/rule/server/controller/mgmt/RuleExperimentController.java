package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.hengshucredit.rule.model.dto.RuleExperimentExecuteRequest;
import com.hengshucredit.rule.model.dto.RuleExperimentExecuteResult;
import com.hengshucredit.rule.model.entity.RuleExperiment;
import com.hengshucredit.rule.model.entity.RuleExperimentExecutionLog;
import com.hengshucredit.rule.model.entity.RuleExperimentVersion;
import com.hengshucredit.rule.server.governance.GovernanceRequestView;
import com.hengshucredit.rule.server.governance.GovernedProjectionMutation;
import com.hengshucredit.rule.server.governance.LegacyGovernanceRestoreService;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import com.hengshucredit.rule.server.service.RuleExperimentService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.annotation.Resource;
import java.util.List;
import java.util.Map;

/** 管理分流实验及版本，按实验编码试跑生产组和测试组，按执行阶段查询路由结论。 */
@RestController
@RequestMapping("/api/rule/experiment")
public class RuleExperimentController {

    @Resource
    private RuleExperimentService experimentService;

    @Resource
    private ConsoleResourceAccess resources;

    @Resource
    private LegacyGovernanceRestoreService legacyRestoreService;

    @Resource
    private ConsoleOperatorResolver operatorResolver;

    /**
     * 按项目、启用状态和关键字筛选实验。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param projectId 所属项目主键
     * @param projectCode 项目编码筛选值
     * @param projectName 项目名称筛选值
     * @param status 要筛选的状态
     * @param keyword 用于匹配资源编码或名称的关键词
     * @return 分流实验配置页
     */
    @GetMapping("/list")
    public ApiResponse<IPage<RuleExperiment>> list(@RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
                                         @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
                                         @RequestParam(required = false) Long projectId,
                                         @RequestParam(required = false) String projectCode,
                                         @RequestParam(required = false) String projectName,
                                         @RequestParam(required = false) Integer status,
                                         @RequestParam(required = false) String keyword) {
        return ApiResponse.ok(experimentService.pageExperiments(pageNum, pageSize, projectId, projectCode, projectName,
                status, keyword));
    }

    /**
     * 打开实验配置及所属分组。
     *
     * @param id 分流实验主键
     * @return 实验详情，未找到时返回资源错误
     */
    @GetMapping("/{id}")
    public ApiResponse<RuleExperiment> get(@PathVariable Long id) {
        RuleExperiment experiment = experimentService.getDetail(id);
        return experiment == null ? ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "分流实验不存在") : ApiResponse.ok(experiment);
    }

    /**
     * 按请求与分组筛选实验执行日志。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param experimentId 实验主键
     * @param experimentCode 用于选择实验的原始编码
     * @param requestKey 分流请求键
     * @param traceId 执行追踪号
     * @param stage 生产或测试阶段
     * @param groupCode 实验组编码
     * @param success 分组执行是否成功
     * @param projectId 所属项目主键
     * @return 可见的分组路由和执行结果页
     */
    @GetMapping("/logs")
    public ApiResponse<IPage<RuleExperimentExecutionLog>> logs(@RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
                                                     @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
                                                     @RequestParam(required = false) Long experimentId,
                                                     @RequestParam(required = false) String experimentCode,
                                                     @RequestParam(required = false) String requestKey,
                                                     @RequestParam(required = false) String traceId,
                                                     @RequestParam(required = false) String stage,
                                                     @RequestParam(required = false) String groupCode,
                                                     @RequestParam(required = false) Integer success,
                                                     @RequestParam(required = false) Long projectId) {
        return ApiResponse.ok(experimentService.pageExecutionLogs(pageNum, pageSize, experimentId, experimentCode,
                requestKey, traceId, stage, groupCode, success, projectId));
    }

    /** 仅编译编辑区内容。已有实验还要核验原归属，不能用请求中的项目替代。 */
    @PostMapping("/compile")
    @RequirePermission("experiment:view")
    public ApiResponse<List<RuleExperimentService.CompiledGroup>> compile(@RequestBody RuleExperiment experiment) {
        if (experiment.getId() != null) resources.require("EXPERIMENT", experiment.getId(), "edit");
        try {
            return ApiResponse.ok(experimentService.compileExperiment(experiment));
        } catch (IllegalArgumentException | IllegalStateException error) {
            return ApiResponse.fail(error);
        }
    }

    /**
     * 旧入口用于保存实验定义、路由方式和分组。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param experiment 实验基本信息和各组策略
     * @return 通过 HTTP 访问时返回 409，方法本身返回保存后的实验配置
     */
    @PostMapping
    @GovernedProjectionMutation
    public ApiResponse<RuleExperiment> save(@RequestBody RuleExperiment experiment) {
        try {
            return ApiResponse.ok(experimentService.saveExperiment(experiment));
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 旧入口用于移除指定实验及关联分组。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 分流实验主键
     * @return 通过 HTTP 访问时返回 409，方法本身返回删除结果
     */
    @DeleteMapping("/{id}")
    @GovernedProjectionMutation
    public ApiResponse<Void> delete(@PathVariable Long id) {
        experimentService.deleteExperiment(id);
        return ApiResponse.ok();
    }

    /**
     * 为历史对比列出所有实验快照。
     *
     * @param experimentId 实验主键
     * @return 实验版本列表
     */
    @GetMapping("/versions/{experimentId}")
    public ApiResponse<List<RuleExperimentVersion>> listVersions(@PathVariable Long experimentId) {
        return ApiResponse.ok(experimentService.listVersions(experimentId));
    }

    /**
     * 按实验和版本读取冻结的分组及路由。
     *
     * @param experimentId 实验主键
     * @param version 要读取的历史版本号
     * @return 历史快照或未找到提示
     */
    @GetMapping("/version/{experimentId}/{version}")
    public ApiResponse<RuleExperimentVersion> getVersion(@PathVariable Long experimentId, @PathVariable Integer version) {
        RuleExperimentVersion snapshot = experimentService.getVersion(experimentId, version);
        return snapshot == null ? ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "Version not found") : ApiResponse.ok(snapshot);
    }

    /**
     * 比较同一实验的两次配置。
     *
     * @param experimentId 实验主键
     * @param leftVersion 对比基准版本号
     * @param rightVersion 待比较的版本号
     * @return 实验及分组的差异
     */
    @GetMapping("/versionCompare/{experimentId}")
    public ApiResponse<Map<String, Object>> compareVersions(@PathVariable Long experimentId,
                                                  @RequestParam Integer leftVersion,
                                                  @RequestParam Integer rightVersion) {
        try {
            return ApiResponse.ok(experimentService.compareVersions(experimentId, leftVersion, rightVersion));
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 以选定的实验历史发起配置恢复审批。需 {@code experiment:edit} 权限。
     *
     * @param experimentId 实验主键
     * @param version 要读取的历史版本号
     * @param restoreMode NEW 新建业务版本，REUSE 复用来源业务版本号
     * @return 恢复申请及其状态
     */
    @PostMapping("/rollback/{experimentId}/{version}")
    @RequirePermission("experiment:edit")
    public ApiResponse<GovernanceRequestView> rollback(
            @PathVariable Long experimentId,
            @PathVariable Integer version,
            @RequestParam(defaultValue = "NEW") String restoreMode) {
        try {
            return ApiResponse.ok(GovernanceRequestView.from(
                    legacyRestoreService.restoreExperiment(
                            experimentId, version, restoreMode,
                            operatorResolver.resolve())));
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 旧版控制台的分流直调入口不再发起生产执行，业务运行入口不受影响。
     *
     * @param experimentCode 用于选择实验的原始编码
     * @param request 分流键、业务输入和可选实验版本
     * @return 指向受控测试入口的诊断
     */
    @PostMapping("/execute/{experimentCode}")
    public ApiResponse<RuleExperimentExecuteResult> execute(@PathVariable String experimentCode,
                                                  @RequestBody(required = false) RuleExperimentExecuteRequest request) {
        return ApiResponse.fail(new IllegalArgumentException("请到规则测试选择分流实验，生产调用须先提交审批"));
    }
}
