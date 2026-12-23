package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.model.dto.GovernanceDraftRequest;
import com.hengshucredit.rule.model.dto.GovernanceReviewRequest;
import com.hengshucredit.rule.model.dto.GovernanceSubmitRequest;
import com.hengshucredit.rule.model.entity.GovernanceApprovalEvent;
import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;
import com.hengshucredit.rule.model.entity.GovernedResource;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import com.hengshucredit.rule.server.mapper.GovernanceApprovalRequestMapper;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService.GovernanceStateException;
import org.junit.Assert;
import org.junit.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

public class GovernanceApprovalServiceTest {
    private TestService modelVersions() {
        var service = new TestService();
        service.resource.setId(5L);
        service.resource.setResourceType("MODEL");
        service.resource.setResourceId(7L);
        service.resource.setEffectiveStatus("ACTIVE");
        service.resource.setEffectiveVersionId(3L);
        service.resource.setEffectiveVersionNo(3);
        for (var version : List.of(service.oldVersion, service.latestVersion)) {
            int number = version == service.oldVersion ? 1 : 3;
            version.setId((long) number);
            version.setResourceType("MODEL");
            version.setResourceId(7L);
            version.setVersionNo(number);
            version.setEffectiveStatus("ACTIVE");
            version.setSnapshotJson("{\"id\":7,\"name\":\"v" + number + "\"}");
        }
        return service;
    }

    @Test public void submitIndependentVersionPreservesProductionAcrossVersionedConfigurationTypes() {
        for (var type : List.of("PROJECT", "VARIABLE", "DATA_OBJECT", "RULE", "MODEL", "EXPERIMENT", "FUNCTION",
                "LIST_LIBRARY", "EXTERNAL_DATASOURCE", "EXTERNAL_API", "DATABASE", "SFTP", "FIELD_VALIDATION", "BILLING_CONFIG")) {
            var service = modelVersions();
            service.resource.setResourceType(type);
            service.oldVersion.setResourceType(type);
            service.latestVersion.setResourceType(type);
            var draft = service.createRestoreDraft(type, 7L, 1L, "NEW", "owner");
            var submit = new GovernanceSubmitRequest();
            submit.setExpectedSnapshotDigest(draft.getSnapshotDigest());
            submit.setPublishMode("NEW_FIXED");
            var request = service.submit(draft.getId(), submit, "owner");
            Assert.assertEquals(type, "NEW_FIXED", request.getPublishMode());
            Assert.assertEquals(type, "PENDING", request.getStatus());
            service.approve(request.getId(), new GovernanceReviewRequest(), "reviewer");
            Assert.assertEquals(type, "APPROVED", request.getStatus());
            Assert.assertEquals(type, Integer.valueOf(4), service.versions.get(0).getDisplayVersion());
            Assert.assertEquals(type, Long.valueOf(3), service.resource.getEffectiveVersionId());
            Assert.assertEquals(type, Integer.valueOf(3), service.resource.getEffectiveVersionNo());
        }
    }

    @Test public void independentBillingApprovalKeepsEffectiveConfigurationAndRecordsSubmittedContent() {
        var service = modelVersions();
        service.resource.setResourceType("BILLING_POLICY");
        service.oldVersion.setResourceType("BILLING_POLICY");
        service.latestVersion.setResourceType("BILLING_POLICY");
        var draft = service.createRestoreDraft("BILLING_POLICY", 7L, 1L, "NEW", "owner");
        var submit = new GovernanceSubmitRequest();
        submit.setExpectedSnapshotDigest(draft.getSnapshotDigest());
        submit.setPublishMode("NEW_FIXED");
        service.submit(draft.getId(), submit, "owner");
        service.approve(draft.getId(), new GovernanceReviewRequest(), "reviewer");
        Assert.assertEquals(Long.valueOf(3), service.resource.getEffectiveVersionId());
        Assert.assertEquals(service.oldVersion.getSnapshotJson(), service.versions.get(0).getSnapshotJson());
        Assert.assertEquals(Integer.valueOf(4), service.versions.get(0).getDisplayVersion());
    }

    @Test public void independentVersionRequiresProductionAndCannotTargetOverwrite() {
        var service = modelVersions();
        var draft = service.createRestoreDraft("MODEL", 7L, 1L, "NEW", "owner");
        var submit = new GovernanceSubmitRequest();
        submit.setPublishMode("NEW_FIXED");
        submit.setExpectedSnapshotDigest(draft.getSnapshotDigest());
        submit.setTargetVersionId(1L);
        Assert.assertThrows(IllegalArgumentException.class, () -> service.submit(draft.getId(), submit, "owner"));
        submit.setTargetVersionId(null);
        service.latestVersion.setEffectiveStatus("DISABLED");
        Assert.assertThrows(IllegalArgumentException.class, () -> service.submit(draft.getId(), submit, "owner"));
        Assert.assertEquals("EDITING", service.request.getStatus());
        Assert.assertTrue(service.versions.isEmpty());
    }

    @Test public void selectingLatestMovesOnlyProductionAfterApproval() {
        var service = modelVersions();
        List<Integer> refreshed = new ArrayList<>();
        ReflectionTestUtils.setField(service, "latestDependencies", new LatestDependencyService() {
            @Override public void refresh(GovernedResource resource, String actor, boolean switching) {
                Assert.assertTrue(switching);
                refreshed.add(resource.getEffectiveVersionNo());
            }
        });
        var request = service.submitLatest("MODEL", 7L, 1L, 3L, "owner");
        Assert.assertEquals("PENDING", request.getStatus());
        Assert.assertEquals("SET_LATEST", request.getPublishMode());
        Assert.assertEquals(service.oldVersion.getSnapshotJson(), request.getSubmittedSnapshotJson());
        Assert.assertEquals(Long.valueOf(3), service.resource.getEffectiveVersionId());
        Assert.assertTrue(refreshed.isEmpty());
        service.approve(request.getId(), new GovernanceReviewRequest(), "reviewer");
        Assert.assertEquals(Long.valueOf(1), service.resource.getEffectiveVersionId());
        Assert.assertEquals(List.of(1), refreshed);
        Assert.assertTrue(service.versions.isEmpty());
        Assert.assertEquals("APPROVED", request.getStatus());
    }

    @Test public void staleLatestOrReplacedHeadCannotBeSelected() {
        var service = modelVersions();
        Assert.assertThrows(GovernanceStateException.class, () -> service.submitLatest("MODEL", 7L, 1L, 2L, "owner"));
        var request = service.submitLatest("MODEL", 7L, 1L, 3L, "owner");
        service.oldVersion.setDeleted(true);
        Assert.assertEquals("CONFLICT", service.approve(request.getId(), new GovernanceReviewRequest(), "reviewer").getStatus());
        Assert.assertEquals(Long.valueOf(3), service.resource.getEffectiveVersionId());
        Assert.assertTrue(service.versions.isEmpty());
    }

    @Test public void submitChoosesTargetIndependentlyAndRejectsStaleDigestAndSnapshot() {
        var service = modelVersions();
        var request = service.createRestoreDraft("MODEL", 7L, 1L, "NEW", "owner");
        service.saveDraftSnapshot(request.getId(), "{\"id\":7,\"name\":\"edited\"}", "owner");
        var submit = new GovernanceSubmitRequest();
        submit.setPublishMode("OVERWRITE");
        submit.setTargetVersionId(1L);
        submit.setExpectedTargetSnapshotId(3L);
        submit.setExpectedSnapshotDigest("stale");
        Assert.assertThrows(GovernanceStateException.class, () -> service.submit(request.getId(), submit, "owner"));
        submit.setExpectedSnapshotDigest(service.request.getSnapshotDigest());
        Assert.assertThrows(GovernanceStateException.class, () -> service.submit(request.getId(), submit, "owner"));
        submit.setExpectedTargetSnapshotId(1L);
        service.submit(request.getId(), submit, "owner");
        Assert.assertEquals(Long.valueOf(1), service.request.getBaseVersionId());
        service.approve(request.getId(), new GovernanceReviewRequest(), "reviewer");
        Assert.assertEquals(Integer.valueOf(1), service.versions.get(0).getDisplayVersion());
        Assert.assertEquals(Long.valueOf(3), service.resource.getEffectiveVersionId());
    }

