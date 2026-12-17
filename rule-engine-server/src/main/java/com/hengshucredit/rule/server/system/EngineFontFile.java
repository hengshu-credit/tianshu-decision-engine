package com.hengshucredit.rule.server.system;

import java.awt.Font;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 限制 OpenType 文件和子表读取范围。上传时逐个验证字体，浏览器取用时可从字体集合提取独立 SFNT 文件。 */
final class EngineFontFile {
    static final int MAX_BYTES = 32 * 1024 * 1024;
    /**
     * 描述一个可选字体样式，默认实例使用空轴坐标。
     *
     * @param name 样式名称
     * @param coordinates 四字符轴标签到设计坐标的映射
     */
    record Instance(String name, Map<String, Double> coordinates) {}
    /**
     * 表示字体文件中的一个子字体，供设置页选择。
     *
     * @param name 完整字体名称
     * @param instances 默认及命名样式列表
     */
    record Face(String name, List<Instance> instances) {}
    /**
     * 记录字体目录中的一个子表，用于检查边界和重新打包。
     *
     * @param tag 四字节表标签
     * @param offset 相对文件起点的字节偏移
     * @param length 读取区段的字节数
     */
    private record Table(String tag, int offset, int length) {}
    private final byte[] bytes;
    private final ByteBuffer data;
    private final List<Integer> offsets = new ArrayList<>();

    /**
     * 识别单字体或字体集合，逐个核对目录范围，集合最多允许 64 个子字体。
     *
     * @param bytes 完整的原始字体文件字节
     */
    EngineFontFile(byte[] bytes) {
        if (bytes.length < 12 || bytes.length > MAX_BYTES) throw invalid();
        this.bytes = bytes; data = ByteBuffer.wrap(bytes);
        if (data.getInt(0) == 0x74746366) {
            int count = integer(8);
            if (count < 1 || count > 64) throw invalid();
            range(12, count * 4);
            for (int i = 0; i < count; i++) offsets.add(integer(12 + i * 4));
        } else offsets.add(0);
        for (int offset : offsets) tables(offset);
    }

