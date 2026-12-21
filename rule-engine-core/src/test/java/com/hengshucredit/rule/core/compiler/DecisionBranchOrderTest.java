package com.hengshucredit.rule.core.compiler;

import com.hengshucredit.rule.core.engine.QLExpressEngine;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class DecisionBranchOrderTest {
    @Test public void defaultFirstInStorageAndPriorityStillRunsLast() {
        String graph = """
                {"nodes":[{"id":"start","type":"start"},{"id":"gate","type":"decision"},
                  {"id":"fallback","type":"task","actionData":[{"type":"assign","target":"outcome","value":"0"}]},
                  {"id":"first","type":"task","actionData":[{"type":"assign","target":"outcome","value":"1"}]},
                  {"id":"second","type":"task","actionData":[{"type":"assign","target":"outcome","value":"2"}]},
                  {"id":"e0","type":"end"},{"id":"e1","type":"end"},{"id":"e2","type":"end"}],
                 "edges":[{"source":"start","target":"gate"},
                  {"source":"gate","target":"fallback","priority":1},
                  {"source":"gate","target":"first","priority":20,"conditionExpression":"score >= 1"},
                  {"source":"gate","target":"second","priority":10,"conditionExpression":"score >= 2"},
                  {"source":"first","target":"e1"},{"source":"second","target":"e2"},{"source":"fallback","target":"e0"}]}
                """;
        for (RuleCompiler compiler : List.of(new DecisionFlowCompiler(),new DecisionTreeCompiler())) {
            var compiled = compiler.compile(graph);
            assertTrue(compiled.getErrorMessage(),compiled.isSuccess());
            for (int score=0; score<=2; score++) assertChoice(compiled,score,score);
            assertChoice(compiler.compile(graph.replace("\"priority\":20","\"priority\":10")),2,1);
        }
    }

    private void assertChoice(CompileResult compiled,int score,int expected) {
        assertTrue(compiled.getErrorMessage(),compiled.isSuccess());
        var result = new QLExpressEngine().execute(compiled.getCompiledScript(),new HashMap<>(Map.of("score",score)));
        assertTrue(result.getErrorMessage(),result.isSuccess());
        assertEquals(expected,((Number)((Map<?,?>)result.getResult()).get("outcome")).intValue());
    }
}
