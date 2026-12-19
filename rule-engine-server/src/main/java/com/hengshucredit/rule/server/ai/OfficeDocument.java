package com.hengshucredit.rule.server.ai;

import java.awt.Color;
import java.awt.geom.Rectangle2D;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipInputStream;

import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;

/** AI 仅提供标题、段落和表格数据。首次创建 Office 底稿后由 Univer 编辑、导出。 */
final class OfficeDocument {
    private OfficeDocument() {}
    private static final Map<String,String> PARTS = Map.of(
            "docx", "word/document.xml", "xlsx", "xl/workbook.xml", "pptx", "ppt/presentation.xml");
    private static final Pattern UNSAFE = Pattern.compile("(?i)TargetMode\\s*=\\s*['\"]External|<!DOCTYPE|<!ENTITY");
    private static final Pattern NUMBER = Pattern.compile("-?(0|[1-9][0-9]{0,13})(\\.[0-9]{1,12})?%?");
    record Block(String type, String text, List<List<String>> rows) {
        boolean table() { return "table".equals(type); }
        boolean heading() { return "heading".equals(type); }
    }
    record Draft(String title, String format, List<Block> blocks) {}

    static String format(String name) {
        if (name == null || !name.contains(".")) throw new IllegalArgumentException("缺少 Office 文件后缀");
        String value = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        if (!PARTS.containsKey(value)) throw new IllegalArgumentException("请使用 XLSX、DOCX 或 PPTX");
        return value;
    }

    /** 在 Office 解析器接收前按解压实际字节限流。拒绝可执行内容和外链。 */
    static void validate(String format, byte[] bytes) {
        validate(format, bytes, AiFiles.MAX_BYTES);
    }

