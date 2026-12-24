package com.hengshucredit.rule.server.artifact;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** 负责决策制品 ZIP 编解码。编码时固定组件顺序和条目时间，解码时核验清单、路径、长度与摘要，按用途决定保留哪些正文。 */
public class DecisionArtifactPackageCodec {
    private static final int MAX_ENTRIES = 10_000;
    public static final long MAX_TRANSFER_BYTES = 16L << 30;
    private static final long MAX_UNCOMPRESSED_BYTES = 512L * 1024L * 1024L;
    private final int maxEntries;
    private final long maxUncompressedBytes;
    private final int compressionLevel;

    /** 使用默认的 10000 个条目和 512 MiB 解压体积上限。 */
    public DecisionArtifactPackageCodec() {
        this(MAX_ENTRIES, MAX_UNCOMPRESSED_BYTES);
    }

    /**
     * 按指定解包预算创建高压缩率编解码器。
     *
     * @param maxEntries 含清单在内的最大归档条目数
     * @param maxUncompressedBytes 整个归档解压后的最大总字节数
     */
    DecisionArtifactPackageCodec(int maxEntries, long maxUncompressedBytes) {
        this(maxEntries, maxUncompressedBytes, java.util.zip.Deflater.BEST_COMPRESSION);
    }

    /**
     * 迁移包独立设置总量上限。清单、配置和函数库仍共用原有的内存预算。
     *
     * @return 面向迁移归档的编解码器
     */
    public static DecisionArtifactPackageCodec forTransfer() {
        return new DecisionArtifactPackageCodec(MAX_ENTRIES, MAX_TRANSFER_BYTES, java.util.zip.Deflater.BEST_SPEED);
    }

    /**
     * 统一检查解包预算为正数，并设置后续 ZIP 编码的压缩等级。
     *
     * @param maxEntries 含清单在内的最大归档条目数
     * @param maxUncompressedBytes 整个归档解压后的最大总字节数
     * @param compressionLevel 写入ZIP条目时使用的压缩级别
     */
    private DecisionArtifactPackageCodec(int maxEntries, long maxUncompressedBytes, int compressionLevel) {
        if (maxEntries <= 0 || maxUncompressedBytes <= 0) {
            throw new IllegalArgumentException("决策制品解包限制必须为正数");
        }
        this.maxEntries = maxEntries;
        this.maxUncompressedBytes = maxUncompressedBytes;
        this.compressionLevel = compressionLevel;
    }

    /**
     * 需要完整原件时将清单和组件编码到同一 ZIP。
     *
     * @param artifactPackage 已组装的决策制品包
     * @return 可直接下载或保存的归档字节
     */
    public byte[] encode(DecisionArtifactPackage artifactPackage) {
        return encodePackage(artifactPackage, false).bytes();
    }

    /**
     * 一并返回逻辑内容与实际归档的摘要，供持久化与重复导入核验。
     *
     * @param bytes 完整ZIP字节或存储层返回的引用
     * @param artifactDigest 按规范清单计算的逻辑制品摘要
     * @param packageDigest 完整ZIP原件的SHA-256摘要
     * @param size ZIP原件的字节数
     * @param stored 是否已交给共享制品存储保存
     */
    record Encoded(byte[] bytes, String artifactDigest, String packageDigest, long size, boolean stored) {
        /**
         * 为完整的内存归档补算包摘要和大小。
         *
         * @param bytes 完整ZIP字节
         * @param artifactDigest 按规范清单计算的逻辑制品摘要
         */
        private Encoded(byte[] bytes, String artifactDigest) {
            this(bytes, artifactDigest, Sha256Digests.bytes(bytes), bytes.length, false);
        }
    }

    /**
     * 在无需共享存储的场景编码制品，可提前检查解包限制。
     *
     * @param artifactPackage 已组装的决策制品包
     * @param enforceLimits 是否在编码前检查条目数量和解压体积
     * @return 完整归档及两种摘要
     */
    Encoded encodePackage(DecisionArtifactPackage artifactPackage, boolean enforceLimits) {
        return encodePackage(artifactPackage, enforceLimits, null);
    }

