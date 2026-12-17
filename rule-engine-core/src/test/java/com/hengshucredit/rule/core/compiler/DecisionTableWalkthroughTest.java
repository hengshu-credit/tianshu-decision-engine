package com.hengshucredit.rule.core.compiler;

import com.hengshucredit.rule.core.engine.QLExpressEngine;
import com.hengshucredit.rule.model.dto.RuleResult;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

/**
 * 交接示例。只使用内存中的决策表和输入，即可单步检查从画布引用到业务结果的完整计算。
 * 运行方法见 docs/source-guide.md。本例不涉及项目权限、审批和外数调用。
 */
public class DecisionTableWalkthroughTest {
    // 画布保留旧编码。左、右操作数故意使用相同数字 ID，分别指向变量和常量。
    private static final String TABLE = """
            {
              "hitPolicy": "FIRST",
              "rules": [{
                "conditionRoot": {
                  "type": "leaf",
                  "leftOperand":  {"kind":"REFERENCE","refType":"VARIABLE","refId":17,"code":"oldScore","valueType":"NUMBER"},
                  "operator": ">=",
                  "rightOperand": {"kind":"REFERENCE","refType":"CONSTANT","refId":17,"code":"cutoff","valueType":"NUMBER"}
                },
                "actions": [{
                  "targetOperand": {"kind":"REFERENCE","refType":"VARIABLE","refId":18,"code":"decision"},
                  "valueOperand":  {"kind":"LITERAL","valueType":"STRING","value":"PASS"}
                }]
              }]
            }
            """;

    @Test
    public void resolvesRenamedInputAndReusesScriptAcrossTheThreshold() {
        // 正常运行时由 RuleCompileService 组装元数据。这里直接给出同一项目的字段和常量。
        VarContext references = new VarContext(Map.of(), Map.of(),
                Map.of("VARIABLE:17", "creditScore", "VARIABLE:18", "decision"),
                Map.of(17L, "600"));
        CompileResult compiled = new DecisionTableCompiler().compile(TABLE, references);
        assertTrue(compiled.getErrorMessage(), compiled.isSuccess());

        // 两次执行复用同一引擎准备的句柄，每次传独立输入。未命中仍要返回声明的输出键。
        QLExpressEngine engine = new QLExpressEngine();
        QLExpressEngine.PreparedScript prepared = engine.prepare(compiled.getCompiledScript());
        assertEquals("PASS", decision(engine, prepared, 600));
        assertNull(decision(engine, prepared, 599));
    }

    @Test
    public void failsWhenOnlyTheOldCodeAndTheOtherResourceTypeStillExist() {
        // 即使另一个变量仍叫 oldScore、常量 17 也存在，都不能代替已经移除的 VARIABLE:17。
        VarContext references = new VarContext(Map.of(), Map.of(),
                Map.of("VARIABLE:19", "oldScore", "VARIABLE:18", "decision"),
                Map.of(17L, "600"));
        CompileResult compiled = new DecisionTableCompiler().compile(TABLE, references);
        assertFalse(compiled.isSuccess());
        assertTrue(compiled.getErrorMessage(), compiled.getErrorMessage().contains("VARIABLE:17"));
    }

    private Object decision(QLExpressEngine engine, QLExpressEngine.PreparedScript prepared, int score) {
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("creditScore", score);
        RuleResult execution = engine.execute(prepared, inputs, false);
        assertTrue(execution.getErrorMessage(), execution.isSuccess());
        Map<?, ?> outputs = (Map<?, ?>) execution.getResult();
        assertEquals(Set.of("decision"), outputs.keySet());
        return outputs.get("decision");
    }
}
