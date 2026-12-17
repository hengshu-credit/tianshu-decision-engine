package com.hengshucredit.rule.server.service;

import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 以路径数组记录文件位置，与用户 JSON 的属性名完全隔离；恢复时仍履行 MultipartFile 契约。 */
final class ExecutionRequestSnapshot {
    /** 仅提供静态操作，禁止外部实例化。 */
    private ExecutionRequestSnapshot() {}

    /**
     * 封装订单请求快照使用的快照。
     *
     * @param params 本次调用的业务参数，键为字段原名
     * @param files 文件
     */
    record Snapshot(Map<String,Object> params, List<List<Object>> files) {
        /**
         * 记录当前处理进度，供中断后恢复。
         *
         * @return 包含{@code version}、{@code requestParams}、{@code requestFiles}字段的映射
         */
        Map<String,Object> checkpoint() {
            var result = new LinkedHashMap<String,Object>();
            result.put("version", 3);
            result.put("requestParams", params);
            if (!files.isEmpty()) result.put("requestFiles", files);
            return result;
        }
        /**
         * 提取用于比较幂等请求的原始参数。
         *
         * @return 无文件时为参数本身，有文件时包含文件路径信息
         */
        Object digestInput() { return files.isEmpty() ? params : checkpoint(); }
    }

    /**
     * 将请求参数与文件位置分开保存，以便跨进程恢复。调用入口见 {@code RuleIdempotencyService.begin}。
     *
     * @param params 本次调用的业务参数，键为字段原名
     * @return 快照
     */
    static Snapshot capture(Map<String,Object> params) {
        var files = new ArrayList<List<Object>>();
        Map<String,Object> result = params == null ? Map.of() : params;
        if (containsFile(result)) {
            @SuppressWarnings("unchecked")
            var copy = (Map<String,Object>) encode(result, new ArrayList<>(), files);
            result = copy;
        }
        return new Snapshot(result, files);
    }

    /**
     * 检查参数树中是否包含需要单独还原的上传文件。供 {@code capture} 使用。
     *
     * @param value 待处理的原值
     * @return 参数树中是否包含需要单独还原的上传文件
     */
    private static boolean containsFile(Object value) {
        if (value instanceof MultipartFile) return true;
        if (value instanceof Map<?,?> map) return map.values().stream().anyMatch(ExecutionRequestSnapshot::containsFile);
        if (value instanceof List<?> list) return list.stream().anyMatch(ExecutionRequestSnapshot::containsFile);
        return false;
    }

    /**
     * 递归编码请求中的文件和复合值。供 {@code capture} 使用。
     *
     * @param value 待处理的原值
     * @param path 路径片段集合
     * @param files 文件
     * @return 可写入检查点的值
     * @throws IllegalArgumentException 无法读取上传文件
     */
    private static Object encode(Object value, List<Object> path, List<List<Object>> files) {
        if (value instanceof MultipartFile file) {
            files.add(List.copyOf(path));
            try {
                var data = new LinkedHashMap<String,Object>();
                data.put("name", file.getName());
                data.put("filename", file.getOriginalFilename());
                data.put("type", file.getContentType());
                data.put("bytes", Base64.getEncoder().encodeToString(file.getBytes()));
                return data;
            } catch (IOException failure) { throw new IllegalArgumentException("无法读取上传文件", failure); }
        }
        if (value instanceof Map<?,?> map) {
            Map<String,Object> copy = new java.util.TreeMap<>();
            for (var entry : map.entrySet()) copy.put(String.valueOf(entry.getKey()), entry.getValue());
            copy.replaceAll((key, item) -> encodeChild(key, item, path, files));
            return copy;
        }
        if (value instanceof List<?> list) {
            var copy = new ArrayList<>();
            for (int i = 0; i < list.size(); i++) copy.add(encodeChild(i, list.get(i), path, files));
            return copy;
        }
        return value;
    }

    /**
     * 记录子节点所在路径并编码字段值。供 {@code encode} 使用。
     *
     * @param key 查找或写入时使用的键
     * @param value 待处理的原值
     * @param path 用于收集路径片段的集合，调用时原地追加
     * @param files 文件
     * @return 可写入检查点的值
     */
    private static Object encodeChild(Object key, Object value, List<Object> path, List<List<Object>> files) {
        path.add(key);
        Object stored = encode(value, path, files);
        path.remove(path.size()-1);
        return stored;
    }

    /**
     * 按记录的路径恢复文件上传参数。调用入口见 {@code RuleIdempotencyService.requestParams}。
     *
     * @param params 本次调用的业务参数，键为字段原名
     * @param files 文件
     * @return 还原上传文件后的请求参数
     */
    @SuppressWarnings("unchecked")
    static Map<String,Object> restore(Map<String,Object> params, List<?> files) {
        if (files == null) return params;
        for (Object location : files) {
            var path = (List<?>) location;
            Object parent = params;
            for (Object key : path.subList(0, path.size()-1))
                parent = key instanceof Number n ? ((List<?>) parent).get(n.intValue()) : ((Map<?,?>) parent).get(key);
            Object key = path.get(path.size()-1);
            if (key instanceof Number index) {
                var list = (List<Object>) parent;
                list.set(index.intValue(), file((Map<?,?>) list.get(index.intValue())));
            } else {
                var map = (Map<String,Object>) parent;
                map.put((String)key, file((Map<?,?>)map.get(key)));
            }
        }
        return params;
    }

    /**
     * 将快照内容包装为可供业务读取的上传文件。供 {@code restore} 使用。
     *
     * @param value 待解析的键值数据
     * @return 多段表单文件
     */
    private static MultipartFile file(Map<?,?> value) {
        return new StoredFile((String)value.get("name"), (String)value.get("filename"), (String)value.get("type"),
                Base64.getDecoder().decode((String)value.get("bytes")));
    }

    /**
     * 封装订单请求快照使用的已保存的文件。
     *
     * @param name 配置名称
     * @param filename 文件名
     * @param type 用于选择处理分支的类型
     * @param bytes 原始字节序列
     */
    private record StoredFile(String name, String filename, String type, byte[] bytes) implements MultipartFile {
        /**
         * 读取名称。
         *
         * @return 上传字段名
         */
        public String getName() { return name; }
        /**
         * 读取原始文件名。
         *
         * @return 原始文件名
         */
        public String getOriginalFilename() { return filename; }
        /**
         * 读取媒体类型。
         *
         * @return 媒体类型
         */
        public String getContentType() { return type; }
        /**
         * 检查当前内容是否为空。
         *
         * @return 当前内容是否为空
         */
        public boolean isEmpty() { return bytes.length == 0; }
        /**
         * 读取大小。
         *
         * @return 文件大小，单位为字节
         */
        public long getSize() { return bytes.length; }
        /**
         * 读取字节。
         *
         * @return 原始字节序列
         */
        public byte[] getBytes() { return bytes.clone(); }
        /**
         * 读取输入流。
         *
         * @return 输入流
         */
        public InputStream getInputStream() { return new ByteArrayInputStream(bytes); }
        /**
         * 将保存的文件内容写入指定目标。
         *
         * @param destination 目标
         * @throws IOException 写出已恢复的文件失败
         */
        public void transferTo(File destination) throws IOException { Files.write(destination.toPath(), bytes); }
    }
}
