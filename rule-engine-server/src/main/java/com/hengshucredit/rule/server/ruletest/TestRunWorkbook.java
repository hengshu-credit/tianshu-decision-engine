package com.hengshucredit.rule.server.ruletest;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.model.dto.ResolvedField;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.derived.HistoryFieldValues;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** 只按受控模板中的位置读取输入。输出和报告页永远不参与取值。 */
final class TestRunWorkbook {
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final String SHEET = "批量回溯";
    private static final String TEMPLATE = "测试模板";
    private static final String INVALID = "模板与所选目标、版本、模式或字段不符，请重新下载";
    private final TestRunRequest request;
    private final List<ResolvedField> columns;
    private final int inputs;
    private final boolean dynamic;
    private final String digest;

    TestRunWorkbook(TestRunRequest request, RuleTestSchema schema) {
        this.request = request;
        columns = new ArrayList<>(schema.getInputs());
        inputs = columns.size();
        dynamic = schema.getOutputs().isEmpty();
        if (dynamic) columns.add(TestRunDataService.field("result", "执行结果", "OBJECT", "RESULT"));
        else columns.addAll(schema.getOutputs());
        if (columns.size() > 16384) throw new IllegalArgumentException("超过 Excel 列数限制");
        var identity = java.util.Arrays.asList(request.targetType(), request.targetId(), request.projectId(),
                request.mode(), request.versionId(), schema.getExecutionIdentity(), inputs, columns);
        digest = Sha256Digests.text(json(identity));
    }

    private Map<Integer, String> groups() {
        Map<Integer, String> groups = new LinkedHashMap<>();
        int firstInput = request.offline() ? 2 : 0;
        if (request.offline()) groups.put(0, "系统字段");
        if (inputs > firstInput) groups.put(firstInput, "输入");
        groups.put(inputs, "输出");
        return groups;
    }

    private List<CellRangeAddress> merges() {
        List<CellRangeAddress> merges = new ArrayList<>();
        var starts = new ArrayList<>(groups().keySet());
        starts.add(columns.size());
        for (int i = 1; i < starts.size(); i++) {
            int left = starts.get(i - 1);
            int right = starts.get(i) - 1;
            if (left < right) merges.add(new CellRangeAddress(0, 0, left, right));
        }
        return merges;
    }

    byte[] write(List<RuleResult> results) {
        List<Map<String, Object>> rows = request.rows() == null ? List.of() : request.rows();
        if (rows.size() > TestRunDataService.MAX_ROWS) throw new IllegalArgumentException("模板最多支持 500 笔数据");
        try (XSSFWorkbook book = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            book.getProperties().getCustomProperties().addProperty(TEMPLATE, digest);
            Sheet sheet = book.createSheet(SHEET);
            sheet.createFreezePane(request.offline() ? 2 : 0, 3);
            CellStyle header = style(book, IndexedColors.LAVENDER);
            Font label = book.createFont();
            label.setBold(true);
            label.setColor(IndexedColors.DARK_BLUE.getIndex());
            header.setFont(label);
            header.setAlignment(HorizontalAlignment.CENTER);
            header.setBorderBottom(BorderStyle.THIN);
            header.setBottomBorderColor(IndexedColors.VIOLET.getIndex());
            CellStyle normal = style(book, IndexedColors.WHITE);
            CellStyle alternate = style(book, IndexedColors.LIGHT_CORNFLOWER_BLUE);
            for (int i = 0; i < 3; i++) sheet.createRow(i).setHeightInPoints(23);
            var groups = groups();
            for (int i = 0; i < columns.size(); i++) {
                ResolvedField f = columns.get(i);
                sheet.setColumnWidth(i, Math.min(60, Math.max(24, f.getScriptName().length() + 4)) * 256);
                sheet.setDefaultColumnStyle(i, normal);
                cell(sheet.getRow(0), i, groups.get(i), header);
                cell(sheet.getRow(1), i, f.getScriptName(), header);
                cell(sheet.getRow(2), i, display(f), header);
            }
            merges().forEach(sheet::addMergedRegion);
            if (request.offline()) highlightDuplicates(sheet);
            for (int i = 0; i < rows.size(); i++) {
                Row row = sheet.createRow(3 + i);
                var values = rows.get(i);
                Object result = i < results.size() ? results.get(i).getResult() : null;
                for (int j = 0; j < columns.size(); j++) {
                    String path = columns.get(j).getScriptName();
                    Object value = j < inputs ? HistoryFieldValues.read(values, path)
                            : dynamic ? result : HistoryFieldValues.read(result, path);
                    // 模型列空白表示未提供，可按条件补算。显式 null 必须阻止补算。
                    if (j < inputs && "MODEL".equals(columns.get(j).getSourceType())
                            && HistoryFieldValues.present(values, path) && value == null) value = "null";
                    cell(row, j, value, i % 2 == 0 ? normal : alternate);
                }
            }
            if (!results.isEmpty()) report(book, rows, results, header, normal);
            book.write(output);
            return output.toByteArray();
        } catch (IOException e) {
            throw new IllegalArgumentException("无法生成测试模板", e);
        }
    }