    /**
     * 先生成规范清单，大于 64 MiB 的未压缩内容经临时文件组包，符合存储条件时直接交给共享存储。
     *
     * @param artifactPackage 已组装的决策制品包
     * @param enforceLimits 是否在编码前检查条目数量和解压体积
     * @param storage 可选的模型文件和共享归档存储
     * @return 归档字节或引用、大小及逻辑与原件摘要
     */
    Encoded encodePackage(DecisionArtifactPackage artifactPackage, boolean enforceLimits,
                          com.hengshucredit.rule.server.service.ModelFileStore storage) {
        Map<String, Object> manifest = completeManifest(artifactPackage);
        String artifactDigest = (String) manifest.get("artifactDigest");

        byte[] manifestBytes = CanonicalJson.writeBytes(manifest);
        long size = manifestBytes.length + artifactPackage.getComponents().values().stream()
                .mapToLong(DecisionArtifactPackage.Component::size).sum();
        if (enforceLimits) {
            if (artifactPackage.getComponents().size() + 1 > maxEntries)
                throw new IllegalArgumentException("决策制品包条目数量超过限制");
            if (size > maxUncompressedBytes) throw new IllegalArgumentException("决策制品包解压大小超过限制");
        }
        try {
            if (size <= 64L * 1024 * 1024) {
                var buffer = new ByteArrayOutputStream();
                writePackage(artifactPackage, manifestBytes, buffer);
                return new Encoded(buffer.toByteArray(), artifactDigest);
            }
            // Avoid holding a growing ZIP buffer and a second contiguous ZIP alongside the current ONNX weight.
            var spool = java.nio.file.Files.createTempFile("tianshu-publish-", ".zip");
            try {
                MessageDigest hash = sha256();
                writePackage(artifactPackage, manifestBytes, new java.security.DigestOutputStream(java.nio.file.Files.newOutputStream(spool), hash));
                if (storage != null && storage.storesSharedArchive(artifactPackage)) {
                    int length = Math.toIntExact(java.nio.file.Files.size(spool));
                    String digest = java.util.HexFormat.of().formatHex(hash.digest());
                    return new Encoded(storage.storeArchive(artifactPackage, spool, digest, length), artifactDigest, digest, length, true);
                }
                return new Encoded(java.nio.file.Files.readAllBytes(spool), artifactDigest);
            } finally {
                java.nio.file.Files.deleteIfExists(spool);
            }
        } catch (IOException error) {
            throw new IllegalStateException("无法生成决策制品包", error);
        }
    }

    /**
     * 对尚不含自身摘要的基础清单计算 SHA-256，再补入逻辑制品标识。
     *
     * @param artifact 已组装的逻辑制品包
     * @return 带 artifactDigest 的完整清单
     */
    private Map<String, Object> completeManifest(DecisionArtifactPackage artifact) {
        var manifest = baseManifest(artifact);
        manifest.put("artifactDigest", Sha256Digests.bytes(CanonicalJson.writeBytes(manifest)));
        return manifest;
    }

    /**
     * 流式导出与内存编码相同格式的 ZIP，完成时关闭输出流，避免在堆中同时保留整包。
     *
     * @param artifact 已组装的逻辑制品包
     * @param sink 接收编码结果的输出流
     * @throws IOException 读写或校验制品归档失败
     */
    public void encodeTo(DecisionArtifactPackage artifact, java.io.OutputStream sink) throws IOException {
        byte[] manifest = CanonicalJson.writeBytes(completeManifest(artifact));
        long size = manifest.length + artifact.getComponents().values().stream()
                .mapToLong(DecisionArtifactPackage.Component::size).sum();
        if (size > maxUncompressedBytes || artifact.getComponents().size() >= maxEntries)
            throw new IllegalArgumentException("归档内容超过解包上限，请分批导出");
        writePackage(artifact, manifest, sink);
    }

