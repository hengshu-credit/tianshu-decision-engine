package com.hengshucredit.rule.server.service.python;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.RuleModelService;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequestMapping("/api/rule/python-environment")
public class PythonEnvironmentController {
    private final PythonRuntimeClient runtime;
    private final ConsoleProjectAccess projects;
    private final RuleModelService models;
    private final PythonEnvironmentRegistry registry;
    @jakarta.annotation.Resource private PythonEnvironmentMigrations migrations;

    public PythonEnvironmentController(PythonRuntimeClient runtime, ConsoleProjectAccess projects, RuleModelService models, PythonEnvironmentRegistry registry) {
        this.runtime = runtime;
        this.projects = projects;
        this.models = models;
        this.registry = registry;
    }

    @GetMapping("/list")
    @RequirePermission("model:view")
    public ApiResponse<JSONArray> list(@RequestParam(required = false) Long projectId,
                                      @RequestParam(defaultValue = "false") boolean includeCandidates) {
        check("model:view", projectId);
        return ApiResponse.ok(registry.observe(projectId,runtime.catalog(projectId),includeCandidates));
    }
    @GetMapping("/{id}")
    @RequirePermission("model:view")
    public ApiResponse<JSONObject> detail(@PathVariable String id, @RequestParam(required = false) Long projectId) {
        var values = list(projectId,true).getData();
        for (int i = 0; i < values.size(); i++) if (id.equals(values.getJSONObject(i).getString("id")))
            return ApiResponse.ok(values.getJSONObject(i));
        throw new IllegalArgumentException("未找到可用的环境版本");
    }
    @GetMapping("/profiles")
    @RequirePermission("model:view")
    public ApiResponse<JSONArray> profiles() { return ApiResponse.ok(runtime.profiles()); }

    @GetMapping("/{id}/models")
    @RequirePermission("model:view")
    public ApiResponse<com.baomidou.mybatisplus.core.metadata.IPage<PythonEnvironmentMigrations.Reference>> models(
            @PathVariable String id,@RequestParam(required=false) Long projectId,
            @RequestParam(defaultValue="1") int pageNum,@RequestParam(defaultValue="20") int pageSize) {
        return ApiResponse.ok(migrations.references(id,projectId,pageNum,pageSize));
    }

    @PostMapping("/{id}/migration-drafts")
    @RequirePermission("model:python-code")
    public ApiResponse<PythonEnvironmentMigrations.Result> migrate(@PathVariable String id,
            @RequestBody PythonEnvironmentMigrations.Migration request) {
        return ApiResponse.ok(migrations.migrate(id,request));
    }

    @PostMapping("/{id}/publication")
    @RequirePermission("model:python-code")
    public ApiResponse<com.hengshucredit.rule.server.governance.GovernanceRequestView> publish(
            @PathVariable String id,@RequestParam(required = false) Long projectId) {
        models.requirePythonManagement();
        check("model:edit", projectId);
        return ApiResponse.ok(registry.request(id,projectId,false));
    }

    @PostMapping("/{id}/retirement")
    @RequirePermission("model:python-code")
    public ApiResponse<com.hengshucredit.rule.server.governance.GovernanceRequestView> retire(
            @PathVariable String id,@RequestParam(required = false) Long projectId) {
        models.requirePythonManagement();
        check("model:edit", projectId);
        return ApiResponse.ok(registry.request(id,projectId,true));
    }
    public record Build(String name, Long projectId, List<String> requirements, String profile) {}
    @PostMapping("/build")
    @RequirePermission("model:python-code")
    public ApiResponse<JSONObject> build(@RequestBody Build build) {
        models.requirePythonManagement();
        check("model:upload", build.projectId());
        if (build.name() == null || build.requirements() == null) throw new IllegalArgumentException("请填写环境名称和依赖");
        return ApiResponse.ok(runtime.build(build.projectId(), build.name(), build.requirements(), build.profile()));
    }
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
    private void check(String permission, Long project) {
        if (project != null && project <= 0) throw new IllegalArgumentException("项目 ID 无效");
        projects.requireScope(project == null ? "GLOBAL" : "PROJECT", project);
        projects.requirePermission(permission, project);
    }
}