    private static void highlightDuplicates(Sheet sheet) {
        var rules = sheet.getSheetConditionalFormatting();
        var rule = rules.createConditionalFormattingRule("AND(B4<>\"\",SUMPRODUCT(--EXACT(B4,$B$4:$B$503))>1)");
        var pattern = rule.createPatternFormatting();
        pattern.setFillBackgroundColor(IndexedColors.ROSE.getIndex());
        pattern.setFillPattern(PatternFormatting.SOLID_FOREGROUND);
        rules.addConditionalFormatting(new CellRangeAddress[]{new CellRangeAddress(3, 502, 1, 1)}, rule);
    }

    private static String status(RuleResult result) {
        if (result.isSuccess()) return "成功";
        return switch (java.util.Objects.toString(result.getExecutionStatus(),"")) {
            case "QUEUED" -> "未执行";
            case "RUNNING","IN_PROGRESS" -> "执行中";
            case "INTERRUPTED" -> "已中断";
            case "WAITING_EXTERNAL" -> "等待外部结果";
            case "FAILED_RETRYABLE" -> "失败待重试";
            case "UNKNOWN" -> "状态待核实";
            case "CANCELLED" -> "已取消";
            case "NO_ROUTE" -> "未匹配分组";
            default -> "失败";
        };
    }

    private static boolean finished(RuleResult result) {
        return result.isSuccess() || switch (java.util.Objects.toString(result.getExecutionStatus(),"")) {
            case "QUEUED","RUNNING","IN_PROGRESS","INTERRUPTED","WAITING_EXTERNAL",
                 "FAILED_RETRYABLE","UNKNOWN","CANCELLED" -> false;
            default -> true;
        };
    }

    private void report(XSSFWorkbook book, List<Map<String, Object>> rows, List<RuleResult> results,
                               CellStyle header, CellStyle normal) {
        Sheet summary = book.createSheet("统计摘要");
        long success = results.stream().filter(RuleResult::isSuccess).count();
        long completed = results.stream().filter(TestRunWorkbook::finished).count();
        var totals = List.of("总笔数", "成功", "失败", "未完成", "已完成", "执行模式");
        var values = List.of(results.size(), success, completed - success, results.size() - completed,
                completed, request.offline() ? "离线回溯" : "生产调用");
        summary.setColumnWidth(0,20*256);
        summary.setColumnWidth(1,24*256);
        for (int i = 0; i < totals.size(); i++) {
            Row row = summary.createRow(i);
            cell(row, 0, totals.get(i), header);
            cell(row, 1, values.get(i), normal);
        }
        Sheet detail = book.createSheet("结果明细");
        detail.createFreezePane(0, 1);
        Row title = detail.createRow(0);
        var names = List.of("原始行号", request.offline() ? "create_time" : "首次执行时间", "trace_id", "执行状态", "耗时（毫秒）", "结果说明");
        for (int j = 0; j < names.size(); j++) {
            cell(title, j, names.get(j), header);
            detail.setColumnWidth(j, (j == 5 ? 64 : j == 2 ? 42 : 26) * 256);
        }
        for (int i = 0; i < results.size(); i++) {
            var source = rows.get(i);
            var result = results.get(i);
            Row row = detail.createRow(i + 1);
            cell(row, 0, i + 4, normal);
            cell(row, 1, source.get("create_time"), normal);
            cell(row, 2, source.getOrDefault("trace_id", result.getTraceId()), normal);
            cell(row, 3, status(result), normal);
            cell(row, 4, finished(result) && !"NO_ROUTE".equals(result.getExecutionStatus()) ? result.getExecuteTimeMs() : null, normal);
            cell(row, 5, result.getErrorMessage(), normal);
        }
    }

