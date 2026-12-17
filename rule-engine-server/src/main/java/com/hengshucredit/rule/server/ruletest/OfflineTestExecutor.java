package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.model.dto.RuleTraceFrame;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.server.service.RuleExecuteService;
import com.hengshucredit.rule.server.service.RuleFieldAnalyzer;
import com.hengshucredit.rule.server.service.RuleTestTargetResolver;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 消费已校验的单行样本。追踪号只作为本笔身份，不凭追踪号寻找历史或恢复生产请求。 */
@Service
public class OfflineTestExecutor {
    private final RuleExecuteService rules;
    private static final ThreadLocal<Consumer<RuleTraceFrame>> BATCH_TRACE = new ThreadLocal<>();

    public OfflineTestExecutor(RuleExecuteService rules) {
        this.rules = rules;
    }

    /** 同步消费一笔订单的真实追踪帧，仅在批量统计期间开启，离开作用域即释放。 */
    public static <T> T withBatchTrace(Consumer<RuleTraceFrame> observer, Supplier<T> action) {
        var previous = BATCH_TRACE.get();
        BATCH_TRACE.set(observer);
        try {
            return action.get();
        } finally {
            if (previous == null) BATCH_TRACE.remove();
            else BATCH_TRACE.set(previous);
        }
    }

    public RuleResult execute(RuleTestTargetResolver.Target target, Map<String, Object> row,
                              RuleTestSchema schema, boolean batch) {
        if (!(row.get("trace_id") instanceof String trace) || trace.isBlank() || !trace.equals(trace.strip())) {
            throw new IllegalArgumentException("trace_id 必须为非空文本且无首尾空白");
        }
        var observer = batch && target.definition().getId() != null ? BATCH_TRACE.get() : null;
        RuleResult result = rules.executeOfflineTarget(target, row, schema, trace,
                TestRunDataService.businessTime(row.get("create_time")), !batch || observer != null);
        if (observer != null) {
            var frames = result.getTraces();
            result.setTraces(null);
            if (frames != null) for (Object frame : frames) {
                if (frame instanceof RuleTraceFrame root) observer.accept(root);
            }
        }
        return result;
    }

    /** 内联分组条件与独立条件规则使用相同的函数白名单、来源隔离和订单时钟。 */
    public Object evaluateCondition(Long projectId, String script, Map<String, Object> row, RuleTestSchema schema) {
        var definition = new RuleDefinition();
        definition.setProjectId(projectId);
        definition.setModelType("SCRIPT");
        var target = new RuleTestTargetResolver.Target(definition, projectId, "{}", "SCRIPT", script,
                new RuleFieldAnalyzer.ResolvedFields(List.of(), List.of()), null, null, null);
        var result = execute(target, row, schema, true);
        if (!result.isSuccess()) throw new IllegalArgumentException("分流条件执行失败：" + result.getErrorMessage());
        return result.getResult();
    }
}