    /**
     * 先写清单，再按路径排序输出其余组件，结束时完成中央目录并关闭目标流。
     *
     * @param artifactPackage 已组装的决策制品包
     * @param manifestBytes 已包含逻辑摘要的规范清单字节
     * @param sink 接收编码结果的输出流
     * @throws IOException 读写或校验制品归档失败
     */
    private void writePackage(DecisionArtifactPackage artifactPackage, byte[] manifestBytes, java.io.OutputStream sink) throws IOException {
        try (ZipOutputStream output = new ZipOutputStream(new java.io.BufferedOutputStream(sink, 65536))) {
            output.setLevel(compressionLevel);
            openEntry(output, DecisionArtifactPackage.MANIFEST_PATH);
            output.write(manifestBytes);
            output.closeEntry();
            for (DecisionArtifactPackage.Component component
                    : new TreeMap<>(artifactPackage.getComponents()).values()) {
                // 已压缩的大模型无需再做高成本重压缩。保留 DEFLATED 以便输出流无需预读 CRC。
                if (maxUncompressedBytes == MAX_TRANSFER_BYTES)
                    output.setLevel(component.getPath().startsWith("model-files/") && component.size() > (16 << 20)
                            ? java.util.zip.Deflater.NO_COMPRESSION : compressionLevel);
                openEntry(output, component.getPath());
                component.writeTo(output);
                output.closeEntry();
            }
        }
    }

    /**
     * 读取完整内存包并核对所有声明和实际条目。
     *
     * @param packageBytes 完整ZIP原件字节
     * @return 可读取全部组件的制品及两个摘要
     */
    public DecodedPackage decode(byte[] packageBytes) {
        return decode(packageBytes, null);
    }

    /**
     * 逐条校验整个 ZIP，仅为指定路径保留正文，适合读取规则字段等小范围投影。
     *
     * @param packageBytes 完整ZIP原件字节
     * @param retainedPaths 需要保留正文的路径集合，空引用表示不限路径
     * @return 通过完整性校验的组件投影及原包摘要
     */
    DecodedPackage decode(byte[] packageBytes, Set<String> retainedPaths) {
        return decode(packageBytes, retainedPaths, false, false);
    }

    /**
     * 构建引用目录时核验模型权重但只保留其描述。
     *
     * @param packageBytes 完整ZIP原件字节
     * @return 可读取模型路径、大小及摘要的制品目录
     */
    DecodedPackage decodeCatalog(byte[] packageBytes) {
        return decode(packageBytes, null, true, false);
    }

    /**
     * 组装审批制品时用已校验的组件描述定位模型，按精确长度分配一次权重缓冲区。
     *
     * @param archive 含冻结模型的原始ZIP字节
     * @param verified 已校验路径和摘要的模型组件
     * @return 再次核对摘要后的模型原件
     */
    byte[] readVerifiedModel(byte[] archive, DecisionArtifactPackage.Component verified) {
        return readVerifiedModel(archive, verified.getPath(), verified.size(), verified.digest());
    }

    /**
     * 在写入目标归档时分块读取指定模型，输出过程中核对长度及摘要，失败时调用方应放弃本次输出。
     *
     * @param archive 含冻结模型的原始ZIP字节
     * @param verified 已校验路径和摘要的模型组件
     * @param sink 已经定位到目标模型条目的流
     * @throws IOException 读写或校验制品归档失败
     */
    void writeVerifiedModel(byte[] archive, DecisionArtifactPackage.Component verified, java.io.OutputStream sink) throws IOException {
        try (var zip = new org.apache.commons.compress.archivers.zip.ZipFile(
                new org.apache.commons.compress.utils.SeekableInMemoryByteChannel(archive))) {
            var entry = zip.getEntry(verified.getPath());
            if (entry == null || entry.getSize() != verified.size()) throw new IOException("冻结模型大小不匹配");
            MessageDigest hash = sha256();
            try (var input = new java.security.DigestInputStream(zip.getInputStream(entry), hash)) {
                byte[] block = new byte[65536];
                long remaining = entry.getSize();
                while (remaining > 0) {
                    int count = input.read(block, 0, (int)Math.min(remaining, block.length));
                    if (count <= 0) throw new IOException("冻结模型权重读取不完整");
                    sink.write(block, 0, count);
                    remaining -= count;
                }
                if (input.read() != -1 || !sameDigest(verified.digest(), java.util.HexFormat.of().formatHex(hash.digest())))
                    throw new IOException("冻结模型内容与已验证组件不一致");
            }
        }
    }

