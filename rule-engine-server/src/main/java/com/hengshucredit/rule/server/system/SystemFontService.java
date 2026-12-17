package com.hengshucredit.rule.server.system;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 管理品牌字体上传、子字体元数据查询和邮件使用的字体资源，按来源检查字体族与可变轴选择。 */
@Service
public class SystemFontService {
    public static final Map<String, Object> DEFAULT = Map.of("source", "DEFAULT", "family", "", "assetId", "", "face", 0, "instance", 0);
    private final JdbcTemplate jdbc;
    private final Map<String, java.util.List<EngineFontFile.Face>> metadata = new LinkedHashMap<>();
    /**
     * 注入系统资源表的字体读写入口。
     *
     * @param jdbc 查询和写入业务库的JDBC模板
     */
    public SystemFontService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /**
     * 逐子字体验证原件后保存到系统资源库。
     *
     * @param bytes 上传字体的完整字节
     * @param actor 当前操作者名
     * @return 新资源标识及可选字体列表
     */
    public Map<String, Object> upload(byte[] bytes, String actor) {
        EngineFontFile font = new EngineFontFile(bytes); font.validate();
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO rule_system_asset (id, content_type, content, create_by) VALUES (?, 'font/sfnt', ?, ?)", id, bytes, actor);
        return Map.of("id", id, "faces", faces(id));
    }
    /**
     * 设置页重新打开已上传的字体时读取可选项。
     *
     * @param id 已上传的字体资源标识
     * @return 资源标识与子字体样式
     */
    public Map<String, Object> metadata(String id) { return Map.of("id", id, "faces", faces(id)); }
    /**
     * 按不可变资源标识复用子字体描述，缓存最多 32 项且不持有原始字体文件。
     *
     * @param id 已上传的字体资源标识
     * @return 文件中的子字体及可变实例
     */
    private synchronized java.util.List<EngineFontFile.Face> faces(String id) {
        // Immutable asset IDs; keep only small metadata, never the uploaded binary, in this bounded cache.
        if (!metadata.containsKey(id)) {
            var value = load(id).faces();
            if (metadata.size() >= 32) metadata.remove(metadata.keySet().iterator().next());
            metadata.put(id, value);
        }
        return metadata.get(id);
    }
    /**
     * 为预览或正式使用提取选中的独立字体文件。
     *
     * @param id 已上传的字体资源标识
     * @param face 从零开始的子字体下标
     * @return 可直接加载的 SFNT 字节
     */
    public byte[] face(String id, int face) { return load(id).face(face); }
    /**
     * 按标识和字体媒体类型读取资源，排除其他品牌附件。
     *
     * @param id 已上传的字体资源标识
     * @return 已经过目录结构检查的字体读取器
     */
    private EngineFontFile load(String id) {
        var rows = jdbc.query("SELECT content FROM rule_system_asset WHERE id = ? AND content_type = 'font/sfnt'", (rs, index) -> rs.getBytes(1), id);
        if (rows.isEmpty()) throw new IllegalArgumentException("字体资源不存在，请重新上传");
        return new EngineFontFile(rows.get(0));
    }
    /**
     * 将品牌选择解析为可随邮件发送的字体，本机来源仍附带默认字体作为后备。
     *
     * @param raw 保存的引擎字体配置
     * @return 邮件字体名称、样式轴及内嵌资源
     */
    EngineMailFont mailFont(Object raw) {
        var font = resolve(raw);
        var fallback = EngineMailFont.engineDefault();
        if ("LOCAL".equals(font.get("source"))) {
            return new EngineMailFont((String) font.get("family"), "normal", fallback.file(), fallback.mimeType());
        }
        if ("UPLOAD".equals(font.get("source"))) {
            String id = (String) font.get("assetId");
            int index = ((Number) font.get("face")).intValue();
            return new EngineMailFont(faces(id).get(index).name(), EngineMailFont.axes((Map<?, ?>) font.get("coordinates")),
                    new org.springframework.core.io.ByteArrayResource(face(id, index)), "font/sfnt");
        }
        return fallback;
    }

    /**
     * 复核字体来源与资源标识、字体族和实例下标是否一致，按实际实例补全坐标。
     *
     * @param raw 保存的引擎字体配置
     * @return 可用于渲染的字体配置映射
     */
    public Map<String, Object> resolve(Object raw) {
        if (!(raw instanceof Map<?, ?> value) || !value.keySet().equals(DEFAULT.keySet())) throw new IllegalArgumentException("字体配置无效");
        if (!(value.get("source") instanceof String source) || !Set.of("DEFAULT", "LOCAL", "UPLOAD").contains(source)
                || !(value.get("family") instanceof String family) || family.length() > 256 || family.chars().anyMatch(Character::isISOControl)
                || !(value.get("assetId") instanceof String assetId)) throw new IllegalArgumentException("字体配置无效");
        long face = SystemSettingsService.number(value.get("face"), "子字体"), instance = SystemSettingsService.number(value.get("instance"), "字体样式");
        Map<String, Object> result = new LinkedHashMap<>();
        DEFAULT.keySet().forEach(key -> result.put(key, value.get(key)));
        if (source.equals("UPLOAD")) {
            if (!assetId.matches("[a-f0-9-]{36}") || !family.isEmpty()) throw new IllegalArgumentException("字体资源引用无效");
            var faces = faces(assetId);
            if (face >= faces.size() || instance >= faces.get((int) face).instances().size()) throw new IllegalArgumentException("请选择有效的子字体和样式");
            result.put("coordinates", faces.get((int) face).instances().get((int) instance).coordinates());
        } else {
            if (!assetId.isEmpty() || face != 0 || instance != 0 || (source.equals("LOCAL") ? family.isBlank() : !family.isEmpty())) throw new IllegalArgumentException("字体来源与配置不一致");
            result.put("coordinates", Map.of());
        }
        return result;
    }
}
