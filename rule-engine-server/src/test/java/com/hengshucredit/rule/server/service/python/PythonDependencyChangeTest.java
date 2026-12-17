package com.hengshucredit.rule.server.service.python;

import com.alibaba.fastjson.JSONArray;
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
