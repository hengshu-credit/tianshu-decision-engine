package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.model.dto.ResolvedField;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleTestExecutionIdentity;
import com.hengshucredit.rule.model.dto.RuleTestExecutionSource;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import com.hengshucredit.rule.model.entity.RuleExperimentExecutionLog;
import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelOutputField;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import com.hengshucredit.rule.model.entity.RuleExperiment;
import com.hengshucredit.rule.model.entity.RuleExperimentGroup;
import com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService;
import com.hengshucredit.rule.server.service.FieldDependencyResolver;
import com.hengshucredit.rule.server.service.RuleExperimentService;
import com.hengshucredit.rule.server.service.RuleFieldAnalyzer;
import com.hengshucredit.rule.server.service.RuleTestSchemaService;
import com.hengshucredit.rule.server.service.RuleTestTargetResolver;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class TestRunDataServiceTest {
    private static final String TIME = "2026-12-01 09:15:00.123456";
    private static final String TRACE = "000000000000000004";

    private TestRunRequest request(String mode, List<Map<String, Object>> rows) {
        return new TestRunRequest("RULE", 1L, 8L, null, null, mode, true, rows, null);
    }

    private ResolvedField variableField(String path, String type, long id) {
        ResolvedField field = new ResolvedField();
        field.setRefType("VARIABLE");
        field.setRefId(id);
        field.setSourceType("INPUT");
        field.setScriptName(path);
        field.setCode(path);
        field.setValueType(type);
        field.setLabel("字段" + id);
        return field;
    }

    private final TestRunDataService service = new TestRunDataService() {
        @Override public RuleTestSchema schema(TestRunRequest request) {
            RuleTestSchema schema = new RuleTestSchema();
            schema.getInputs().add(variableField("amount", "NUMBER", 5));
            schema.getInputs().add(variableField("user.enabled", "BOOLEAN", 6));
            schema.getInputs().add(variableField("items", "LIST", 7));
            schema.getOutputs().add(variableField("amount", "NUMBER", 8));
            ResolvedField stat = variableField("stat", "INTEGER", 9);
            stat.setSourceType("DERIVED");
            schema.getRuntimeNodes().add(stat);
            return TestRunDataService.prepare(schema, request.offline(), request.experiment());
        }
    };

    private Map<String, Object> row() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("create_time", TIME);
        row.put("trace_id", TRACE);
        row.put("amount", new BigDecimal("9007199254740993.99"));
        row.put("user", Map.of("enabled", false));
        row.put("items", List.of(1, 2));
        row.put("stat", 0);
        return row;
    }

    @Test
    public void roundTripReadsOnlyInputsAndPreservesLeadingZerosFalseZeroAndPrecision() throws Exception {
        TestRunRequest request = request("OFFLINE", List.of(row()));
        RuleResult result = new RuleResult();
        result.setResult(Map.of("amount", 12000));
        result.setSuccess(true);
        byte[] file = service.workbook(request, List.of(result));
        try (XSSFWorkbook book = new XSSFWorkbook(new ByteArrayInputStream(file))) {
            var sheet = book.getSheet("批量回溯");
            assertEquals("A1:B1", sheet.getMergedRegion(0).formatAsString());
            assertEquals("C1:F1", sheet.getMergedRegion(1).formatAsString());
            assertEquals("输出", sheet.getRow(0).getCell(6).getStringCellValue());
            assertEquals("amount", sheet.getRow(1).getCell(2).getStringCellValue());
            assertEquals("amount", sheet.getRow(1).getCell(6).getStringCellValue());
            assertEquals("12000", sheet.getRow(3).getCell(6).toString());
            assertNotNull(book.getSheet("结果明细"));
            assertEquals(row(), service.parse(request, file).get(0));
            sheet.getRow(3).getCell(2).setBlank();
            sheet.getRow(3).getCell(6).setCellValue("不可作输入");
            sheet.createRow(4).createCell(6).setCellValue("仅输出");
            List<Map<String, Object>> parsed = service.parse(request, bytes(book));
            assertEquals(1, parsed.size());
            assertNull(parsed.get(0).get("amount"));
        }
    }

    @Test
    public void wrongTemplateOrFormulaCannotSupplyData() throws Exception {
        TestRunRequest request = request("OFFLINE", List.of(row()));
        byte[] file = service.workbook(request, List.of());
        TestRunRequest wrong = new TestRunRequest("RULE", 2L, 8L, null, null, "OFFLINE", true, null, null);
        assertThrows(IllegalArgumentException.class, () -> service.parse(wrong, file));
        try (XSSFWorkbook book = new XSSFWorkbook(new ByteArrayInputStream(file))) {
            var sheet = book.getSheetAt(0);
            sheet.getRow(3).getCell(2).setCellFormula("1+1");
            assertThrows(IllegalArgumentException.class, () -> service.parse(request, bytes(book)));
            sheet.getRow(3).getCell(2).setBlank();
            sheet.removeMergedRegion(1);
            assertThrows(IllegalArgumentException.class, () -> service.parse(request, bytes(book)));
        }
    }

    @Test
    public void onlyOfflineAllowsOverridesAndRejectsDuplicateTracesBeforeExecution() throws Exception {
        TestRunRequest production = request("PRODUCTION", List.of(Map.of("amount", 0)));
        RuleTestSchema schema = service.schema(production);
        assertEquals(List.of("amount","user.enabled","items"), schema.getInputs().stream().map(ResolvedField::getCode).toList());
        service.validate(production, schema);
        for (String path : List.of("trace_id", "create_time", "__route_random", "stat", "user.hidden")) {
            Map<String, Object> extra = path.contains(".") ? Map.of("user", Map.of("hidden", 1)) : Map.of(path, "1");
            assertThrows(IllegalArgumentException.class, () -> service.validate(request("PRODUCTION", List.of(extra)), schema));
        }
        try (XSSFWorkbook book = new XSSFWorkbook(new ByteArrayInputStream(service.workbook(production, List.of())))) {
            assertEquals("amount", book.getSheetAt(0).getRow(1).getCell(0).getStringCellValue());
        }
        TestRunRequest repeated = request("OFFLINE", List.of(row(), row()));
        var error = assertThrows(IllegalArgumentException.class, () -> service.validate(repeated, service.schema(repeated)));
        assertTrue(error.getMessage().contains(TRACE));
        assertTrue(error.getMessage().contains("4、5"));
        var next = request("OFFLINE", List.of(row()));
        service.validate(next, service.schema(next));
        assertEquals(123456000, TestRunDataService.businessTime(TIME).getNano());
        assertThrows(IllegalArgumentException.class, () -> TestRunDataService.businessTime("2026-02-30 10:10:10"));
    }

    @Test
    public void nestedSourceCannotBeSmuggledInsideAnAllowedBusinessObject() {
        var schema = new RuleTestSchema();
        schema.getInputs().add(variableField("customer", "OBJECT", 20));
        var source = variableField("customer.score", "NUMBER", 30);
        source.setSourceType("API");
        schema.getRuntimeNodes().add(source);
        var invalid = request("PRODUCTION", List.of(Map.of("customer", Map.of("name","甲","score",0))));
        assertThrows(IllegalArgumentException.class, () -> service.validate(invalid, schema));
        service.validate(request("PRODUCTION", List.of(Map.of("customer", Map.of("name","甲")))), schema);
    }

    @Test
    public void rejectsOversizeTraceByActualUtf8LengthAndLimitsBatch() {
        var row = row();
        var request = request("OFFLINE", List.of(row));
        var schema = service.schema(request);
        row.put("trace_id", "单".repeat(170) + "ab");
        service.validate(request, schema);
        row.put("trace_id", "单".repeat(171));
        assertThrows(IllegalArgumentException.class, () -> service.validate(request, schema));
        var oversized = request("PRODUCTION", java.util.Collections.nCopies(501, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> service.validate(oversized, service.schema(oversized)));
    }

    @Test
    public void offlineRestoresOnlyReferencedFrozenSourcesAndModelOutputs() {
        var snapshot = new ArtifactRuntimeSnapshotService.RuntimeSnapshot();
        var risk = new RuleVariable();
        risk.setId(11L);
        risk.setVarCode("risk");
        risk.setVarType("INTEGER");
        risk.setVarSource("API");
        risk.setSourceConfig("{\"apiConfigId\":27}");
        snapshot.getVariables().add(risk);
        var unrelated = new RuleVariable();
        unrelated.setId(20L);
        unrelated.setVarSource("DB");
        unrelated.setVarCode("unrelated");
        snapshot.getVariables().add(unrelated);
        var model = new RuleModel();
        model.setId(11L);
        model.setModelCode("credit");
        model.setModelDigest("digest");
        model.setCurrentVersion(3);
        var output = new RuleModelOutputField();
        output.setId(19L);
        output.setFieldName("score");
        output.setFieldType("NUMBER");
        model.setOutputFields(List.of(output));
        snapshot.getModels().add(model);
        var json = """
            {"scriptVarRefs":[{"varId":11,"refType":"VARIABLE","refCode":"oldRisk"},
                              {"varId":19,"refType":"MODEL_OUTPUT","refCode":"oldScore"}]}
            """;
        var target = new RuleTestTargetResolver.Target(null, 8L, json, "SCRIPT", null, null, null, snapshot, null);
        var schema = new RuleTestSchema();
        new OfflineTestFields().add(target, schema);
        TestRunDataService.prepare(schema, true, false);
        assertEquals(List.of("create_time","trace_id","risk","credit.score"),
                schema.getInputs().stream().map(ResolvedField::getScriptName).toList());
        assertEquals(List.of("EXTERNAL_API:27"), schema.getInputs().get(2).getDependencies());
        var log = new RuleExecutionLog();
        log.setTraceId(TRACE);
        log.setStartedAt(LocalDateTime.of(2026,12,1,9,15));
        log.setExecutionProjectId(8L);
        var call = new RuleRuntimeCallLog();
        call.setSuccess(1);
        call.setActionType("MODEL_EXECUTE");
        call.setRootTraceId(TRACE);
        call.setProjectId(8L);
        call.setTargetRefId(11L);
        call.setModelVersion(3);
        call.setModelDigest("digest");
        call.setResponseBody("{\"outputs\":{\"score\":null}}");
        assertEquals(java.util.Collections.singletonMap("score", null),
                TestRunHistory.restore(schema, log, List.of(call)).get("credit"));
        call.setModelVersion(4);
        assertFalse(TestRunHistory.restore(schema, log, List.of(call)).containsKey("credit"));
    }

    @Test
    public void databaseHistoryUsesVariableIdInsteadOfMutableLabelAndPreservesZero() {
        var schema = new RuleTestSchema();
        var input = variableField("debt","NUMBER",71);
        input.setSourceType("DB");
        schema.getInputs().add(input);
        var log = new RuleExecutionLog();
        log.setTraceId(TRACE);
        log.setExecutionProjectId(3L);
        var call = new RuleRuntimeCallLog();
        call.setRootTraceId(TRACE);
        call.setProjectId(3L);
        call.setActionType("DB_VARIABLE_QUERY");
        call.setSuccess(1);
        call.setRequestBody("{\"variableId\":71,\"targetVariable\":\"old_name\"}");
        call.setResponseBody("{\"extractedValue\":0}");
        assertEquals(0,TestRunHistory.restore(schema,log,List.of(call)).get("debt"));
        call.setRequestBody("{\"variableId\":88,\"targetVariable\":\"debt\"}");
        assertNull(TestRunHistory.restore(schema,log,List.of(call)).get("debt"));
    }

    @Test
    public void ambiguousCallsAndForeignOwnersCannotFillHistory() {
        var field = variableField("risk", "INTEGER", 11);
        field.setSourceType("API");
        field.getDependencies().add("EXTERNAL_API:20");
        var schema = new RuleTestSchema();
        schema.getInputs().add(field);
        var log = new RuleExecutionLog();
        log.setTraceId(TRACE);
        log.setExecutionProjectId(8L);
        log.setActorUserId(2L);
        var call = new RuleRuntimeCallLog();
        call.setSuccess(1);
        call.setActionType("API_INVOKE");
        call.setRootTraceId(TRACE);
        call.setProjectId(8L);
        call.setActorUserId(2L);
        call.setTargetRefId(20L);
        call.setCallId("call-1");
        call.setHistoryFields("{\"VARIABLE:11\":0}");
        assertEquals(0, TestRunHistory.restore(schema, log, List.of(call)).get("risk"));
        assertNull(TestRunHistory.restore(schema, log, List.of(call, call)).get("risk"));
        call.setActorUserId(9L);
        assertNull(TestRunHistory.restore(schema, log, List.of(call)).get("risk"));
        call.setActorUserId(2L);
        call.setProjectId(7L);
        assertNull(TestRunHistory.restore(schema, log, List.of(call)).get("risk"));
        call.setProjectId(8L);
        call.setRootTraceId("other");
        assertNull(TestRunHistory.restore(schema, log, List.of(call)).get("risk"));
    }

    @Test
    public void distinguishesMissingAndClearedModelValuesWhenReimporting() {
        var models = new TestRunDataService() {
            @Override public RuleTestSchema schema(TestRunRequest request) {
                var schema = service.schema(request);
                var output = variableField("model.score", "NUMBER", 31);
                output.setRefType("MODEL_OUTPUT");
                output.setSourceType("MODEL");
                schema.getInputs().add(output);
                return schema;
            }
        };
        var cleared = row();
        cleared.put("trace_id", "T002");
        cleared.put("model", java.util.Collections.singletonMap("score", null));
        var req = request("OFFLINE", List.of(row(), cleared));
        var list = models.parse(req, models.workbook(req, List.of()));
        assertFalse(list.get(0).containsKey("model"));
        assertEquals(cleared.get("model"), list.get(1).get("model"));
    }

    @Test
    public void randomIsOptionalButNeverGuessedOrRounded() {
        for (String value : List.of("", "0", "59.99", "60.00", "99.99", "-1", "100", "99.999")) {
            var row = row();
            row.put("__route_random", value.isEmpty() ? null : new BigDecimal(value));
            var request = new TestRunRequest("EXPERIMENT", 1L, 8L, null, null, "OFFLINE", true, List.of(row), null);
            if (List.of("-1", "100", "99.999").contains(value)) {
                assertThrows(IllegalArgumentException.class, () -> service.validate(request, service.schema(request)));
            } else {
                service.validate(request, service.schema(request));
            }
        }
    }

    @Test
    public void historyUsesStableIdsAndOriginalInputsOnly() {
        var log = new RuleExecutionLog();
        log.setStartedAt(LocalDateTime.of(2026,12,1,9,15,0,123456000));
        log.setTraceId(TRACE);
        log.setInputParams("{\"amount\":900,\"stat\":999,\"items\":[],\"hidden\":true}");
        log.setOutputResult("{\"amount\":12000}");
        log.setHistoryFields("{\"fields\":{\"VARIABLE:5\":0,\"VARIABLE:6\":false,\"VARIABLE:9\":null}}");
        var schema = service.schema(request("OFFLINE", List.of()));
        var restored = TestRunHistory.restore(schema, log, List.of());
        assertEquals(0, restored.get("amount"));
        assertEquals(Map.of("enabled", false), restored.get("user"));
        assertEquals(List.of(), restored.get("items"));
        assertTrue(restored.containsKey("stat"));
        assertNull(restored.get("stat"));
        assertFalse(restored.containsKey("hidden"));
        assertEquals(TIME, restored.get("create_time"));
        assertEquals(TRACE, restored.get("trace_id"));
    }

    @Test
    public void experimentCombinesPublishedGroupOutputsAndDoesNotExposeRandomForConditionsOrProduction() {
        var experiment = new RuleExperiment();
        experiment.setId(1L);
        experiment.setProjectId(8L);
        experiment.setRoutingMode("CONDITION");
        var champion = new RuleExperimentGroup();
        champion.setStatus(1);
        champion.setGroupType("CHAMPION");
        champion.setRuleId(12L);
        var challenger = new RuleExperimentGroup();
        challenger.setStatus(1);
        challenger.setGroupType("CHALLENGER");
        challenger.setRuleId(13L);
        challenger.setVersionMode("FIXED");
        challenger.setVersionBindingId(82L);
        experiment.setGroups(List.of(champion, challenger));
        var data = new TestRunDataService();
        var dependencies = new FieldDependencyResolver();
        var schemas = new RuleTestSchemaService();
        ReflectionTestUtils.setField(schemas, "fieldDependencyResolver", dependencies);
        ReflectionTestUtils.setField(data, "schemas", schemas);
        ReflectionTestUtils.setField(data, "dependencies", dependencies);
        ReflectionTestUtils.setField(data, "offlineFields", new OfflineTestFields());
        var experiments = new RuleExperimentService() {
            @Override public RuleExperiment getDetail(Long id) { return experiment; }
            @Override public String executionFingerprint(RuleExperiment value) { return value.getRoutingMode(); }
            @Override public RuleFieldAnalyzer.ResolvedFields resolveTestFields(Long id) {
                var condition = new RuleDefinitionInputField();
                condition.setScriptName("channel");
                condition.setRefType("VARIABLE");
                condition.setVarId(8L);
                return new RuleFieldAnalyzer.ResolvedFields(List.of(condition), List.of());
            }
        };
        ReflectionTestUtils.setField(data, "experiments", experiments);
        ReflectionTestUtils.setField(data, "targets", new RuleTestTargetResolver() {
            @Override public Target resolve(Long id, RuleTestExecutionSource source, String json, String type, Long project) {
                if (id == 13L) {
                    assertEquals("BUSINESS_VERSION", source.getSourceType());
                    assertEquals("82", source.getSourceId());
                } else assertEquals("LATEST", source.getSourceType());
                var output = new RuleDefinitionOutputField();
                output.setScriptName(id == 13L ? "band" : "score");
                output.setRefType("VARIABLE");
                output.setVarId(id);
                var identity = new RuleTestExecutionIdentity();
                identity.setArtifactDigest("digest" + id);
                var fields = new RuleFieldAnalyzer.ResolvedFields(List.of(), List.of(output));
                return new Target(null, project, "{}", "FLOW", null, fields, null, null, identity);
            }
        });
        try {
            var request = new TestRunRequest("EXPERIMENT", 1L, 8L, null, null, "OFFLINE", true, List.of(), null);
            var schema = data.schema(request);
            assertEquals(List.of("create_time", "trace_id", "channel"),
                    schema.getInputs().stream().map(ResolvedField::getCode).toList());
            assertEquals(List.of("score", "band"), schema.getOutputs().stream().map(ResolvedField::getCode).toList());
            experiment.setRoutingMode("RATIO");
            var ratio = data.schema(request);
            assertEquals("__route_random", ratio.getInputs().get(3).getCode());
            assertNotEquals(schema.getExecutionIdentity().getModelDigest(), ratio.getExecutionIdentity().getModelDigest());
            var production = data.schema(new TestRunRequest("EXPERIMENT", 1L, 8L, null, null,
                    "PRODUCTION", false, List.of(), null));
            assertEquals(List.of("channel"), production.getInputs().stream().map(ResolvedField::getCode).toList());
        } finally {
            experiments.shutdownTestExecutor();
        }
    }

    @Test
    public void randomBelongsOnlyToTheSameProductionRoute() {
        var log = new RuleExperimentExecutionLog();
        log.setExperimentTraceId("ROOT");
        log.setStage("PRODUCTION");
        log.setChildTraceId("CHILD");
        log.setTraceInfo("""
                {"stage":"PRODUCTION","experimentTraceId":"ROOT","childTraceId":"CHILD",
                 "routingTrace":[{"type":"ROUTING_START","stage":"PRODUCTION","routingMode":"RATIO"},
                                 {"type":"RANDOM_VALUE","value":0}]}
                """);
        assertEquals("0", String.valueOf(TestRunHistory.random(log)));
        log.setChildTraceId("OTHER");
        assertNull(TestRunHistory.random(log));
        log.setChildTraceId("CHILD");
        log.setStage("TEST");
        assertNull(TestRunHistory.random(log));
    }

    private byte[] bytes(XSSFWorkbook book) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        book.write(output);
        return output.toByteArray();
    }
}
