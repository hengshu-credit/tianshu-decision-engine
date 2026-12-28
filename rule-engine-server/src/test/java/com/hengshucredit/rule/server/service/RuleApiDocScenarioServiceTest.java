package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.hengshucredit.rule.model.dto.ApiDocScenarioSaveRequest;
import com.hengshucredit.rule.model.entity.RuleApiDocScenario;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.model.entity.DecisionArtifact;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.server.mapper.RuleApiDocScenarioMapper;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import com.hengshucredit.rule.server.mapper.DecisionArtifactMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionMapper;
import com.hengshucredit.rule.server.testdata.TestDataCatalog;
import com.hengshucredit.rule.server.sql.TestSchemaTables;
import org.junit.Before;
import org.junit.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

public class RuleApiDocScenarioServiceTest {

    private RuleApiDocScenarioService service;
    private RecordingScenarioMapper scenarioHandler;

    @Before
    public void setUp() {
        RuleDefinition definition = new RuleDefinition();
        definition.setId(7L);
        definition.setCurrentVersion(4);
        definition.setPublishedVersion(3);

        scenarioHandler = new RecordingScenarioMapper();
        service = new RuleApiDocScenarioService();
        ReflectionTestUtils.setField(service, "expectationService", new RuleTestExpectationService());
        ReflectionTestUtils.setField(service, "scenarioMapper",
                mapper(RuleApiDocScenarioMapper.class, scenarioHandler));
        ReflectionTestUtils.setField(service, "definitionMapper",
                mapper(RuleDefinitionMapper.class, (proxy, method, args) -> {
                    if (("selectById".equals(method.getName()) && Long.valueOf(7L).equals(args[0])) || "selectOne".equals(method.getName())) {
                        return definition;
                    }
                    return defaultValue(method.getReturnType());
                }));
        ReflectionTestUtils.setField(service, "revisionMapper",
                mapper(RuleRevisionMapper.class, (proxy, method, args) -> {
                    if ("selectList".equals(method.getName())) {
                        RuleRevision revision = new RuleRevision();
                        revision.setId(44L);
                        revision.setDefinitionId(7L);
                        revision.setRevisionNo(4);
                        revision.setArtifactId(99L);
                        return Collections.singletonList(revision);
                    }
                    return defaultValue(method.getReturnType());
                }));
        ReflectionTestUtils.setField(service, "artifactMapper",
                mapper(DecisionArtifactMapper.class, (proxy, method, args) -> {
                    if ("selectById".equals(method.getName()) && Long.valueOf(99L).equals(args[0])) {
                        DecisionArtifact artifact = new DecisionArtifact();
                        artifact.setId(99L);
                        artifact.setArtifactDigest("a".repeat(64));
                        return artifact;
                    }
                    return defaultValue(method.getReturnType());
                }));
    }

    @Test
    public void createCapturesVersionAndExtractsCodes() {
        String requestJson = "{\"clientAppName\":\"api-doc-example\",\"params\":{\"age\":17}}";
        String responseJson = "{\"code\":200,\"message\":\"success\",\"data\":{\"success\":true,"
                + "\"result\":{\"code\":\"REJECT\"}}}";
        ApiDocScenarioSaveRequest request = request("风险拒绝", requestJson, responseJson);
        request.setBusinessCodePath("data.result.code");

        RuleApiDocScenario saved = service.create(7L, request);

        assertEquals(Integer.valueOf(4), saved.getRuleVersion());
        assertEquals(Long.valueOf(44L), saved.getRevisionId());
        assertEquals("a".repeat(64), saved.getArtifactDigest());
        assertEquals(Integer.valueOf(200), saved.getOuterCode());
        assertEquals("REJECT", saved.getBusinessCode());
        assertEquals(requestJson, saved.getRequestJson());
        assertEquals(responseJson, saved.getResponseJson());
    }

    @Test
    public void extractsSelectedBusinessCodeFromArrayAndLiteralDottedKey() {
        String response = "{\"code\":200,\"data\":[{\"risk.code\":\"REVIEW\"}]}";
        ApiDocScenarioSaveRequest request = request("数组业务码", "{}", response);
        request.setBusinessCodePath("data[0][\"risk.code\"]");
        RuleApiDocScenario saved = service.create(7L, request);
        assertEquals("REVIEW", saved.getBusinessCode());
        assertEquals(response, saved.getResponseJson());
    }

