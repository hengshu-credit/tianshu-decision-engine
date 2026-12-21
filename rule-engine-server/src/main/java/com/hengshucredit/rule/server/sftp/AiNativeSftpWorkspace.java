package com.hengshucredit.rule.server.sftp;

import com.hengshucredit.rule.model.entity.RuleSftpDatasource;
import com.hengshucredit.rule.server.mapper.ConsoleUserProjectMapper;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsolePermissionService;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import com.hengshucredit.rule.server.service.RuleSftpDatasourceService;
import com.hengshucredit.rule.server.upload.UploadSecurity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 为官方 Harness 提供虚拟的 SFTP 工作区。服务端进程只创建空的目录
 * 占位符，实际列举和读取始终回到 SftpBrowser 的权限边界，不把宿主目录
 * 或 SFTP 凭据挂进 DSH 进程。
 */
@Service
@RequiredArgsConstructor
public final class AiNativeSftpWorkspace {
    private static final String PROJECT_PREFIX = "@project-";
    private static final String EXTERNAL_PREFIX = "@sftp-";
    private static final int DATASOURCE_PAGE_SIZE = 100;

    private final DefaultSftpClient client;
    private final EngineSftpAccounts accounts;
    private final ConsolePermissionService permissions;
    private final ConsoleProjectAccess projectAccess;
    private final ConsoleUserProjectMapper projects;
    private final ConsoleResourceAccess resources;
    private final RuleSftpDatasourceService datasources;
    private final SftpBrowser browser;
    private final UploadSecurity scanner;

    public record FileEntry(String name, boolean directory, long size) {}
    /** entries 供官方目录选择器使用，files 供 AI 读取工具使用。 */
    public record Listing(List<String> entries, List<FileEntry> files) {}
    public record FileContent(String name, long size, String content, boolean truncated) {}

    public Listing list(long userId, String path) {
        return projectAccess.withUser(userId, () -> listAuthorized(path));
    }

    public FileContent read(long userId, String path) {
        return projectAccess.withUser(userId, () -> {
            Location location = locate(path);
            if (location.relative().isEmpty()) throw new IllegalArgumentException("请选择 SFTP 文件");
            byte[] bytes = browser.readLimited(location.source(), location.project(), location.relative(), 10 << 20);
            var scan = scanner.scan(bytes);
            if (!"CLEAN".equals(scan.status())) throw new IllegalArgumentException("文件未通过安全扫描");
            String name = location.relative().substring(location.relative().lastIndexOf('/') + 1);
            String text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            boolean truncated = text.length() > 120000;
            return new FileContent(name, bytes.length, truncated ? text.substring(0, 120000) : text, truncated);
        });
    }

    public String create(long userId, String path, String name) {
        return projectAccess.withUser(userId, () -> {
            Location location = locate(path);
            if (!location.personal()) throw new ConsoleAccessDeniedException("AI 只能在个人 /ai 目录创建文件夹");
            authorizePersonal(userId, true);
            String folder = DefaultSftpClient.aiFilename(name);
            if (folder.contains("/") || folder.contains("\\") || folder.startsWith("@"))
                throw new IllegalArgumentException("项目文件夹名称无效");
            String personalRelative = location.relative().equals("ai") ? ""
                    : location.relative().startsWith("ai/") ? location.relative().substring(3)
                    : location.relative();
            String target = personalRelative.isEmpty() ? folder : personalRelative + "/" + folder;
            try (var channel = client.channel()) {
                var directory = new SftpDirectory.Builtin(channel, DefaultSftpClient.aiDirectory(userId), true);
                directory.change("mkdir", target, null);
                return target;
            } catch (ConsoleAccessDeniedException | IllegalArgumentException expected) {
                throw expected;
            } catch (Exception failure) {
                throw new IllegalArgumentException("无法在个人 SFTP /ai 目录下新建项目文件夹", failure);
            }
        });
    }

    private Listing listAuthorized(String path) {
        Location location = locate(path);
        if (location.root()) return root();
        SftpBrowser.Listing listing = browser.list(location.source(), location.project(), location.relative());
        List<String> directories = listing.entries().stream().filter(SftpBrowser.Entry::directory)
                .map(SftpBrowser.Entry::name).sorted(String.CASE_INSENSITIVE_ORDER).toList();
        List<FileEntry> files = listing.entries().stream().filter(entry -> !entry.directory())
                .map(entry -> new FileEntry(entry.name(), false, entry.size()))
                .sorted(Comparator.comparing(FileEntry::name, String.CASE_INSENSITIVE_ORDER)).toList();
        return new Listing(directories, files);
    }

