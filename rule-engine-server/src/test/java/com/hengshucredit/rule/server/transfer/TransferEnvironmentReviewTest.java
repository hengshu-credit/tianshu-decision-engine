package com.hengshucredit.rule.server.transfer;

import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class TransferEnvironmentReviewTest {
    @Test public void distinguishesTargetEvidenceFromSourceRequirementsAndNeverReturnsCredentials() {
        var fields = List.of("/password", "/privateKey", "/knownHosts", "目标环境连接、地址和凭据需复核");
        var checks = TransferEnvironmentReview.check(fields, Map.of("_secretConfigured",
                Map.of("/password", true, "/privateKey", false)));
        assertEquals(List.of("BOUND", "MISSING", "UNKNOWN", "UNKNOWN"),
                checks.stream().map(row -> row.get("status")).toList());
        var profile = new TransferInstallationBindings.Profile(Map.of("SFTP:1", Map.of("knownHosts", "fixture-host-key")));
        var fromProfile = profile.review("SFTP:1", checks);
        assertEquals("BOUND", fromProfile.get(2).get("status"));
        assertFalse(fromProfile.toString().contains("fixture-host-key"));
        assertEquals(checks, profile.review("SFTP:2", checks));
        assertTrue(TransferEnvironmentReview.check(fields, null).stream().allMatch(row -> row.get("status").equals("UNKNOWN")));
    }
}