    @Test
    public void createDoesNotInferBusinessCodeWithoutConfiguredPath() {
        ApiDocScenarioSaveRequest request = request("通过", "{}",
                "{\"code\":200,\"data\":{\"result\":{\"code\":\"PASS\"}}}");

        RuleApiDocScenario saved = service.create(7L, request);

        assertNull(saved.getBusinessCodePath());
        assertNull(saved.getBusinessCode());
    }

    @Test
    public void expectationConfigurationSurvivesUpdateCopyAndExplicitNoneWhileLegacyStaysNull() {
        ApiDocScenarioSaveRequest request = request("精确预期", "{\"params\":{\"n\":9007199254740993}}", "{}");
        String config = "{\"version\":1,\"mode\":\"FIELDS\",\"checks\":[{\"refId\":\"19\",\"refType\":\"VARIABLE\",\"valueType\":\"NUMBER\",\"operator\":\"==\",\"expected\":{\"kind\":\"LITERAL\",\"valueType\":\"NUMBER\",\"value\":\"9007199254740993\"}}]}";
        request.setExpectationJson(config);
        RuleApiDocScenario saved = service.create(7L, request);
        assertEquals(config, saved.getExpectationJson());
        assertEquals(config, service.copy(7L, saved.getId(), "复制预期").getExpectationJson());
        ApiDocScenarioSaveRequest metadataOnly = request("修改说明", request.getRequestJson(), "{}");
        assertEquals(config, service.update(7L, saved.getId(), metadataOnly).getExpectationJson());
        metadataOnly.setExpectationJson("{\"version\":1,\"mode\":\"NONE\"}");
        assertEquals(metadataOnly.getExpectationJson(), service.update(7L, saved.getId(), metadataOnly).getExpectationJson());
        assertNull(service.create(7L, request("历史JSON模式", "{}", "{\"data\":{\"result\":1}}")).getExpectationJson());
    }

