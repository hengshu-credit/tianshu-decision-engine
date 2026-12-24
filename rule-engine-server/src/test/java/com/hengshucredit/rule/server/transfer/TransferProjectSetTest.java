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

    @Test public void onlyConfigurationCanBeMovedEvenInLegacyProjectSets() {
        String digest="b".repeat(64);
        assertTrue(new TransferProjectSetService.Member("A",digest,null,true).records().isEmpty());
        for (boolean published : List.of(false,true)) {
            var rejected=assertThrows(IllegalArgumentException.class,()->new TransferProjectSetService.Member(
                    "A",digest,List.of(Map.of("libraryKey","LIST_LIBRARY:3","itemContent","test")),published));
            assertTrue(rejected.getMessage().contains("名单库配置"));
        }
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
        assertEquals(model.key(), TransferVersionService.includedVersion(
                Map.of("refType","MODEL_OUTPUT","ownerId",81,"versionId",42,"versionSource","SNAPSHOT","refId",7), selected));
        assertNull(TransferVersionService.includedVersion(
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
                                                  TransferProgress progress, boolean preserveSourceScope, boolean lock) {
                assertTrue(preserveSourceScope);
                return Map.of("resources", List.of(Map.of("resourceType", "PROJECT", "resourceCode", "UNIT_PROJECT", "key", project.key())),
                        "associations", List.of(), "versionAssociations", List.of(), "missingFunctionLibraries", List.of(),
                        "conflicts", options.updateFunctions() ? enabledConflicts : List.of(required));
            }
        };
        var imported = new ArrayList<Boolean>();
        var importer = new OfflineResourceImportService() {
            @Override Map<String,Object> apply(TransferBundleCodec.Decoded decoded, TransferImportOptions options, String actor,
                    TransferInstallationBindings.Profile profile, boolean preserveSourceScope, boolean verifyAfterImport, TransferProgress progress, List<TransferOverwriteCandidate> frozen) {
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
        assertEquals(List.of("FUNCTION · calc（FUNCTION:2）：需勾选更新"), original.projects().get(0).issues());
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
        assertEquals(List.of("FUNCTION · other（FUNCTION:3）：方法不兼容"), blocked.projects().get(0).issues());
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

    @Test public void verificationOnlyRequestsStepsForCreatedOrUpdatedResources() {
        var service = new TransferProjectSetService(null, null, null, null);
        var applied = Map.<String,Object>of("resources", List.of(
                Map.of("sourceKey","RULE:11","status","SKIPPED","message","未选择覆盖"),
                Map.of("sourceKey","EXPERIMENT:9","status","SKIPPED","message","依赖已跳过：RULE:11"),
                Map.of("sourceKey","RULE:12","targetId",42,"status","REUSED"),
                Map.of("sourceKey","EXPERIMENT:10","targetId",43,"status","DRAFT","approvalRequestId",31,"snapshotDigest","abc")));
        var steps = service.publicationSteps(applied, Map.of("RULE:11","A","RULE:12","B","EXPERIMENT:9","X","EXPERIMENT:10","Y"));
        assertEquals(List.of(new TransferProjectSetService.Step("EXPERIMENT","Y","43","31","abc",null)), steps);
    }

    @Test public void freezesSharedFunctionChoicesForAllMembersBeforeWritingAndChecksRequestedDefinitions() throws Exception {
        var projects = new ArrayList<Map<String,String>>();
        var files = new ArrayList<byte[]>();
        for (String code : List.of("FIRST", "SECOND")) {
            var project = new TransferBundle.Resource("PROJECT:1",Map.of("projectCode",code),List.of(),List.of());
            var function = new TransferBundle.Resource("FUNCTION:9",Map.of("funcCode","risk","scope","GLOBAL"),List.of(),List.of());
            var rule = new TransferBundle.Resource("RULE:3",Map.of("ruleCode","policy","projectId",1,"functionId",9),
                    List.of(new TransferBundle.Reference("/functionId",function.key(),null)),List.of());
            byte[] archive = new TransferBundleCodec().encode(new TransferBundle(List.of(project.key()), List.of(project,function,rule),List.of()));
            projects.add(Map.of("code",code,"sha256",Sha256Digests.bytes(archive)));
            files.add(archive);
        }
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            add(zip, "project-set.json", CanonicalJson.writeBytes(Map.of("format","TIANSHU_PROJECT_SET_V1","projects",projects)));
            for (int i = 0; i < files.size(); i++) add(zip, "projects/" + (i + 1) + ".zip", files.get(i));
        }
        var file = new MockMultipartFile("file", bytes.toByteArray());
        var targets = Map.of("FIRST",11L, "SECOND",12L);
        var selected = Map.of("FIRST",Map.of("FUNCTION:9","token-FIRST"), "SECOND",Map.of("FUNCTION:9","token-SECOND"));
        var sameDefinition = new java.util.concurrent.atomic.AtomicBoolean(true);
        var effective = new java.util.concurrent.atomic.AtomicBoolean(false);
        var mappedDifferently = new java.util.concurrent.atomic.AtomicBoolean(false);
        var events = new ArrayList<String>();
        var transfer = new OfflineResourceTransferService() {
            @Override Map<String,Object> preview(TransferBundleCodec.Decoded decoded, TransferImportOptions options,
                                                 TransferProgress progress, boolean preserveScope, boolean lock) {
                String code = options.projectCode();
                if (lock) events.add("lock " + code);
                var candidate = new TransferOverwriteCandidate("FUNCTION:9","FUNCTION:98","FUNCTION","risk",0L,List.of("implScript"),"token-" + code);
                var updated = new TransferConflict("FUNCTION:9","FUNCTION","risk","FUNCTION_UPDATE_SELECTED","FUNCTION:98","OVERWRITE","更新函数");
                var skipped = TransferOverwriteCandidate.skipped(decoded.bundle().resources(),List.of(candidate),options.overwriteSelection(),false);
                return Map.of("resources",List.of(Map.of("resourceType","PROJECT","resourceCode",code,"key","PROJECT:1")),
                        "overwriteCandidates",List.of(candidate), "desiredSignatures",Map.of("FUNCTION:9",sameDefinition.get() ? "same" : code),
                        "skippedResourceKeys",List.copyOf(skipped.keySet()),"conflicts",List.of(updated),
                        "associations",List.of(),"missingFunctionLibraries",List.of(),"versionAssociations",List.of());
            }
        };
        var importer = new OfflineResourceImportService() {
            @Override Map<String,Object> apply(TransferBundleCodec.Decoded decoded, TransferImportOptions options, String actor,
                        TransferInstallationBindings.Profile profile, boolean preserveScope, boolean verify, TransferProgress progress,
                        List<TransferOverwriteCandidate> frozen) {
                assertEquals("token-" + options.projectCode(), frozen.get(0).token());
                events.add("write " + options.projectCode());
                var skipped = TransferOverwriteCandidate.skipped(decoded.bundle().resources(),frozen,options.overwriteSelection(),true);
                var rows = new ArrayList<Map<String,Object>>();
                if (skipped.isEmpty()) rows.add(Map.of("sourceKey","FUNCTION:9","targetId",98,"status",
                        effective.getAndSet(true) && !mappedDifferently.get() ? "REUSED" : "OVERWRITTEN"));
                skipped.forEach((key,reason) -> rows.add(Map.of("sourceKey",key,"message",reason,"status","SKIPPED")));
                return new HashMap<>(Map.of("resources",rows));
            }
        };
        var logs = new OfflineTransferLogService() {
            @Override public void recordDecodedImport(TransferBundleCodec.Decoded decoded, String digest, Map<String,Object> result, String actor, String error) { }
        };
        var service = new TransferProjectSetService(transfer,importer,logs,null) {
            @Override void requireTarget(long id, boolean lock) { }
            @Override Prior previousSteps(String base,String member,Long target,String selection,String expected,boolean discover) { return null; }
        };
        var preview = service.preview(file,true,targets);
        assertTrue(preview.ready());
        assertTrue(preview.projects().get(0).overwriteWarnings().isEmpty());
        assertTrue(service.apply(file,preview.digest(),"alice",true,targets,selected).applied());
        assertEquals(List.of("lock FIRST","lock SECOND","write FIRST","write SECOND"),events);
        mappedDifferently.set(true);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.apply(file,preview.digest(),"alice",true,targets,selected))
                .getMessage().contains("映射到同一目标后的配置不一致"));
        mappedDifferently.set(false);
        effective.set(false);
        events.clear();
        sameDefinition.set(false);
        var unequal = service.preview(file,true,targets);
        assertTrue(unequal.ready());
        assertTrue(unequal.projects().get(0).overwriteWarnings().get(0).contains("FUNCTION:98"));
        assertFalse(service.preview(file,true,targets,selected).ready());
        assertThrows(IllegalArgumentException.class, () -> service.apply(file,unequal.digest(),"alice",true,targets,selected));
        assertEquals(List.of("lock FIRST","lock SECOND"),events);
        var partial = service.apply(file,unequal.digest(),"alice",true,targets,Map.of("FIRST",selected.get("FIRST")));
        assertEquals(List.of("FUNCTION:9","RULE:3"),
                partial.projects().get(1).skippedResources().stream().map(TransferProjectSetService.SkippedResource::sourceKey).toList());
    }

    @Test public void mixedSetBindsBySelectedIdsAndRetriesWithoutReplayingMemberWrites() throws Exception {
        var header = new ArrayList<Map<String,Object>>();
        var members = new ArrayList<byte[]>();
        for (String code : List.of("FIRST", "SECOND")) {
            var project = new TransferBundle.Resource("PROJECT:3", Map.of("projectCode", code), List.of(), List.of());
            var rule = new TransferBundle.Resource("RULE:4", Map.of("projectId",3,"ruleCode","policy"), List.of(), List.of());
            byte[] archive = new TransferBundleCodec().encode(new TransferBundle(List.of(project.key()), List.of(project, rule), List.of()));
            header.add(Map.of("code",code,"sha256",Sha256Digests.bytes(archive)));
            members.add(archive);
        }
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            add(zip, "project-set.json", CanonicalJson.writeBytes(Map.of("format","TIANSHU_PROJECT_SET_V1","projects",header)));
            add(zip, "projects/1.zip", members.get(0)); add(zip, "projects/2.zip", members.get(1));
        }
        var file = new MockMultipartFile("file",bytes.toByteArray());
        var targets = Map.of("FIRST", 9007199254740993L);
        var scopes = new ArrayList<TransferImportOptions>();
        var occupied = new java.util.concurrent.atomic.AtomicReference<>("RULE:5");
        var token = new java.util.concurrent.atomic.AtomicReference<String>();
        var transfer = new OfflineResourceTransferService() {
            @Override Map<String,Object> preview(TransferBundleCodec.Decoded decoded, TransferImportOptions options,
                                                 TransferProgress progress, boolean preserveSourceScope, boolean lock) {
                var conflicts = options.updatingSetProject() ? List.of(new TransferConflict("RULE:4","RULE","policy",
                        "PROJECT_UPDATE_SELECTED",occupied.get(),"OVERWRITE","更新本项目规则")) : List.of();
                var candidates = options.updatingSetProject() && token.get() != null
                        ? List.of(new TransferOverwriteCandidate("RULE:4", occupied.get(), "RULE", "policy",
                                options.targetProjectId(), List.of("ruleDescription"), token.get())) : List.of();
                boolean skipped = !candidates.isEmpty() && options.overwriteSelection() != null && !options.overwriteSelection().containsKey("RULE:4");
                return Map.of("resources",List.of(Map.of("resourceType","PROJECT","resourceCode",options.projectCode(),"key","PROJECT:3"),
                                Map.of("resourceType","RULE","resourceCode","policy","key","RULE:4","sourcePublished",true,
                                        "selectedAction", skipped ? "SKIP" : "OVERWRITE", "skipReason","未选择覆盖")),
                        "overwriteCandidates", candidates, "skippedResourceKeys", skipped ? List.of("RULE:4") : List.of(),
                        "conflicts", conflicts, "associations",List.of(), "missingFunctionLibraries", List.of(), "versionAssociations",List.of());
            }
        };
        var importer = new OfflineResourceImportService() {
            @Override Map<String,Object> apply(TransferBundleCodec.Decoded decoded, TransferImportOptions options, String actor,
                    TransferInstallationBindings.Profile profile, boolean preserveSourceScope, boolean verify, TransferProgress progress, List<TransferOverwriteCandidate> frozen) {
                assertTrue(preserveSourceScope);
                scopes.add(options);
                var rows = new ArrayList<Map<String,Object>>();
                if (options.updatingSetProject() && options.overwriteSelection() != null) {
                    if (options.overwriteSelection().containsKey("RULE:4"))
                        rows.add(Map.of("sourceKey","RULE:4","targetId",TransferKey.parse(occupied.get()).id(),"status","OVERWRITTEN"));
                    else rows.add(Map.of("sourceKey","RULE:4","status","SKIPPED","message","未选择覆盖"));
                }
                return new HashMap<>(Map.of("targetProjectId",options.updatingSetProject() ? options.targetProjectId() : 8L, "resources",rows));
            }
        };
        var journal = new HashMap<String, List<Map<String,Object>>>();
        var logs = new OfflineTransferLogService() {
            @Override public void recordDecodedImport(TransferBundleCodec.Decoded decoded, String digest, Map<String,Object> result,
                                                      String actor, String error) {
                journal.computeIfAbsent(digest, unused -> new ArrayList<>()).add(0, Map.copyOf(result));
            }
        };
        var loads = new ArrayList<String>();
        var installation = new TransferInstallationBindings("", null) {
            @Override Profile load(String digest) { loads.add(digest); return Profile.EMPTY; }
        };
        var service = new TransferProjectSetService(transfer, importer, logs, installation) {
            @Override void requireTarget(long id, boolean lock) {
                if (id == 99) throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("无权访问该项目");
            }
            @Override Prior previousSteps(String digest, String memberDigest, Long target, String selectionDigest, String expected, boolean discover) {
                for (var result : journal.getOrDefault(memberDigest, List.of())) {
                    if (!digest.equals(result.get("projectSetDigest"))
                            || !discover && !java.util.Objects.equals(selectionDigest, result.get("projectSetSelectionDigest"))
                            || expected != null && selectionDigest != null && !expected.equals(result.get("projectSetConfirmation"))) continue;
                    return new Prior((String)result.get("projectSetConfirmation"), (String)result.get("projectSetSelectionDigest"),
                            List.of(),List.of(), ((List<?>)result.get("resourceUpdates")).stream().map(String::valueOf).toList(),
                            ((List<?>)result.get("skippedResources")).stream().map(SkippedResource.class::cast).toList());
                }
                return null;
            }
        };
        var first = service.preview(file, false, targets);
        assertTrue(first.ready());
        assertEquals(List.of("RULE · policy → RULE:5"), first.projects().get(0).resourceUpdates());
        assertEquals(List.of(), first.projects().get(1).resourceUpdates());
        assertEquals(List.of(header.get(1).get("sha256")), loads);
        assertNotEquals(service.preview(file).digest(), first.digest());
        assertThrows(IllegalArgumentException.class, () -> service.apply(file,first.digest(),"alice",false,Map.of("FIRST",22L)));
        assertThrows(IllegalArgumentException.class, () -> service.apply(file,first.digest(),"alice",true,targets));
        assertThrows(IllegalArgumentException.class, () -> service.preview(file,false,Map.of("UNKNOWN",22L)));
        assertThrows(IllegalArgumentException.class, () -> service.preview(file,false,Map.of("FIRST",22L,"SECOND",22L)));
        assertThrows(com.hengshucredit.rule.server.security.ConsoleAccessDeniedException.class,
                () -> service.preview(file,false,Map.of("FIRST",99L)));
        assertTrue(scopes.isEmpty());
        occupied.set("RULE:7");
        assertNotEquals(first.digest(), service.preview(file,false,targets).digest());
        assertThrows(IllegalArgumentException.class, () -> service.apply(file,first.digest(),"alice",false,targets));
        assertTrue(scopes.isEmpty());
        occupied.set("RULE:5");
        service.apply(file,first.digest(),"alice",false,targets);
        assertEquals(2,scopes.size());
        assertFalse(scopes.get(0).createProject());
        assertEquals(targets.get("FIRST"),scopes.get(0).targetProjectId());
        assertEquals(Map.of("3", targets.get("FIRST")),scopes.get(0).projectBindings());
        assertTrue(scopes.get(1).createProject());
        assertNull(scopes.get(1).targetProjectId());
        occupied.set("RULE:7");
        var restored = service.preview(file,false,targets);
        assertTrue(restored.applied());
        assertEquals(first.digest(), restored.digest());
        assertEquals(first.projects().get(0).resourceUpdates(), restored.projects().get(0).resourceUpdates());
        assertTrue(service.apply(file,first.digest(),"alice",false,targets).applied());
        assertEquals(2,scopes.size());

        // 相同的源 ID 在每个成员中独立解析，在同一份预检上直接提交选择。
        token.set("review-1");
        var offered = service.preview(file,false,targets);
        assertFalse(offered.applied());
        assertEquals("review-1", offered.projects().get(0).overwriteCandidates().get(0).token());
        String review = offered.digest();
        var selected = Map.of("FIRST", Map.of("RULE:4","review-1"));
        assertThrows(IllegalArgumentException.class,
                () -> service.apply(file,review,"alice",false,targets,Map.of("SECOND", selected.get("FIRST"))));
        assertThrows(IllegalArgumentException.class,
                () -> service.apply(file,review,"alice",false,targets,Map.of("OTHER", selected.get("FIRST"))));
        token.set("review-2");
        assertThrows(IllegalArgumentException.class, () -> service.apply(file,review,"alice",false,targets,Map.of()));
        assertEquals(2,scopes.size());
        token.set("review-1");
        var skipped = service.apply(file,review,"alice",false,targets,Map.of());
        assertEquals(List.of(), skipped.projects().get(0).resourceUpdates());
        assertEquals(List.of(new TransferProjectSetService.SkippedResource("RULE:4","policy","未选择覆盖",false)),
                skipped.projects().get(0).skippedResources());
        assertEquals(Map.of(),scopes.get(2).overwriteSelection());
        assertEquals(Map.of(),scopes.get(3).overwriteSelection());
        var repeated = service.apply(file,review,"alice",false,targets,Map.of("FIRST", Map.of()));
        assertEquals(skipped.projects().get(0).skippedResources(), repeated.projects().get(0).skippedResources());
        assertEquals(4,scopes.size());
        assertFalse(service.preview(file,false,targets).applied());
        var overwritten = service.apply(file,review,"alice",false,targets,selected);
        assertEquals(List.of("RULE · policy → RULE:7"), overwritten.projects().get(0).resourceUpdates());
        assertEquals(selected.get("FIRST"), scopes.get(4).overwriteSelection());
        assertEquals(Map.of(),scopes.get(5).overwriteSelection());
        token.set(null);
        assertEquals(review, service.preview(file,false,targets).digest());
        assertEquals(skipped.projects().get(0).skippedResources(),
                service.apply(file,review,"alice",false,targets,Map.of()).projects().get(0).skippedResources());
        assertEquals(6, scopes.size());
    }
}
