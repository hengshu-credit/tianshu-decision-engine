package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.engine.ExecutionCapacityException;

import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelInputField;
import com.hengshucredit.rule.model.entity.RuleModelOutputField;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.model.entity.RuleSftpDatasource;
import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;
import com.hengshucredit.rule.server.mapper.RuleExternalApiConfigMapper;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class VariableSourceResolverTest {

    @Test
    public void sftpVariableIsFetchedOnceWithinRootAndThenUsesCrossRuleCache() throws Exception {
        RuleVariable variable = variable("contractText", "SFTP",
                "{\"sftpDatasourceId\":9,\"remotePath\":\"/contracts/A.pdf\","
                        + "\"outputFormat\":\"TEXT\",\"cacheSeconds\":60,\"retryCount\":0}");
        FakeSftpPools sftp = new FakeSftpPools();
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()));
        setField(resolver, "sftpConnectPools", sftp);
        setField(resolver, "sftpFileCache", new SftpFileCache(new ExternalCallProperties(),
                (SftpFileDistributedCache) null));

        VariableResolutionInvocationCache shared = new VariableResolutionInvocationCache();
        VariableResolveOptions root = VariableResolveOptions.defaults();
        root.setInvocationCache(shared);
        Map<String, Object> values = resolver.resolve(1L, Collections.emptyMap(), root);
        VariableResolveOptions child = VariableResolveOptions.defaults();
        child.setInvocationCache(shared);
        resolver.resolveIntoSnapshot(Collections.singletonList(variable), Collections.emptyList(),
                Collections.emptyList(), values, child);
        resolver.resolve(1L, Collections.emptyMap(), VariableResolveOptions.defaults());

        assertEquals("同一根规则含子规则只读取一次，新的规则命中文件缓存", 1, sftp.reads);
        assertEquals("合同内容", values.get("contractText"));
    }

    @Test
    public void engineSftpPathFromInputAndCacheAreScopedToExecutionProject() throws Exception {
        var variable = variable("report", "SFTP",
                "{\"engineSftp\":true,\"remotePath\":\"$.address\",\"outputFormat\":\"JSON\",\"cacheSeconds\":60}");
        var resolver = resolver(List.of(variable), new FakeApiService(Map.of()), new FakeDbPools(List.of()));
        variable.setScope("GLOBAL");
        variable.setProjectId(0L);
        variable.setVarType("OBJECT");
        var root = java.nio.file.Files.createTempDirectory("engine-sftp-variable-");
        try (var fixture = new com.hengshucredit.rule.server.sftp.EngineSftpFixture(root)) {
            for (int project : List.of(1, 2)) {
                byte[] bytes = ("{\"score\":" + project + "}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                fixture.nodeA.publish("/projects/" + project + "/u7/result.json",
                        com.hengshucredit.rule.server.artifact.Sha256Digests.bytes(bytes), new java.io.ByteArrayInputStream(bytes), bytes.length);
            }
            setField(resolver, "engineSftpFiles", fixture.files(null));
            setField(resolver, "sftpFileCache", new SftpFileCache(new ExternalCallProperties(), (SftpFileDistributedCache) null));
            for (long project : List.of(1L, 2L, 1L)) {
                Map<String,Object> values = resolver.resolve(project, Map.of("address", "u7/result.json"), VariableResolveOptions.defaults());
                assertEquals(project, ((Number)((Map<?,?>)values.get("report")).get("score")).longValue());
            }
            var restricted = new com.hengshucredit.rule.server.security.ConsoleProjectAccess() {
                @Override public Scope current() { return new Scope(8L, java.util.Set.of(1L),java.util.Set.of()); }
            };
            setField(resolver, "engineSftpFiles", fixture.files(restricted));
            org.junit.Assert.assertThrows(com.hengshucredit.rule.server.security.ConsoleAccessDeniedException.class, () -> resolver.resolve(1L, Map.of("address", "u7/result.json"), VariableResolveOptions.defaults()));
        } finally {
            try (var paths = java.nio.file.Files.walk(root)) {
                for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) java.nio.file.Files.delete(path);
            }
        }
    }

    @Test
    public void institutionMustHaveGlobalSftpSourceEvenWithAPreviouslyCachedFile() throws Exception {
        var variable = variable("report", "SFTP",
                "{\"sftpDatasourceId\":9,\"remotePath\":\"/sample.txt\",\"outputFormat\":\"TEXT\",\"cacheSeconds\":60}");
        var source = new RuleSftpDatasource();
        source.setScope("GLOBAL");
        source.setProjectId(0L);
        var pools = new FakeSftpPools() {
            @Override public RuleSftpDatasource datasource(Long id) { return source; }
        };
        var resolver = resolver(List.of(variable), new FakeApiService(Map.of()), new FakeDbPools(List.of()));
        setField(resolver, "sftpConnectPools", pools);
        setField(resolver, "sftpFileCache", new SftpFileCache(new ExternalCallProperties(), (SftpFileDistributedCache) null));
        var options = VariableResolveOptions.defaults();
        options.setProjectAuthContext(com.hengshucredit.rule.server.auth.ProjectAuthContext.institution(4L,4L,"key4","BASIC",null,true));
        assertEquals("合同内容", resolver.resolve(0L, Map.of(), options).get("report"));
        source.setProjectId(12L);
        var nextRequest = VariableResolveOptions.defaults();
        nextRequest.setProjectAuthContext(options.getProjectAuthContext());
        org.junit.Assert.assertThrows(com.hengshucredit.rule.server.security.ConsoleAccessDeniedException.class,
                () -> resolver.resolve(0L, Map.of(), nextRequest));
        source.setScope("PROJECT");
        var grant = new com.hengshucredit.rule.server.auth.GlobalProjectGrant(
                com.hengshucredit.rule.server.auth.GlobalProjectGrant.Mode.SELECTED, java.util.Set.of(12L, 13L));
        var caller = com.hengshucredit.rule.server.auth.ProjectAuthContext.institution(
                4L, 4L, "key4", "BASIC", null, true, grant);
        var inTwelve = VariableResolveOptions.defaults();
        inTwelve.setProjectAuthContext(caller.withExecutionProject(12L));
        assertEquals("合同内容", resolver.resolve(12L, Map.of(), inTwelve).get("report"));
        var inThirteen = VariableResolveOptions.defaults();
        inThirteen.setProjectAuthContext(caller.withExecutionProject(13L));
        org.junit.Assert.assertThrows(com.hengshucredit.rule.server.security.ConsoleAccessDeniedException.class,
                () -> resolver.resolve(13L, Map.of(), inThirteen));
    }

    @Test
    public void institutionInboxChecksIdentityBeforeReturningEvenAnAlreadyCachedFile() throws Exception {
        var variable = variable("report", "SFTP",
                "{\"engineSftp\":true,\"remotePath\":\"$.address\",\"outputFormat\":\"TEXT\",\"cacheSeconds\":60}");
        variable.setProjectId(0L);
        variable.setScope("GLOBAL");
        var resolver = resolver(List.of(variable), new FakeApiService(Map.of()), new FakeDbPools(List.of()));
        var root = java.nio.file.Files.createTempDirectory("sftp-institution-cache-");
        try (var fixture = new com.hengshucredit.rule.server.sftp.EngineSftpFixture(root)) {
            setField(resolver, "engineSftpFiles", fixture.files(null));
            setField(resolver, "sftpFileCache", new SftpFileCache(new ExternalCallProperties(), (SftpFileDistributedCache) null));
            for (int id : List.of(4,5)) {
                fixture.database().update("INSERT INTO rule_auth_institution(id,institution_name) VALUES(?,?)", id, "机构" + id);
                fixture.database().update("INSERT INTO rule_project_auth(id,institution_id,auth_code,auth_name,auth_type,lookup_key,"
                        + "secret_ciphertext,sftp_enabled,sftp_login_hash) VALUES(?,?,?,?,'BASIC',?,'fixture',1,?)",
                        id, id, "key" + id, "凭据" + id, "lookup" + id,
                        com.hengshucredit.rule.server.sftp.EngineSftpCredentials.loginHash("sender" + id));
                byte[] bytes = ("report" + id).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                fixture.nodeA.publish("/organizations/i" + id + "/a" + id + "/shared.txt",
                        com.hengshucredit.rule.server.artifact.Sha256Digests.bytes(bytes), new java.io.ByteArrayInputStream(bytes), bytes.length);
            }
            for (long id : List.of(4L,5L,4L)) {
                var opts = VariableResolveOptions.defaults();
                opts.setProjectAuthContext(com.hengshucredit.rule.server.auth.ProjectAuthContext.institution(id,id,"key" + id,"BASIC",null,true));
                assertEquals("report" + id, resolver.resolve(0L, Map.of("address", "shared.txt"), opts).get("report"));
            }
            fixture.database().update("UPDATE rule_project_auth SET sftp_enabled=0 WHERE id=4");
            var revoked = VariableResolveOptions.defaults();
            revoked.setProjectAuthContext(com.hengshucredit.rule.server.auth.ProjectAuthContext.institution(4L,4L,"key4","BASIC",null,true));
            org.junit.Assert.assertThrows(com.hengshucredit.rule.server.security.ConsoleAccessDeniedException.class,
                    () -> resolver.resolve(0L, Map.of("address", "shared.txt"), revoked));
        } finally {
            try (var paths = java.nio.file.Files.walk(root)) {
                for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) java.nio.file.Files.delete(path);
            }
        }
    }

    @Test
    public void businessFileAddressIsUploadedAndReusedWithinRootExecution() throws Exception {
        RuleVariable variable = variable("contractText", "SFTP",
                "{\"sftpDatasourceId\":9,\"remotePath\":\"/contracts/A.pdf\","
                        + "\"fileAddress\":\"$.contractUrl\",\"uploadRemotePath\":\"/contracts/A.pdf\","
                        + "\"outputFormat\":\"TEXT\",\"cacheSeconds\":0}");
        FakeSftpPools sftp = new FakeSftpPools();
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()));
        setField(resolver, "sftpConnectPools", sftp);
        setField(resolver, "sftpFileCache", new SftpFileCache(new ExternalCallProperties(),
                (SftpFileDistributedCache) null));

        VariableResolutionInvocationCache shared = new VariableResolutionInvocationCache();
        VariableResolveOptions root = VariableResolveOptions.defaults();
        root.setInvocationCache(shared);
        Map<String, Object> values = resolver.resolve(1L, singletonMap("contractUrl", "https://files.test/A.pdf"), root);
        VariableResolveOptions child = VariableResolveOptions.defaults();
        child.setInvocationCache(shared);
        resolver.resolveIntoSnapshot(Collections.singletonList(variable), Collections.emptyList(),
                Collections.emptyList(), values, child);

        assertEquals("业务文件只应上传一次", 1, sftp.uploads);
        assertEquals("业务文件上传后只应从 SFTP 读取一次", 1, sftp.reads);
        assertEquals("上传后的文件内容应进入变量", "合同内容", values.get("contractText"));
    }

    @Test
    public void frozenListPathResolvesUpstreamByIdWithoutReadingLiveMetadata() throws Exception {
        RuleVariable upstream = variable("currentMobile", "API", "{\"apiConfigId\":7,\"resultPath\":\"body.mobile\"}");
        upstream.setId(11L);
        RuleVariable list = variable("listHit", "LIST", "{\"listIds\":[9],"
                + "\"queryOperands\":[{\"kind\":\"PATH\",\"refType\":\"VARIABLE\",\"refId\":11,\"value\":\"oldMobile\"}],"
                + "\"combinationMode\":\"ANY_FIELD_ANY_LIST\",\"matchMode\":\"IN_LIST\",\"itemTypes\":[\"MOBILE\"],\"returnMode\":\"NUMBER\"}");
        FakeRuleListService lists = new FakeRuleListService(true);
        FakeApiService api = new FakeApiService(responseBody("mobile", "13800138000"));
        VariableSourceResolver resolver = resolver(List.of(list, upstream), api, new FakeDbPools(List.of()), lists);
        setField(resolver, "variableService", new RuleVariableService() {
            @Override public Map<String, String> buildRefScriptNameMap(Long projectId) {
                throw new AssertionError("Frozen execution must not read live variable metadata");
            }
        });
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setRequiredScriptNames(java.util.Set.of("listHit"));
        options.setDerivedReferencePaths(Map.of("VARIABLE:11", "currentMobile"));
        Map<String, Object> values = new LinkedHashMap<>(Map.of("oldMobile", "wrong"));

        resolver.resolveIntoSnapshot(List.of(list, upstream), List.of(), List.of(), values, options);

        assertEquals(1, api.callCount);
        assertEquals("13800138000", lists.lastContent);
        assertEquals(1, values.get("listHit"));
    }

    @Test
    public void rootAndChildResolutionsReuseTheCompleteApiResponseButNextRequestDoesNot() throws Exception {
        RuleVariable first = variable("firstMetric", "API", "{\"apiConfigId\":7,\"resultPath\":\"body.first\",\"requestOverrides\":{\"customerId\":{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":100,\"code\":\"customerId\"}}}");
        RuleVariable second = variable("secondMetric", "API", "{\"apiConfigId\":7,\"resultPath\":\"body.second\",\"requestOverrides\":{\"customerId\":{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":100,\"code\":\"customerId\"}}}");
        second.setId(2L);
        FakeApiService api = new FakeApiService(responseBody(mapOf("first", 11, "second", 22)));
        RuleVariable input = customerIdInput();
        VariableSourceResolver resolver = resolver(Arrays.asList(first, second, input), api, new FakeDbPools(Collections.emptyList()));
        VariableResolutionInvocationCache shared = new VariableResolutionInvocationCache();
        VariableResolveOptions root = VariableResolveOptions.defaults();
        root.setInvocationCache(shared);
        root.setRequiredScriptNames(java.util.Set.of("firstMetric"));
        Map<String, Object> values = new LinkedHashMap<>(Map.of("customerId", "A"));
        resolver.resolveInto(1L, values, root);
        values.put("decision", "parent output");
        VariableResolveOptions child = VariableResolveOptions.defaults();
        child.setInvocationCache(shared);
        child.setRequiredScriptNames(java.util.Set.of("secondMetric"));
        resolver.resolveIntoSnapshot(Arrays.asList(first, second, input), List.of(), List.of(), values, child);
        assertEquals(11, values.get("firstMetric"));
        assertEquals(22, values.get("secondMetric"));
        assertEquals("同一根请求中上下文新增输出不应引起第二次 API 调用", 1, api.callCount);
        resolver.resolve(1L, Map.of("customerId", "A"));
        assertEquals("新请求必须重新进入 API 服务并由接口缓存策略判断", 2, api.callCount);
    }

    @Test
    public void sameRootReusesOnlyWhenRequestFieldValuesMatch() throws Exception {
        RuleVariable a = variable("metricA", "API", "{\"apiConfigId\":7,\"resultPath\":\"body.score\",\"requestOverrides\":{\"x\":{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":100,\"code\":\"customerId\"},\"y\":{\"kind\":\"LITERAL\",\"valueType\":\"NUMBER\",\"value\":1}}}");
        RuleVariable b = variable("metricB", "API", "{\"apiConfigId\":7,\"resultPath\":\"body.score\",\"requestOverrides\":{\"x\":{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":101,\"code\":\"otherCustomerId\"},\"y\":{\"kind\":\"LITERAL\",\"valueType\":\"NUMBER\",\"value\":1}}}");
        b.setId(2L);
        FakeApiService api = new FakeApiService(responseBody("score", 88));
        VariableSourceResolver resolver = resolver(Arrays.asList(a, b), api, new FakeDbPools(Collections.emptyList()));
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setInvocationCache(new VariableResolutionInvocationCache());
        resolver.resolve(1L, Map.of("customerId", "A", "otherCustomerId", "B"), options);
        assertEquals("不同请求参数必须使用不同的根规则内调用键", 2, api.callCount);
        resolver.resolve(1L, Map.of("customerId", "A", "otherCustomerId", "B"), options);
        assertEquals("同一根规则内相同调用键不能重复调用", 2, api.callCount);
        resolver.resolve(1L, Map.of("customerId", "A", "otherCustomerId", "B"), VariableResolveOptions.defaults());
        assertEquals("新根请求必须重新建立调用缓存", 4, api.callCount);
    }

    @Test
    public void apiVariableUsesRequestOverridesAndResultPath() throws Exception {
        RuleVariable variable = variable("riskScore", "API",
                "{\"apiConfigId\":7,\"resultPath\":\"body.data.score\",\"requestOverrides\":{\"cust\":{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":100,\"code\":\"customerId\"}}}");
        FakeApiService apiService = new FakeApiService(responseBody("data", singletonMap("score", 88)));
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable), apiService, new FakeDbPools(Collections.emptyList()));

        Map<String, Object> params = singletonMap("customerId", "C001");
        Map<String, Object> resolved = resolver.resolve(1L, params);

        assertEquals(88, resolved.get("riskScore"));
        assertEquals(7L, apiService.lastApiConfigId.longValue());
        assertEquals("C001", apiService.lastParams.get("cust"));
    }

    @Test
    public void offlineReplayUsesNullForMissingApiWithoutCallingProvider() throws Exception {
        RuleVariable variable = variable("riskScore", "API",
                "{\"apiConfigId\":7,\"resultPath\":\"body.score\"}");
        FakeApiService apiService = new FakeApiService(responseBody("score", 88));
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable), apiService,
                new FakeDbPools(Collections.emptyList()));
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setOfflineReplay(true);
        options.setRequiredScriptNames(java.util.Set.of("riskScore"));

        Map<String, Object> resolved = resolver.resolve(1L, Collections.emptyMap(), options);

        assertTrue("缺少历史 API 结果时必须显式记录回溯缺口",
                options.getInvocationCache().replayMissingSources().stream()
                        .anyMatch(item -> "riskScore".equals(item.get("scriptName"))));
        assertTrue("离线回溯不得调用线上 API", apiService.callCount == 0);
        assertTrue(resolved.containsKey("riskScore"));
        assertEquals(null, resolved.get("riskScore"));
    }

    @Test
    public void apiVariableRecordsActualAssignmentWithStableCallId() throws Exception {
        RuleVariable variable = variable("riskScore", "API",
                "{\"apiConfigId\":7,\"resultPath\":\"body.score\"}");
        Map<String, Object> response = responseBody("score", 88);
        response.put("callId", "call-assignment-1");
        response.put("externalCall", Map.of("traceId", "DS001"));
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable),
                new FakeApiService(response), new FakeDbPools(Collections.emptyList()));
        RecordingRuntimeCallLogService logs = new RecordingRuntimeCallLogService();
        setField(resolver, "runtimeCallLogService", logs);

        Map<String, Object> resolved = resolver.resolve(1L, Collections.emptyMap());

        assertEquals(88, resolved.get("riskScore"));
        RuleRuntimeCallLog assignment = logs.logs.stream()
                .filter(item -> "API_ASSIGNMENT".equals(item.getActionType()))
                .findFirst().orElseThrow();
        assertEquals("call-assignment-1", assignment.getCallId());
        assertEquals("riskScore", assignment.getTargetCode());
        assertTrue(assignment.getTraceSteps().contains("EXTERNAL_ASSIGNMENT"));
        assertTrue(assignment.getResponseBody().contains("riskScore"));
    }

    @Test
    public void apiVariableUsesStableRequestOverride() throws Exception {
        RuleVariable variable = variable("riskScore", "API",
                "{\"apiConfigId\":7,\"resultPath\":\"body.score\",\"requestOverrides\":{\"cust\":{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":100,\"code\":\"customerId\"}}}");
        FakeApiService apiService = new FakeApiService(responseBody("score", 88));
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable), apiService, new FakeDbPools(Collections.emptyList()));

        Map<String, Object> resolved = resolver.resolve(1L, singletonMap("customerId", "C001"));

        assertEquals(88, resolved.get("riskScore"));
        assertEquals("C001", apiService.lastParams.get("cust"));
    }

    @Test
    public void apiVariablesShareSameResponseWithinOneResolve() throws Exception {
        RuleVariable scoreV1 = variable("hscreditScoreV1", "API",
                "{\"apiConfigId\":7,\"resultPath\":\"body.v1\",\"requestOverrides\":{\"request_id\":{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":102,\"code\":\"requestId\"}}}");
        RuleVariable scoreV2 = variable("hscreditScoreV2", "API",
                "{\"apiConfigId\":7,\"resultPath\":\"body.v2\",\"requestOverrides\":{\"request_id\":{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":102,\"code\":\"requestId\"}}}");
        scoreV2.setId(2L);
        Map<String, Object> score = new LinkedHashMap<>();
        score.put("v1", 661.8);
        score.put("v2", 0.064);
        FakeApiService apiService = new FakeApiService(responseBody(score));
        VariableSourceResolver resolver = resolver(Arrays.asList(scoreV1, scoreV2), apiService, new FakeDbPools(Collections.emptyList()));

        Map<String, Object> resolved = resolver.resolve(1L, singletonMap("requestId", "REQ001"));

        assertEquals(661.8, ((Number) resolved.get("hscreditScoreV1")).doubleValue(), 0.000001);
        assertEquals(0.064, ((Number) resolved.get("hscreditScoreV2")).doubleValue(), 0.000001);
        assertEquals(1, apiService.callCount);
    }

    @Test
    public void sourceVariableNeverTreatsCallerInputAsAnEngineResult() throws Exception {
        RuleVariable variable = variable("riskScore", "API", "{\"apiConfigId\":7,\"resultPath\":\"body.score\"}");
        FakeApiService apiService = new FakeApiService(responseBody("score", 88));
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable), apiService, new FakeDbPools(Collections.emptyList()));

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("riskScore", 99);
        Map<String, Object> resolved = resolver.resolve(1L, params);

        assertEquals(88, resolved.get("riskScore"));
        assertEquals(1, apiService.callCount);
    }

    @Test
    public void apiStatusForcesLookupAndCapturesCacheAndOriginMetadata() throws Exception {
        RuleVariable variable = variable("riskScore", "API", "{\"apiConfigId\":7,\"resultPath\":\"body.score\"}");
        Map<String, Object> response = responseBody("score", 88);
        response.put("success", true);
        response.put("cacheConfigured", true);
        response.put("cacheStatus", "HIT");
        response.put("dataOrigin", "CACHE");
        FakeApiService apiService = new FakeApiService(response);
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable), apiService, new FakeDbPools(Collections.emptyList()));
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setRequiredScriptNames(new LinkedHashSet<String>());
        options.setStatusReferenceKeys(new LinkedHashSet<>(Collections.singletonList("VARIABLE:1")));

        Map<String, Object> resolved = resolver.resolve(1L, singletonMap("riskScore", 99), options);

        assertEquals(88, resolved.get("riskScore"));
        assertEquals(1, apiService.callCount);
        assertEquals("SUCCESS", options.getSourceStates().get("VARIABLE:1").get("OUTCOME"));
        assertEquals("HIT", options.getSourceStates().get("VARIABLE:1").get("CACHE_STATE"));
        assertEquals("CACHE", options.getSourceStates().get("VARIABLE:1").get("DATA_ORIGIN"));
        assertEquals("TRUE", options.getSourceStates().get("VARIABLE:1").get("CACHE_CONFIGURED"));
    }

    @Test
    public void apiFallbackCanReportTimeoutAndStaleCacheAtTheSameTime() throws Exception {
        RuleVariable variable = variable("riskScore", "API", "{\"apiConfigId\":7,\"resultPath\":\"body.score\"}");
        Map<String, Object> response = responseBody("score", 81);
        response.put("success", false);
        response.put("sourceOutcome", "TIMEOUT");
        response.put("fallback", true);
        response.put("cacheConfigured", true);
        response.put("cacheStatus", "STALE");
        response.put("dataOrigin", "STALE_CACHE");
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable),
                new FakeApiService(response), new FakeDbPools(Collections.emptyList()));
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setRequiredScriptNames(new LinkedHashSet<String>());
        options.setStatusReferenceKeys(new LinkedHashSet<>(Collections.singletonList("VARIABLE:1")));

        Map<String, Object> resolved = resolver.resolve(1L, Collections.emptyMap(), options);

        assertEquals(81, resolved.get("riskScore"));
        Map<String, Object> state = options.getSourceStates().get("VARIABLE:1");
        assertEquals("TIMEOUT", state.get("OUTCOME"));
        assertEquals("TRUE", state.get("FALLBACK_USED"));
        assertEquals("HIT", state.get("CACHE_STATE"));
        assertEquals("STALE_CACHE", state.get("DATA_ORIGIN"));
    }

    @Test
    public void constantAlwaysOverridesCallerInputAndKeepsEmptyString() throws Exception {
        RuleVariable variable = variable("EMPTY_STRING", "CONSTANT", null);
        variable.setVarType("STRING");
        variable.setDefaultValue("");
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("EMPTY_STRING", "tampered");

        Map<String, Object> resolved = resolver.resolve(1L, params);

        assertEquals("", resolved.get("EMPTY_STRING"));
    }

    @Test
    public void resolveIntoContinuesOnExactTargetMap() throws Exception {
        RuleVariable variable = variable("CREDIT_AMOUNT", "CONSTANT", null);
        variable.setVarType("INTEGER");
        variable.setDefaultValue("5000");
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()));
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("CREDIT_AMOUNT", 3000);

        Map<String, Object> resolved = resolver.resolveInto(
                1L, values, VariableResolveOptions.defaults());

        assertSame(values, resolved);
        assertEquals(5000, resolved.get("CREDIT_AMOUNT"));
    }

    @Test
    public void constantResolvesPositiveInfinityAsFiniteDoubleBound() throws Exception {
        RuleVariable variable = variable("POSITIVE_INFINITY", "CONSTANT", null);
        variable.setVarType("DOUBLE");
        variable.setDefaultValue("Infinity");
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()));

        Map<String, Object> resolved = resolver.resolve(1L, Collections.emptyMap());

        assertEquals(Double.MAX_VALUE, resolved.get("POSITIVE_INFINITY"));
    }

    @Test
    public void testVariableForcesSourceLookupEvenWhenInputHasSameKey() throws Exception {
        RuleVariable variable = variable("riskScore", "API", "{\"apiConfigId\":7,\"resultPath\":\"body.score\"}");
        FakeApiService apiService = new FakeApiService(responseBody("score", 88));
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable), apiService, new FakeDbPools(Collections.emptyList()));

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("riskScore", 99);
        Map<String, Object> result = resolver.testVariable(1L, params);

        assertEquals(88, result.get("resolvedValue"));
        assertEquals("PRESENT", ((Map<?, ?>) result.get("sourceEvidence")).get("SOURCE_VALUE"));
        assertEquals(1, apiService.callCount);
    }

    @Test
    public void onlineTestDistinguishesMissingInputAndDatabaseReturningNoRows() throws Exception {
        RuleVariable input = variable("age", "INPUT", "{}");
        var resolver = resolver(Collections.singletonList(input), new FakeApiService(responseBody("score", 1)),
                new FakeDbPools(Collections.emptyList()));
        var absent = resolver.testVariable(1L, Map.of());
        assertEquals("ABSENT", ((Map<?, ?>) absent.get("sourceEvidence")).get("SOURCE_VALUE"));
        var zero = resolver.testVariable(1L, Map.of("age", 0));
        assertEquals(0, zero.get("resolvedValue"));
        assertEquals("PRESENT", ((Map<?, ?>) zero.get("sourceEvidence")).get("SOURCE_VALUE"));

        RuleVariable db = variable("score", "DB", "{\"datasourceId\":3,\"sql\":\"select 1\",\"resultPath\":\"0.score\"}");
        resolver = resolver(Collections.singletonList(db), new FakeApiService(responseBody("score", 1)),
                new FakeDbPools(Collections.emptyList()));
        var evidence = (Map<?, ?>) resolver.testVariable(1L, Map.of()).get("sourceEvidence");
        assertEquals(0, evidence.get("ROW_COUNT"));
        assertEquals("NO_DATA", evidence.get("DATA_STATE"));
    }

    @Test
    public void draftVariableCanBePreviewedWithoutPersistence() throws Exception {
        RuleVariable draft = variable("riskScore", "DB",
                "{\"dbDatasourceId\":3,\"sql\":\"select score from t where id = ?\"," +
                        "\"params\":[{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":100,\"code\":\"customerId\"}],\"resultPath\":\"0.score\"}");
        draft.setId(null);
        draft.setScriptName(null);
        FakeDbPools dbPools = new FakeDbPools(Collections.singletonList(
                singletonMap("score", 88)));
        VariableSourceResolver resolver = resolver(Collections.singletonList(customerIdInput()),
                new FakeApiService(Collections.emptyMap()), dbPools);

        Map<String, Object> result = resolver.previewVariable(
                draft, singletonMap("customerId", "C001"));

        assertEquals(null, result.get("variableId"));
        assertEquals("riskScore", result.get("scriptName"));
        assertEquals(88, result.get("resolvedValue"));
        assertEquals(Collections.singletonList("C001"), dbPools.lastParams);
        assertEquals(Collections.singletonList(singletonMap("score", 88)), result.get("databaseRows"));
    }

    @Test
    public void typedDbParametersPreserveValuesAndResolveFrozenReferenceById() throws Exception {
        RuleVariable input = variable("renamedAge", "INPUT", null);
        input.setId(71L);
        RuleVariable db = variable("dbScore", "DB", "{\"dbDatasourceId\":3,\"sql\":\"SELECT ?, ?, ?, ?, ?\",\"params\":["
                + "{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":71,\"value\":\"oldAge\"},"
                + "{\"kind\":\"LITERAL\",\"valueType\":\"STRING\",\"value\":\"001\"},"
                + "{\"kind\":\"LITERAL\",\"valueType\":\"BOOLEAN\",\"value\":false},"
                + "{\"kind\":\"LITERAL\",\"valueType\":\"NULL\",\"value\":null},"
                + "{\"kind\":\"LITERAL\",\"valueType\":\"NUMBER\",\"value\":\"9007199254740993\"}]}");
        db.setId(72L);
        FakeDbPools pools = new FakeDbPools(Collections.singletonList(singletonMap("score", 88)));
        VariableSourceResolver resolver = resolver(Collections.emptyList(), new FakeApiService(Collections.emptyMap()), pools);
        var options = VariableResolveOptions.defaults();
        options.setRequiredScriptNames(java.util.Set.of("dbScore"));
        var resolved = resolver.resolveIntoSnapshot(java.util.List.of(input, db), Collections.emptyList(), Collections.emptyList(),
                singletonMap("renamedAge", 28), options);
        assertEquals(88, resolved.get("dbScore"));
        assertEquals(Arrays.asList(28, "001", false, null, new java.math.BigDecimal("9007199254740993")), pools.lastParams);
    }

    @Test
    public void sourceVariableIsSkippedWhenNotRequiredByCurrentRule() throws Exception {
        RuleVariable variable = variable("riskScore", "API", "{\"apiConfigId\":7,\"resultPath\":\"body.score\"}");
        FakeApiService apiService = new FakeApiService(responseBody("score", 88));
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable), apiService, new FakeDbPools(Collections.emptyList()));

        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setRequiredScriptNames(new LinkedHashSet<>(Collections.singletonList("amount")));
        Map<String, Object> resolved = resolver.resolve(1L, singletonMap("amount", 100), options);

        assertEquals(null, resolved.get("riskScore"));
        assertEquals(0, apiService.callCount);
    }

    @Test
    public void objectPropertyRequirementResolvesItsSourceVariable() throws Exception {
        RuleVariable variable = variable("api_features", "API",
                "{\"apiConfigId\":7,\"resultPath\":\"body.features\"}");
        FakeApiService apiService = new FakeApiService(
                responseBody("features", singletonMap("credit_score_v1", 712)));
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable), apiService,
                new FakeDbPools(Collections.emptyList()));
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setRequiredScriptNames(new LinkedHashSet<>(
                Collections.singletonList("api_features.credit_score_v1")));

        Map<String, Object> resolved = resolver.resolve(1L, Collections.emptyMap(), options);

        assertEquals(712, ((Map<?, ?>) resolved.get("api_features")).get("credit_score_v1"));
        assertEquals(1, apiService.callCount);
    }

    @Test
    public void suppliedApiObjectCannotSatisfyDottedRequirementsWithoutInvoke() throws Exception {
        RuleVariable variable = variable("api_features", "API",
                "{\"apiConfigId\":7,\"resultPath\":\"body.features\"}");
        variable.setVarType("OBJECT");
        FakeApiService apiService = new FakeApiService(
                responseBody("features", singletonMap("credit_score_v1", 600)));
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable),
                apiService, new FakeDbPools(Collections.emptyList()));
        Map<String, Object> features = mapOf(
                "credit_score_v1", 600,
                "credit_apply_count_1m", 2);
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setRequiredScriptNames(new LinkedHashSet<>(Arrays.asList(
                "api_features.credit_score_v1",
                "api_features.credit_apply_count_1m")));

        Map<String, Object> resolved = resolver.resolve(
                1L, singletonMap("api_features", features), options);

        assertEquals(singletonMap("credit_score_v1", 600), resolved.get("api_features"));
        assertEquals(1, apiService.callCount);
    }

    @Test
    public void explicitEmptyRequiredNamesSkipAllSourceVariables() throws Exception {
        RuleVariable variable = variable("legacyListHit", "LIST", "{\"listId\":9,\"queryField\":\"mobile\"}");
        FakeRuleListService listService = new FakeRuleListService(true);
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()), listService);
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setRequiredScriptNames(new LinkedHashSet<String>());

        Map<String, Object> resolved = resolver.resolve(1L, Collections.emptyMap(), options);

        assertFalse(resolved.containsKey("legacyListHit"));
        assertEquals(null, listService.lastListId);
    }

    @Test
    public void sourceVariableDependenciesResolveBeforeDependentApi() throws Exception {
        RuleVariable apiScore = variable("riskScore", "API",
                "{\"apiConfigId\":7,\"resultPath\":\"body.score\",\"requestOverrides\":{\"score\":{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":2,\"code\":\"dbScore\"}}}");
        RuleVariable dbScore = variable("dbScore", "DB",
                "{\"datasourceId\":3,\"sql\":\"select score from t\",\"maxRows\":1}");
        dbScore.setId(2L);
        FakeApiService apiService = new FakeApiService(responseBody("score", 88));
        FakeDbPools dbPools = new FakeDbPools(Collections.singletonList(singletonMap("score", 72)));
        VariableSourceResolver resolver = resolver(Arrays.asList(apiScore, dbScore), apiService, dbPools);

        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setRequiredScriptNames(new LinkedHashSet<>(Collections.singletonList("riskScore")));
        Map<String, Object> resolved = resolver.resolve(1L, Collections.emptyMap(), options);

        assertEquals(72, resolved.get("dbScore"));
        assertEquals(88, resolved.get("riskScore"));
        assertEquals(72, apiService.lastParams.get("score"));
    }

    @Test
    public void apiVariableCollectsDefaultRequestFieldDependencies() throws Exception {
        RuleVariable apiScore = variable("riskScore", "API", "{\"apiConfigId\":7,\"resultPath\":\"body.score\"}");
        RuleVariable customerId = variable("customerId", "CONSTANT", null);
        customerId.setVarType("STRING");
        customerId.setDefaultValue("C001");
        RuleExternalApiConfig apiConfig = new RuleExternalApiConfig();
        apiConfig.setId(7L);
        apiConfig.setExecutionConfig(ExternalApiTestConfig.request(List.of(ExternalApiTestConfig.field("customerId", "QUERY", "customer", Map.of("kind", "REFERENCE", "refType", "CONSTANT", "refId", 1)))));
        FakeApiService apiService = new FakeApiService(responseBody("score", 88));
        VariableSourceResolver resolver = resolver(Arrays.asList(apiScore, customerId), apiService,
                new FakeDbPools(Collections.emptyList()), new FakeRuleListService(false), null, apiConfig);

        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setRequiredScriptNames(new LinkedHashSet<>(Collections.singletonList("riskScore")));
        Map<String, Object> resolved = resolver.resolve(1L, Collections.emptyMap(), options);

        assertEquals("C001", resolved.get("customerId"));
        assertEquals(88, resolved.get("riskScore"));
        assertEquals("C001", apiService.lastParams.get("customerId"));
    }

    @Test
    public void apiVariableCollectsOverridesAndApiConfigDependenciesTogether() throws Exception {
        RuleVariable apiScore = variable("riskScore", "API",
                "{\"apiConfigId\":7,\"resultPath\":\"body.score\",\"requestOverrides\":{\"request_id\":{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":102,\"code\":\"requestId\"}}}");
        RuleExternalApiConfig apiConfig = new RuleExternalApiConfig();
        apiConfig.setId(7L);
        apiConfig.setExecutionConfig(ExternalApiTestConfig.request(List.of(ExternalApiTestConfig.field("customerId", "QUERY", "customer", ExternalApiTestConfig.reference(100, "customerId")))));
        VariableSourceResolver resolver = resolver(Collections.singletonList(apiScore),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()),
                new FakeRuleListService(false), null, apiConfig);

        assertEquals(new LinkedHashSet<>(Arrays.asList("requestId", "customerId")),
                resolver.collectVariableDependencies(apiScore));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void modelOutputExecutesWithResolvedSourceInputs() throws Exception {
        RuleVariable hyField = variable("HY001", "DB",
                "{\"datasourceId\":3,\"sql\":\"select hy001 from t\",\"maxRows\":1}");
        FakeDbPools dbPools = new FakeDbPools(Collections.singletonList(singletonMap("hy001", 12.5)));
        FakeModelService modelService = new FakeModelService();
        VariableSourceResolver resolver = resolver(Collections.singletonList(hyField),
                new FakeApiService(Collections.emptyMap()), dbPools, new FakeRuleListService(false), modelService);

        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setRequiredScriptNames(new LinkedHashSet<>(Collections.singletonList("score_f1.score")));
        Map<String, Object> resolved = resolver.resolve(1L, Collections.emptyMap(), options);

        assertEquals(12.5, ((Number) resolved.get("HY001")).doubleValue(), 0.000001);
        assertEquals(12.5, ((Number) modelService.lastParams.get("HY001")).doubleValue(), 0.000001);
        Map<String, Object> modelOutput = (Map<String, Object>) resolved.get("score_f1");
        assertEquals(660, modelOutput.get("score"));
    }

    @Test
    public void explicitModelOutputStatusCapturesFailureAndContinues() throws Exception {
        FakeModelService modelService = new FakeModelService() {
            @Override
            public Map<String, Object> execute(Long modelId, Map<String, Object> params) {
                throw new IllegalStateException("model down");
            }
        };
        VariableSourceResolver resolver = resolver(Collections.emptyList(),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()),
                new FakeRuleListService(false), modelService);
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setRequiredScriptNames(new LinkedHashSet<String>());
        options.setStatusReferenceKeys(new LinkedHashSet<>(Collections.singletonList("MODEL_OUTPUT:201")));

        Map<String, Object> resolved = resolver.resolve(1L, Collections.emptyMap(), options);

        assertTrue(resolved.get("score_f1") instanceof Map);
        assertTrue(((Map<?, ?>) resolved.get("score_f1")).isEmpty());
        assertEquals("ERROR", options.getSourceStates().get("MODEL_OUTPUT:201").get("OUTCOME"));
        assertEquals("MISSING", options.getSourceStates().get("MODEL_OUTPUT:201").get("PRESENCE"));
    }

    @Test
    public void structuredModelCapacityFailureEscapesEvenWhenOutputErrorStatusIsSelected() throws Exception {
        for (ExecutionCapacityException.Resource resource : ExecutionCapacityException.Resource.values()) {
            for (boolean statusSelected : new boolean[]{false, true}) {
                FakeModelService models = new FakeModelService() {
                    @Override public Map<String, Object> execute(Long modelId, Map<String, Object> params) {
                        return Map.of("success", false, "error", "capacity unavailable",
                                "executionStatus", "THROTTLED", "capacityResource", resource.name());
                    }
                };
                VariableSourceResolver resolver = resolver(Collections.emptyList(),
                        new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()),
                        new FakeRuleListService(false), models);
                VariableResolveOptions options = VariableResolveOptions.defaults();
                options.setRequiredScriptNames(new LinkedHashSet<>(Collections.singletonList("score_f1.score")));
                if (statusSelected) options.setStatusReferenceKeys(new LinkedHashSet<>(Collections.singletonList("MODEL_OUTPUT:201")));
                ExecutionCapacityException failure = org.junit.Assert.assertThrows(ExecutionCapacityException.class,
                        () -> resolver.resolve(1L, Collections.emptyMap(), options));
                assertEquals(resource, failure.getResource());
                assertTrue(failure.getMessage().contains("score_f1"));
            }
        }
    }

    @Test
    public void unselectedModelFailureKeepsOriginalFailFastBehavior() throws Exception {
        FakeModelService modelService = new FakeModelService() {
            @Override
            public Map<String, Object> execute(Long modelId, Map<String, Object> params) {
                throw new IllegalStateException("model down");
            }
        };
        VariableSourceResolver resolver = resolver(Collections.emptyList(),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()),
                new FakeRuleListService(false), modelService);
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setRequiredScriptNames(new LinkedHashSet<>(Collections.singletonList("score_f1.score")));

        try {
            resolver.resolve(1L, Collections.emptyMap(), options);
            fail("未选择模型状态操作符时应保持原有异常行为");
        } catch (IllegalStateException expected) {
            assertEquals("model down", expected.getMessage());
        }
    }

    @Test
    public void modelParamsCanReadFieldsFromModelFieldsObject() {
        RuleModel model = modelDetail(100L, "score_f1",
                input("HYBASE_X115", "HYBASE_X115"),
                input("HYJH_X54", "HYJH_X54"));
        Map<String, Object> scoreFields = new LinkedHashMap<>();
        scoreFields.put("HYBASE_X115", 2);
        scoreFields.put("HYJH_X54", 3);
        Map<String, Object> resolvedParams = new LinkedHashMap<>();
        resolvedParams.put("score_f1_fields", scoreFields);

        Map<String, Object> modelParams = new VariableSourceResolver().buildModelParams(model, resolvedParams);

        assertEquals(2, modelParams.get("HYBASE_X115"));
        assertEquals(3, modelParams.get("HYJH_X54"));
    }

    @Test
    public void modelParamsResolveSourceAndDefaultOperands() {
        RuleModelInputField score = input("modelScore", "legacyScore");
        score.setSourceOperand("{\"kind\":\"PATH\",\"value\":\"request.score\"}");
        RuleModelInputField fallback = input("fallback", "legacyFallback");
        fallback.setSourceOperand("{\"kind\":\"PATH\",\"value\":\"request.missing\"}");
        fallback.setDefaultOperand("{\"kind\":\"PATH\",\"value\":\"defaults.score\"}");
        RuleModel model = modelDetail(100L, "score_f1", score, fallback);
        Map<String, Object> resolvedParams = new LinkedHashMap<>();
        resolvedParams.put("request", singletonMap("score", 620));
        resolvedParams.put("defaults", singletonMap("score", 600));

        Map<String, Object> modelParams = new VariableSourceResolver().buildModelParams(model, resolvedParams);

        assertEquals(620, modelParams.get("modelScore"));
        assertEquals(600, modelParams.get("fallback"));
    }

    @Test
    public void modelParamsKeepResolvedContextForOutputTransformArguments() {
        RuleModelInputField score = input("modelScore", "request.score");
        RuleModel model = modelDetail(100L, "risk_model", score);
        Map<String, Object> resolvedParams = new LinkedHashMap<>();
        resolvedParams.put("request", singletonMap("score", 0.2));
        resolvedParams.put("baseScore", 600);

        Map<String, Object> modelParams = new VariableSourceResolver().buildModelParams(model, resolvedParams);

        assertEquals(0.2, ((Number) modelParams.get("modelScore")).doubleValue(), 0.000001);
        assertEquals(600, modelParams.get("baseScore"));
        assertEquals(singletonMap("score", 0.2), modelParams.get("request"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void modelTransformDependenciesExcludeCurrentRawOutput() {
        RuleModel detail = modelDetail(100L, "risk_model", input("feature", "request.feature"));
        RuleModelOutputField output = new RuleModelOutputField();
        output.setFieldName("probability");
        output.setTransformOperand("{\"kind\":\"FUNCTION\",\"functionId\":7,\"functionCode\":\"convert\",\"args\":["
                + "{\"kind\":\"REFERENCE\",\"refId\":100,\"refType\":\"MODEL_OUTPUT\",\"code\":\"risk_model.probability\"},"
                + "{\"kind\":\"PATH\",\"value\":\"baseScore\"}]}" );
        detail.setOutputFields(Collections.singletonList(output));
        RuleModelService modelService = new RuleModelService() {
            @Override
            public RuleModel getDetail(Long modelId) {
                return detail;
            }
        };
        VariableSourceResolver resolver = new VariableSourceResolver();
        ReflectionTestUtils.setField(resolver, "ruleModelService", modelService);

        java.util.Set<String> dependencies = ReflectionTestUtils.invokeMethod(resolver, "collectModelInputNames", detail);

        assertEquals(new LinkedHashSet<>(Arrays.asList("request.feature", "baseScore")), dependencies);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void modelExecutesWhenRequiredInputsAreNestedModelFieldsObject() throws Exception {
        FakeModelService modelService = new FakeModelService();
        VariableSourceResolver resolver = resolver(Collections.emptyList(),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()),
                new FakeRuleListService(false), modelService);

        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setRequiredScriptNames(new LinkedHashSet<>(Collections.singletonList("score_f1_fields.HY001")));
        Map<String, Object> scoreFields = singletonMap("HY001", 12.5);
        Map<String, Object> resolved = resolver.resolve(1L, singletonMap("score_f1_fields", scoreFields), options);

        assertEquals(12.5, ((Number) modelService.lastParams.get("HY001")).doubleValue(), 0.000001);
        Map<String, Object> modelOutput = (Map<String, Object>) resolved.get("score_f1");
        assertEquals(660, modelOutput.get("score"));
        assertEquals(660, ((Map<?, ?>) resolved.get("decision")).get("score"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void publishedResolutionExecutesFrozenModelSnapshotInsteadOfCurrentModelRow() {
        RuleModel frozen = modelDetail(100L, "score_f1");
        frozen.setModelContent("AQID");
        RuleModelOutputField output = new RuleModelOutputField();
        output.setId(201L);
        output.setFieldName("score");
        frozen.setOutputFields(Collections.singletonList(output));
        final boolean[] frozenCalled = {false};
        RuleModelService modelService = new RuleModelService() {
            @Override
            public Map<String, Object> executeSnapshot(RuleModel model, Map<String, Object> params,
                                                       Map<Long, RuleFunction> functions) {
                frozenCalled[0] = true;
                return Map.of("success", true, "outputs", Map.of("score", 701));
            }

            @Override
            public Map<String, Object> execute(Long modelId, Map<String, Object> params) {
                fail("发布执行不得读取当前模型主表");
                return Collections.emptyMap();
            }
        };
        VariableSourceResolver resolver = new VariableSourceResolver();
        ReflectionTestUtils.setField(resolver, "ruleModelService", modelService);
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setRequiredScriptNames(new LinkedHashSet<>(Collections.singletonList("score_f1")));

        Map<String, Object> values = resolver.resolveIntoSnapshot(Collections.emptyList(),
                Collections.singletonList(frozen), Collections.emptyList(),
                new LinkedHashMap<>(), options);

        assertTrue(frozenCalled[0]);
        assertEquals(701, ((Map<String, Object>) values.get("score_f1")).get("score"));
    }

    @Test
    public void sourceVariableWaitsForRequiredModelOutput() throws Exception {
        RuleVariable riskBand = variable("riskBand", "API",
                "{\"apiConfigId\":7,\"resultPath\":\"body.band\",\"requestOverrides\":{\"score\":{\"kind\":\"REFERENCE\",\"refType\":\"MODEL_OUTPUT\",\"refId\":1000,\"code\":\"score_f1.score\"}}}");
        FakeApiService apiService = new FakeApiService(responseBody("band", "A"));
        SequencedModelService modelService = new SequencedModelService(
                Collections.singletonList(model(100L, "score_f1")),
                Collections.singletonMap(100L, modelDetail(100L, "score_f1")),
                Collections.singletonMap(100L, singletonMap("score", 660)));
        VariableSourceResolver resolver = resolver(Collections.singletonList(riskBand),
                apiService, new FakeDbPools(Collections.emptyList()), new FakeRuleListService(false), modelService);

        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setRequiredScriptNames(new LinkedHashSet<>(Collections.singletonList("riskBand")));
        Map<String, Object> resolved = resolver.resolve(1L, Collections.emptyMap(), options);

        assertEquals("A", resolved.get("riskBand"));
        assertEquals(660, apiService.lastParams.get("score"));
        assertEquals(Collections.singletonList("score_f1"), modelService.executeOrder);
    }

    @Test
    public void modelDependencyExecutesBeforeDependentModel() throws Exception {
        SequencedModelService modelService = new SequencedModelService(
                Arrays.asList(model(200L, "final_model"), model(100L, "score_f1")),
                mapOf(
                        200L, modelDetail(200L, "final_model", input("upstreamScore", "score_f1.score")),
                        100L, modelDetail(100L, "score_f1")
                ),
                mapOf(
                        200L, singletonMap("finalScore", 760),
                        100L, singletonMap("score", 660)
                ));
        VariableSourceResolver resolver = resolver(Collections.emptyList(),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()),
                new FakeRuleListService(false), modelService);

        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setRequiredScriptNames(new LinkedHashSet<>(Collections.singletonList("final_model.finalScore")));
        Map<String, Object> resolved = resolver.resolve(1L, Collections.emptyMap(), options);

        assertEquals(Arrays.asList("score_f1", "final_model"), modelService.executeOrder);
        assertEquals(660, modelService.paramsByModelId.get(200L).get("upstreamScore"));
        assertEquals(760, ((Map<?, ?>) resolved.get("final_model")).get("finalScore"));
    }

    @Test
    public void upstreamOnlyRequiredNamesDoNotExecuteUnreferencedSatisfiedModel() throws Exception {
        SequencedModelService modelService = new SequencedModelService(
                Collections.singletonList(model(100L, "unreferenced_model")),
                Collections.singletonMap(100L, modelDetail(100L, "unreferenced_model",
                        input("feature", "sharedInput"))),
                Collections.singletonMap(100L, singletonMap("score", 660)));
        VariableSourceResolver resolver = resolver(Collections.emptyList(),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()),
                new FakeRuleListService(false), modelService);

        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setRequiredScriptNames(new LinkedHashSet<>(Collections.singletonList("sharedInput")));
        options.setRequiredNamesUpstreamOnly(true);
        resolver.resolve(1L, singletonMap("sharedInput", 12), options);

        assertEquals(Collections.emptyList(), modelService.executeOrder);
    }

    @Test
    public void apiVariableCanUseConstantDefaultAsRequestOverride() throws Exception {
        RuleVariable threshold = variable("riskThreshold", "CONSTANT", null);
        threshold.setVarType("INTEGER");
        threshold.setDefaultValue("700");
        RuleVariable riskBand = variable("riskBand", "API",
                "{\"apiConfigId\":7,\"resultPath\":\"body.band\",\"requestOverrides\":{\"threshold\":{\"kind\":\"REFERENCE\",\"refType\":\"CONSTANT\",\"refId\":1,\"code\":\"riskThreshold\"}}}");
        FakeApiService apiService = new FakeApiService(responseBody("band", "A"));
        VariableSourceResolver resolver = resolver(Arrays.asList(riskBand, threshold),
                apiService, new FakeDbPools(Collections.emptyList()));

        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setRequiredScriptNames(new LinkedHashSet<>(Collections.singletonList("riskBand")));
        Map<String, Object> resolved = resolver.resolve(1L, Collections.emptyMap(), options);

        assertEquals(700, resolved.get("riskThreshold"));
        assertEquals(700, apiService.lastParams.get("threshold"));
        assertEquals("A", resolved.get("riskBand"));
    }

    @Test
    public void dbVariableUsesPreparedParamsAndFirstColumnByDefault() throws Exception {
        RuleVariable variable = variable("riskScore", "DB",
                "{\"datasourceId\":3,\"sql\":\"select score from t where id = ?\",\"params\":[{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":100,\"code\":\"customerId\"}],\"maxRows\":1}");
        FakeDbPools dbPools = new FakeDbPools(Collections.singletonList(singletonMap("score", 72)));
        VariableSourceResolver resolver = resolver(List.of(variable, customerIdInput()), new FakeApiService(Collections.emptyMap()), dbPools);

        Map<String, Object> params = singletonMap("customerId", "C002");
        Map<String, Object> resolved = resolver.resolve(1L, params);

        assertEquals(72, resolved.get("riskScore"));
        assertEquals(3L, dbPools.lastDatasourceId.longValue());
        assertEquals(Collections.singletonList("C002"), dbPools.lastParams);
    }

    @Test
    public void dbVariableUsesReferenceIdEvenWhenCodeIsStale() throws Exception {
        RuleVariable variable = variable("riskScore", "DB",
                "{\"datasourceId\":3,\"sql\":\"select score from t where id = ?\",\"params\":[{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":100,\"code\":\"oldCustomerId\"}],\"maxRows\":1}");
        FakeDbPools dbPools = new FakeDbPools(Collections.singletonList(singletonMap("score", 72)));
        VariableSourceResolver resolver = resolver(List.of(variable, customerIdInput()), new FakeApiService(Collections.emptyMap()), dbPools);

        Map<String, Object> resolved = resolver.resolve(1L, singletonMap("customerId", "C002"));

        assertEquals(72, resolved.get("riskScore"));
        assertEquals(Collections.singletonList("C002"), dbPools.lastParams);
    }

    @Test
    public void sourceVariableCanReturnDefaultWhenLookupFails() throws Exception {
        RuleVariable variable = variable("riskScore", "DB",
                "{\"datasourceId\":3,\"sql\":\"select score from t\",\"exceptionStrategy\":\"RETURN_DEFAULT\",\"fallbackValue\":\"12\"}");
        FakeDbPools dbPools = new FakeDbPools(new IllegalStateException("db down"));
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable), new FakeApiService(Collections.emptyMap()), dbPools);

        Map<String, Object> resolved = resolver.resolve(1L, Collections.emptyMap());

        assertEquals(12, resolved.get("riskScore"));
    }

    @Test
    public void explicitDbErrorStatusContinuesEvenWithOriginalErrorStrategy() throws Exception {
        RuleVariable variable = variable("riskScore", "DB",
                "{\"datasourceId\":3,\"sql\":\"select score from t\"}");
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(new IllegalStateException("db down")));
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setStatusReferenceKeys(new LinkedHashSet<>(Collections.singletonList("VARIABLE:1")));

        Map<String, Object> resolved = resolver.resolve(1L, Collections.emptyMap(), options);

        assertTrue(resolved.containsKey("riskScore"));
        assertEquals(null, resolved.get("riskScore"));
        assertEquals("ERROR", options.getSourceStates().get("VARIABLE:1").get("OUTCOME"));
    }

    @Test
    public void ignoreStrategySuppressesSourceFailureWithoutInventingDefaultValue() throws Exception {
        RuleVariable variable = variable("riskScore", "DB",
                "{\"datasourceId\":3,\"sql\":\"select score from t\",\"exceptionStrategy\":\"IGNORE\"}");
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(new IllegalStateException("db down")));

        Map<String, Object> resolved = resolver.resolve(1L, Collections.emptyMap(), VariableResolveOptions.defaults());

        assertFalse(resolved.containsKey("riskScore"));
    }

    @Test(expected = IllegalStateException.class)
    public void unselectedDbErrorKeepsOriginalFailFastBehavior() throws Exception {
        RuleVariable variable = variable("riskScore", "DB",
                "{\"datasourceId\":3,\"sql\":\"select score from t\"}");
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(new IllegalStateException("db down")));

        resolver.resolve(1L, Collections.emptyMap(), VariableResolveOptions.defaults());
    }

    @Test
    public void databaseAndListSourcesCaptureDataAndMatchStates() throws Exception {
        RuleVariable dbVariable = variable("riskScore", "DB",
                "{\"datasourceId\":3,\"sql\":\"select score from t\",\"maxRows\":1}");
        RuleVariable listVariable = variable("mobileHit", "LIST",
                "{\"listIds\":[9],\"queryOperands\":[{\"kind\":\"PATH\",\"code\":\"mobile\"}],"
                        + "\"combinationMode\":\"ANY_FIELD_ANY_LIST\",\"matchMode\":\"IN_LIST\",\"itemTypes\":[\"MOBILE\"],\"returnMode\":\"BOOLEAN\"}");
        listVariable.setId(2L);
        VariableSourceResolver resolver = resolver(Arrays.asList(dbVariable, listVariable),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()), new FakeRuleListService(true));
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setStatusReferenceKeys(new LinkedHashSet<>(Arrays.asList("VARIABLE:1", "VARIABLE:2")));

        resolver.resolve(1L, singletonMap("mobile", "13800138000"), options);

        assertEquals("NO_DATA", options.getSourceStates().get("VARIABLE:1").get("DATA_STATE"));
        assertEquals("HIT", options.getSourceStates().get("VARIABLE:2").get("MATCH_STATE"));
    }

    @Test
    public void decimalSourceVariableUsesNumericDefaultWhenLookupReturnsNull() throws Exception {
        RuleVariable variable = variable("rate", "DB",
                "{\"datasourceId\":3,\"sql\":\"select rate from t\",\"maxRows\":1}");
        variable.setVarType("DECIMAL");
        variable.setDefaultValue("12.5");
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()));

        Map<String, Object> resolved = resolver.resolve(1L, Collections.emptyMap());

        assertEquals(12.5, ((Number) resolved.get("rate")).doubleValue(), 0.000001);
    }

    @Test
    public void listVariableQueriesConfiguredFieldAndReturnsHitFlag() throws Exception {
        RuleVariable variable = variable("mobileBlackHit", "LIST",
                "{\"listIds\":[9],\"queryOperands\":[{\"kind\":\"REFERENCE\",\"refId\":11,\"refType\":\"VARIABLE\",\"code\":\"request.mobile\"}],"
                        + "\"combinationMode\":\"ANY_FIELD_ANY_LIST\",\"matchMode\":\"IN_LIST\",\"itemTypes\":[\"MOBILE\"],\"returnMode\":\"NUMBER\"}");
        FakeRuleListService listService = new FakeRuleListService(true);
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()), listService);

        Map<String, Object> request = singletonMap("request", singletonMap("mobile", "13800138000"));
        Map<String, Object> resolved = resolver.resolve(1L, request);

        assertEquals(1, resolved.get("mobileBlackHit"));
        assertEquals(9L, listService.lastListId.longValue());
        assertEquals("13800138000", listService.lastContent);
        assertEquals(Collections.singletonList("MOBILE"), listService.lastItemTypes);
        assertEquals("IN_LIST", listService.lastMatchMode);
    }

    @Test
    public void listVariablePassesConfiguredMatchMode() throws Exception {
        RuleVariable variable = variable("mobileNotBlack", "LIST",
                "{\"listIds\":[9],\"queryOperands\":[{\"kind\":\"REFERENCE\",\"refId\":11,\"refType\":\"VARIABLE\",\"code\":\"mobile\"}],"
                        + "\"combinationMode\":\"ANY_FIELD_ANY_LIST\",\"matchMode\":\"NOT_IN_LIST\",\"itemTypes\":[\"MOBILE\"],\"returnMode\":\"BOOLEAN\"}");
        FakeRuleListService listService = new FakeRuleListService(true);
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()), listService);

        Map<String, Object> request = singletonMap("mobile", "13800138000");
        Map<String, Object> resolved = resolver.resolve(1L, request);

        assertEquals(Boolean.TRUE, resolved.get("mobileNotBlack"));
        assertEquals("NOT_IN_LIST", listService.lastMatchMode);
    }

    @Test
    public void listLogPreservesOperandMetadataAlongsideActualValues() throws Exception {
        RuleVariable variable = variable("matchMetadata", "LIST", """
                {"listIds":[9],"queryOperands":[
                    {"kind":"REFERENCE","refType":"VARIABLE","refId":100,"label":"客户标识","code":"customerId","valueType":"STRING","versionMode":"LATEST","version":2},
                    {"kind":"REFERENCE","refType":"DATA_OBJECT","refId":201,"label":"客户/手机号","code":"customer.mobile","valueType":"STRING"},
                    {"kind":"REFERENCE","refType":"MODEL_OUTPUT","refId":301,"label":"风险模型/评分","code":"risk.score","valueType":"NUMBER"},
                    {"kind":"LITERAL","valueType":"BOOLEAN","value":false}],
                 "combinationMode":"ANY_FIELD_ANY_LIST","matchMode":"IN_LIST","itemTypes":[],"returnMode":"BOOLEAN"}
                """);
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()), new FakeRuleListService(false));
        RecordingRuntimeCallLogService logs = new RecordingRuntimeCallLogService();
        setField(resolver, "runtimeCallLogService", logs);

        resolver.resolve(1L, Map.of("customerId", "test-customer", "customer", Map.of("mobile", "test-mobile"), "risk", Map.of("score", 0)));

        RuleRuntimeCallLog log = logs.logs.stream().filter(item -> "LIST".equals(item.getModuleType())).findFirst().orElseThrow();
        var request = com.alibaba.fastjson.JSON.parseObject(log.getRequestBody());
        assertEquals(Arrays.asList("test-customer", "test-mobile", 0, false), request.getJSONArray("queryValues"));
        var metadata = request.getJSONArray("queryOperands");
        assertEquals(4, metadata.size());
        assertEquals("客户标识", metadata.getJSONObject(0).getString("label"));
        assertEquals("100", metadata.getJSONObject(0).get("refId"));
        assertEquals("LATEST", metadata.getJSONObject(0).getString("versionMode"));
        assertEquals("DATA_OBJECT", metadata.getJSONObject(1).getString("refType"));
        assertEquals("risk.score", metadata.getJSONObject(2).getString("code"));
        assertEquals(Map.of("kind", "LITERAL"), metadata.getJSONObject(3));
        assertFalse(com.alibaba.fastjson.JSON.parseObject(log.getResponseBody()).getBooleanValue("hit"));
        assertEquals("[[false],[false],[false],[false]]",
                com.alibaba.fastjson.JSON.parseObject(log.getResponseBody()).getJSONArray("matchMatrix").toJSONString());
    }

    @Test
    public void listOperandMetadataKeepsFixedBindingsWithoutCopyingSourceInternals() {
        var source = com.alibaba.fastjson.JSON.parseArray("""
                [{"kind":"REFERENCE","refType":"MODEL_OUTPUT","refId":9007199254740993,"code":"risk.score","label":"评分","valueType":"NUMBER",
                  "versionMode":"FIXED","versionId":9007199254740995,"version":7,"displayVersion":2,"versionSource":"BUSINESS_VERSION",
                  "sourceConfig":{"password":"do-not-log"},"constantValue":"do-not-log"},
                 {"kind":"FUNCTION","functionId":8,"functionCode":"strUpper","label":"转大写","valueType":"STRING","args":[{"value":"do-not-log"}]},
                 {"kind":"PATH","value":"customer.mobile"}]
                """);
        var metadata = VariableSourceResolver.listQueryOperandMetadata(source);
        assertEquals("9007199254740993", metadata.get(0).get("refId"));
        assertEquals("9007199254740995", metadata.get(0).get("versionId"));
        assertEquals("FIXED", metadata.get(0).get("versionMode"));
        assertEquals("BUSINESS_VERSION", metadata.get(0).get("versionSource"));
        assertEquals(2, metadata.get(0).get("displayVersion"));
        assertEquals(7, metadata.get(0).get("version"));
        assertEquals("strUpper", metadata.get(1).get("functionCode"));
        assertEquals("customer.mobile", metadata.get(2).get("code"));
        assertFalse(com.alibaba.fastjson.JSON.toJSONString(metadata).contains("do-not-log"));
        assertTrue(source.getJSONObject(0).containsKey("sourceConfig"));
        source.getJSONObject(0).put("label", "later name");
        assertEquals("评分", metadata.get(0).get("label"));
    }

    @Test(expected = IllegalStateException.class)
    public void listVariableRejectsLegacySingleFieldConfiguration() throws Exception {
        RuleVariable variable = variable("legacyListHit", "LIST",
                "{\"listId\":9,\"queryField\":\"mobile\"}");
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()),
                new FakeRuleListService(true));

        resolver.resolve(1L, singletonMap("mobile", "13800138000"));
    }

    @Test
    public void listVariableDependenciesComeFromEveryNestedQueryOperand() {
        RuleVariable variable = variable("multiListHit", "LIST",
                "{\"listIds\":[9,10],\"queryOperands\":["
                        + "{\"kind\":\"REFERENCE\",\"refId\":11,\"refType\":\"VARIABLE\",\"code\":\"request.mobile\"},"
                        + "{\"kind\":\"FUNCTION\",\"functionId\":21,\"functionCode\":\"strUpper\",\"args\":["
                        + "{\"kind\":\"REFERENCE\",\"refId\":12,\"refType\":\"VARIABLE\",\"code\":\"request.name\"}]}],"
                        + "\"combinationMode\":\"ALL_FIELDS_ANY_LIST\",\"matchMode\":\"IN_LIST\",\"itemTypes\":[],\"returnMode\":\"BOOLEAN\"}");

        assertEquals(new LinkedHashSet<>(Arrays.asList("request.mobile", "request.name")),
                new VariableSourceResolver().collectVariableDependencies(variable));
    }

    @Test
    public void testGroupCanSkipApiSourceAndSetNull() throws Exception {
        RuleVariable variable = variable("riskScore", "API",
                "{\"apiConfigId\":7,\"resultPath\":\"body.score\",\"forceRefresh\":true}");
        FakeApiService apiService = new FakeApiService(responseBody("score", 88));
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable), apiService, new FakeDbPools(Collections.emptyList()));

        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setSkipApiSources(true);
        Map<String, Object> resolved = resolver.resolve(1L, Collections.emptyMap(), options);

        assertEquals(null, resolved.get("riskScore"));
        assertEquals(0, apiService.callCount);
    }

    @Test
    public void testGroupListVariableUsesRequestTimeSnapshot() throws Exception {
        RuleVariable variable = variable("mobileBlackHit", "LIST",
                "{\"listIds\":[9],\"queryOperands\":[{\"kind\":\"REFERENCE\",\"refId\":11,\"refType\":\"VARIABLE\",\"code\":\"mobile\"}],"
                        + "\"combinationMode\":\"ANY_FIELD_ANY_LIST\",\"matchMode\":\"IN_LIST\",\"itemTypes\":[\"MOBILE\"],\"returnMode\":\"NUMBER\"}");
        FakeRuleListService listService = new FakeRuleListService(true);
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable),
                new FakeApiService(Collections.emptyMap()), new FakeDbPools(Collections.emptyList()), listService);

        LocalDateTime requestTime = LocalDateTime.of(2026, 7, 1, 10, 30);
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setListMatchTime(requestTime);
        Map<String, Object> resolved = resolver.resolve(1L, singletonMap("mobile", "13800138000"), options);

        assertEquals(1, resolved.get("mobileBlackHit"));
        assertEquals(requestTime, listService.lastMatchTime);
    }

    @Test
    public void forceRefreshCompletesDependenciesBeforeCallingApi() throws Exception {
        RuleVariable apiScore = variable("riskScore", "API",
                "{\"apiConfigId\":7,\"resultPath\":\"body.score\",\"requestOverrides\":{\"score\":{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":2,\"code\":\"dbScore\"}}}");
        RuleVariable dbScore = variable("dbScore", "DB", "{\"datasourceId\":3,\"sql\":\"select score from t\"}");
        dbScore.setId(2L);
        FakeApiService api = new FakeApiService(responseBody("score", 88));
        VariableSourceResolver resolver = resolver(Arrays.asList(apiScore, dbScore), api,
                new FakeDbPools(Collections.singletonList(singletonMap("score", 72))));
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setForceRefreshSource(true);
        options.setRequiredScriptNames(new LinkedHashSet<>(Collections.singletonList("riskScore")));
        Map<String, Object> result = resolver.resolve(1L, singletonMap("dbScore", 1), options);
        assertEquals(88, result.get("riskScore"));
        assertEquals(72, api.lastParams.get("score"));
    }

    @Test
    public void asyncDependenciesExcludeGeneratedParametersAndIncludePollingInputs() throws Exception {
        RuleVariable variable = variable("result", "API", "{\"apiConfigId\":7}");
        RuleExternalApiConfig config = new RuleExternalApiConfig();
        config.setId(7L); config.setRequestMode("ASYNC");
        config.setExecutionConfig(ExternalApiTestConfig.request(List.of(
                ExternalApiTestConfig.field("customer", "JSON", "customer", ExternalApiTestConfig.reference(100, "customerId")),
                ExternalApiTestConfig.field("callback", "JSON", "callback", ExternalApiTestConfig.path("callbacks.notify.url")))));
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable), new FakeApiService(Collections.emptyMap()),
                new FakeDbPools(Collections.emptyList()), new FakeRuleListService(false), null, config);
        assertEquals(new LinkedHashSet<>(Collections.singletonList("customerId")), resolver.collectVariableDependencies(variable));
        config.setExecutionConfig(ExternalApiTestConfig.request(List.of(
                ExternalApiTestConfig.field("customer", "JSON", "customer", ExternalApiTestConfig.reference(100, "customerId")),
                ExternalApiTestConfig.field("job", "JSON", "job", ExternalApiTestConfig.path("steps.submit.body.id")))));
        assertEquals(new LinkedHashSet<>(Collections.singletonList("customerId")), resolver.collectVariableDependencies(variable));
    }

    @Test
    public void databaseMultipleRowsKeepEverySingleColumnValueAndConfiguredTimeout() throws Exception {
        RuleVariable variable = variable("scores", "DB",
                "{\"datasourceId\":3,\"sql\":\"select score from t\",\"maxRows\":0,\"queryTimeoutSeconds\":30}");
        List<Map<String, Object>> rows = Arrays.asList(singletonMap("score", 72), singletonMap("score", 88));
        FakeDbPools dbPools = new FakeDbPools(rows);
        VariableSourceResolver resolver = resolver(Collections.singletonList(variable), new FakeApiService(Collections.emptyMap()), dbPools);
        assertEquals(rows, resolver.resolve(1L, Collections.emptyMap()).get("scores"));
        assertEquals(0, dbPools.lastMaxRows);
        assertEquals(30, dbPools.lastTimeoutSeconds);
    }

    @Test
    public void interruptedParallelResolutionStopsWaitingBeforeSourcesFinish() throws Exception {
        RuleVariable apiVariable = variable("apiScore", "API",
                "{\"apiConfigId\":7,\"resultPath\":\"body.score\"}");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch exited = new CountDownLatch(1);
        VariableSourceResolver resolver = resolver(Collections.singletonList(apiVariable),
                new ParallelApiService(entered, release), new FakeDbPools(Collections.emptyList()));
        SourceResolutionExecutor executor = new SourceResolutionExecutor(2);
        setField(resolver, "sourceResolutionExecutor", executor);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<Boolean> interrupted = new AtomicReference<>();
        Thread resolution = new Thread(() -> {
            try {
                resolver.resolve(1L, Collections.emptyMap());
            } catch (Throwable e) {
                failure.set(e);
            } finally {
                interrupted.set(Thread.currentThread().isInterrupted());
                exited.countDown();
            }
        });
        try {
            resolution.start();
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            resolution.interrupt();

            assertTrue("interrupted request must not wait for external work", exited.await(1, TimeUnit.SECONDS));
            assertTrue(failure.get() instanceof IllegalStateException);
            assertTrue(failure.get().getCause() instanceof InterruptedException);
            assertEquals(Boolean.TRUE, interrupted.get());
            assertEquals("source is still blocked when caller exits", 1L, release.getCount());
        } finally {
            release.countDown();
            resolution.join(2000);
            executor.close();
        }
    }

    @Test
    public void independentApiAndDbVariablesResolveInTheSameDependencyWave() throws Exception {
        RuleVariable apiVariable = variable("apiScore", "API",
                "{\"apiConfigId\":7,\"resultPath\":\"body.score\"}");
        RuleVariable dbVariable = variable("dbScore", "DB",
                "{\"dbDatasourceId\":3,\"sql\":\"select score from t\",\"resultPath\":\"0.score\"}");
        dbVariable.setId(2L);
        CountDownLatch bothEntered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        ParallelApiService apiService = new ParallelApiService(bothEntered, release);
        ParallelDbPools dbPools = new ParallelDbPools(bothEntered, release);
        VariableSourceResolver resolver = resolver(Arrays.asList(apiVariable, dbVariable), apiService, dbPools);
        SourceResolutionExecutor executor = new SourceResolutionExecutor(2);
        setField(resolver, "sourceResolutionExecutor", executor);
        AtomicReference<Map<String, Object>> resolved = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread resolution = new Thread(() -> {
            try {
                resolved.set(resolver.resolve(1L, Collections.emptyMap()));
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        resolution.start();

        boolean enteredTogether;
        try {
            enteredTogether = bothEntered.await(1, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            resolution.join(2000);
            executor.close();
        }

        assertTrue("independent sources should start before either one finishes", enteredTogether);
        assertFalse(resolution.isAlive());
        assertEquals(null, failure.get());
        assertEquals(88, resolved.get().get("apiScore"));
        assertEquals(72, resolved.get().get("dbScore"));
    }

    @Test
    public void parallelApiVariablesShareOneInvocationForTheSameRequest() throws Exception {
        RuleVariable scoreV1 = variable("scoreV1", "API",
                "{\"apiConfigId\":7,\"resultPath\":\"body.v1\",\"requestOverrides\":{\"requestId\":{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":102,\"code\":\"requestId\"}}}");
        RuleVariable scoreV2 = variable("scoreV2", "API",
                "{\"apiConfigId\":7,\"resultPath\":\"body.v2\",\"requestOverrides\":{\"requestId\":{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":102,\"code\":\"requestId\"}}}");
        scoreV2.setId(2L);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("v1", 61);
        body.put("v2", 72);
        FakeApiService apiService = new FakeApiService(responseBody(body));
        VariableSourceResolver resolver = resolver(Arrays.asList(scoreV1, scoreV2), apiService,
                new FakeDbPools(Collections.emptyList()));
        SourceResolutionExecutor executor = new SourceResolutionExecutor(2);
        setField(resolver, "sourceResolutionExecutor", executor);
        try {
            Map<String, Object> resolved = resolver.resolve(1L, singletonMap("requestId", "R1"));

            assertEquals(61, resolved.get("scoreV1"));
            assertEquals(72, resolved.get("scoreV2"));
            assertEquals(1, apiService.callCount);
        } finally {
            executor.close();
        }
    }

    @Test
    public void parallelWaveMergesSourceStatesAndTraceEventsInVariableOrder() throws Exception {
        RuleVariable first = variable("firstScore", "DB",
                "{\"dbDatasourceId\":1,\"sql\":\"select score\",\"resultPath\":\"0.score\"}");
        RuleVariable second = variable("secondScore", "DB",
                "{\"dbDatasourceId\":2,\"sql\":\"select score\",\"resultPath\":\"0.score\"}");
        second.setId(2L);
        ReverseCompletionDbPools dbPools = new ReverseCompletionDbPools();
        VariableSourceResolver resolver = resolver(Arrays.asList(first, second),
                new FakeApiService(Collections.emptyMap()), dbPools);
        SourceResolutionExecutor executor = new SourceResolutionExecutor(2);
        setField(resolver, "sourceResolutionExecutor", executor);
        setField(resolver, "runtimeTraceService", new RuntimeTraceService());
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setStatusReferenceKeys(new LinkedHashSet<>(Arrays.asList("VARIABLE:1", "VARIABLE:2")));
        List<Map<String, Object>> events = new java.util.ArrayList<>();
        RuntimeContextBridge.bindTraceEventListener(events::add);
        try {
            Map<String, Object> resolved = resolver.resolve(1L, Collections.emptyMap(), options);

            assertEquals(1, resolved.get("firstScore"));
            assertEquals(2, resolved.get("secondScore"));
            assertEquals(Arrays.asList("VARIABLE:1", "VARIABLE:2"),
                    new java.util.ArrayList<>(options.getSourceStates().keySet()));
            assertEquals(Arrays.asList("firstScore", "secondScore"), Arrays.asList(
                    events.get(0).get("resourceCode"), events.get(1).get("resourceCode")));
            assertEquals("SUCCESS", events.get(0).get("status"));
            assertEquals("SUCCESS", events.get(1).get("status"));
        } finally {
            RuntimeContextBridge.clear();
            executor.close();
        }
    }

    private RuleVariable variable(String scriptName, String source, String sourceConfig) {
        RuleVariable variable = new RuleVariable();
        variable.setId(1L);
        variable.setProjectId(1L);
        variable.setScope("PROJECT");
        variable.setVarCode(scriptName);
        variable.setVarLabel(scriptName);
        variable.setScriptName(scriptName);
        variable.setVarType("NUMBER");
        variable.setVarSource(source);
        variable.setSourceConfig(sourceConfig);
        variable.setStatus(1);
        return variable;
    }

    private RuleVariable customerIdInput() {
        RuleVariable input = variable("customerId", "INPUT", null);
        input.setId(100L); input.setVarType("STRING");
        return input;
    }

    private VariableSourceResolver resolver(List<RuleVariable> variables, ExternalApiInvokeService apiService,
                                            DBConnectPools dbPools) throws Exception {
        return resolver(variables, apiService, dbPools, new FakeRuleListService(false));
    }

    private VariableSourceResolver resolver(List<RuleVariable> variables, ExternalApiInvokeService apiService,
                                            DBConnectPools dbPools, RuleListService listService) throws Exception {
        return resolver(variables, apiService, dbPools, listService, null);
    }

    private VariableSourceResolver resolver(List<RuleVariable> variables, ExternalApiInvokeService apiService,
                                            DBConnectPools dbPools, RuleListService listService,
                                            RuleModelService modelService) throws Exception {
        return resolver(variables, apiService, dbPools, listService, modelService, null);
    }

    private VariableSourceResolver resolver(List<RuleVariable> variables, ExternalApiInvokeService apiService,
                                            DBConnectPools dbPools, RuleListService listService,
                                            RuleModelService modelService, RuleExternalApiConfig apiConfig) throws Exception {
        VariableSourceResolver resolver = new VariableSourceResolver();
        setField(resolver, "variableService", new FakeVariableService(variables));
        setField(resolver, "externalApiInvokeService", apiService);
        ExternalApiConsumerService consumer = new ExternalApiConsumerService();
        setField(consumer, "variableService", new FakeVariableService(variables));
        setField(consumer, "apiConfigMapper", Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{RuleExternalApiConfigMapper.class}, (proxy, method, args) -> {
            long id = Long.parseLong(String.valueOf(args[0]));
            RuleExternalApiConfig current = apiConfig == null ? ExternalApiTestConfig.api() : apiConfig;
            current.setId(id); current.setStatus(1);
            var spec = com.alibaba.fastjson.JSON.parseObject(current.getExecutionConfig());
            var fields = spec.getJSONArray("requestFields");
            for (RuleVariable item : variables) {
                if (!"API".equals(item.getVarSource())) continue;
                var binding = com.alibaba.fastjson.JSON.parseObject(item.getSourceConfig());
                if (binding.getLongValue("apiConfigId") != id || binding.getJSONObject("requestOverrides") == null) continue;
                for (String key : binding.getJSONObject("requestOverrides").keySet()) if (fields.stream().noneMatch(raw -> key.equals(((Map<?, ?>) raw).get("id")))) {
                    fields.add(Map.of("id", key, "location", "JSON", "path", key, "overridable", true));
                }
            }
            current.setExecutionConfig(com.hengshucredit.rule.server.artifact.CanonicalJson.write(spec));
            return current;
        }));
        setField(consumer, "invokeService", new ExternalApiInvokeService() {
            @Override Map<String, Object> invokePlanned(ExternalApiRequestPlan plan) { return apiService.invoke(plan.config().getId(), plan.values()); }
        });
        setField(resolver, "externalApiConsumerService", consumer);
        if (apiConfig != null) {
            setField(resolver, "apiConfigMapper", apiConfigMapper(apiConfig));
        }
        setField(resolver, "dbConnectPools", dbPools);
        setField(resolver, "ruleListService", listService);
        setField(resolver, "ruleModelService", modelService);
        return resolver;
    }

    private RuleExternalApiConfigMapper apiConfigMapper(RuleExternalApiConfig apiConfig) {
        return (RuleExternalApiConfigMapper) Proxy.newProxyInstance(
                RuleExternalApiConfigMapper.class.getClassLoader(),
                new Class<?>[]{RuleExternalApiConfigMapper.class},
                (proxy, method, args) -> "selectById".equals(method.getName()) ? apiConfig : null);
    }

    private void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private Map<String, Object> responseBody(String key, Object value) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("body", singletonMap(key, value));
        return response;
    }

    private Map<String, Object> responseBody(Map<String, Object> body) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("body", body);
        return response;
    }

    private Map<String, Object> singletonMap(String key, Object value) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(key, value);
        return map;
    }

    private <K, V> Map<K, V> mapOf(K key1, V value1, K key2, V value2) {
        Map<K, V> map = new LinkedHashMap<>();
        map.put(key1, value1);
        map.put(key2, value2);
        return map;
    }

    private RuleModel model(Long id, String code) {
        RuleModel model = new RuleModel();
        model.setId(id);
        model.setModelCode(code);
        model.setStatus(1);
        return model;
    }

    private RuleModel modelDetail(Long id, String code, RuleModelInputField... inputs) {
        RuleModel model = model(id, code);
        model.setInputFields(inputs == null ? Collections.emptyList() : Arrays.asList(inputs));
        return model;
    }

    private RuleModelInputField input(String fieldName, String scriptName) {
        RuleModelInputField input = new RuleModelInputField();
        input.setFieldName(fieldName);
        input.setScriptName(scriptName);
        input.setStatus(1);
        return input;
    }

    private static class FakeVariableService extends RuleVariableService {
        private final List<RuleVariable> variables;

        private FakeVariableService(List<RuleVariable> variables) {
            this.variables = variables;
        }

        @Override public Map<String, String> buildRefScriptNameMap(Long projectId) {
            Map<String, String> paths = new LinkedHashMap<>(Map.of("VARIABLE:100", "customerId", "VARIABLE:101", "otherCustomerId", "VARIABLE:102", "requestId", "MODEL_OUTPUT:1000", "score_f1.score"));
            for (RuleVariable variable : variables) paths.put(("CONSTANT".equals(variable.getVarSource()) ? "CONSTANT:" : "VARIABLE:") + variable.getId(), variable.getScriptName());
            return paths;
        }
        @Override public Map<String, Object> buildRefConstantValueMap(Long projectId) { return Map.of(); }

        @Override
        public List<RuleVariable> listByProject(Long projectId, String varSource) {
            return variables;
        }

        @Override
        public RuleVariable getById(java.io.Serializable id) {
            for (RuleVariable variable : variables) {
                if (variable.getId() != null && variable.getId().equals(id)) {
                    return variable;
                }
            }
            return null;
        }
    }

    private static class FakeApiService extends ExternalApiInvokeService {
        private final Map<String, Object> response;
        private Long lastApiConfigId;
        private Map<String, Object> lastParams;
        private int callCount;

        private FakeApiService(Map<String, Object> response) {
            this.response = response;
        }

        @Override
        public Map<String, Object> invoke(Long apiConfigId, Map<String, Object> params) {
            this.callCount++;
            this.lastApiConfigId = apiConfigId;
            this.lastParams = params;
            return response;
        }
    }

    private static class RecordingRuntimeCallLogService extends RuleRuntimeCallLogService {
        private final List<RuleRuntimeCallLog> logs = new java.util.ArrayList<>();

        @Override
        public void safeSave(RuleRuntimeCallLog log) {
            logs.add(log);
        }
    }

    private static class FakeDbPools extends DBConnectPools {
        private final List<Map<String, Object>> rows;
        private final RuntimeException error;
        private Long lastDatasourceId;
        private List<Object> lastParams;
        private int lastMaxRows;
        private int lastTimeoutSeconds;

        private FakeDbPools(List<Map<String, Object>> rows) {
            this.rows = rows;
            this.error = null;
        }

        private FakeDbPools(RuntimeException error) {
            this.rows = Collections.emptyList();
            this.error = error;
        }

        @Override
        public List<Map<String, Object>> query(Long datasourceId, String sql, List<Object> params, int maxRows, int queryTimeoutSeconds) {
            if (error != null) {
                throw error;
            }
            this.lastDatasourceId = datasourceId;
            this.lastMaxRows = maxRows;
            this.lastTimeoutSeconds = queryTimeoutSeconds;
            this.lastParams = params == null ? Collections.emptyList() : Arrays.asList(params.toArray());
            return rows;
        }
    }

    private static class FakeSftpPools extends SftpConnectPools {
        private int reads;
        private int uploads;

        @Override
        public RuleSftpDatasource connectionConfig(Long id) {
            RuleSftpDatasource datasource = new RuleSftpDatasource();
            datasource.setId(id);
            datasource.setBasePath("/");
            datasource.setFileNameEncoding("UTF-8");
            datasource.setMaxFileSizeBytes(10 * 1024 * 1024);
            return datasource;
        }

        @Override
        public ReadResult readFileWithRetry(Long datasourceId, String remotePath, int retryCount,
                                            long backoffMs, double backoffMultiplier) {
            reads++;
            return new ReadResult("合同内容".getBytes(java.nio.charset.StandardCharsets.UTF_8), 0);
        }

        @Override
        public byte[] readFileAddress(String address, int maxBytes, int timeoutMs) {
            return "合同内容".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }

        @Override
        public void uploadFileWithRetry(Long datasourceId, String remotePath, byte[] content, int retryCount,
                                        long backoffMs, double backoffMultiplier) {
            uploads++;
        }
    }

    private static class ParallelApiService extends ExternalApiInvokeService {
        private final CountDownLatch entered;
        private final CountDownLatch release;

        private ParallelApiService(CountDownLatch entered, CountDownLatch release) {
            this.entered = entered;
            this.release = release;
        }

        @Override
        public Map<String, Object> invoke(Long apiConfigId, Map<String, Object> params) {
            entered.countDown();
            awaitRelease(release);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("score", 88);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("body", body);
            return response;
        }
    }

    private static class ParallelDbPools extends DBConnectPools {
        private final CountDownLatch entered;
        private final CountDownLatch release;

        private ParallelDbPools(CountDownLatch entered, CountDownLatch release) {
            this.entered = entered;
            this.release = release;
        }

        @Override
        public List<Map<String, Object>> query(Long datasourceId, String sql,
                                               List<Object> params, int maxRows, int queryTimeoutSeconds) {
            entered.countDown();
            awaitRelease(release);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("score", 72);
            return Collections.singletonList(row);
        }
    }

    private static class ReverseCompletionDbPools extends DBConnectPools {
        private final CountDownLatch secondCompleted = new CountDownLatch(1);

        @Override
        public List<Map<String, Object>> query(Long datasourceId, String sql,
                                               List<Object> params, int maxRows, int queryTimeoutSeconds) {
            if (Long.valueOf(1L).equals(datasourceId)) {
                awaitRelease(secondCompleted);
            } else {
                secondCompleted.countDown();
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("score", datasourceId.intValue());
            return Collections.singletonList(row);
        }
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            if (!release.await(2, TimeUnit.SECONDS)) {
                throw new AssertionError("source release timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static class FakeRuleListService extends RuleListService {
        private final boolean hit;
        private Long lastListId;
        private Object lastContent;
        private List<String> lastItemTypes;
        private String lastMatchMode;
        private LocalDateTime lastMatchTime;

        private FakeRuleListService(boolean hit) {
            this.hit = hit;
        }

        @Override
        public boolean hit(Long listId, Object content, List<String> itemTypes) {
            return match(listId, content, itemTypes, "IN_LIST");
        }

        @Override
        public boolean match(Long listId, Object content, List<String> itemTypes, String matchMode) {
            this.lastListId = listId;
            this.lastContent = content;
            this.lastItemTypes = itemTypes;
            this.lastMatchMode = matchMode;
            return hit;
        }

        @Override
        public boolean matchAt(Long listId, Object content, List<String> itemTypes, String matchMode, LocalDateTime matchTime) {
            this.lastMatchTime = matchTime;
            return match(listId, content, itemTypes, matchMode);
        }
    }

    private static class FakeModelService extends RuleModelService {
        private Map<String, Object> lastParams;

        @Override
        public List<RuleModel> listByProject(Long projectId) {
            RuleModel model = new RuleModel();
            model.setId(100L);
            model.setModelCode("score_f1");
            model.setStatus(1);
            return Collections.singletonList(model);
        }

        @Override
        public RuleModel getDetail(Long modelId) {
            RuleModel model = new RuleModel();
            model.setId(modelId);
            model.setModelCode("score_f1");
            RuleModelInputField input = new RuleModelInputField();
            input.setFieldName("HY001");
            input.setScriptName("HY001");
            input.setStatus(1);
            model.setInputFields(Collections.singletonList(input));
            RuleModelOutputField output = new RuleModelOutputField();
            output.setId(201L);
            output.setFieldName("score");
            output.setTargetOperand("{\"kind\":\"PATH\",\"value\":\"decision.score\"}");
            model.setOutputFields(Collections.singletonList(output));
            return model;
        }

        @Override
        public Map<String, Object> execute(Long modelId, Map<String, Object> params) {
            this.lastParams = params;
            Map<String, Object> outputs = new LinkedHashMap<>();
            outputs.put("score", 660);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("outputs", outputs);
            return result;
        }
    }

    private static class SequencedModelService extends RuleModelService {
        private final List<RuleModel> models;
        private final Map<Long, RuleModel> details;
        private final Map<Long, Map<String, Object>> outputs;
        private final List<String> executeOrder = new java.util.ArrayList<>();
        private final Map<Long, Map<String, Object>> paramsByModelId = new LinkedHashMap<>();

        private SequencedModelService(List<RuleModel> models, Map<Long, RuleModel> details,
                                      Map<Long, Map<String, Object>> outputs) {
            this.models = models;
            this.details = details;
            this.outputs = outputs;
        }

        @Override
        public List<RuleModel> listByProject(Long projectId) {
            return models;
        }

        @Override
        public RuleModel getDetail(Long modelId) {
            return details.get(modelId);
        }

        @Override
        public Map<String, Object> execute(Long modelId, Map<String, Object> params) {
            RuleModel detail = details.get(modelId);
            executeOrder.add(detail == null ? String.valueOf(modelId) : detail.getModelCode());
            paramsByModelId.put(modelId, params);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("outputs", outputs.get(modelId));
            return result;
        }
    }
}