    @Test
    public void editingWithoutMatchingRevisionClearsOldBindingsAndCodesOnReload() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:scenario_"+UUID.randomUUID()
                +";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var db = new JdbcTemplate(source);
        try {
            TestSchemaTables.create(db,List.of("rule_api_doc_scenario"));
            db.update("INSERT INTO rule_definition(id,project_id,scope,rule_code,rule_name,model_type) VALUES(7,0,'GLOBAL','R','规则','SCRIPT')");
            var configuration = new MybatisConfiguration();
            configuration.setMapUnderscoreToCamelCase(true);
            var factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(source);
            factory.setConfiguration(configuration);
            factory.setGlobalConfig(new com.baomidou.mybatisplus.core.config.GlobalConfig().setBanner(false)
                    .setMetaObjectHandler(new com.hengshucredit.rule.server.config.MybatisPlusConfig().metaObjectHandler()));
            var sessions = new SqlSessionTemplate(factory.getObject());
            configuration.addMapper(RuleApiDocScenarioMapper.class);
            ReflectionTestUtils.setField(service,"scenarioMapper",sessions.getMapper(RuleApiDocScenarioMapper.class));
            var initial = request("测试","{}","{\"code\":200,\"decision\":\"PASS\"}");
            initial.setDescription("初始说明");
            initial.setBusinessCodePath("decision");
            Long id = service.create(7L,initial).getId();
            var saved = service.getForExecution(7L,id);
            assertEquals(Long.valueOf(44L),saved.getRevisionId());
            assertEquals("a".repeat(64),saved.getArtifactDigest());
            assertEquals("PASS",saved.getBusinessCode());
            ReflectionTestUtils.setField(service,"revisionMapper",mapper(RuleRevisionMapper.class,
                    (proxy,method,args)->Collections.emptyList()));
            service.update(7L,id,request("清空说明及业务码","{}","{}"));
            var updated = service.getForExecution(7L,id);
            assertNull(updated.getDescription());
            assertNull(updated.getOuterCode());
            assertNull(updated.getBusinessCodePath());
            assertNull(updated.getBusinessCode());
            assertNull(updated.getRevisionId());
            assertNull(updated.getArtifactDigest());
        } finally { db.execute("SHUTDOWN"); }
    }

    @Test
    public void boundScenarioChecksOnlyItsChangedInputOrRemovalBeforePersisting() {
        RuleApiDocScenario saved = service.create(7L, request("字段示例","{\"params\":{\"age\":17}}","{}"));
        var checks = new ArrayList<String>();
        ReflectionTestUtils.setField(service,"testDataCatalog",new TestDataCatalog(null,null,null,null) {
            @Override public void checkScenarioBindings(long id,String json) {
                assertEquals(saved.getId().longValue(),id);
                checks.add(json);
                throw new IllegalArgumentException("仍有字段绑定");
            }
        });
        var changed = request("字段示例","{\"params\":{}}","{}");
        org.junit.Assert.assertThrows(IllegalArgumentException.class,()->service.update(7L,saved.getId(),changed));
        changed.setStatus(0);
        org.junit.Assert.assertThrows(IllegalArgumentException.class,()->service.update(7L,saved.getId(),changed));
        org.junit.Assert.assertThrows(IllegalArgumentException.class,()->service.delete(7L,saved.getId()));
        assertEquals(Arrays.asList(changed.getRequestJson(),null,null),checks);
        assertEquals(0,scenarioHandler.updated.size());
        assertEquals(1,scenarioHandler.byId.size());
    }

    @Test
    public void rawScenarioJsonPreservesSpecialKeysAndRejectsDuplicateKeys() {
        String requestJson = "{\"@type\":\"customer\",\"params\":{\"$ref\":\"$.other\",\"n\":9007199254740993}}";
        String responseJson = "{\"data\":{\"result\":{\"@type\":\"business\",\"$ref\":\"literal\"}}}";
        RuleApiDocScenario saved = service.create(7L, request("保留特殊键", requestJson, responseJson));
        assertEquals(requestJson, saved.getRequestJson());
        assertEquals(responseJson, saved.getResponseJson());
        org.junit.Assert.assertThrows(IllegalArgumentException.class,
                () -> service.create(7L, request("重复键", "{\"params\":{\"n\":1,\"n\":1}}", "{}")));
    }

    @Test
    public void largeOutputReferenceRemainsExactAcrossSaveReloadAndExecutionBinding() {
        String config = "{\"version\":1,\"mode\":\"FIELDS\",\"checks\":[{\"refId\":\"9007199254740993\",\"refType\":\"VARIABLE\",\"valueType\":\"NUMBER\",\"operator\":\"==\",\"expected\":{\"kind\":\"LITERAL\",\"valueType\":\"NUMBER\",\"value\":\"9007199254740993\"}}]}";
        ApiDocScenarioSaveRequest request = request("大ID输出预期", "{\"params\":{}}", "{}"); request.setExpectationJson(config);
        RuleApiDocScenario created = service.create(7L, request);
        RuleApiDocScenario loaded = service.getForExecution(7L, created.getId());
        assertEquals(config, loaded.getExpectationJson());
        var output = new com.hengshucredit.rule.model.dto.ResolvedField(); output.setRefId(9007199254740993L);
        output.setRefType("VARIABLE"); output.setScriptName("renamedAmount"); output.setValueType("NUMBER");
        var comparator = new RuleTestExpectationService();
        String actual = "{\"data\":{\"success\":true,\"result\":{\"renamedAmount\":9007199254740993}}}";
        var passed = comparator.evaluate(loaded.getExpectationJson(), loaded.getResponseJson(), actual, List.of(output));
        assertEquals("PASSED", passed.getStatus()); assertEquals("9007199254740993", passed.getChecks().get(0).refId());
        output.setRefId(9007199254740992L);
        assertEquals("INVALID", comparator.evaluate(loaded.getExpectationJson(), loaded.getResponseJson(), actual, List.of(output)).getStatus());
    }

    @Test(expected = IllegalArgumentException.class)
    public void createRejectsNonObjectRequestJson() {
        service.create(7L, request("非法", "[]", "{\"code\":200}"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void createRejectsUnsupportedResponseSource() {
        ApiDocScenarioSaveRequest request = request("非法来源", "{}", "{\"code\":200}");
        request.setResponseSource("AUTO");
        service.create(7L, request);
    }

    @Test
    public void exportOnlyReturnsEnabledSelectedPublishedVersion() {
        RuleApiDocScenario published = scenario(31L, 7L, "通过", 3);
        scenarioHandler.selectListResult = Collections.singletonList(published);

        List<RuleApiDocScenario> result = service.listExportable(7L, 3);

        assertEquals(1, result.size());
        assertEquals("通过", result.get(0).getScenarioName());
    }

    @Test
    public void exportWithPublishedIdentityDropsSameVersionOldArtifact() {
        RuleApiDocScenario current = scenario(31L, 7L, "当前", 3);
        current.setRevisionId(44L);
        current.setArtifactDigest("current-digest");
        RuleApiDocScenario old = scenario(32L, 7L, "旧制品", 3);
        old.setRevisionId(43L);
        old.setArtifactDigest("old-digest");
        scenarioHandler.selectListResult = Arrays.asList(current, old);

        List<RuleApiDocScenario> result = service.listExportable(
                7L, 3, 44L, "current-digest");

        assertEquals(1, result.size());
        assertEquals("当前", result.get(0).getScenarioName());
    }

    @Test
    public void exportReturnsEmptyWhenRuleIsNotPublished() {
        assertEquals(Collections.emptyList(), service.listExportable(7L, null));
        assertFalse(scenarioHandler.selectListCalled);
    }

    @Test(expected = IllegalArgumentException.class)
    public void updateRejectsScenarioFromAnotherRule() {
        scenarioHandler.byId.put(21L, scenario(21L, 7L, "拒绝", 4));
        service.update(8L, 21L, request("拒绝", "{}", "{\"code\":200}"));
    }

    @Test
    public void copyUsesCurrentVersionAndDoesNotSelectDocumentByDefault() {
        RuleApiDocScenario source = scenario(21L, 7L, "拒绝", 2);
        source.setRequestJson("{\"params\":{\"age\":17}}");
        source.setResponseJson("{\"code\":200}");
        source.setIncludeInDoc(1);
        scenarioHandler.byId.put(21L, source);

        RuleApiDocScenario copied = service.copy(7L, 21L, "拒绝-副本");

        assertEquals("拒绝-副本", copied.getScenarioName());
        assertEquals(Integer.valueOf(4), copied.getRuleVersion());
        assertEquals(Integer.valueOf(0), copied.getIncludeInDoc());
    }

    @Test
    public void sortOnlyUpdatesScenariosBelongingToDefinition() {
        scenarioHandler.byId.put(11L, scenario(11L, 7L, "场景一", 4));
        scenarioHandler.byId.put(12L, scenario(12L, 7L, "场景二", 4));

        service.sort(7L, Arrays.asList(12L, 11L));

        assertEquals(Integer.valueOf(0), scenarioHandler.byId.get(12L).getSortOrder());
        assertEquals(Integer.valueOf(1), scenarioHandler.byId.get(11L).getSortOrder());
        assertEquals(2, scenarioHandler.updated.size());
    }

    private static ApiDocScenarioSaveRequest request(String name, String requestJson, String responseJson) {
        ApiDocScenarioSaveRequest request = new ApiDocScenarioSaveRequest();
        request.setScenarioName(name);
        request.setRequestJson(requestJson);
        request.setResponseJson(responseJson);
        request.setResponseSource("MANUAL");
        request.setIncludeInDoc(0);
        request.setStatus(1);
        return request;
    }

    private static RuleApiDocScenario scenario(Long id, Long definitionId, String name, int version) {
        RuleApiDocScenario scenario = new RuleApiDocScenario();
        scenario.setId(id);
        scenario.setDefinitionId(definitionId);
        scenario.setScenarioName(name);
        scenario.setRuleVersion(version);
        scenario.setSortOrder(0);
        scenario.setStatus(1);
        scenario.setIncludeInDoc(1);
        return scenario;
    }

    private static class RecordingScenarioMapper implements InvocationHandler {
        private final Map<Long, RuleApiDocScenario> byId = new HashMap<>();
        private final List<RuleApiDocScenario> updated = new ArrayList<>();
        private List<RuleApiDocScenario> selectListResult = Collections.emptyList();
        private boolean selectListCalled;
        private long nextId = 100L;

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "insert":
                    RuleApiDocScenario inserted = (RuleApiDocScenario) args[0];
                    if (inserted.getId() == null) inserted.setId(nextId++);
                    byId.put(inserted.getId(), inserted);
                    return 1;
                case "selectById":
                    return byId.get(args[0]);
                case "selectOne":
                    return null;
                case "selectList":
                    selectListCalled = true;
                    return selectListResult;
                case "updateById":
                    RuleApiDocScenario updatedScenario = (RuleApiDocScenario) args[0];
                    updated.add(updatedScenario);
                    byId.put(updatedScenario.getId(), updatedScenario);
                    return 1;
                case "deleteById":
                    return byId.remove(args[0]) == null ? 0 : 1;
                case "delete":
                    byId.clear();
                    return 1;
                default:
                    return defaultValue(method.getReturnType());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T mapper(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == char.class) return '\0';
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0F;
        if (type == double.class) return 0D;
        return null;
    }
}