    static void validate(String format, byte[] bytes, int maxBytes) {
        int limit = OfficePolicy.maxBytes(maxBytes);
        if (bytes.length == 0 || bytes.length > limit || !PARTS.containsKey(format))
            throw new IllegalArgumentException("Office 文件为空、格式不支持或超过 " + limit / (1 << 20) + " MiB");
        var names = new HashSet<String>();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            int remaining = 48 << 20;
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                String name = entry.getName().toLowerCase(Locale.ROOT);
                if (names.size() >= 2500 || !names.add(name) || name.contains("..") || name.contains("\\")
                        || name.startsWith("/") || name.contains("vbaproject") || name.contains("/embeddings/")
                        || name.contains("/activex/") || name.contains("/externallinks/"))
                    throw new IllegalArgumentException("文档含宏、嵌入对象、外链或异常包结构");
                int entryLimit = Math.min(remaining, 16 << 20);
                byte[] data = zip.readNBytes(entryLimit + 1);
                if (data.length > entryLimit) throw new IllegalArgumentException("解压后的 Office 内容过大");
                remaining -= data.length;
                if (name.endsWith(".rels") || name.endsWith(".xml")) {
                    String xml = new String(data, StandardCharsets.UTF_8);
                    if (xml.indexOf(0) >= 0 || UNSAFE.matcher(xml).find() || xml.contains("macroEnabled"))
                        throw new IllegalArgumentException("文档含外部引用、宏或不支持的 XML");
                }
            }
            if (names.contains("[content_types].xml") && names.contains(PARTS.get(format))) return;
        } catch (IOException invalid) {
            throw new IllegalArgumentException("无法读取 Office 文件，请检查文件是否损坏或加密");
        }
        throw new IllegalArgumentException("Office 文件内容与所选格式不匹配");
    }

    static byte[] create(Draft draft) throws IOException {
        if (draft == null || draft.format == null || !PARTS.containsKey(draft.format)
                || draft.title == null || draft.title.isBlank() || draft.title.length() > 100
                || draft.blocks == null || draft.blocks.size() > 600)
            throw new IllegalArgumentException("请检查文档标题、格式和内容长度");
        int total = 0, cells = 0;
        for (var b : draft.blocks) {
            if (b == null) throw new IllegalArgumentException("文档内容为空");
            if (b.table()) {
                if (b.rows == null || b.rows.isEmpty() || b.rows.size() > 3000)
                    throw new IllegalArgumentException("请将表格拆分到 3000 行以内");
                int widest = 0;
                for (var row : b.rows) {
                    if (row == null || row.isEmpty() || row.size() > 100)
                        throw new IllegalArgumentException("表格列数应为 1 至 100");
                    widest = Math.max(widest, row.size());
                    for (var value : row) {
                        if (value == null || value.length() > 32000) throw new IllegalArgumentException("表格单元格无效或过长");
                        total += value.length();
                    }
                }
                cells += widest * b.rows.size();
            } else {
                if (b.text == null || b.text.length() > 32000) throw new IllegalArgumentException("段落为空或过长");
                total += b.text.length();
            }
            if (total > 120000 || cells > ("docx".equals(draft.format) ? 2500 : 30000))
                throw new IllegalArgumentException("文档过大，请分批生成");
        }
        var out = new ByteArrayOutputStream();
        switch (draft.format) {
            case "xlsx" -> workbook(draft, out);
            case "docx" -> document(draft, out);
            case "pptx" -> slides(draft, out);
            default -> throw new IllegalArgumentException("不支持的格式");
        }
        return out.toByteArray();
    }

    private static void workbook(Draft draft, ByteArrayOutputStream out) throws IOException {
        try (var book = new XSSFWorkbook()) {
            var sheet = book.createSheet("数据");
            var font = book.createFont();
            font.setColor(IndexedColors.WHITE.getIndex());
            font.setBold(true);
            var header = book.createCellStyle();
            header.setFillForegroundColor(IndexedColors.DARK_BLUE.getIndex());
            header.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            header.setFont(font);
            var pct = book.createCellStyle();
            pct.setDataFormat(book.createDataFormat().getFormat("0.00%"));
            int index = 0;
            for (var block : draft.blocks) {
                var rows = block.table() ? block.rows : List.of(List.of(block.text));
                int n = 0;
                for (var values : rows) {
                    var row = sheet.createRow(index++);
                    boolean heading = block.heading() || (block.table() && n++ == 0);
                    row.setHeightInPoints(heading ? 24 : 20);
                    for (int i = 0; i < values.size(); i++) {
                        var value = values.get(i);
                        var cell = row.createCell(i);
                        if (!heading && NUMBER.matcher(value).matches() && value.length() <= 15) {
                            boolean percent = value.endsWith("%");
                            cell.setCellValue(Double.parseDouble(value.replace("%", "")) / (percent ? 100 : 1));
                            if (percent) cell.setCellStyle(pct);
                        } else {
                            // 来自回答的字符串一律按字面量写入，不将用户输入升级为公式。
                            cell.setCellValue(value);
                        }
                        if (heading) cell.setCellStyle(header);
                        int width = Math.max(18, Math.min(54, value.length() * 2 + 4));
                        sheet.setColumnWidth(i, Math.max(sheet.getColumnWidth(i), width * 256));
                    }
                }
                if (block.table()) index++;
            }
            if (!draft.blocks.isEmpty() && draft.blocks.get(0).table()) sheet.createFreezePane(0, 1);
            book.write(out);
        }
    }

    private static void document(Draft draft, ByteArrayOutputStream out) throws IOException {
        try (var doc = new XWPFDocument()) {
            if (!draft.blocks.isEmpty() && !draft.blocks.get(0).heading()) paragraph(doc, draft.title, true);
            for (var b : draft.blocks) {
                if (!b.table()) { paragraph(doc, b.text, b.heading()); continue; }
                int width = b.rows.stream().mapToInt(List::size).max().orElseThrow();
                var table = doc.createTable(b.rows.size(), width);
                table.setWidth("100%");
                for (int i = 0; i < b.rows.size(); i++) {
                    var values = b.rows.get(i);
                    for (int j = 0; j < values.size(); j++) {
                        var cell = table.getRow(i).getCell(j);
                        if (i == 0) cell.setColor("E2E8FE");
                        var run = cell.getParagraphs().get(0).createRun();
                        run.setBold(i == 0);
                        run.setText(values.get(j));
                    }
                }
            }
            if (doc.getParagraphs().isEmpty()) doc.createParagraph();
            doc.write(out);
        }
    }

    private static void paragraph(XWPFDocument doc, String value, boolean title) {
        var p = doc.createParagraph();
        p.setSpacingAfter(150);
        var run = p.createRun();
        run.setFontFamily("Microsoft YaHei");
        run.setFontSize(title ? 18 : 11);
        run.setColor(title ? "233E96" : "213044");
        run.setBold(title);
        boolean first = true;
        for (String line : value.split("\\R")) {
            if (!first) run.addBreak();
            first = false;
            run.setText(line);
        }
    }

    private static void slides(Draft draft, ByteArrayOutputStream out) throws IOException {
        try (var deck = new XMLSlideShow()) {
            deck.setPageSize(new java.awt.Dimension(960, 540));
            String heading = draft.title;
            List<String> lines = new ArrayList<>();
            for (var b : draft.blocks) {
                if (b.heading()) {
                    if (!lines.isEmpty()) slide(deck, heading, lines);
                    lines.clear();
                    heading = b.text;
                    continue;
                }
                var source = b.table() ? b.rows.stream().map(row -> String.join("   ·   ", row)).toList() : List.of(b.text);
                for (var text : source) {
                    for (var line : text.split("\\R")) {
                        for (int offset = 0; offset < line.length(); offset += 38) {
                            if (lines.size() == 6) {
                                slide(deck, heading, lines);
                                lines.clear();
                            }
                            lines.add(line.substring(offset, Math.min(offset + 38, line.length())));
                        }
                    }
                }
            }
            if (!lines.isEmpty() || deck.getSlides().isEmpty()) slide(deck, heading, lines);
            deck.write(out);
        }
    }

    private static void slide(XMLSlideShow deck, String heading, List<String> lines) {
        if (deck.getSlides().size() >= 80 || heading.length() > 54)
            throw new IllegalArgumentException("请将 PPT 拆分为 80 页以内，单页标题不超过 54 字");
        var page = deck.createSlide();
        textBox(page, "TIANSHU     /     " + (deck.getSlides().size() < 10 ? "0" : "") + deck.getSlides().size(), 40, 56, 14, "5267C8");
        textBox(page, heading, 87, 84, heading.length() > 28 ? 23 : 30, "152A55");
        for (int i = 0; i < lines.size(); i++) textBox(page, lines.get(i), 185 + i * 50, 48, 19, "263652");
    }

    private static void textBox(XSLFSlide slide, String text, int top, int height, int size, String color) {
        var box = slide.createTextBox();
        box.setAnchor(new Rectangle2D.Double(56, top, 848, height));
        var run = box.setText(text);
        run.setFontFamily("Microsoft YaHei");
        run.setFontSize((double)size);
        run.setBold(size != 19);
        run.setFontColor(Color.decode("#" + color));
    }
}
