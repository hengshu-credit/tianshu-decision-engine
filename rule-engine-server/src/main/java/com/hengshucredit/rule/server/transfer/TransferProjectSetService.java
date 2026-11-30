package com.hengshucredit.rule.server.transfer;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.model.dto.GovernanceReviewRequest;
import com.hengshucredit.rule.model.dto.GovernanceSubmitRequest;
import com.hengshucredit.rule.model.dto.RuleListRecordChangeRequest;
import com.hengshucredit.rule.model.entity.OfflineTransferLog;
import com.hengshucredit.rule.model.entity.RuleListRecord;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import com.hengshucredit.rule.server.service.OfflineTransferLogService;
import com.hengshucredit.rule.server.service.RuleListChangeBatchService;
import jakarta.annotation.Resource;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** 子包使用彼此独立的源 ID 空间；整个合集在同一个数据库事务中生效。 */
@Service
@RequiredArgsConstructor
public class TransferProjectSetService {
    private static final int MAX_BYTES = 512 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();
    private final OfflineResourceTransferService transfer;
    private final OfflineResourceImportService importer;
    private final OfflineTransferLogService logs;
    private final TransferInstallationBindings installation;

    @Resource private RuleListChangeBatchService changes;
    @Resource private GovernanceApprovalService approvals;
    @Resource private ConsoleResourceAccess access;

    public record ExampleRecord(String libraryKey, String itemType, String itemContent, String reason) { }
    @Resource private RuleRevisionMapper revisions;

    @Resource private ConsoleProjectAccess projectAccess;
    @Resource private RuleProjectMapper projectMapper;

    public record Member(String code, String sha256, List<ExampleRecord> records, boolean restorePublished) {
        public Member { records = records == null ? List.of() : List.copyOf(records); }
    }
    public record Manifest(String format, List<Member> projects) { }
    public record LineageReference(String targetKey, String path) { }
    public record LineageResource(String key, String resourceCode, String resourceType, String sourceResourceId,
                                  List<LineageReference> references) { }
    public record Lineage(List<String> roots, List<LineageResource> resources) {
        static Lineage from(TransferBundle bundle) {
            var index = TransferSelection.index(bundle.resources());
            return new Lineage(bundle.roots(), bundle.resources().stream().map(resource -> {
                var key = TransferKey.parse(resource.key());
                var references = new java.util.LinkedHashSet<LineageReference>();
                for (var ref : resource.references()) {
                    if (!ref.external()) references.add(new LineageReference(ref.targetKey(), ref.path()));
                }
                for (var version : resource.versionReferences()) {
                    String model = TransferVersionService.includedModel(version, index);
                    if (model != null) references.add(new LineageReference(model, Objects.toString(version.get("path"), "")));
                }
                return new LineageResource(resource.key(), Objects.toString(resource.configuration().get(key.type().codeField), ""),
                        key.type().name(), Long.toString(key.id()), List.copyOf(references));
            }).toList());
        }
    }
    public record Project(String code, int resources, int settings, int exampleRecords, boolean installationBound,
                          List<String> issues, Lineage lineage, List<String> functionUpdates, List<String> resourceUpdates) { }
    public record Step(String type, String code, String targetId, String actionId, String digest, Integer lockVersion) { }
    public record Result(String digest, List<Project> projects, boolean ready, boolean applied, int publicationCount, List<Step> steps) { }
    record Prior(String confirmation, List<Step> steps, List<String> functionUpdates, List<String> resourceUpdates) { }
    private record Pending(Member member, java.nio.file.Path archive, TransferImportOptions options,
                           TransferInstallationBindings.Profile profile, Map<String,String> published,
                           Map<String,String> overwrites) { }

    @Transactional(readOnly = true)
    public Result preview(MultipartFile file) { return preview(file, false); }

    @Transactional(readOnly = true)
    public Result preview(MultipartFile file, boolean updateFunctions) { return preview(file, updateFunctions, Map.of()); }

    @Transactional(readOnly = true)
    public Result preview(MultipartFile file, boolean updateFunctions, Map<String,Long> setTargets) {
        return process(file, null, null, updateFunctions, setTargets);
    }

    @Transactional
    public Result apply(MultipartFile file, String digest, String actor) {
        return apply(file, digest, actor, false);
    }

