package com.hengshucredit.rule.server.ai;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.server.mapper.RuleDefinitionMapper;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;

import static com.hengshucredit.rule.server.ai.EngineGuide.JSON;
import static org.junit.Assert.*;

public class AiRuleFactsTest {
    private static <T> T mapper(Class<T> type, BiFunction<String,Object,Object> invocation) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> invocation.apply(method.getName(), args[0])));
    }

    @Test public void exactProjectCodeIsRecheckedAndNeverTakenFromModelClaims() {
        var count = new AtomicLong();
        var access = new ConsoleProjectAccess() {
            @Override public void requireProject(Long id) {
                if (id != 7) throw new IllegalArgumentException("forbidden");
            }
            @Override public void requirePermission(String code, Long id) {
                assertEquals("rule:view", code);
                assertEquals(Long.valueOf(7), id);
            }
        };
        var rules = mapper(RuleDefinitionMapper.class, (method, arg) -> {
            assertEquals("selectCount",method);
            var query = (QueryWrapper<?>)arg;
            assertTrue(query.getSqlSegment().contains("project_id ="));
            assertTrue(query.getSqlSegment().contains("rule_code ="));
            assertEquals(Set.of(7L,"Score_%"), Set.copyOf(query.getParamNameValuePairs().values()));
            return count.get();
        });
        var service = new AiRuleFacts(rules,null,access,null);
        var request = JSON.createObjectNode().put("projectId","7").put("ruleCode","Score_%");
        var result = JSON.createObjectNode();
        service.attach(result, "prepare_rule", request);
        assertEquals(0,result.at("/ruleFacts/projectRuleCodeMatches").asLong(-1));
        assertFalse(result.has("blocked"));
        count.incrementAndGet();
        var duplicate = JSON.createObjectNode();
        service.attach(duplicate,"prepare_rule",request);
        assertEquals(1,duplicate.at("/ruleFacts/projectRuleCodeMatches").asLong());
        assertTrue(duplicate.has("blocked"));
        assertThrows(IllegalArgumentException.class, () -> service.attach(JSON.createObjectNode(),
                "prepare_rule", request.put("projectId","8")));
    }

    @Test public void firstDraftUsesStoredOwnerAndRevisionCountAndOmitsContent() {
        var rule = new RuleDefinition();
        rule.setId(25L);
        rule.setProjectId(7L);
        rule.setRuleCode("First");
        rule.setModelType("SCORE_ADV");
        rule.setDescription("private");
        var count = new AtomicLong();
        var revisions = mapper(RuleRevisionMapper.class, (method, arg) -> {
            if ("selectCount".equals(method)) {
                var query = (QueryWrapper<?>)arg;
                assertTrue(query.getSqlSegment().contains("definition_id ="));
                assertEquals(Set.of(25L), Set.copyOf(query.getParamNameValuePairs().values()));
                return count.get();
            }
            var row = new RuleRevision();
            row.setDefinitionId(26L);
            return row;
        });
        var resources = new ConsoleResourceAccess(null,null,null) {
            @Override public void require(String type,Long id,String action) {
                assertEquals("RULE",type);
                assertEquals(Long.valueOf(25),id);
                assertEquals("view",action);
            }
        };
        var service = new AiRuleFacts(mapper(RuleDefinitionMapper.class,(m,id) -> rule),revisions,null,resources);
        var request = JSON.createObjectNode().put("ruleId","25").put("modelJson","private");
        var first = JSON.createObjectNode();
        service.attach(first,"prepare_initial_design",request);
        assertEquals("7",first.at("/ruleFacts/projectId").asText());
        assertEquals("First",first.at("/ruleFacts/ruleCode").asText());
        assertEquals(0,first.at("/ruleFacts/revisionCount").asLong(-1));
        assertFalse(first.toString().contains("private"));
        assertFalse(first.has("blocked"));
        count.incrementAndGet();
        var retry = JSON.createObjectNode();
        service.attach(retry,"prepare_initial_design",request);
        assertTrue(retry.has("blocked"));
        assertThrows(EngineGuide.ArgumentError.class, () -> service.attach(JSON.createObjectNode(),
                "prepare_design",request.put("revisionId","19")));
    }
}