    @Test public void overwriteRefreshesTheCorrectBusinessLineEvenWhenItIsNotProduction() {
        for (long target : List.of(1L, 3L)) {
            var service = modelVersions();
            var targets = new ArrayList<Long>();
            ReflectionTestUtils.setField(service, "latestDependencies", new LatestDependencyService() {
                @Override public void refreshOverwrite(GovernedResourceVersion version, boolean latest, String actor) {
                    Assert.assertEquals(target == 3L, latest);
                    targets.add(version.getDisplayVersion().longValue());
                }
                @Override public void refresh(GovernedResource resource, String actor, boolean switching) {
                    Assert.fail("覆盖不能仅按最新版刷新");
                }
            });
            var draft = service.createRestoreDraft("MODEL", 7L, 1L, "NEW", "owner");
            service.saveDraftSnapshot(draft.getId(), "{\"id\":7,\"name\":\"updated\"}", "owner");
            var submit = new GovernanceSubmitRequest();
            submit.setPublishMode("OVERWRITE"); submit.setExpectedSnapshotDigest(service.request.getSnapshotDigest());
            submit.setTargetVersionId(target); submit.setExpectedTargetSnapshotId(target);
            service.submit(draft.getId(), submit, "owner");
            Assert.assertTrue(targets.isEmpty());
            service.approve(draft.getId(), new GovernanceReviewRequest(), "reviewer");
            Assert.assertEquals(List.of(target), targets);
            Assert.assertEquals(Long.valueOf(target == 3L ? 44L : 3L), service.resource.getEffectiveVersionId());
        }
    }

    @Test public void overwriteEditingDraftRequiresOwnerResourceAndExpectedDigest() {
        var service = modelVersions();
        var request = service.createRestoreDraft("MODEL", 7L, 1L, "NEW", "owner");
        var copy = new GovernanceDraftRequest();
        copy.setTargetDraftId(request.getId());
        copy.setSourceVersionId(3L);
        copy.setSnapshotJson("{\"id\":7,\"name\":\"edited\"}");
        Assert.assertThrows(GovernanceStateException.class, () -> service.copyDetailDraft(service.resource, copy, "owner"));
        copy.setExpectedSnapshotDigest(request.getSnapshotDigest());
        Assert.assertThrows(GovernanceStateException.class, () -> service.copyDetailDraft(service.resource, copy, "other"));
        var result = service.copyDetailDraft(service.resource, copy, "owner");
        Assert.assertEquals(request.getId(), result.getId());
        Assert.assertEquals(Long.valueOf(3), result.getSourceVersionId());
        Assert.assertEquals(copy.getSnapshotJson(), result.getDraftSnapshotJson());
        Assert.assertEquals(1, service.insertRequestCalls);
    }

    @Test public void unchangedSaveSubmitAndApprovalKeepProductionVersion() {
        TestService service = new TestService();
        service.resource.setId(5L);
        service.resource.setResourceType("VARIABLE");
        service.resource.setResourceId(7L);
        service.resource.setEffectiveStatus("ACTIVE");
        service.resource.setEffectiveVersionId(3L);
        service.latestVersion.setId(3L);
        service.latestVersion.setEffectiveStatus("ACTIVE");
        String original = "{\"id\":7,\"options\":[],\"varCode\":\"Age\",\"updateBy\":\"operator\"}";
        service.latestVersion.setSnapshotJson(original);
        service.effectiveSnapshot = ResourceSnapshot.ofJson(original);
        var draft = new GovernanceDraftRequest();
        draft.setResourceType("VARIABLE"); draft.setResourceId(7L); draft.setAction("UPDATE");
        draft.setSnapshotJson("{\"varCode\":\"Age\",\"description\":null,\"id\":7}");
        assertNoChange(() -> service.createDraft(draft, "owner"));
        Assert.assertTrue(service.createImportDraft(draft, "owner").isEmpty());
        Assert.assertEquals(0, service.insertRequestCalls);
        Assert.assertTrue(service.events.isEmpty());

        draft.setSnapshotJson("{\"id\":7,\"varCode\":\"AgeEdited\"}");
        var saved = service.createDraft(draft, "owner");
        service.preflight(saved.getId(), "owner");
        int events = service.events.size();
        service.saveDraft(saved.getId(), draft, "owner");
        Assert.assertEquals(events, service.events.size());
        Assert.assertNotNull(service.request.getValidationReportJson());
        service.saveDraftSnapshot(saved.getId(), original, "owner");
        assertNoChange(() -> service.submit(saved.getId(), new GovernanceSubmitRequest(), "owner"));
        Assert.assertEquals("EDITING", service.request.getStatus());

        // A request submitted before the guard existed, or a concurrent NEW reaching the same content.
        service.request.setSubmittedSnapshotJson(original);
        service.request.setStatus("PENDING");
        assertNoChange(() -> service.approve(saved.getId(), new GovernanceReviewRequest(), "reviewer"));
        Assert.assertTrue(service.versions.isEmpty());
        Assert.assertEquals(Long.valueOf(3), service.resource.getEffectiveVersionId());
    }

    @Test public void configurationEqualityPreservesCredentialsReferencesAndArrayOrder() {
        var left = new ResourceSnapshot("{\"sourceConfig\":\"{\\\"b\\\":2,\\\"a\\\":1}\",\"refs\":[1,2]}", "ACTIVE", "cipher1", "digest");
        var formatted = new ResourceSnapshot("{\"refs\":[1,2],\"sourceConfig\":\"{ \\\"a\\\":1,\\\"b\\\":2}\"}", "ACTIVE", "cipher2", "digest");
        Assert.assertTrue(ResourceSnapshot.sameConfiguration("VARIABLE", left, formatted));
        Assert.assertFalse(ResourceSnapshot.sameConfiguration("VARIABLE", left, new ResourceSnapshot(formatted.snapshotJson(), "ACTIVE", "new", "rotated")));
        Assert.assertFalse(ResourceSnapshot.sameConfiguration("VARIABLE", left, new ResourceSnapshot(formatted.snapshotJson().replace("[1,2]", "[2,1]"), "ACTIVE", "cipher2", "digest")));
    }

    private static void assertNoChange(Runnable write) {
        Assert.assertEquals("GOVERNANCE_NO_CHANGES", Assert.assertThrows(GovernanceApprovalService.GovernanceStateException.class, write::run).getCode());
    }

    @Test
    public void everyDraftSaveInvalidatesPreflightUntilCheckedAgain() {
        for (String entrypoint : List.of("createDraft", "saveDraft", "saveDraftSnapshot")) {
            TestService service = new TestService();
            service.createDraft(createRuleDraft("review", "原规则"), "owner");
            GovernanceApprovalRequest request = service.request;
            service.preflight(request.getId(), "owner");
            Assert.assertNotNull(request.getValidationReportJson());
            Assert.assertEquals("dep-digest", request.getDependencyDigest());
            GovernanceDraftRequest changed = createRuleDraft("review", "修改后规则");
            if ("createDraft".equals(entrypoint)) service.createDraft(changed, "owner");
            else if ("saveDraft".equals(entrypoint)) service.saveDraft(request.getId(), changed, "owner");
            else service.saveDraftSnapshot(request.getId(), changed.getSnapshotJson(), "owner");
            Assert.assertNull(entrypoint, request.getValidationReportJson());
            Assert.assertNull(entrypoint, request.getDependencyDigest());
            Assert.assertTrue(request.getDraftSnapshotJson().contains("修改后规则"));
            service.preflight(request.getId(), "owner");
            Assert.assertTrue(request.getValidationReportJson().contains("\"valid\":true"));
            Assert.assertEquals("dep-digest", request.getDependencyDigest());
        }
    }

    @Test
    public void trialCredentialsUseOnlyActorsEditableWorkspace() {
        TestService service = new TestService();
        service.request.setId(12L);
        service.request.setResourceType("DATABASE");
        service.request.setResourceId(7L);
        service.request.setActiveResourceKey("DATABASE:7");
        service.request.setStatus("EDITING");
        service.request.setApplicant("alice");
        service.request.setDraftSnapshotJson("{\"id\":7}");
        service.request.setSnapshotDigest("draft-digest");
        service.request.setSecretPayloadCiphertext("protected-draft");
        service.request.setSecretDigest("secret-digest");
        ResourceSnapshot snapshot = service.editableCredentialSnapshot("DATABASE", 7L, "alice");
        Assert.assertEquals("protected-draft", snapshot.secretPayloadCiphertext());
        Assert.assertEquals("{\"id\":7}", snapshot.snapshotJson());
        Assert.assertNull(service.editableCredentialSnapshot("DATABASE", 7L, "bob"));
        service.request.setStatus("PENDING");
        Assert.assertNull(service.editableCredentialSnapshot("DATABASE", 7L, "alice"));
    }

