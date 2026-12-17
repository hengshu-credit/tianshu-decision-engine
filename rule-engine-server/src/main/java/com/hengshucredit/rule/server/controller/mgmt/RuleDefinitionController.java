package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.core.compiler.CompileResult;
import com.hengshucredit.rule.model.dto.RuleQueryDTO;
import com.hengshucredit.rule.model.dto.RuleDraftSaveRequest;
import com.hengshucredit.rule.model.dto.RuleDraftSaveResponse;
import com.hengshucredit.rule.model.dto.RuleDraftSourceRequest;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleLifecycleActionRequest;
import com.hengshucredit.rule.model.dto.RulePreflightReport;
import com.hengshucredit.rule.model.dto.RuleRevisionRepairRequest;
import com.hengshucredit.rule.model.dto.RuleValidationIssue;
import com.hengshucredit.rule.model.entity.*;
import com.hengshucredit.rule.server.common.RuleGovernanceException;
import com.hengshucredit.rule.server.governance.GovernedProjectionMutation;
import com.hengshucredit.rule.server.service.RuleCompileService;
import com.hengshucredit.rule.server.service.ModelFileStore;
import com.hengshucredit.rule.server.service.RuleCallCycleService;
import com.hengshucredit.rule.server.service.RuleDefinitionService;
import com.hengshucredit.rule.server.service.RuleDraftService;
import com.hengshucredit.rule.server.service.RuleExecuteService;
import com.hengshucredit.rule.server.service.RuleLifecycleService;
import com.hengshucredit.rule.server.service.RuleGovernanceSubmissionService;
import com.hengshucredit.rule.server.service.RuleArtifactMigrationService;
import com.hengshucredit.rule.server.service.RuleReferenceIntegrityService;
import com.hengshucredit.rule.server.service.RuleRevisionRepairService;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.baomidou.mybatisplus.core.metadata.IPage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import jakarta.annotation.Resource;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 管理规则定义、工作区和历史修订。测试、预检、审批、发布分别核对具体来源，读取历史内容使用不可变快照主键。 */
@RestController
@RequestMapping("/api/rule/definition")
public class RuleDefinitionController {

    @Resource
    private RuleDefinitionService definitionService;

    @Resource
    private RuleDraftService ruleDraftService;

    @Resource
    private RuleCompileService compileService;

    @Resource
    private RuleExecuteService executeService;

    @Resource
    private RuleCallCycleService ruleCallCycleService;

    @Resource
    private RuleReferenceIntegrityService referenceIntegrityService;

    @Resource
    private RuleLifecycleService lifecycleService;

    @Resource
    private RuleArtifactMigrationService artifactMigrationService;

    @Resource
    private RuleRevisionRepairService revisionRepairService;

    @Resource
    private com.hengshucredit.rule.server.artifact.RuleRevisionFieldViewService revisionFieldViewService;
    @Resource
    private com.hengshucredit.rule.server.service.RuleReferenceCatalogService referenceCatalogService;

    /**
     * 读取指定设计来源的展示目录，区分本地与制品内的引用主键。需 {@code rule:view} 权限。
     *
     * @param definitionId 规则定义主键
     * @param sourceType 工作区、修订或发布快照等来源类型
     * @param sourceId 与所选来源对应的主键
     * @return 可见引用、执行身份及是否可本地编辑的说明
     */
    @GetMapping("/{definitionId}/reference-catalog")
    @RequirePermission("rule:view")
    public ApiResponse<com.hengshucredit.rule.model.dto.RuleReferenceCatalog> referenceCatalog(
            @PathVariable Long definitionId, @RequestParam String sourceType, @RequestParam String sourceId) {
        return ApiResponse.ok(referenceCatalogService.getCatalog(definitionId, sourceType, sourceId));
    }

    @Autowired(required = false)
    private RuleGovernanceSubmissionService
            governanceSubmissionService;

