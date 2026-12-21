package com.hengshucredit.rule.server.sftp;

import com.hengshucredit.rule.model.entity.RuleSftpDatasource;
import com.hengshucredit.rule.server.mapper.ConsoleUserProjectMapper;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.ai.AiController;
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

    private final ConsoleProjectAccess projectAccess;
    private final ConsoleUserProjectMapper projects;
    private final ConsoleResourceAccess resources;
    private final RuleSftpDatasourceService datasources;
    private final SftpBrowser browser;
    private final UploadSecurity scanner;

    public record FileEntry(String name, boolean directory, long size, long modified) {}
    /** entries 供官方目录选择器使用，files 供 AI 读取工具使用。 */
    public record Listing(List<String> entries, List<FileEntry> files) {}
    public record FileContent(String name, long size, String content, boolean truncated) {}

    public record BinaryContent(byte[] bytes) {}

    private <T> T authorized(long userId, java.util.function.Supplier<T> action) {
        return projectAccess.withUser(userId, () -> {
            var scope = projectAccess.current();
            if (scope == null || !Long.valueOf(userId).equals(scope.userId()) || !scope.globalCan(AiController.USE))
                throw new ConsoleAccessDeniedException("当前账户未获 AI 助手权限");
            return action.get();
        });
    }

    public Listing list(long userId, String path) {
        return authorized(userId, () -> listAuthorized(path));
    }

    private void checkContent(byte[] bytes) {
        if (bytes == null || bytes.length > (10 << 20)) throw new IllegalArgumentException("文件超过 10 MiB 上限");
        if (!"CLEAN".equals(scanner.scan(bytes).status())) throw new IllegalArgumentException("文件未通过安全扫描");
    }

    public BinaryContent bytes(long userId, String path) {
        return authorized(userId, () -> {
            Location location = locate(path);
            if (location.relative().isEmpty()) throw new IllegalArgumentException("请选择 SFTP 文件");
            byte[] bytes = browser.readLimited(location.source(), location.project(), location.relative(), 10 << 20);
            checkContent(bytes);
            return new BinaryContent(bytes);
        });
    }

    public FileContent read(long userId, String path) {
        byte[] data = bytes(userId, path).bytes();
        String name = path.substring(path.lastIndexOf('/') + 1);
        try {
            String text = java.nio.charset.StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(data)).toString();
            boolean truncated = text.length() > 120000;
            return new FileContent(name, data.length, truncated ? text.substring(0, 120000) : text, truncated);
        } catch (java.nio.charset.CharacterCodingException invalid) {
            throw new IllegalArgumentException("请选择 UTF-8 文本文件");
        }
    }

    private String writable(String path) {
        Location location = locate(path);
        if (!location.personal() || !location.relative().startsWith("ai/"))
            throw new ConsoleAccessDeniedException("AI 写入仅限当前账户的个人 /ai 子项");
        return SftpDirectory.path(location.relative().substring(3));
    }

    public void write(long userId, String path, byte[] bytes, String expected) {
        authorized(userId, () -> {
            String relative = writable(path);
            return browser.personalAi("upload", (directory, rights) -> {
                checkContent(bytes);
                directory.stage(relative, bytes, expected);
                return null;
            });
        });
    }

    public void change(long userId, String action, String path, String destination, String expected) {
        authorized(userId, () -> {
            String relative = writable(path);
            String target = "move".equals(action) ? writable(destination) : null;
            if (!List.of("move", "mkdir", "delete").contains(action)) throw new IllegalArgumentException("未知文件操作");
            return browser.personalAi(action, (directory, rights) -> {
                if (!"mkdir".equals(action)) directory.verifyVersion(relative, expected);
                directory.change(action, relative, target);
                return null;
            });
        });
    }

    public String create(long userId, String path, String name) {
        String folder = DefaultSftpClient.aiFilename(name);
        String target = relative(path) + "/" + folder;
        change(userId, "mkdir", target, null, null);
        return target;
    }

    private Listing listAuthorized(String path) {
        Location location = locate(path);
        if (location.root()) return root();
        SftpBrowser.Listing listing = location.personal() && location.relative().equals("ai")
                ? browser.listPersonalAi()
                : browser.list(location.source(), location.project(), location.relative());
        List<String> directories = listing.entries().stream().filter(SftpBrowser.Entry::directory)
                .map(SftpBrowser.Entry::name).sorted(String.CASE_INSENSITIVE_ORDER).toList();
        List<FileEntry> files = listing.entries().stream().filter(entry -> !entry.directory())
                .map(entry -> new FileEntry(entry.name(), false, entry.size(), entry.modified()))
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
                else files.add(new FileEntry(entry.name(), false, entry.size(), entry.modified()));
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
        for (int page = 1; ; page++) {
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
