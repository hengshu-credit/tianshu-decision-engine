package com.hengshucredit.rule.server.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.server.consolelogin.DatabaseConsoleAccountService;
import com.hengshucredit.rule.server.consolelogin.RuleEngineConsoleLoginProperties;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Service;
import org.springframework.session.SessionRepository;

/** 每份主线都在独立进程与私有临时目录中。唯一允许的进程指令为导出和关闭。 */
@Service
final class AiOffice {
    private static final long ORPHAN_LEASE_SECONDS = 180;
    private static final ObjectMapper JSON = new ObjectMapper();
    private final AiRuntime runtime;
    private final AiFiles files;
    private final DatabaseConsoleAccountService accounts;
    private final RuleEngineConsoleLoginProperties login;
    private final org.springframework.beans.factory.ObjectProvider<SessionRepository<?>> sessions;
    private final Map<String, Draft> drafts = new ConcurrentHashMap<>();
    private final ScheduledExecutorService timer = Executors.newScheduledThreadPool(2, r -> {
        var t = new Thread(r, "ai-office-cleanup");
        t.setDaemon(true);
        return t;
    });

    AiOffice(AiRuntime runtime, AiFiles files, DatabaseConsoleAccountService accounts, RuleEngineConsoleLoginProperties login,
             org.springframework.beans.factory.ObjectProvider<SessionRepository<?>> sessions) {
        this.runtime = runtime;
        this.files = files;
        this.accounts = accounts;
        this.login = login;
        this.sessions = sessions;
        timer.scheduleWithFixedDelay(this::collect, 30, 30, TimeUnit.SECONDS);
    }

    record Identity(long user, String session, Object version) {}
    record Info(String id, String format, String title) {}

    private Identity identity(HttpServletRequest req) {
        long user = files.owner();
        var session = req.getSession(false);
        if (session == null) throw new ConsoleAccessDeniedException("请重新登录");
        return new Identity(user, session.getId(), session.getAttribute(login.getSessionPermissionVersionAttribute()));
    }

    static final class Draft {
        final Identity owner;
        final Info info;
        final Path root;
        final Process process;
        final BufferedReader reader;
        final BufferedWriter writer;
        final int maxBytes;
        final int cleanupMinutes;
        volatile long used = System.nanoTime();
        volatile int port;
        String fileKey;
        volatile ScheduledFuture<?> lease;

        Draft(Identity owner, Info info, Path root, Process process, int maxBytes, int cleanupMinutes) {
            this.owner = owner;
            this.info = info;
            this.root = root;
            this.process = process;
            this.maxBytes = maxBytes;
            this.cleanupMinutes = cleanupMinutes;
            this.reader = process.inputReader(StandardCharsets.UTF_8);
            this.writer = process.outputWriter(StandardCharsets.UTF_8);
        }

        String origin() { return "http://127.0.0.1:" + port; }
        String prefix() { return "/uf/" + fileKey; }
        String fileKey() { return fileKey; }

        JsonNode response() throws IOException {
            String line = reader.readLine();
            if (line == null || line.length() > 8192) throw new IOException("Univer 运行时已退出");
            var value = JSON.readTree(line);
            if (value.has("error")) throw new IOException("Univer 文档转换失败");
            return value;
        }

        void close() {
            if (lease != null) lease.cancel(false);
            var children = process.descendants().toList();
            try {
                writer.write("close\n");
                writer.flush();
                if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) { /* 进程已退出 */ }
            children.forEach(child -> { if (child.isAlive()) child.destroyForcibly(); });
            if (process.isAlive()) process.destroyForcibly();
            AiRuntime.cleanup(root);
        }
    }

    private synchronized Draft allocate(Identity owner, String format, String title, byte[] input,
                                        int maxBytes, int cleanupMinutes) throws IOException {
        if (drafts.size() >= 12 || drafts.values().stream().filter(d -> d.owner.user == owner.user).count() >= 6)
            throw new IllegalArgumentException("已达文档数量上限，请先下载或保存并关闭不再使用的文档");
        var info = new Info(UUID.randomUUID().toString(), format, title);
        Path root = Files.createTempDirectory("tianshu-office-");
        try {
            Files.write(root.resolve("source." + format), input);
            var draft = new Draft(owner, info, root, runtime.officeProcess(root, format).start(), maxBytes, cleanupMinutes);
            drafts.put(info.id, draft);
            return draft;
        } catch (RuntimeException | IOException error) {
            AiRuntime.cleanup(root);
            throw error;
        }
    }

    Info open(HttpServletRequest request, String format, String title, byte[] input) {
        return open(request, format, title, input, OfficePolicy.DEFAULT_MAX_BYTES,
                OfficePolicy.DEFAULT_CLEANUP_MINUTES);
    }

