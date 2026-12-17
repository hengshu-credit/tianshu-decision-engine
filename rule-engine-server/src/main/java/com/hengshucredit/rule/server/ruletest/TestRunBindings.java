package com.hengshucredit.rule.server.ruletest;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.dto.RuleTestExecutionSource;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.server.service.OperandDependencyCollector;
import com.hengshucredit.rule.server.service.RuleTestTargetResolver;

import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/** 控制台测试的子规则绑定。编排配置中显式引用的版本必须与实际调用的制品一致。 */
public final class TestRunBindings {
    private record Scope(Long project,Map<String,String> bindings,java.util.List<Map<String,Object>> routes) {}
    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();
    private TestRunBindings() {}

    /** 未发布目标没有制品摘要，按与发布预检相同的依赖闭包核验来源及函数实现。 */
    static String mutableDigest(com.hengshucredit.rule.server.artifact.RuleDependencyClosureService closures,
                                RuleTestTargetResolver.Target target) {
        String revision = target.identity().getRevisionId();
        var closure = closures.resolve(target.definition().getId(),revision==null ? null : Long.valueOf(revision),target.fields());
        if (closure.hasErrors()) throw new IllegalArgumentException("生产测试依赖检查失败，请核对版本和引用后重新审批");
        return closure.getDependencyDigest();
    }

    static void collect(RuleTestTargetResolver targets, RuleTestTargetResolver.Target parent, RuleTestSchema schema) {
        if (parent.modelJson()==null || parent.modelJson().isBlank()) return;
        for (var ref:OperandDependencyCollector.collectReferences(JSON.parse(parent.modelJson()))) {
            if (!"RULE".equals(ref.getRefType()) || ref.getRefId()==null) continue;
            Long binding = "FIXED".equals(ref.getVersionMode()) ? ref.getVersionBindingId() : null;
            String key = key(ref.getRefId(),binding);
            if (schema.getRuleBindings().containsKey(key)) continue;
            var source = new RuleTestExecutionSource();
            source.setSourceType(binding==null ? "LATEST" : "BUSINESS_VERSION");
            if (binding!=null) source.setSourceId(binding.toString());
            var target = targets.resolve(ref.getRefId(),source,null,null,parent.projectId());
            var identity = target.identity();
            if (identity.getRevisionId()==null || identity.getArtifactDigest()==null) {
                throw new IllegalArgumentException("子规则缺少可核验的发布制品");
            }
            schema.getRuleBindings().put(key,identity.getRevisionId()+":"+identity.getArtifactDigest());
            collect(targets,target,schema);
        }
    }

    private static String key(Long rule,Long binding) {
        return rule + ":" + (binding==null ? "LATEST" : binding);
    }

    static <T> T run(Long project, RuleTestSchema schema, Supplier<T> action) {
        Scope previous = CURRENT.get();
        CURRENT.set(new Scope(project,Map.copyOf(schema.getRuleBindings()),new java.util.ArrayList<>()));
        try { return action.get(); }
        finally { if (previous==null) CURRENT.remove(); else CURRENT.set(previous); }
    }

    public static Long projectOr(Long otherwise) {
        var scope = CURRENT.get();
        return scope==null ? otherwise : scope.project();
    }

    public static boolean active() { return CURRENT.get()!=null; }

    /** 仅消费实际产生的分流条件证据，不再求值，不保存表达式或订单明细。 */
    public static void routeCondition(Long groupId,String name,Object matched) {
        var scope = CURRENT.get();
        if (scope==null || groupId==null) return;
        Map<String,Object> condition = new java.util.LinkedHashMap<>();
        condition.put("conditionId",groupId.toString());
        condition.put("conditionName",name);
        condition.put("matched",matched instanceof Boolean ? matched : null);
        scope.routes().add(condition);
    }

    public static void routeRule(com.hengshucredit.rule.model.dto.RuleResult result) {
        var scope = CURRENT.get();
        if (scope==null) return;
        var route = new java.util.LinkedHashMap<String,Object>();
        route.put("trace",result.getTraces());
        route.put("success",result.isSuccess());
        scope.routes().add(route);
    }

    static java.util.List<Map<String,Object>> routes() {
        return CURRENT.get()==null ? java.util.List.of() : CURRENT.get().routes();
    }

    /** 分流测试组运行于专属线程，必须继承与生产组同一批次的子规则约束。 */
    public static <T> java.util.concurrent.Callable<T> wrap(java.util.concurrent.Callable<T> work) {
        Scope captured = CURRENT.get();
        if (captured==null) return work;
        return () -> {
            Scope previous = CURRENT.get();
            CURRENT.set(new Scope(captured.project(),captured.bindings(),new java.util.ArrayList<>()));
            try { return work.call(); }
            finally { if (previous==null) CURRENT.remove(); else CURRENT.set(previous); }
        };
    }

    /** 对动态脚本中无法由配置确认的子规则调用同样拒绝执行，不能借最新版本绕过审批。 */
    public static void verify(RulePublished rule, Long bindingId) {
        var scope = CURRENT.get();
        if (scope==null) return;
        var expected = scope.bindings().get(key(rule.getDefinitionId(),bindingId));
        if (!Objects.equals(expected,rule.getRevisionId()+":"+rule.getArtifactDigest())) {
            throw new IllegalStateException("子规则未绑定或发布版本已经变化，请重新加载并提交测试");
        }
    }
}
