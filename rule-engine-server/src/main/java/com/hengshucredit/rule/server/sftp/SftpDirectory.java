package com.hengshucredit.rule.server.sftp;

import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.SftpATTRS;
import com.jcraft.jsch.SftpException;
import org.apache.sshd.sftp.client.SftpClient;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 在一次借出的通道内逐段检查路径。根目录由服务端决定，客户端只传相对路径。 */
abstract class SftpDirectory {
    private static final int MAX_ENTRIES = 5000;
    private final String root;

    record Entry(String name, boolean directory, long size, long modified) {}

    SftpDirectory(String root) {
        this.root = root.equals("/") ? "" : root;
    }

    static String path(String value) {
        if (value == null || value.startsWith("/") || value.contains("*") || value.contains("?")
                || value.contains("\\") || value.chars().filter(ch -> ch == '/').count() >= 64)
            throw new IllegalArgumentException("请使用有效的相对路径，不支持通配符");
        String relative = DefaultSftpClient.relative(value);
        for (String part : relative.split("/")) {
            if (part.startsWith(".upload-")) throw new IllegalArgumentException("不能操作上传中的临时文件");
        }
        return relative;
    }

    private static boolean visible(String name) {
        if (name.contains("/")) return false;
        try { path(name); return true; }
        catch (IllegalArgumentException invalid) { return false; }
    }

    private static void append(List<Entry> entries, Entry entry) {
        if (entry == null || !visible(entry.name())) return;
        if (entries.size() >= MAX_ENTRIES) throw new IllegalArgumentException("目录超过 5000 项，请先分目录整理");
        entries.add(entry);
    }

    private String directory(String relative) throws Exception {
        if (relative.isEmpty()) return root.isEmpty() ? "/" : root;
        String current = root;
        for (String name : path(relative).split("/")) {
            current += "/" + name;
            Entry entry = stat(current);
            if (entry == null || !entry.directory()) throw new IllegalArgumentException("目录不存在或不可访问");
        }
        return current;
    }

    private String target(String relative) throws Exception {
        path(relative);
        int slash = relative.lastIndexOf('/');
        if (slash > 0) directory(relative.substring(0, slash));
        return root + "/" + relative;
    }

    private String unused(String relative) throws Exception {
        String dest = target(relative);
        if (stat(dest) != null) throw new IllegalArgumentException("已存在同名文件或目录，请更换名称");
        return dest;
    }

    List<Entry> list(String relative) throws Exception {
        return entries(directory(relative));
    }

    byte[] read(String relative, int limit) throws Exception {
        String source = target(relative);
        Entry file = stat(source);
        if (file == null || file.directory()) throw new IllegalArgumentException("文件不存在或不可读取");
        if (file.size() < 0 || file.size() > limit) throw new IllegalArgumentException("文件超过本次读取上限");
        try (var stream = open(source)) {
            byte[] bytes = stream.readNBytes((int) file.size() + 1);
            if (bytes.length != file.size()) throw new IllegalArgumentException("读取期间文件已变化，请刷新");
            return bytes;
        }
    }

    void upload(String relative, byte[] content) throws Exception {
        stage(relative, content, null);
    }

    /** 先完整上传再替换，替换前复核文件内容，拒绝符号链接和旧版本。 */
    void stage(String relative, byte[] content, String expected) throws Exception {
        String dest = expected == null ? unused(relative) : target(relative);
        String temp = dest.substring(0, dest.lastIndexOf('/') + 1) + ".upload-" + UUID.randomUUID();
        try {
            put(temp, content);
            Entry staged = stat(temp);
            if (staged == null || staged.size() != content.length) throw new IllegalArgumentException("上传文件长度不一致");
            if (expected == null) move(temp, unused(relative));
            else {
                verifyVersion(relative, expected);
                replace(temp, dest);
            }
        } finally {
            if (stat(temp) != null) remove(temp, false);
        }
    }

    void verifyVersion(String relative, String expected) throws Exception {
        if (expected == null || !expected.equals(com.hengshucredit.rule.server.artifact.Sha256Digests.bytes(read(relative, 10 << 20))))
            throw new IllegalArgumentException("SFTP 文件版本已变化，请重新读取");
    }

    void replace(String from, String to) throws Exception {
        throw new IllegalArgumentException("该来源不支持覆盖写入");
    }

    void change(String action, String relative, String destination) throws Exception {
        if ("mkdir".equals(action)) {
            mkdir(unused(relative));
            return;
        }
        String source = target(relative);
        Entry entry = stat(source);
        if (entry == null) throw new IllegalArgumentException("文件或目录已不存在");
        switch (action) {
            case "move" -> {
                if (destination == null || destination.startsWith(relative + "/"))
                    throw new IllegalArgumentException("请选择有效的目标位置");
                move(source, unused(destination));
            }
            case "delete" -> remove(source, entry.directory()); // SFTP RMDIR 只删除空目录。
            default -> throw new IllegalArgumentException("未知文件操作");
        }
    }