    @Test public void overwriteApprovalConflictsWhenTargetRevisionChanged() {
        var target = new GovernedResourceVersion(); target.setId(2L); target.setVersionNo(2); target.setBusinessVersion(1);
        TestService service = new TestService() {
            @Override public GovernedResourceVersion versionHead(String type, Long id, Long anchor) { return target; }
        };
        service.resource.setId(5L); service.resource.setResourceType("VARIABLE"); service.resource.setResourceId(7L);
        service.resource.setEffectiveVersionId(3L); service.resource.setEffectiveVersionNo(2);
        service.request.setId(12L); service.request.setResourceType("VARIABLE"); service.request.setResourceId(7L);
        service.request.setAction("RESTORE"); service.request.setStatus("PENDING"); service.request.setPublishMode("OVERWRITE");
        service.request.setTargetVersionId(1L); service.request.setExpectedTargetSnapshotId(1L);
        service.request.setSubmittedSnapshotJson("{\"id\":7}");
        service.approve(12L, new GovernanceReviewRequest(), "reviewer");
        Assert.assertEquals("CONFLICT", service.request.getStatus()); Assert.assertTrue(service.versions.isEmpty());
        Assert.assertEquals(Long.valueOf(3), service.resource.getEffectiveVersionId());
    }

    @Test
    public void pythonVersionWorkspaceUsesExactSourceEvenWithAnotherActiveDraft() {
        TestService service = new TestService();
        service.resource.setId(5L); service.resource.setResourceType("MODEL"); service.resource.setResourceId(7L);
        service.resource.setEffectiveVersionId(3L); service.resource.setEffectiveVersionNo(3);
        service.request.setId(9L); service.request.setResourceType("MODEL"); service.request.setResourceId(7L);
        service.request.setActiveResourceKey("MODEL:7"); service.request.setStatus("EDITING");
        var source = service.oldVersion;
        source.setResourceType("MODEL"); source.setResourceId(7L); source.setId(23L);
        source.setVersionNo(2); source.setEffectiveStatus("ACTIVE");
        source.setSnapshotJson("{\"id\":7,\"modelFormat\":\"PYTHON_PACKAGE\",\"_modelContentVersionId\":41}");
        var result = service.openPythonVersionWorkspace(7L, 23L, "owner");
        Assert.assertNotEquals(Long.valueOf(9), result.id());
        Assert.assertEquals(Long.valueOf(23), result.sourceVersionId());
        Assert.assertEquals("NEW", result.publishMode());
        Assert.assertEquals(source.getSnapshotJson(), result.draftSnapshotJson());
        Assert.assertTrue(service.request.getActiveResourceKey().startsWith("MODEL:7:VERSION:"));
        Assert.assertThrows(IllegalArgumentException.class, () -> service.openPythonVersionWorkspace(8L, 23L, "owner"));
        source.setDeleted(true);
        Assert.assertThrows(IllegalArgumentException.class, () -> service.openPythonVersionWorkspace(7L, 23L, "owner"));
        Assert.assertEquals(1, service.insertRequestCalls);
    }

    @Test
    public void independentVersionDraftCanCoexistWithPendingApplication() {
        TestService service = new TestService();
        service.resource.setId(5L); service.resource.setResourceType("VARIABLE"); service.resource.setResourceId(7L);
        service.resource.setEffectiveVersionId(3L); service.resource.setEffectiveVersionNo(3);
        service.request.setId(9L); service.request.setResourceType("VARIABLE"); service.request.setResourceId(7L);
        service.request.setActiveResourceKey("VARIABLE:7"); service.request.setStatus("PENDING");
        var draft = new GovernanceDraftRequest(); draft.setResourceType("VARIABLE"); draft.setResourceId(7L);
        draft.setAction("UPDATE"); draft.setSnapshotJson("{\"id\":7,\"name\":\"next\"}"); draft.setPublishMode("NEW");
        var created = service.createDraft(draft, "owner");
        Assert.assertEquals("EDITING", created.getStatus());
        Assert.assertNotEquals(Long.valueOf(9), created.getId());
        Assert.assertTrue(created.getActiveResourceKey().startsWith("VARIABLE:7:VERSION:"));
        Assert.assertEquals("NEW", created.getPublishMode());
    }

    @Test
    public void newVersionApprovalSurvivesUnrelatedVersionPublication() {
        TestService service = new TestService();
        service.resource.setId(5L); service.resource.setResourceType("VARIABLE"); service.resource.setResourceId(7L);
        service.resource.setEffectiveVersionId(4L); service.resource.setEffectiveVersionNo(4);
        service.request.setId(12L); service.request.setResourceType("VARIABLE"); service.request.setResourceId(7L);
        service.request.setAction("UPDATE"); service.request.setStatus("PENDING"); service.request.setPublishMode("NEW");
        service.request.setBaseVersionId(3L); service.request.setSubmittedSnapshotJson("{\"id\":7}");
        service.request.setDependencyDigest("dep-digest");
        service.approve(12L, new GovernanceReviewRequest(), "reviewer");
        Assert.assertEquals("APPROVED", service.request.getStatus());
        Assert.assertEquals(Integer.valueOf(5), service.versions.get(0).getDisplayVersion());
    }

    @Test
    public void independentFixedVersionKeepsProductionAndNeedsNoOverwriteAnchor() {
        TestService service = new TestService();
        service.resource.setId(5L); service.resource.setResourceType("VARIABLE"); service.resource.setResourceId(7L);
        service.resource.setEffectiveVersionId(4L); service.resource.setEffectiveVersionNo(4);
        service.request.setId(12L); service.request.setResourceType("VARIABLE"); service.request.setResourceId(7L);
        service.request.setAction("UPDATE"); service.request.setStatus("PENDING"); service.request.setPublishMode("NEW_FIXED");
        service.request.setBaseVersionId(3L); service.request.setSubmittedSnapshotJson("{\"id\":7}");
        service.request.setDependencyDigest("dep-digest");
        service.approve(12L, new GovernanceReviewRequest(), "reviewer");
        Assert.assertEquals("APPROVED", service.request.getStatus());
        Assert.assertEquals(Integer.valueOf(5), service.versions.get(0).getDisplayVersion());
        Assert.assertEquals(Long.valueOf(4L),service.resource.getEffectiveVersionId());
        Assert.assertEquals(Integer.valueOf(4),service.resource.getEffectiveVersionNo());
    }

    @Test
    public void staleDraftSaveCannotOverwriteAnotherEdit() {
        TestService service = new TestService();
        service.request.setId(12L); service.request.setResourceType("VARIABLE"); service.request.setStatus("EDITING");
        service.request.setApplicant("owner"); service.request.setSnapshotDigest("new-digest");
        service.request.setDraftSnapshotJson("{\"value\":2}");
        var edit = new GovernanceDraftRequest(); edit.setSnapshotJson("{\"value\":1}"); edit.setExpectedSnapshotDigest("old-digest");
        Assert.assertThrows(GovernanceApprovalService.GovernanceStateException.class, () -> service.saveDraft(12L, edit, "owner"));
        Assert.assertEquals("{\"value\":2}", service.request.getDraftSnapshotJson());
    }

    @Test
    public void reusedOldBusinessVersionMustNotReplaceLatestProductionPointer() {
        assertIsolatedVersionPublication(1, 2);
    }

    @Test
    public void overwriteMustPreserveExplicitProductionPointerEvenWhenItsNumberIsLower() {
        assertIsolatedVersionPublication(3, 2);
    }

