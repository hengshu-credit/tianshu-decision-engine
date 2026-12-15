package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.hengshucredit.rule.model.entity.GovernanceDependencySnapshot;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.controller.mgmt.ExternalDatasourceController;
import com.hengshucredit.rule.server.governance.GovernanceSecretCodec;
import com.hengshucredit.rule.server.governance.ResourceSnapshot;
import com.hengshucredit.rule.server.mapper.GovernanceDependencySnapshotMapper;
import com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalDatasourceMapper;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import com.hengshucredit.rule.server.security.RequirePermission;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.Before;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

public class DatasourceAuthPreviewServiceTest {
    private final DatasourceAuthPreviewService service = new DatasourceAuthPreviewService();
    private final RuleExternalDatasource current = new RuleExternalDatasource();
    private final List<String> checks = new ArrayList<>();

    @Before public void setup() {
        current.setId(21L);
        current.setDatasourceName("当前来源");
        ReflectionTestUtils.setField(service, "access", new ConsoleResourceAccess(null, null, null) {
            @Override public void require(String type, Long id, String action) { checks.add(type + "/" + id + "/" + action); }
            @Override public void requireGovernancePermission(Long id, String permission) { checks.add("request/" + id + "/" + permission); }
        });
        ReflectionTestUtils.setField(service, "datasources", mapper(RuleExternalDatasourceMapper.class, "selectById", key -> {
            assertEquals(21L, key);
            return current;
        }));
    }

    @Test public void publicEndpointDoesNotReturnCredentialsSamplesOrScripts() throws Exception {
        current.setAuthType("TOKEN_API");
        current.setBaseUrl("https://user:private-password@example.test/?key=private-key");
        current.setAuthConfig("""
            {"tokenUrl":"/oauth/token?client=private-param","tokenPath":"body.access_token",
            "headers":{"Authorization":{"kind":"LITERAL","value":"private-header"}},
            "body":{"client_secret":{"kind":"LITERAL","value":"private-value"}},
            "responseSample":{"token":"private-token"},"tokenPrefix":"private-prefix",
            "tokenResponseScript":"return 'private-code'","scriptVariables":[{"name":"signature","value":{"kind":"LITERAL","value":"private-script"}}]}
            """);
        var controller = new ExternalDatasourceController();
        assertEquals("datasource:view", controller.getClass().getMethod("previewDatasourceAuth", Long.class, Long.class, Long.class)
                .getAnnotation(RequirePermission.class).value());
        ReflectionTestUtils.setField(controller, "authPreview", service);
        var content = MockMvcBuilders.standaloneSetup(controller).build()
                .perform(get("/api/rule/datasource/21/auth-preview")).andReturn().getResponse().getContentAsString();
        assertTrue(content.contains("body.access_token"));
        assertTrue(content.contains("https://example.test/"));
        assertTrue(content.contains("body.client_secret"));
        assertTrue(content.contains("scriptVariables.signature"));
        assertTrue(content.contains("CURRENT"));
        assertFalse(content.contains("private-"));
        assertEquals(List.of("EXTERNAL_DATASOURCE/21/view"), checks);
    }

    @Test public void versionAndRequestFollowOnlyDirectDependencyAndNeverSubstituteMissingRevision() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "auth-preview"), GovernanceDependencySnapshot.class);
        var link = new GovernanceDependencySnapshot();
        link.setSourceResourceId(42L);
        link.setTargetVersionId(701L);
        link.setResolutionStatus("RESOLVED");
        link.setTargetDigest("frozen");
        ReflectionTestUtils.setField(service, "dependencies", mapper(GovernanceDependencySnapshotMapper.class, "selectOne", arg -> {
            var query = (LambdaQueryWrapper<?>) arg;
            var sql = query.getSqlSegment();
            var values = query.getParamNameValuePairs().values();
            assertTrue(values.containsAll(List.of("EXTERNAL_API", "EXTERNAL_DATASOURCE", "$.datasourceId", 21L)));
            assertTrue(sql.contains("request_id") && values.contains(77L) || sql.contains("version_id") && values.contains(11L));
            return link;
        }));
        var version = new GovernedResourceVersion();
        version.setResourceType("EXTERNAL_DATASOURCE");
        version.setResourceId(21L);
        version.setSnapshotDigest("frozen");
        version.setBusinessVersion(2);
        version.setVersionNo(5);
        version.setSnapshotJson("{\"authType\":\"API_KEY\",\"datasourceName\":\"旧来源\"}");
        version.setSecretPayloadCiphertext("ciphertext");
        ReflectionTestUtils.setField(service, "versions", mapper(GovernedResourceVersionMapper.class, "selectById", arg -> {
            assertEquals(701L, arg);
            return version;
        }));
        ReflectionTestUtils.setField(service, "secrets", new GovernanceSecretCodec(null) {
            @Override public Map<String, Object> restore(ResourceSnapshot snapshot) {
                assertEquals("ciphertext", snapshot.secretPayloadCiphertext());
                var data = CanonicalJson.readMap(snapshot.snapshotJson());
                data.put("authConfig", Map.of("name", "X-Key", "location", "HEADER", "value", "private-key"));
                return data;
            }
        });
        var result = service.preview(21L, 11L, null);
        assertEquals("旧来源", result.get("datasourceName"));
        assertEquals("DEPENDENCY", result.get("source"));
        assertEquals(2, result.get("versionNo"));
        assertEquals(5, result.get("revisionNo"));
        assertEquals("X-Key", result.get("name"));
        assertFalse(result.toString().contains("private-key"));
        assertEquals(List.of("EXTERNAL_DATASOURCE/21/view", "EXTERNAL_API/42/view"), checks);
        link.setSourceResourceId(0L);
        link.setRequestId(77L);
        checks.clear();
        assertEquals(result, service.preview(21L, null, 77L));
        assertEquals(List.of("EXTERNAL_DATASOURCE/21/view", "request/77/datasource:view"), checks);
        version.setSnapshotDigest("different");
        assertNull(service.preview(21L, null, 77L));
        version.setSnapshotDigest("frozen");
        version.setResourceId(22L);
        assertNull(service.preview(21L, 11L, null));
        assertThrows(IllegalArgumentException.class, () -> service.preview(21L, 11L, 77L));
    }

    @Test public void staticAndInvalidCredentialsStayProtected() {
        current.setAuthConfig("{\"username\":\"private-user\",\"password\":\"private-password\",\"token\":\"private-token\"}");
        for (var type : List.of("BASIC", "BEARER", "CUSTOM", "NONE")) {
            current.setAuthType(type);
            var view = service.preview(21L, null, null);
            assertEquals(type, view.get("authType"));
            assertFalse(view.toString().contains("private-"));
        }
        current.setAuthType("OAUTH2");
        current.setAuthConfig("{bad");
        assertEquals(true, service.preview(21L, null, null).get("invalid"));
        current.setStatus(-1);
        assertNull(service.preview(21L, null, null));
    }

    private Object mapper(Class<?> type, String expected, java.util.function.Function<Object, Object> read) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            assertEquals(expected, method.getName());
            return read.apply(args[0]);
        });
    }
}