    Info open(HttpServletRequest request, String format, String title, byte[] input,
              int maxBytes, int cleanupMinutes) {
        var owner = identity(request);
        int limit = OfficePolicy.maxBytes(maxBytes);
        int ttl = OfficePolicy.cleanupMinutes(cleanupMinutes);
        OfficeDocument.validate(format, input, limit);
        Draft draft;
        try {
            draft = allocate(owner, format, title, input, limit, ttl);
        } catch (IOException e) {
            throw new IllegalArgumentException("无法启动文档服务，请检查 Node 和 Univer Office 运行时");
        }
        var deadline = timer.schedule(() -> release(draft), 120, TimeUnit.SECONDS);
        try {
            var ready = draft.response();
            String key = ready.path("fileKey").asText();
            int port = ready.path("port").asInt();
            if (port < 1 || port > 65535 || !key.matches("[a-zA-Z0-9_-]{1,1024}")) throw new IOException();
            draft.fileKey = key;
            draft.port = port;
            touch(draft);
            return draft.info;
        } catch (IOException e) {
            release(draft);
            throw new IllegalArgumentException("无法导入文档，请检查文件格式、Univer 依赖和运行环境");
        } finally {
            deadline.cancel(false);
        }
    }

    Draft get(HttpServletRequest request, String id) {
        var owner = identity(request);
        var draft = drafts.get(id);
        if (draft == null || draft.port == 0 || !owner.equals(draft.owner) || !draft.process.isAlive())
            throw new ConsoleAccessDeniedException("文档不可访问或已过期，请重新打开");
        touch(draft);
        return draft;
    }

    private void touch(Draft draft) {
        draft.used = System.nanoTime();
        var previous = draft.lease;
        if (previous != null) previous.cancel(false);
        draft.lease = timer.schedule(() -> release(draft), ORPHAN_LEASE_SECONDS, TimeUnit.SECONDS);
    }

    List<Info> active(HttpServletRequest request) {
        long user = identity(request).user;
        return drafts.values().stream()
                .filter(d -> d.owner.user == user && d.process.isAlive())
                .map(d -> d.info)
                .sorted(java.util.Comparator.comparing(Info::title, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    int closeAll(HttpServletRequest request) {
        long user = identity(request).user;
        int closed = 0;
        for (var draft : drafts.values()) {
            if (draft.owner.user == user) {
                release(draft);
                closed++;
            }
        }
        return closed;
    }

    String fileKey(HttpServletRequest request, String id) {
        return get(request, id).fileKey();
    }

    void requireCurrent(HttpServletRequest request, String id) {
        var draft = get(request, id);
        var user = accounts.currentUser(draft.owner.user);
        if (user == null || !user.authenticated() || !Objects.equals(draft.owner.version, user.permissionVersion()))
            throw new ConsoleAccessDeniedException("文档所属账户或授权已变化");
    }

    byte[] export(Draft draft) {
        synchronized (draft) {
            var deadline = timer.schedule(() -> release(draft), 120, TimeUnit.SECONDS);
            try {
                draft.writer.write("export\n");
                draft.writer.flush();
                var result = draft.response();
                Path output = draft.root.resolve("export." + draft.info.format);
                long size = Files.size(output);
                if (size != result.path("size").asLong() || size > draft.maxBytes)
                    throw new IllegalArgumentException("导出失败或文件超过 " + draft.maxBytes / (1 << 20) + " MiB");
                var data = Files.readAllBytes(output);
                OfficeDocument.validate(draft.info.format, data, draft.maxBytes);
                return data;
            } catch (IOException e) {
                throw new IllegalArgumentException("Univer 导出失败，请等待编辑同步后重试");
            } finally {
                deadline.cancel(false);
            }
        }
    }

    void release(Draft d) {
        if (drafts.remove(d.info.id, d)) d.close();
    }

    private void collect() {
        for (var d : drafts.values()) {
            try {
                var user = accounts.currentUser(d.owner.user);
                var repository = sessions.getIfAvailable();
                if (System.nanoTime() - d.used > TimeUnit.MINUTES.toNanos(d.cleanupMinutes) || !d.process.isAlive()
                        || (repository != null && repository.findById(d.owner.session) == null)
                        || user == null || !user.authenticated() || !Objects.equals(d.owner.version, user.permissionVersion())
                        || !user.permissions().contains(AiController.USE)) release(d);
            } catch (RuntimeException failure) {
                release(d);
            }
        }
    }

    @PreDestroy void close() {
        timer.shutdownNow();
        drafts.values().forEach(this::release);
    }
}
