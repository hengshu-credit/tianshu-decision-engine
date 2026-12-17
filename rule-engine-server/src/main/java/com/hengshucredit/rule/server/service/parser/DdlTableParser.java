package com.hengshucredit.rule.server.service.parser;

import com.hengshucredit.rule.model.dto.ParsedField;
import com.hengshucredit.rule.model.dto.ParsedObject;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从 MySQL / OceanBase 等风格的 {@code CREATE TABLE} DDL 解析数据对象与字段。
 * <p>列展示名取自 {@code COMMENT '...'}；无 COMMENT 时用列名。类型映射为规则引擎的 STRING/NUMBER/DATE/BOOLEAN。</p>
 * <p>按括号和字符串之外的逗号切分列定义，约束与索引不生成字段。</p>
 */
@Component
public class DdlTableParser {

    private static final Pattern CREATE_TABLE_HEAD = Pattern.compile(
            "(?is)CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(?:`([^`]+)`|(\\w+))\\s*\\(");

    private static final Pattern COLUMN_START = Pattern.compile(
            "^\\s*`?(\\w+)`?\\s+(\\w+)(\\([^)]*\\))?",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern COMMENT_CLAUSE = Pattern.compile(
            "COMMENT\\s+'((?:[^'\\\\]|'')*)'",
            Pattern.CASE_INSENSITIVE);

    /**
     * 解析脚本中出现的所有 {@code CREATE TABLE}，每个表对应一个 {@link ParsedObject}。
     *
     * @param ddlSource DDL来源
     * @return 已解析的对象列表
     */
    public List<ParsedObject> parseCreateTables(String ddlSource) {
        List<ParsedObject> out = new ArrayList<>();
        if (ddlSource == null || ddlSource.trim().isEmpty()) {
            return out;
        }
        Matcher head = CREATE_TABLE_HEAD.matcher(ddlSource);
        int searchFrom = 0;
        while (head.find(searchFrom)) {
            String tableName = firstNonNull(head.group(1), head.group(2));
            int bodyStart = head.end();
            int bodyEnd = indexOfMatchingCloseParen(ddlSource, bodyStart);
            if (bodyEnd < 0) {
                throw new IllegalArgumentException("建表语句括号未闭合：" + tableName);
            }
            String body = ddlSource.substring(bodyStart, bodyEnd);
            ParsedObject po = buildParsedObject(tableName, body);
            if (!po.getFields().isEmpty()) {
                out.add(po);
            }
            searchFrom = bodyEnd + 1;
        }
        return out;
    }

    /**
     * 将表体（括号内文本）按列扫描，支持一行多列与跨行定义。
     *
     * @param rawTableName 原始表名
     * @param innerBody 内部请求体
     * @return 已解析的对象
     */
    private ParsedObject buildParsedObject(String rawTableName, String innerBody) {
        ParsedObject obj = new ParsedObject();
        String table = rawTableName == null ? "Unknown" : rawTableName.trim();
        String objectCode = tableNameToPascalCode(table);
        obj.setObjectCode(objectCode);
        obj.setObjectLabel(objectCode);
        obj.setScriptName(objectCode);

        for (String raw : splitColumns(innerBody)) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            line = line.replaceFirst(",\\s*$", "");
            if (line.isEmpty()) {
                continue;
            }
            if (isConstraintOrIndexLine(line)) {
                continue;
            }
            ParsedField field = tryParseColumnLine(line);
            if (field == null) throw new IllegalArgumentException("无法识别表 [" + table + "] 的列定义：" + line);
            obj.getFields().add(field);
        }
        return obj;
    }

