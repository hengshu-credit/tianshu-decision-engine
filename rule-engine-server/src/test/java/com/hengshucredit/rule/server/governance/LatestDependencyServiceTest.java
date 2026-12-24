package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.server.mapper.GovernanceDependencySnapshotMapper.ConsumerVersion;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import com.hengshucredit.rule.server.mapper.GovernanceDependencySnapshotMapper;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import static org.junit.Assert.*;

public class LatestDependencyServiceTest {
    private ConsumerVersion row(String type, long id) {
        return new ConsumerVersion(type, id, 1, id, true);
    }

    private LatestDependencyService graph(Map<String, List<ConsumerVersion>> edges) {
        var service = new LatestDependencyService();
        var mapper = GovernanceDependencySnapshotMapper.class;
        ReflectionTestUtils.setField(service, "dependencies", Proxy.newProxyInstance(mapper.getClassLoader(),
                new Class<?>[]{mapper}, (proxy, method, args) -> edges.getOrDefault(args[0] + ":" + args[1], List.of())));
        return service;
    }

    @Test public void completedListOperationsAreNotRuntimeConsumers() {
        var var1 = row("VARIABLE",21);
        var rule = row("RULE",22);
        var service = graph(Map.of("LIST_LIBRARY:8",List.of(row("LIST_RECORD_BATCH",17),var1),"VARIABLE:21",List.of(rule)));
        assertEquals(List.of(var1,rule),service.orderedConsumers("LIST_LIBRARY",8L,null,true));
    }

    @Test public void replacementNeedsUniqueBusinessReferenceAndFileContract() {
        var old = ResourceSnapshot.ofJson("""
                {"outputFields":[{"id":7,"refType":"VARIABLE","varId":11,"fieldName":"score","fieldType":"DOUBLE"}]}
                """);
        String slot = """
                {"refType":"VARIABLE","varId":11,"fieldName":"score","fieldType":"DOUBLE"}
                """;
        var selected=List.of(new DependencyVersionSelection("MODEL_OUTPUT",7L,"BUSINESS_VERSION",88L));
        LatestDependencyService.checkReferencedFields("MODEL",old,ResourceSnapshot.ofJson("{\"outputFields\":["+slot+"]}"),selected);
        for (var different : List.of(slot.replace("11","12"),slot.replace("score","other"),
                slot.replace("DOUBLE","STRING"),slot.replace("VARIABLE","DATA_OBJECT"),slot+","+slot))
            assertThrows(IllegalArgumentException.class,()->LatestDependencyService.checkReferencedFields("MODEL",old,
                    ResourceSnapshot.ofJson("{\"outputFields\":["+different+"]}"),selected));
    }

    @Test public void sameIdDifferentTypesAndConvergingPathsRefreshOnceInDependencyOrder() {
        var model = row("MODEL", 7);
        var rule = row("RULE", 7);
        var experiment = row("EXPERIMENT", 9);
        var graph = graph(Map.of("VARIABLE:7", List.of(rule, model, rule), "MODEL:7", List.of(rule, experiment),
                "RULE:7", List.of(experiment)));
        assertEquals(List.of(model, rule, experiment), graph.orderedConsumers("VARIABLE", 7L, null, true));
    }

    @Test public void followsBothBusinessLinesButOnlyLatestLineHasDynamicChildren() {
        var service = new LatestDependencyService();
        var mapper = GovernanceDependencySnapshotMapper.class;
        var one = new ConsumerVersion("RULE", 10L, 1, 101L, false);
        var two = new ConsumerVersion("RULE", 10L, 2, 102L, true);
        var fixed = row("EXPERIMENT", 21);
        var dynamic = row("EXPERIMENT", 22);
        var calls = new java.util.ArrayList<String>();
        ReflectionTestUtils.setField(service, "dependencies", Proxy.newProxyInstance(mapper.getClassLoader(),
                new Class<?>[]{mapper}, (proxy, method, args) -> {
                    String line = args[0] + ":" + args[1] + ":" + args[2] + ":" + args[3];
                    calls.add(line);
                    return switch (line) {
                        case "MODEL:7:4:false" -> List.of(one, two);
                        case "RULE:10:1:false" -> List.of(fixed);
                        case "RULE:10:2:true" -> List.of(dynamic);
                        default -> List.of();
                    };
                }));
        assertEquals(List.of(one, two, fixed, dynamic), service.orderedConsumers("MODEL", 7L, 4, false));
        assertEquals(5, calls.size());
        assertFalse(calls.contains("RULE:10:1:true"));
    }

