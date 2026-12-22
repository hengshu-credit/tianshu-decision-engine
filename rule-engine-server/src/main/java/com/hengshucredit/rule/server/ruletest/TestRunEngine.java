package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.model.dto.*;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.model.entity.RuleExperiment;
import com.hengshucredit.rule.server.service.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;

/** 接收经过权限、字段与审批校验的一行输入。只读试算不写回归发布证据。 */
@Service
@RequiredArgsConstructor
class TestRunEngine {
    private final RuleTestTargetResolver targets;
    private final RuleExecuteService rules;
    private final RuleExperimentService experiments;
    private final OfflineTestExecutor offline;
    private final RuleTestExpectationService expectations;
    private final RuleScenarioRunner scenarios;
    private final RuleApiDocScenarioService cases;
    private final com.hengshucredit.rule.server.artifact.RuleDependencyClosureService closures;

    ApiScenarioExecutionResponse execute(TestRunRequest request,RuleTestSchema schema,Map<String,Object> row,
                                         TestRunController.Execute command) {
        return TestRunBindings.run(request.projectId(),schema,() -> request.offline()
                ? ModelFileStore.localOnly(() -> run(request,schema,row,command,null))
                : run(request,schema,row,command,null));
    }

    ApiScenarioExecutionResponse single(TestRunRequest request, RuleTestSchema schema, TestRunController.Execute command,
                                        Map<String,Object> view) {
        var row = request.rows().get(0);
        return request.offline() ? execute(request,schema,row,command) : TestRunBindings.run(request.projectId(),schema,
                () -> run(request,schema,row,command,view));
    }

    private ApiScenarioExecutionResponse run(TestRunRequest request,RuleTestSchema schema,Map<String,Object> row,
                                             TestRunController.Execute command, Map<String,Object> view) {
        RuleResult result;
        if (request.experiment()) {
            result = experiment(request,schema,row,view,null);
            if (request.batch() && !TestRunBindings.routes().isEmpty()) {
                List<Object> frames = new ArrayList<>();
                for (var item : TestRunBindings.routes()) {
                    List<Object> children = new ArrayList<>();
                    if (item.get("trace") instanceof List<?> events) children.addAll(events);
                    var frame = groupTrace(request,schema,null,null,null,"ROUTE",
                            !Boolean.FALSE.equals(item.get("success")),children);
                    if (item.containsKey("conditionId")) frame.put("condition",item);
                    frames.add(frame);
                }
                if (result.getTraces()!=null) frames.addAll(result.getTraces());
                result.setTraces(frames);
            }
        } else {
            var target = targets.resolve(request.targetId(),request.executionSource(),null,null,request.projectId());
            if (!Objects.equals(schema.getExecutionIdentity(),target.identity())) {
                throw new IllegalStateException("执行的规则版本已变化，请重新选择");
            }
            if (!request.offline() && target.snapshot()==null && !Objects.equals(
                    schema.getRuleBindings().get("DEPENDENCIES"),TestRunBindings.mutableDigest(closures,target))) {
                throw new IllegalStateException("已审批的规则依赖发生变化，请重新提交审批");
            }
            if (!request.offline() && command!=null && request.scenarioId()!=null) {
                var stored = cases.getForExecution(request.targetId(),request.scenarioId());
                return scenarios.approved(target,row,stored,request.expectationJson(),request.expectedResponseJson());
            }
            result = request.offline() ? offline.execute(target,row,schema,request.batch())
                    : rules.testExecuteTarget(target,row);
        }
        if (command == null) return new ApiScenarioExecutionResponse(result,null,null);
        String json = expectations.writeExecutionSnapshot(result);
        return new ApiScenarioExecutionResponse(result,json,expectations.evaluate(
                request.offline() ? command.expectationJson() : request.expectationJson(),
                request.offline() ? command.expectedResponseJson() : request.expectedResponseJson(),
                json,schema.getOutputs()));
    }

    Map<String,Object> previewExperiment(RuleExperiment preview, TestRunRequest request, RuleTestSchema schema) {
        if (!request.offline() || !request.experiment() || request.batch()) throw new IllegalArgumentException("实验预览仅支持离线单笔测试");
        return TestRunBindings.run(request.projectId(), schema, () -> {
            var view = new LinkedHashMap<String,Object>();
            var result = experiment(request, schema, request.rows().get(0), view, preview);
            view.put("results", List.of(result));
            return view;
        });
    }