    private void assertIsolatedVersionPublication(int target, int latest) {
        TestService service = new TestService();
        service.resource.setId(5L); service.resource.setResourceType("VARIABLE"); service.resource.setResourceId(7L);
        service.resource.setEffectiveVersionId(3L); service.resource.setEffectiveVersionNo(latest);
        service.oldVersion.setId(1L); service.oldVersion.setResourceType("VARIABLE"); service.oldVersion.setResourceId(7L);
        service.oldVersion.setVersionNo(1); service.oldVersion.setBusinessVersion(target); service.oldVersion.setEffectiveStatus("ACTIVE");
        service.request.setId(12L); service.request.setResourceType("VARIABLE"); service.request.setResourceId(7L);
        service.request.setStatus("PENDING"); service.request.setAction("RESTORE"); service.request.setRestoreMode("REUSE");
        service.request.setSourceVersionId(1L); service.request.setBaseVersionId(3L);
        service.request.setSubmittedSnapshotJson("{\"id\":7,\"value\":1}"); service.request.setDependencyDigest("dep-digest");
        service.approve(12L, new GovernanceReviewRequest(), "reviewer");
        Assert.assertEquals("APPROVED", service.request.getStatus());
        Assert.assertEquals(Long.valueOf(3L), service.resource.getEffectiveVersionId());
        Assert.assertEquals(Integer.valueOf(latest), service.resource.getEffectiveVersionNo());
        Assert.assertEquals(Integer.valueOf(target), service.versions.get(0).getDisplayVersion());
    }

    @Test
    public void preflightPassesLifecycleActionToAdapterValidation() {
        ActionAwareService service = new ActionAwareService();
        GovernanceApprovalRequest request = new GovernanceApprovalRequest();
        request.setResourceType("FIELD_VALIDATION");
        request.setResourceId(17L);
        request.setAction("DELETE");

        GovernancePreflightReport report = service.evaluateRequest(
                request, ResourceSnapshot.ofJson("{\"id\":17}"));

        Assert.assertEquals("DELETE", service.validationAction);
        Assert.assertFalse(report.valid());
        Assert.assertEquals("ACTION_BLOCKED",
                report.errors().get(0).code());
    }

    @Test
    public void rejectLeavesEffectiveVersionAndTerminatesDraft() {
        TestService service = new TestService();
        service.resource.setId(7L);
        service.resource.setEffectiveVersionId(3L);
        service.resource.setEffectiveVersionNo(3);
        service.request.setId(12L);
        service.request.setResourceType("RULE");
        service.request.setResourceId(7L);
        service.request.setAction("UPDATE");
        service.request.setStatus("PENDING");
        service.request.setActiveResourceKey("RULE:7");
        service.request.setApplicant("same-user");
        service.request.setBaseVersionId(3L);
        service.oldVersion.setId(3L);
        service.oldVersion.setResourceType("RULE");
        service.oldVersion.setResourceId(7L);
        service.oldVersion.setSnapshotJson("{\"name\":\"effective\"}");
        service.oldVersion.setEffectiveStatus("ACTIVE");

        GovernanceReviewRequest review = new GovernanceReviewRequest();
        review.setComment("字段配置不符合要求");
        service.reject(12L, review, "same-user");

        Assert.assertEquals("REJECTED", service.request.getStatus());
        Assert.assertNull(service.request.getActiveResourceKey());
        Assert.assertEquals(Long.valueOf(3L),
                service.resource.getEffectiveVersionId());
        Assert.assertEquals(Integer.valueOf(3),
                service.resource.getEffectiveVersionNo());
        Assert.assertEquals(1, service.events.size());
        Assert.assertEquals("REJECT", service.events.get(0).getAction());
        Assert.assertEquals("same-user", service.request.getReviewer());
        Assert.assertEquals("REJECTED", service.terminatedStatus);
        Assert.assertEquals(Long.valueOf(7L), service.terminatedResourceId);
        Assert.assertNotNull(service.terminatedEffectiveSnapshot);
        Assert.assertEquals("{\"name\":\"effective\"}",
                service.terminatedEffectiveSnapshot.snapshotJson());
    }

    @Test
    public void rejectedCreateTerminatesAdapterStagingFromRequestSnapshot() {
        TestService service = new TestService();
        service.request.setId(13L);
        service.request.setResourceType("LIST_RECORD_BATCH");
        service.request.setResourceId(0L);
        service.request.setAction("CREATE");
        service.request.setStatus("PENDING");
        service.request.setApplicant("owner");
        service.request.setSubmittedSnapshotJson("{\"batchId\":101}");

        service.reject(13L, new GovernanceReviewRequest(), "owner");

        Assert.assertEquals("REJECTED", service.terminatedStatus);
        Assert.assertNull(service.terminatedResourceId);
        Assert.assertNotNull(service.terminatedCreateSnapshot);
        Assert.assertEquals("{\"batchId\":101}",
                service.terminatedCreateSnapshot.snapshotJson());
    }

    @Test
    public void rejectedRequestIsImmutable() {
        TestService service = new TestService();
        service.request.setId(12L);
        service.request.setStatus("REJECTED");

        try {
            service.saveDraftSnapshot(12L, "{\"name\":\"changed\"}", "user");
            Assert.fail("rejected request must be immutable");
        } catch (GovernanceApprovalService.GovernanceStateException expected) {
            Assert.assertEquals("APPROVAL_STATE_CONFLICT",
                    expected.getCode());
        }
    }

    @Test
    public void anotherUserCannotOverwriteExistingDraft() {
        TestService service = new TestService();
        service.request.setId(12L);
        service.request.setStatus("EDITING");
        service.request.setApplicant("owner");
        service.request.setDraftSnapshotJson("{\"name\":\"owned\"}");

        try {
            service.saveDraftSnapshot(
                    12L, "{\"name\":\"stolen\"}", "other-user");
            Assert.fail("another user must not overwrite an owned draft");
        } catch (GovernanceApprovalService.GovernanceStateException expected) {
            Assert.assertEquals("GOVERNANCE_DRAFT_OWNED_BY_ANOTHER",
                    expected.getCode());
            Assert.assertEquals("{\"name\":\"owned\"}",
                    service.request.getDraftSnapshotJson());
        }
    }

    @Test
    public void anotherUserCannotPreflightSubmitOrCancelOwnedDraft() {
        TestService service = new TestService();
        service.request.setId(12L);
        service.request.setResourceType("RULE");
        service.request.setResourceId(7L);
        service.request.setAction("UPDATE");
        service.request.setStatus("EDITING");
        service.request.setApplicant("owner");
        service.request.setDraftSnapshotJson("{\"name\":\"owned\"}");

        assertOwnedByAnother(() ->
                service.preflight(12L, "other-user"));
        assertOwnedByAnother(() ->
                service.submit(12L, new GovernanceSubmitRequest(),
                        "other-user"));
        assertOwnedByAnother(() ->
                service.cancel(12L, new GovernanceReviewRequest(),
                        "other-user"));
        Assert.assertEquals("EDITING", service.request.getStatus());
        Assert.assertEquals("owner", service.request.getApplicant());
        Assert.assertTrue(service.events.isEmpty());
    }

    @Test
    public void anotherUserCannotReuseDraftForExistingResource() {
        TestService service = new TestService();
        service.resource.setId(5L);
        service.resource.setResourceType("RULE");
        service.resource.setResourceId(7L);
        service.resource.setEffectiveVersionId(3L);
        service.resource.setEffectiveVersionNo(3);
        service.request.setId(12L);
        service.request.setResourceType("RULE");
        service.request.setResourceId(7L);
        service.request.setAction("UPDATE");
        service.request.setStatus("EDITING");
        service.request.setApplicant("owner");
        service.request.setRequestNo("GOV-TEST-12");
        service.request.setActiveResourceKey("RULE:7");
        service.request.setDraftSnapshotJson("{\"name\":\"owned\"}");

        GovernanceDraftRequest draft = new GovernanceDraftRequest();
        draft.setResourceType("RULE");
        draft.setResourceId(7L);
        draft.setAction("UPDATE");
        draft.setSnapshotJson("{\"name\":\"stolen\"}");

        GovernanceApprovalService.GovernanceStateException conflict =
                assertOwnedByAnother(() ->
                        service.createDraft(draft, "other-user"));
        Assert.assertTrue(conflict.getMessage().contains("owner"));
        Assert.assertTrue(conflict.getMessage().contains("GOV-TEST-12"));
        Assert.assertTrue(conflict.getMessage().contains("提交或撤回"));
        Assert.assertEquals("{\"name\":\"owned\"}",
                service.request.getDraftSnapshotJson());
    }

