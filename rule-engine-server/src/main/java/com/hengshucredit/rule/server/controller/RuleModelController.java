package com.hengshucredit.rule.server.controller;

import com.hengshucredit.rule.model.ApiResponse;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.dto.GovernanceDraftRequest;
import com.hengshucredit.rule.core.engine.ExecutionCapacityException;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelInputField;
import com.hengshucredit.rule.model.entity.RuleModelOutputField;
import com.hengshucredit.rule.model.entity.RuleModelVersion;
import com.hengshucredit.rule.model.entity.ResourceImpactAnalysis;
import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import com.hengshucredit.rule.server.governance.GovernanceRequestView;
import com.hengshucredit.rule.server.governance.GovernedProjectionMutation;
import com.hengshucredit.rule.server.governance.LegacyGovernanceRestoreService;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import com.hengshucredit.rule.server.service.RuleModelService;
import com.hengshucredit.rule.server.service.ResourceImpactAnalysisService;
import com.hengshucredit.rule.server.service.RuleRuntimeCallLogService;
import com.baomidou.mybatisplus.core.metadata.IPage;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import jakarta.annotation.Resource;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/** 管理模型文件、版本和试运行。上传与替换先生成审批草稿，测试时区分当前配置、指定版本和待审草稿。 */
@RestController
@RequestMapping("/api/rule/model")
public class RuleModelController {
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.sftp.EngineSftpFiles sftpFiles;

    @Resource
    private RuleModelService modelService;

    @Resource
    private RuleRuntimeCallLogService runtimeCallLogService;

    @Resource
    private ResourceImpactAnalysisService impactAnalysisService;

    @Resource
    private LegacyGovernanceRestoreService legacyRestoreService;

    @Resource
    private GovernanceApprovalService governanceApprovalService;
    @Resource private com.hengshucredit.rule.server.governance.PythonModelRollouts pythonRollouts;

    @Resource
    private ConsoleOperatorResolver operatorResolver;

    /**
     * 检查模型管理接口能否响应。
     *
     * @return 固定文本 ok，不触发模型加载或推理
     */
    @GetMapping("/health")
    public ApiResponse<String> health() {
        return ApiResponse.ok("ok");
    }

    /**
     * 为模型配置页面查询 ONNX Runtime 的执行提供程序能力。
     *
     * @return 服务端可用的推理环境及执行设备信息
     */
    @GetMapping("/runtimeCapabilities")
    public ApiResponse<Map<String, Object>> runtimeCapabilities() {
        return ApiResponse.ok(modelService.runtimeCapabilities());
    }