    /**
     * 按路径读取单个冻结模型，拒绝正文过短、过长或摘要不同的条目。
     *
     * @param archive 含冻结模型的原始ZIP字节
     * @param path 组件在制品包内的相对路径
     * @param size 组件未压缩的字节数
     * @param digest 组件内容的SHA-256摘要
     * @return 长度和内容与原清单相符的模型字节
     */
    private byte[] readVerifiedModel(byte[] archive, String path, int size, String digest) {
        try (var zip = new org.apache.commons.compress.archivers.zip.ZipFile(
                new org.apache.commons.compress.utils.SeekableInMemoryByteChannel(archive))) {
            var entry = zip.getEntry(path);
            if (entry == null || entry.getSize() != size) throw new IllegalArgumentException("冻结模型大小不匹配");
            try (var input = zip.getInputStream(entry)) {
                byte[] bytes = new byte[size];
                if (input.readNBytes(bytes, 0, bytes.length) != bytes.length || input.read() != -1
                        || !sameDigest(digest, Sha256Digests.bytes(bytes)))
                    throw new IllegalArgumentException("冻结模型内容与已验证组件不一致");
                return bytes;
            }
        } catch (IOException error) { throw new IllegalArgumentException("无法读取冻结模型组件", error); }
    }

    /**
     * 运行快照先验证全部内容，保留服务端持有的原包供大型权重按需逐项解压。
     *
     * @param packageBytes 完整ZIP原件字节
     * @return 带延迟模型读取能力的已校验快照
     */
    public DecodedPackage decodeRuntime(byte[] packageBytes) {
        return decode(packageBytes, null, false, true);
    }

    /**
     * 根据调用方指定的投影、目录和延迟加载策略解码内存制品。
     *
     * @param packageBytes 完整ZIP原件字节
     * @param retainedPaths 需要保留正文的路径集合，空引用表示不限路径
     * @param catalog 是否仅保留模型描述供目录查询
     * @param lazyModels 是否延迟读取较大的模型原件
     * @return 对应读取方式的制品与两个摘要
     */
    private DecodedPackage decode(byte[] packageBytes, Set<String> retainedPaths, boolean catalog, boolean lazyModels) {
        return decode(packageBytes, null, retainedPaths, catalog, lazyModels);
    }

    /**
     * 文件由调用方保持到最后一个延迟组件消费完毕。逐项校验与内存包一致。
     *
     * @param file 迁移包所在的本地文件
     * @return 保留文件延迟读取入口的迁移包
     */
    public DecodedPackage decodeTransferFile(java.nio.file.Path file) {
        return decode(null, java.util.Objects.requireNonNull(file), null, false, true);
    }