    @Test
    public void equivalentCreateDraftsReuseStableBusinessIdentity() {
        TestService service = new TestService();
        GovernanceDraftRequest firstDraft = createRuleDraft(
                "risk-rule", "初始名称");
        GovernanceApprovalRequest first =
                service.createDraft(firstDraft, "owner");
        Long firstId = first.getId();
        String firstKey = first.getActiveResourceKey();

        GovernanceDraftRequest renamedDraft = createRuleDraft(
                "risk-rule", "修改后的名称");
        GovernanceApprovalRequest reused =
                service.createDraft(renamedDraft, "owner");

        Assert.assertEquals(firstId, reused.getId());
        Assert.assertEquals(firstKey, reused.getActiveResourceKey());
        Assert.assertEquals(1, service.insertRequestCalls);
        Assert.assertTrue(reused.getDraftSnapshotJson()
                .contains("修改后的名称"));
    }

    @Test
    public void equivalentCreateDraftCannotBeClaimedByAnotherUser() {
        TestService service = new TestService();
        service.createDraft(
                createRuleDraft("risk-rule", "初始名称"), "owner");

        assertOwnedByAnother(() -> service.createDraft(
                createRuleDraft("risk-rule", "恶意覆盖"), "other-user"));
        Assert.assertEquals(1, service.insertRequestCalls);
        Assert.assertTrue(service.request.getDraftSnapshotJson()
                .contains("初始名称"));
    }

    @Test
    public void equivalentProjectRuleBindingsReuseTheSameActiveDraft() {
        TestService service = new TestService();
        GovernanceApprovalRequest first = service.createDraft(
                createBindingDraft(30L, 9L), "owner");
        Long firstId = first.getId();
        String firstKey = first.getActiveResourceKey();

        GovernanceApprovalRequest reused = service.createDraft(
                createBindingDraft(30L, 9L), "owner");

        Assert.assertEquals(firstId, reused.getId());
        Assert.assertEquals(
                "RULE_PROJECT_BINDING:CREATE:30:9", firstKey);
        Assert.assertEquals(firstKey, reused.getActiveResourceKey());
        Assert.assertEquals(1, service.insertRequestCalls);
    }

    @Test
    public void differentProjectRuleBindingsUseDifferentActiveKeys() {
        TestService service = new TestService();
        GovernanceApprovalRequest first = service.createDraft(
                createBindingDraft(30L, 9L), "owner");
        String firstKey = first.getActiveResourceKey();
        service.request.setId(null);
        service.request.setActiveResourceKey(null);

        GovernanceApprovalRequest second = service.createDraft(
                createBindingDraft(30L, 10L), "owner");

        Assert.assertNotEquals(firstKey, second.getActiveResourceKey());
        Assert.assertEquals(
                "RULE_PROJECT_BINDING:CREATE:30:10",
                second.getActiveResourceKey());
    }

    @Test
    public void listLibraryCreateDraftUsesScopedCodeIdentity() {
        TestService service = new TestService();
        GovernanceApprovalRequest first = service.createDraft(
                createListLibraryDraft("Mobile_Black", "原名称", 7L),
                "owner");
        String firstKey = first.getActiveResourceKey();

        GovernanceApprovalRequest reused = service.createDraft(
                createListLibraryDraft("Mobile_Black", "修改名称", 7L),
                "owner");

        Assert.assertEquals(first.getId(), reused.getId());
        Assert.assertEquals(firstKey, reused.getActiveResourceKey());
        Assert.assertEquals(1, service.insertRequestCalls);
    }

    @Test
    public void fieldValidationCreateDraftUsesScopedCodeIdentity() {
        TestService service = new TestService();
        GovernanceApprovalRequest first = service.createDraft(
                createFieldValidationDraft(
                        "Mobile_Check", "初始名称", 7L), "owner");
        String firstKey = first.getActiveResourceKey();

        GovernanceApprovalRequest reused = service.createDraft(
                createFieldValidationDraft(
                        "Mobile_Check", "修改名称", 7L), "owner");

        Assert.assertTrue(firstKey.startsWith(
                "FIELD_VALIDATION:CREATE:"));
        Assert.assertEquals(firstKey, reused.getActiveResourceKey());
        Assert.assertEquals(1, service.insertRequestCalls);
    }

    @Test
    public void billingConfigCreateDraftUsesScopedCodeIdentity() {
        TestService service = new TestService();
        GovernanceApprovalRequest first = service.createDraft(
                createBillingConfigDraft(
                        "Engine_Count", "初始名称", 7L), "owner");
        String firstKey = first.getActiveResourceKey();

        GovernanceApprovalRequest reused = service.createDraft(
                createBillingConfigDraft(
                        "Engine_Count", "修改名称", 7L), "owner");

        Assert.assertTrue(firstKey.startsWith(
                "BILLING_CONFIG:CREATE:"));
        Assert.assertEquals(firstKey, reused.getActiveResourceKey());
        Assert.assertEquals(1, service.insertRequestCalls);
    }

    @Test(expected = IllegalArgumentException.class)
    public void projectRuleBindingCreateRequiresPositiveIdReferences() {
        TestService service = new TestService();

        service.createDraft(createBindingDraft(0L, 9L), "owner");
    }

    @Test
    public void concurrentCreateCollisionReturnsStableBusinessConflict() {
        InsertService service = new InsertService();
        GovernanceApprovalRequestMapper mapper =
                (GovernanceApprovalRequestMapper) Proxy.newProxyInstance(
                        GovernanceApprovalRequestMapper.class
                                .getClassLoader(),
                        new Class<?>[]{
                                GovernanceApprovalRequestMapper.class},
                        (proxy, method, args) -> {
                            if ("insert".equals(method.getName())) {
                                throw new DuplicateKeyException(
                                        "duplicate active_resource_key");
                            }
                            return null;
                        });
        ReflectionTestUtils.setField(service, "requestMapper", mapper);

        try {
            service.insert(new GovernanceApprovalRequest());
            Assert.fail("concurrent duplicate draft must be a conflict");
        } catch (GovernanceApprovalService.GovernanceStateException expected) {
            Assert.assertEquals("GOVERNANCE_REQUEST_ALREADY_ACTIVE",
                    expected.getCode());
        }
    }

    @Test
    public void failedApplyPropagatesOriginalCollisionWithoutCommittingConflictState() {
        TestService service = new TestService();
        service.applyCollision = true;
        service.request.setId(12L);
        service.request.setResourceType("RULE");
        service.request.setResourceId(0L);
        service.request.setAction("CREATE");
        service.request.setStatus("PENDING");
        service.request.setSubmittedSnapshotJson(
                "{\"ruleCode\":\"existing\","
                        + "\"ruleName\":\"重复规则\","
                        + "\"modelType\":\"SCRIPT\"}");
        service.request.setSnapshotDigest("snapshot");
        service.request.setDependencyDigest("dep-digest");
        service.request.setActiveResourceKey("RULE:CREATE:key");

        Assert.assertThrows(DuplicateKeyException.class,
                () -> service.approve(12L, new GovernanceReviewRequest(), "reviewer"));
        Assert.assertEquals("PENDING", service.request.getStatus());
        Assert.assertEquals("RULE:CREATE:key", service.request.getActiveResourceKey());
        Assert.assertTrue(service.events.isEmpty());
    }

    @Test
    public void selfApprovalIsNotBlockedByApplicantIdentity() {
        TestService service = new TestService();
        service.request.setId(12L);
        service.request.setStatus("PENDING");
        service.request.setApplicant("same-user");

        Assert.assertTrue(service.canReview(service.request, "same-user"));
    }

    @Test
    public void submitFreezesSnapshotAndDependencyVersion() {
        TestService service = new TestService();
        service.request.setId(12L);
        service.request.setResourceType("RULE");
        service.request.setResourceId(7L);
        service.request.setStatus("EDITING");
        service.request.setApplicant("same-user");
        service.request.setDraftSnapshotJson("{\"name\":\"v4\"}");
        GovernanceSubmitRequest submit = new GovernanceSubmitRequest();
        submit.setComment("申请发布");

        service.submit(12L, submit, "same-user");

        Assert.assertEquals("PENDING", service.request.getStatus());
        Assert.assertEquals("{\"name\":\"v4\"}",
                service.request.getSubmittedSnapshotJson());
        Assert.assertEquals("dep-digest",
                service.request.getDependencyDigest());
        Assert.assertEquals("SUBMIT",
                service.events.get(0).getAction());
    }

    @Test
    public void pendingRequestCannotRecomputeFrozenPreflight() {
        TestService service = new TestService();
        service.request.setId(12L);
        service.request.setStatus("PENDING");
        service.request.setApplicant("same-user");

        try {
            service.preflight(12L, "same-user");
            Assert.fail("pending request preflight must stay frozen");
        } catch (GovernanceApprovalService.GovernanceStateException expected) {
            Assert.assertEquals("APPROVAL_STATE_CONFLICT",
                    expected.getCode());
        }
    }