    private Listing root() {
        List<String> directories = new ArrayList<>();
        List<FileEntry> files = new ArrayList<>();
        try {
            SftpBrowser.Listing personal = browser.list("ENGINE", null, "");
            personal.entries().forEach(entry -> {
                if (entry.directory()) directories.add(entry.name());
                else files.add(new FileEntry(entry.name(), false, entry.size()));
            });
        } catch (ConsoleAccessDeniedException | IllegalArgumentException ignored) {
            // 没有个人 SFTP 时仍可显示账户获准的项目或外部数据源。
        }
        directories.addAll(projectMarkers());
        directories.addAll(externalMarkers());
        return new Listing(directories.stream().distinct().sorted(String.CASE_INSENSITIVE_ORDER).toList(),
                files.stream().sorted(Comparator.comparing(FileEntry::name, String.CASE_INSENSITIVE_ORDER)).toList());
    }

    private List<String> projectMarkers() {
        var scope = projectAccess.current();
        if (scope == null || !scope.can("builtin-sftp:download")) return List.of();
        List<String> rows = new ArrayList<>();
        for (var project : projects.grantOptions()) {
            if (project.id() == null || !scope.allowsProject(project.id())
                    || !scope.can("builtin-sftp:download", project.id())) continue;
            try {
                browser.list("ENGINE", project.id(), "");
                rows.add(PROJECT_PREFIX + project.id());
            } catch (ConsoleAccessDeniedException | IllegalArgumentException ignored) {
                // 资源或目录不可读时不泄露项目文件夹存在性。
            }
        }
        return rows;
    }

    private List<String> externalMarkers() {
        var scope = projectAccess.current();
        if (scope == null || !scope.can("sftp:view") || !scope.can("sftp:download")) return List.of();
        Set<String> rows = new LinkedHashSet<>();
        for (int page = 1; page <= 20; page++) {
            var result = datasources.pageList(page, DATASOURCE_PAGE_SIZE, null, null,
                    null, null, null, null, 1);
            for (RuleSftpDatasource datasource : result.getRecords()) {
                if (datasource.getId() == null) continue;
                try {
                    resources.requirePermission("SFTP", datasource.getId(), "sftp:download");
                    rows.add(EXTERNAL_PREFIX + datasource.getId());
                } catch (ConsoleAccessDeniedException | IllegalArgumentException ignored) {
                    // 数据源不在当前账户的可读资源范围内。
                }
            }
            if (result.getRecords().isEmpty() || page * DATASOURCE_PAGE_SIZE >= result.getTotal()) break;
        }
        return List.copyOf(rows);
    }

    private Location locate(String value) {
        String path = relative(value);
        if (path.isEmpty()) return new Location("ENGINE", null, "", true, true);
        String[] parts = path.split("/", 2);
        String first = parts[0];
        String remainder = parts.length == 1 ? "" : parts[1];
        if (first.startsWith(PROJECT_PREFIX)) {
            long project = parseMarker(first, PROJECT_PREFIX);
            return new Location("ENGINE", project, remainder, false, false);
        }
        if (first.startsWith(EXTERNAL_PREFIX)) {
            long datasource = parseMarker(first, EXTERNAL_PREFIX);
            return new Location(String.valueOf(datasource), null, remainder, false, false);
        }
        return new Location("ENGINE", null, path, false, true);
    }

    private static long parseMarker(String value, String prefix) {
        try {
            long id = Long.parseLong(value.substring(prefix.length()));
            if (id <= 0) throw new NumberFormatException();
            return id;
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("SFTP 工作区来源无效");
        }
    }

    private void authorizePersonal(long userId, boolean write) {
        if (userId <= 0) throw new ConsoleAccessDeniedException("无效的控制台账户");
        var scope = permissions.scope(userId);
        if (scope.userId() == null || scope.userId() != userId
                || !scope.can("builtin-sftp:download", null)
                || !accounts.permitsPersonalFiles(userId, write))
            throw new ConsoleAccessDeniedException("当前账户无权访问个人 SFTP /ai 目录");
        if (write && !scope.can("builtin-sftp:upload", null))
            throw new ConsoleAccessDeniedException("当前账户无权修改个人 SFTP /ai 目录");
    }

    private record Location(String source, Long project, String relative, boolean root, boolean personal) {}

    private static String relative(String value) {
        if (value == null || value.isBlank()) return "";
        if (value.startsWith("/") || value.contains("\\") || value.length() > 1024)
            throw new IllegalArgumentException("SFTP 工作区路径无效");
        String[] parts = value.split("/", -1);
        if (parts.length == 0 || parts.length > 64) throw new IllegalArgumentException("SFTP 工作区路径无效");
        for (String part : parts) {
            if (part.isBlank() || ".".equals(part) || "..".equals(part))
                throw new IllegalArgumentException("SFTP 工作区路径无效");
            if (part.startsWith(PROJECT_PREFIX) || part.startsWith(EXTERNAL_PREFIX)) continue;
            DefaultSftpClient.aiFilename(part);
        }
        return String.join("/", parts);
    }
}
