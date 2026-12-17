package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.artifact.CanonicalJson;
import java.util.List;
import java.util.Map;

/**
 * 离线迁移清单，不包含执行记录和名单记录。
 *
 * @param roots 用户选定的起始资源键
 * @param resources 随包资源及其依赖描述
 * @param warnings 导出时记录的环境或依赖提示
 */
public record TransferBundle(List<String> roots, List<Resource> resources, List<String> warnings) {
    /**
     * 复制起点、资源和提示列表，固定本次离线包的清单内容。
     *
     * @param roots 导出起点
     * @param resources 本次选择的迁移资源
     * @param warnings 随包携带的导出警告
     */
    public TransferBundle {
        roots = List.copyOf(roots);
        resources = List.copyOf(resources);
        warnings = List.copyOf(warnings);
    }

    /**
     * 复制可编辑配置，将大体积模型正文从 JSON 往返转换中分离。
     *
     * @param value 原始业务配置
     * @return 独立的配置映射，原模型内容保留
     */
    static Map<String, Object> copyConfiguration(Map<String, Object> value) {
        Map<String, Object> metadata = new java.util.LinkedHashMap<>(value);
        Object model = metadata.remove("modelContent");
        Map<String, Object> result = CanonicalJson.readMap(CanonicalJson.write(metadata));
        if (value.containsKey("modelContent")) result.put("modelContent", model);
        return result;
    }

    /**
     * 一项可跨环境迁移的配置，保留普通引用、固定版本及附属设置，导入时由目标端重新确定实际身份。
     *
     * @param key 包含资源类型与源主键的迁移键
     * @param configuration 不应含源端凭据的业务配置
     * @param references 配置中的资源关联位置
     * @param requiredEnvironmentFields 需要在目标端核对的环境配置
     * @param versionReferences 显式指定的版本引用清单
     * @param pageSettings 随资源迁移的鉴权配置、场景或固定用例
     * @param fixedBusinessVersion 该项所表示的固定业务版本号，可为空
     * @param latestResourceKey 历史版本对应的当前资源键，可为空
     */
    public record Resource(String key, Map<String, Object> configuration, List<Reference> references,
                           List<String> requiredEnvironmentFields, List<Map<String, Object>> versionReferences,
                           List<Map<String,Object>> pageSettings, @com.fasterxml.jackson.annotation.JsonIgnore Integer fixedBusinessVersion,
                           @com.fasterxml.jackson.annotation.JsonIgnore String latestResourceKey) {
        /**
         * 构造携带固定业务版本号、尚未关联当前版本的资源项。
         *
         * @param key 包含资源类型与源主键的迁移键
         * @param configuration 待迁移的业务配置
         * @param references 源配置中的引用关系
         * @param requiredEnvironmentFields 目标环境需核实的配置项
         * @param versionReferences 固定版本引用描述
         * @param pageSettings 资源附带的页面配置
         * @param fixedBusinessVersion 归档资源的固定业务版本号
         */
        public Resource(String key, Map<String,Object> configuration, List<Reference> references,
                        List<String> requiredEnvironmentFields, List<Map<String,Object>> versionReferences,
                        List<Map<String,Object>> pageSettings, Integer fixedBusinessVersion) {
            this(key, configuration, references, requiredEnvironmentFields, versionReferences, pageSettings, fixedBusinessVersion, null);
        }
        /**
         * 将附属页面设置和版本关系随当前资源一并保存。
         *
         * @param key 包含资源类型与源主键的迁移键
         * @param configuration 待迁移的业务配置
         * @param references 源配置中的引用关系
         * @param requiredEnvironmentFields 目标环境需核实的配置项
         * @param versionReferences 固定版本引用描述
         * @param pageSettings 资源附带的页面配置
         */
        public Resource(String key, Map<String,Object> configuration, List<Reference> references,
                        List<String> requiredEnvironmentFields, List<Map<String,Object>> versionReferences, List<Map<String,Object>> pageSettings) {
            this(key, configuration, references, requiredEnvironmentFields, versionReferences, pageSettings, null);
        }
        /**
         * 构造包含固定引用但未附带页面配置的资源项。
         *
         * @param key 包含资源类型与源主键的迁移键
         * @param configuration 待迁移的业务配置
         * @param references 源配置中的引用关系
         * @param requiredEnvironmentFields 目标环境需核实的配置项
         * @param versionReferences 固定版本引用描述
         */
        public Resource(String key, Map<String,Object> configuration, List<Reference> references,
                        List<String> requiredEnvironmentFields, List<Map<String,Object>> versionReferences) {
            this(key, configuration, references, requiredEnvironmentFields, versionReferences, List.of());
        }
        /**
         * 兼容仅声明普通资源依赖及环境要求的旧资源清单。
         *
         * @param key 包含资源类型与源主键的迁移键
         * @param configuration 待迁移的业务配置
         * @param references 源配置中的引用关系
         * @param requiredEnvironmentFields 目标环境需核实的配置项
         */
        public Resource(String key, Map<String, Object> configuration, List<Reference> references, List<String> requiredEnvironmentFields) {
            this(key, configuration, references, requiredEnvironmentFields, List.of());
        }
        /**
         * 校验资源键并复制配置与引用信息，区分历史业务版本及其所属的当前资源。
         *
         * @param key 包含资源类型与源主键的迁移键
         * @param configuration 待迁移的业务配置
         * @param references 源配置中的引用关系
         * @param requiredEnvironmentFields 目标环境需核实的配置项
         * @param versionReferences 固定版本引用描述
         * @param pageSettings 资源附带的页面配置
         * @param fixedBusinessVersion 归档资源的固定业务版本号
         * @param latestResourceKey 同一资源当前版本在包中的键
         */
        public Resource {
            TransferKey.parse(key);
            configuration = copyConfiguration(configuration);
            pageSettings = pageSettings == null ? List.of() : List.copyOf(pageSettings);
            references = List.copyOf(references);
            requiredEnvironmentFields = List.copyOf(requiredEnvironmentFields);
            versionReferences = versionReferences == null ? List.of() : versionReferences.stream()
                    .map(value -> CanonicalJson.readMap(CanonicalJson.write(value))).toList();
        }
    }

