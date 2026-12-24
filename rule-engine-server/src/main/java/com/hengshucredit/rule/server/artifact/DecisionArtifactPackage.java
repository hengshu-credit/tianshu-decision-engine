package com.hengshucredit.rule.server.artifact;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 在内存中组织制品元数据和按路径唯一的组件。由审批或迁移流程组装，再交给编解码器生成可验证的 ZIP。 */
public class DecisionArtifactPackage {
    public static final String FORMAT_VERSION = "1";
    public static final String MANIFEST_PATH = "manifest.json";

    private final Map<String, Object> metadata = new LinkedHashMap<>();
    private final Map<String, Component> components = new LinkedHashMap<>();

    /**
     * 写入清单级属性，拒绝空白键和空值。
     *
     * @param key 清单元数据键
     * @param value 该属性的非空内容
     */
    public void putMetadata(String key, Object value) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("制品元数据键不能为空");
        }
        if (value == null) {
            throw new IllegalArgumentException("制品元数据值不能为空: " + key);
        }
        metadata.put(key, value);
    }

    /**
     * 添加不带附加元数据的普通组件，保存内容副本。
     *
     * @param path 组件在制品包内的相对路径
     * @param mediaType 组件媒体类型
     * @param content 组件未压缩的内容字节
     */
    public void addComponent(String path, String mediaType, byte[] content) {
        addComponent(path, mediaType, content, Collections.emptyMap());
    }

    /**
     * 校验路径并以防御性副本保存组件原件和资源描述。
     *
     * @param path 组件在制品包内的相对路径
     * @param mediaType 组件媒体类型
     * @param content 组件未压缩的内容字节
     * @param componentMetadata 组件的资源身份和扩展说明
     */
    public void addComponent(String path, String mediaType, byte[] content,
                             Map<String, Object> componentMetadata) {
        addComponent(path, mediaType, content, componentMetadata, true);
    }

    // The decoder transfers ownership of a newly allocated entry. All public callers retain defensive copying.
    /**
     * 供解码器移交新分配的内容数组，路径重复、内容缺失或媒体类型为空时拒绝登记。
     *
     * @param path 组件在制品包内的相对路径
     * @param mediaType 组件媒体类型
     * @param content 组件未压缩的内容字节
     * @param componentMetadata 组件的资源身份和扩展说明
     * @param copy 是否复制内容，调用方独占新数组时可关闭复制
     */
    void addComponent(String path, String mediaType, byte[] content, Map<String, Object> componentMetadata, boolean copy) {
        validateComponentPath(path);
        if (mediaType == null || mediaType.isBlank()) {
            throw new IllegalArgumentException("制品组件媒体类型不能为空: " + path);
        }
        if (content == null) {
            throw new IllegalArgumentException("制品组件内容不能为空: " + path);
        }
        if (components.containsKey(path)) {
            throw new IllegalArgumentException("制品组件路径重复: " + path);
        }
        components.put(path, new Component(path, mediaType, copy ? content.clone() : content, componentMetadata));
    }

    /**
     * 对迁移包已有的不可变 Base64 原文分块解码计算大小与摘要，登记延迟读取和流式写入方法。
     *
     * @param path 组件在制品包内的相对路径
     * @param mediaType 组件媒体类型
     * @param base64 已编码的模型原件
     */
    public void addBase64Component(String path, String mediaType, String base64) {
        try {
            var hash = java.security.MessageDigest.getInstance("SHA-256");
            int size = writeBase64(base64, new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(), hash));
            addDeferredModel(path, mediaType, size, java.util.HexFormat.of().formatHex(hash.digest()), Map.of(),
                    () -> java.util.Base64.getDecoder().decode(base64), output -> writeBase64(base64, output));
        } catch (java.security.NoSuchAlgorithmException | java.io.IOException failure) {
            throw new IllegalStateException("无法计算迁移组件摘要", failure);
        }
    }

    /**
     * 按不超过 64 KiB 的编码片段逐块解码写入，拒绝位置异常的末尾填充。
     *
     * @param value 待解码的Base64文本
     * @param sink 接收未压缩组件内容的输出流
     * @return 解码后实际写出的字节总数
     * @throws java.io.IOException 读写制品组件失败
     */
    private static int writeBase64(String value, java.io.OutputStream sink) throws java.io.IOException {
        int padding = value.indexOf('=');
        if (padding >= 0 && padding < value.length() - 2)
            throw new IllegalArgumentException("Base64 组件尾部填充无效");
        var decoder = java.util.Base64.getDecoder();
        int count = 0;
        int offset = 0;
        while (offset < value.length()) {
            int end = offset + Math.min(64 * 1024, value.length() - offset);
            byte[] chunk = decoder.decode(value.substring(offset, end));
            sink.write(chunk);
            count = Math.addExact(count, chunk.length);
            offset = end;
        }
        return count;
    }

    /** 允许大型冻结组件直接写入归档，减少组包时额外的整块内存占用。 */
    /** 大型受管原件按需读取，文件地址不会写入清单。消费过程核对实际读取长度和内容。 */
    public void addStreamComponent(String path, int size, String digest, PayloadWriter writer) {
        if (size <= 0 || digest == null || !digest.matches("[0-9a-f]{64}") || writer == null)
            throw new IllegalArgumentException("文件组件缺少有效长度或摘要");
        addDeferredModel(path, "application/octet-stream", size, digest, Map.of(),
                () -> { throw new IllegalStateException("流式组件必须分块读取"); }, writer);
    }

    @FunctionalInterface public interface PayloadWriter {
        /**
         * 把当前组件内容写入调用方提供的流，流的生命周期由归档写入方管理。
         *
         * @param sink 接收未压缩组件内容的输出流
         * @throws java.io.IOException 读写制品组件失败
         */
        void write(java.io.OutputStream sink) throws java.io.IOException; }

    /**
     * 只保存模型描述与读取入口，等运行时真正需要权重再加载。
     *
     * @param path 组件在制品包内的相对路径
     * @param mediaType 组件媒体类型
     * @param size 组件未压缩的字节数
     * @param digest 组件内容的SHA-256摘要
     * @param metadata 随组件保存的元数据
     * @param verifiedPayload 按需读取并复核模型内容的回调
     */
    void addDeferredModel(String path, String mediaType, int size, String digest, Map<String, Object> metadata,
                          java.util.function.Supplier<byte[]> verifiedPayload) {
        addDeferredModel(path, mediaType, size, digest, metadata, verifiedPayload, null);
    }

    /**
     * 注册可延迟读取或直接流式输出的模型组件，同一路径只允许登记一次。
     *
     * @param path 组件在制品包内的相对路径
     * @param mediaType 组件媒体类型
     * @param size 组件未压缩的字节数
     * @param digest 组件内容的SHA-256摘要
     * @param metadata 随组件保存的元数据
     * @param verifiedPayload 按需读取并复核模型内容的回调
     * @param streamingWriter 可直接向输出流写入内容的回调，可为空
     */
    void addDeferredModel(String path, String mediaType, int size, String digest, Map<String, Object> metadata,
                          java.util.function.Supplier<byte[]> verifiedPayload, PayloadWriter streamingWriter) {
        validateComponentPath(path);
        if (components.putIfAbsent(path, new Component(path, mediaType, null, metadata, size, digest, verifiedPayload, streamingWriter)) != null)
            throw new IllegalArgumentException("制品组件路径重复: " + path);
    }

    /**
     * 目录查询仅登记经过验证的模型长度与摘要，未携带权重的描述不能用于实际推理。
     *
     * @param path 组件在制品包内的相对路径
     * @param mediaType 组件媒体类型
     * @param size 组件未压缩的字节数
     * @param digest 组件内容的SHA-256摘要
     * @param metadata 随组件保存的元数据
     */
    void addModelDescriptor(String path, String mediaType, long size, String digest, Map<String, Object> metadata) {
        if (!"MODEL".equals(metadata.get("resourceType"))) throw new IllegalArgumentException("模型描述缺少组件类型");
        components.put(path, new Component(path, mediaType, null, metadata, Math.toIntExact(size), digest, null, null));
    }

    /**
     * 生成清单时读取包级属性。
     *
     * @return 不可修改的制品元数据视图
     */
    public Map<String, Object> getMetadata() {
        return Collections.unmodifiableMap(metadata);
    }

    /**
     * 供编码、部署和依赖核对遍历组件。
     *
     * @return 按路径索引的只读组件视图
     */
    public Map<String, Component> getComponents() {
        return Collections.unmodifiableMap(components);
    }

    /**
     * 通过约定的包内路径定位所需组件。
     *
     * @param path 组件在制品包内的相对路径
     * @return 命中的组件，路径未登记时为空
     */
    public Component getComponent(String path) {
        return components.get(path);
    }

    /**
     * 新增或解码组件前检查路径，拒绝绝对路径、空段、目录跳转及清单保留名称。
     *
     * @param path 组件在制品包内的相对路径
     */
    static void validateComponentPath(String path) {
        if (path == null || path.isBlank() || path.startsWith("/") || path.startsWith("\\")
                || path.contains("\\") || path.equals(MANIFEST_PATH)) {
            throw new IllegalArgumentException("制品组件路径无效: " + path);
        }
        String[] segments = path.split("/", -1);
        for (String segment : segments) {
            if (segment.isBlank() || ".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException("制品组件路径无效: " + path);
            }
        }
    }

    /** 描述制品内一项内容，区分直接持有字节、按需获取原件和只提供目录信息三种情况。 */
    public static final class Component {
        private final String path;
        private final String mediaType;
        private final byte[] content;
        private final String digest;
        private final int size;
        private final PayloadWriter streamingWriter;
        private final java.util.function.Supplier<byte[]> verifiedPayload;
        private final Map<String, Object> metadata;

        /**
         * 从内存内容直接计算长度和摘要，供普通组件使用。
         *
         * @param path 组件在制品包内的相对路径
         * @param mediaType 组件媒体类型
         * @param content 组件未压缩的内容字节
         * @param metadata 随组件保存的元数据
         */
        private Component(String path, String mediaType, byte[] content,
                          Map<String, Object> metadata) {
            this(path, mediaType, content, metadata, content.length, Sha256Digests.bytes(content), null, null);
        }

        /**
         * 保存已核验的组件描述和可选内容来源，并封装只读元数据。
         *
         * @param path 组件在制品包内的相对路径
         * @param mediaType 组件媒体类型
         * @param content 组件未压缩的内容字节
         * @param metadata 随组件保存的元数据
         * @param size 组件未压缩的字节数
         * @param digest 组件内容的SHA-256摘要
         * @param verifiedPayload 按需读取并复核模型内容的回调
         * @param streamingWriter 可直接向输出流写入内容的回调，可为空
         */
        private Component(String path, String mediaType, byte[] content, Map<String, Object> metadata, int size, String digest,
                          java.util.function.Supplier<byte[]> verifiedPayload, PayloadWriter streamingWriter) {
            this.streamingWriter = streamingWriter;
            this.verifiedPayload = verifiedPayload;
            this.path = path;
            this.mediaType = mediaType;
            this.content = content;
            this.digest = digest;
            this.size = size;
            this.metadata = metadata == null ? Collections.emptyMap()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
        }

        /**
         * 定位归档条目时读取组件标识。
         *
         * @return 组件的包内相对路径
         */
        public String getPath() {
            return path;
        }

        /**
         * 判断组件应按哪种格式解码。
         *
         * @return 清单中的媒体类型
         */
        public String getMediaType() {
            return mediaType;
        }

        // Shared only with immutable artifact dependencies. Public callers receive a copy.
        /**
         * 只供包内不可变依赖共享数据，纯目录描述请求内容时报错。
         *
         * @return 内部持有或按需取得的内容字节
         */
        byte[] immutableContent() {
            if (verifiedPayload != null) return verifiedPayload.get();
            if (content == null) throw new IllegalStateException("仅引用目录可使用无权重的模型描述");
            return content;
        }

        /**
         * 不加载权重即可核对清单长度。
         *
         * @return 未压缩内容的字节数
         */
        public int size() { return size; }

        /**
         * 在生成清单和比较组件时复用已有摘要。
         *
         * @return 原始组件内容的 SHA-256 摘要
         */
        public String digest() { return digest; }

        /**
         * 编码归档时优先通过流式回调输出，未提供时写入已有或按需读取的字节。
         *
         * @param output 已定位到当前ZIP条目的输出流
         * @throws java.io.IOException 读写制品组件失败
         */
        public void writeTo(java.io.OutputStream output) throws java.io.IOException {
            if (streamingWriter != null) streamingWriter.write(output);
            else output.write(immutableContent());
        }

        /**
         * 对外读取组件，直接持有的内容返回副本，延迟组件交给验证过的读取器。
         *
         * @return 组件原始字节，纯描述组件调用时抛出异常
         */
        public byte[] getContent() {
            return verifiedPayload == null ? immutableContent().clone() : verifiedPayload.get();
        }

        /**
         * 供部署和运行时确认资源身份及绑定方式。
         *
         * @return 只读的组件元数据映射
         */
        public Map<String, Object> getMetadata() {
            return metadata;
        }
    }
}
