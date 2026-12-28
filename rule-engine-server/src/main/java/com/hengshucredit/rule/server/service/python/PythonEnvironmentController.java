package com.hengshucredit.rule.server.service.python;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.RuleModelService;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** 控制台管理 Python 环境的入口。构建提交给运行时，发布、退役和模型迁移交给治理流程审批。 */
@RestController
@RequestMapping("/api/rule/python-environment")
public class PythonEnvironmentController {
    private final PythonRuntimeClient runtime;
    private final ConsoleProjectAccess projects;
    private final RuleModelService models;
    private final PythonEnvironmentRegistry registry;
    @jakarta.annotation.Resource private PythonEnvironmentMigrations migrations;

    /**
     * 装配环境查询、构建和治理入口，项目权限在调用运行时前校验。
     *
     * @param runtime 调用受管Python运行时的客户端
     * @param projects 项目范围和操作权限校验器
     * @param models 模型配置和版本服务
     * @param registry 环境登记与审批适配器
     */
    public PythonEnvironmentController(PythonRuntimeClient runtime, ConsoleProjectAccess projects, RuleModelService models, PythonEnvironmentRegistry registry) {
        this.runtime = runtime;
        this.projects = projects;
        this.models = models;
        this.registry = registry;
    }

    /**
     * 从运行时目录同步环境版本，按项目权限和审批状态筛选。
     *
     * @param projectId 所属项目主键，全局资源为空
     * @param includeCandidates 是否同时列出候选及已退役的版本
     * @return 可见的环境清单及其当前治理状态
     */
    @GetMapping("/list")
    @RequirePermission("model:view")
    public ApiResponse<JSONArray> list(@RequestParam(required = false) Long projectId,
                                      @RequestParam(defaultValue = "false") boolean includeCandidates) {
        check("model:view", projectId);
        return ApiResponse.ok(registry.observe(projectId,runtime.catalog(projectId),includeCandidates));
    }
    /**
     * 在包含候选版本的可见目录中查找指定环境，未找到时拒绝访问。
     *
     * @param id 环境版本的完整标识
     * @param projectId 所属项目主键，全局资源为空
     * @return 所选环境的完整清单与治理状态
     */
    @GetMapping("/{id}")
    @RequirePermission("model:view")
    public ApiResponse<JSONObject> detail(@PathVariable String id, @RequestParam(required = false) Long projectId) {
        var values = list(projectId,true).getData();
        for (int i = 0; i < values.size(); i++) if (id.equals(values.getJSONObject(i).getString("id")))
            return ApiResponse.ok(values.getJSONObject(i));
        throw new IllegalArgumentException("未找到可用的环境版本");
    }
    /**
     * 给环境构建表单提供运行设备和各节点的可用性。
     *
     * @return 设备标识、名称、可用状态与不可用原因
     */
    @GetMapping("/profiles")
    @RequirePermission("model:view")
    public ApiResponse<JSONArray> profiles() { return ApiResponse.ok(runtime.profiles()); }

    /**
     * 从受管软件源读取可选版本，私有包按所属项目隔离。
     * @param projectId 环境所属项目，全局为空
     * @param name 包名
     * @param newerThan 升级时指定的当前版本
     * @return 与构建目标平台兼容的版本列表
     */
    @GetMapping("/package-versions")
    @RequirePermission("model:python-code")
    public ApiResponse<JSONArray> packageVersions(@RequestParam(required = false) Long projectId,
            @RequestParam String name, @RequestParam(defaultValue = "") String newerThan,
            @RequestParam(defaultValue = "") String sourceId) {
        models.requirePythonManagement();
        check("model:view", projectId);
        check("model:upload", projectId);
        if (name.isBlank() || name.length() > 200 || newerThan.length() > 128)
            throw new IllegalArgumentException("请核对依赖包名和版本");
        if (!sourceId.isBlank()) registry.requireVisible(sourceId);
        return ApiResponse.ok(runtime.packageVersions(projectId, name.strip(), newerThan.strip(), sourceId));
    }

    /** 可选择的自定义索引，地址不得包含凭据。 */
    public record CustomSource(String name, String url) {}
    /** 环境版本的下载设置。空地址表示沿用部署默认源。 */
    public record DownloadSources(String url, String trustedHost, List<CustomSource> custom) {}