    @Test
    public void updateDraftStartsWithEffectiveSecretPayload() {
        TestService service = new TestService();
        service.resource.setId(5L);
        service.resource.setResourceType("RULE");
        service.resource.setResourceId(7L);
        service.resource.setEffectiveVersionId(3L);
        service.resource.setEffectiveVersionNo(3);
        service.effectiveSnapshot = new ResourceSnapshot(
                "{\"name\":\"old\"}", "ACTIVE",
                "encrypted-secret", "secret-digest");
        GovernanceDraftRequest draft = new GovernanceDraftRequest();
        draft.setResourceType("RULE");
        draft.setResourceId(7L);
        draft.setAction("UPDATE");
        draft.setSnapshotJson("{\"name\":\"new\"}");

        GovernanceApprovalRequest created =
                service.createDraft(draft, "same-user");

        Assert.assertEquals("encrypted-secret",
                created.getSecretPayloadCiphertext());
        Assert.assertEquals("secret-digest",
                created.getSecretDigest());
    }

    @Test
    public void terminalActiveKeyIsReleasedBeforeNewDraft() {
        TestService service = new TestService();
        service.resource.setId(5L);
        service.resource.setResourceType("RULE");
        service.resource.setResourceId(7L);
        service.resource.setEffectiveVersionId(3L);
        service.resource.setEffectiveVersionNo(3);
        service.staleActiveRequest.setId(11L);
        service.staleActiveRequest.setStatus("REJECTED");
        service.staleActiveRequest.setActiveResourceKey("RULE:7");

        GovernanceDraftRequest draft = new GovernanceDraftRequest();
        draft.setResourceType("RULE");
        draft.setResourceId(7L);
        draft.setAction("DELETE");

        GovernanceApprovalRequest created =
                service.createDraft(draft, "same-user");

        Assert.assertNull(service.staleActiveRequest
                .getActiveResourceKey());
        Assert.assertEquals("DELETE", created.getAction());
        Assert.assertEquals("EDITING", created.getStatus());
    }

    @Test
    public void approvalCreatesNewVersionWithoutChangingHistory() {
        TestService service = new TestService();
        service.resource.setId(5L);
        service.resource.setResourceType("RULE");
        service.resource.setResourceId(7L);
        service.resource.setEffectiveVersionId(3L);
        service.resource.setEffectiveVersionNo(3);
        service.resource.setEffectiveStatus("ACTIVE");
        service.request.setId(12L);
        service.request.setResourceType("RULE");
        service.request.setResourceId(7L);
        service.request.setAction("UPDATE");
        service.request.setStatus("PENDING");
        service.request.setBaseVersionId(3L);
        service.request.setSubmittedSnapshotJson("{\"name\":\"v4\"}");
        service.request.setSnapshotDigest("snapshot-v4");
        service.request.setDependencyDigest("dep-digest");
        service.request.setActiveResourceKey("RULE:7");

        GovernanceReviewRequest review = new GovernanceReviewRequest();
        review.setComment("通过");
        service.approve(12L, review, "same-user");

        Assert.assertEquals("APPROVED", service.request.getStatus());
        Assert.assertEquals(Integer.valueOf(4),
                service.resource.getEffectiveVersionNo());
        Assert.assertEquals(Long.valueOf(44L),
                service.resource.getEffectiveVersionId());
        Assert.assertEquals(1, service.versions.size());
        Assert.assertEquals(Integer.valueOf(4),
                service.versions.get(0).getVersionNo());
        Assert.assertEquals(Long.valueOf(3L),
                service.originalEffectiveVersionId);
    }

    @Test
    public void dataObjectVersionStoresAppliedFieldIdsAndKeepsSubmittedSnapshot() {
        TestService service = new TestService();
        service.resource.setId(5L);
        service.resource.setResourceType("DATA_OBJECT");
        service.resource.setResourceId(7L);
        service.resource.setEffectiveVersionId(3L);
        service.resource.setEffectiveVersionNo(3);
        service.request.setId(12L);
        service.request.setResourceType("DATA_OBJECT");
        service.request.setResourceId(7L);
        service.request.setAction("UPDATE");
        service.request.setStatus("PENDING");
        service.request.setBaseVersionId(3L);
        String submitted = "{\"fields\":[{\"id\":11,\"varCode\":\"age\"}]}";
        service.request.setSubmittedSnapshotJson(submitted);
        service.request.setSnapshotDigest("source-digest");
        service.request.setDependencyDigest("dep-digest");
        String effective = "{\"id\":7,\"fields\":[{\"id\":101,\"varCode\":\"age\"}]}";
        service.effectiveSnapshot = ResourceSnapshot.ofJson(effective);
        service.appliedFieldIds = java.util.Map.of(11L, 101L);
        var mapping = new java.util.HashMap<Long, Long>();

        service.approve(12L, new GovernanceReviewRequest(), "same-user", applied -> mapping.putAll(applied.fieldIdMapping()));

        Assert.assertEquals(effective, service.versions.get(0).getSnapshotJson());
        Assert.assertEquals(com.hengshucredit.rule.server.artifact.Sha256Digests.text(effective), service.versions.get(0).getSnapshotDigest());
        Assert.assertEquals(submitted, service.request.getSubmittedSnapshotJson());
        Assert.assertEquals("source-digest", service.request.getSnapshotDigest());
        Assert.assertEquals(java.util.Map.of(11L, 101L), mapping);
    }

    @Test
    public void conflictRestoresLatestEffectiveProjectionNotStaleBase() {
        TestService service = new TestService();
        service.resource.setId(5L);
        service.resource.setResourceType("RULE");
        service.resource.setResourceId(7L);
        service.resource.setEffectiveVersionId(4L);
        service.resource.setEffectiveVersionNo(4);
        service.request.setId(12L);
        service.request.setResourceType("RULE");
        service.request.setResourceId(7L);
        service.request.setAction("UPDATE");
        service.request.setStatus("PENDING");
        service.request.setBaseVersionId(3L);
        service.request.setSubmittedSnapshotJson("{\"name\":\"draft\"}");
        service.request.setActiveResourceKey("RULE:7");
        service.latestVersion.setId(4L);
        service.latestVersion.setResourceType("RULE");
        service.latestVersion.setResourceId(7L);
        service.latestVersion.setSnapshotJson("{\"name\":\"effective-v4\"}");
        service.latestVersion.setEffectiveStatus("ACTIVE");

        GovernanceApprovalRequest conflict = service.approve(
                12L, new GovernanceReviewRequest(), "reviewer");

        Assert.assertEquals("CONFLICT", conflict.getStatus());
        Assert.assertNotNull(service.terminatedEffectiveSnapshot);
        Assert.assertEquals("{\"name\":\"effective-v4\"}",
                service.terminatedEffectiveSnapshot.snapshotJson());
    }

    @Test
    public void restoreCopiesOldContentIntoNewDraft() {
        TestService service = new TestService();
        service.resource.setId(5L);
        service.resource.setResourceType("RULE");
        service.resource.setResourceId(7L);
        service.resource.setEffectiveVersionId(3L);
        service.resource.setEffectiveVersionNo(3);
        service.oldVersion.setId(1L);
        service.oldVersion.setResourceType("RULE");
        service.oldVersion.setResourceId(7L);
        service.oldVersion.setVersionNo(1);
        service.oldVersion.setSnapshotJson("{\"name\":\"v1\"}");

        GovernanceApprovalRequest restore = service.createRestoreDraft(
                "RULE", 7L, 1L, "same-user");

        Assert.assertEquals("RESTORE", restore.getAction());
        Assert.assertEquals(Long.valueOf(1L), restore.getSourceVersionId());
        Assert.assertEquals("{\"name\":\"v1\"}",
                restore.getDraftSnapshotJson());
        Assert.assertEquals("EDITING", restore.getStatus());
        Assert.assertEquals(Long.valueOf(3L), restore.getBaseVersionId());
    }

