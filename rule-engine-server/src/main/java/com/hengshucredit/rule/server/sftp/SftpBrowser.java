package com.hengshucredit.rule.server.sftp;

import com.hengshucredit.rule.server.mapper.ConsoleUserProjectMapper;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import com.hengshucredit.rule.server.service.SftpConnectPools;
import com.hengshucredit.rule.server.service.SftpFileCache;
import com.hengshucredit.rule.server.upload.UploadSecurity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/** 网页客户端和业务选择器共用同一权限边界，不接受客户端指定的账户、主机或绝对根目录。 */
@Service
@RequiredArgsConstructor
public class SftpBrowser {
    private static final int MAX_BYTES = 64 << 20;
    private final ConsoleProjectAccess access;
    private final ConsoleResourceAccess resources;
    private final ConsoleUserProjectMapper projects;
    private final EngineSftpAccounts accounts;
    private final EngineSftpProtection protection;
    private final DefaultSftpClient builtin;
    private final SftpConnectPools pools;
    private final SftpFileCache cache;
    private final UploadSecurity scanner;

    /** 对浏览器和 AI 目录桥接暴露的安全文件元数据，不携带远端绝对路径。 */
    public record Entry(String name, boolean directory, long size, long modified) {
        public Entry(String name, boolean directory, long size) { this(name, directory, size, 0); }
    }
    public record Listing(List<Entry> entries, String prefix, boolean writable, boolean deletable, int maxBytes) {}
    record Rights(String prefix, boolean writable, boolean deletable, int maxBytes) {}

    public Listing list(String source, Long project, String path) {
        return run(source, project, "list", (directory, rights) -> listing(directory, rights, path));
    }

    Listing listPersonalAi() {
        return personalAi("list", (directory, rights) -> listing(directory, rights, ""));
    }

    private static Listing listing(SftpDirectory directory, Rights rights, String path) throws Exception {
        return new Listing(directory.list(path).stream()
                .map(entry -> new Entry(entry.name(), entry.directory(), entry.size(), entry.modified())).toList(),
                rights.prefix(), rights.writable(), rights.deletable(), rights.maxBytes());
    }

    public byte[] read(String source, Long project, String path, boolean preview) {
        return readLimited(source, project, path, preview ? 10 << 20 : MAX_BYTES);
    }

    /** 业务引用的剩余额度和数据源单文件上限同时生效，在打开文件前检查。 */
    public byte[] readLimited(String source, Long project, String path, int limit) {
        return run(source, project, "read", (directory, rights) ->
                directory.read(path, Math.min(limit, rights.maxBytes())));
    }

    /** 使用同一权限、连接和限流入口，把 AI 写操作固定在当前账户个人目录下。 */
    <T> T personalAi(String action, Operation<T> operation) {
        return run("ENGINE", null, action, operation, true);
    }

    public void upload(String source, Long project, String path, MultipartFile file) {
        String name = UploadSecurity.filename(file.getOriginalFilename());
        String relative = SftpDirectory.path(path.isEmpty() ? name : path + "/" + name);
        run(source, project, "upload", (directory, rights) -> {
            byte[] content = UploadSecurity.read(file, rights.maxBytes());
            var result = scanner.scan(content);
            if (!"CLEAN".equals(result.status())) throw new IllegalArgumentException("文件未通过安全扫描：" + result.message());
            directory.upload(relative, content);
            return null;
        });
    }

    public void change(String source, Long project, String action, String path, String destination) {
        if (!List.of("move", "mkdir", "delete").contains(action)) throw new IllegalArgumentException("未知文件操作");
        run(source, project, action, (directory, rights) -> {
            directory.change(action, path, destination);
            return null;
        });
    }

    @FunctionalInterface
    interface Operation<T> {
        T apply(SftpDirectory directory, Rights rights) throws Exception;
    }

    private <T> T run(String source, Long project, String action, Operation<T> operation) {
        return run(source, project, action, operation, false);
    }

    private <T> T run(String source, Long project, String action, Operation<T> operation, boolean personalAi) {
        var scope = access.current();
        if (scope == null || scope.userId() == null || scope.userId() <= 0)
            throw new ConsoleAccessDeniedException("需要已登录的控制台账户");
        boolean write = !"list".equals(action) && !"read".equals(action);
        if (!protection.allowFileRequest("USER:" + scope.userId()))
            throw new IllegalArgumentException("操作过于频繁，请稍后重试");
        try {
            if ("ENGINE".equals(source)) {
                access.requirePermission("builtin-sftp:download", project);
                if (project != null) {
                    if (project <= 0) throw new IllegalArgumentException("无效的项目 ID");
                    access.requireProject(project);
                    if (projects.browseOption(project) == null) throw new ConsoleAccessDeniedException("项目不可用");
                }
                if (!accounts.permitsPersonalFiles(scope.userId(), false))
                    throw new ConsoleAccessDeniedException("个人 SFTP 账户未开通或已暂停，请联系管理员");
                boolean writable = scope.can("builtin-sftp:upload", project) && accounts.permitsPersonalFiles(scope.userId(), true);
                if (write && !writable) throw new ConsoleAccessDeniedException("当前 SFTP 目录只读");
                String owner = "u" + scope.userId();
                String root = (project == null ? "/private/" : "/projects/" + project + "/") + owner;
                try (var channel = builtin.channel()) {
                    T result = operation.apply(new SftpDirectory.Builtin(channel, personalAi ? DefaultSftpClient.aiDirectory(scope.userId()) : root, write),
                            new Rights(project == null ? "" : owner + "/", writable, writable, MAX_BYTES));
                    if (write && project != null) cache.invalidateDatasource(-project);
                    return result;
                }
            }
            if (project != null || source == null || !source.matches("[1-9][0-9]{0,18}"))
                throw new IllegalArgumentException("请选择已启用的 SFTP 数据源");
            Long id;
            try { id = Long.valueOf(source); }
            catch (NumberFormatException invalid) { throw new IllegalArgumentException("SFTP 数据源 ID 无效"); }
            resources.requirePermission("SFTP", id, "sftp:download");
            var config = pools.datasource(id);
            Long owner = "GLOBAL".equals(config.getScope()) ? null : config.getProjectId();
            access.requireScope(config.getScope(), owner);
            access.requirePermission("sftp:view", owner);
            access.requirePermission("sftp:download", owner);
            boolean writable = scope.can("sftp:upload", owner) && scope.can("sftp-file:edit", owner);
            boolean deletable = writable && scope.can("sftp-file:delete", owner);
            if (write && (!writable || ("delete".equals(action) && !deletable)))
                throw new ConsoleAccessDeniedException("当前账户无此文件操作权限");
            var rights = new Rights("", writable, deletable, Math.min(MAX_BYTES, config.getMaxFileSizeBytes()));
            T result = pools.withChannel(config, channel ->
                    operation.apply(new SftpDirectory.External(channel, config.getBasePath()), rights));
            if (write) cache.invalidateDatasource(id);
            return result;
        } catch (ConsoleAccessDeniedException | IllegalArgumentException expected) {
            throw expected;
        } catch (Exception error) {
            throw new IllegalArgumentException("delete".equals(action)
                    ? "删除失败，请确认目录为空且具有写入权限" : "SFTP 操作失败，请检查连接、路径和远端权限", error);
        }
    }
}