    /**
     * 统一核对内存或文件归档的版本、清单摘要及逐项内容，拒绝缺失、重复或未声明的路径。
     *
     * @param packageBytes 内存来源的ZIP内容，使用文件时为空
     * @param file 可选的文件来源
     * @param retainedPaths 需要保留正文的路径集合，空引用表示不限路径
     * @param catalog 是否仅保留模型描述供目录查询
     * @param lazyModels 是否延迟读取较大的模型原件
     * @return 核验后的制品、逻辑摘要与原包摘要
     */
    private DecodedPackage decode(byte[] packageBytes, java.nio.file.Path file, Set<String> retainedPaths,
                                  boolean catalog, boolean lazyModels) {
        if (file == null && (packageBytes == null || packageBytes.length == 0)) {
            throw new IllegalArgumentException("决策制品包不能为空");
        }
        MessageDigest fileHash = file == null ? null : sha256();
        Map<String, VerifiedEntry> entries = readEntries(packageBytes, file, retainedPaths, catalog, fileHash);
        VerifiedEntry manifestEntry = entries.remove(DecisionArtifactPackage.MANIFEST_PATH);
        if (manifestEntry == null) {
            throw new IllegalArgumentException("决策制品包缺少 manifest.json");
        }

        Map<String, Object> manifest = CanonicalJson.readMap(manifestEntry.content());
        if (!DecisionArtifactPackage.FORMAT_VERSION.equals(String.valueOf(manifest.get("formatVersion")))) {
            throw new IllegalArgumentException("不支持的决策制品格式版本: " + manifest.get("formatVersion"));
        }
        Object digestValue = manifest.remove("artifactDigest");
        if (!(digestValue instanceof String expectedArtifactDigest) || expectedArtifactDigest.length() != 64) {
            throw new IllegalArgumentException("决策制品清单缺少有效摘要");
        }
        String actualArtifactDigest = Sha256Digests.bytes(CanonicalJson.writeBytes(manifest));
        if (!sameDigest(expectedArtifactDigest, actualArtifactDigest)) {
            throw new IllegalArgumentException("决策制品清单摘要校验失败");
        }

        DecisionArtifactPackage artifactPackage = new DecisionArtifactPackage();
        Object metadataValue = manifest.get("metadata");
        if (!(metadataValue instanceof Map<?, ?> metadata)) {
            throw new IllegalArgumentException("决策制品清单 metadata 无效");
        }
        for (Map.Entry<?, ?> entry : metadata.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IllegalArgumentException("决策制品清单 metadata 键无效");
            }
            artifactPackage.putMetadata(key, entry.getValue());
        }

