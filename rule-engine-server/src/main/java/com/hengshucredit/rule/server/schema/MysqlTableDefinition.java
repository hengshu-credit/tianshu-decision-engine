package com.hengshucredit.rule.server.schema;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 分解 MySQL 建表定义中的字段、索引、约束、存储及分区选项，解析时保留引号内的字面值和嵌套表达式。
 */
final class MysqlTableDefinition {
    private static final String ID = "(`(?:``|[^`])+`|[A-Za-z_][A-Za-z0-9_$]*)";
    private static final Pattern HEAD = Pattern.compile("(?is)^CREATE\\s+(?:TEMPORARY\\s+)?TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?" + ID + "\\s*\\(");
    private static final Pattern COLUMN = Pattern.compile("^" + ID + "\\s+");
    private static final Pattern INDEX = Pattern.compile("(?i)^(?:(?:UNIQUE|FULLTEXT|SPATIAL)\\s+)?(?:KEY|INDEX)\\s+" + ID + "\\s*\\(");
    private static final Pattern FOREIGN = Pattern.compile("(?i)^CONSTRAINT\\s+" + ID + "\\s+FOREIGN\\s+KEY\\s*\\(");
    private static final Pattern OPTIONS = Pattern.compile("(?is)\\s*(?:(ENGINE|(?:DEFAULT\\s+)?(?:CHARSET|CHARACTER\\s+SET)|COLLATE)\\s*=?\\s*(\\w+)"
            + "|(COMMENT)\\s*=?\\s*('(?:''|\\\\.|[^'\\\\])*'))");
    final String name;
    final Map<String, String> columns = new LinkedHashMap<>();
    final Map<String, String> indexes = new LinkedHashMap<>();
    final Map<String, String> foreignKeys = new LinkedHashMap<>();
    final String options;
    final String partition;

    /**
     * 跳过引号和嵌套表达式中的分隔符，分离列、约束、表选项及分区定义。
     *
     * @param sql 完整建表语句
     * @param head 已定位表名和起始括号的匹配器
     * @param live 是否来自数据库实际建表输出
     */
    private MysqlTableDefinition(String sql, Matcher head, boolean live) {
        name = unquote(head.group(1));
        int start = head.end(), depth = 0, end = -1;
        for (int i = start; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (quoted(c)) i = quoteEnd(sql, i);
            else if (c == '(') depth++;
            else if ((c == ',' || c == ')') && depth == 0) {
                element(sql.substring(start, i).trim(), live);
                start = i + 1;
                if (c == ')') { end = start; break; }
            } else if (c == ')') depth--;
        }
        if (end < 0) throw new IllegalArgumentException("表定义缺少结束括号: " + name);
        String tail = sql.substring(end).trim();
        int part = keyword(tail, "PARTITION");
        options = (part < 0 ? tail : tail.substring(0, part)).trim();
        partition = part < 0 ? "" : tail.substring(part).trim();
    }

    /**
     * 按受管目标定义解析建表语句，拒绝未支持的约束。
     *
     * @param sql schema.sql 中的单条建表语句
     * @return 目标表结构
     */
    static MysqlTableDefinition parse(String sql) { return parse(sql, false); }
    /**
     * 识别表名并按语句来源决定未纳管约束的处理方式。
     *
     * @param sql 完整建表语句
     * @param live 是否来自数据库实际输出
     * @return 拆分后的表定义
     */
    static MysqlTableDefinition parse(String sql, boolean live) {
        Matcher head = HEAD.matcher(sql);
        if (!head.find()) throw new IllegalArgumentException("无法识别目标库中的建表定义");
        return new MysqlTableDefinition(sql, head, live);
    }

    /**
     * 分类登记列、索引和具名外键，目标脚本中的不支持约束会中止解析。
     *
     * @param value 单个列或约束定义
     * @param live 是否在读取已有数据库结构
     */
    private void element(String value, boolean live) {
        Matcher m;
        if (value.matches("(?is)^PRIMARY\\s+KEY\\s*\\(.*")) put(indexes, "PRIMARY", value);
        else if ((m = INDEX.matcher(value)).find()) put(indexes, m.group(1), value);
        else if ((m = FOREIGN.matcher(value)).find()) put(foreignKeys, m.group(1), value);
        else if (value.matches("(?is)^(?:CONSTRAINT|CHECK|FOREIGN|UNIQUE|KEY|INDEX|FULLTEXT|SPATIAL)\\b.*")) {
            if (!live) throw new IllegalArgumentException("不支持的 schema 约束: " + name + ": " + value);
        } else if ((m = COLUMN.matcher(value)).find()) put(columns, m.group(1), value);
        else throw new IllegalArgumentException("不支持的表约束，请先适配结构比对: " + name + ": " + value);
    }

    /**
     * 对列名和约束名去引号后登记，发现重复定义时拒绝覆盖。
     *
     * @param parts 当前类别的定义映射
     * @param key 原始名称
     * @param value 对应的 DDL 片段
     */
    private static void put(Map<String, String> parts, String key, String value) {
        if (parts.putIfAbsent(unquote(key), value) != null)
            throw new IllegalArgumentException("重复字段或约束: " + key);
    }

    /**
     * 根据已解析字段和索引生成建表语句，外键后置，临时参照表省略分区子句。
     *
     * @param table 目标表名
     * @param temporary 是否建立临时参照表
     * @param tableOptions 存储引擎、字符集等表级选项
     * @return 可在当前会话执行的 CREATE TABLE 语句
     */
    String create(String table, boolean temporary, String tableOptions) {
        List<String> parts = new ArrayList<>(columns.values());
        parts.addAll(indexes.values());
        // Foreign keys are applied after every referenced table and key exists.
        return "CREATE " + (temporary ? "TEMPORARY " : "") + "TABLE " + id(table)
                + " (" + String.join(",\n", parts) + ") " + tableOptions + (temporary ? "" : " " + partition);
    }

