package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;

public class GovernanceRequestViewTest {

    @Test
    public void apiViewsNeverExposeCredentialCiphertextOrDigest() {
        GovernanceApprovalRequest request =
                new GovernanceApprovalRequest();
        request.setId(1L);
        request.setSecretPayloadCiphertext("ciphertext");
        request.setSecretDigest("secret-digest");
        GovernanceRequestView requestView =
                GovernanceRequestView.from(request);

        Assert.assertTrue(requestView.hasProtectedCredential());
        Assert.assertFalse(hasComponent(
                GovernanceRequestView.class,
                "secretPayloadCiphertext"));
        Assert.assertFalse(hasComponent(
                GovernanceRequestView.class, "secretDigest"));

        GovernedResourceVersion version =
                new GovernedResourceVersion();
        version.setSecretPayloadCiphertext("ciphertext");
        version.setSecretDigest("secret-digest");
        GovernanceVersionView versionView =
                GovernanceVersionView.from(version);
        Assert.assertTrue(versionView.hasProtectedCredential());
        Assert.assertFalse(hasComponent(
                GovernanceVersionView.class,
                "secretPayloadCiphertext"));
        Assert.assertFalse(hasComponent(
                GovernanceVersionView.class, "secretDigest"));
    }

    @Test
    public void legacyTransferSnapshotsExposeOnlyReceiptIdentityInGovernanceViews() {
        String legacy = "{\"id\":19,\"planCode\":\"IMPORT-19\",\"resources\":[{\"password\":\"never-return\"}]}";
        var request = new GovernanceApprovalRequest();
        request.setResourceType("TRANSFER_PLAN");
        request.setDraftSnapshotJson(legacy);
        request.setSubmittedSnapshotJson(legacy);
        var view = GovernanceRequestView.from(request);
        Assert.assertEquals("{\"id\":19,\"planCode\":\"IMPORT-19\"}",view.draftSnapshotJson());
        Assert.assertEquals(view.draftSnapshotJson(),view.submittedSnapshotJson());

        var version = new GovernedResourceVersion();
        version.setResourceType("TRANSFER_PLAN");
        version.setSnapshotJson(legacy);
        Assert.assertEquals(view.draftSnapshotJson(), GovernanceVersionView.from(version).snapshotJson());
    }

    private boolean hasComponent(Class<?> type, String name) {
        return Arrays.stream(type.getRecordComponents())
                .anyMatch(component -> name.equals(
                        component.getName()));
    }
}