    /** 读取指定环境的可用源，按环境实际归属校验权限。 */
    @GetMapping("/{id}/sources")
    @RequirePermission("model:python-code")
    public ApiResponse<JSONObject> sources(@PathVariable String id, @RequestParam(required = false) Long projectId) {
        return sourceSettings(id, projectId, null);
    }

    /** 保存后续查询和构建使用的下载设置，不修改任何已安装版本。 */
    @PostMapping("/{id}/sources")
    @RequirePermission("model:python-code")
    public ApiResponse<JSONObject> saveSources(@PathVariable String id, @RequestParam(required = false) Long projectId,
                                               @RequestBody DownloadSources settings) {
        if (settings.custom() != null && settings.custom().size() > 20)
            throw new IllegalArgumentException("每个环境最多保存 20 个自定义源");
        return sourceSettings(id, projectId, settings);
    }

    private ApiResponse<JSONObject> sourceSettings(String id, Long projectId, DownloadSources settings) {
        models.requirePythonManagement();
        check("model:view", projectId);
        check("model:upload", projectId);
        registry.requireVisible(id);
        return ApiResponse.ok(runtime.environmentSources(projectId, id, settings));
    }

    /**
     * 分页查看绑定该环境的已发布模型，当前版本优先展示。
     *
     * @param id 环境版本的完整标识
     * @param projectId 所属项目主键，全局资源为空
     * @param pageNum 从1开始的页码
     * @param pageSize 每页记录数，最大100条
     * @return 包含历史引用的模型分页结果
     */
    @GetMapping("/{id}/models")
    @RequirePermission("model:view")
    public ApiResponse<com.baomidou.mybatisplus.core.metadata.IPage<PythonEnvironmentMigrations.Reference>> models(
            @PathVariable String id,@RequestParam(required=false) Long projectId,
            @RequestParam(defaultValue="1") int pageNum,@RequestParam(defaultValue="20") int pageSize) {
        return ApiResponse.ok(migrations.references(id,projectId,pageNum,pageSize));
    }

    /**
     * 对用户选中的当前版本逐一发起环境迁移，保持线上模型不变。
     *
     * @param id 原环境版本标识
     * @param request 目标环境与选中的当前模型版本
     * @return 每个模型对应的草稿编号或失败原因
     */
    @PostMapping("/{id}/migration-drafts")
    @RequirePermission("model:python-code")
    public ApiResponse<PythonEnvironmentMigrations.Result> migrate(@PathVariable String id,
            @RequestBody PythonEnvironmentMigrations.Migration request) {
        return ApiResponse.ok(migrations.migrate(id,request));
    }

    /**
     * 校验代码管理与所属项目编辑权限后提交环境发布申请。
     *
     * @param id 环境版本的完整标识
     * @param projectId 所属项目主键，全局资源为空
     * @return 新建或复用的发布审批单
     */
    @PostMapping("/{id}/publication")
    @RequirePermission("model:python-code")
    public ApiResponse<com.hengshucredit.rule.server.governance.GovernanceRequestView> publish(
            @PathVariable String id,@RequestParam(required = false) Long projectId) {
        models.requirePythonManagement();
        check("model:edit", projectId);
        return ApiResponse.ok(registry.request(id,projectId,false));
    }

    /**
     * 申请退役已发布环境，审批生效后限制新版本绑定。
     *
     * @param id 环境版本的完整标识
     * @param projectId 所属项目主键，全局资源为空
     * @return 退役审批单
     */
    @PostMapping("/{id}/retirement")
    @RequirePermission("model:python-code")
    public ApiResponse<com.hengshucredit.rule.server.governance.GovernanceRequestView> retire(
            @PathVariable String id,@RequestParam(required = false) Long projectId) {
        models.requirePythonManagement();
        check("model:edit", projectId);
        return ApiResponse.ok(registry.request(id,projectId,true));
    }
    /**
     * 描述一次受管环境构建，调用方可在预设模板上补充依赖。
     *
     * @param name 环境展示名称
     * @param projectId 所属项目主键，全局资源为空
     * @param requirements 受管软件源中的依赖声明列表
     * @param profile 运行设备或旧环境模板标识
     * @param pythonVersion 仅按迁移清单重建时提供的精确解释器版本
     * @param lockedDependencies 与解释器版本一同提供，含 SDK 和间接依赖
     */
    public record Build(String name, Long projectId, List<String> requirements, String profile,
                        String pythonVersion, List<String> lockedDependencies) {
        public Build(String name, Long projectId, List<String> requirements, String profile) {
            this(name, projectId, requirements, profile, null, null);
        }
    }
    /**
     * 校验上传权限与构建参数后把作业提交给运行时。
     *
     * @param build 名称与依赖等构建参数
     * @return 包含任务标识的初始作业状态
     */
    @PostMapping("/build")
    @RequirePermission("model:python-code")
    public ApiResponse<JSONObject> build(@RequestBody Build build) {
        models.requirePythonManagement();
        check("model:upload", build.projectId());
        if (build.name() == null || build.requirements() == null) throw new IllegalArgumentException("请填写环境名称和依赖");
        var lock = build.pythonVersion() == null && build.lockedDependencies() == null ? null
                : new PythonEnvironmentLock(build.pythonVersion(), build.lockedDependencies());
        return ApiResponse.ok(runtime.build(build.projectId(), build.name(), build.requirements(), build.profile(), lock));
    }

