package com.hengshucredit.rule.server.service;
import com.hengshucredit.rule.model.entity.*;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class RulePublicationValidatorTest {
    @Test public void previewWithOnlyFieldReferencesNeedsNoPublishedVersionDirectory() {
        var validator = new RulePublicationValidator();
        assertNull(validator.previewCycle(17L, "{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":\"12\"}"));
        assertNotNull(validator.previewCycle(17L, "{invalid"));
    }
    @Test public void finalActivationRechecksCandidateValidity() {
        var validator = new RulePublicationValidator();
        org.springframework.test.util.ReflectionTestUtils.setField(validator, "regressionEvidence", new RuleRegressionEvidenceService() {
            @Override public void requirePublication(RuleRevision revision) { throw new IllegalStateException("修订配置已失效"); }
        });
        assertEquals("修订配置已失效", assertThrows(IllegalStateException.class, () -> validator.validate(new RuleRevision())).getMessage());
    }
    @Test public void changingLatestCanCreateCycleButFixedOldVersionDoesNotFollow() {
        RuleVersionBinding a = binding(1, 10, 1), b1 = binding(2, 20, 1), b2 = binding(3, 20, 2);
        Map<Long, RuleDefinitionVersion> history = new HashMap<>();
        history.put(1L, snapshot(1, "{\"type\":\"rule-call\",\"ruleId\":20}"));
        history.put(2L, snapshot(2, "{}")); history.put(3L, snapshot(3, "{}"));
        RuleRevision candidate = new RuleRevision(); candidate.setDefinitionId(20L); candidate.setPublishMode("NEW");
        candidate.setModelJson("{\"type\":\"rule-call\",\"ruleId\":10}");
        RulePublicationValidator validator = new RulePublicationValidator();
        assertThrows(IllegalStateException.class, () -> validator.validateGraph(candidate, List.of(a,b1,b2), history));
        candidate.setPublishMode("NEW_FIXED");
        assertTrue(validator.validateGraph(candidate, List.of(a,b1,b2), history).isEmpty());
        candidate.setPublishMode("NEW");
        history.get(1L).setModelJson("{\"type\":\"rule-call\",\"ruleId\":20,\"versionMode\":\"FIXED\",\"versionBindingId\":2}");
        validator.validateGraph(candidate, List.of(a,b1,b2), history);
    }
    @Test public void overwrittenLowVersionUsesActualProductionPointerForCycleCheck() {
        var bindings = List.of(binding(1, 10, 1), binding(2, 20, 1), binding(3, 20, 2));
        var history = Map.of(1L, snapshot(1, "{\"type\":\"rule-call\",\"ruleId\":20}"),
                2L, snapshot(2, "{}"), 3L, snapshot(3, "{}"));
        var candidate = new RuleRevision();
        candidate.setDefinitionId(20L);
        candidate.setTargetVersionId(2L);
        candidate.setPublishMode("OVERWRITE");
        candidate.setModelJson("{\"type\":\"rule-call\",\"ruleId\":10}");
        var validator = new RulePublicationValidator();
        assertTrue(validator.validateGraph(candidate, bindings, history).isEmpty());
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "version-test"),
                RulePublished.class);
        var current = new RulePublished();
        current.setDefinitionId(20L);
        current.setVersion(1);
        var mapper = com.hengshucredit.rule.server.mapper.RulePublishedMapper.class;
        org.springframework.test.util.ReflectionTestUtils.setField(validator, "published",
                java.lang.reflect.Proxy.newProxyInstance(mapper.getClassLoader(), new Class<?>[]{mapper},
                        (proxy, method, args) -> List.of(current)));
        assertThrows(IllegalStateException.class, () -> validator.validateGraph(candidate, bindings, history));
    }

    private static RuleVersionBinding binding(long id,long definition,int version) {
        RuleVersionBinding b=new RuleVersionBinding(); b.setId(id);b.setDefinitionId(definition);b.setVersionNo(version);b.setStatus(1);b.setSnapshotId(id);return b;
    }
    private static RuleDefinitionVersion snapshot(long id,String model) {
        RuleDefinitionVersion s=new RuleDefinitionVersion();s.setId(id);s.setModelJson(model);return s;
    }
}