    /**
     * 描述一处需要改写的上游关联。路径使用 JSON Pointer，{@code @json} 表示进入序列化的 JSON 字符串。
     *
     * @param path 源配置中的引用位置
     * @param targetKey 被引用资源的包内键
     * @param childPath 上游聚合对象中子项主键的位置
     * @param external 是否需在导入时另行选择目标资源
     * @param targetCode 上游原始编码，用于展示
     * @param targetName 上游名称，用于展示
     */
    public record Reference(String path, String targetKey, String childPath,
                            boolean external, String targetCode, String targetName) {
        /**
         * 构造包内资源关联，可选地定位到上游子字段。
         *
         * @param path 配置字段路径
         * @param targetKey 被引用的源资源键
         * @param childPath 目标资源内部的子字段路径
         */
        public Reference(String path, String targetKey, String childPath) {
            this(path, targetKey, childPath, false, null, null);
        }

        /**
         * 校验引用主路径及可选子路径，并保留外部目标的展示信息。
         *
         * @param path 配置字段路径
         * @param targetKey 被引用的源资源键
         * @param childPath 目标资源内部的子字段路径
         * @param external 是否需在目标环境另行绑定
         * @param targetCode 上游展示编码
         * @param targetName 上游展示名称
         */
        public Reference {
            if (path == null || !path.startsWith("/")) throw new IllegalArgumentException("迁移引用路径无效");
            TransferKey.parse(targetKey);
            if (childPath != null && !childPath.startsWith("/")) throw new IllegalArgumentException("迁移子资源路径无效");
        }

        /**
         * 将未随包导出的上游标为外部依赖，保留原始引用位置。
         *
         * @return 需在目标环境补绑的引用
         */
        public Reference asExternal() {
            return new Reference(path, targetKey, childPath, true, targetCode, targetName);
        }
    }
}