    private static String display(ResolvedField f) {
        return f.getLabel() == null || f.getLabel().isBlank() ? f.getScriptName() : f.getLabel();
    }

    private static CellStyle style(XSSFWorkbook book, IndexedColors color) {
        CellStyle style = book.createCellStyle();
        style.setFillForegroundColor(color.getIndex());
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        style.setDataFormat(book.createDataFormat().getFormat("@"));
        return style;
    }

    private static void cell(Row row, int index, Object value, CellStyle style) {
        Cell cell = row.createCell(index);
        cell.setCellStyle(style);
        if (value == null) return;
        String text = value instanceof String s ? s : json(value);
        if (text.length() > 32767) throw new IllegalArgumentException(cell.getAddress() + " 内容超过 Excel 单元格长度上限");
        cell.setCellValue(text);
    }

    private static String json(Object value) {
        try { return MAPPER.writeValueAsString(value); }
        catch (IOException invalid) { throw new IllegalArgumentException("无法序列化测试字段", invalid); }
    }

    List<Map<String, Object>> read(byte[] file) {
        if (file == null || file.length == 0 || file.length > TestRunDataService.MAX_FILE_BYTES) {
            throw new IllegalArgumentException("请上传不超过 10 MiB 的 XLSX 文件");
        }
        try {
            checkArchive(file);
            try (XSSFWorkbook book = new XSSFWorkbook(new ByteArrayInputStream(file))) {
                var property = book.getProperties().getCustomProperties().getProperty(TEMPLATE);
                Sheet sheet = book.getSheet(SHEET);
                if (property == null || !digest.equals(property.getLpwstr()) || sheet == null) {
                    throw new IllegalArgumentException(INVALID);
                }
                checkHeader(sheet);
                if (book.isMacroEnabled() || !book.getExternalLinksTable().isEmpty() || !sheet.getHyperlinkList().isEmpty()) {
                    throw new IllegalArgumentException("测试模板不允许宏或外部链接");
                }
                List<Map<String, Object>> rows = new ArrayList<>();
                for (Row row : sheet) {
                    if (row.getRowNum() < 3) continue;
                    if (row.getLastCellNum() > columns.size()) throw new IllegalArgumentException(INVALID);
                    Map<String, Object> values = new LinkedHashMap<>();
                    for (int j = 0; j < inputs; j++) {
                        Cell cell = row.getCell(j);
                        if (cell == null || cell.getCellType() == CellType.BLANK) continue;
                        var field = columns.get(j);
                        String address = cell.getAddress() + "（" + field.getScriptName() + "）";
                        String text = readText(cell, field, address);
                        if (text.isEmpty() && cell.getCellType() != CellType.STRING) continue;
                        Object value = "MODEL".equals(field.getSourceType()) && "null".equals(text)
                                ? null : convert(field, text, address);
                        TestRunDataService.put(values, field.getScriptName(), value);
                    }
                    if (!values.isEmpty()) rows.add(values);
                    if (rows.size() > TestRunDataService.MAX_ROWS) throw new IllegalArgumentException("批量测试最多支持 500 笔");
                }
                return rows;
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException("无法读取测试模板，请使用下载的 XLSX 文件", e);
        }
    }

    private void checkHeader(Sheet sheet) {
        var groups = groups();
        if (!sheet.getMergedRegions().containsAll(merges()) || sheet.getNumMergedRegions() != merges().size()) {
            throw new IllegalArgumentException(INVALID);
        }
        for (int i = 0; i < 3; i++) {
            Row row = sheet.getRow(i);
            if (row == null || row.getLastCellNum() > columns.size()) throw new IllegalArgumentException(INVALID);
            for (int j = 0; j < columns.size(); j++) {
                Cell cell = row.getCell(j);
                var field = columns.get(j);
                String expected = i == 0 ? groups.getOrDefault(j, "") : i == 1 ? field.getScriptName() : display(field);
                String actual = cell == null || cell.getCellType() == CellType.BLANK ? ""
                        : cell.getCellType() == CellType.STRING ? cell.getStringCellValue() : null;
                if (!expected.equals(actual)) {
                    throw new IllegalArgumentException(new CellReference(i, j).formatAsString() + " " + INVALID);
                }
            }
        }
    }

    private static void checkArchive(byte[] file) throws IOException {
        int total = 0;
        int parts = 0;
        byte[] buffer = new byte[8192];
        try (var zip = new ZipInputStream(new ByteArrayInputStream(file))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                String name = entry.getName().toLowerCase(Locale.ROOT);
                if (name.contains("vbaproject") || name.startsWith("xl/externallinks/") || name.startsWith("xl/embeddings/")) {
                    throw new IllegalArgumentException("测试模板不允许宏、嵌入对象或外部链接");
                }
                if (++parts > 1024) throw new IllegalArgumentException("测试文件结构过于复杂");
                for (int length; (length = zip.read(buffer)) > 0;) {
                    total += length;
                    if (total > 32 * 1024 * 1024) throw new IllegalArgumentException("测试文件解压后过大");
                }
            }
        }
    }