    abstract Entry stat(String path) throws Exception;
    abstract List<Entry> entries(String path) throws Exception;
    abstract InputStream open(String path) throws Exception;
    abstract void put(String path, byte[] content) throws Exception;
    abstract void mkdir(String path) throws Exception;
    abstract void move(String from, String to) throws Exception;
    abstract void remove(String path, boolean directory) throws Exception;

    static final class Builtin extends SftpDirectory {
        private final SftpClient client;

        private final boolean exists;

        Builtin(SftpClient client, String root, boolean write) throws Exception {
            super(root);
            this.client = client;
            if (write) DefaultSftpClient.directories(client, root);
            exists = write || existingRoot(root);
        }

        // 浏览和读取不得创建个人或项目目录，也不能跳过根路径各级的链接检查。
        private boolean existingRoot(String root) throws Exception {
            String current = "";
            for (String part : root.substring(1).split("/")) {
                current += "/" + part;
                Entry entry = stat(current);
                if (entry == null) return false;
                if (!entry.directory()) throw new IllegalArgumentException("根目录不可访问");
            }
            return true;
        }

        @Override List<Entry> list(String relative) throws Exception {
            if (exists) return super.list(relative);
            if (relative.isEmpty()) return List.of();
            throw new IllegalArgumentException("目录不存在或不可访问");
        }

        @Override byte[] read(String relative, int limit) throws Exception {
            if (!exists) throw new IllegalArgumentException("文件不存在或不可读取");
            return super.read(relative, limit);
        }

        @Override Entry stat(String path) throws Exception {
            var attrs = DefaultSftpClient.stat(client, path);
            if (attrs == null) return null;
            if (!attrs.isDirectory() && !attrs.isRegularFile()) throw new IllegalArgumentException("不支持链接或特殊文件");
            return entry(path, attrs);
        }

        private Entry entry(String name, SftpClient.Attributes attrs) {
            return new Entry(name, attrs.isDirectory(), attrs.getSize(),
                    attrs.getModifyTime() == null ? 0 : attrs.getModifyTime().toMillis());
        }

        @Override List<Entry> entries(String path) throws Exception {
            var entries = new ArrayList<Entry>();
            for (var item : client.readDir(path)) {
                var attrs = item.getAttributes();
                if (attrs.isDirectory() || attrs.isRegularFile()) append(entries, entry(item.getFilename(), attrs));
            }
            return entries;
        }

        @Override InputStream open(String path) throws Exception { return client.read(path); }
        @Override void put(String path, byte[] content) throws Exception {
            try (var out = client.write(path, SftpClient.OpenMode.Create, SftpClient.OpenMode.Exclusive, SftpClient.OpenMode.Write)) {
                out.write(content);
            }
        }
        @Override void mkdir(String path) throws Exception { client.mkdir(path); }
        @Override void move(String from, String to) throws Exception { client.rename(from, to); }
        @Override void replace(String from, String to) throws Exception {
            client.rename(from, to, SftpClient.CopyMode.Overwrite);
        }
        @Override void remove(String path, boolean directory) throws Exception {
            if (directory) client.rmdir(path);
            else client.remove(path);
        }
    }

    static final class External extends SftpDirectory {
        private final ChannelSftp client;

        External(ChannelSftp client, String base) throws Exception {
            super(resolveRoot(client, base));
            this.client = client;
        }

        private static String resolveRoot(ChannelSftp client, String base) throws Exception {
            String path = client.realpath(base == null || base.isBlank() ? "." : base.trim());
            if (!path.startsWith("/") || path.contains("*") || path.contains("?") || path.contains("\\")
                    || !client.lstat(path).isDir()) throw new IllegalArgumentException("请检查远端根目录");
            return path;
        }

        @Override Entry stat(String path) throws Exception {
            try {
                var attrs = client.lstat(path);
                if (!attrs.isDir() && !attrs.isReg()) throw new IllegalArgumentException("不支持链接或特殊文件");
                return entry(path, attrs);
            } catch (SftpException error) {
                if (error.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) return null;
                throw error;
            }
        }

        private Entry entry(String name, SftpATTRS attrs) {
            return new Entry(name, attrs.isDir(), attrs.getSize(), Integer.toUnsignedLong(attrs.getMTime()) * 1000);
        }

        @Override List<Entry> entries(String path) throws Exception {
            var entries = new ArrayList<Entry>();
            client.ls(path, item -> {
                var attrs = item.getAttrs();
                if (attrs.isDir() || attrs.isReg()) append(entries, entry(item.getFilename(), attrs));
                return ChannelSftp.LsEntrySelector.CONTINUE;
            });
            return entries;
        }

        @Override InputStream open(String path) throws Exception { return client.get(path); }
        @Override void put(String path, byte[] content) throws Exception { client.put(new ByteArrayInputStream(content), path); }
        @Override void mkdir(String path) throws Exception { client.mkdir(path); }
        @Override void move(String from, String to) throws Exception { client.rename(from, to); }
        @Override void remove(String path, boolean directory) throws Exception {
            if (directory) client.rmdir(path);
            else client.rm(path);
        }
    }
}