    @Test public void functionContractUsesParameterNamesTypesAndOrderNotFormatting() {
        var before = ResourceSnapshot.ofJson("""
                {"returnType":"NUMBER","paramsJson":[{"name":"amount","type":"NUMBER","label":"旧说明"}]}
                """);
        LatestDependencyService.checkContract("FUNCTION", before, ResourceSnapshot.ofJson("""
                {"returnType":"NUMBER","paramsJson":[{"type":"NUMBER","name":"amount","label":"新说明"}]}
                """));
        assertThrows(IllegalArgumentException.class, () -> LatestDependencyService.checkContract("FUNCTION", before,
                ResourceSnapshot.ofJson("""
                        {"returnType":"NUMBER","paramsJson":[{"name":"amount","type":"STRING"}]}
                        """)));
    }

    @Test public void rejectsIncompatibleFieldsByIdWithoutBlockingUnrelatedChanges() {
        var before = ResourceSnapshot.ofJson("{\"outputFields\":[{\"id\":7,\"fieldType\":\"NUMBER\"},{\"id\":9}]}");
        var selected = new DependencyVersionSelection("MODEL_OUTPUT", 7L, "BUSINESS_VERSION", 88L);
        LatestDependencyService.checkReferencedFields("MODEL", before,
                ResourceSnapshot.ofJson("{\"outputFields\":[{\"id\":\"7\",\"fieldType\":\"NUMBER\"}]}"), List.of(selected));
        for (var replacement : List.of("{\"id\":9,\"fieldType\":\"NUMBER\"}", "{\"id\":7,\"fieldType\":\"STRING\"}"))
            assertThrows(IllegalArgumentException.class, () -> LatestDependencyService.checkReferencedFields("MODEL", before,
                    ResourceSnapshot.ofJson("{\"outputFields\":[" + replacement + "]}"), List.of(selected)));
        var tree = ResourceSnapshot.ofJson("{\"fields\":[{\"id\":1},{\"id\":2,\"parentFieldId\":1}]}");
        assertThrows(IllegalArgumentException.class, () -> LatestDependencyService.checkReferencedFields("DATA_OBJECT", tree,
                ResourceSnapshot.ofJson("{\"fields\":[{\"id\":1}]}"),
                List.of(new DependencyVersionSelection("DATA_OBJECT", 1L, "BUSINESS_VERSION", 91L))));
    }

    @Test public void onlyMatchingBusinessReferenceCanCloseAnOverwriteCycle() {
        var target = new GovernedResourceVersion();
        target.setResourceType("VARIABLE"); target.setResourceId(7L);
        target.setVersionNo(9); target.setBusinessVersion(1); target.setSnapshotJson("{\"varType\":\"NUMBER\"}");
        var consumer = new ConsumerVersion("MODEL", 5L, 2, 30L, false);
        var service = graph(Map.of("VARIABLE:7", List.of(consumer)));
        for (var source : List.of("BUSINESS_VERSION", "SNAPSHOT")) {
            var ref = new GovernancePreflightReport.ResolvedDependency("MODEL", 5L, 30L, 2, "$.refId", "REFERENCES",
                    true, "RESOLVED", "digest", null, null, new DependencyVersionSelection("MODEL", 5L, source, 28L));
            var report = new GovernancePreflightReport(true, List.of(), List.of(), List.of(ref), "digest");
            var error = assertThrows(IllegalArgumentException.class, () -> service.validateOverwrite(target, false,
                    ResourceSnapshot.ofJson("{\"varType\":\"STRING\"}"), report));
            assertTrue(error.getMessage(), error.getMessage().contains("BUSINESS_VERSION".equals(source) ? "循环引用" : "字段类型"));
        }
    }

    @Test public void cyclesIncludingOrBelowRootAreBlocked() {
        var a = row("RULE", 1);
        var b = row("RULE", 2);
        var graph = graph(Map.of("MODEL:1", List.of(a), "RULE:1", List.of(b), "RULE:2", List.of(a)));
        assertThrows(IllegalArgumentException.class, () -> graph.orderedConsumers("RULE", 1L, null, true));
        assertThrows(IllegalArgumentException.class, () -> graph.orderedConsumers("MODEL", 1L, null, true));
    }
}