    /**
     * 在所选项目或全局范围内检查模型编码冲突。
     *
     * @param modelCode 用户填写的原始模型编码
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param projectId 所属项目主键
     * @param excludeId 编辑时排除的当前模型主键，新增时留空
     * @return 已存在冲突时为 true
     */
    @GetMapping("/checkCode")
    public ApiResponse<Boolean> checkCode(
            @RequestParam String modelCode,
            @RequestParam String scope,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) Long excludeId) {
        boolean exists = modelService.existsModelCodeConflict(modelCode, scope, projectId, excludeId);
        return ApiResponse.ok(exists);
    }

    /**
     * 解析上传的原件和运行配置，校验后创建模型新增草稿。需 {@code model:upload} 权限。
     *
     * @param file 本地上传的模型文件，与 SFTP 路径按需选择
     * @param sftpPath 从引擎 SFTP 读取原件时使用的路径
     * @param projectId 所属项目主键
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param modelCode 用户填写的原始模型编码
     * @param modelName 模型展示名称
     * @param modelType 模型算法类别
     * @param description 模型业务说明
     * @param changeLog 本次模型变更说明
     * @param testParams 用于验证模型的测试输入 JSON
     * @param onnxTaskType ONNX 模型的任务类型
     * @param onnxConfig ONNX 输入输出与运行配置 JSON
     * @param preloadOnStartup 服务启动时是否预加载，默认 0
     * @param executionTimeoutMs 单次执行超时毫秒数，默认 120000
     * @param pythonConfig Python 模型包配置 JSON
     * @return 供继续编辑和送审的申请信息，解析失败时返回原因
     */
    @PostMapping("/upload")
    @com.hengshucredit.rule.server.security.RequirePermission("model:upload")
    public ApiResponse<GovernanceRequestView> upload(
            @RequestParam(value = "file", required = false) MultipartFile file,
            @RequestParam(required = false) String sftpPath,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String scope,
            @RequestParam String modelCode,
            @RequestParam String modelName,
            @RequestParam(required = false) String modelType,
            @RequestParam(required = false) String description,
            @RequestParam(required = false) String changeLog,
            @RequestParam(required = false) String testParams,
            @RequestParam(required = false) String onnxTaskType,
            @RequestParam(required = false) String onnxConfig,
            @RequestParam(defaultValue = "0") Integer preloadOnStartup,
            @RequestParam(defaultValue = "120000") Integer executionTimeoutMs,
            @RequestParam(required = false) String pythonConfig) {
        try {
            RuleModel model = modelService.buildUploadSnapshot(
                    sftpFiles.input(file, sftpPath), projectId, scope, modelCode, modelName,
                    modelType, description, testParams,
                    onnxTaskType, onnxConfig,
                    preloadOnStartup, executionTimeoutMs, pythonConfig);
            return ApiResponse.ok(createModelDraft(model, "CREATE",
                    changeLog == null || changeLog.isBlank()
                            ? "上传并新建模型" : changeLog));
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        } catch (RuntimeException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 按项目、作用域和模型元数据检索可见模型。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param projectId 所属项目主键
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param modelType 模型算法类别
     * @param modelFormat 模型文件格式筛选值
     * @param modelCode 用户填写的原始模型编码
     * @param modelName 模型展示名称
     * @param projectCode 项目编码筛选值
     * @param projectName 项目名称筛选值
     * @return 符合条件的模型分页结果
     */
    @GetMapping("/list")
    public ApiResponse<IPage<RuleModel>> list(
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) String modelType,
            @RequestParam(required = false) String modelFormat,
            @RequestParam(required = false) String modelCode,
            @RequestParam(required = false) String modelName,
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) String projectName) {
        return ApiResponse.ok(modelService.pageList(pageNum, pageSize, projectId, scope,
                modelType, modelFormat, modelCode, modelName, projectCode, projectName));
    }

    /**
     * 打开模型详情并加载输入与输出字段。
     *
     * @param id 模型主键
     * @return 模型信息及字段列表，找不到时返回资源不存在
     */
    @GetMapping("/{id}")
    public ApiResponse<RuleModel> get(@PathVariable Long id) {
        RuleModel model = modelService.getDetail(id);
        return model != null ? ApiResponse.ok(model) : ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "模型不存在");
    }

    /**
     * 旧入口用于修改模型元信息，保留已上传文件。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param model 带主键的模型元信息
     * @return 通过 HTTP 访问时返回 409，方法本身返回更新结果
     */
    @PutMapping
    @GovernedProjectionMutation
    public ApiResponse<Void> update(@RequestBody RuleModel model) {
        try {
            modelService.update(model);
            return ApiResponse.ok();
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 旧入口用于根据引用影响确认结果删除模型。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 模型主键
     * @param impactToken 确认本次变更影响后取得的令牌
     * @return 通过 HTTP 访问时返回 409，方法本身返回删除结果或影响确认失败原因
     */
    @DeleteMapping("/{id}")
    @GovernedProjectionMutation
    public ApiResponse<Void> delete(@PathVariable Long id, @RequestParam String impactToken) {
        try {
            modelService.delete(id, impactToken);
            return ApiResponse.ok();
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 旧入口用于为模型发布执行快照，附带本次变更记录。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 模型主键
     * @param changeLog 本次模型变更说明
     * @return 通过 HTTP 访问时返回 409，方法本身返回模型发布结果
     */
    @PostMapping("/publish/{id}")
    @GovernedProjectionMutation
    public ApiResponse<Void> publish(@PathVariable Long id,
            @RequestParam(required = false) String changeLog) {
        try {
            modelService.publish(id, changeLog, null);
            return ApiResponse.ok();
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 旧入口用于复核影响令牌后下线已发布模型。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 模型主键
     * @param impactToken 确认本次变更影响后取得的令牌
     * @return 通过 HTTP 访问时返回 409，方法本身返回下线结果或阻断原因
     */
    @PostMapping("/unpublish/{id}")
    @GovernedProjectionMutation
    public ApiResponse<Void> unpublish(@PathVariable Long id, @RequestParam String impactToken) {
        try {
            modelService.unpublish(id, impactToken);
            return ApiResponse.ok();
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 删除、下线或替换前分析仍在引用本模型的资源。
     *
     * @param id 模型主键
     * @param action 拟执行的 DELETE、OFFLINE 或 REPLACE 操作
     * @return 包含影响摘要和确认令牌的分析记录
     */
    @PostMapping("/impact/{id}")
    public ApiResponse<ResourceImpactAnalysis> analyzeImpact(@PathVariable Long id,
                                                   @RequestParam String action) {
        try {
            return ApiResponse.ok(impactAnalysisService.analyze("MODEL", id, action, null));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 校验引用影响并解析替换文件，将结果作为模型更新草稿送交治理流程。需 {@code model:replace} 权限。
     *
     * @param id 模型主键
     * @param file 本地上传的模型文件，与 SFTP 路径按需选择
     * @param sftpPath 从引擎 SFTP 读取原件时使用的路径
     * @param impactToken 确认本次变更影响后取得的令牌
     * @param changeLog 本次模型变更说明
     * @param testParams 用于验证模型的测试输入 JSON
     * @param onnxTaskType ONNX 模型的任务类型
     * @param onnxConfig ONNX 输入输出与运行配置 JSON
     * @param pythonConfig Python 模型包配置 JSON
     * @return 替换草稿的申请信息或文件校验错误
     */
    @PostMapping("/replace/{id}")
    @com.hengshucredit.rule.server.security.RequirePermission("model:replace")
    public ApiResponse<GovernanceRequestView> replace(@PathVariable Long id,
                                @RequestParam(value = "file", required = false) MultipartFile file,
                                @RequestParam(required = false) String sftpPath,
                                @RequestParam String impactToken,
                                @RequestParam(required = false) String changeLog,
                                @RequestParam(required = false) String testParams,
                                @RequestParam(required = false) String onnxTaskType,
                                @RequestParam(required = false) String onnxConfig,
                                @RequestParam(required = false) String pythonConfig) {
        try {
            RuleModel model = modelService.buildReplacementSnapshot(
                    id, sftpFiles.input(file, sftpPath), testParams, onnxTaskType,
                    onnxConfig, impactToken, pythonConfig);
            return ApiResponse.ok(createModelDraft(model, "UPDATE",
                    changeLog == null || changeLog.isBlank()
                            ? "替换模型文件" : changeLog));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 列出可查看或对比的模型历史快照。
     *
     * @param modelId 模型主键
     * @return 指定模型的版本记录列表
     */
    @GetMapping("/versions/{modelId}")
    public ApiResponse<List<RuleModelVersion>> listVersions(@PathVariable Long modelId) {
        return ApiResponse.ok(modelService.listVersions(modelId));
    }

    /**
     * 核对审批单所属资源后查询 Python 模型包的发布进度。需 {@code model:view} 权限。
     *
     * @param modelId 模型主键
     * @param requestId 模型草稿的审批单主键
     * @return 该申请对应的运行环境准备及发布状态
     */
    @GetMapping("/rollout/{modelId}/{requestId}")
    @RequirePermission("model:view")
    public ApiResponse<Map<String,Object>> pythonRollout(@PathVariable long modelId, @PathVariable long requestId) {
        var request = governanceApprovalService.detail(requestId).request();
        if (!"MODEL".equals(request.resourceType()) || !Objects.equals(request.resourceId(), modelId))
            throw new IllegalArgumentException("审批单不属于该模型");
        return ApiResponse.ok(pythonRollouts.status(requestId, modelId));
    }

    /**
     * 按模型及历史版本号查询指定快照。
     *
     * @param modelId 模型主键
     * @param version 要读取的历史版本号
     * @return 版本详情，未命中时返回资源不存在
     */
    @GetMapping("/version/{modelId}/{version}")
    public ApiResponse<RuleModelVersion> getVersion(@PathVariable Long modelId, @PathVariable Integer version) {
        RuleModelVersion snapshot = modelService.getVersion(modelId, version);
        return snapshot == null ? ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "Version not found") : ApiResponse.ok(snapshot);
    }

    /**
     * 对比同一模型的两个历史版本。
     *
     * @param modelId 模型主键
     * @param leftVersion 对比基准版本号
     * @param rightVersion 待比较的版本号
     * @return 文件、配置及模型信息的差异
     */
    @GetMapping("/versionCompare/{modelId}")
    public ApiResponse<Map<String, Object>> compareVersions(@PathVariable Long modelId,
            @RequestParam Integer leftVersion,
            @RequestParam Integer rightVersion) {
        try {
            return ApiResponse.ok(modelService.compareVersions(modelId, leftVersion, rightVersion));
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 以历史模型版本发起恢复申请，操作人从当前会话取得。需 {@code model:edit} 权限。
     *
     * @param modelId 模型主键
     * @param version 要读取的历史版本号
     * @param restoreMode NEW 新建业务版本，REUSE 复用来源业务版本号
     * @return 恢复申请信息或版本校验错误
     */
    @PostMapping("/rollback/{modelId}/{version}")
    @RequirePermission("model:edit")
    public ApiResponse<GovernanceRequestView> rollback(@PathVariable Long modelId,
                                             @PathVariable Integer version,
                                             @RequestParam(defaultValue = "NEW") String restoreMode) {
        try {
            return ApiResponse.ok(GovernanceRequestView.from(
                    legacyRestoreService.restoreModel(modelId, version, restoreMode,
                            operatorResolver.resolve())));
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 为设计器加载项目可选择的模型，省去分页步骤。
     *
     * @param projectId 所属项目主键
     * @return 当前项目可使用的模型选项
     */
    @GetMapping("/project/{projectId}/all")
    public ApiResponse<List<RuleModel>> listAllByProject(@PathVariable Long projectId) {
        return ApiResponse.ok(modelService.listByProject(projectId));
    }

    /**
     * 以当前模型配置或指定快照执行测试，只有可编辑草稿的模型需改用草稿测试入口。
     *
     * @param id 模型主键
     * @param requestJson 原始模型测试输入，读取时保留大整数和十进制精度
     * @param version 要测试的模型版本号，省略时按当前配置执行
     * @return 模型输出及执行信息，失败时携带分类和原因
     */
    @PostMapping("/execute/{id}")
    public ApiResponse<Map<String, Object>> execute(@PathVariable Long id, @RequestBody String requestJson,
                                          @RequestParam(required = false) Integer version) {
        RuleModel model = version == null ? modelService.getDetail(id) : new RuleModel();
        if (version == null && model != null && Integer.valueOf(0).equals(model.getStatus())
                && governanceApprovalService.draftResourceIds("MODEL", List.of(id)).contains(id)) {
            throw new IllegalArgumentException("请选择要测试的模型草稿");
        }
        if (version != null) model.setId(id);
        Map<String, Object> target = version == null ? Map.of() : Map.of("modelId", id.toString(), "version", version);
        return executeTest(model, target, requestJson, params -> version == null
                ? modelService.executeManagementTest(id, params) : modelService.executeVersion(id, version, params));
    }

    /**
     * 查询当前操作人可测试的草稿内容，供组装测试输入和核对摘要。需 {@code model:edit} 权限。
     *
     * @param id 模型主键
     * @param requestId 模型草稿的审批单主键
     * @return 草稿测试上下文及配置摘要
     */
    @GetMapping("/draft/{id}/{requestId}/test-context")
    @RequirePermission("model:edit")
    public ApiResponse<Map<String, Object>> draftTestContext(@PathVariable Long id, @PathVariable Long requestId) {
        return ApiResponse.ok(modelService.draftTestContext(id, requestId, operatorResolver.resolve()));
    }

    /**
     * 核对草稿审批单和配置摘要后执行本次试算。需 {@code model:edit} 权限。
     *
     * @param id 模型主键
     * @param requestId 模型草稿的审批单主键
     * @param configurationDigest 上次获取草稿测试上下文时的配置摘要
     * @param requestJson 原始模型测试输入，读取时保留大整数和十进制精度
     * @return 当前草稿的执行结果或失败原因
     */
    @PostMapping("/draft/{id}/{requestId}/execute")
    @RequirePermission("model:edit")
    public ApiResponse<Map<String, Object>> executeDraft(@PathVariable Long id, @PathVariable Long requestId,
            @RequestParam String configurationDigest, @RequestBody String requestJson) {
        RuleModel model = new RuleModel();
        model.setId(id);
        Map<String, Object> target = Map.of("modelId", id.toString(), "draftId", requestId.toString(),
                "configurationDigest", configurationDigest);
        return executeTest(model, target, requestJson, params ->
                modelService.executeDraft(id, requestId, operatorResolver.resolve(), configurationDigest, params));
    }

    /**
     * 统一解析模型测试参数并执行指定目标，记录调用结果和耗时。权限异常继续交给鉴权链处理。
     *
     * @param model 用于测试归属及日志补充的模型
     * @param target 版本或草稿定位信息，测试当前模型时传空映射
     * @param requestJson 保留数字精度的请求原文
     * @param execute 接收已解析参数并调用对应版本或草稿的执行函数
     * @return 推理结果或参数、限流和模型执行错误
     */
    private ApiResponse<Map<String, Object>> executeTest(RuleModel model, Map<String, Object> target,
            String requestJson, Function<Map<String, Object>, Map<String, Object>> execute) {
        long start = System.currentTimeMillis();
        Map<String, Object> logRequest = new LinkedHashMap<>(target);
        try {
            var params = new com.hengshucredit.rule.server.service.RuleTestExpectationService().readJsonObject(requestJson, "模型测试参数");
            if (target.isEmpty()) logRequest = params;
            else logRequest.put("params", params);
            Map<String, Object> result = execute.apply(params);
            if (!target.isEmpty()) {
                model.setModelCode((String) result.get("modelCode"));
                model.setModelName((String) result.get("modelName"));
                model.setModelFormat((String) result.get("modelFormat"));
                model.setProjectCode((String) result.get("projectCode"));
                if (result.get("projectId") != null) model.setProjectId(Long.valueOf(String.valueOf(result.get("projectId"))));
            }
            if (!modelExecutionSucceeded(result)) {
                String error = modelExecutionError(result);
                logModelExecute(model, logRequest, result,
                        error, System.currentTimeMillis() - start);
                com.hengshucredit.rule.model.PlatformCode code = "THROTTLED".equals(result.get("executionStatus"))
                        ? com.hengshucredit.rule.model.PlatformCode.CAPACITY_EXCEEDED
                        : com.hengshucredit.rule.model.PlatformCode.MODEL_EXECUTION_ERROR;
                return ApiResponse.fail(code, error);
            }
            logModelExecute(model, logRequest, result, null, System.currentTimeMillis() - start);
            return ApiResponse.ok(result);
        } catch (IllegalArgumentException e) {
            logModelExecute(model, logRequest, null, e.getMessage(), System.currentTimeMillis() - start);
            return ApiResponse.fail(e);
        } catch (ConsoleAccessDeniedException denied) {
            throw denied;
        } catch (com.hengshucredit.rule.model.PlatformException failure) {
            logModelExecute(model, logRequest, null, failure.getDetail(), System.currentTimeMillis() - start);
            return ApiResponse.fail(failure);
        } catch (RuntimeException e) {
            ExecutionCapacityException capacity = ExecutionCapacityException.find(e);
            if (capacity != null) {
                logModelExecute(model, logRequest, null,
                        capacity.getMessage(), System.currentTimeMillis() - start);
                return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.CAPACITY_EXCEEDED, capacity.getMessage());
            }
            String msg = e.getMessage();
            if (msg == null || msg.isEmpty()) msg = e.toString();
            logModelExecute(model, logRequest, null, "模型执行失败: " + msg, System.currentTimeMillis() - start);
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.MODEL_EXECUTION_ERROR, msg);
        }
    }

    /**
     * 兼容模型运行时的布尔和数值成功标志。
     *
     * @param result 运行时返回的结果映射
     * @return 标志为 true 或数值转整数后为 1 时返回 true
     */
    private boolean modelExecutionSucceeded(Map<String, Object> result) {
        Object value = result == null ? null : result.get("success");
        return Boolean.TRUE.equals(value)
                || value instanceof Number && ((Number) value).intValue() == 1;
    }

    /**
     * 从模型失败响应按 error、message 顺序提取提示。
     *
     * @param result 运行结果，允许为空
     * @return 执行失败的说明，缺少字段时采用默认提示
     */
    private String modelExecutionError(Map<String, Object> result) {
        if (result == null) return "模型执行返回为空";
        Object value = result.get("error");
        if (value == null) value = result.get("message");
        return value == null ? "模型执行失败" : String.valueOf(value);
    }

    /**
     * 为指定历史版本加载独立测试配置。
     *
     * @param id 模型主键
     * @param version 要读取的历史版本号
     * @return 可用于试算的字段和样本信息，版本无效时返回原因
     */
    @GetMapping("/version/{id}/{version}/test-context")
    public ApiResponse<Map<String, Object>> versionTestContext(@PathVariable Long id, @PathVariable Integer version) {
        try { return ApiResponse.ok(modelService.versionTestContext(id, version)); }
        catch (IllegalArgumentException error) { return ApiResponse.fail(error); }
    }

    /**
     * 将指定版本的测试样本调整写入当前可编辑草稿，没有工作区时新建申请。需 {@code model:edit} 权限。
     *
     * @param id 模型主键
     * @param version 要读取的历史版本号
     * @param body 包含 testParams 字符串的测试配置
     * @return 保存后的草稿申请
     */
    @PostMapping("/version/{id}/{version}/testParams")
    @RequirePermission("model:edit")
    @org.springframework.transaction.annotation.Transactional
    public ApiResponse<GovernanceRequestView> saveVersionTestParams(@PathVariable Long id, @PathVariable Integer version,
                                                         @RequestBody Map<String, String> body) {
        RuleModel draft = modelService.prepareVersionSampleDraft(id, version, body.get("testParams"));
        String actor = operatorResolver.resolve();
        GovernanceRequestView workspace = governanceApprovalService.editableWorkspace("MODEL",id,actor);
        String summary = "修改模型 v" + version + " 的测试参数";
        if (workspace == null) return ApiResponse.ok(createModelDraft(draft, "UPDATE", summary));
        return saveWorkspaceSample(workspace, body.get("testParams"), actor, summary);
    }

    /**
     * 核对工作区仍是指定草稿后更新测试参数，避免覆盖已变化的草稿。需 {@code model:edit} 权限。
     *
     * @param id 模型主键
     * @param requestId 模型草稿的审批单主键
     * @param body 携带读取时的 expectedSnapshotDigest 和新的 testParams 文本
     * @return 更新后的草稿申请
     */
    @PostMapping("/draft/{id}/{requestId}/testParams")
    @RequirePermission("model:edit")
    @org.springframework.transaction.annotation.Transactional
    public ApiResponse<GovernanceRequestView> saveDraftTestParams(@PathVariable Long id, @PathVariable Long requestId,
            @RequestBody Map<String, String> body) {
        String actor = operatorResolver.resolve();
        GovernanceRequestView workspace = governanceApprovalService.editableModelDraft(id, requestId, actor);
        if (workspace.snapshotDigest() == null || !Objects.equals(workspace.snapshotDigest(), body.get("expectedSnapshotDigest"))) {
            throw new IllegalArgumentException("模型草稿已变更，请重新载入后保存测试参数");
        }
        String params = body.get("testParams");
        modelService.validateSavedTestParams(params);
        return saveWorkspaceSample(workspace, params, actor, "修改模型草稿的测试参数");
    }

    /**
     * 仅替换工作区模型配置中的测试样本，连同原快照摘要保存草稿。
     *
     * @param workspace 已读取的可编辑治理草稿
     * @param params 新测试样本 JSON
     * @param actor 当前操作人标识
     * @param summary 本次样本变更说明
     * @return 最新的模型审批申请视图
     */
    private ApiResponse<GovernanceRequestView> saveWorkspaceSample(GovernanceRequestView workspace,
            String params, String actor, String summary) {
        var snapshot = JSON.parseObject(workspace.draftSnapshotJson());
        String raw = snapshot.getString("modelConfig");
        var config = raw == null || raw.isBlank() ? new com.alibaba.fastjson.JSONObject() : JSON.parseObject(raw);
        modelService.storeTestSample(JSON.toJavaObject(snapshot,RuleModel.class),config,params);
        snapshot.put("modelConfig",com.hengshucredit.rule.server.model.ModelFileFormat.PYTHON.equals(snapshot.getString("modelFormat"))
                ? com.hengshucredit.rule.server.artifact.CanonicalJson.write(config) : config.toJSONString());
        var change = new GovernanceDraftRequest();
        change.setSnapshotJson(snapshot.toJSONString());
        change.setExpectedSnapshotDigest(workspace.snapshotDigest());
        change.setChangeSummary(summary);
        return ApiResponse.ok(GovernanceRequestView.from(governanceApprovalService.saveDraft(workspace.id(),change,actor)));
    }

    /**
     * 旧入口用于更新模型测试参数 JSON。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 模型主键
     * @param body 包含 testParams 字符串的测试配置
     * @return 通过 HTTP 访问时返回 409，方法本身返回测试参数保存结果
     */
    @PostMapping("/testParams/{id}")
    @GovernedProjectionMutation
    public ApiResponse<Void> saveTestParams(@PathVariable Long id, @RequestBody Map<String, String> body) {
        try {
            modelService.saveTestParams(id, body.get("testParams"));
            return ApiResponse.ok();
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 读取模型已保存的测试参数，供试算页面回显。
     *
     * @param id 模型主键
     * @return 模型关联的测试参数 JSON 文本
     */
    @GetMapping("/testParams/{id}")
    public ApiResponse<String> getTestParams(@PathVariable Long id) {
        String params = modelService.getTestParams(id);
        return ApiResponse.ok(params);
    }

    /**
     * 旧入口用于调整输入特征的来源映射，引用按类型及主键定位。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 输入字段配置主键
     * @param field 新的输入映射与预处理配置
     * @return 通过 HTTP 访问时返回 409，方法本身返回字段更新结果
     */
    @PutMapping("/inputField/{id}")
    @GovernedProjectionMutation
    public ApiResponse<Void> updateInputField(@PathVariable Long id, @RequestBody RuleModelInputField field) {
        try {
            modelService.updateInputField(id, field);
            return ApiResponse.ok();
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 旧入口用于校验模型输出转换并更新目标字段映射。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 输出字段配置主键
     * @param field 输出目标和转换表达式
     * @return 通过 HTTP 访问时返回 409，方法本身返回字段更新结果或转换校验错误
     */
    @PutMapping("/outputField/{id}")
    @GovernedProjectionMutation
    public ApiResponse<Void> updateOutputField(@PathVariable Long id, @RequestBody RuleModelOutputField field) {
        try {
            modelService.updateOutputField(id, field);
            return ApiResponse.ok();
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 将项目模型转为全局模型的操作保存为治理草稿。需 {@code model:edit} 权限。
     *
     * @param id 模型主键
     * @param body 含用户填写的全局模型编码 modelCode 的请求对象
     * @return 转换申请或模型不存在等错误
     */
    @PostMapping("/toGlobal/{id:\\d+}")
    @RequirePermission("model:edit")
    public ApiResponse<GovernanceRequestView> toGlobal(
            @PathVariable Long id,
            @RequestBody Map<String, String> body) {
        try {
            RuleModel model = modelService.getDetail(id);
            if (model == null) {
                return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "模型不存在");
            }
            model.setModelCode(body.get("modelCode"));
            model.setScope("GLOBAL");
            model.setProjectId(0L);
            model.setProjectCode(null);
            model.setProjectName(null);
            return ApiResponse.ok(createModelDraft(
                    model, "UPDATE", "将模型转为全局资源"));
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 将模型归属、执行设备、结果及耗时写入运行时调用日志。
     *
     * @param model 模型标识和所属项目信息
     * @param params 原始业务输入或附带测试来源的参数
     * @param result 运行时返回的推理信息，异常时可为空
     * @param errorMessage 本次失败原因，成功时为空
     * @param costTimeMs 本次测试的毫秒耗时
     */
    private void logModelExecute(RuleModel model, Map<String, Object> params, Map<String, Object> result,
                                 String errorMessage, long costTimeMs) {
        if (runtimeCallLogService == null) {
            return;
        }
        RuleRuntimeCallLog log = new RuleRuntimeCallLog();
        log.setModuleType("MODEL");
        log.setActionType("EXECUTE");
        if (model != null) {
            log.setProjectId(model.getProjectId());
            log.setProjectCode(model.getProjectCode());
            log.setTargetRefId(model.getId());
            log.setTargetCode(model.getModelCode());
            log.setTargetName(model.getModelName());
            Object version = result == null ? null : result.get("version");
            log.setModelVersion(version == null ? model.getCurrentVersion()
                    : Integer.valueOf(String.valueOf(version)));
            log.setModelDigest(result == null ? null : stringValue(result.get("modelDigest")));
            log.setModelFormat(result != null && result.get("modelFormat") != null ? stringValue(result.get("modelFormat")) : model.getModelFormat());
            if (result != null) {
                log.setModelExecutionDigest(stringValue(result.get("executionDigest")));
                log.setModelEnvDigest(stringValue(result.get("envDigest")));
            }
            log.setConfigurationDigest(result == null ? null : stringValue(result.get("configurationDigest")));
            log.setConfiguredProvider(result == null ? null : stringValue(result.get("configuredProvider")));
            log.setEffectiveProvider(result == null ? null : stringValue(result.get("effectiveProvider")));
            log.setExecutionStatus(result == null ? null : stringValue(result.get("executionStatus")));
        }
        log.setSuccess(errorMessage == null ? 1 : 0);
        boolean privateBody = com.hengshucredit.rule.server.model.ModelFileFormat.PYTHON.equals(log.getModelFormat())
                || errorMessage != null && log.getModelFormat() == null && (params.containsKey("draftId") || params.containsKey("version"));
        log.setRequestBody(runtimeCallLogService.toJson(privateBody ? Map.of("fieldCount",params.size()) : params));
        log.setResponseBody(runtimeCallLogService.toJson(privateBody
                ? Map.of("outputCount",result != null && result.get("outputs") instanceof Map<?,?> outputs ? outputs.size() : 0) : result));
        log.setErrorMessage(errorMessage);
        log.setCostTimeMs(costTimeMs);
        runtimeCallLogService.safeSave(log);
    }

    /**
     * 将可选的模型执行元数据转换为日志文本。
     *
     * @param value 待保留的执行属性
     * @return 对象的字符串值，null 保持为空
     */
    private String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 基于解析后的模型快照构建治理申请，按当前操作人保存。
     *
     * @param model 待审批的模型完整配置
     * @param action 新建或更新操作编码
     * @param changeSummary 审核人可见的变更说明
     * @return 写入后的模型草稿视图
     */
    private GovernanceRequestView createModelDraft(
            RuleModel model, String action, String changeSummary) {
        GovernanceDraftRequest request = new GovernanceDraftRequest();
        request.setResourceType("MODEL");
        request.setResourceId("CREATE".equals(action)
                ? null : model.getId());
        request.setProjectId(model.getProjectId());
        request.setAction(action);
        request.setSnapshotJson(com.hengshucredit.rule.server.model.ModelFileFormat.PYTHON.equals(model.getModelFormat())
                ? com.hengshucredit.rule.server.artifact.CanonicalJson.write(model) : JSON.toJSONString(model));
        request.setChangeSummary(changeSummary);
        return GovernanceRequestView.from(
                governanceApprovalService.createDraft(
                        request, operatorResolver.resolve()));
    }
    @jakarta.annotation.Resource
    private org.springframework.jdbc.core.JdbcTemplate testCaseJdbc;

    /**
     * 确认模型可见后按主键顺序列出测试用例。需 {@code model:view} 权限。
     *
     * @param id 模型主键
     * @return 用例标识、名称、输入与预期内容，主键按字符串传递
     */
    @GetMapping("/{id}/test-cases")
    @com.hengshucredit.rule.server.security.RequirePermission("model:view")
    public ApiResponse<java.util.List<Map<String,Object>>> testCases(@PathVariable Long id) {
        if (modelService.getDetail(id) == null) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "测试资源不存在");
        return ApiResponse.ok(testCaseJdbc.queryForList("SELECT CAST(id AS CHAR) AS id, case_code AS code, case_name AS name, params_json AS paramsJson, expected_json AS expectedJson FROM rule_model_test_case WHERE model_id=? ORDER BY id", id));
    }
}