    @Transactional
    public Result apply(MultipartFile file, String digest, String actor, boolean updateFunctions) {
        return apply(file, digest, actor, updateFunctions, Map.of());
    }

    @Transactional
    public Result apply(MultipartFile file, String digest, String actor, boolean updateFunctions, Map<String,Long> setTargets) {
        if (digest == null || !digest.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("请先预检项目合集");
        return process(file, digest, actor, updateFunctions, setTargets);
    }

    private Result process(MultipartFile file, String expected, String actor, boolean updateFunctions, Map<String,Long> setTargets) {
        try {
            return process(file.getInputStream(), file.getSize(), expected, actor, updateFunctions, setTargets, TransferProgress.NONE);
        } catch (IOException invalid) {
            throw new IllegalArgumentException("无法读取项目合集", invalid);
        }
    }

    Result process(java.io.InputStream input, long size, String expected, String actor, boolean updateFunctions,
                   Map<String,Long> setTargets, TransferProgress progress) {
        try (var files = new MemberFiles(); var zip = new ZipInputStream(new java.io.BufferedInputStream(input, 65536))) {
            if (size <= 0 || size > MAX_BYTES) throw new IllegalArgumentException("项目合集为空或超过 512 MiB");
            progress.report(0, "读取项目清单并校验预检摘要");
            byte[] header = read(zip, "project-set.json", 64 * 1024);
            String digest = Sha256Digests.bytes(header);
            // 默认选项沿用原摘要，使旧导入记录仍可恢复发布步骤。
            if (updateFunctions) digest = Sha256Digests.text("project-set:updateFunctions=true:" + digest);
            var targets = TransferImportOptions.validateSetTargets(setTargets);
            if (!targets.isEmpty()) digest = Sha256Digests.text(digest + ":setTargets:" + CanonicalJson.write(targets));
            if (expected != null && targets.isEmpty() && !digest.equals(expected)) throw new IllegalArgumentException("项目合集、目标绑定或函数更新选项已变化，请重新预检");
            Manifest manifest = JSON.readValue(header, Manifest.class);
            if (!"TIANSHU_PROJECT_SET_V1".equals(manifest.format()) || manifest.projects() == null
                    || manifest.projects().isEmpty() || manifest.projects().size() > 16)
                throw new IllegalArgumentException("项目合集清单无效");
            int remaining = MAX_BYTES - header.length;
            var codes = new HashSet<String>();
            for (Member member : manifest.projects()) {
                if (member == null || member.code() == null || member.code().isBlank() || !codes.add(member.code())
                        || member.sha256() == null || !member.sha256().matches("[a-f0-9]{64}"))
                    throw new IllegalArgumentException("项目编码或子包摘要无效");
            }
            if (!codes.containsAll(targets.keySet())) throw new IllegalArgumentException("目标绑定包含清单外的项目编码");
            for (long id : targets.values().stream().sorted().toList()) requireTarget(id, expected != null);
            List<Project> projects = new ArrayList<>();
            int publicationCount = 0, recordedMembers = 0;
            var recordedSteps = new ArrayList<Step>();
            var confirmations = new HashSet<String>();
            var plans = new LinkedHashMap<String,Map<String,String>>();
            var pending = new ArrayList<Pending>();
            for (Member member : manifest.projects()) {
                int count = manifest.projects().size();
                int previewEnd = expected == null ? 100 : 50;
                var memberProgress = progress.range(previewEnd * projects.size() / count, previewEnd * (projects.size() + 1) / count,
                        "项目 " + (projects.size() + 1) + "/" + count + " · " + member.code() + " · ");
                memberProgress.report(0, "读取子包并核对 SHA-256");
                ZipEntry entry = checkedEntry(zip, "projects/" + (projects.size() + 1) + ".zip", remaining);
                remaining -= Math.toIntExact(entry.getSize());
                var spool = files.create();
                var hasher = sha256();
                if (Files.copy(new DigestInputStream(zip, hasher), spool,
                        StandardCopyOption.REPLACE_EXISTING) != entry.getSize())
                    throw new IllegalArgumentException("项目子包大小不匹配");
                if (!member.sha256().equals(HexFormat.of().formatHex(hasher.digest())))
                    throw new IllegalArgumentException("子包摘要不符：" + member.code());
                memberProgress.report(10, "校验配置清单、模型文件和扩展摘要");
                var decoded = new TransferBundleCodec().decodeDeferred(spool);
                if (!member.sha256().equals(decoded.packageDigest())) throw new IllegalArgumentException("子包摘要不符：" + member.code());
                Long target = targets.get(member.code());
                var options = memberOptions(member, decoded.bundle(), target, updateFunctions);
                var preview = transfer.preview(decoded, options, memberProgress.range(20, 97, ""), true);
                var profile = target == null ? installation.load(member.sha256()) : TransferInstallationBindings.Profile.EMPTY;
                Project project = summarize(member, preview, profile, decoded.bundle(), updateFunctions, target != null);
                Map<String,String> overwrites = new LinkedHashMap<>();
                for (Object value : (List<?>) preview.get("conflicts")) {
                    if (value instanceof TransferConflict c && "OVERWRITE".equals(c.recommendedAction())) {
                        overwrites.put(c.resourceKey(), c.existingResourceKey());
                    }
                }
                plans.put(member.code(), overwrites);
                Map<String,String> published = new LinkedHashMap<>();
                if (member.restorePublished()) for (Object item : (List<?>) preview.get("resources")) {
                    var row = (Map<?,?>)item;
                    if (Boolean.TRUE.equals(row.get("sourcePublished")))
                        published.put((String)row.get("key"), (String)row.get("resourceCode"));
                }
                publicationCount += published.size();
                if (!targets.isEmpty() || expected == null && member.restorePublished()) {
                    var fromLog = previousSteps(digest, member.sha256(), target, expected != null);
                    if (fromLog != null) {
                        recordedMembers++;
                        recordedSteps.addAll(fromLog.steps());
                        confirmations.add(fromLog.confirmation());
                        projects.add(new Project(project.code(), project.resources(), project.settings(), project.exampleRecords(),
                                project.installationBound(), List.of(), project.lineage(), fromLog.functionUpdates(), fromLog.resourceUpdates()));
                        continue;
                    }
                }
                projects.add(project);
                if (expected != null) {
                    if (!project.issues().isEmpty()) throw new IllegalArgumentException(member.code() + "：" + String.join("，", project.issues()));
                    pending.add(new Pending(member, spool, options, profile, published, overwrites));
                }
            }
            if (zip.getNextEntry() != null) throw new IllegalArgumentException("合集含清单外文件");
            if (recordedMembers == projects.size()) {
                if (confirmations.size() != 1) throw new IllegalStateException("项目合集的确认记录不一致");
                String original = confirmations.iterator().next();
                verifyConfirmation(expected, original);
                return new Result(original, projects, false, true, publicationCount, recordedSteps);
            }
            if (recordedMembers > 0 && recordedMembers < projects.size())
                throw new IllegalStateException("项目合集的已有导入记录不完整，请核对迁移记录");
            String confirmation = targets.isEmpty() ? digest : Sha256Digests.text(digest + ":" + CanonicalJson.write(plans));
            verifyConfirmation(expected, confirmation);
            var steps = new ArrayList<Step>();
            for (int i = 0; i < pending.size(); i++) {
                var item = pending.get(i);
                var part = progress.range(50 + 50 * i / pending.size(), 50 + 50 * (i + 1) / pending.size(), item.member().code() + " · ");
                var decoded = new TransferBundleCodec().decodeDeferred(item.archive());
                var applied = importer.apply(decoded, item.options(), actor, item.profile(), true, false, part.range(0, 95, ""));
                if (!targets.isEmpty()) checkAppliedUpdates(applied, item.overwrites());
                if (!item.options().updatingSetProject()) addExamples(item.member(), applied, actor);
                var memberSteps = publicationSteps(applied, item.published());
                steps.addAll(memberSteps);
                applied.put("projectSetDigest", digest);
                applied.put("projectSetConfirmation", confirmation);
                applied.put("functionUpdates", projects.get(i).functionUpdates());
                applied.put("resourceUpdates", projects.get(i).resourceUpdates());
                applied.put("options", item.options());
                applied.put("publicationSteps", memberSteps);
                logs.recordDecodedImport(decoded, decoded.packageDigest(), applied, actor, null);
            }
            return new Result(confirmation, projects, projects.stream().allMatch(p -> p.issues().isEmpty()), expected != null, publicationCount, steps);
        } catch (IOException invalid) {
            throw new IllegalArgumentException("无法读取项目合集：" + invalid.getMessage(), invalid);
        }
    }

    private static void verifyConfirmation(String expected, String actual) {
        if (expected != null && !expected.equals(actual)) throw new IllegalArgumentException("合集选项或目标更新清单已变化，请重新预检");
    }

    private static void checkAppliedUpdates(Map<String,Object> applied, Map<String,String> selected) {
        for (Object raw : (List<?>)applied.get("resources")) {
            var row = (Map<?,?>)raw;
            String source = String.valueOf(row.get("sourceKey"));
            if (!"OVERWRITTEN".equals(row.get("status")) && !selected.containsKey(source)) continue;
            String actual = TransferKey.parse(source).type().name() + ":" + row.get("targetId");
            if (!actual.equals(selected.get(source)))
                throw new IllegalArgumentException("实际更新的目标资源已变化，请重新预检：" + source);
        }
    }

    private static final class MemberFiles implements AutoCloseable {
        private final List<java.nio.file.Path> paths = new ArrayList<>();
        java.nio.file.Path create() throws IOException {
            var file = Files.createTempFile("tianshu-project-set-", ".zip");
            paths.add(file);
            return file;
        }
        @Override public void close() throws IOException {
            for (var path : paths) Files.deleteIfExists(path);
        }
    }

    void requireTarget(long id, boolean lock) {
        access.requirePermission("PROJECT", id, "transfer:import");
        var query = new QueryWrapper<RuleProject>().select("id", "status").eq("id", id);
        if (lock) query.last("FOR UPDATE");
        var project = projectMapper.selectOne(query);
        if (project == null || Integer.valueOf(-1).equals(project.getStatus()))
            throw new IllegalArgumentException("目标项目不存在或已删除，ID=" + id);
    }

    private static TransferImportOptions memberOptions(Member member, TransferBundle bundle, Long target, boolean updateFunctions) {
        if (target == null)
            return new TransferImportOptions(null, "PROJECT", "REUSE", "REUSE", "", true, member.code(), null, Map.of())
                    .withUpdateFunctions(updateFunctions);
        var sources = bundle.resources().stream().filter(r -> r.key().startsWith("PROJECT:")).toList();
        if (sources.size() != 1 || !member.code().equals(sources.get(0).configuration().get("projectCode")))
            throw new IllegalArgumentException("合集成员与源项目不匹配");
        String sourceId = Long.toString(TransferKey.parse(sources.get(0).key()).id());
        for (var resource : bundle.resources()) {
            Object owner = resource.configuration().get("projectId");
            if (owner != null && !"0".equals(owner.toString()) && !sourceId.equals(owner.toString()))
                throw new IllegalArgumentException("合集资源不属于成员项目：" + resource.key());
        }
        return new TransferImportOptions(target, "PROJECT", "REUSE", "OVERWRITE", "", false, member.code(), null,
                Map.of(sourceId, target), false, List.of(), Map.of(), Map.of(), Map.of(), Map.of(), updateFunctions,
                Map.of(member.code(), target));
    }

    private static Project summarize(Member member, Map<String,Object> preview, TransferInstallationBindings.Profile profile,
                                     TransferBundle bundle, boolean updateFunctions, boolean updateProject) {
        String code = member.code();
        if (member.records().size() > 100) throw new IllegalArgumentException("每个子包最多附带 100 条显式名单样例");
        var libraries = new HashSet<String>();
        var keys = new HashSet<String>();
        var rows = (List<?>) preview.get("resources");
        int projectCount = 0, settings = 0;
        for (Object item : rows) {
            var row = (Map<?,?>) item;
            keys.add(String.valueOf(row.get("key")));
            if ("LIST_LIBRARY".equals(row.get("resourceType")) && "PROJECT".equals(row.get("scope")))
                libraries.add(String.valueOf(row.get("key")));
            if ("PROJECT".equals(row.get("resourceType"))) {
                projectCount++;
                if (!code.equals(row.get("resourceCode"))) throw new IllegalArgumentException("清单项目与子包不匹配：" + code);
            }
            if (row.get("pageSettingCount") instanceof Number number) settings += number.intValue();
        }
        if (projectCount != 1) throw new IllegalArgumentException("每个子包必须包含一个项目");
        List<String> issues = new ArrayList<>();
        List<String> functionUpdates = new ArrayList<>();
        List<String> resourceUpdates = new ArrayList<>();
        if (preview.get("modelScanIssue") instanceof String issue) issues.add(issue);
        for (Object value : (List<?>) preview.get("conflicts")) {
            if (value instanceof TransferConflict conflict) {
                if (updateFunctions && "FUNCTION".equals(conflict.resourceType())
                        && "FUNCTION_UPDATE_SELECTED".equals(conflict.conflictType())
                        && "OVERWRITE".equals(conflict.recommendedAction())) {
                    functionUpdates.add(conflict.resourceCode());
                } else if (updateProject && "PROJECT_UPDATE_SELECTED".equals(conflict.conflictType())
                        && "OVERWRITE".equals(conflict.recommendedAction())) {
                    resourceUpdates.add(conflict.resourceType() + " · " + conflict.resourceCode() + " → " + conflict.existingResourceKey());
                } else {
                    issues.add(conflict.message());
                }
            }
        }
        if (!((List<?>) preview.get("associations")).isEmpty()) issues.add("存在需要手工绑定的外部资源");
        if (((List<?>) preview.get("versionAssociations")).stream().map(item -> (Map<?,?>) item)
                .anyMatch(item -> !Boolean.TRUE.equals(item.get("valid")))) issues.add("存在需要手工绑定的版本");
        if (!((List<?>) preview.get("missingFunctionLibraries")).isEmpty()) issues.add("缺少目标函数库");
        for (var seed : member.records()) {
            if (!libraries.contains(seed.libraryKey()) || seed.itemContent() == null || seed.itemContent().isBlank()
                    || seed.itemType() == null || seed.itemType().isBlank())
                throw new IllegalArgumentException("名单样例须绑定子包内的项目级名单并提供类型和内容");
        }
        profile.validateKeys(keys);
        return new Project(code, rows.size(), settings, updateProject ? 0 : member.records().size(), profile.configured(),
                issues, Lineage.from(bundle), functionUpdates, resourceUpdates);
    }

    /** 只从当前账号的真实成功导入记录恢复，不按可变项目编码猜测目标。 */
    Prior previousSteps(String setDigest, String memberDigest, Long target, boolean lock) {
        var scope = projectAccess.current();
        if (scope == null || scope.userId() == null) return null;
        var query = new QueryWrapper<OfflineTransferLog>();
        query.select("content_json").eq("actor_user_id", scope.userId()).eq("operation_type","IMPORT")
                .eq("status","SUCCESS").eq("package_digest",memberDigest)
                .apply("JSON_UNQUOTE(JSON_EXTRACT(content_json,'$.result.projectSetDigest'))={0}", setDigest)
                .orderByDesc("id").last(lock ? "LIMIT 1 FOR UPDATE" : "LIMIT 1");
        var log = logs.getBaseMapper().selectOne(query);
        if (log == null) return null;
        var content = CanonicalJson.readMap(log.getContentJson());
        if (!(content.get("result") instanceof Map<?,?> result) || !(result.get("publicationSteps") instanceof List<?> raw)
                || result.get("targetProjectId") == null) return null;
        long projectId = Long.parseLong(result.get("targetProjectId").toString());
        if (target != null && projectId != target) throw new IllegalStateException("合集导入记录与绑定的目标项目不一致");
        access.requirePermission("PROJECT", projectId, "transfer:view");
        access.requirePermission("PROJECT", projectId, "transfer:import");
        return new Prior(Objects.toString(result.get("projectSetConfirmation"), setDigest),
                raw.stream().map(value -> JSON.convertValue(value, Step.class)).toList(),
                labels(result.get("functionUpdates")), labels(result.get("resourceUpdates")));
    }

    private static List<String> labels(Object value) {
        return value instanceof List<?> list ? list.stream().map(String::valueOf).toList() : List.of();
    }

    List<Step> publicationSteps(Map<String,Object> applied, Map<String,String> requested) {
        List<Step> steps = new ArrayList<>();
        for (Object value : (List<?>)applied.get("resources")) {
            var row = (Map<?,?>)value;
            String source = (String)row.get("sourceKey");
            if (!requested.containsKey(source)) continue;
            var key = TransferKey.parse(source);
            long target = ((Number)row.get("targetId")).longValue();
            if (key.type() == TransferResourceType.EXPERIMENT && "DRAFT".equals(row.get("status"))) {
                steps.add(new Step("EXPERIMENT",requested.get(source),Long.toString(target),
                        row.get("approvalRequestId").toString(),(String)row.get("snapshotDigest"),null));
            } else if (key.type() == TransferResourceType.RULE
                    && ("CREATED".equals(row.get("status")) || "OVERWRITTEN".equals(row.get("status")))) {
                var query = new QueryWrapper<RuleRevision>().eq("definition_id",target).eq("state","DRAFT");
                Object revisionId = row.get("revisionId");
                if (revisionId == null && "OVERWRITTEN".equals(row.get("status")))
                    throw new IllegalStateException("更新规则时缺少本次导入的修订 ID");
                if (revisionId != null) query.eq("id", revisionId);
                var draft = revisions.selectOne(query);
                if (draft == null) throw new IllegalStateException("缺少本次导入的规则草稿");
                steps.add(new Step("RULE", requested.get(source),Long.toString(target),draft.getId().toString(),
                        draft.getContentDigest(), draft.getLockVersion()));
            }
        }
        return steps;
    }

    private void addExamples(Member member, Map<String,Object> result, String actor) {
        if (member.records().isEmpty()) return;
        var created = new LinkedHashMap<String,Long>();
        for (Object raw : (List<?>)result.get("resources")) {
            var row = (Map<?,?>)raw;
            if ("CREATED".equals(row.get("status")) && row.get("targetId") instanceof Number id)
                created.put((String) row.get("sourceKey"), id.longValue());
        }
        for (var item : member.records()) {
            Long target = created.get(item.libraryKey());
            if (target == null) throw new IllegalArgumentException("名单样例只能加入本次新建的项目名单");
            access.require("LIST_LIBRARY", target, "edit");
            for (String permission : List.of("list:submit","approval:submit","approval:approve"))
                access.requirePermission("LIST_LIBRARY", target, permission);
            var record = new RuleListRecord();
            record.setItemType(item.itemType()); record.setItemContent(item.itemContent());
            record.setReason(item.reason()); record.setStatus(1);
            var request = new RuleListRecordChangeRequest();
            request.setOperation("ADD"); request.setRecord(record);
            var batch = changes.stageSingle(target, request, actor);
            if (!batch.isSubmittable()) throw new IllegalArgumentException("名单样例校验失败：" + item.libraryKey());
            var submit = new GovernanceSubmitRequest();
            submit.setComment("项目合集预置名单样例");
            approvals.submit(batch.getApprovalRequestId(), submit, actor);
            var review = new GovernanceReviewRequest();
            review.setComment(submit.getComment());
            if (!"APPROVED".equals(approvals.approve(batch.getApprovalRequestId(), review, actor).getStatus()))
                throw new IllegalStateException("名单样例审批未生效");
        }
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static ZipEntry checkedEntry(ZipInputStream zip, String path, int limit) throws IOException {
        ZipEntry entry = zip.getNextEntry();
        if (entry == null || !Objects.equals(entry.getName(), path) || entry.getMethod() != ZipEntry.STORED
                || entry.getSize() <= 0 || entry.getSize() > limit)
            throw new IllegalArgumentException("项目合集文件缺失或长度无效：" + path);
        return entry;
    }

    private static byte[] read(ZipInputStream zip, String path, int limit) throws IOException {
        ZipEntry entry = checkedEntry(zip, path, limit);
        byte[] bytes = new byte[(int) entry.getSize()];
        if (zip.readNBytes(bytes, 0, bytes.length) != bytes.length || zip.read() != -1) throw new IllegalArgumentException("子包长度不符：" + path);
        return bytes;
    }
}
