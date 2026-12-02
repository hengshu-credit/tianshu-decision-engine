package com.hengshucredit.rule.server.transfer;

import static org.junit.Assert.*;

import com.hengshucredit.rule.server.artifact.CanonicalJson;

import org.junit.Test;

import java.util.*;

public class TransferImportPlanTest {
    private static TransferBundle.Resource project(int id, String code) {
        return new TransferBundle.Resource(
                "PROJECT:" + id,
                Map.of("projectCode", code, "projectName", code),
                List.of(),
                List.of());
    }

    private static TransferBundle.Resource dependency() {
        return new TransferBundle.Resource(
                "VARIABLE:231",
                Map.of("scope", "GLOBAL", "projectId", 0, "varCode", "X"),
                List.of(),
                List.of());
    }

    private static TransferBundle.Resource consumer(int owner) {
        return new TransferBundle.Resource(
                "RULE:" + owner,
                Map.of(
                        "scope",
                        "PROJECT",
                        "projectId",
                        owner,
                        "ruleCode",
                        "R" + owner,
                        "field",
                        231),
                List.of(new TransferBundle.Reference("/field", "VARIABLE:231", null)),
                List.of());
    }

    @Test
    public void ordinaryPackageRebindsTheSameGlobalDependencyIndependentlyInEachMember() {
        var data =
                new TransferBundle(
                        List.of("PROJECT:8", "PROJECT:9"),
                        List.of(
                                project(8, "A"),
                                project(9, "B"),
                                dependency(),
                                consumer(8),
                                consumer(9)),
                        List.of());
        var packageFile = new TransferBundleCodec.Decoded(data, "f", Map.of(), Map.of());
        var decisions =
                new TransferImportDecisions(
                        Map.of(
                                "A",
                                new TransferImportDecisions.Destination(
                                        "EXISTING", 108L, null, null),
                                "B",
                                new TransferImportDecisions.Destination(
                                        "EXISTING", 119L, null, null)),
                        null,
                        null);
        var options =
                new TransferImportOptions(
                                null,
                                "PROJECT",
                                "REUSE",
                                "OVERWRITE",
                                "",
                                false,
                                null,
                                null,
                                Map.of())
                        .withDecisions(decisions);
        var parts = TransferPackageProjects.split(packageFile, options);
        assertEquals(
                List.of("A", "B"),
                parts.stream().map(TransferPackageProjects.Member::code).toList());
        assertEquals(
                List.of(108L, 119L),
                parts.stream().map(m -> m.options().targetProjectId()).toList());
        for (var part : parts) {
            var list =
                    TransferImportScope.resolve(
                            part.decoded().bundle().resources(),
                            part.decoded().bundle(),
                            part.options(),
                            null);
            var local = list.stream().filter(r -> r.key().equals("VARIABLE:231")).toList();
            assertEquals(1, local.size());
            assertEquals("PROJECT", local.get(0).configuration().get("scope"));
            assertEquals(
                    part.code().equals("A") ? 8L : 9L,
                    ((Number) local.get(0).configuration().get("projectId")).longValue());
        }
        assertEquals("GLOBAL", data.resources().get(2).configuration().get("scope"));
        var empty =
                options.withDecisions(
                        new TransferImportDecisions(decisions.projects(), null, List.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> TransferPackageProjects.split(packageFile, empty));
    }

    @Test
    public void matchingArchivedRuleContractCanBePinnedIndependentlyOfTheLiveSelection() {
        var rule =
                new TransferBundle.Resource(
                        "RULE:44",
                        Map.of("ruleCode", "R", "content", Map.of("modelJson", "{}")),
                        List.of(),
                        List.of());
        var frozen =
                new TransferBundle.Resource(
                        "RULE_VERSION:81",
                        Map.of(
                                "definitionId",
                                44,
                                "snapshotId",
                                91,
                                "versionNo",
                                1,
                                "snapshot",
                                Map.of(
                                        "id",
                                        91,
                                        "definitionId",
                                        44,
                                        "businessVersion",
                                        1,
                                        "modelJson",
                                        "{}")),
                        List.of(new TransferBundle.Reference("/definitionId", rule.key(), null)),
                        List.of());
        var original = new TransferBundle(List.of(rule.key()), List.of(rule, frozen), List.of());
        var decoded = new TransferBundleCodec.Decoded(original, "digest", Map.of(), Map.of());
        var imported = TransferArchivedRuleVersions.expand(decoded);
        var selection =
                imported.bundle().resources().stream()
                        .filter(r -> r.fixedBusinessVersion() != null)
                        .findFirst()
                        .orElseThrow();
        assertEquals(rule.key(), selection.latestResourceKey());
        assertEquals(Integer.valueOf(1), selection.fixedBusinessVersion());
        var bound = TransferSelection.index(imported.bundle().resources()).get(frozen.key());
        assertEquals(selection.key(), bound.references().get(0).targetKey());
        assertEquals(2, original.resources().size());
        assertEquals(rule.key(), frozen.references().get(0).targetKey());
    }

    @Test
    public void explicitEmptySelectionNeverDefaultsToTheFullArchive() {
        var options =
                new TransferImportOptions(
                        1L, "PROJECT", "REUSE", "REUSE", "", false, null, null, Map.of());
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        options.reviewedMember(
                                "", new TransferImportDecisions(Map.of(), null, List.of())));
    }

    @Test
    public void importOnlyHintsDoNotChangeTheOriginalExportContract() {
        var item =
                new TransferBundle.Resource(
                        "VARIABLE:9",
                        Map.of("varCode", "MiX", "scope", "GLOBAL"),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        3,
                        "VARIABLE:2");
        var serialized = CanonicalJson.readMap(CanonicalJson.write(item));
        assertFalse(serialized.containsKey("fixedBusinessVersion"));
        assertFalse(serialized.containsKey("latestResourceKey"));
        var codec = new TransferBundleCodec();
        var bytes = codec.encode(new TransferBundle(List.of(item.key()), List.of(item), List.of()));
        assertEquals("VARIABLE:9", codec.decode(bytes).bundle().resources().get(0).key());
        assertNull(codec.decode(bytes).bundle().resources().get(0).fixedBusinessVersion());
    }
}
