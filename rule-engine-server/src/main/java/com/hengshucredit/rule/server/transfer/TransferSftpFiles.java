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
    @jakarta.annotation.Resource @org.springframework.context.annotation.Lazy
    private com.hengshucredit.rule.server.service.ResourceVersionService versions;
    private final ConsoleProjectAccess projects;
    private final ConsoleResourceAccess access;
    private final UploadSecurity scanner;

    /**
     * 装配 SFTP 文件读取、目标写入、项目权限和安全扫描能力。
     *
     * @param internal 内置项目文件读取服务
     * @param storage 目标内置 SFTP 存储
     * @param external 外部数据源连接池
     * @param projects 项目授权服务
     * @param access 资源导出授权服务
     * @param scanner 目标上传安全扫描器
     */
    TransferSftpFiles(EngineSftpFiles internal, DefaultSftpClient storage, SftpConnectPools external,
                      ConsoleProjectAccess projects, ConsoleResourceAccess access, UploadSecurity scanner) {
        this.internal = internal;
        this.storage = storage;
        this.external = external;
        this.projects = projects;
        this.access = access;
        this.scanner = scanner;
    }

    /**
     * 单个 SFTP 附件的内容身份，可用于完整或增量导出。
     *
     * @param sha256 文件 SHA-256 摘要
     * @param size 原件字节数
     * @param included 本包是否实际附带文件正文
     */
    record Descriptor(String sha256, int size, boolean included) {
        /**
         * 校验随包文件的 SHA-256 格式和单文件字节上限。
         *
         * @param sha256 文件内容摘要
         * @param size 原始文件字节数
         * @param included 本包是否携带正文，增量复用时为 false
         */
        Descriptor {
            if (sha256 == null || !sha256.matches("[0-9a-f]{64}") || size < 1 || size > MAX_FILE)
                throw new IllegalArgumentException("SFTP 文件摘要或长度无效");
        }
        /**
         * 生成按内容去重的归档组件位置。
         *
         * @return SFTP 文件在包内的路径
         */
        String entry() { return "sftp-files/" + sha256 + ".bin"; }
        /**
         * 生成目标内置 SFTP 使用的相对位置。
         *
         * @return 以摘要命名的 transfer 子路径
         */
        String relative() { return "transfer/" + sha256 + ".bin"; }
    }

    /**
     * 已经过归档核验的 SFTP 附件，增量包允许仅携带目标应已具备的基准文件描述。
     *
     * @param file 文件身份、长度及包含标记
     * @param content 归档内文件组件，复用基准时为空
     */
    record Attachment(Descriptor file, Component content) {}
    /**
     * 采集 SFTP 文件后的导出内容和授权范围，下载时根据所记录的项目和数据源复核访问权。
     *
     * @param bundle 已改写固定文件路径的资源清单
     * @param descriptors 各变量对应的文件描述
     * @param bodies 按摘要去重的文件字节
     * @param projects 内置文件涉及的项目主键集合
     * @param datasources 外部 SFTP 数据源主键集合
     */
    record Packed(TransferBundle bundle, Map<String, Descriptor> descriptors, Map<String, byte[]> bodies,
                  Set<Long> projects, Set<Long> datasources) {
        /**
         * 汇总原始文件引用数和实际打包数，并记录下载环节需要复核的授权对象。
         *
         * @return 包含摘要、引用、项目及数据源主键的摘要信息
         */
        Map<String, Object> summary() {
            var digests = new LinkedHashSet<String>();
            descriptors.values().forEach(file -> digests.add(file.sha256()));
            return Map.of("digests", digests, "references", descriptors.size(), "included", bodies.size(),
                    "projects", projects, "datasources", datasources);
        }
    }

    /**
     * 一条固定路径 SFTP 文件的原始读取位置，供导出时合并相同的读取请求。
     *
     * @param internal 是否通过项目内置 SFTP 读取
     * @param owner 内置时为项目主键，外部时为数据源主键
     * @param path 来源文件的固定路径
     */
    private record Source(boolean internal, long owner, String path, Long snapshotId) {}

    /**
     * 仅为固定路径变量读取已授权文件，按内容摘要去重并跳过增量基准中已有的正文。
     *
     * @param bundle 迁移资源清单、起点与警告
     * @param baseline 接收端已具备的文件摘要集合
     * @param progress 接收阶段进度和说明的回调
     * @return 改写为目标内置路径的资源清单、文件描述和需要传输的内容
     */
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
            Long anchor = engine ? null : com.hengshucredit.rule.server.governance.SourceVersions.anchor(config,"SFTP",owner);
            Long project = resource.configuration().get("projectId")==null ? null : Long.valueOf(resource.configuration().get("projectId").toString());
            var source = new Source(engine, owner, path,anchor);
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
                byte[] bytes = read(source, resource.key(), config, project);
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
            if (config.get("sourceVersions") instanceof List<?> entries) {
                var others = entries.stream().filter(entry -> !(entry instanceof Map<?,?> row && "SFTP".equals(row.get("refType")))).toList();
                if (others.isEmpty()) config.remove("sourceVersions"); else config.put("sourceVersions",others);
            }
            config.remove("sftpDatasourceId");
            config.remove("fileAddress");
            config.remove("uploadRemotePath");
            config.put("engineSftp", true);
            config.put("remotePath", file.relative());
            var data = new LinkedHashMap<>(resource.configuration());
            data.put("sourceConfig", CanonicalJson.write(config));
            var links = resource.references().stream().filter(link -> !link.path().endsWith("/sftpDatasourceId")).toList();
            rows.add(new TransferBundle.Resource(resource.key(), data, links, resource.requiredEnvironmentFields(),
                    resource.versionReferences().stream().filter(ref -> !("SFTP".equals(ref.get("refType"))
                            && String.valueOf(ref.get("path")).contains("/sourceVersions/"))).toList(),
                    resource.pageSettings(), resource.fixedBusinessVersion(), resource.latestResourceKey()));
        }
        return new Packed(new TransferBundle(bundle.roots(), rows, warnings), descriptors, bodies, owners, datasources);
    }

    /**
     * 下载导出包前重新核实涉及项目及外部数据源的访问权限。
     *
     * @param summary 导出时保存的授权对象清单
     */
    void recheck(Map<?, ?> summary) {
        if (!(summary.get("projects") instanceof List<?> owners) || !(summary.get("datasources") instanceof List<?> datasources))
            throw new IllegalArgumentException("缺少 SFTP 下载授权清单");
        for (var owner : owners) projects.requirePermission("builtin-sftp:download", TransferVersionReferences.positive(owner));
        for (var source : datasources) access.requireExport("SFTP", TransferVersionReferences.positive(source));
    }

    /**
     * 按来源选择内置或外部读取方式，检查字节数并拒绝含私钥标记的文件。
     *
     * @param source 来源类型、归属主键和文件路径
     * @param key 包含资源类型与源主键的迁移键
     * @return 通过检查的文件原始字节
     */
    private byte[] read(Source source, String key, Map<String,Object> config, Long project) {
        try {
            byte[] bytes;
            if (source.internal()) bytes = internal.readProject(source.owner(),source.path());
            else if (source.snapshotId()==null) bytes = external.readFile(source.owner(),source.path());
            else {
                var selected = versions.selectedSource(config,"SFTP",source.owner(),project,null,
                        com.hengshucredit.rule.model.entity.RuleSftpDatasource.class);
                var current = external.datasource(source.owner());
                if (selected==null || !Objects.equals(selected.getScope(),current.getScope())
                        || !Objects.equals(selected.getProjectId(),current.getProjectId()))
                    throw new IllegalArgumentException("指定 SFTP 版本归属变化：" + key);
                var pool = external.isolated(selected);
                try { bytes = pool.readFile(source.owner(),source.path()); }
                finally { pool.destroy(); }
            }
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

    /**
     * 逐段校验关联路径，阻止超长路径、凭据目录及密钥文件进入迁移包。
     *
     * @param path 源端固定文件路径
     */
    private static void checkPath(String path) {
        if (path.length() > 1024) throw new IllegalArgumentException("SFTP 关联文件路径过长");
        for (String part : (path.startsWith("/") ? path.substring(1) : path).split("/", -1)) {
            UploadSecurity.filename(part);
            if (part.contains(":") || part.toLowerCase(Locale.ROOT).matches(
                    "\\.ssh|\\.env(\\..*)?|id_(rsa|ecdsa|ed25519).*|known_hosts|authorized_keys|.*\\.(pem|p12|pfx|key|jks|ppk)"))
                throw new IllegalArgumentException("不允许打包凭据或密钥路径");
        }
    }

    /**
     * 在资源清单中识别需要处理文件的变量。
     *
     * @param row 清单中的单个资源
     * @return 资源是 SFTP 来源变量时为 true
     */
    static boolean isSftp(TransferBundle.Resource row) {
        return row.key().startsWith("VARIABLE:") && "SFTP".equals(row.configuration().get("varSource"));
    }

    /**
     * 兼容 JSON 文本和映射形式的 SFTP 配置。
     *
     * @param data 变量声明
     * @return 可独立改写的取值配置
     */
    static Map<String, Object> sourceConfig(Map<String, Object> data) {
        Object raw = data.get("sourceConfig");
        if (raw instanceof String text) return CanonicalJson.readMap(text);
        if (raw instanceof Map<?, ?>) return CanonicalJson.readMap(CanonicalJson.write(raw));
        throw new IllegalArgumentException("SFTP 变量缺少来源配置");
    }

    /**
     * 为文件相对路径增加实际申请人账户目录，隔离不同来源账号。
     *
     * @param file 包内文件描述
     * @return 项目目录内的账户专属文件路径
     */
    private String relative(Descriptor file) { return "u" + projects.importApplicantId() + "/" + file.relative(); }

    /**
     * 为选中的附件变量补入申请人目录，保留未关联文件的原配置。
     *
     * @param selected 本次选择的资源列表
     * @param files 按资源键索引的 SFTP 附件
     * @return 改写远端路径后的资源列表
     */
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

    /**
     * 核实项目有效性和内置文件读写权限，用项目和申请人身份计算实际落点。
     *
     * @param owner 目标项目主键
     * @param file 包含文件摘要的描述
     * @return 本安装内的项目文件绝对路径
     */
    private String destination(Long owner, Descriptor file) {
        if (owner == null || owner <= 0) throw new IllegalArgumentException("SFTP 文件快照需要项目级目标");
        projects.requireProject(owner);
        projects.requirePermission("builtin-sftp:download", owner);
        projects.requirePermission("builtin-sftp:upload", owner);
        return "/projects/" + owner + "/" + relative(file);
    }

    /**
     * 检查目标同名文件是否可以安全复用，内容不一致时阻断覆盖。
     *
     * @param path 目标 SFTP 路径
     * @param file 预期的文件描述
     * @return 目标存在且长度和摘要均一致时为 true
     */
    private boolean verified(String path, Descriptor file) {
        if (!storage.contains(path)) return false;
        byte[] existing = storage.read(path, MAX_FILE);
        if (existing.length != file.size() || !file.sha256().equals(Sha256Digests.bytes(existing)))
            throw new IllegalArgumentException("目标 SFTP 同路径文件摘要不符，已阻止覆盖");
        return true;
    }

    /**
     * 预检文件落点、增量基准可用性和扫描服务配置。
     *
     * @param owner 目标项目主键，准备新建时为空
     * @param file 随包文件描述
     * @return 复用或审批后扫描写入的提示
     */
    String check(Long owner, Descriptor file) {
        if (owner == null) {
            projects.requireNewProjectPermission("builtin-sftp:upload");
            projects.requireNewProjectPermission("builtin-sftp:download");
        } else if (verified(destination(owner, file), file)) return "目标已有相同文件，复用";
        if (!file.included()) throw new IllegalArgumentException("目标缺少增量基线文件，请导出完整 SFTP 文件包");
        if (!scanner.configured()) throw new IllegalArgumentException("目标 SFTP 文件扫描服务未配置");
        return "审批后扫描并写入目标项目内置 SFTP";
    }

    /**
     * 对目标尚无的文件重新核验原件并执行安全扫描，仅通过后发布到目标项目目录。
     *
     * @param owner 目标项目主键
     * @param attachment 文件描述及可选正文
     * @param restored 记录本轮已恢复路径的集合
     */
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
