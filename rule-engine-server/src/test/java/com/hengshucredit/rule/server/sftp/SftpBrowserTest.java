package com.hengshucredit.rule.server.sftp;

import com.hengshucredit.rule.model.entity.RuleSftpDatasource;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.server.ai.AiController;
import com.hengshucredit.rule.server.ai.AiFiles;
import com.hengshucredit.rule.server.mapper.ConsoleUserProjectMapper;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import com.hengshucredit.rule.server.service.ExternalCallProperties;
import com.hengshucredit.rule.server.service.SftpConnectPools;
import com.hengshucredit.rule.server.service.SftpFileCache;
import com.hengshucredit.rule.server.upload.UploadSecurity;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.springframework.mock.web.MockMultipartFile;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class SftpBrowserTest {
    @Rule public TemporaryFolder root = new TemporaryFolder();
    private static final byte[] DATA = "客户文件".getBytes(StandardCharsets.UTF_8);
    private static final Set<String> PERMISSIONS = Set.of("builtin-sftp:download", "builtin-sftp:upload",
            "sftp:view", "sftp:download", "sftp:upload", "sftp-file:edit", "sftp-file:delete");
    private static class User extends ConsoleProjectAccess {
        Scope scope = new Scope(7L, Set.of(12L), PERMISSIONS);
        @Override public Scope current() { return scope; }
        @Override public <T> T withUser(long accountId, java.util.function.Supplier<T> action) {
            assertEquals(7L, accountId);
            return action.get();
        }
    }
    private final User user = new User();
    private final UploadSecurity scanner = new UploadSecurity(null) {
        @Override public Result scan(byte[] content) {
            return new Result(java.util.Arrays.equals(DATA, content) ? "CLEAN" : "PENDING", "扫描");
        }
    };

    private SftpBrowser browser(EngineSftpFixture fixture, SftpConnectPools pools) {
        var mapper = (ConsoleUserProjectMapper) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ConsoleUserProjectMapper.class}, (proxy, method, args) ->
                        Long.valueOf(12).equals(args[0]) ? new ConsoleUserProjectMapper.ProjectOption(12L, "P12", "项目十二", 1) : null);
        var resources = new ConsoleResourceAccess(user, null, fixture.db) {
            @Override public void requirePermission(String type, Long id, String code) {
                assertEquals("SFTP", type);
                assertEquals("sftp:download", code);
                if (id != 42) throw new ConsoleAccessDeniedException("不可见的数据源");
            }
        };
        var properties = new ExternalCallProperties();
        properties.setSftpCacheRedisEnabled(false);
        return new SftpBrowser(user, resources, mapper, fixture.accounts, fixture.protection, fixture.nodeA,
                pools, new SftpFileCache(properties, null), scanner);
    }

    @Test public void assistantReadsSelectedPersonalAndProjectFilesButNeverWritesOutsideAi() throws Exception {
        var chat = new ObjectMapper().readValue("""
                {"sftp":[{"source":"ENGINE","path":"资料/报告.json"},
                         {"source":"ENGINE","projectId":"12","path":"进件/项目.txt"},"旧附件.md"]}
                """, AiController.Chat.class);
        try (var fixture = new EngineSftpFixture(root.getRoot().toPath())) {
            fixture.accounts.configure(7, null, false);
            var client = browser(fixture, null);
            var base = root.getRoot().toPath().resolve("files");
            var personal = Files.createDirectories(base.resolve("private/u7/资料")).resolve("报告.json");
            var project = Files.createDirectories(base.resolve("projects/12/u7/进件")).resolve("项目.txt");
            Files.write(personal, DATA);
            Files.write(project, DATA);
            Files.write(Files.createDirectories(base.resolve("private/u7/ai")).resolve("旧附件.md"), DATA);
            var grants = Set.of("account:ai-use", "builtin-sftp:download", "builtin-sftp:upload");
            user.scope = new ConsoleProjectAccess.Scope(7L, Set.of(12L), grants);
            var ai = new AiFiles(user, fixture.accounts, fixture.nodeA, scanner, client);
            var refs = chat.sftp();
            var attachments = ai.collect(List.of(), refs);
            assertEquals(List.of("报告.json","项目.txt","旧附件.md"), attachments.stream().map(AiFiles.Attachment::name).toList());
            for (var item : attachments) assertEquals("客户文件", item.content());
            assertThrows(IllegalArgumentException.class, () -> ai.save("../资料/新建.md", "客户文件"));
            assertThrows(IllegalArgumentException.class, () -> ai.save("资料/新建.md", "客户文件"));
            assertFalse(Files.exists(personal.resolveSibling("新建.md")));
            assertThrows(IllegalArgumentException.class, () -> ai.collect(List.of(file()), refs));
            for (String path : List.of("../u8/文件.txt", "/private/u8/文件.txt", "资料/../报告.json", ".upload-temp.md")) {
                var invalid = new AiFiles.Reference("ENGINE", null, path);
                assertThrows(IllegalArgumentException.class, () -> ai.collect(List.of(), List.of(invalid)));
            }
            assertThrows(IllegalArgumentException.class, () -> client.readLimited("ENGINE", null, "资料/报告.json", DATA.length - 1));
            Files.writeString(project, "未通过扫描");
            assertThrows(IllegalArgumentException.class, () -> ai.collect(List.of(), List.of(refs.get(1))));
            Files.write(project, DATA);
            user.scope = new ConsoleProjectAccess.Scope(7L, Set.of(12L), Set.of("account:ai-use"), false, false,
                    Map.of(12L, Map.of("builtin-sftp:download", "ALLOW")));
            assertEquals("项目.txt", ai.collect(List.of(), List.of(refs.get(1))).get(0).name());
            assertThrows(ConsoleAccessDeniedException.class, () -> ai.collect(List.of(), List.of(refs.get(0))));
            assertThrows(ConsoleAccessDeniedException.class, () -> ai.save("新建.md", "客户文件"));
            user.scope = new ConsoleProjectAccess.Scope(7L, Set.of(12L), grants, false, true,
                    Map.of(12L, Map.of("builtin-sftp:download", "DENY")));
            assertThrows(ConsoleAccessDeniedException.class, () -> ai.collect(List.of(), List.of(refs.get(1))));
            user.scope = new ConsoleProjectAccess.Scope(7L, Set.of(12L), grants);
            fixture.accounts.setMode(7, EngineSftpAccounts.AccessMode.SUSPENDED);
            assertThrows(ConsoleAccessDeniedException.class, () -> ai.collect(List.of(), refs));
        }
    }

    @Test public void nativeHarnessRechecksScopeScansAndRequiresVersionsForReplacementAndDeletion() throws Exception {
        try (var fixture = new EngineSftpFixture(root.getRoot().toPath())) {
            fixture.accounts.configure(7, null, false);
            var workspace = new AiNativeSftpWorkspace(user, null, null, null, browser(fixture, null), scanner);
            assertThrows(ConsoleAccessDeniedException.class, () -> workspace.list(7, "ai"));
            user.scope = new ConsoleProjectAccess.Scope(7L, Set.of(12L),
                    Set.of(AiController.USE, "builtin-sftp:download", "builtin-sftp:upload"));
            assertTrue(workspace.list(7, "ai").files().isEmpty());
            workspace.create(7, "ai", "草稿");
            String path = "ai/草稿/测试.txt";
            var version = com.hengshucredit.rule.server.artifact.Sha256Digests.bytes(DATA);
            workspace.write(7, path, DATA, null);
            assertArrayEquals(DATA, workspace.bytes(7, path).bytes());
            assertThrows(IllegalArgumentException.class, () -> workspace.write(7, path, DATA, null));
            assertThrows(IllegalArgumentException.class, () -> workspace.write(7, path, DATA, "stale"));
            assertThrows(IllegalArgumentException.class, () -> workspace.write(7, path, new byte[]{1}, version));
            workspace.write(7, path, DATA, version);
            for (String target : List.of("ai", "outside", "@project-12/ai/测试.txt", "@sftp-42/ai/报告.txt")) {
                assertThrows(ConsoleAccessDeniedException.class, () -> workspace.change(7, "move", path, target, version));
                assertThrows(ConsoleAccessDeniedException.class, () -> workspace.write(7, target, DATA, null));
            }
            assertThrows(IllegalArgumentException.class, () -> workspace.change(7, "delete", path, null, "stale"));
            assertThrows(IllegalArgumentException.class, () -> workspace.write(7, "ai/../x", DATA, null));
            fixture.accounts.setMode(7, EngineSftpAccounts.AccessMode.READ_ONLY);
            assertArrayEquals(DATA, workspace.bytes(7, path).bytes());
            assertThrows(ConsoleAccessDeniedException.class, () -> workspace.change(7, "delete", path, null, version));
            fixture.accounts.setMode(7, EngineSftpAccounts.AccessMode.READ_WRITE);
            workspace.change(7, "delete", path, null, version);
            assertTrue(workspace.list(7, "ai/草稿").files().isEmpty());
        }
    }

    @Test public void personalAndProjectFilesRemainSeparateAndRecheckModeOnEveryRequest() throws Exception {
        try (var fixture = new EngineSftpFixture(root.getRoot().toPath())) {
            var client = browser(fixture, null);
            assertThrows(ConsoleAccessDeniedException.class, () -> client.list("ENGINE", null, ""));
            fixture.accounts.configure(7, null, false);
            assertTrue(client.list("ENGINE", 12L, "").entries().isEmpty());
            assertFalse(Files.exists(root.getRoot().toPath().resolve("files/projects/12/u7")));
            exercise(client, "ENGINE", 12L);
            assertEquals("u7/", client.list("ENGINE", 12L, "").prefix());
            assertEquals("", client.list("ENGINE", null, "").prefix());
            assertThrows(ConsoleAccessDeniedException.class, () -> client.list("ENGINE", 13L, ""));
            client.upload("ENGINE", null, "", file());
            assertArrayEquals(DATA, fixture.nodeB.read("/private/u7/报告.json", 100));
            assertThrows(IllegalArgumentException.class, () -> client.read("ENGINE", 12L, "报告.json", false));
            fixture.accounts.setMode(7, EngineSftpAccounts.AccessMode.READ_ONLY);
            assertFalse(client.list("ENGINE", null, "").writable());
            assertArrayEquals(DATA, client.read("ENGINE", null, "报告.json", true));
            assertThrows(ConsoleAccessDeniedException.class, () -> client.change("ENGINE", null, "delete", "报告.json", null));
            fixture.accounts.setMode(7, EngineSftpAccounts.AccessMode.SUSPENDED);
            assertThrows(ConsoleAccessDeniedException.class, () -> client.read("ENGINE", null, "报告.json", false));
        }
    }

    @Test public void externalRootUsesRealPoolAndDoesNotGrantFileMutationsFromDatasourceEdit() throws Exception {
        try (var fixture = new EngineSftpFixture(root.getRoot().toPath())) {
            var config = new RuleSftpDatasource();
            config.setId(42L);
            config.setProjectId(12L);
            config.setScope("PROJECT");
            config.setHost("127.0.0.1");
            config.setPort(fixture.server.port());
            config.setUsername("system");
            config.setPassword(fixture.password);
            config.setMaxFileSizeBytes(4096);
            config.setMaxPoolSize(2);
            config.setMinIdle(0);
            config.setIdleTimeoutMs(30000);
            config.setBorrowTimeoutMs(5000);
            config.setConnectTimeoutMs(5000);
            config.setSessionTimeoutMs(5000);
            config.setSocketTimeoutMs(5000);
            config.setBasePath("/managed");
            var pools = new SftpConnectPools() {
                @Override public RuleSftpDatasource datasource(Long id) { return config; }
            };
            try {
                var client = browser(fixture, pools);
                exercise(client, "42", null);
                client.upload("42", null, "", file());
                var ai = new AiFiles(user, fixture.accounts, fixture.nodeA, scanner, client);
                var selected = List.of(new AiFiles.Reference("42", null, "报告.json"));
                user.scope = new ConsoleProjectAccess.Scope(7L, Set.of(12L), Set.of("account:ai-use","sftp:view","sftp:download"));
                assertEquals("客户文件", ai.collect(List.of(), selected).get(0).content());
                assertThrows(ConsoleAccessDeniedException.class, () -> ai.save("回执.md", "客户文件"));
                assertThrows(ConsoleAccessDeniedException.class, () -> ai.collect(List.of(),
                        List.of(new AiFiles.Reference("43", null, "报告.json"))));
                user.scope = new ConsoleProjectAccess.Scope(7L, Set.of(13L), Set.of("account:ai-use","sftp:view","sftp:download"));
                assertThrows(ConsoleAccessDeniedException.class, () -> ai.collect(List.of(), selected));
                user.scope = new ConsoleProjectAccess.Scope(7L, Set.of(12L), PERMISSIONS);
                assertThrows(ConsoleAccessDeniedException.class, () -> client.list("43", null, ""));
                assertThrows(IllegalArgumentException.class, () -> client.list("42", 12L, ""));
                user.scope = new ConsoleProjectAccess.Scope(7L, Set.of(12L),
                        Set.of("sftp:view", "sftp:download", "sftp:edit", "sftp:delete", "sftp:upload"));
                assertFalse(client.list("42", null, "").writable());
                assertThrows(ConsoleAccessDeniedException.class, () -> client.upload("42", null, "", file()));
                user.scope = new ConsoleProjectAccess.Scope(7L, Set.of(13L), PERMISSIONS);
                assertThrows(ConsoleAccessDeniedException.class, () -> client.list("42", null, ""));
            } finally { pools.destroy(); }
        }
    }

    private MockMultipartFile file() {
        return new MockMultipartFile("file", "报告.json", "application/json", DATA);
    }

    private void exercise(SftpBrowser client, String source, Long project) {
        for (String invalid : new String[]{"/private/u8", "../other", "sub/..", "x//y", "a?b", "*", "a\\b", ".upload-temp"})
            assertThrows(IllegalArgumentException.class, () -> client.list(source, project, invalid));
        assertThrows(IllegalArgumentException.class, () -> client.change(source, project, "delete", "", null));
        client.change(source, project, "mkdir", "样本", null);
        assertTrue(client.list(source, project, "").entries().stream().anyMatch(e -> e.directory() && e.name().equals("样本")));
        assertThrows(IllegalArgumentException.class, () -> client.upload(source, project, "样本",
                new MockMultipartFile("file", "bad.txt", "text/plain", new byte[]{1})));
        client.upload(source, project, "样本", file());
        assertThrows(IllegalArgumentException.class, () -> client.upload(source, project, "样本", file()));
        assertEquals(1, client.list(source, project, "样本").entries().size());
        assertThrows(IllegalArgumentException.class, () -> client.change(source, project, "delete", "样本", null));
        assertThrows(IllegalArgumentException.class, () -> client.change(source, project, "move", "样本/报告.json", "../a"));
        client.change(source, project, "move", "样本/报告.json", "新名.json");
        assertArrayEquals(DATA, client.read(source, project, "新名.json", false));
        client.change(source, project, "delete", "新名.json", null);
        client.change(source, project, "delete", "样本", null);
        assertFalse(client.list(source, project, "").entries().stream().anyMatch(e -> e.name().equals("样本")));
    }

    @Test public void auditDistinguishesFileActionsAndDoesNotCaptureContent() {
        var resolver = new com.hengshucredit.rule.server.audit.OperationLogMetadataResolver(java.util.Map.of());
        var log = new com.hengshucredit.rule.model.entity.ConsoleOperationLog();
        var request = new org.springframework.mock.web.MockMultipartHttpServletRequest();
        request.setRequestURI("/api/rule/sftp/files/ENGINE/upload");
        request.addParameter("projectId", "12");
        request.addParameter("path", "样本");
        request.addFile(file());
        resolver.request(log, request, null);
        assertEquals("CREATE", log.getAction());
        assertEquals("项目 12 /样本/报告.json", log.getTargetName());
        request.setRequestURI("/api/rule/sftp/files/42/delete");
        resolver.request(log, request, null);
        assertEquals("DELETE", log.getAction());
        assertEquals("42", log.getTargetId());
        assertEquals("数据源 42 /样本", log.getTargetName());
    }
}