    @Test public void deletedHistoricalVersionCannotBeRestoredThroughTheApprovalEndpoint() {
        TestService service = new TestService();
        service.resource.setId(5L); service.resource.setResourceType("FUNCTION"); service.resource.setResourceId(7L); service.resource.setEffectiveVersionId(3L);
        service.oldVersion.setId(1L); service.oldVersion.setResourceType("FUNCTION"); service.oldVersion.setResourceId(7L); service.oldVersion.setVersionNo(1);
        service.oldVersion.setEffectiveStatus("ACTIVE"); service.oldVersion.setSnapshotJson("{\"id\":7}"); service.oldVersion.setDeleted(true);
        for (String mode : List.of("NEW", "REUSE")) Assert.assertThrows(IllegalArgumentException.class,
                () -> service.createRestoreDraft("FUNCTION", 7L, 1L, mode, "owner"));
        Assert.assertEquals(0, service.insertRequestCalls);
    }

    @Test
    public void reusedHistoryCanBeEditedAndPublishedUnderOriginalNumberWithoutChangingOldSnapshot() {
        TestService service = new TestService();
        service.resource.setId(5L);
        service.resource.setResourceType("PROJECT");
        service.resource.setResourceId(7L);
        service.resource.setEffectiveVersionId(3L);
        service.resource.setEffectiveVersionNo(3);
        service.oldVersion.setId(1L);
        service.oldVersion.setResourceType("PROJECT");
        service.oldVersion.setResourceId(7L);
        service.oldVersion.setVersionNo(1);
        service.oldVersion.setEffectiveStatus("ACTIVE");
        service.oldVersion.setSnapshotJson("{\"id\":7,\"name\":\"original\"}");
        service.oldVersion.setApprovalRequestId(20L);
        var restore = service.createRestoreDraft("PROJECT", 7L, 1L, "REUSE", "owner");
        Assert.assertEquals("REUSE", restore.getRestoreMode());
        service.saveDraftSnapshot(restore.getId(), "{\"id\":7,\"name\":\"changed\"}", "owner");
        service.effectiveSnapshot = ResourceSnapshot.ofJson("{\"id\":7,\"name\":\"changed\"}");
        service.submit(restore.getId(), new GovernanceSubmitRequest(), "owner");
        var approved = service.approve(restore.getId(), new GovernanceReviewRequest(), "reviewer");
        Assert.assertEquals("APPROVED", approved.getStatus());
        Assert.assertEquals(Long.valueOf(3), service.resource.getEffectiveVersionId());
        Assert.assertEquals(Integer.valueOf(3), service.resource.getEffectiveVersionNo());
        Assert.assertEquals(Long.valueOf(20), service.oldVersion.getApprovalRequestId());
        Assert.assertEquals("{\"id\":7,\"name\":\"original\"}", service.oldVersion.getSnapshotJson());
        Assert.assertEquals(1, service.versions.size());
        Assert.assertEquals(Integer.valueOf(4), service.versions.get(0).getVersionNo());
        Assert.assertEquals(Integer.valueOf(1), service.versions.get(0).getDisplayVersion());
        Assert.assertEquals("{\"id\":7,\"name\":\"changed\"}", service.versions.get(0).getSnapshotJson());
        Assert.assertEquals("APPROVE", service.events.get(service.events.size() - 1).getAction());
    }

    @Test
    public void updateUsesStatusFromFrozenSnapshot() {
        TestService service = new TestService();
        service.resource.setEffectiveStatus("ACTIVE");
        service.request.setResourceType("FUNCTION");
        service.request.setResourceId(7L);
        service.request.setAction("UPDATE");
        service.request.setStatus("PENDING");
        service.request.setSubmittedSnapshotJson(
                "{\"funcCode\":\"f\",\"status\":0}");

        Assert.assertEquals("DISABLED",
                service.effectiveStatus(service.request));
    }

    private static GovernanceDraftRequest createRuleDraft(
            String ruleCode, String ruleName) {
        GovernanceDraftRequest draft = new GovernanceDraftRequest();
        draft.setResourceType("RULE");
        draft.setProjectId(9L);
        draft.setAction("CREATE");
        draft.setSnapshotJson("{\"ruleCode\":\"" + ruleCode
                + "\",\"ruleName\":\"" + ruleName
                + "\",\"modelType\":\"SCRIPT\"}");
        return draft;
    }

    private static GovernanceDraftRequest createBindingDraft(
            Long definitionId, Long projectId) {
        GovernanceDraftRequest draft = new GovernanceDraftRequest();
        draft.setResourceType(
                GovernanceResourceTypes.RULE_PROJECT_BINDING);
        draft.setProjectId(projectId);
        draft.setAction("CREATE");
        draft.setSnapshotJson("{\"definitionId\":" + definitionId
                + ",\"projectId\":" + projectId + "}");
        return draft;
    }

    private static GovernanceDraftRequest createListLibraryDraft(
            String listCode, String listName, Long projectId) {
        GovernanceDraftRequest draft = new GovernanceDraftRequest();
        draft.setResourceType("LIST_LIBRARY");
        draft.setProjectId(projectId);
        draft.setAction("CREATE");
        draft.setSnapshotJson("{\"scope\":\"PROJECT\","
                + "\"projectId\":" + projectId + ","
                + "\"listCode\":\"" + listCode + "\","
                + "\"listName\":\"" + listName + "\","
                + "\"listType\":\"BLACK\"}");
        return draft;
    }

    private static GovernanceDraftRequest createFieldValidationDraft(
            String code, String name, Long projectId) {
        GovernanceDraftRequest draft = new GovernanceDraftRequest();
        draft.setResourceType("FIELD_VALIDATION");
        draft.setProjectId(projectId);
        draft.setAction("CREATE");
        draft.setSnapshotJson("{\"projectId\":" + projectId
                + ",\"scope\":\"PROJECT\","
                + "\"validationCode\":\"" + code + "\","
                + "\"validationName\":\"" + name + "\","
                + "\"validationType\":\"REQUIRED\","
                + "\"errorMessage\":\"必填\"}");
        return draft;
    }

    private static GovernanceDraftRequest createBillingConfigDraft(
            String code, String name, Long projectId) {
        GovernanceDraftRequest draft = new GovernanceDraftRequest();
        draft.setResourceType("BILLING_CONFIG");
        draft.setProjectId(projectId);
        draft.setAction("CREATE");
        draft.setSnapshotJson("{\"projectId\":" + projectId
                + ",\"scope\":\"PROJECT\","
                + "\"billingCode\":\"" + code + "\","
                + "\"billingName\":\"" + name + "\","
                + "\"billingTarget\":\"ENGINE\","
                + "\"chargeType\":\"COUNT\","
                + "\"unitPrice\":0,\"currency\":\"CNY\"}");
        return draft;
    }

    private static GovernanceApprovalService.GovernanceStateException
    assertOwnedByAnother(Runnable operation) {
        try {
            operation.run();
            Assert.fail("another user must not mutate an owned draft");
        } catch (GovernanceApprovalService.GovernanceStateException expected) {
            Assert.assertEquals("GOVERNANCE_DRAFT_OWNED_BY_ANOTHER",
                    expected.getCode());
            return expected;
        }
        throw new AssertionError("unreachable");
    }

    private static class InsertService extends GovernanceApprovalService {
        private GovernanceApprovalRequest insert(
                GovernanceApprovalRequest request) {
            return super.insertRequest(request);
        }
    }

    private static class ActionAwareService
            extends GovernanceApprovalService {
        private String validationAction;

        private ActionAwareService() {
            ReflectionTestUtils.setField(this, "dependencyService",
                    new GovernanceDependencyService());
        }

        private GovernancePreflightReport evaluateRequest(
                GovernanceApprovalRequest request,
                ResourceSnapshot snapshot) {
            return super.evaluate(request, snapshot);
        }

        @Override
        protected GovernedResourceAdapter requireAdapter(
                String resourceType) {
            return new GovernedResourceAdapter() {
                @Override
                public String resourceType() {
                    return resourceType;
                }

                @Override
                public ResourceSnapshot loadEffective(Long resourceId) {
                    return null;
                }

                @Override
                public ResourceSnapshot normalizeDraft(
                        ResourceSnapshot draft) {
                    return draft;
                }

                @Override
                public List<GovernanceIssue> validate(
                        ResourceSnapshot draft) {
                    return List.of();
                }

                @Override
                public List<GovernanceIssue> validate(
                        ResourceSnapshot draft, String action) {
                    validationAction = action;
                    return List.of(GovernanceIssue.error(
                            "ACTION_BLOCKED", "当前动作不允许",
                            resourceType, 17L, "$"));
                }

                @Override
                public List<ResourceDependencyRef> collectDependencies(
                        ResourceSnapshot draft) {
                    return List.of();
                }

                @Override
                public ResourceDiff diff(ResourceSnapshot left,
                                         ResourceSnapshot right) {
                    return JsonResourceDiff.compare(left, right);
                }

                @Override
                public AppliedResource apply(
                        ApprovalApplyContext context) {
                    return null;
                }
            };
        }
    }

