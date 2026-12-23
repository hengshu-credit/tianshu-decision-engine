package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.model.entity.GovernedResource;
import com.hengshucredit.rule.server.mapper.GovernanceDependencySnapshotMapper;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import static org.junit.Assert.*;

public class LatestDependencyServiceTest {
    private GovernedResource row(String type, long id) {
        var resource = new GovernedResource();
        resource.setResourceType(type);
        resource.setResourceId(id);
        return resource;
    }

    private LatestDependencyService graph(Map<String, List<GovernedResource>> edges) {
        var service = new LatestDependencyService();
        var mapper = GovernanceDependencySnapshotMapper.class;
        ReflectionTestUtils.setField(service, "dependencies", Proxy.newProxyInstance(mapper.getClassLoader(),
                new Class<?>[]{mapper}, (proxy, method, args) -> edges.getOrDefault(args[0] + ":" + args[1], List.of())));
        return service;
    }

    @Test public void sameIdDifferentTypesAndConvergingPathsRefreshOnceInDependencyOrder() {
        var model = row("MODEL", 7);
        var rule = row("RULE", 7);
        var experiment = row("EXPERIMENT", 9);
        var graph = graph(Map.of("VARIABLE:7", List.of(rule, model, rule), "MODEL:7", List.of(rule, experiment),
                "RULE:7", List.of(experiment)));
        assertEquals(List.of(model, rule, experiment), graph.orderedConsumers("VARIABLE", 7L));
    }

    @Test public void cyclesIncludingOrBelowRootAreBlocked() {
        var a = row("RULE", 1);
        var b = row("RULE", 2);
        var graph = graph(Map.of("MODEL:1", List.of(a), "RULE:1", List.of(b), "RULE:2", List.of(a)));
        assertThrows(IllegalArgumentException.class, () -> graph.orderedConsumers("RULE", 1L));
        assertThrows(IllegalArgumentException.class, () -> graph.orderedConsumers("MODEL", 1L));
    }
}