    /**
     * 对表、列或索引标识符进行 MySQL 反引号转义。
     *
     * @param identifier 原始标识符
     * @return 可嵌入 DDL 的引用名
     */
    static String id(String identifier) { return "`" + identifier.replace("`", "``") + "`"; }
    /**
     * 去除标识符外围反引号并还原成对转义的反引号。
     *
     * @param token 解析出的标识符文本
     * @return 原始对象名称
     */
    static String unquote(String token) {
        return token.startsWith("`") ? token.substring(1, token.length() - 1).replace("``", "`") : token;
    }

    /**
     * 从受管建表语句提取的表级选项。
     *
     * @param engine 目标存储引擎
     * @param charset 声明的字符集
     * @param collation 显式指定的排序规则，可为空
     * @param commentLiteral 原始表注释字面量
     */
    record Storage(String engine, String charset, String collation, String commentLiteral) { }

    /**
     * 解析受支持的表存储选项，自动升级要求显式指定 InnoDB 和字符集。
     *
     * @return 存储引擎、字符集、排序规则及注释字面量
     */
    Storage storage() {
        String engine = null, charset = null, collation = null, comment = "''";
        var matcher = OPTIONS.matcher(options);
        for (int pos = 0; pos < options.length(); pos = matcher.end()) {
            if (!matcher.region(pos, options.length()).lookingAt())
                throw new IllegalArgumentException("不支持的 schema 表选项: " + name + " " + options.substring(pos));
            if (matcher.group(3) != null) comment = matcher.group(4);
            else if ("ENGINE".equalsIgnoreCase(matcher.group(1))) engine = matcher.group(2);
            else if ("COLLATE".equalsIgnoreCase(matcher.group(1))) collation = matcher.group(2);
            else charset = matcher.group(2);
        }
        if (!"InnoDB".equalsIgnoreCase(engine) || charset == null)
            throw new IllegalArgumentException(name + ": 自动升级要求显式声明 InnoDB 和字符集");
        return new Storage(engine, charset, collation, comment);
    }

    /**
     * 拆分打包的 schema.sql，保留引号内的分号，跳过普通注释并拒绝条件 SQL。
     *
     * @param script 完整目标脚本，不用于 SHOW CREATE 输出
     * @return 按执行次序排列的非空语句
     */
    static List<String> statements(String script) {
        List<String> result = new ArrayList<>();
        StringBuilder sql = new StringBuilder();
        for (int i = 0; i < script.length(); i++) {
            char c = script.charAt(i);
            if (quoted(c)) {
                int end = quoteEnd(script, i);
                sql.append(script, i, end + 1); i = end;
            } else if (c == '#' || (script.startsWith("--", i) && i + 2 < script.length() && Character.isWhitespace(script.charAt(i + 2)))) {
                int end = script.indexOf('\n', i);
                i = end < 0 ? script.length() : end; sql.append('\n');
            } else if (script.startsWith("/*", i)) {
                int end = script.indexOf("*/", i + 2);
                if (end < 0 || script.startsWith("/*!", i)) throw new IllegalArgumentException("不支持的 schema 块注释或条件 SQL");
                i = end + 1; sql.append(' ');
            } else if (c == ';') {
                addStatement(result, sql);
            } else sql.append(c);
        }
        addStatement(result, sql);
        return result;
    }

    /**
     * 收集当前非空 SQL 并清空缓冲区，供下一条语句复用。
     *
     * @param out 有序语句列表
     * @param sql 当前语句缓冲区
     */
    private static void addStatement(List<String> out, StringBuilder sql) {
        String value = sql.toString().trim();
        if (!value.isEmpty()) out.add(value);
        sql.setLength(0);
    }

    /**
     * 在引号外按单词边界定位指定 SQL 关键字。
     *
     * @param text SQL 片段
     * @param word 目标关键字
     * @return 首次出现的位置，未匹配时为 -1
     */
    static int keyword(String text, String word) {
        for (int i = 0; i < text.length(); i++) {
            if (quoted(text.charAt(i))) i = quoteEnd(text, i);
            else if (text.regionMatches(true, i, word, 0, word.length())
                    && (i == 0 || !wordChar(text.charAt(i - 1)))
                    && (i + word.length() == text.length() || !wordChar(text.charAt(i + word.length())))) return i;
        }
        return -1;
    }

    /**
     * 判断字符能否作为 SQL 单词的一部分，防止匹配到标识符内部。
     *
     * @param c 当前字符
     * @return 字母、数字或下划线为 true
     */
    private static boolean wordChar(char c) { return Character.isLetterOrDigit(c) || c == '_'; }
    /**
     * 识别字符串或标识符的起始引号。
     *
     * @param c 当前字符
     * @return 单引号、双引号或反引号为 true
     */
    private static boolean quoted(char c) { return c == '\'' || c == '"' || c == '`'; }

    /**
     * 识别反斜杠与成对引号转义，定位本段结束位置。
     *
     * @param text SQL 原文
     * @param start 起始引号所在下标
     * @return 闭合引号的下标，未闭合时抛出参数异常
     */
    private static int quoteEnd(String text, int start) {
        char q = text.charAt(start);
        for (int i = start + 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' && q != '`') i++;
            else if (c == q) {
                if (i + 1 >= text.length() || text.charAt(i + 1) != q) return i;
                i++;
            }
        }
        throw new IllegalArgumentException("schema 包含未闭合的字符串或标识符");
    }
}