    /**
     * 按DDL层级拆分列定义，保留类型内部的逗号。供 {@code buildParsedObject} 使用。
     *
     * @param body 请求内容
     * @return 按声明顺序拆出的字段定义
     */
    private List<String> splitColumns(String body) {
        List<String> columns = new ArrayList<>();
        int start = 0;
        int depth = 0;
        char quote = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (quote != 0) {
                if (c == '\\' && i + 1 < body.length()) i++;
                else if (c == quote) {
                    if (i + 1 < body.length() && body.charAt(i + 1) == quote) i++;
                    else quote = 0;
                }
            } else if (c == '\'' || c == '"' || c == '`') quote = c;
            else if (c == '(') depth++;
            else if (c == ')') depth--;
            else if (c == ',' && depth == 0) {
                columns.add(body.substring(start, i));
                start = i + 1;
            }
        }
        columns.add(body.substring(start));
        return columns;
    }

    /**
     * 直接使用原表名作为数据对象编码，不做任何转换（铁律三）。
     *
     * @param table 目标表
     * @return 表名转为Pascal编码
     */
    private String tableNameToPascalCode(String table) {
        String t = table == null ? null : table.replace('`', ' ').trim();
        if (t == null || t.isEmpty()) {
            return "Unknown";
        }
        return t;
    }

    /**
     * 判断是否为表级约束或索引定义行（非列定义）。
     *
     * @param line 当前处理的文本行
     * @return 是否为约束或索引行
     */
    private boolean isConstraintOrIndexLine(String line) {
        String u = line.toUpperCase(Locale.ROOT);
        return u.startsWith("PRIMARY KEY")
                || u.startsWith("UNIQUE KEY")
                || u.startsWith("UNIQUE INDEX")
                || u.startsWith("KEY ")
                || u.startsWith("INDEX ")
                || u.startsWith("CONSTRAINT ")
                || u.startsWith("FOREIGN KEY")
                || u.startsWith("FULLTEXT KEY")
                || u.startsWith("FULLTEXT INDEX")
                || u.startsWith("SPATIAL KEY")
                || u.startsWith("SPATIAL INDEX")
                || u.startsWith("CHECK ")
                || u.equals(")")
                || u.startsWith(") ");
    }

    /**
     * 尝试将一行解析为列定义；无法识别则返回 null。
     *
     * @param line 当前处理的文本行
     * @return 已解析的字段，无可用值时返回 null
     */
    private ParsedField tryParseColumnLine(String line) {
        Matcher cm = COLUMN_START.matcher(line);
        if (!cm.find()) {
            return null;
        }
        String colName = cm.group(1);
        String typeBase = cm.group(2).toLowerCase(Locale.ROOT);

        ParsedField f = new ParsedField();
        f.setFieldName(colName);
        f.setScriptName(colName);
        f.setVarType(mapSqlTypeToVarType(typeBase));
        f.setFieldLabel(extractCommentLabel(line, colName));
        return f;
    }

    /**
     * 提取 {@code COMMENT '...'} 为展示名；MySQL 风格单引号内 {@code ''} 转义为单引号。
     *
     * @param line 当前处理的文本行
     * @param fallbackColumnName 备用列名
     * @return 列注释中的业务标签
     */
    private String extractCommentLabel(String line, String fallbackColumnName) {
        Matcher m = COMMENT_CLAUSE.matcher(line);
        if (!m.find()) {
            return fallbackColumnName;
        }
        return m.group(1).replace("''", "'");
    }

    /**
     * 将 SQL 标量类型关键字映射为规则变量类型。
     *
     * @param base 基础
     * @return SQL类型转为变量类型
     */
    private String mapSqlTypeToVarType(String base) {
        if (base.startsWith("bigint") || base.startsWith("int") || base.startsWith("tinyint")
                || base.startsWith("smallint") || base.startsWith("mediumint")
                || base.startsWith("decimal") || base.startsWith("numeric")
                || base.startsWith("float") || base.startsWith("double") || base.startsWith("real")) {
            return "NUMBER";
        }
        if (base.startsWith("datetime") || base.startsWith("date") || base.startsWith("time")
                || base.startsWith("timestamp") || base.startsWith("year")) {
            return "DATE";
        }
        if (base.startsWith("bool") || base.equals("bit")) {
            return "BOOLEAN";
        }
        return "STRING";
    }

    /**
     * 从 {@code bodyStart} 起在字符串字面量外匹配与 CREATE TABLE 左括号配对的右括号下标。
     *
     * @param ddl DDL
     * @param bodyStart 请求体起始
     * @return 与左括号匹配的右括号位置
     */
    private int indexOfMatchingCloseParen(String ddl, int bodyStart) {
        int depth = 1;
        boolean inStr = false;
        for (int i = bodyStart; i < ddl.length(); i++) {
            char c = ddl.charAt(i);
            if (inStr) {
                if (c == '\'' && i + 1 < ddl.length() && ddl.charAt(i + 1) == '\'') {
                    i++;
                    continue;
                }
                if (c == '\'') {
                    inStr = false;
                }
                continue;
            }
            if (c == '\'') {
                inStr = true;
                continue;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    /**
     * 选取首个非空配置值。供 {@code parseCreateTables} 使用。
     *
     * @param a 第一个比较或组合项
     * @param b 第二个比较或组合项
     * @return 第一个非空值
     */
    private String firstNonNull(String a, String b) {
        if (a != null && !a.isEmpty()) {
            return a;
        }
        return b != null ? b : "";
    }
}