    /**
     * @param projectId 原版本所属项目，全局环境为空
     * @param operation ADD、REMOVE、REINSTALL 或 UPGRADE
     * @param packageName 依赖包名
     * @param version 升级的可选目标版本
     * @param requirements 批量新增的依赖声明，含空行及注释，以便定位错误行
     */
    public record DependencyChange(Long projectId, String operation, String packageName, String version, List<String> requirements) {}

    /**
     * 从用户可见且可构建的源版本派生候选环境。项目目录也能读取全局环境，必须核对实际归属。
     *
     * @param id 源环境的冻结版本标识
     * @param change 批量新增或单包变更请求
     * @return 可通过已有构建进度接口跟踪的任务
     */
    @PostMapping("/{id}/dependencies")
    @RequirePermission("model:python-code")
    public ApiResponse<JSONObject> changeDependency(@PathVariable String id, @RequestBody DependencyChange change) {
        models.requirePythonManagement();
        check("model:upload", change.projectId());
        List<String> lines = change.requirements() == null ? List.of() : change.requirements();
        String name = Objects.toString(change.packageName(), "").strip();
        String version = Objects.toString(change.version(), "").strip();
        boolean batch = "ADD".equals(change.operation());
        if (!id.matches("[0-9a-f]{64}") || change.operation() == null
                || !Set.of("ADD", "REMOVE", "REINSTALL", "UPGRADE").contains(change.operation())
                || batch && (lines.isEmpty() || !name.isEmpty() || !version.isEmpty())
                || !batch && (!lines.isEmpty() || name.isEmpty())
                || name.length() > 200 || version.length() > 128 || lines.size() > 400
                || lines.stream().anyMatch(line -> line == null || line.length() > 1024 || line.contains("\n") || line.contains("\r"))) {
            throw new IllegalArgumentException("请核对环境版本、依赖操作、包名和目标版本");
        }
        JSONObject source = detail(id, change.projectId()).getData();
        if (!Objects.equals(source.getLong("projectId"), change.projectId())) {
            throw new IllegalArgumentException("请在环境所属项目内管理依赖");
        }
        return ApiResponse.ok(runtime.changeDependency(change.projectId(), id, change.operation(), name, version, lines));
    }
    /**
     * 轮询构建作业，完成时把运行时返回的环境清单同步到治理库。
     *
     * @param id 构建作业标识
     * @param projectId 提交作业的项目主键
     * @return 当前作业状态及构建结果
     */
    @GetMapping("/jobs/{id}")
    @RequirePermission("model:python-code")
    public ApiResponse<JSONObject> job(@PathVariable String id, @RequestParam(required = false) Long projectId) {
        models.requirePythonManagement();
        check("model:view", projectId);
        JSONObject result = runtime.job(projectId, id);
        if ("READY".equals(result.getString("state")) && result.getJSONObject("environment") != null) {
            var built = new JSONArray();
            built.add(result.getJSONObject("environment"));
            registry.observe(projectId,built,false);
        }
        return ApiResponse.ok(result);
    }
    /**
     * 执行管理操作前检查目标范围与操作权限，拒绝非正数项目主键。
     *
     * @param permission 操作所需的权限码
     * @param project 目标项目主键，空值表示全局
     */
    private void check(String permission, Long project) {
        if (project != null && project <= 0) throw new IllegalArgumentException("项目 ID 无效");
        projects.requireScope(project == null ? "GLOBAL" : "PROJECT", project);
        projects.requirePermission(permission, project);
    }
}
