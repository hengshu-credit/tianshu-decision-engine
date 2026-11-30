package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.service.OfflineTransferLogService;
import org.junit.Test;
import org.springframework.mock.web.MockMultipartFile;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import static org.junit.Assert.*;

public class TransferProjectSetTest {
    private static byte[] archive(String declared, byte[] member) throws Exception {
        var out = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(out)) {
            add(zip, "project-set.json", CanonicalJson.writeBytes(Map.of("format","TIANSHU_PROJECT_SET_V1",
                    "projects", List.of(Map.of("code","UNIT_PROJECT","sha256",declared)))));
            add(zip, "projects/1.zip", member);
        }
        return out.toByteArray();
    }
    private static void add(ZipOutputStream zip, String path, byte[] bytes) throws Exception {
        ZipEntry entry = new ZipEntry(path);
        CRC32 crc = new CRC32();
        crc.update(bytes);
        entry.setMethod(ZipEntry.STORED); entry.setSize(bytes.length); entry.setCrc(crc.getValue());
        zip.putNextEntry(entry);
        zip.write(bytes);
        zip.closeEntry();
    }

    @Test public void checksMemberDigestAndPreviewIdentityBeforeUsingAnyService() throws Exception {
        byte[] member = {1,2,3};
        var service = new TransferProjectSetService(null, null, null, null);
        var corrupt = new MockMultipartFile("file", archive("f".repeat(64), member));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.preview(corrupt)).getMessage().contains("子包摘要"));
        var changed = new MockMultipartFile("file", archive(Sha256Digests.bytes(member), member));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.apply(changed, "0".repeat(64), "tester"))
                .getMessage().contains("重新预检"));
    }

    @Test public void includesCaseSettingsInCheckedFormatAndNeverBindsADifferentSnapshot() {
        var codec = new TransferBundleCodec();
        var model = new TransferBundle.Resource("MODEL:81", Map.of("_transferSourceModelVersion", 42,
                "outputFields", List.of(Map.of("id", 7))), List.of(), List.of(), List.of(),
                List.of(Map.of("code", "CHECK", "expectedJson", "[]")));
        var bundle = codec.decodeDeferred(codec.encode(new TransferBundle(List.of(model.key()), List.of(model), List.of()))).bundle();
        assertEquals("CHECK", bundle.resources().get(0).pageSettings().get(0).get("code"));
        var selected = TransferSelection.index(bundle.resources());
        assertEquals(model.key(), TransferVersionService.includedModel(
                Map.of("refType","MODEL_OUTPUT","ownerId",81,"versionId",42,"versionSource","SNAPSHOT","refId",7), selected));
        assertNull(TransferVersionService.includedModel(
                Map.of("refType","MODEL_OUTPUT","ownerId",81,"versionId",41,"versionSource","SNAPSHOT","refId",7), selected));
    }

    @Test public void onlyExplicitFunctionUpdatesPassAndDigestBindsTheSameOptionOnApply() throws Exception {
        var project = new TransferBundle.Resource("PROJECT:1", Map.of("projectCode", "UNIT_PROJECT"), List.of(), List.of());
        byte[] member = new TransferBundleCodec().encode(new TransferBundle(List.of(project.key()), List.of(project), List.of()));
        String memberDigest = Sha256Digests.bytes(member);
        var file = new MockMultipartFile("file", archive(memberDigest, member));
        var selected = new TransferConflict("FUNCTION:2", "FUNCTION", "calc", "FUNCTION_UPDATE_SELECTED", "FUNCTION:4", "OVERWRITE", "更新函数");
        var required = new TransferConflict("FUNCTION:2", "FUNCTION", "calc", "FUNCTION_UPDATE_REQUIRED", "FUNCTION:4", "ENABLE_FUNCTION_UPDATE", "需勾选更新");
        var enabledConflicts = new ArrayList<>(List.of(selected));
        var transfer = new OfflineResourceTransferService() {
            @Override Map<String,Object> preview(TransferBundleCodec.Decoded decoded, TransferImportOptions options,
                                                  TransferProgress progress, boolean preserveSourceScope) {
                assertTrue(preserveSourceScope);
                return Map.of("resources", List.of(Map.of("resourceType", "PROJECT", "resourceCode", "UNIT_PROJECT", "key", project.key())),
                        "associations", List.of(), "versionAssociations", List.of(), "missingFunctionLibraries", List.of(),
                        "conflicts", options.updateFunctions() ? enabledConflicts : List.of(required));
            }
        };
        var imported = new ArrayList<Boolean>();
        var importer = new OfflineResourceImportService() {
            @Override Map<String,Object> apply(TransferBundleCodec.Decoded decoded, TransferImportOptions options, String actor,
                    TransferInstallationBindings.Profile profile, boolean preserveSourceScope, boolean verifyAfterImport, TransferProgress progress) {
                imported.add(options.updateFunctions());
                return new HashMap<>(Map.of("resources", List.of()));
            }
        };
        var recorded = new ArrayList<Map<String,Object>>();
        var logs = new OfflineTransferLogService() {
            @Override public void recordDecodedImport(TransferBundleCodec.Decoded decoded, String digest, Map<String,Object> result,
                                                       String operator, String error) {
                assertEquals(memberDigest, digest);
                recorded.add(result);
            }
        };
        var installation = new TransferInstallationBindings("", null) {
            @Override Profile load(String digest) { return Profile.EMPTY; }
        };
        var service = new TransferProjectSetService(transfer, importer, logs, installation);
        var original = service.preview(file);
        assertFalse(original.ready());
        assertEquals(Sha256Digests.bytes(CanonicalJson.writeBytes(Map.of("format", "TIANSHU_PROJECT_SET_V1",
                "projects", List.of(Map.of("code", "UNIT_PROJECT", "sha256", memberDigest))))), original.digest());
        assertEquals(List.of("需勾选更新"), original.projects().get(0).issues());
        var enabled = service.preview(file, true);
        assertTrue(enabled.ready());
        assertEquals(List.of("calc"), enabled.projects().get(0).functionUpdates());
        assertNotEquals(original.digest(), enabled.digest());
        assertThrows(IllegalArgumentException.class, () -> service.apply(file, original.digest(), "tester", true));
        assertThrows(IllegalArgumentException.class, () -> service.apply(file, enabled.digest(), "tester"));
        assertThrows(IllegalArgumentException.class, () -> service.apply(file, original.digest(), "tester"));
        assertTrue(imported.isEmpty());
        assertTrue(service.apply(file, enabled.digest(), "tester", true).applied());
        assertEquals(List.of(true), imported);
        assertEquals(1, recorded.size());
        var applied = recorded.get(0);
        assertEquals(enabled.digest(), applied.get("projectSetDigest"));
        assertTrue(((TransferImportOptions) applied.get("options")).updateFunctions());
        enabledConflicts.add(new TransferConflict("FUNCTION:3", "FUNCTION", "other",
                "FUNCTION_INCOMPATIBLE", null, "BLOCK", "方法不兼容"));
        var blocked = service.preview(file, true);
        assertFalse(blocked.ready());
        assertEquals(List.of("方法不兼容"), blocked.projects().get(0).issues());
    }

    @Test public void exposesMemberLineageWithOnlyPackagedDependenciesAndExactSourceIds() {
        var project = new TransferBundle.Resource("PROJECT:1", Map.of("projectCode", "credit"), List.of(), List.of());
        var rule = new TransferBundle.Resource("RULE:9007199254740993", Map.of("ruleCode", "Mixed_Case"),
                List.of(new TransferBundle.Reference("/projectId", project.key(), null),
                        new TransferBundle.Reference("/varId", "VARIABLE:2", null, true, null, null)), List.of());
        var graph = TransferProjectSetService.Lineage.from(new TransferBundle(List.of(project.key()), List.of(project, rule), List.of()));
        assertEquals(List.of(project.key()), graph.roots());
        assertEquals(new TransferProjectSetService.LineageResource(rule.key(), "Mixed_Case", "RULE", "9007199254740993",
                List.of(new TransferProjectSetService.LineageReference(project.key(), "/projectId"))), graph.resources().get(1));
    }
}
