package com.hengshucredit.rule.server.artifact;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 描述规则编译依赖的稳定资源身份、组件位置及内容取得方式，供预检计算摘要和审批打包共用。 */
public class ArtifactDependency {
    private final String componentId;
    private final String resourceType;
    private final Long resourceId;
    private final Integer version;
    private final String componentPath;
    private final String mediaType;
    private final String embeddingMode;
    private final String contentDigest;
    private final java.util.function.Supplier<byte[]> payload;
    private final int frozenModelSize;
    private final DecisionArtifactPackage.PayloadWriter streamingWriter;
    private final Map<String, Object> metadata;

    /**
     * 从现有字节构造依赖，复制内容和元数据外层映射，避免调用方随后修改源数组影响打包。
     *
     * @param componentId 清单中唯一的组件标识
     * @param resourceType 被引用的资源类型
     * @param resourceId 被引用资源的稳定主键
     * @param version 资源的冻结版本号
     * @param componentPath 组件在归档中的相对路径
     * @param mediaType 组件媒体类型
     * @param embeddingMode 随包嵌入或部署时显式绑定的方式
     * @param contentDigest 组件原始内容的SHA-256摘要
     * @param content 组件未压缩的内容字节
     * @param metadata 随组件保存的元数据
     */
    public ArtifactDependency(String componentId, String resourceType, Long resourceId,
                              Integer version, String componentPath, String mediaType,
                              String embeddingMode, String contentDigest, byte[] content,
                              Map<String, Object> metadata) {
        this(componentId, resourceType, resourceId, version, componentPath, mediaType, embeddingMode, contentDigest,
                metadata, immutablePayload(content), -1, null);
    }

    /**
     * 统一保存普通内容或按需读取的冻结模型，保留流式写入能力。
     *
     * @param componentId 清单中唯一的组件标识
     * @param resourceType 被引用的资源类型
     * @param resourceId 被引用资源的稳定主键
     * @param version 资源的冻结版本号
     * @param componentPath 组件在归档中的相对路径
     * @param mediaType 组件媒体类型
     * @param embeddingMode 随包嵌入或部署时显式绑定的方式
     * @param contentDigest 组件原始内容的SHA-256摘要
     * @param metadata 随组件保存的元数据
     * @param payload 按需取得不可变内容的读取器
     * @param frozenModelSize 延迟读取的模型字节数，非模型取负值
     * @param streamingWriter 可直接向输出流写入内容的回调，可为空
     */
    private ArtifactDependency(String componentId, String resourceType, Long resourceId, Integer version,
                               String componentPath, String mediaType, String embeddingMode, String contentDigest,
                               Map<String, Object> metadata, java.util.function.Supplier<byte[]> payload, int frozenModelSize, DecisionArtifactPackage.PayloadWriter streamingWriter) {
        this.streamingWriter = streamingWriter;
        this.frozenModelSize = frozenModelSize;
        this.componentId = componentId;
        this.resourceType = resourceType;
        this.resourceId = resourceId;
        this.version = version;
        this.componentPath = componentPath;
        this.mediaType = mediaType;
        this.embeddingMode = embeddingMode;
        this.contentDigest = contentDigest;
        this.payload = payload;
        this.metadata = metadata == null ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    /**
     * 构造依赖时复制一次内容，以后可多次读取同一份冻结数据。
     *
     * @param content 组件未压缩的内容字节
     * @return 返回内部字节数组的只读用途提供器
     */
    private static java.util.function.Supplier<byte[]> immutablePayload(byte[] content) {
        byte[] frozen = content == null ? new byte[0] : content.clone();
        return () -> frozen;
    }

    /**
     * 用已校验的组件建立延迟依赖，沿用原路径和摘要，避免收集依赖时复制模型权重。
     *
     * @param key 在当前闭包中的组件标识
     * @param type 资源类型
     * @param id 资源主键
     * @param version 资源的冻结版本号
     * @param mode 嵌入或绑定方式
     * @param component 当前处理的制品组件
     * @param metadata 随组件保存的元数据
     * @param payload 按需取得不可变内容的读取器
     * @param streamingWriter 可直接向输出流写入内容的回调，可为空
     * @return 可直接交给制品组装器的依赖项
     */
    static ArtifactDependency frozen(String key, String type, Long id, Integer version, String mode,
                                     DecisionArtifactPackage.Component component, Map<String, Object> metadata, java.util.function.Supplier<byte[]> payload,
                                     DecisionArtifactPackage.PayloadWriter streamingWriter) {
        return new ArtifactDependency(key, type, id, version, component.getPath(), component.getMediaType(),
                mode, component.digest(), metadata, payload, "MODEL".equals(type) ? component.size() : -1, streamingWriter);
    }

    /**
     * 将可移植元数据与内容关联到目标包，冻结模型沿用延迟读取方式。
     *
     * @param target 接收组件的决策制品包
     * @param portableMetadata 剔除本地专属信息后的组件元数据
     */
    public void addTo(DecisionArtifactPackage target, Map<String, Object> portableMetadata) {
        if (frozenModelSize >= 0) target.addDeferredModel(componentPath, mediaType, frozenModelSize, contentDigest, portableMetadata, payload, streamingWriter);
        else target.addComponent(componentPath, mediaType, payload.get(), portableMetadata, false);
    }

    /**
     * 在依赖闭包中定位和去重同一组件。
     *
     * @return 清单内的唯一组件标识
     */
    public String getComponentId() {
        return componentId;
    }

    /**
     * 决定导出时采用哪类资源处理规则。
     *
     * @return 依赖引用的资源类型
     */
    public String getResourceType() {
        return resourceType;
    }

    /**
     * 与资源类型一起用于校验引用及绑定关系。
     *
     * @return 被引用资源的稳定主键
     */
    public Long getResourceId() {
        return resourceId;
    }

    /**
     * 校验依赖快照时读取发布时选定的版本。
     *
     * @return 资源版本号，未指定时可为空
     */
    public Integer getVersion() {
        return version;
    }

    /**
     * 在制品内查找本依赖对应的内容。
     *
     * @return 归档中的组件相对路径
     */
    public String getComponentPath() {
        return componentPath;
    }

    /**
     * 为打包和下载提供组件内容类型。
     *
     * @return 清单声明的媒体类型
     */
    public String getMediaType() {
        return mediaType;
    }

    /**
     * 判断部署时是否还需选择目标资源。
     *
     * @return 当前组件的嵌入或绑定方式
     */
    public String getEmbeddingMode() {
        return embeddingMode;
    }

    /**
     * 比较依赖变更时直接使用登记的内容摘要。
     *
     * @return 构造依赖时记录的 SHA-256 摘要
     */
    public String getContentDigest() {
        return contentDigest;
    }

    /**
     * 调用方需要独立修改内容时按需读取并复制。
     *
     * @return 不会与内部内容共享的字节数组
     */
    public byte[] getContent() {
        return payload.get().clone();
    }

    /**
     * 打包前读取组件附带的类型与绑定信息。
     *
     * @return 不可修改的元数据映射
     */
    public Map<String, Object> getMetadata() {
        return metadata;
    }
}