    /**
     * 解析名称表与可变字体轴，保留固定点数表示的样式坐标。
     *
     * @return 按文件顺序排列的子字体及实例
     */
    List<Face> faces() {
        List<Face> result = new ArrayList<>();
        for (int offset : offsets) {
            Map<String, Table> tables = tables(offset);
            Map<Integer, String> names = names(tables.get("name"));
            List<Instance> instances = new ArrayList<>();
            instances.add(new Instance("默认", Map.of()));
            Table variable = tables.get("fvar");
            if (variable != null) {
                rangeIn(variable, 0, 16);
                int p = variable.offset, start = ushort(p + 4), count = ushort(p + 8), size = ushort(p + 10);
                int n = ushort(p + 12), step = ushort(p + 14);
                if (count > 32 || n > 256 || size < 20 || step < 4 + count * 4) throw invalid();
                rangeIn(variable, start, count * size + n * step);
                List<String> tags = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    String tag = tag(p + start + i * size);
                    if (!tag.matches("[A-Za-z0-9 ]{4}")) throw invalid();
                    tags.add(tag);
                }
                for (int i = 0; i < n; i++) {
                    int q = p + start + count * size + i * step;
                    Map<String, Double> coordinates = new LinkedHashMap<>();
                    for (int j = 0; j < count; j++) coordinates.put(tags.get(j), data.getInt(q + 4 + j * 4) / 65536.0);
                    instances.add(new Instance(names.getOrDefault(ushort(q), "实例 " + (i + 1)), coordinates));
                }
            }
            result.add(new Face(names.getOrDefault(4, names.getOrDefault(1, "字体 " + (result.size() + 1))), instances));
        }
        return result;
    }

    /** 上传前同时检查元数据和各个子字体的 Java 字体加载结果，任一损坏均拒绝保存。 */
    void validate() {
        faces();
        for (int i = 0; i < offsets.size(); i++) {
            try { Font.createFont(Font.TRUETYPE_FONT, new ByteArrayInputStream(face(i))); }
            catch (java.awt.FontFormatException | java.io.IOException error) { throw invalid(); }
        }
    }

    /**
     * 提取独立子字体，必要时重排子表、丢弃失效的签名与损坏的可选 STAT 表并重算校验和。
     *
     * @param index 目标子字体的零基序号
     * @return 可交给浏览器加载的单字体字节
     */
    byte[] face(int index) {
        if (index < 0 || index >= offsets.size()) throw invalid();
        int offset = offsets.get(index);
        var tables = new ArrayList<>(tables(offset).values());
        boolean invalidStat = invalidStat(tables(offset).get("STAT"));
        if (data.getInt(0) != 0x74746366 && !invalidStat) return bytes.clone();
        // A malformed optional STAT table can prevent browsers loading otherwise valid outlines/fvar instances.
        tables.removeIf(table -> "DSIG".equals(table.tag) || invalidStat && "STAT".equals(table.tag));
        tables.sort(java.util.Comparator.comparing(Table::tag));
        int length = 12 + tables.size() * 16;
        for (Table table : tables) { length += (table.length + 3) & ~3; if (length > MAX_BYTES) throw invalid(); }
        byte[] output = new byte[length]; ByteBuffer out = ByteBuffer.wrap(output);
        out.putInt(data.getInt(offset)).putShort((short) tables.size());
        int power = Integer.highestOneBit(tables.size());
        out.putShort((short) (power * 16)).putShort((short) Integer.numberOfTrailingZeros(power)).putShort((short) (tables.size() * 16 - power * 16));
        int target = 12 + tables.size() * 16, head = -1;
        for (int i = 0; i < tables.size(); i++) {
            Table table = tables.get(i);
            System.arraycopy(bytes, table.offset, output, target, table.length);
            if ("head".equals(table.tag)) { if (table.length < 12) throw invalid(); head = target; out.putInt(head + 8, 0); }
            out.position(12 + i * 16);
            out.put(table.tag.getBytes(StandardCharsets.US_ASCII)).putInt(checksum(output, target, (table.length + 3) & ~3)).putInt(target).putInt(table.length);
            target += (table.length + 3) & ~3;
        }
        if (head < 0) throw invalid();
        out.putInt(head + 8, (int) (0xB1B0AFBAL - Integer.toUnsignedLong(checksum(output, 0, output.length))));
        return output;
    }

    /**
     * 核对可选样式表的轴索引与数据区间，判断是否需要在重打包时移除。
     *
     * @param table 待检查的STAT子表
     * @return 存在不合法的样式表时为真，缺少该表时为假
     */
    private boolean invalidStat(Table table) {
        if (table == null) return false;
        try {
            rangeIn(table, 0, 18);
            int p = table.offset, axes = ushort(p + 6), count = ushort(p + 12), values = integer(p + 14);
            rangeIn(table, integer(p + 8), axes * ushort(p + 4));
            rangeIn(table, values, count * 2);
            for (int i = 0; i < count; i++) {
                int relative = values + ushort(p + values + i * 2);
                rangeIn(table, relative, 4);
                int q = p + relative, format = ushort(q);
                if (format >= 1 && format <= 3) {
                    if (ushort(q + 2) >= axes) return true;
                } else if (format == 4) {
                    int n = ushort(q + 2); rangeIn(table, relative, 8 + n * 6);
                    for (int j = 0; j < n; j++) if (ushort(q + 8 + j * 6) >= axes) return true;
                }
            }
            return false;
        } catch (IllegalArgumentException error) { return true; }
    }

    /**
     * 以四字节为一组累计 SFNT 校验值。
     *
     * @param bytes 待校验的文件字节
     * @param offset 相对文件起点的字节偏移
     * @param length 包含对齐填充的字节数
     * @return 按32位整数累加的校验和
     */
    private static int checksum(byte[] bytes, int offset, int length) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes); int sum = 0;
        for (int i = offset; i < offset + length; i += 4) sum += buffer.getInt(i);
        return sum;
    }
    /**
     * 核对字体格式标识、表数量和各表的有效范围，拒绝重复表或缺少必要表的字体。
     *
     * @param offset 相对文件起点的字节偏移
     * @return 按标签索引的字体表目录
     */
    private Map<String, Table> tables(int offset) {
        range(offset, 12);
        int magic = data.getInt(offset);
        if (magic != 0x00010000 && magic != 0x4f54544f && magic != 0x74727565) throw invalid();
        int count = ushort(offset + 4);
        if (count < 1 || count > 256) throw invalid();
        range(offset + 12, count * 16);
        Map<String, Table> result = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            int p = offset + 12 + i * 16;
            Table table = new Table(tag(p), integer(p + 8), integer(p + 12)); range(table.offset, table.length);
            if (result.put(table.tag, table) != null) throw invalid();
        }
        if (!result.containsKey("name") || !result.containsKey("head") || !result.containsKey("cmap")) throw invalid();
        return result;
    }
    /**
     * 读取支持平台的 UTF-16BE 字体名称，同一标识优先采用简体中文版本。
     *
     * @param table 字体的name子表
     * @return 按名称编号组织的显示文本
     */
    private Map<Integer, String> names(Table table) {
        rangeIn(table, 0, 6);
        int p = table.offset, count = ushort(p + 2), strings = ushort(p + 4);
        rangeIn(table, 6, count * 12);
        Map<Integer, String> result = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            int q = p + 6 + i * 12, platform = ushort(q), language = ushort(q + 4);
            int id = ushort(q + 6), length = ushort(q + 8), start = strings + ushort(q + 10);
            rangeIn(table, start, length);
            if (platform != 0 && platform != 3) continue;
            String value = new String(bytes, p + start, length, StandardCharsets.UTF_16BE).replace("\u0000", "");
            if (!value.isBlank() && value.length() <= 256 && (!result.containsKey(id) || language == 0x804)) result.put(id, value);
        }
        return result;
    }
    /**
     * 读取可变数据前检查偏移和长度是否完整落在当前子表内。
     *
     * @param table 待检查的子表
     * @param offset 相对子表起点的字节偏移
     * @param length 读取区段的字节数
     */
    private void rangeIn(Table table, int offset, int length) { if (table == null || offset < 0 || length < 0 || offset > table.length - length) throw invalid(); }
    /**
     * 检查读取范围完全位于原始字节数组内，采用减法比较避免偏移相加溢出。
     *
     * @param offset 相对文件起点的字节偏移
     * @param length 读取区段的字节数
     */
    private void range(int offset, int length) { if (offset < 0 || length < 0 || offset > bytes.length - length) throw invalid(); }
    /**
     * 读取目录偏移或计数前检查范围，拒绝负数。
     *
     * @param offset 相对文件起点的字节偏移
     * @return 四字节非负整数
     */
    private int integer(int offset) { range(offset, 4); int value = data.getInt(offset); if (value < 0) throw invalid(); return value; }
    /**
     * 读取字体表中的无符号短整数字段。
     *
     * @param offset 相对文件起点的字节偏移
     * @return 扩展为整型的两字节无符号值
     */
    private int ushort(int offset) { range(offset, 2); return Short.toUnsignedInt(data.getShort(offset)); }
    /**
     * 读取表目录或可变轴标识。
     *
     * @param offset 相对文件起点的字节偏移
     * @return 四字符 ASCII 标签
     */
    private String tag(int offset) { range(offset, 4); return new String(bytes, offset, 4, StandardCharsets.US_ASCII); }
    /**
     * 为格式错误、越界和超限等情况统一提供上传提示。
     *
     * @return 包含支持格式和体积限制的异常
     */
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("字体无效或过大，请上传 32 MB 以内的 TTF、OTF、TTC 或 OTC 字体"); }
}
