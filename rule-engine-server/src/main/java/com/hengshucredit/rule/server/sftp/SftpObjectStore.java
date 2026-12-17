package com.hengshucredit.rule.server.sftp;

import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.service.MysqlModelBlobStore;
import com.hengshucredit.rule.server.service.SharedFileStore;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** 业务层完成资源授权后，按不可变引用访问统一文件仓。 */
@Component
public final class SftpObjectStore implements SharedFileStore {
    private final DefaultSftpClient client;
    private final MysqlModelBlobStore legacy;

    /**
     * 配置统一远端存储和历史数据库内容的兼容读取入口。
     *
     * @param client 持有服务账户的默认文件客户端
     * @param legacy 用于恢复旧版文件的数据存储
     */
    public SftpObjectStore(DefaultSftpClient client, MysqlModelBlobStore legacy) {
        this.client = client;
        this.legacy = legacy;
    }

    /**
     * 去除模型引用前缀并检查路径，将文件限定在受管目录内。
     *
     * @param ref 受管文件的业务引用
     * @return 受管区内的远端路径
     */
    private String path(String ref) {
        String key = ref.startsWith("ts-file-v1:") ? ref.substring("ts-file-v1:".length()) : ref;
        return "/managed/" + DefaultSftpClient.relative(key);
    }

    /**
     * 在恢复旧数据或复用原件前确认引用对应文件是否存在。
     *
     * @param ref 受管文件的业务引用
     * @return 引用文件是否已经发布
     */
    public boolean contains(String ref) { return client.contains(path(ref)); }

    /**
     * 先核对模型引用保存的摘要，再流式打开对应内容对象。
     *
     * @param ref 受管文件的业务引用
     * @param expected 预期文件内容的SHA-256摘要
     * @return 由调用方关闭的模型输入流
     * @throws IOException 读取指定版本的模型内容失败
     */
    public java.io.InputStream openBoundModel(String ref, String expected) throws IOException {
        String bound = new String(client.read(path(ref), 64), java.nio.charset.StandardCharsets.US_ASCII);
        if (!bound.equals(expected)) throw new IllegalStateException("SFTP 文件引用与模型摘要不匹配");
        return client.open(objectPath(bound));
    }

    /**
     * 模型引用分别写入内容对象与摘要绑定，普通业务文件按原引用直接发布。
     *
     * @param ref 受管文件的业务引用
     * @param digest 文件内容的SHA-256摘要
     * @param bytes 待写入的原始内容
     */
    public void put(String ref, String digest, byte[] bytes) {
        if (ref.startsWith("ts-file-v1:")) {
            modelObject(ref, digest, new ByteArrayInputStream(bytes), bytes.length);
        } else {
            client.publish(path(ref), digest, new ByteArrayInputStream(bytes), bytes.length);
        }
    }

    /**
     * 从本地归档流式发布冻结制品，写入完成后关闭本地输入流。
     *
     * @param ref 受管文件的业务引用
     * @param digest 文件内容的SHA-256摘要
     * @param archive 待发布的本地归档文件
     * @param length 完整内容的预期字节数
     */
    public void putArchive(String ref, String digest, Path archive, long length) {
        try (var input = Files.newInputStream(archive)) { modelObject(ref, digest, input, length); }
        catch (IOException e) { throw new IllegalStateException("无法读取待保存的冻结制品", e); }
    }

    /**
     * 校验内容摘要并按前两位分目录定位不可变对象。
     *
     * @param digest 文件内容的SHA-256摘要
     * @return 同一内容可复用的存储路径
     */
    private static String objectPath(String digest) {
        if (digest == null || !digest.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("无效的文件摘要");
        return "/managed/objects/" + digest.substring(0, 2) + "/" + digest;
    }

    /**
     * 先核验并发布内容，成功后再写入由业务引用指向该内容的摘要文件。
     *
     * @param ref 受管文件的业务引用
     * @param digest 文件内容的SHA-256摘要
     * @param stream 调用方管理的内容输入流
     * @param length 完整内容的预期字节数
     */
    private void modelObject(String ref, String digest, java.io.InputStream stream, long length) {
        client.publish(objectPath(digest), digest, stream, length);
        byte[] binding = digest.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        client.publish(path(ref), Sha256Digests.bytes(binding), new ByteArrayInputStream(binding), binding.length);
    }

    /**
     * 仅在旧存储有对应记录时读取并校验文件，再迁入共享文件仓。
     *
     * @param ref 受管文件的业务引用
     * @param expected 预期文件内容的SHA-256摘要
     * @param limit 本次读取允许的最大字节数
     * @return 是否完成旧文件恢复
     */
    public boolean restoreFromDatabase(String ref, String expected, long limit) {
        if (!legacy.contains(ref)) return false;
        byte[] bytes = legacy.read(ref, expected, limit);
        put(ref, expected, bytes);
        return true;
    }

    /**
     * 台账事务完成后按素材和摘要清理待检区原件。
     *
     * @param assetId 台账素材主键
     * @param digest 文件内容的SHA-256摘要
     */
    public void removePending(long assetId, String digest) {
        client.remove(path("ledger/pending/" + assetId + "/" + digest));
    }

    /**
     * 解析模型绑定或恢复旧版台账图，实际读取后复核内容摘要。
     *
     * @param ref 受管文件的业务引用
     * @param expected 预期文件内容的SHA-256摘要
     * @param limit 本次读取允许的最大字节数
     * @return 长度与摘要检查通过的文件字节
     */
    public byte[] read(String ref, String expected, long limit) {
        if (ref.startsWith("ledger/png/") && !contains(ref)) restoreFromDatabase(ref, expected, limit);
        String source = path(ref);
        if (ref.startsWith("ts-file-v1:")) {
            String bound = new String(client.read(source, 64), java.nio.charset.StandardCharsets.US_ASCII);
            if (!bound.equals(expected)) throw new IllegalStateException("SFTP 文件引用与模型摘要不匹配");
            source = objectPath(bound);
        }
        byte[] bytes = client.read(source, limit);
        if (!Sha256Digests.bytes(bytes).equals(expected)) throw new IllegalStateException("SFTP 文件摘要不匹配");
        return bytes;
    }
}
