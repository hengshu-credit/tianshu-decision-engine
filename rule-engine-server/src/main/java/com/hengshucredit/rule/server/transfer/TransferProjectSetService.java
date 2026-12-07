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

    Map<String,Object> inventory(java.nio.file.Path file) {
        try(var zip=new ZipInputStream(new java.io.BufferedInputStream(Files.newInputStream(file)))) {
            var manifest=JSON.readValue(read(zip,"project-set.json",64*1024),Manifest.class);
            if (!"TIANSHU_PROJECT_SET_V1".equals(manifest.format()) || manifest.projects()==null || manifest.projects().isEmpty())
                throw new IllegalArgumentException("项目合集清单无效");
            return Map.of("members",manifest.projects().stream().map(member->Map.of("code",member.code())).toList());
        } catch(IOException e) { throw new IllegalArgumentException("读取项目合集清单失败",e); }
    }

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
                    String model = TransferVersionService.ownerKey(version);
                    if (index.containsKey(model)) references.add(new LineageReference(model, Objects.toString(version.get("path"), "")));
                }
                for (var setting : resource.pageSettings()) {
                    if (setting.get("contextDefinitionId") != null)
                        references.add(new LineageReference("RULE:" + setting.get("contextDefinitionId"), "测试用例上下文"));
                }
                return new LineageResource(resource.key(), Objects.toString(resource.configuration().get(key.type().codeField), ""),
                        key.type().name(), Long.toString(key.id()), List.copyOf(references));
            }).toList());
        }
    }
    public record SkippedResource(String sourceKey, String resourceCode, String reason, boolean selected) { }
    public record Project(String code, int resources, int settings, int exampleRecords, boolean installationBound,
                          List<String> issues, Lineage lineage, List<String> functionUpdates, List<String> resourceUpdates,
                          List<TransferOverwriteCandidate> overwriteCandidates, List<SkippedResource> skippedResources, List<String> overwriteWarnings,
                          List<Map<String,Object>> reviewRows) {
        Project withOutcome(List<String> issues, List<String> functionUpdates, List<String> resourceUpdates,
                            List<TransferOverwriteCandidate> candidates, List<SkippedResource> skipped, List<String> warnings) {
            return new Project(code, resources, settings, exampleRecords, installationBound, issues, lineage,
                    functionUpdates, resourceUpdates, candidates, skipped, warnings, reviewRows);
        }
    }
    public record Step(String type, String code, String targetId, String actionId, String digest, Integer lockVersion) { }
    public record Result(String digest, List<Project> projects, boolean ready, boolean applied, int publicationCount, List<Step> steps,
                         List<Map<String,Object>> deliveries, List<Map<String,Object>> resources) {
        public Result(String digest,List<Project> projects,boolean ready,boolean applied,int publicationCount,List<Step> steps) {
            this(digest,projects,ready,applied,publicationCount,steps,List.of(),List.of());
        }
    }
    record Prior(String confirmation, String selectionDigest, List<Step> steps, List<String> functionUpdates, List<String> resourceUpdates,
                 List<SkippedResource> skippedResources) { }
    private record Pending(Member member, java.nio.file.Path archive, TransferImportOptions options,
                           TransferInstallationBindings.Profile profile, Map<String,String> published,
                           Map<String,String> overwrites, java.util.Set<String> skipped) { }
    private record SharedChange(String member, String resourceCode, String signature, boolean active) { }

    @Transactional(readOnly = true)
    public Result preview(MultipartFile file) { return preview(file, false); }

    @Transactional(readOnly = true)
    public Result preview(MultipartFile file, boolean updateFunctions) { return preview(file, updateFunctions, Map.of()); }

    @Transactional(readOnly = true)
    public Result preview(MultipartFile file, boolean updateFunctions, Map<String,Long> setTargets) {
        return preview(file, updateFunctions, setTargets, null);
    }

    @Transactional(readOnly = true)
    public Result preview(MultipartFile file, boolean updateFunctions, Map<String,Long> setTargets,
                          Map<String,Map<String,String>> selections) {
        return preview(file, updateFunctions, setTargets, selections, false);
    }

    @Transactional(readOnly = true)
    public Result preview(MultipartFile file, boolean updateFunctions, Map<String,Long> setTargets,
                          Map<String,Map<String,String>> selections, boolean skipTestCases) {
        return process(file, null, null, updateFunctions, setTargets, selections, skipTestCases);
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
        return apply(file, digest, actor, updateFunctions, setTargets, null);
    }

    @Transactional
    public Result apply(MultipartFile file, String digest, String actor, boolean updateFunctions, Map<String,Long> setTargets,
                        Map<String,Map<String,String>> selections) {
        return apply(file, digest, actor, updateFunctions, setTargets, selections, false);
    }

    @Transactional
    public Result apply(MultipartFile file, String digest, String actor, boolean updateFunctions, Map<String,Long> setTargets,
                        Map<String,Map<String,String>> selections, boolean skipTestCases) {
        if (digest == null || !digest.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("请先预检项目合集");
        return process(file, digest, actor, updateFunctions, setTargets, selections, skipTestCases);
    }

    private Result process(MultipartFile file, String expected, String actor, boolean updateFunctions, Map<String,Long> setTargets,
                           Map<String,Map<String,String>> selections, boolean skipTestCases) {
        try {
            return process(file.getInputStream(), file.getSize(), expected, actor, updateFunctions, setTargets, selections, skipTestCases, TransferProgress.NONE);
        } catch (IOException invalid) {
            throw new IllegalArgumentException("无法读取项目合集", invalid);
        }
    }

    Result process(java.io.InputStream input, long size, String expected, String actor, boolean updateFunctions,
                   Map<String,Long> setTargets, Map<String,Map<String,String>> selections, boolean skipTestCases, TransferProgress progress) {
        return process(input,size,expected,actor,updateFunctions,setTargets,selections,skipTestCases,progress,null);
    }

    Result process(java.io.InputStream input, long size, String expected, String actor, boolean updateFunctions,
                   Map<String,Long> setTargets, Map<String,Map<String,String>> selections, boolean skipTestCases, TransferProgress progress, TransferImportDecisions decisions) {
        return process(input,size,expected,actor,updateFunctions,setTargets,selections,skipTestCases,progress,decisions,null);
    }

    Result process(java.io.InputStream input, long size, String expected, String actor, boolean updateFunctions,
                   Map<String,Long> setTargets, Map<String,Map<String,String>> selections, boolean skipTestCases,
                   TransferProgress progress, TransferImportDecisions decisions, TransferPackageInventory inventory) {
        try (var files = new MemberFiles(); var zip = new ZipInputStream(new java.io.BufferedInputStream(input, 65536))) {
            if (size <= 0 || size > MAX_BYTES) throw new IllegalArgumentException("项目合集为空或超过 512 MiB");
            progress.report(0, "读取项目清单并校验预检摘要");
            byte[] header = read(zip, "project-set.json", 64 * 1024);
            String digest = Sha256Digests.bytes(header);
            // 默认选项沿用原摘要，使旧导入记录仍可恢复发布步骤。
            if (updateFunctions) digest = Sha256Digests.text("project-set:updateFunctions=true:" + digest);
            if (skipTestCases) digest = Sha256Digests.text("project-set:skipTestCases=true:" + digest);
            var targets = TransferImportOptions.validateSetTargets(setTargets);
            if (!targets.isEmpty()) digest = Sha256Digests.text(digest + ":setTargets:" + CanonicalJson.write(targets));
            if (decisions==null && expected != null && targets.isEmpty() && !updateFunctions && !digest.equals(expected)) throw new IllegalArgumentException("项目合集、目标绑定或函数更新选项已变化，请重新预检");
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
            if (selections != null && !codes.containsAll(selections.keySet()))
                throw new IllegalArgumentException("覆盖选择包含清单外的项目编码");
            // 缺省成员与显式空成员都表示不覆盖；唯有整个参数缺省沿用旧客户端语义。
            var memberSelections = new LinkedHashMap<String,Map<String,String>>();
            if (selections != null) for (String code : codes) {
                var selection = selections.getOrDefault(code, Map.of());
                if (selection == null) throw new IllegalArgumentException("合集成员的覆盖选择不能为空值");
                memberSelections.put(code, selection);
            }
            String selectionDigest = selections == null ? null : Sha256Digests.text(CanonicalJson.write(memberSelections));
            for (long id : targets.values().stream().sorted().toList()) {
                var scope = projectAccess == null ? null : projectAccess.current();
                if (expected != null || scope == null || scope.can("transfer:import", id)) requireTarget(id, expected != null);
            }
            List<Project> projects = new ArrayList<>();
            int publicationCount = 0;
            var tokens = new LinkedHashMap<String,Map<String,String>>();
            var plans = new LinkedHashMap<String,Map<String,String>>();
            var sharedChanges = new LinkedHashMap<String,List<SharedChange>>();
            var pending = new ArrayList<Pending>();
            boolean canRecover = decisions==null;
            int memberIndex = 0;
            for (Member member : manifest.projects()) {
                int count = manifest.projects().size();
                int previewEnd = expected == null ? 100 : 50;
                var memberProgress = progress.range(previewEnd * projects.size() / count, previewEnd * (projects.size() + 1) / count,
                        "项目 " + (projects.size() + 1) + "/" + count + " · " + member.code() + " · ");
                memberProgress.report(0, "读取子包并核对 SHA-256");
                ZipEntry entry = checkedEntry(zip, "projects/" + (++memberIndex) + ".zip", remaining);
                remaining -= Math.toIntExact(entry.getSize());
                var spool = files.create();
                var hasher = sha256();
                if (Files.copy(new DigestInputStream(zip, hasher), spool,
                        StandardCopyOption.REPLACE_EXISTING) != entry.getSize())
                    throw new IllegalArgumentException("项目子包大小不匹配");
                if (!member.sha256().equals(HexFormat.of().formatHex(hasher.digest())))
                    throw new IllegalArgumentException("子包摘要不符：" + member.code());
                memberProgress.report(10, "校验配置清单、模型文件和扩展摘要");
                var decoded = TransferArchivedRuleVersions.expand(new TransferBundleCodec().decodeDeferred(spool));
                if (!member.sha256().equals(decoded.packageDigest())) throw new IllegalArgumentException("子包摘要不符：" + member.code());

                if (inventory != null) inventory.capture(member.code(),decoded.bundle());
                if (decisions!=null && (decisions.projects().get(member.code())!=null
                        && "SKIP".equals(decisions.projects().get(member.code()).mode()) || decisions.rows()!=null && decisions.member(member.code()).isEmpty())) continue;
                Long target = targets.get(member.code());
                var options = memberOptions(member, decoded.bundle(), target, updateFunctions)
                        .withOverwriteSelection(memberSelections.get(member.code())).withSkippedTestCases(skipTestCases).reviewedMember(member.code(),decisions);
                // 在第一笔写入前锁住所有成员的目标并保留各自的候选，后续成员仍按原确认选择执行。
                var preview = transfer.preview(decoded, options, memberProgress.range(20, 97, ""), true, expected != null);
                if (target != null && projectAccess != null && projectAccess.current() != null && !projectAccess.current().can("transfer:import", target)) {
                    var issues = new ArrayList<>(labels(preview.get("permissionIssues")));
                    issues.add("目标项目 #" + target + " 需要 transfer:import");
                    preview = new LinkedHashMap<>(preview);
                    preview.put("permissionIssues", issues);
                }
                canRecover &= labels(preview.get("permissionIssues")).isEmpty();
                var operatorScope = projectAccess == null ? null : projectAccess.current();
                var profile = target == null && labels(preview.get("permissionIssues")).isEmpty()
                        && (operatorScope == null || operatorScope.globalCan("system:edit"))
                        ? installation.load(member.sha256()) : TransferInstallationBindings.Profile.EMPTY;
                var skipped = new HashSet<>(labels(preview.get("skippedResourceKeys")));
                Project project = summarize(member, preview, profile, decoded.bundle(), updateFunctions, target != null, skipped, options.overwriteSelection());
                var memberTokens = new LinkedHashMap<String,String>();
                var signatures = (Map<?,?>)preview.getOrDefault("desiredSignatures", Map.of());
                for (var candidate : project.overwriteCandidates()) {
                    memberTokens.put(candidate.sourceKey(), candidate.token());
                    sharedChanges.computeIfAbsent(candidate.targetKey(), ignored -> new ArrayList<>()).add(new SharedChange(
                            member.code(), candidate.resourceCode(), (String)signatures.get(candidate.sourceKey()), !skipped.contains(candidate.sourceKey())));
                }
                if (!memberTokens.isEmpty()) tokens.put(member.code(), memberTokens);
                Map<String,String> overwrites = new LinkedHashMap<>();
                for (Object value : (List<?>) preview.get("conflicts")) {
                    if (value instanceof TransferConflict c && "OVERWRITE".equals(c.recommendedAction())) {
                        overwrites.put(c.resourceKey(), c.existingResourceKey());
                    }
                }
                plans.put(member.code(), Map.copyOf(overwrites));
                overwrites.keySet().removeAll(skipped);
                Map<String,String> published = new LinkedHashMap<>();
                if (member.restorePublished() || decisions!=null) for (Object item : (List<?>) preview.get("resources")) {
                    var row = (Map<?,?>)item;
                    if (Boolean.TRUE.equals(row.get("sourcePublished")) && !Boolean.TRUE.equals(row.get("reused"))
                            && !skipped.contains(row.get("key")))
                        published.put((String)row.get("key"), (String)row.get("resourceCode"));
                }
                publicationCount += published.size();
                projects.add(project);
                pending.add(new Pending(member, spool, options, profile, published, overwrites, skipped));
            }
            if (decisions!=null && projects.isEmpty()) throw new IllegalArgumentException("没有勾选需要导入的资源");
            if (zip.getNextEntry() != null) throw new IllegalArgumentException("合集含清单外文件");
            boolean lookup = !targets.isEmpty() || selections != null || expected == null && manifest.projects().stream().anyMatch(Member::restorePublished);
            boolean freshChoices = expected == null && selections == null && !tokens.isEmpty();
            if (lookup && !freshChoices && canRecover) {
                // 无剩余差异时，重新打开文件可找回上次发布步骤。仍有候选时只匹配同一份选择。
                boolean discover = expected == null && selections == null && tokens.isEmpty();
                var previous = recover(pending, projects, digest, selectionDigest, expected, discover);
                if (previous != null) return previous;
            }
            checkSharedTargets(sharedChanges, projects, expected != null || selections != null);
            String confirmation = targets.isEmpty() ? digest : Sha256Digests.text(digest + ":" + CanonicalJson.write(plans));
            if (decisions!=null) confirmation=Sha256Digests.text(confirmation+":"+CanonicalJson.write(decisions));
            if (!tokens.isEmpty()) confirmation = Sha256Digests.text(confirmation + ":overwriteCandidates:" + CanonicalJson.write(tokens));
            verifyConfirmation(expected, confirmation);
            boolean ready = projects.stream().allMatch(project -> project.issues().isEmpty());
            if (expected == null) return new Result(confirmation, projects, ready, false, publicationCount, List.of());
            for (var project : projects) {
                if (!project.issues().isEmpty()) throw new IllegalArgumentException(project.code() + "：" + String.join("，", project.issues()));
                var chosen = memberSelections.get(project.code());
                if (chosen != null && !tokens.getOrDefault(project.code(), Map.of()).entrySet().containsAll(chosen.entrySet()))
                    throw new IllegalArgumentException(project.code() + "：覆盖项或目标配置已变化，请重新预检");
            }
            var steps = new ArrayList<Step>();
            var deliveries = new ArrayList<Map<String,Object>>();
            var actualRows = new ArrayList<Map<String,Object>>();
            var updatedTargets = new HashSet<String>();
            for (int i = 0; i < pending.size(); i++) {
                var item = pending.get(i);
                var part = progress.range(50 + 50 * i / pending.size(), 50 + 50 * (i + 1) / pending.size(), item.member().code() + " · ");
                var decoded = TransferArchivedRuleVersions.expand(new TransferBundleCodec().decodeDeferred(item.archive()));
                var project = projects.get(i);
                var applied = importer.apply(decoded, item.options(), actor, item.profile(), true, false, part.range(0, 95, ""),
                        item.options().overwriteSelection() == null ? null : project.overwriteCandidates());
                if(decisions!=null) {
                    deliveries.addAll(reviewedSteps(applied,item.options()));
                    for(Object raw:(List<?>)applied.get("resources")) {
                        var row=CanonicalJson.readMap(CanonicalJson.write(raw));
                        row.put("member",item.member().code()); actualRows.add(row);
                    }
                }
                if (decisions==null && (!targets.isEmpty() || selections != null)) checkAppliedUpdates(applied, item.overwrites(), updatedTargets);
                if (!item.options().updatingSetProject()) addExamples(item.member(), applied, actor, item.skipped());
                var memberSteps = publicationSteps(applied, item.published());
                steps.addAll(memberSteps);
                applied.put("projectSetDigest", digest);
                applied.put("projectSetConfirmation", confirmation);
                if (selectionDigest != null) applied.put("projectSetSelectionDigest", selectionDigest);
                applied.put("functionUpdates", projects.get(i).functionUpdates());
                applied.put("resourceUpdates", projects.get(i).resourceUpdates());
                var skipped = skippedResources((List<?>)applied.get("resources"), project.lineage(), item.options().overwriteSelection(), true);
                projects.set(i, project.withOutcome(project.issues(), project.functionUpdates(), project.resourceUpdates(),
                        project.overwriteCandidates(), skipped, project.overwriteWarnings()));
                applied.put("skippedResources", skipped);
                applied.put("options", item.options());
                applied.put("publicationSteps", memberSteps);
                logs.recordDecodedImport(decoded, decoded.packageDigest(), applied, actor, null);
            }
            return new Result(confirmation, projects, true, true, publicationCount, steps,deliveries,actualRows);
        } catch (IOException invalid) {
            throw new IllegalArgumentException("无法读取项目合集：" + invalid.getMessage(), invalid);
        }
    }

    private static void checkSharedTargets(Map<String,List<SharedChange>> changes, List<Project> projects, boolean confirmed) {
        var warnings = new LinkedHashMap<String,List<String>>();
        var blockers = new LinkedHashMap<String,List<String>>();
        for (var group : changes.entrySet()) {
            var entries = group.getValue();
            if (entries.stream().map(SharedChange::member).distinct().count() < 2 || equivalent(entries)) continue;
            String sources = String.join("、", entries.stream().map(item -> item.member() + " / " + item.resourceCode()).toList());
            String message = sources + " 对同一目标 " + group.getKey() + " 提供了不同的配置，请只选择内容一致的来源";
            var active = entries.stream().filter(SharedChange::active).toList();
            for (String code : entries.stream().map(SharedChange::member).distinct().toList())
                warnings.computeIfAbsent(code, unused -> new ArrayList<>()).add(message);
            if (confirmed && !equivalent(active)) {
                for (String code : active.stream().map(SharedChange::member).distinct().toList())
                    blockers.computeIfAbsent(code, unused -> new ArrayList<>()).add(message);
            }
        }
        for (int i = 0; i < projects.size(); i++) {
            var p = projects.get(i);
            if (!warnings.containsKey(p.code())) continue;
            var issues = new ArrayList<>(p.issues());
            issues.addAll(blockers.getOrDefault(p.code(), List.of()));
            projects.set(i, p.withOutcome(issues, p.functionUpdates(), p.resourceUpdates(),
                    p.overwriteCandidates(), p.skippedResources(), warnings.get(p.code())));
        }
    }

    private static boolean equivalent(List<SharedChange> changes) {
        return changes.size() < 2 || changes.get(0).signature() != null
                && changes.stream().allMatch(change -> changes.get(0).signature().equals(change.signature()));
    }

    private Result recover(List<Pending> pending, List<Project> projects, String digest, String selectionDigest,
                           String expected, boolean discover) {
        var restored = new ArrayList<Project>();
        var steps = new ArrayList<Step>();
        Prior first = null;
        for (int i = 0; i < pending.size(); i++) {
            var item = pending.get(i);
            var prior = previousSteps(digest, item.member().sha256(), item.options().targetProjectId(), selectionDigest, expected, discover);
            if (prior == null) continue;
            if (first != null && (!first.confirmation().equals(prior.confirmation())
                    || !Objects.equals(first.selectionDigest(), prior.selectionDigest())))
                throw new IllegalStateException("项目合集的确认记录不一致");
            first = prior;
            var p = projects.get(i);
            restored.add(p.withOutcome(List.of(), prior.functionUpdates(), prior.resourceUpdates(), List.of(), prior.skippedResources(), List.of()));
            steps.addAll(prior.steps());
        }
        if (first == null) return null;
        if (restored.size() != projects.size()) throw new IllegalStateException("项目合集的已有导入记录不完整，请核对迁移记录");
        verifyConfirmation(expected, first.confirmation());
        return new Result(first.confirmation(), restored, false, true, steps.size(), steps);
    }

    private static void verifyConfirmation(String expected, String actual) {
        if (expected != null && !expected.equals(actual)) throw new IllegalArgumentException("合集选项或目标更新清单已变化，请重新预检");
    }

    private static void checkAppliedUpdates(Map<String,Object> applied, Map<String,String> selected, java.util.Set<String> updatedTargets) {
        for (Object raw : (List<?>)applied.get("resources")) {
            var row = (Map<?,?>)raw;
            String source = String.valueOf(row.get("sourceKey"));
            if (!"OVERWRITTEN".equals(row.get("status")) && !selected.containsKey(source)) continue;
            String actual = TransferKey.parse(source).type().name() + ":" + row.get("targetId");
            if (!actual.equals(selected.get(source)))
                throw new IllegalArgumentException("实际更新的目标资源已变化，请重新预检：" + source);
            // 新建依赖在预检时尚无现场 ID；重复命中同一目标，第二份定义必须与已生效的内容一致。
            if (!updatedTargets.add(actual) && !"REUSED".equals(row.get("status")))
                throw new IllegalArgumentException("多个成员映射到同一目标后的配置不一致，请选择一个来源：" + actual);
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
                                     TransferBundle bundle, boolean updateFunctions, boolean updateProject, java.util.Set<String> skipped,
                                     Map<String,String> selection) {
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
            if (!skipped.contains(row.get("key")) && row.get("pageSettingCount") instanceof Number number) settings += number.intValue();
        }
        if (projectCount!=1 && (projectCount!=0 || bundle.resources().stream().filter(r->r.key().startsWith("PROJECT:")).count()!=1))
            throw new IllegalArgumentException("每个子包必须包含一个项目");
        List<String> issues = new ArrayList<>(labels(preview.get("permissionIssues")));
        List<String> functionUpdates = new ArrayList<>();
        List<String> resourceUpdates = new ArrayList<>();
        if (preview.get("modelScanIssue") instanceof String issue) issues.add(issue);
        issues.addAll(labels(preview.get("missingPythonEnvironments")));
        var conflicts = (List<?>) preview.get("conflicts");
        boolean chooseProject = !updateProject && conflicts.stream().anyMatch(value -> value instanceof TransferConflict conflict
                && "PROJECT".equals(conflict.resourceType()) && "SELECT_PROJECT".equals(conflict.recommendedAction()));
        for (Object value : conflicts) {
            if (value instanceof TransferConflict conflict && !skipped.contains(conflict.resourceKey())) {
                if ("FIXED_VERSION".equals(conflict.conflictType()) && java.util.Set.of("NEW_FIXED","OVERWRITE_FIXED").contains(conflict.recommendedAction())) continue;
                if (chooseProject && "RULE_CODE_CONFLICT".equals(conflict.conflictType())) continue;
                if (java.util.Set.of("IDENTICAL","REVIEWED_REUSE").contains(conflict.conflictType()) && "REUSE".equals(conflict.recommendedAction())) continue;
                if (updateFunctions && "FUNCTION".equals(conflict.resourceType())
                        && "FUNCTION_UPDATE_SELECTED".equals(conflict.conflictType())
                        && "OVERWRITE".equals(conflict.recommendedAction())) {
                    functionUpdates.add(conflict.resourceCode());
                } else if (updateProject && "PROJECT_UPDATE_SELECTED".equals(conflict.conflictType())
                        && "OVERWRITE".equals(conflict.recommendedAction())) {
                    resourceUpdates.add(conflict.resourceType() + " · " + conflict.resourceCode() + " → " + conflict.existingResourceKey());
                } else {
                    issues.add(conflict.resourceType() + " · " + conflict.resourceCode() + "（" + conflict.resourceKey() + "）：" + conflict.message());
                }
            }
        }
        for(Object external:(List<?>)preview.get("associations")) {
            if (external instanceof Map<?,?> ref && !Boolean.TRUE.equals(ref.get("resolved")))
                issues.add("外部关联 "+ref.get("sourceResourceKey")+" "+ref.get("path")+"：请选择 "+ref.get("targetResourceType")+" "+ref.get("targetCode")+" 的目标资源或字段");
        }
        for (var item : (List<?>) preview.get("versionAssociations")) {
            var ref = (Map<?,?>) item;
            if (!Boolean.TRUE.equals(ref.get("valid"))) issues.add("固定版本 " + ref.get("sourceResourceKey") + " " + ref.get("path")
                    + "：" + Objects.toString(ref.get("message"), "请在单项目包预检中绑定目标版本"));
        }
        if (!((List<?>) preview.get("missingFunctionLibraries")).isEmpty()) issues.add("缺少目标函数库");
        for (var seed : member.records()) {
            if (!bundle.resources().stream().anyMatch(resource -> resource.key().equals(seed.libraryKey()) && resource.key().startsWith("LIST_LIBRARY:") && "PROJECT".equals(resource.configuration().get("scope"))) || seed.itemContent() == null || seed.itemContent().isBlank()
                    || seed.itemType() == null || seed.itemType().isBlank())
                throw new IllegalArgumentException("名单样例须绑定子包内的项目级名单并提供类型和内容");
        }
        profile.validateKeys(TransferSelection.index(bundle.resources()).keySet());
        int examples = updateProject ? 0 : (int)member.records().stream().filter(seed -> libraries.contains(seed.libraryKey()) && !skipped.contains(seed.libraryKey())).count();
        var candidates = ((List<?>)preview.getOrDefault("overwriteCandidates", List.of())).stream()
                .map(TransferOverwriteCandidate.class::cast).toList();
        var lineage = Lineage.from(bundle);
        return new Project(code, rows.size(), settings, examples, profile.configured(), issues, lineage, functionUpdates,
                resourceUpdates, candidates, skippedResources(rows, lineage, selection, false), List.of(), rows.stream().map(item -> {
                    var row = CanonicalJson.readMap(CanonicalJson.write(item));
                    if (profile.configured() && row.get("environmentChecks") instanceof List<?> checks)
                        row.put("environmentChecks", profile.review(String.valueOf(row.get("key")), checks));
                    row.put("member",code); return row;
                }).toList());
    }

    private static List<SkippedResource> skippedResources(List<?> rows, Lineage lineage, Map<String,String> selection, boolean applied) {
        var codes = new LinkedHashMap<String,String>();
        for (var item : lineage.resources()) codes.put(item.key(), item.resourceCode());
        var skipped = new ArrayList<SkippedResource>();
        for (Object value : rows) {
            var row = (Map<?,?>)value;
            if (applied ? !"SKIPPED".equals(row.get("status")) : !"SKIP".equals(row.get("selectedAction"))) continue;
            String source = (String)row.get(applied ? "sourceKey" : "key");
            String reason = Objects.toString(row.get(applied ? "message" : "skipReason"), "");
            skipped.add(new SkippedResource(source, codes.get(source), reason, selection != null && selection.containsKey(source)));
        }
        return skipped;
    }

    /** 只从当前账号的真实成功导入记录恢复，不按可变项目编码猜测目标。 */
    Prior previousSteps(String setDigest, String memberDigest, Long target, String selectionDigest, String expected, boolean discover) {
        var scope = projectAccess.current();
        if (scope == null || scope.userId() == null) return null;
        var query = new QueryWrapper<OfflineTransferLog>();
        query.select("content_json").eq("actor_user_id", scope.userId()).eq("operation_type","IMPORT")
                .eq("status","SUCCESS").eq("package_digest",memberDigest)
                .apply("JSON_UNQUOTE(JSON_EXTRACT(content_json,'$.result.projectSetDigest'))={0}", setDigest);
        if (!discover) {
            String field = "JSON_UNQUOTE(JSON_EXTRACT(content_json,'$.result.projectSetSelectionDigest'))";
            if (selectionDigest == null) query.apply(field + " IS NULL");
            else query.apply(field + "={0}", selectionDigest);
        }
        if (expected != null && selectionDigest != null)
            query.apply("JSON_UNQUOTE(JSON_EXTRACT(content_json,'$.result.projectSetConfirmation'))={0}", expected);
        query.orderByDesc("id").last(expected != null ? "LIMIT 1 FOR UPDATE" : "LIMIT 1");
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
                Objects.toString(result.get("projectSetSelectionDigest"), null),
                raw.stream().map(value -> JSON.convertValue(value, Step.class)).toList(),
                labels(result.get("functionUpdates")), labels(result.get("resourceUpdates")),
                result.get("skippedResources") instanceof List<?> skipped
                        ? skipped.stream().map(value -> JSON.convertValue(value, SkippedResource.class)).toList() : List.of());
    }

    private static List<String> labels(Object value) {
        return value instanceof List<?> list ? list.stream().map(String::valueOf).toList() : List.of();
    }

    List<Map<String,Object>> reviewedSteps(Map<String,Object> applied,TransferImportOptions options) {
        var requested=new LinkedHashMap<String,String>();
        for(Object value:(List<?>)applied.getOrDefault("resources",List.of())) {
            var row=(Map<?,?>)value;
            String key=String.valueOf(row.get("sourceKey"));
            var choice=options.decision(key);
            if(choice!=null && !"DRAFT".equals(choice.delivery())) requested.put(key,choice.targetCode());
        }
        var result=new ArrayList<Map<String,Object>>();
        for(var step:publicationSteps(applied,requested)) {
            var row=CanonicalJson.readMap(CanonicalJson.write(step));
            var source=((List<?>)applied.get("resources")).stream().map(value->(Map<?,?>)value)
                    .filter(value->Objects.toString(value.get("targetId"),"").equals(step.targetId()))
                    .filter(value->step.type().equals(TransferKey.parse(String.valueOf(value.get("sourceKey"))).type().name()))
                    .filter(value->Objects.toString(value.get("RULE".equals(step.type())?"revisionId":"approvalRequestId"),"").equals(step.actionId()))
                    .findFirst().orElseThrow();
            var decision=options.decision(String.valueOf(source.get("sourceKey")));
            row.put("delivery",decision.delivery()); row.put("member",decision.member()); row.put("key",decision.key());
            row.put("requiresOverwrite", source.get("requiresOverwrite"));
            result.add(row);
        }
        return result;
    }

    List<Step> publicationSteps(Map<String,Object> applied, Map<String,String> requested) {
        List<Step> steps = new ArrayList<>();
        for (Object value : (List<?>)applied.get("resources")) {
            var row = (Map<?,?>)value;
            String source = (String)row.get("sourceKey");
            if (!requested.containsKey(source)) continue;
            var key = TransferKey.parse(source);
            if (key.type() == TransferResourceType.EXPERIMENT && "DRAFT".equals(row.get("status"))) {
                long target = ((Number)row.get("targetId")).longValue();
                steps.add(new Step("EXPERIMENT",requested.get(source),Long.toString(target),
                        row.get("approvalRequestId").toString(),(String)row.get("snapshotDigest"),null));
            } else if (key.type() == TransferResourceType.RULE
                    && ("CREATED".equals(row.get("status")) || "OVERWRITTEN".equals(row.get("status")) || "FIXED_CREATED".equals(row.get("status")))) {
                long target = ((Number)row.get("targetId")).longValue();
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

    private void addExamples(Member member, Map<String,Object> result, String actor, java.util.Set<String> skipped) {
        if (member.records().isEmpty()) return;
        var created = new LinkedHashMap<String,Long>();
        for (Object raw : (List<?>)result.get("resources")) {
            var row = (Map<?,?>)raw;
            if ("CREATED".equals(row.get("status")) && row.get("targetId") instanceof Number id)
                created.put((String) row.get("sourceKey"), id.longValue());
        }
        for (var item : member.records()) {
            if (skipped.contains(item.libraryKey()) || !((Map<?,?>)result.get("resourceIdMapping")).containsKey(item.libraryKey())) continue;
            Long target = created.get(item.libraryKey());
            if (target == null) throw new IllegalArgumentException("名单样例只能加入本次新建的项目名单");
            access.require("LIST_LIBRARY", target, "edit");
            for (String permission : List.of("list:upload","list:submit","list:approve","approval:submit","approval:approve"))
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

    /** 已提交的旧方案复用受限 ZIP 读取器，仅恢复原始包清单，不再对当前生产数据执行预检。 */
    static void restoreInventory(java.nio.file.Path archive, TransferPackageInventory inventory) throws IOException {
        try (var files = new MemberFiles(); var zip = new ZipInputStream(new java.io.BufferedInputStream(Files.newInputStream(archive)))) {
            byte[] header = read(zip,"project-set.json",64 * 1024);
            var manifest = JSON.readValue(header,Manifest.class);
            if (!"TIANSHU_PROJECT_SET_V1".equals(manifest.format()) || manifest.projects()==null || manifest.projects().isEmpty() || manifest.projects().size()>16)
                throw new IllegalArgumentException("项目合集清单无效");
            int index=0, remaining=MAX_BYTES-header.length;
            for (var member : manifest.projects()) {
                var entry=checkedEntry(zip,"projects/" + (++index) + ".zip",remaining);
                remaining -= Math.toIntExact(entry.getSize());
                var spool=files.create();
                if (Files.copy(zip,spool,StandardCopyOption.REPLACE_EXISTING)!=entry.getSize()) throw new IOException("历史子包长度不符");
                var decoded = TransferArchivedRuleVersions.expand(new TransferBundleCodec().decodeDeferred(spool));
                if (!member.sha256().equals(decoded.packageDigest())) throw new IOException("历史子包摘要不符");
                inventory.capture(member.code(),decoded.bundle());
            }
            if (zip.getNextEntry()!=null) throw new IOException("历史项目合集包含未登记的子包");
        }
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