        Object componentsValue = manifest.get("components");
        if (!(componentsValue instanceof List<?> components)) {
            throw new IllegalArgumentException("决策制品清单 components 无效");
        }
        Set<String> declaredPaths = new HashSet<>();
        for (Object value : components) {
            if (!(value instanceof Map<?, ?> component)) {
                throw new IllegalArgumentException("决策制品组件清单无效");
            }
            String path = requiredText(component, "path");
            String mediaType = requiredText(component, "mediaType");
            String expectedDigest = requiredText(component, "digest");
            long expectedSize = requiredLong(component, "size");
            Map<String, Object> componentMetadata = optionalMap(component.get("metadata"));
            DecisionArtifactPackage.validateComponentPath(path);
            if (!declaredPaths.add(path)) {
                throw new IllegalArgumentException("决策制品组件路径重复: " + path);
            }
            VerifiedEntry entry = entries.get(path);
            if (entry == null) {
                throw new IllegalArgumentException("决策制品组件缺失: " + path);
            }
            if (entry.size() != expectedSize) {
                throw new IllegalArgumentException("决策制品组件大小校验失败: " + path);
            }
            if (entry.content() != null) artifactPackage.addComponent(path, mediaType, entry.content(), componentMetadata, false);
            String digest = entry.content() == null ? entry.digest() : artifactPackage.getComponent(path).digest();
            if (entry.content() == null && retainedPaths == null) {
                if (catalog) artifactPackage.addModelDescriptor(path, mediaType, entry.size(), digest, componentMetadata);
                else if (lazyModels) artifactPackage.addDeferredModel(path, mediaType, Math.toIntExact(entry.size()), digest,
                        componentMetadata, () -> file == null ? readVerifiedModel(packageBytes, path, Math.toIntExact(entry.size()), digest)
                                : readTransferFileEntry(file, path, Math.toIntExact(entry.size()), digest),
                        file == null ? null : sink -> writeTransferEntry(file, path, entry.size(), digest, sink));
                else artifactPackage.addComponent(path, mediaType, readVerifiedModel(packageBytes, path, Math.toIntExact(entry.size()), digest),
                        componentMetadata, false);
            }
            if (!sameDigest(expectedDigest, digest)) {
                throw new IllegalArgumentException("决策制品组件摘要校验失败: " + path);
            }
        }
        if (!declaredPaths.equals(entries.keySet())) {
            Set<String> unexpected = new HashSet<>(entries.keySet());
            unexpected.removeAll(declaredPaths);
            throw new IllegalArgumentException("决策制品包包含未声明组件: " + unexpected);
        }
        return new DecodedPackage(artifactPackage, expectedArtifactDigest,
                file == null ? Sha256Digests.bytes(packageBytes) : java.util.HexFormat.of().formatHex(fileHash.digest()));
    }

    /**
     * 按路径排序汇总组件的类型、长度、摘要及元数据，供逻辑内容摘要计算。
     *
     * @param artifactPackage 已组装的决策制品包
     * @return 未包含自身摘要的基础清单
     */
    private Map<String, Object> baseManifest(DecisionArtifactPackage artifactPackage) {
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("formatVersion", DecisionArtifactPackage.FORMAT_VERSION);
        manifest.put("metadata", new TreeMap<>(artifactPackage.getMetadata()));
        List<Map<String, Object>> components = new ArrayList<>();
        for (DecisionArtifactPackage.Component component
                : new TreeMap<>(artifactPackage.getComponents()).values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("path", component.getPath());
            item.put("mediaType", component.getMediaType());
            item.put("size", component.size());
            item.put("digest", component.digest());
            if (!component.getMetadata().isEmpty()) {
                item.put("metadata", component.getMetadata());
            }
            components.add(item);
        }
        manifest.put("components", components);
        return manifest;
    }

    /**
     * 保存流式读取条目的校验依据，未保留正文时改存读取过程中算出的摘要。
     *
     * @param content 保留的内容字节，可为空
     * @param size 组件未压缩的字节数
     * @param digest 未保留内容时计算的SHA-256
     */
    private record VerifiedEntry(byte[] content, long size, String digest) { }

    /** 从已复核的文件按需重新打开条目。再次核对实际尺寸和摘要，防止校验后原件变化。 */
    private static void writeTransferEntry(java.nio.file.Path file, String path, long size, String digest,
                                           java.io.OutputStream output) throws IOException {
        try (var archive = new java.util.zip.ZipFile(file.toFile())) {
            var entry = archive.getEntry(path);
            if (entry == null || entry.getSize() != size) throw new IOException("迁移文件长度不匹配");
            try (var input = archive.getInputStream(entry)) {
                copyVerified(input, output, size, digest);
            }
        }
    }

    /** 按清单逐块核对，不分配原件大小的数组。输入输出流由调用方关闭。 */
    public static void copyVerified(java.io.InputStream input, java.io.OutputStream output,
                                    long expected, String digest) throws IOException {
        var hash = sha256();
        byte[] buffer = new byte[65536];
        long done = 0;
        for (int n; (n = input.read(buffer)) != -1;) {
            done += n;
            if (done > expected) throw new IllegalArgumentException("迁移原件长度超过清单声明");
            hash.update(buffer, 0, n);
            output.write(buffer, 0, n);
        }
        if (done != expected || !java.util.HexFormat.of().formatHex(hash.digest()).equals(digest))
            throw new IllegalArgumentException("迁移原件长度或摘要与清单不符");
    }

    /**
     * 从保留的迁移文件重新打开单个组件，核对实际长度与摘要，防止延迟使用期间文件被替换。
     *
     * @param file 迁移包所在的本地文件
     * @param path 组件在制品包内的相对路径
     * @param size 组件未压缩的字节数
     * @param digest 组件内容的SHA-256摘要
     * @return 通过二次核验的组件字节
     */
    private static byte[] readTransferFileEntry(java.nio.file.Path file, String path, int size, String digest) {
        if (size > MAX_UNCOMPRESSED_BYTES) throw new IllegalArgumentException("大模型原件必须流式读取");
        try (var archive = new java.util.zip.ZipFile(file.toFile())) {
            var entry = archive.getEntry(path);
            if (entry == null || entry.getSize() != size) throw new IOException("模型大小不匹配");
            try (var in = archive.getInputStream(entry)) {
                byte[] bytes = new byte[size];
                if (in.readNBytes(bytes, 0, size) != size || in.read() != -1 || !Sha256Digests.bytes(bytes).equals(digest))
                    throw new IOException("模型摘要不匹配");
                return bytes;
            }
        } catch (IOException invalid) { throw new IllegalArgumentException("无法读取已验证的迁移模型", invalid); }
    }

    /**
     * 读取期间累计字节并实施条目与体积上限，无需保留的正文仍计算摘要，文件模式继续读取末尾以覆盖中央目录。
     *
     * @param packageBytes 内存归档，文件模式下为空
     * @param file 可选迁移文件
     * @param retainedPaths 需要保留正文的路径集合，空引用表示不限路径
     * @param catalog 是否仅保留模型描述供目录查询
     * @param fileHash 文件模式下用于累计整包哈希的摘要器
     * @return 按路径组织的实际条目内容或验证摘要
     */
    private Map<String, VerifiedEntry> readEntries(byte[] packageBytes, java.nio.file.Path file, Set<String> retainedPaths,
                                                   boolean catalog, MessageDigest fileHash) {
        Map<String, VerifiedEntry> entries = new TreeMap<>();
        long totalBytes = 0L;
        long retainedBytes = 0L;
        Set<String> models = new HashSet<>();
        try (java.io.InputStream source = file == null ? new ByteArrayInputStream(packageBytes)
                     : new java.io.BufferedInputStream(new java.security.DigestInputStream(
                             java.nio.file.Files.newInputStream(file), fileHash), 65536);
             ZipInputStream input = new ZipInputStream(source)) {
            byte[] chunk = new byte[65536];
            ZipEntry entry;
            while ((entry = input.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    throw new IllegalArgumentException("决策制品包不允许目录条目: " + entry.getName());
                }
                String path = entry.getName();
                if (!DecisionArtifactPackage.MANIFEST_PATH.equals(path)) {
                    DecisionArtifactPackage.validateComponentPath(path);
                }
                if (entries.size() >= maxEntries) {
                    throw new IllegalArgumentException("决策制品包条目数量超过限制");
                }
                if (retainedPaths == null && (path.startsWith("model-files/") || path.startsWith("sftp-files/"))) models.add(path);
                boolean retain = !models.contains(path) && (retainedPaths == null || retainedPaths.contains(path)
                        || DecisionArtifactPackage.MANIFEST_PATH.equals(path));
                ByteArrayOutputStream entryBuffer = retain ? new ByteArrayOutputStream() : null;
                MessageDigest digest = retain ? null : sha256();
                long size = 0;
                int read;
                while ((read = input.read(chunk)) != -1) {
                    if (totalBytes + size + read > maxUncompressedBytes) {
                        throw new IllegalArgumentException("决策制品包解压大小超过限制");
                    }
                    if (maxUncompressedBytes == MAX_TRANSFER_BYTES) {
                        if (retain && (retainedBytes += read) > MAX_UNCOMPRESSED_BYTES)
                            throw new IllegalArgumentException("迁移包配置和函数库合计超过 512 MiB");
                        if (size + read > (path.startsWith("model-files/") ? 1L << 30 : MAX_UNCOMPRESSED_BYTES))
                            throw new IllegalArgumentException("迁移包单个条目超限");
                    }
                    if (retain) entryBuffer.write(chunk, 0, read);
                    else digest.update(chunk, 0, read);
                    size += read;
                }
                VerifiedEntry verified = retain ? new VerifiedEntry(entryBuffer.toByteArray(), size, null)
                        : new VerifiedEntry(null, size, java.util.HexFormat.of().formatHex(digest.digest()));
                if ((catalog || retainedPaths == null) && DecisionArtifactPackage.MANIFEST_PATH.equals(path)
                        && CanonicalJson.readMap(verified.content()).get("components") instanceof List<?> declared) {
                    for (Object item : declared) {
                        if (item instanceof Map<?, ?> part && part.get("metadata") instanceof Map<?, ?> meta
                                && "MODEL".equals(meta.get("resourceType")) && part.get("path") instanceof String modelPath
                                && (catalog || part.get("size") instanceof Number n && n.longValue() >= 8L * 1024 * 1024))
                            models.add(modelPath);
                    }
                }
                totalBytes += size;
                if (entries.put(path, verified) != null) {
                    throw new IllegalArgumentException("决策制品包包含重复路径: " + path);
                }
            }
            // ZipInputStream 在中央目录前停止。原包摘要还须覆盖整个中央目录及末尾字节。
            if (file != null) source.transferTo(java.io.OutputStream.nullOutputStream());
        } catch (IOException e) {
            throw new IllegalArgumentException("决策制品包格式无效", e);
        }
        return entries;
    }

    /**
     * 为分块读取的模型或归档单独创建摘要器。
     *
     * @return 可增量更新的 SHA-256 实例
     */
    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }

    /**
     * 为规范化的归档条目设置固定时间并开始写入。
     *
     * @param output 当前ZIP输出流
     * @param path 待写入的清单或组件路径
     * @throws IOException 读写或校验制品归档失败
     */
    private void openEntry(ZipOutputStream output, String path) throws IOException {
        ZipEntry entry = new ZipEntry(path);
        entry.setTime(0L);
        output.putNextEntry(entry);
    }

    /**
     * 读取组件必填文本属性，非字符串或空白值直接拒绝。
     *
     * @param source 清单中的组件描述
     * @param key 待校验的清单字段名
     * @return 未经改写的原文本
     */
    private String requiredText(Map<?, ?> source, String key) {
        Object value = source.get(key);
        if (!(value instanceof String text) || text.isBlank()) {
            throw new IllegalArgumentException("决策制品组件 " + key + " 无效");
        }
        return text;
    }

    /**
     * 读取清单中的长度字段，拒绝非数字及负数。
     *
     * @param source 清单中的组件描述
     * @param key 待校验的清单字段名
     * @return 按长整型取得的非负字段值
     */
    private long requiredLong(Map<?, ?> source, String key) {
        Object value = source.get(key);
        if (!(value instanceof Number number) || number.longValue() < 0L) {
            throw new IllegalArgumentException("决策制品组件 " + key + " 无效");
        }
        return number.longValue();
    }

    /**
     * 解析可选的组件元数据，非对象内容会使解码失败。
     *
     * @param value 清单中的metadata字段值
     * @return 原元数据映射，缺失时为空映射
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> optionalMap(Object value) {
        if (value == null) return java.util.Collections.emptyMap();
        if (!(value instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("决策制品组件 metadata 无效");
        }
        return (Map<String, Object>) value;
    }

    /**
     * 以 ASCII 字节比较清单与实际计算的摘要。
     *
     * @param expected 清单或描述中的预期摘要
     * @param actual 根据原件计算的摘要
     * @return 两份摘要是否一致
     */
    private boolean sameDigest(String expected, String actual) {
        return MessageDigest.isEqual(expected.getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                actual.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    /** 绑定解码后的逻辑制品及两种摘要，避免将压缩方式引起的原件变化误判为逻辑内容变化。 */
    public static final class DecodedPackage {
        private final DecisionArtifactPackage artifactPackage;
        private final String artifactDigest;
        private final String packageDigest;

        /**
         * 仅在清单和所有条目校验完成后构造可交付结果。
         *
         * @param artifactPackage 已组装的决策制品包
         * @param artifactDigest 按规范清单计算的逻辑制品摘要
         * @param packageDigest 完整ZIP原件的SHA-256摘要
         */
        private DecodedPackage(DecisionArtifactPackage artifactPackage,
                               String artifactDigest, String packageDigest) {
            this.artifactPackage = artifactPackage;
            this.artifactDigest = artifactDigest;
            this.packageDigest = packageDigest;
        }

        /**
         * 供部署、预检或运行时读取本次选择保留的组件。
         *
         * @return 已通过校验的制品视图
         */
        public DecisionArtifactPackage getArtifactPackage() {
            return artifactPackage;
        }

        /**
         * 导入去重或冻结身份核对时使用逻辑清单摘要。
         *
         * @return 不依赖 ZIP 压缩字节的制品摘要
         */
        public String getArtifactDigest() {
            return artifactDigest;
        }

        /**
         * 核对下载文件或数据库中的归档原件时使用。
         *
         * @return 包含全部 ZIP 字节的包摘要
         */
        public String getPackageDigest() {
            return packageDigest;
        }
    }
}
