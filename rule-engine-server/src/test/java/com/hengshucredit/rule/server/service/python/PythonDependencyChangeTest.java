package com.hengshucredit.rule.server.service.python;

import com.alibaba.fastjson.JSONArray;
import com.hengshucredit.rule.server.config.JacksonConfig;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.service.PythonRuntimeFixture;
import com.hengshucredit.rule.server.service.RuleModelService;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class PythonDependencyChangeTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private final String id = "7".repeat(64);
    private final List<String> checks = new ArrayList<>();
    private final RuleModelService models = new RuleModelService() {
        @Override public void requirePythonManagement() { checks.add("management"); }
    };
    private final ConsoleProjectAccess access = new ConsoleProjectAccess() {
        @Override public void requirePermission(String permission, Long owner) {
            checks.add(permission + "/" + owner);
            if ("model:upload".equals(permission) && owner == null) throw new IllegalArgumentException("denied");
        }
    };
    private final PythonEnvironmentRegistry registry = new PythonEnvironmentRegistry(null, access, "") {
        @Override public JSONArray observe(Long owner, JSONArray rows, boolean candidates) { return rows; }
    };

    @Test public void migrationPinsSurviveHttpBindingAndGrpcAndOldWorkersCannotSilentlyIgnoreThem() throws Exception {
        var builder = Jackson2ObjectMapperBuilder.json();
        new JacksonConfig().localDateTimeCustomizer().customize(builder);
        var mapper = builder.build();
        var request = mapper.readValue("""
                {"name":"新节点","projectId":"17","profile":"cpu","requirements":["demo>=1"],
                 "pythonVersion":"3.12.12","lockedDependencies":["demo==1.5","dep==2.0+cpu","tianshu-model==1.0"]}
                """, PythonEnvironmentController.Build.class);
        try (var fixture = new PythonRuntimeFixture(folder.getRoot().toPath())) {
            var controller = new PythonEnvironmentController(fixture.client, access, models, registry);
            assertEquals("build1", controller.build(request).getData().getString("jobId"));
            var actual = fixture.environmentBuild;
            assertEquals("17", actual.getProjectId());
            assertEquals("3.12.12", actual.getPythonVersion());
            assertEquals(List.of("demo>=1"), actual.getRequirementsList());
            assertEquals(List.of("demo==1.5","dep==2.0+cpu","tianshu-model==1.0"), actual.getLockedDependenciesList());
            assertEquals(List.of("management", "model:upload/17"), checks);
            fixture.ignoreLock = true;
            assertThrows(IllegalStateException.class, () -> controller.build(request));
            controller.build(new PythonEnvironmentController.Build("普通",17L,List.of("demo"),"cpu"));
            assertEquals("", fixture.environmentBuild.getPythonVersion());
            assertEquals(0, fixture.environmentBuild.getLockedDependenciesCount());
            fixture.environmentBuild = null;
            for (String invalid : List.of("demo>=1", "demo==1.*", "demo @ https://invalid.example/a.whl", "Demo==2")) {
                var wrong = new PythonEnvironmentController.Build("错误",17L,List.of(),"cpu","3.12.12",List.of("demo==1",invalid));
                assertThrows(IllegalArgumentException.class, () -> controller.build(wrong));
            }
            assertThrows(IllegalArgumentException.class, () -> controller.build(
                    new PythonEnvironmentController.Build("无清单",17L,List.of(),"cpu","3.12.12",null)));
            assertThrows(IllegalArgumentException.class, () -> controller.build(
                    new PythonEnvironmentController.Build("无版本",17L,List.of(),"cpu",null,List.of("demo==1"))));
            assertNull(fixture.environmentBuild);
        }
    }

    @Test public void checksSourceOwnershipAndPermissionsBeforeSubmittingSinglePackage() throws Exception {
        try (var fixture = new PythonRuntimeFixture(folder.getRoot().toPath())) {
            var controller = new PythonEnvironmentController(fixture.client, access, models, registry);
            var change = new PythonEnvironmentController.DependencyChange(17L, "UPGRADE", "example", "2.1", null);
            fixture.catalogRows = List.of(Map.of("id", id));
            assertThrows(IllegalArgumentException.class, () -> controller.changeDependency(id, change));
            assertNull(fixture.dependency);
            var global = new PythonEnvironmentController.DependencyChange(null, "REMOVE", "example", null, null);
            assertEquals("denied", assertThrows(IllegalArgumentException.class,
                    () -> controller.changeDependency(id, global)).getMessage());
            assertNull(fixture.dependency);
            checks.clear();
            fixture.catalogRows = List.of(Map.of("id", id, "projectId", 17));
            assertEquals("job1", controller.changeDependency(id, change).getData().getString("jobId"));
            assertEquals(List.of("management", "model:upload/17", "model:view/17"), checks);
            assertEquals("17", fixture.dependency.getProjectId());
            assertEquals(id, fixture.dependency.getSourceId());
            assertEquals("UPGRADE", fixture.dependency.getOperation());
            assertEquals("example", fixture.dependency.getPackageName());
            assertEquals("2.1", fixture.dependency.getVersion());
            var lines = List.of("# 项目依赖", "packaging==24.2", "numpy>=2,<3");
            controller.changeDependency(id, new PythonEnvironmentController.DependencyChange(17L, "ADD", null, null, lines));
            assertEquals(lines, fixture.dependency.getRequirementsList());
            assertEquals("ADD", fixture.dependency.getOperation());
        }
    }
}
