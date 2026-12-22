package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import com.hengshucredit.rule.server.service.RuleDefinitionService;
import com.hengshucredit.rule.server.service.RuleExperimentService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.Set;

/** 按测试目标的实际归属复核权限，防止伪造项目、目标类型或审批申请人。 */
@Component
@RequiredArgsConstructor
class TestRunAccess {
    private final ConsoleProjectAccess projects;
    private final ConsoleResourceAccess resources;
    private final RuleDefinitionService definitions;
    private final RuleExperimentService experiments;

    long actor() {
        var scope = projects.current();
        if (scope == null || scope.userId() == null) throw new ConsoleAccessDeniedException("请先登录控制台");
        return scope.userId();
    }

    void owner(TestRunStore.Task task) {
        if (actor() != task.owner()) throw new ConsoleAccessDeniedException("只能操作本人申请的测试");
    }

    /** 确认目标及执行项目。项目级规则省略执行项目时始终使用真实归属。 */
    TestRunRequest resolve(TestRunRequest input) {
        actor();
        if (input == null || input.mode() == null || !Set.of("PRODUCTION","OFFLINE").contains(input.mode())
                || input.targetType() == null || !Set.of("RULE","EXPERIMENT").contains(input.targetType())
                || input.targetId() == null || input.targetId() <= 0) {
            throw new IllegalArgumentException("请先选择执行模式、测试目标和版本");
        }
        Long owner = resources.projectForResource(input.targetType(),input.targetId());
        if (owner != null && owner == 0L) owner = null;
        var project = input.projectId() == null ? owner : input.projectId();
        if (project != null && project <= 0) throw new IllegalArgumentException("执行项目无效");
        if (input.experiment()) {
            if (!Objects.equals(project,owner) || input.executionSource()!=null) {
                throw new IllegalArgumentException("分流实验与执行项目或版本不匹配");
            }
        } else {
            if (input.executionSource()==null || input.versionId()!=null) throw new IllegalArgumentException("请明确选择规则版本");
            input.executionSource().validate(null);
            if (project != null && !definitions.isDefinitionAvailableInProject(input.targetId(),project)) {
                throw new ConsoleAccessDeniedException("规则未关联到该执行项目");
            }
        }
        projects.requirePermission(input.experiment() ? "experiment:view" : "rule:view",project);
        if (input.fileDigest()!=null && !input.fileDigest().isBlank()
                && (!input.batch() || !input.fileDigest().matches("[0-9a-f]{64}"))) {
            throw new IllegalArgumentException("上传文件摘要无效");
        }
        return new TestRunRequest(input.targetType(),input.targetId(),project,input.executionSource(),input.versionId(),
                input.mode(),input.batch(),input.rows(),input.fileDigest(),input.scenarioId(),
                input.expectationJson(),input.expectedResponseJson());
    }

    /** 校验原始资源归属，页面所选作用范围另由分流编译器按新增或编辑校验。 */
    void requirePreview(com.hengshucredit.rule.model.entity.RuleExperiment experiment) {
        actor();
        if (experiment == null) throw new IllegalArgumentException("请提供分流配置");
        if (experiment.getId() != null) resources.require("EXPERIMENT", experiment.getId(), "edit");
    }

    void require(TestRunRequest request, String action) {
        resources.require(request.targetType(),request.targetId(),action);
        String module = request.experiment() ? "experiment" : "rule";
        projects.requirePermission(module + ":" + action, request.projectId());
        if ("submit".equals(action) || "approve".equals(action)) {
            projects.requirePermission("approval:" + action, request.projectId());
            resources.requirePermission(request.targetType(),request.targetId(),"approval:" + action);
        }
    }

    void reviewer(TestRunRequest request) {
        projects.requirePermission("approval:view",request.projectId());
        require(request,"approve");
    }

    String name(TestRunRequest request) {
        return request.experiment() ? experiments.getById(request.targetId()).getExperimentName()
                : definitions.getById(request.targetId()).getRuleName();
    }
}
