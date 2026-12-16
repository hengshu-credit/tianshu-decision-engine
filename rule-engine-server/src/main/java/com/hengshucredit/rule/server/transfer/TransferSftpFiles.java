package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.DecisionArtifactPackage.Component;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import com.hengshucredit.rule.server.service.SftpConnectPools;
import com.hengshucredit.rule.server.sftp.DefaultSftpClient;
import com.hengshucredit.rule.server.sftp.EngineSftpFiles;
import com.hengshucredit.rule.server.upload.UploadSecurity;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.util.*;

/** 固定读取路径的可选快照。只向本安装的项目目录写入，以摘要命名，包内路径永不作为写入地址。 */
@Service
final class TransferSftpFiles {
    static final int MAX_FILE = 10 << 20; // 与 EngineSftpFiles.readProject 的读取预算一致
    private final EngineSftpFiles internal;
    private final DefaultSftpClient storage;
    private final SftpConnectPools external;
    private final ConsoleProjectAccess projects;
    private final ConsoleResourceAccess access;
    private final UploadSecurity scanner;

    TransferSftpFiles(EngineSftpFiles internal, DefaultSftpClient storage, SftpConnectPools external,
                      ConsoleProjectAccess projects, ConsoleResourceAccess access, UploadSecurity scanner) {
        this.internal = internal;
        this.storage = storage;
        this.external = external;
        this.projects = projects;
        this.access = access;
        this.scanner = scanner;
    }

    record Descriptor(String sha256, int size, boolean included) {
        Descriptor {
            if (sha256 == null || !sha256.matches("[0-9a-f]{64}") || size < 1 || size > MAX_FILE)
                throw new IllegalArgumentException("SFTP 文件摘要或长度无效");
        }
        String entry() { return "sftp-files/" + sha256 + ".bin"; }
        String relative() { return "transfer/" + sha256 + ".bin"; }
    }

    record Attachment(Descriptor file, Component content) {}
    record Packed(TransferBundle bundle, Map<String, Descriptor> descriptors, Map<String, byte[]> bodies,
                  Set<Long> projects, Set<Long> datasources) {
        Map<String, Object> summary() {
            var digests = new LinkedHashSet<String>();
            descriptors.values().forEach(file -> digests.add(file.sha256()));
            return Map.of("digests", digests, "references", descriptors.size(), "included", bodies.size(),
                    "projects", projects, "datasources", datasources);
        }
    }

    private record Source(boolean internal, long owner, String path) {}

    Packed capture(TransferBundle bundle, Set<String> baseline, TransferProgress progress) {
        var rows = new ArrayList<TransferBundle.Resource>();
        var warnings = new ArrayList<>(bundle.warnings());
        var descriptors = new LinkedHashMap<String, Descriptor>();
        var bodies = new LinkedHashMap<String, byte[]>();
        var sources = new HashMap<Source, Descriptor>();
        var owners = new LinkedHashSet<Long>();
        var datasources = new LinkedHashSet<Long>();
        long total = 0;
        for (var resource : bundle.resources()) {
            if (!isSftp(resource)) {
                rows.add(resource);
                continue;
            }
            var config = sourceConfig(resource.configuration());
            String path = config.get("remotePath") instanceof String text ? text.trim() : "";
            boolean engine = Boolean.TRUE.equals(config.get("engineSftp"));
            if (path.isEmpty() || path.contains("$") || path.startsWith("@inbox/") || path.startsWith("/@inbox/")
                    || path.matches(".*[?*\\[\\]{}\\\\].*") || !Objects.toString(config.get("fileAddress"), "").isBlank()) {
                warnings.add(resource.key() + " 为动态路径、鉴权收件路径或上传型变量，仅迁移配置");
                rows.add(resource);
                continue;
            }
            checkPath(path);
            long owner = TransferVersionReferences.positive(engine ? resource.configuration().get("projectId") : config.get("sftpDatasourceId"));
            var source = new Source(engine, owner, path);
            Descriptor file = sources.get(source);
            if (file == null) {
                progress.report(91, "读取 SFTP 关联文件 · " + resource.key());
                if (engine) {
                    projects.requirePermission("builtin-sftp:download", owner);
                    owners.add(owner);
                } else {
                    access.requireExport("SFTP", owner);
                    datasources.add(owner);
                }
                byte[] bytes = read(source, resource.key());
                String digest = Sha256Digests.bytes(bytes);
                file = new Descriptor(digest, bytes.length, !baseline.contains(digest));
                sources.put(source, file);
                if (file.included() && !bodies.containsKey(digest)) {
                    total += file.size();
                    if (total > TransferTaskStore.MAX_SIZE) throw new IllegalArgumentException("SFTP 文件合计超过迁移包上限，请分批导出");
                    bodies.put(digest, bytes);
                }
            }
            descriptors.put(resource.key(), file);
            config.remove("sftpDatasourceId");
            config.remove("fileAddress");
            config.remove("uploadRemotePath");
            config.put("engineSftp", true);
            config.put("remotePath", file.relative());
            var data = new LinkedHashMap<>(resource.configuration());
            data.put("sourceConfig", CanonicalJson.write(config));
            var links = resource.references().stream().filter(link -> !link.path().endsWith("/sftpDatasourceId")).toList();
            rows.add(new TransferBundle.Resource(resource.key(), data, links, resource.requiredEnvironmentFields(),
                    resource.versionReferences(), resource.pageSettings(), resource.fixedBusinessVersion(), resource.latestResourceKey()));
        }
        return new Packed(new TransferBundle(bundle.roots(), rows, warnings), descriptors, bodies, owners, datasources);
    }