    private static class TestService extends GovernanceApprovalService {
        private final GovernanceApprovalRequest request =
                new GovernanceApprovalRequest();
        private final GovernedResource resource = new GovernedResource();
        private final List<GovernanceApprovalEvent> events = new ArrayList<>();
        private final List<GovernedResourceVersion> versions =
                new ArrayList<>();
        private final GovernedResourceVersion oldVersion =
                new GovernedResourceVersion();
        private final GovernedResourceVersion latestVersion =
                new GovernedResourceVersion();
        private final GovernanceApprovalRequest staleActiveRequest =
                new GovernanceApprovalRequest();
        private Long originalEffectiveVersionId;
        private ResourceSnapshot effectiveSnapshot =
                ResourceSnapshot.ofJson("{\"name\":\"v3\"}");
        private String terminatedStatus;
        private Long terminatedResourceId;
        private ResourceSnapshot terminatedEffectiveSnapshot;
        private ResourceSnapshot terminatedCreateSnapshot;
        private int insertRequestCalls;
        private boolean applyCollision;
        private java.util.Map<Long, Long> appliedFieldIds = java.util.Map.of();

        private String effectiveStatus(
                GovernanceApprovalRequest value) {
            return requestedEffectiveStatus(value);
        }

        @Override
        protected GovernanceApprovalRequest requireRequest(Long requestId) {
            if (!requestId.equals(request.getId())) {
                throw new IllegalArgumentException("not found");
            }
            return request;
        }

        @Override
        protected void persistRequest(GovernanceApprovalRequest value) {
        }

        @Override
        protected void appendEvent(GovernanceApprovalRequest value,
                                   String action,
                                   String fromStatus,
                                   String actor,
                                   String comment,
                                   String detailsJson) {
            GovernanceApprovalEvent event = new GovernanceApprovalEvent();
            event.setRequestId(value.getId());
            event.setAction(action);
            event.setFromStatus(fromStatus);
            event.setToStatus(value.getStatus());
            event.setActor(actor);
            event.setComment(comment);
            events.add(event);
        }

        @Override
        protected ResourceSnapshot normalize(
                GovernanceApprovalRequest request, String snapshotJson) {
            return ResourceSnapshot.ofJson(snapshotJson);
        }

        @Override
        protected GovernancePreflightReport evaluate(
                GovernanceApprovalRequest request,
                ResourceSnapshot snapshot) {
            return new GovernancePreflightReport(true, List.of(),
                    List.of(), List.of(), "dep-digest");
        }

        @Override
        protected List<GovernancePreflightReport.ResolvedDependency>
        loadDependencies(Long requestId) {
            return List.of();
        }

        @Override
        protected GovernedResource findResource(String resourceType,
                                                Long resourceId) {
            if (originalEffectiveVersionId == null) {
                originalEffectiveVersionId =
                        resource.getEffectiveVersionId();
            }
            if (Long.valueOf(0L).equals(resourceId)
                    && resource.getId() == null) {
                return null;
            }
            return resource;
        }

        @Override
        protected GovernanceApprovalRequest findActiveRequest(
                String activeResourceKey) {
            if (request.getId() != null
                    && activeResourceKey != null
                    && activeResourceKey.equals(
                    request.getActiveResourceKey())) {
                return request;
            }
            return activeResourceKey != null
                    && activeResourceKey.equals(
                    staleActiveRequest.getActiveResourceKey())
                    ? staleActiveRequest : null;
        }

        @Override
        public List<GovernedResourceVersion> versions(String type, Long id) {
            return java.util.stream.Stream.of(oldVersion, latestVersion)
                    .filter(v -> v.getId() != null && type.equals(v.getResourceType()) && id.equals(v.getResourceId())).toList();
        }

        @Override
        protected GovernedResourceVersion findVersion(Long versionId) {
            if (latestVersion.getId() != null
                    && latestVersion.getId().equals(versionId)) {
                return latestVersion;
            }
            return oldVersion.getId() != null
                    && oldVersion.getId().equals(versionId)
                    ? oldVersion : null;
        }

        @Override
        protected GovernedResourceVersion persistVersion(
                GovernedResourceVersion version) {
            version.setId(44L);
            versions.add(version);
            return version;
        }

        @Override
        protected void persistResource(GovernedResource value) {
        }

        @Override
        protected void persistDependencies(
                GovernanceApprovalRequest request,
                GovernancePreflightReport report,
                Long versionId) {
        }

        @Override
        protected GovernancePreflightReport revalidateDependencies(
                List<GovernancePreflightReport.ResolvedDependency>
                        submitted) {
            return new GovernancePreflightReport(true, List.of(),
                    List.of(), submitted, "dep-digest");
        }

        @Override
        protected void bindDependencyVersion(Long requestId,
                                             Long versionId) {
        }

        @Override
        protected GovernedResourceAdapter requireAdapter(String resourceType) {
            return new GovernedResourceAdapter() {
                @Override
                public String resourceType() {
                    return "RULE";
                }

                @Override
                public ResourceSnapshot loadEffective(Long resourceId) {
                    return effectiveSnapshot;
                }

                @Override
                public ResourceSnapshot normalizeDraft(
                        ResourceSnapshot draft) {
                    return draft;
                }

                @Override
                public List<GovernanceIssue> validate(
                        ResourceSnapshot draft) {
                    return List.of();
                }

                @Override
                public List<ResourceDependencyRef> collectDependencies(
                        ResourceSnapshot draft) {
                    return List.of();
                }

                @Override
                public ResourceDiff diff(ResourceSnapshot left,
                                         ResourceSnapshot right) {
                    return new ResourceDiff("", List.of(), null);
                }

                @Override
                public AppliedResource apply(ApprovalApplyContext context) {
                    if (applyCollision) {
                        throw new DuplicateKeyException(
                                "duplicate business identity");
                    }
                    return new AppliedResource(7L,
                            context.nextVersionNo(), "ACTIVE", null, appliedFieldIds);
                }

                @Override
                public void onApprovalTerminated(
                        Long resourceId,
                        ResourceSnapshot effectiveSnapshot,
                        String actor,
                        String comment,
                        String terminalStatus) {
                    terminatedResourceId = resourceId;
                    terminatedEffectiveSnapshot = effectiveSnapshot;
                    terminatedStatus = terminalStatus;
                }

                @Override
                public void onCreateApprovalTerminated(
                        ResourceSnapshot requestSnapshot,
                        String actor,
                        String comment,
                        String terminalStatus) {
                    terminatedCreateSnapshot = requestSnapshot;
                    terminatedStatus = terminalStatus;
                }
            };
        }

        @Override
        protected GovernanceApprovalRequest insertRequest(
                GovernanceApprovalRequest value) {
            insertRequestCalls++;
            if (value.getId() == null) {
                value.setId(98L + insertRequestCalls);
            }
            request.setId(value.getId());
            request.setRequestNo(value.getRequestNo());
            request.setResourceType(value.getResourceType());
            request.setResourceId(value.getResourceId());
            request.setProjectId(value.getProjectId());
            request.setAction(value.getAction());
            request.setStatus(value.getStatus());
            request.setActiveResourceKey(value.getActiveResourceKey());
            request.setBaseVersionId(value.getBaseVersionId());
            request.setBaseVersionNo(value.getBaseVersionNo());
            request.setSourceVersionId(value.getSourceVersionId());
            request.setRestoreMode(value.getRestoreMode());
            request.setPublishMode(value.getPublishMode());
            request.setTargetVersionId(value.getTargetVersionId());
            request.setExpectedTargetSnapshotId(value.getExpectedTargetSnapshotId());
            request.setDraftSnapshotJson(value.getDraftSnapshotJson());
            request.setSnapshotDigest(value.getSnapshotDigest());
            request.setSecretPayloadCiphertext(
                    value.getSecretPayloadCiphertext());
            request.setSecretDigest(value.getSecretDigest());
            request.setApplicant(value.getApplicant());
            return request;
        }
    }
}
