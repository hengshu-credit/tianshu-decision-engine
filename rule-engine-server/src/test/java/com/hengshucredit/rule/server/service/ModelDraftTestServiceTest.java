package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelVersion;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.auth.CredentialCipher;
import com.hengshucredit.rule.server.auth.ProjectAuthProperties;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import com.hengshucredit.rule.server.governance.GovernanceSecretCodec;
import com.hengshucredit.rule.server.governance.ResourceSnapshot;
import com.hengshucredit.rule.server.mapper.RuleModelMapper;
import com.hengshucredit.rule.server.mapper.RuleModelVersionMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.Before;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class ModelDraftTestServiceTest {
    private final GovernanceApprovalRequest request = new GovernanceApprovalRequest();
    private final ModelDraftTestService drafts = new ModelDraftTestService();
    private GovernanceSecretCodec secrets;

    @Before public void setup() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), ""), RuleModel.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), ""), RuleModelVersion.class);
        GovernanceApprovalService approvals = new GovernanceApprovalService() {
            @Override protected GovernanceApprovalRequest requireRequest(Long id) {
                if (!request.getId().equals(id)) throw new IllegalArgumentException("申请不存在");
                return request;
            }
            @Override public List<Long> draftResourceIds(String type, List<Long> ids) { return List.of(7L); }
        };
        request.setId(83L);
        request.setResourceType("MODEL");
        request.setResourceId(7L);
        request.setProjectId(3L);
        request.setApplicant("owner");
        request.setStatus("EDITING");
        var properties = new ProjectAuthProperties();
        properties.setActiveKeyId("test");
        properties.setMasterKeys(Map.of("test", "model-trial-test-local-generated-material"));
        secrets = new GovernanceSecretCodec(new CredentialCipher(properties));
        ReflectionTestUtils.setField(drafts, "approvals", approvals);
        ReflectionTestUtils.setField(drafts, "secrets", secrets);
    }

    @Test public void replacementUsesItsProtectedFileAndMappingWithoutChangingPublishedInference() {
        try (var fixture = new ModelVersionExecutionTest.Fixture()) {
            var published = fixture.capture(ModelVersionExecutionTest.model(1, "OldInput", 1));
            var replacement = ModelVersionExecutionTest.model(1, "NewInput", 100);
            saveSnapshot("UPDATE", replacement, true, null);
            ReflectionTestUtils.setField(fixture.models, "modelVersionTests", fixture.tests);
            ReflectionTestUtils.setField(fixture.models, "modelDraftTests", drafts);
            var context = fixture.models.draftTestContext(7L, 83L, "owner");
            String digest = (String) context.get("configurationDigest");
            assertEquals("NewInput", ((RuleTestSchema) context.get("schema")).getInputs().get(0).getScriptName());
            assertFalse(((Map<?, ?>) context.get("model")).containsKey("modelContent"));
            assertEquals("83", context.get("draftId"));
            assertEquals("7", context.get("modelId"));
            assertEquals("DRAFT", context.get("executionSource"));
            assertEquals(request.getSnapshotDigest(), context.get("snapshotDigest"));
            Map<String,Object> input = Map.of("OldInput", 4, "NewInput", 3);
            var result = fixture.models.executeDraft(7L, 83L, "owner", digest, input);
            assertScore(106, result);
            assertEquals(digest, result.get("configurationDigest"));
            assertFalse(result.containsKey("version"));
            assertScore(9, fixture.tests.execute(published, input));

            replacement.setExecutionTimeoutMs(7000);
            saveSnapshot("UPDATE", replacement, true, null);
            assertThrows(IllegalArgumentException.class, () -> fixture.models.executeDraft(7L, 83L, "owner", digest, input));
            assertThrows(IllegalArgumentException.class, () -> fixture.models.draftTestContext(7L, 83L, "other"));
            assertThrows(IllegalArgumentException.class, () -> fixture.models.draftTestContext(8L, 83L, "owner"));
            request.setStatus("PENDING");
            assertThrows(IllegalArgumentException.class, () -> fixture.models.draftTestContext(7L, 83L, "owner"));
        }
    }

    @Test public void firstUploadCanOnlyUseItsMatchingUnpublishedWorkspaceFile() {
        var model = ModelVersionExecutionTest.model(1, "ApplicationAmount", 2);
        // The uploaded file fields can be tested before a variable binding has been configured.
        model.getInputFields().get(0).setSourceOperand(null);
        model.getInputFields().get(0).setScriptName("exact_input_name");
        saveSnapshot("CREATE", model, false, null);
        model.setPublishedVersion(null);
        model.setStatus(0);
        ReflectionTestUtils.setField(drafts, "models", selectOne(RuleModelMapper.class, model));
        try (var fixture = new ModelVersionExecutionTest.Fixture()) {
            var draft = drafts.load(7L, 83L, "owner");
            var context = fixture.tests.draftContext(draft);
            assertEquals("exact_input_name", ((RuleTestSchema) context.get("schema")).getInputs().get(0).getScriptName());
            assertScore(12, fixture.tests.executeDraft(draft, (String) context.get("configurationDigest"), Map.of("exact_input_name", 5)));
        }
        model.setStatus(1);
        assertThrows(IllegalArgumentException.class, () -> drafts.load(7L, 83L, "owner"));
        model.setStatus(0);
        model.setModelContent(ModelVersionExecutionTest.model(1, "other", 8).getModelContent());
        assertThrows(IllegalArgumentException.class, () -> drafts.load(7L, 83L, "owner"));
    }

    @Test public void configOnlyDraftRequiresTheReferencedImmutableFileAndMatchingDigest() {
        var model = ModelVersionExecutionTest.model(3, "Amount", 12);
        var version = new RuleModelVersion();
        version.setModelId(7L);
        version.setModelContent(model.getModelContent());
        version.setModelDigest(ModelFileStore.contentDigest(version.getModelContent()));
        ReflectionTestUtils.setField(drafts, "versions", selectOne(RuleModelVersionMapper.class, version));
        saveSnapshot("UPDATE", model, false, 122L);
        assertEquals(model.getModelContent(), drafts.load(7L, 83L, "owner").model().getModelContent());
        version.setModelId(8L);
        assertThrows(IllegalArgumentException.class, () -> drafts.load(7L, 83L, "owner"));
        version.setModelId(7L);
        version.setModelDigest("invalid");
        assertThrows(IllegalArgumentException.class, () -> drafts.load(7L, 83L, "owner"));
    }

    private void saveSnapshot(String action, RuleModel model, boolean protectedFile, Long versionId) {
        model.setModelDigest(ModelFileStore.contentDigest(model.getModelContent()));
        Map<String,Object> value = CanonicalJson.readMap(CanonicalJson.write(model));
        if (!protectedFile) value.remove("modelContent");
        if (versionId != null) value.put("_modelContentVersionId", versionId);
        ResourceSnapshot snapshot = secrets.normalize(ResourceSnapshot.ofJson(CanonicalJson.write(value)), Set.of("modelContent"));
        request.setAction(action);
        request.setDraftSnapshotJson(snapshot.snapshotJson());
        request.setSnapshotDigest(Sha256Digests.text(snapshot.snapshotJson()));
        request.setSecretDigest(snapshot.secretDigest());
        request.setSecretPayloadCiphertext(snapshot.secretPayloadCiphertext());
    }

    private static <T> T selectOne(Class<T> mapper, Object row) {
        return mapper.cast(Proxy.newProxyInstance(mapper.getClassLoader(), new Class<?>[]{mapper}, (proxy, method, args) -> {
            if (!"selectOne".equals(method.getName())) throw new AssertionError("意外的数据库操作：" + method.getName());
            return row;
        }));
    }

    private void assertScore(double expected, Map<String,Object> result) {
        assertEquals(Boolean.TRUE, result.get("success"));
        assertEquals(expected, ((Number)((Map<?,?>)result.get("outputs")).get("prediction")).doubleValue(), 0d);
    }
}