    void recheck(Map<?, ?> summary) {
        if (!(summary.get("projects") instanceof List<?> owners) || !(summary.get("datasources") instanceof List<?> datasources))
            throw new IllegalArgumentException("缺少 SFTP 下载授权清单");
        for (var owner : owners) projects.requirePermission("builtin-sftp:download", TransferVersionReferences.positive(owner));
        for (var source : datasources) access.requireExport("SFTP", TransferVersionReferences.positive(source));
    }

    private byte[] read(Source source, String key) {
        try {
            byte[] bytes = source.internal() ? internal.readProject(source.owner(), source.path())
                    : external.readFile(source.owner(), source.path());
            if (bytes.length == 0 || bytes.length > MAX_FILE) throw new IllegalArgumentException("关联文件为空或超过内置 SFTP 的 10 MiB 读取上限");
            String prefix = new String(bytes, 0, Math.min(bytes.length, 4096), java.nio.charset.StandardCharsets.ISO_8859_1);
            if (prefix.contains("PRIVATE KEY-----") || prefix.contains("BEGIN OPENSSH PRIVATE KEY"))
                throw new IllegalArgumentException("禁止迁移私钥文件");
            return bytes;
        } catch (IllegalArgumentException | com.hengshucredit.rule.server.security.ConsoleAccessDeniedException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalArgumentException(key + " 关联文件读取失败，请核对源 SFTP、路径和访问权限");
        }
    }

    private static void checkPath(String path) {
        if (path.length() > 1024) throw new IllegalArgumentException("SFTP 关联文件路径过长");
        for (String part : (path.startsWith("/") ? path.substring(1) : path).split("/", -1)) {
            UploadSecurity.filename(part);
            if (part.contains(":") || part.toLowerCase(Locale.ROOT).matches(
                    "\\.ssh|\\.env(\\..*)?|id_(rsa|ecdsa|ed25519).*|known_hosts|authorized_keys|.*\\.(pem|p12|pfx|key|jks|ppk)"))
                throw new IllegalArgumentException("不允许打包凭据或密钥路径");
        }
    }

    static boolean isSftp(TransferBundle.Resource row) {
        return row.key().startsWith("VARIABLE:") && "SFTP".equals(row.configuration().get("varSource"));
    }

    static Map<String, Object> sourceConfig(Map<String, Object> data) {
        Object raw = data.get("sourceConfig");
        if (raw instanceof String text) return CanonicalJson.readMap(text);
        if (raw instanceof Map<?, ?>) return CanonicalJson.readMap(CanonicalJson.write(raw));
        throw new IllegalArgumentException("SFTP 变量缺少来源配置");
    }

    private String relative(Descriptor file) { return "u" + projects.importApplicantId() + "/" + file.relative(); }

    List<TransferBundle.Resource> bind(List<TransferBundle.Resource> selected, Map<String, Attachment> files) {
        if (files.isEmpty()) return selected;
        return selected.stream().map(row -> {
            var attachment = files.get(row.key());
            if (attachment == null) return row;
            var data = new LinkedHashMap<>(row.configuration());
            var config = sourceConfig(data);
            config.put("remotePath", relative(attachment.file()));
            data.put("sourceConfig", CanonicalJson.write(config));
            return new TransferBundle.Resource(row.key(), data, row.references(), row.requiredEnvironmentFields(),
                    row.versionReferences(), row.pageSettings(), row.fixedBusinessVersion(), row.latestResourceKey());
        }).toList();
    }

    private String destination(Long owner, Descriptor file) {
        if (owner == null || owner <= 0) throw new IllegalArgumentException("SFTP 文件快照需要项目级目标");
        projects.requireProject(owner);
        projects.requirePermission("builtin-sftp:download", owner);
        projects.requirePermission("builtin-sftp:upload", owner);
        return "/projects/" + owner + "/" + relative(file);
    }

    private boolean verified(String path, Descriptor file) {
        if (!storage.contains(path)) return false;
        byte[] existing = storage.read(path, MAX_FILE);
        if (existing.length != file.size() || !file.sha256().equals(Sha256Digests.bytes(existing)))
            throw new IllegalArgumentException("目标 SFTP 同路径文件摘要不符，已阻止覆盖");
        return true;
    }

    String check(Long owner, Descriptor file) {
        if (owner == null) {
            projects.requireNewProjectPermission("builtin-sftp:upload");
            projects.requireNewProjectPermission("builtin-sftp:download");
        } else if (verified(destination(owner, file), file)) return "目标已有相同文件，复用";
        if (!file.included()) throw new IllegalArgumentException("目标缺少增量基线文件，请导出完整 SFTP 文件包");
        if (!scanner.configured()) throw new IllegalArgumentException("目标 SFTP 文件扫描服务未配置");
        return "审批后扫描并写入目标项目内置 SFTP";
    }

    void restore(Long owner, Attachment attachment, Set<String> restored) {
        Descriptor file = attachment.file();
        String path = destination(owner, file);
        if (restored.contains(path)) return;
        if (!verified(path, file)) {
            if (attachment.content() == null) throw new IllegalArgumentException("目标缺少 SFTP 增量基线文件");
            byte[] bytes = attachment.content().getContent();
            if (bytes.length != file.size() || !file.sha256().equals(Sha256Digests.bytes(bytes)))
                throw new IllegalArgumentException("SFTP 原件校验失败");
            if (!"CLEAN".equals(scanner.scan(bytes).status())) throw new IllegalArgumentException("SFTP 文件安全检测未通过");
            storage.publish(path, file.sha256(), new ByteArrayInputStream(bytes), bytes.length);
        }
        restored.add(path);
    }
}