    /**
     * 按归属项目、规则状态、时间和模型类型检索规则。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param projectId 所属项目主键
     * @param projectName 项目名称筛选值
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param status 要筛选的状态
     * @param modelType 决策模型类型
     * @param ruleCode 规则编码筛选值
     * @param ruleName 规则名称筛选值
     * @param projectCode 项目编码筛选值
     * @param publishedVersion 已发布业务版本号筛选值
     * @param createBeginTime 创建日期下限
     * @param createEndTime 创建日期上限
     * @param updateBeginTime 更新日期下限
     * @param updateEndTime 更新日期上限
     * @param keyword 用于匹配资源编码或名称的关键词
     * @return 当前可见的规则分页结果
     */
    @GetMapping("/list")
    public ApiResponse<IPage<RuleDefinition>> list(
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String projectName,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String modelType,
            @RequestParam(required = false) String ruleCode,
            @RequestParam(required = false) String ruleName,
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) String publishedVersion,
            @RequestParam(required = false) String createBeginTime,
            @RequestParam(required = false) String createEndTime,
            @RequestParam(required = false) String updateBeginTime,
            @RequestParam(required = false) String updateEndTime,
            @RequestParam(required = false) String keyword) {
        RuleQueryDTO query = new RuleQueryDTO();
        query.setPageNum(pageNum);
        query.setPageSize(pageSize);
        query.setProjectId(projectId);
        query.setModelType(modelType);
        query.setKeyword(keyword);
        query.setProjectName(projectName);
        query.setScope(scope);
        query.setStatus(status);
        query.setRuleCode(ruleCode);
        query.setRuleName(ruleName);
        query.setProjectCode(projectCode);
        query.setPublishedVersion(publishedVersion);
        query.setCreateBeginTime(createBeginTime);
        query.setCreateEndTime(createEndTime);
        query.setUpdateBeginTime(updateBeginTime);
        query.setUpdateEndTime(updateEndTime);
        return ApiResponse.ok(definitionService.pageList(query));
    }

    /**
     * 限定全局作用域检索可复用规则。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param modelType 决策模型类型
     * @param ruleCode 规则编码筛选值
     * @param ruleName 规则名称筛选值
     * @param createBeginTime 创建日期下限
     * @param createEndTime 创建日期上限
     * @param updateBeginTime 更新日期下限
     * @param updateEndTime 更新日期上限
     * @param keyword 用于匹配资源编码或名称的关键词
     * @return 满足名称、编码或时间条件的全局规则页
     */
    @GetMapping("/global-list")
    public ApiResponse<IPage<RuleDefinition>> globalList(
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
            @RequestParam(required = false) String modelType,
            @RequestParam(required = false) String ruleCode,
            @RequestParam(required = false) String ruleName,
            @RequestParam(required = false) String createBeginTime,
            @RequestParam(required = false) String createEndTime,
            @RequestParam(required = false) String updateBeginTime,
            @RequestParam(required = false) String updateEndTime,
            @RequestParam(required = false) String keyword) {
        RuleQueryDTO query = new RuleQueryDTO();
        query.setPageNum(pageNum);
        query.setPageSize(pageSize);
        query.setProjectId(0L);
        query.setModelType(modelType);
        query.setKeyword(keyword);
        query.setScope("GLOBAL");
        query.setRuleCode(ruleCode);
        query.setRuleName(ruleName);
        query.setCreateBeginTime(createBeginTime);
        query.setCreateEndTime(createEndTime);
        query.setUpdateBeginTime(updateBeginTime);
        query.setUpdateEndTime(updateEndTime);
        return ApiResponse.ok(definitionService.pageList(query));
    }

    /**
     * 查询项目自有规则及显式关联的全局规则，按需加载字段。
     *
     * @param projectId 所属项目主键
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param modelType 决策模型类型
     * @param ruleCode 规则编码筛选值
     * @param ruleName 规则名称筛选值
     * @param status 要筛选的状态
     * @param publishedVersion 已发布业务版本号筛选值
     * @param includeFields 是否附带规则输入与输出定义
     * @param createBeginTime 创建日期下限
     * @param createEndTime 创建日期上限
     * @param updateBeginTime 更新日期下限
     * @param updateEndTime 更新日期上限
     * @param keyword 用于匹配资源编码或名称的关键词
     * @return 含项目关联信息的可用规则页
     */
    @GetMapping("/project-list/{projectId}")
    public ApiResponse<IPage<RuleDefinition>> projectList(
            @PathVariable Long projectId,
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) String modelType,
            @RequestParam(required = false) String ruleCode,
            @RequestParam(required = false) String ruleName,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String publishedVersion,
            @RequestParam(defaultValue = "true") boolean includeFields,
            @RequestParam(required = false) String createBeginTime,
            @RequestParam(required = false) String createEndTime,
            @RequestParam(required = false) String updateBeginTime,
            @RequestParam(required = false) String updateEndTime,
            @RequestParam(required = false) String keyword) {
        RuleQueryDTO query = new RuleQueryDTO();
        query.setPageNum(pageNum);
        query.setPageSize(pageSize);
        query.setScope(scope);
        query.setModelType(modelType);
        query.setRuleCode(ruleCode);
        query.setRuleName(ruleName);
        query.setStatus(status);
        query.setPublishedVersion(publishedVersion);
        query.setCreateBeginTime(createBeginTime);
        query.setCreateEndTime(createEndTime);
        query.setUpdateBeginTime(updateBeginTime);
        query.setUpdateEndTime(updateEndTime);
        query.setKeyword(keyword);
        return ApiResponse.ok(definitionService.pageListForProject(projectId, query, includeFields));
    }

    /**
     * 读取单条规则的基础定义，完整字段另由详情入口加载。
     *
     * @param id 规则定义主键
     * @return 对应主键的规则定义
     */
    @GetMapping("/{id}")
    public ApiResponse<RuleDefinition> get(@PathVariable Long id) {
        return ApiResponse.ok(definitionService.getById(id));
    }

    /**
     * 新建规则并初始化关联的设计内容。
     *
     * @param definition 规则基本信息、所属项目及设计器类型
     * @return 已带主键的规则定义
     */
    @PostMapping
    public ApiResponse<RuleDefinition> create(@RequestBody RuleDefinition definition) {
        return ApiResponse.ok(definitionService.createWithContent(definition));
    }

    /**
     * 更新规则基础资料并同步所属项目信息。
     *
     * @param definition 规则基本信息、所属项目及设计器类型
     * @return 修改完成的空响应
     */
    @PutMapping
    public ApiResponse<Void> update(@RequestBody RuleDefinition definition) {
        definitionService.updateWithProjectInfo(definition);
        return ApiResponse.ok();
    }

    /**
     * 旧入口用于删除规则及设计内容，实际删除申请由统一治理流程处理。直接 HTTP 写入由治理拦截器拒绝，须通过审批流程变更。
     *
     * @param id 规则定义主键
     * @return 通过 HTTP 访问时返回 409，方法本身返回删除结果
     */
    @DeleteMapping("/{id}")
    @GovernedProjectionMutation
    public ApiResponse<Void> delete(@PathVariable Long id) {
        definitionService.deleteWithContent(id);
        return ApiResponse.ok();
    }

    /**
     * 打开规则工作区读取设计内容和最近编译状态。
     *
     * @param definitionId 规则定义主键
     * @return 指定规则的工作区配置
     */
    @GetMapping("/content/{definitionId}")
    public ApiResponse<RuleDefinitionContent> getContent(@PathVariable Long definitionId) {
        return ApiResponse.ok(definitionService.getContent(definitionId));
    }

    /**
     * 校验保存契约、解包画布文本后保存规则草稿。
     *
     * @param request 带定义主键、模型文本和草稿并发信息的保存请求
     * @return 保存后的修订、锁版本和编译问题
     */
    @PostMapping("/save")
    public ApiResponse<RuleDraftSaveResponse> saveContent(
            @RequestBody(required = false)
            RuleDraftSaveRequest request) {
        requireSaveRequest(request, null);
        request.setModelJson(normalizeModelJson(request.getModelJson()));
        return ApiResponse.ok(ruleDraftService.save(request));
    }

    /**
     * 编译已保存的规则定义，调用方应检查编译结论。
     *
     * @param definitionId 规则定义主键
     * @return 生成脚本与编译诊断
     */
    @PostMapping("/compile/{definitionId}")
    public ApiResponse<CompileResult> compile(@PathVariable Long definitionId) {
        return ApiResponse.ok(compileService.compile(definitionId));
    }

    /**
     * 在当前规则调用关系中检查环路，缺省模型时读取已保存内容。
     *
     * @param definitionId 规则定义主键
     * @param modelJson 前端提交的规则模型 JSON 文本
     * @return valid 标记和可选的环路说明，找不到内容时返回错误
     */
    @PostMapping("/validateCallCycle/{definitionId}")
    public ApiResponse<Map<String, Object>> validateCallCycle(@PathVariable Long definitionId,
                                                    @RequestBody(required = false) String modelJson) {
        String jsonToCheck = normalizeModelJson(modelJson);
        if (jsonToCheck == null || jsonToCheck.isEmpty()) {
            RuleDefinitionContent content = definitionService.getContent(definitionId);
            if (content == null || content.getModelJson() == null) {
                return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "规则内容不存在");
            }
            jsonToCheck = content.getModelJson();
        }
        String error = ruleCallCycleService.validateNoCycle(definitionId, jsonToCheck);
        Map<String, Object> result = new HashMap<>();
        result.put("valid", error == null);
        if (error != null) {
            result.put("message", error);
        }
        return ApiResponse.ok(result);
    }

    /**
     * 按显式来源执行规则测试。未选来源时优先预览提交的画布，否则执行当前规则。
     *
     * @param body 含 definitionId、params、执行项目、来源及可选画布的对象
     * @return 规则业务结果、运行状态和可选的追踪信息
     */
    @PostMapping("/execute")
    public ApiResponse<RuleResult> execute(@RequestBody Map<String, Object> body) {
        Long definitionId = Long.valueOf(body.get("definitionId").toString());
        @SuppressWarnings("unchecked")
        Map<String, Object> params = body.get("params") != null
                ? (Map<String, Object>) body.get("params")
                : Collections.emptyMap();
        String modelJson = body.get("modelJson") == null ? null
                : normalizeModelJson(body.get("modelJson").toString());
        Long executionProjectId = optionalPositiveLong(body.get("projectId"));
        com.hengshucredit.rule.model.dto.RuleTestExecutionSource source =
                com.hengshucredit.rule.model.dto.RuleTestExecutionSource.from(body.get("executionSource"));
        if (source == null && modelJson != null && !modelJson.isBlank()) {
            source = new com.hengshucredit.rule.model.dto.RuleTestExecutionSource();
            source.setSourceType("PREVIEW");
            source.setBaseSourceType("WORKSPACE");
            source.setBaseSourceId(definitionId.toString());
        }
        if (source != null) source.validate(modelJson);
        String modelType = body.get("modelType") == null ? null : body.get("modelType").toString();
        var selected = source;
        return ModelFileStore.localOnly(() -> {
            var target = selected == null ? null : executeService.resolveTestTarget(
                    definitionId, selected, modelJson, modelType, executionProjectId);
            return ApiResponse.ok(executeService.consoleOffline(definitionId, params, executionProjectId, target));
        });
    }

    /**
     * 解析测试请求中可省略的项目主键，拒绝非正整数。
     *
     * @param value 请求中的原始项目标识
     * @return 正整数主键，未传或空白时为 null
     */
    private Long optionalPositiveLong(Object value) {
        if (value == null || value.toString().isBlank()) return null;
        Long result = Long.valueOf(value.toString());
        if (result <= 0) {
            throw new IllegalArgumentException("项目 ID 必须为正整数");
        }
        return result;
    }

    /**
     * 发布当前已获批准的修订，并将变更说明写入生命周期操作。
     *
     * @param definitionId 规则定义主键
     * @param body 可选的 changeLog 变更说明
     * @return 实际发布的规则修订
     */
    @PostMapping("/publish/{definitionId}")
    public ApiResponse<RuleRevision> publish(
            @PathVariable Long definitionId,
            @RequestBody(required = false) Map<String, Object> body) {
        RuleLifecycleActionRequest request =
                new RuleLifecycleActionRequest();
        Object changeLog = body == null ? null : body.get("changeLog");
        request.setComment(changeLog == null
                ? null : changeLog.toString());
        return ApiResponse.ok(lifecycleService.publishApproved(
                definitionId, request));
    }

    /**
     * 将该规则当前发布的修订下线。
     *
     * @param definitionId 规则定义主键
     * @return 下线后的修订状态
     */
    @PostMapping("/unpublish/{definitionId}")
    public ApiResponse<RuleRevision> unpublish(
            @PathVariable Long definitionId) {
        return ApiResponse.ok(lifecycleService.offlinePublished(
                definitionId, new RuleLifecycleActionRequest()));
    }

    /**
     * 从可选的基准修订创建独立规则草稿。
     *
     * @param definitionId 规则定义主键
     * @param body 可选的 baseRevisionId 基准修订主键
     * @return 新建的可编辑修订
     */
    @PostMapping("/{definitionId}/revisions/draft")
    public ApiResponse<RuleRevision> createDraft(
            @PathVariable Long definitionId,
            @RequestBody(required = false) Map<String, Long> body) {
        Long baseRevisionId =
                body == null ? null : body.get("baseRevisionId");
        return ApiResponse.ok(lifecycleService.createDraft(
                definitionId, baseRevisionId));
    }

    /**
     * 按指定来源复制历史内容到新草稿。
     *
     * @param definitionId 规则定义主键
     * @param request 要复制的修订或版本快照的类型和主键
     * @return 新修订及编译诊断
     */
    @PostMapping("/{definitionId}/revisions/draft/from-source")
    public ApiResponse<RuleDraftSaveResponse> createDraftFromSource(
            @PathVariable Long definitionId,
            @RequestBody(required = false) RuleDraftSourceRequest request) {
        return ApiResponse.ok(lifecycleService.createDraftFromSource(
                definitionId, request));
    }

    /**
     * 暂存页面当前模型副本，同时记录编辑来源。
     *
     * @param definitionId 规则定义主键
     * @param request 编辑来源、当前画布和可选接口配置
     * @return 暂存草稿与后续保存需要的锁版本
     */
    @PostMapping("/{definitionId}/revisions/temporary-draft")
    public ApiResponse<RuleDraftSaveResponse> saveTemporaryDraft(
            @PathVariable Long definitionId, @RequestBody RuleDraftSourceRequest request) {
        return ApiResponse.ok(definitionService.saveTemporaryDraft(definitionId, request));
    }

    /**
     * 生成修订修复预览，供核对来源和即将修复的内容。
     *
     * @param definitionId 规则定义主键
     * @return 可用于确认修复的来源主键与预览摘要
     */
    @GetMapping("/{definitionId}/revisions/repair-preview")
    public ApiResponse<RuleRevisionRepairService.RepairPreview>
    repairPreview(@PathVariable Long definitionId) {
        return ApiResponse.ok(revisionRepairService.preview(definitionId));
    }

    /**
     * 按预览摘要和来源修订确认执行修复，拒绝已变化的基线。
     *
     * @param definitionId 规则定义主键
     * @param request 上次修复预览返回的来源主键和摘要
     * @return 修复生成的规则修订
     */
    @PostMapping("/{definitionId}/revisions/repair")
    public ApiResponse<RuleRevision> repairRevision(
            @PathVariable Long definitionId,
            @RequestBody(required = false)
            RuleRevisionRepairRequest request) {
        try {
            return ApiResponse.ok(revisionRepairService.repair(
                    definitionId, request));
        } catch (RuleGovernanceException error) {
            throw error;
        } catch (RuleRevisionRepairService
                .RepairPreviewChangedException error) {
            RuleValidationIssue issue =
                    RuleValidationIssue.error(
                            "REPAIR_PREVIEW_CHANGED", "$",
                            error.getMessage())
                            .withRevisionId(request == null
                                    ? null
                                    : request.getSourceRevisionId());
            throw new RuleGovernanceException(
                    409, "REPAIR_PREVIEW_CHANGED",
                    error.getMessage(),
                    Collections.singletonList(issue));
        }
    }

    /**
     * 对存量规则执行制品兼容迁移，建立可追溯的修订与发布记录。
     *
     * @return 迁移处理统计和未解决问题
     */
    @PostMapping("/migrate-artifacts")
    public ApiResponse<RuleArtifactMigrationService.MigrationReport> migrateLegacyArtifacts() {
        return ApiResponse.ok(artifactMigrationService.migrateAll());
    }

    /**
     * 列出规则的各次修订，供选择草稿及回查发布历史。
     *
     * @param definitionId 规则定义主键
     * @return 规则修订列表
     */
    @GetMapping("/{definitionId}/revisions")
    public ApiResponse<List<RuleRevision>> listRevisions(@PathVariable Long definitionId) {
        return ApiResponse.ok(lifecycleService.listRevisions(definitionId));
    }

    /**
     * 定位规则当前可继续编辑的草稿。
     *
     * @param definitionId 规则定义主键
     * @return 当前草稿修订，无可用草稿时可为空
     */
    @GetMapping("/{definitionId}/revisions/current-draft")
    public ApiResponse<RuleRevision> currentDraft(@PathVariable Long definitionId) {
        return ApiResponse.ok(lifecycleService.currentDraft(definitionId));
    }

    /**
     * 同时核对定义和修订主键，防止跨规则读取。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @return 指定修订的内容和状态或参数错误
     */
    @GetMapping("/{definitionId}/revisions/{revisionId}")
    public ApiResponse<RuleRevision> getRevision(@PathVariable Long definitionId,
                                       @PathVariable Long revisionId) {
        try {
            return ApiResponse.ok(lifecycleService.getRevision(definitionId, revisionId));
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PARAMETER_INVALID, e.getMessage());
        }
    }

    /**
     * 读取所选修订的输入输出结构，区分草稿分析与制品冻结字段。需 {@code rule:view} 权限。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @return 只读字段视图及结构诊断
     */
    @GetMapping("/{definitionId}/revisions/{revisionId}/fields")
    @RequirePermission("rule:view")
    public ApiResponse<com.hengshucredit.rule.model.dto.RuleRevisionFieldView> getRevisionFields(
            @PathVariable Long definitionId, @PathVariable Long revisionId) {
        try {
            return ApiResponse.ok(revisionFieldViewService.getFields(definitionId, revisionId));
        } catch (IllegalArgumentException error) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PARAMETER_INVALID, error.getMessage());
        }
    }

    /**
     * 对指定修订执行发布前检查，未通过时仍保留报告。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @return 含兼容性、回归证据及阻断项的完整报告
     */
    @PostMapping("/{definitionId}/revisions/{revisionId}/preflight")
    public ApiResponse<RulePreflightReport> preflight(@PathVariable Long definitionId,
                                            @PathVariable Long revisionId) {
        try {
            RulePreflightReport report = lifecycleService.preflightReport(definitionId, revisionId);
            return report.isValid() ? ApiResponse.ok(report) : validationFailure(report);
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PARAMETER_INVALID, e.getMessage());
        }
    }

    /**
     * 核对修订归属后提交审核，接入统一治理时经统一送审服务处理。需 {@code approval:submit} 权限。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @param request 本次修订操作的原因及预期锁版本或摘要
     * @return 送审后的修订状态或预检失败原因
     */
    @PostMapping("/{definitionId}/revisions/{revisionId}/submit")
    @RequirePermission("approval:submit")
    public ApiResponse<RuleRevision> submitRevision(@PathVariable Long definitionId,
                                          @PathVariable Long revisionId,
                                          @RequestBody(required = false)
                                          RuleLifecycleActionRequest request) {
        return lifecycleAction(definitionId, revisionId,
                () -> governanceSubmissionService == null
                        ? lifecycleService.submit(revisionId, request)
                        : governanceSubmissionService.submit(
                        revisionId, request));
    }

    /**
     * 为旧版退回路径执行驳回操作，必须填写原因。已绑定统一审批单时拒绝直接处理。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @param request 本次修订操作的原因及预期锁版本或摘要
     * @return 标记为 REJECTED 的原修订或治理冲突
     */
    @PostMapping("/{definitionId}/revisions/{revisionId}/return")
    public ApiResponse<RuleRevision> returnRevision(@PathVariable Long definitionId,
                                          @PathVariable Long revisionId,
                                          @RequestBody(required = false)
                                          RuleLifecycleActionRequest request) {
        return lifecycleAction(definitionId, revisionId,
                () -> unmanagedLifecycleAction(definitionId, revisionId,
                        () -> lifecycleService.returnToDraft(
                                revisionId, request)));
    }

    /**
     * 对未纳入统一审批的修订执行驳回，记录原因并恢复当前生效内容的工作区投影。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @param request 本次修订操作的原因及预期锁版本或摘要
     * @return 驳回后的修订或治理冲突
     */
    @PostMapping("/{definitionId}/revisions/{revisionId}/reject")
    public ApiResponse<RuleRevision> rejectRevision(@PathVariable Long definitionId,
                                          @PathVariable Long revisionId,
                                          @RequestBody(required = false)
                                          RuleLifecycleActionRequest request) {
        return lifecycleAction(definitionId, revisionId,
                () -> unmanagedLifecycleAction(definitionId, revisionId,
                        () -> lifecycleService.returnToDraft(
                                revisionId, request)));
    }

    /**
     * 复核指定修订并处理批准动作，统一审批中的修订按审批单流转。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @param request 本次修订操作的原因及预期锁版本或摘要
     * @return 批准后的修订状态或阻断原因
     */
    @PostMapping("/{definitionId}/revisions/{revisionId}/approve")
    public ApiResponse<RuleRevision> approveRevision(@PathVariable Long definitionId,
                                           @PathVariable Long revisionId,
                                           @RequestBody(required = false)
                                           RuleLifecycleActionRequest request) {
        return lifecycleAction(definitionId, revisionId,
                () -> unmanagedLifecycleAction(definitionId, revisionId,
                        () -> lifecycleService.approve(
                                revisionId, request)));
    }

    /**
     * 将指定已批准修订发布到目标业务版本。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @param request 本次修订操作的原因及预期锁版本或摘要
     * @return 发布后的修订状态或冲突说明
     */
    @PostMapping("/{definitionId}/revisions/{revisionId}/publish")
    public ApiResponse<RuleRevision> publishRevision(@PathVariable Long definitionId,
                                           @PathVariable Long revisionId,
                                           @RequestBody(required = false)
                                           RuleLifecycleActionRequest request) {
        return lifecycleAction(definitionId, revisionId,
                () -> unmanagedLifecycleAction(definitionId, revisionId,
                        () -> lifecycleService.publish(
                                revisionId, request)));
    }

    /**
     * 下线指定的已发布修订并记录原因。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @param request 本次修订操作的原因及预期锁版本或摘要
     * @return 下线后的修订或状态错误
     */
    @PostMapping("/{definitionId}/revisions/{revisionId}/offline")
    public ApiResponse<RuleRevision> offlineRevision(@PathVariable Long definitionId,
                                           @PathVariable Long revisionId,
                                           @RequestBody(required = false)
                                           RuleLifecycleActionRequest request) {
        return lifecycleAction(definitionId, revisionId,
                () -> unmanagedLifecycleAction(definitionId, revisionId,
                        () -> lifecycleService.offline(
                                revisionId, request)));
    }

    /**
     * 按规则查询草稿、送审、发布和下线事件。
     *
     * @param definitionId 规则定义主键
     * @return 用于时间线展示的生命周期事件
     */
    @GetMapping("/{definitionId}/revisions/timeline")
    public ApiResponse<List<RuleLifecycleEvent>> lifecycleTimeline(@PathVariable Long definitionId) {
        return ApiResponse.ok(lifecycleService.timeline(definitionId));
    }

    /**
     * 校验修订属于指定规则后执行业务动作，将参数错误、预检失败与状态冲突分别返回。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @param action 通过归属校验后调用的修订操作
     * @return 执行后的修订或分类错误
     */
    private ApiResponse<RuleRevision> lifecycleAction(Long definitionId, Long revisionId,
                                            java.util.function.Supplier<RuleRevision> action) {
        try {
            lifecycleService.getRevision(definitionId, revisionId);
            return ApiResponse.ok(action.get());
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PARAMETER_INVALID, e.getMessage());
        } catch (IllegalStateException e) {
            com.hengshucredit.rule.model.PlatformCode code = e.getMessage() != null && e.getMessage().startsWith("发布前验证未通过")
                    ? com.hengshucredit.rule.model.PlatformCode.PREFLIGHT_FAILED : com.hengshucredit.rule.model.PlatformCode.GOVERNANCE_CONFLICT;
            return ApiResponse.fail(code, e.getMessage());
        }
    }

    /**
     * 在兼容入口拒绝已绑定治理申请的修订，防止绕开统一审批。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @param action 仅允许独立修订执行的状态操作
     * @return 未受统一申请管理时的操作结果
     */
    private RuleRevision unmanagedLifecycleAction(
            Long definitionId,
            Long revisionId,
            java.util.function.Supplier<RuleRevision> action) {
        RuleRevision revision =
                lifecycleService.getRevision(definitionId, revisionId);
        if (revision.getGovernanceRequestId() != null) {
            throw new IllegalStateException(
                    "该规则修订已进入统一审批，请在审批管理中完成操作");
        }
        return action.get();
    }

    /**
     * 将未通过的预检包装为失败响应，并附上原始诊断报告。
     *
     * @param report 未通过的预检报告
     * @return 状态为 PREFLIGHT_FAILED 且仍可读取数据的响应
     */
    private ApiResponse<RulePreflightReport> validationFailure(RulePreflightReport report) {
        ApiResponse<RulePreflightReport> response = ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PREFLIGHT_FAILED, null);
        response.setData(report);
        return response;
    }

    /**
     * 查询规则历史发布快照，供版本对照与恢复选择。
     *
     * @param definitionId 规则定义主键
     * @return 该规则的发布历史
     */
    @GetMapping("/versions/{definitionId}")
    public ApiResponse<List<RuleDefinitionVersion>> listVersions(@PathVariable Long definitionId) {
        return ApiResponse.ok(definitionService.listVersions(definitionId));
    }

    @jakarta.annotation.Resource private com.hengshucredit.rule.server.service.RuleVersionBindingService publishedBindings;

    /**
     * 按不可变快照主键读取历史版本，设计视图优先通过已发布绑定解析。
     *
     * @param definitionId 规则定义主键
     * @param versionId 规则发布快照的主键
     * @param design 是否优先加载供设计器查看的内容
     * @return 所选快照或不属于当前规则的错误提示
     */
    @GetMapping("/{definitionId}/versions/{versionId}")
    public ApiResponse<RuleDefinitionVersion> getVersionById(
            @PathVariable Long definitionId,
            @PathVariable Long versionId, @RequestParam(defaultValue="false") boolean design) {
        RuleDefinitionVersion snapshot=design ? publishedBindings.designSnapshot(definitionId,versionId) : null;
        if(snapshot==null) snapshot=definitionService.getVersionById(definitionId,versionId);
        return snapshot == null
                ? ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PARAMETER_INVALID, "版本快照不存在或不属于当前规则")
                : ApiResponse.ok(snapshot);
    }

    /**
     * 按规则和版本号读取历史发布内容。
     *
     * @param definitionId 规则定义主键
     * @param version 要读取的历史版本号
     * @return 命中的版本快照或未找到提示
     */
    @GetMapping("/version/{definitionId}/{version}")
    public ApiResponse<RuleDefinitionVersion> getVersion(@PathVariable Long definitionId,
                                               @PathVariable Integer version) {
        RuleDefinitionVersion snapshot = definitionService.getVersion(definitionId, version);
        return snapshot == null ? ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "Version not found") : ApiResponse.ok(snapshot);
    }

    /**
     * 对比同一规则的两个历史版本。
     *
     * @param definitionId 规则定义主键
     * @param leftVersion 对比基准版本号
     * @param rightVersion 待比较的版本号
     * @return 所选版本的设计内容差异
     */
    @GetMapping("/versionCompare/{definitionId}")
    public ApiResponse<Map<String, Object>> compareVersions(@PathVariable Long definitionId,
                                                  @RequestParam Integer leftVersion,
                                                  @RequestParam Integer rightVersion) {
        try {
            return ApiResponse.ok(definitionService.compareVersions(definitionId, leftVersion, rightVersion));
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 从选定历史版本恢复规则设计。
     *
     * @param definitionId 规则定义主键
     * @param version 要读取的历史版本号
     * @return 恢复完成的空响应或版本校验错误
     */
    @PostMapping("/rollback/{definitionId}/{version}")
    public ApiResponse<Void> rollback(@PathVariable Long definitionId, @PathVariable Integer version) {
        try {
            definitionService.rollbackToVersion(definitionId, version);
            return ApiResponse.ok();
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 核对路径和请求中的规则主键后保存脚本草稿。
     *
     * @param definitionId 规则定义主键
     * @param request 包含脚本模型和草稿锁版本的保存请求
     * @return 新修订及本次脚本编译结果
     */
    @PostMapping("/script/{definitionId:\\d+}")
    public ApiResponse<RuleDraftSaveResponse> saveScript(
            @PathVariable Long definitionId,
            @RequestBody(required = false)
            RuleDraftSaveRequest request) {
        requireSaveRequest(request, definitionId);
        request.setModelJson(
                normalizeModelJson(request.getModelJson()));
        return ApiResponse.ok(definitionService.saveScript(request));
    }

    /**
     * 在可视化与脚本编辑模式间切换。
     *
     * @param definitionId 规则定义主键
     * @param body scriptMode 为 visual 或 script
     * @return 切换结果或模式校验错误
     */
    @PostMapping("/scriptMode/{definitionId:\\d+}")
    public ApiResponse<Void> updateScriptMode(@PathVariable Long definitionId,
                                     @RequestBody Map<String, String> body) {
        String mode = body.get("scriptMode");
        if (mode == null || (!"visual".equals(mode) && !"script".equals(mode))) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PARAMETER_INVALID, "scriptMode 必须为 visual 或 script");
        }
        definitionService.updateScriptMode(definitionId, mode);
        return ApiResponse.ok();
    }

    /**
     * 单独检查提交的脚本语法，保留可视化模型的编译结果。
     *
     * @param definitionId 规则定义主键
     * @param body 携带 script 原文的请求
     * @return 脚本编译结论和诊断
     */
    @PostMapping("/validateScript/{definitionId:\\d+}")
    public ApiResponse<CompileResult> validateScript(@PathVariable Long definitionId,
                                            @RequestBody Map<String, String> body) {
        String script = body.get("script");
        if (script == null || script.trim().isEmpty()) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.REQUIRED_FIELD_MISSING, "脚本内容不能为空");
        }
        return ApiResponse.ok(compileService.validateScript(script.trim()));
    }

    // ========== 规则字段管理 ==========

    /**
     * 查询规则详情并加载关联的输入输出字段。
     *
     * @param id 规则定义主键
     * @return 包含完整字段配置的规则定义
     */
    @GetMapping("/detail/{id}")
    public ApiResponse<RuleDefinition> getDetail(@PathVariable Long id) {
        return ApiResponse.ok(definitionService.getDetail(id));
    }

    /**
     * 加载规则输入列表和字段引用信息。
     *
     * @param definitionId 规则定义主键
     * @return 输入字段、取值与校验约束
     */
    @GetMapping("/inputFields/{definitionId}")
    public ApiResponse<List<RuleDefinitionInputField>> listInputFields(@PathVariable Long definitionId) {
        return ApiResponse.ok(definitionService.listInputFields(definitionId));
    }

    /**
     * 加载规则输出列表和显示顺序。
     *
     * @param definitionId 规则定义主键
     * @return 带引用类型及对应主键的输出字段
     */
    @GetMapping("/outputFields/{definitionId}")
    public ApiResponse<List<RuleDefinitionOutputField>> listOutputFields(@PathVariable Long definitionId) {
        return ApiResponse.ok(definitionService.listOutputFields(definitionId));
    }

    /**
     * 按规则输入字段主键更新变量关联和校验设置。
     *
     * @param fieldId 规则输入字段主键
     * @param field 来源引用及输入字段配置
     * @return 调整成功的空响应
     */
    @PutMapping("/inputField/{fieldId:\\d+}")
    public ApiResponse<Void> updateInputField(@PathVariable Long fieldId, @RequestBody RuleDefinitionInputField field) {
        definitionService.updateInputField(fieldId, field);
        return ApiResponse.ok();
    }

    /**
     * 按输出字段主键更新映射，使用引用类型区分变量与模型。
     *
     * @param fieldId 规则输出字段主键
     * @param field 输出字段及其目标引用配置
     * @return 调整成功的空响应
     */
    @PutMapping("/outputField/{fieldId:\\d+}")
    public ApiResponse<Void> updateOutputField(@PathVariable Long fieldId, @RequestBody RuleDefinitionOutputField field) {
        definitionService.updateOutputField(fieldId, field);
        return ApiResponse.ok();
    }


    /**
     * 将当前设计内容按草稿保存契约提交以重新分析字段。
     *
     * @param definitionId 规则定义主键
     * @param request 待重算字段的模型及并发校验信息
     * @return 字段刷新后的修订和诊断
     */
    @PostMapping("/refreshFields/{definitionId}")
    public ApiResponse<RuleDraftSaveResponse> refreshFields(
            @PathVariable Long definitionId,
            @RequestBody(required = false)
            RuleDraftSaveRequest request) {
        requireSaveRequest(request, definitionId);
        request.setModelJson(
                normalizeModelJson(request.getModelJson()));
        return ApiResponse.ok(definitionService.refreshFields(request));
    }

    /**
     * 拒绝空请求，在路径带有规则主键时要求与保存对象一致，失败时抛出治理异常。
     *
     * @param request 待保存的规则草稿
     * @param pathDefinitionId 路径提供的规则主键，无路径约束时可为空
     */
    private void requireSaveRequest(
            RuleDraftSaveRequest request, Long pathDefinitionId) {
        if (request == null) {
            throw governance(400, "DRAFT_SAVE_REQUEST_REQUIRED",
                    "保存请求不能为空");
        }
        if (pathDefinitionId != null
                && !pathDefinitionId.equals(
                request.getDefinitionId())) {
            throw governance(400,
                    "DRAFT_SAVE_CONTRACT_INVALID",
                    "路径中的规则 ID 与保存请求不一致");
        }
    }

    /**
     * 按保存契约构建定位到模型根路径的治理异常。
     *
     * @param status HTTP 状态码
     * @param code 治理问题编码
     * @param message 具体失败原因
     * @return 供调用方抛出的异常，含一条结构化校验错误
     */
    private RuleGovernanceException governance(
            int status, String code, String message) {
        return new RuleGovernanceException(
                status, code, message,
                Collections.singletonList(
                        RuleValidationIssue.error(
                                code, "$", message)));
    }

    /**
     * 兼容表单前缀、URL 编码及外层字符串包装，只处理传输层封装。
     *
     * @param modelJson 前端提交的规则模型 JSON 文本
     * @return 解包后的模型文本，null 原样保留，解码失败时报告参数错误
     */
    private String normalizeModelJson(String modelJson) {
        if (modelJson == null) {
            return null;
        }
        String json = modelJson.trim();
        if (json.startsWith("modelJson=")) {
            json = json.substring("modelJson=".length());
        }
        if (json.contains("%7B") || json.contains("%7b")
                || json.contains("%5B") || json.contains("%5b")
                || json.contains("%22")) {
            try {
                json = URLDecoder.decode(json, StandardCharsets.UTF_8.name());
            } catch (Exception e) {
                throw new IllegalArgumentException("模型 JSON URL 解码失败: " + e.getMessage(), e);
            }
        }
        if (json.startsWith("\"") && json.endsWith("\"")) {
            try {
                Object decoded = com.alibaba.fastjson.JSON.parse(json);
                if (decoded instanceof String) {
                    json = ((String) decoded).trim();
                }
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("模型 JSON 字符串解码失败: " + e.getMessage(), e);
            }
        } else if (json.startsWith("'") && json.endsWith("'")) {
            json = json.substring(1, json.length() - 1);
        }
        return json;
    }

    /**
     * 扫描单条规则的引用主键与类型，定位断开的资源关联。
     *
     * @param definitionId 规则定义主键
     * @return 该规则的引用完整性报告
     */
    @GetMapping("/reference-integrity/scan/{definitionId}")
    public ApiResponse<RuleReferenceIntegrityService.AuditReport> scanReferenceIntegrity(
            @PathVariable Long definitionId) {
        try {
            return ApiResponse.ok(referenceIntegrityService.scan(definitionId));
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 批量扫描规则引用，供迁移前逐条核对问题。
     *
     * @return 各规则的引用完整性报告
     */
    @GetMapping("/reference-integrity/scan-all")
    public ApiResponse<List<RuleReferenceIntegrityService.AuditReport>> scanAllReferenceIntegrity() {
        return ApiResponse.ok(referenceIntegrityService.scanAll());
    }

    /**
     * 根据已确认的迁移信息处理存量规则引用。
     *
     * @param request 要处理的规则、引用与迁移选择
     * @return 本次迁移记录及处理结果
     */
    @PostMapping("/reference-integrity/migrate")
    public ApiResponse<RuleReferenceIntegrityService.MigrationResult> migrateReferences(
            @RequestBody RuleReferenceIntegrityService.MigrationRequest request) {
        try {
            return ApiResponse.ok(referenceIntegrityService.migrate(request));
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }
}