    private RuleResult experiment(TestRunRequest request, RuleTestSchema schema, Map<String,Object> row,
                                  Map<String,Object> view, RuleExperiment preview) {
        var result = new RuleResult();
        if (request.offline()) {
            List<Object> branches = new ArrayList<>();
            var configuration = preview == null ? experiments.offlineConfiguration(request.targetId(),request.versionId()) : preview;
            var choice = experiments.selectOfflineRule(configuration,row,schema,
                    offline, route -> {
                        List<Object> routeFrames = new ArrayList<>();
                        var routed = OfflineTestExecutor.withBatchTrace(routeFrames::add,
                                () -> offline.execute(target(route,request.projectId()),row,schema,true));
                        branches.add(groupTrace(request,schema,route.getDefinitionId(),"条件规则",null,
                                "ROUTE",routed.isSuccess(),routeFrames));
                        if (!routed.isSuccess()) throw new IllegalArgumentException(routed.getErrorMessage());
                        return routed.getResult();
                    });
            if (choice == null) {
                if (request.batch() && !branches.isEmpty()) result.setTraces(branches);
                result.setTraceId((String)row.get("trace_id"));
                result.setExecutionStatus("NO_ROUTE");
                result.setErrorMessage("无可用的分流判断，未执行分组规则");
            } else {
                if (view != null) {
                    view.put("groupCode", choice.group().getGroupCode());
                    view.put("groupName", choice.group().getGroupName());
                    view.put("ruleVersion", choice.rule().getVersion());
                }
                var selected = target(choice.rule(),request.projectId());
                if (request.batch()) {
                    List<Object> frames = new ArrayList<>();
                    result = OfflineTestExecutor.withBatchTrace(frames::add,
                            () -> offline.execute(selected,row,schema,true));
                    var group = choice.group();
                    branches.add(groupTrace(request,schema,group.getId(),group.getGroupName(),
                            group.getTrafficRatio(),"PRODUCTION",result.isSuccess(),frames));
                    result.setTraces(branches);
                } else {
                    result = offline.execute(selected,row,schema,false);
                }
            }
        } else {
            var execution = experiments.executeApprovedTest(request.targetId(),request.versionId(),row,
                    schema.getExecutionIdentity().getModelDigest());
            if (view != null) view.put("experimentResult",execution);
            var group = execution.getProductionGroup();
            result.setTraceId(execution.getExperimentTraceId());
            if (!execution.isSuccess()) {
                result.setPlatformCode(execution.getPlatformCode());
                if (execution.platformStatus()==com.hengshucredit.rule.model.PlatformCode.EXECUTION_UNKNOWN) {
                    result.setExecutionStatus("UNKNOWN");
                } else if (group!=null && group.waitsForSource()) {
                    result.setExecutionStatus("WAITING_EXTERNAL");
                }
            }
            result.setSuccess(execution.isSuccess());
            result.setErrorMessage(execution.getErrorMessage());
            result.setExecuteTimeMs(execution.getExecuteTimeMs());
            if (group != null) {
                result.setResult(group.getResult());
                result.setTraces(group.getTraces());
                if (request.batch()) {
                    var groups = new ArrayList<RuleExperimentGroupResult>();
                    groups.add(group);
                    groups.addAll(execution.getTestGroups());
                    List<Object> frames = new ArrayList<>();
                    for (var executed : groups) {
                        if (executed.isSkipped()) continue;
                        frames.add(groupTrace(request,schema,executed.groupId(),executed.getGroupName(),
                                executed.ratio(),executed.getStage(),executed.isSuccess(),executed.getTraces()));
                    }
                    result.setTraces(frames);
                }
            }
        }
        result.setExecutionIdentity(schema.getExecutionIdentity());
        return result;
    }

    private Map<String,Object> groupTrace(TestRunRequest request, RuleTestSchema schema, Long groupId, String name,
                                          Number ratio,String stage,boolean success,List<Object> children) {
        Map<String,Object> group = new LinkedHashMap<>();
        group.put("traceKind","EXPERIMENT");
        group.put("experimentId",request.targetId());
        group.put("groupId",groupId);
        group.put("groupName",name);
        group.put("ratio",ratio);
        group.put("stage",stage);
        group.put("configDigest",schema.getExecutionIdentity().getModelDigest());
        group.put("children",children);
        group.put("status",success ? "SUCCESS" : "FAILED");
        return group;
    }

    /** 只运行当次组绑定的不可变修订，不重新选择最新发布版本。 */
    private RuleTestTargetResolver.Target target(RulePublished rule, Long project) {
        if (rule.getRevisionId()==null) throw new IllegalArgumentException("分组规则没有可验证的发布修订");
        var source = new RuleTestExecutionSource();
        source.setSourceType("REVISION");
        source.setSourceId(rule.getRevisionId().toString());
        return targets.resolve(rule.getDefinitionId(),source,null,null,project);
    }
}