    private static String readText(Cell cell, ResolvedField field, String address) {
        if ("trace_id".equals(field.getScriptName()) && cell.getCellType() != CellType.STRING) {
            throw new IllegalArgumentException(address + " 必须按文本填写，避免丢失前导零或精度");
        }
        return switch (cell.getCellType()) {
            case STRING -> cell.getStringCellValue();
            case BOOLEAN -> String.valueOf(cell.getBooleanCellValue());
            case NUMERIC -> {
                if (DateUtil.isCellDateFormatted(cell)) yield TestRunDataService.TIME.format(cell.getLocalDateTimeCellValue());
                var number = BigDecimal.valueOf(cell.getNumericCellValue()).stripTrailingZeros();
                if (number.precision() - Math.min(0, number.scale()) > 15) {
                    throw new IllegalArgumentException(address + " 超过 Excel 数值精度，请按文本填写");
                }
                yield number.toPlainString();
            }
            default -> throw new IllegalArgumentException(address + " 不支持公式或错误值");
        };
    }

    static void checkValue(ResolvedField field, Object value, String address) {
        boolean valid = switch (type(field)) {
            case "ARRAY", "LIST", "VECTOR" -> value instanceof List<?>;
            case "OBJECT", "MAP" -> value instanceof Map<?, ?>;
            default -> !(value instanceof Map<?, ?> || value instanceof List<?>);
        };
        if (!valid) throw new IllegalArgumentException(address + " 应为 " + type(field));
        if (!(value instanceof Map<?, ?> || value instanceof List<?>)) convert(field, value.toString(), address);
    }

    private static String type(ResolvedField field) {
        return field.getValueType() == null ? "STRING" : field.getValueType().toUpperCase(Locale.ROOT);
    }

    private static Object convert(ResolvedField field, String value, String address) {
        try {
            return switch (type(field)) {
                case "INT", "INTEGER" -> Integer.valueOf(value);
                case "LONG" -> Long.valueOf(value);
                case "NUMBER", "DOUBLE", "DECIMAL", "FLOAT", "PROBABILITY" -> new BigDecimal(value);
                case "BOOLEAN", "BOOL" -> {
                    if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
                        throw new IllegalArgumentException();
                    }
                    yield Boolean.valueOf(value);
                }
                case "ARRAY", "LIST", "VECTOR", "OBJECT", "MAP" -> {
                    Object data = MAPPER.readValue(value, Object.class);
                    checkValue(field, data, address);
                    yield data;
                }
                default -> value;
            };
        } catch (IOException | IllegalArgumentException invalid) {
            throw new IllegalArgumentException(address + " 应为 " + type(field));
        }
    }
}
