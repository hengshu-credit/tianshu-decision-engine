package com.hengshucredit.rule.server.transfer;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.hengshucredit.rule.core.function.DecisionBuiltinFunctions;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.mapper.RuleFunctionMapper;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.service.FunctionMethodCatalogService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.BeforeClass;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class OfflineFunctionUpdateTest {
    private static final TransferImportOptions OPTIONS = new TransferImportOptions(42L, "PROJECT", "REUSE", "OVERWRITE",
            null, false, null, null, Map.of());
    private static final String PDO = "scoreByBadRatePdo";

    @BeforeClass public static void metadata() {
        OfflineProjectBindingTest.metadata();
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), ""), RuleFunction.class);
    }

    @Test public void sevenArgumentsRequireExplicitUpgradeEvenWithOverwritePolicyAndKeepTargetGlobalId() {
        var fixture = new Fixture(pdo(5, 732L), null);
        var bytes = bundle(pdo(7, 86L));
        assertConflict(fixture, bytes, OPTIONS, "FUNCTION_UPDATE_REQUIRED", "ENABLE_FUNCTION_UPDATE");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> fixture.db.service.apply(bytes, OPTIONS, "operator"))
                .getMessage().contains("勾选更新函数"));
        assertTrue(fixture.db.drafts.isEmpty());
        var update = OPTIONS.withUpdateFunctions(true);
        assertConflict(fixture, bytes, update, "FUNCTION_UPDATE_SELECTED", "OVERWRITE");
        assertEquals(732L, ((Map<?,?>)fixture.db.service.apply(bytes, update, "operator").get("resourceIdMapping")).get("FUNCTION:86"));
        var draft = fixture.db.drafts.get(0);
        assertEquals("UPDATE", draft.getAction());
        assertEquals(Long.valueOf(0L), draft.getProjectId());
        assertEquals(Long.valueOf(732L), draft.getResourceId());
        var config = CanonicalJson.readMap(draft.getSnapshotJson());
        assertEquals(732, config.get("id"));
        assertEquals(0, config.get("projectId"));
        assertEquals("GLOBAL", config.get("scope"));
        assertEquals(7, JSON.parseArray((String)config.get("paramsJson")).size());
        assertTrue(fixture.locked);
    }

    @Test public void legacyPackagesNeverDowngradeCurrentBindingEvenWhenUpdating() {
        var fixture = new Fixture(pdo(7, 732L), null);
        var bytes = bundle(pdo(5, 86L));
        for (var options : List.of(OPTIONS, OPTIONS.withUpdateFunctions(true))) {
            assertEquals(List.of(), fixture.db.previewService.preview(bytes, options).get("conflicts"));
            var result = fixture.db.service.apply(bytes, options, "operator");
            assertEquals(732L, ((Map<?,?>)result.get("resourceIdMapping")).get("FUNCTION:86"));
            assertEquals("REUSED", ((Map<?,?>)((List<?>)result.get("resources")).get(0)).get("status"));
        }
        assertTrue(fixture.db.drafts.isEmpty());
    }

    @Test public void updateCannotSubstituteAnUnregisteredImplementationOrWrongProjectForPlatform() {
        for (String field : List.of("implClass", "implMethod", "implBeanName", "scope", "paramsJson")) {
            var source = pdo(7, 86L);
            source.put(field, switch (field) {
                case "implClass" -> Object.class.getName();
                case "implMethod" -> "toString";
                case "implBeanName" -> "otherBean";
                case "scope" -> "PROJECT";
                default -> ((String)source.get(field)).replace("java.lang.Number", "double");
            });
            var fixture = new Fixture(pdo(5, 732L), null);
            var bytes = bundle(source);
            assertConflict(fixture, bytes, OPTIONS.withUpdateFunctions(true), "FUNCTION_INCOMPATIBLE", "BLOCK");
            assertThrows(IllegalArgumentException.class, () -> fixture.db.service.apply(bytes, OPTIONS.withUpdateFunctions(true), "operator"));
            assertTrue(fixture.db.drafts.isEmpty());
        }
        var counterfeit = pdo(5, 732L);
        counterfeit.put("implType", "SCRIPT");
        var fixture = new Fixture(counterfeit, null);
        assertConflict(fixture, bundle(pdo(7, 86L)), OPTIONS.withUpdateFunctions(true), "FUNCTION_INCOMPATIBLE", "BLOCK");
    }

    @Test public void globalUpgradeRequiresRealGlobalWriteAndApprovePermissions() {
        var scope = new ConsoleProjectAccess.Scope(1L, Set.of(42L),
                Set.of("builtin-function:view", "transfer:import", "builtin-function:edit", "builtin-function:submit", "builtin-function:approve", "approval:submit", "approval:approve"),
                false, false, Map.of());
        var fixture = new Fixture(pdo(5, 732L), scope);
        var bytes = bundle(pdo(7, 86L));
        assertConflict(fixture, bytes, OPTIONS, "FUNCTION_UPDATE_REQUIRED", "ENABLE_FUNCTION_UPDATE");
        assertThrows(ConsoleAccessDeniedException.class, () -> fixture.db.previewService.preview(bytes, OPTIONS.withUpdateFunctions(true)));
        assertThrows(ConsoleAccessDeniedException.class, () -> fixture.db.service.apply(bytes, OPTIONS.withUpdateFunctions(true), "operator"));
        assertTrue(fixture.db.drafts.isEmpty());
    }

    @Test public void selectedOrdinaryFunctionUpdatesItsExistingTargetAfterProjectRemapping() {
        var existing = script(732L, 42L, "return 1;");
        var incoming = script(86L, 7L, "return 2;");
        var fixture = new Fixture(existing, null);
        var bytes = bundle(incoming);
        var update = OPTIONS.withUpdateFunctions(true);
        assertConflict(fixture, bytes, update, "FUNCTION_UPDATE_SELECTED", "OVERWRITE");
        fixture.db.service.apply(bytes, update, "operator");
        var draft = fixture.db.drafts.get(0);
        assertEquals(Long.valueOf(732L), draft.getResourceId());
        assertEquals(Long.valueOf(42L), draft.getProjectId());
        assertEquals("return 2;", CanonicalJson.readMap(draft.getSnapshotJson()).get("implScript"));
    }

    @Test public void businessFunctionGrantsCannotApproveUpdatesToPersistedBuiltinTarget() {
        var permissions = Set.of("builtin-function:view", "function:view", "function:edit", "function:submit", "function:approve",
                "transfer:import", "approval:submit", "approval:approve");
        var scope = new ConsoleProjectAccess.Scope(1L, Set.of(), permissions, true, true, Map.of());
        var fixture = new Fixture(pdo(5, 732L), scope);
        assertThrows(ConsoleAccessDeniedException.class, () -> fixture.db.service.apply(
                bundle(pdo(7, 86L)), OPTIONS.withUpdateFunctions(true), "operator"));
        assertTrue(fixture.db.drafts.isEmpty());
    }

    @Test public void setMembersCompareMappedDesiredFunctionsAndKeepTheirOwnSelectionAfterEarlierMemberUpdates() {
        var before = new Fixture(script(732L, 42L, "return 1;"), null);
        var update = OPTIONS.withUpdateFunctions(true);
        var codec = new TransferBundleCodec();
        var first = codec.decodeDeferred(bundle(script(86L, 7L, "return 2;")));
        var second = codec.decodeDeferred(bundle(script(99L, 8L, "return 2;")));
        var different = codec.decodeDeferred(bundle(script(99L, 8L, "return 3;")));
        var planA = before.db.previewService.preview(first, update, TransferProgress.NONE, true, true);
        var planB = before.db.previewService.preview(second, update, TransferProgress.NONE, true, true);
        var planC = before.db.previewService.preview(different, update, TransferProgress.NONE, true, true);
        var signature = ((Map<?,?>)planA.get("desiredSignatures")).get("FUNCTION:86");
        assertNotNull(signature);
        assertEquals(signature, ((Map<?,?>)planB.get("desiredSignatures")).get("FUNCTION:99"));
        assertNotEquals(signature, ((Map<?,?>)planC.get("desiredSignatures")).get("FUNCTION:99"));
        var candidates = ((List<?>)planB.get("overwriteCandidates")).stream().map(TransferOverwriteCandidate.class::cast).toList();
        assertEquals(1, candidates.size());
        var confirmed = update.withOverwriteSelection(Map.of("FUNCTION:99",candidates.get(0).token()));
        var after = new Fixture(script(732L, 42L, "return 2;"), null);
        var applied = after.db.service.apply(second, confirmed, "operator", TransferInstallationBindings.Profile.EMPTY, true, false,
                TransferProgress.NONE, candidates);
        assertEquals("REUSED", ((Map<?,?>)((List<?>)applied.get("resources")).get(0)).get("status"));
        var skipped = after.db.service.apply(second, update.withOverwriteSelection(Map.of()), "operator", TransferInstallationBindings.Profile.EMPTY,
                true, false, TransferProgress.NONE, candidates);
        assertEquals("SKIPPED", ((Map<?,?>)((List<?>)skipped.get("resources")).get(0)).get("status"));
        assertTrue(after.db.drafts.isEmpty());
    }

    @Test public void changingNativeTargetToScriptStillRequiresNativePermission() {
        var existing = script(732L, 42L, "return 1;");
        existing.put("implType", "BEAN");
        existing.put("implBeanName", "customFunctions");
        var access = new ConsoleProjectAccess.Scope(1L, Set.of(42L), Set.of("function:view", "transfer:import",
                "function:edit", "function:submit", "function:approve", "approval:submit", "approval:approve"));
        var fixture = new Fixture(existing, access);
        var bytes = bundle(script(86L, 7L, "return 2;"));
        assertThrows(ConsoleAccessDeniedException.class, () -> fixture.db.service.apply(bytes, OPTIONS.withUpdateFunctions(true), "operator"));
        assertTrue(fixture.db.drafts.isEmpty());
    }

    private static void assertConflict(Fixture fixture, byte[] bytes, TransferImportOptions options, String type, String action) {
        var result = fixture.db.previewService.preview(bytes, options);
        var conflicts = (List<?>)result.get("conflicts");
        assertEquals(1, conflicts.size());
        var conflict = (TransferConflict)conflicts.get(0);
        assertEquals(type, conflict.conflictType());
        assertEquals(action, conflict.recommendedAction());
        var row = (Map<?,?>)((List<?>)result.get("resources")).get(0);
        assertEquals(false, row.get("reviewable"));
        assertFalse(row.containsKey("selectedAction"));
    }

    private static Map<String,Object> script(long id, long project, String body) {
        return new LinkedHashMap<>(Map.of("id", id, "scope", "PROJECT", "projectId", project, "funcCode", "testCalculation",
                "funcName", "测试函数", "returnType", "NUMBER", "implType", "SCRIPT", "implScript", body, "status", 1));
    }

    private static Map<String,Object> pdo(int arity, long id) {
        var types = arity == 5 ? List.of("double", "double", "double", "double", "java.lang.String")
                : List.of("double", "double", "java.lang.Number", "java.lang.Number", "double", "double", "java.lang.String");
        var parameters = new ArrayList<Map<String,String>>();
        for (String type : types) parameters.add(Map.of("name", "arg" + parameters.size(), "javaType", type,
                "type", "java.lang.String".equals(type) ? "STRING" : "NUMBER"));
        var config = new LinkedHashMap<String,Object>();
        config.put("id", id); config.put("scope", "GLOBAL"); config.put("projectId", 0L);
        config.put("funcCode", PDO); config.put("funcName", PDO); config.put("implType", "JAVA");
        config.put("implClass", DecisionBuiltinFunctions.class.getName()); config.put("implMethod", PDO);
        config.put("paramsJson", CanonicalJson.write(parameters)); config.put("returnType", "NUMBER"); config.put("status", 1);
        return config;
    }

    private static byte[] bundle(Map<String,Object> config) {
        var row = new TransferBundle.Resource("FUNCTION:" + config.get("id"), config, List.of(), List.of());
        return new TransferBundleCodec().encode(new TransferBundle(List.of(row.key()), List.of(row), List.of()));
    }

    private static final class Fixture {
        final OfflineProjectBindingTest.Fixture db = new OfflineProjectBindingTest.Fixture();
        boolean locked;
        Fixture(Map<String,Object> config, ConsoleProjectAccess.Scope scope) {
            var target = JSON.parseObject(CanonicalJson.write(config), RuleFunction.class);
            target.setBuiltIn("GLOBAL".equals(target.getScope()) && PDO.equals(target.getFuncCode()));
            var mapper = (RuleFunctionMapper)Proxy.newProxyInstance(RuleFunctionMapper.class.getClassLoader(),
                    new Class<?>[]{RuleFunctionMapper.class}, (proxy, method, args) -> {
                        assertEquals("selectOne", method.getName());
                        var query = (LambdaQueryWrapper<?>)args[0];
                        locked = query.getSqlSegment().contains("FOR UPDATE");
                        var values = query.getParamNameValuePairs().values();
                        return values.contains(target.getProjectId()) && values.contains(target.getScope())
                                && values.contains(target.getFuncCode()) ? target : null;
                    });
            var access = new ConsoleProjectAccess() { @Override public Scope current() { return scope; } };
            var catalog = new FunctionMethodCatalogService();
            ReflectionTestUtils.setField(catalog, "consoleProjects", access);
            var targets = new TransferFunctionTargets(mapper, access, catalog);
            ReflectionTestUtils.setField(db.service, "functionTargets", targets);
            ReflectionTestUtils.setField(db.previewService, "functionTargets", targets);
        }
    }
}
