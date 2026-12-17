package com.hengshucredit.rule.server.ledger;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 所有台账 JDBC 读取统一追加与 MyBatis 相同的范围条件。 */
@Repository
public class LedgerRepository {
    static final Set<String> TABLES = Set.of("rule_ledger_article", "rule_ledger_revision", "rule_ledger_event", "rule_ledger_asset");
    private final JdbcTemplate jdbc;
    private final ConsoleDataPermissionHandler policy;
    /**
     * 绑定 JDBC 操作与台账行级权限策略。
     *
     * @param jdbc 查询和写入业务库的JDBC模板
     * @param policy 与MyBatis查询共用的数据权限处理器
     */
    public LedgerRepository(JdbcTemplate jdbc, ConsoleDataPermissionHandler policy) { this.jdbc = jdbc; this.policy = policy; }
    // Spring 会为 @Repository 创建异常转换代理；调用方必须通过方法访问目标实例。
    /**
     * 执行调用方已附加范围条件的多列参数化查询。
     *
     * @param sql 由业务层构造的参数化SQL
     * @param args 与SQL占位符顺序一致的绑定值
     * @return 按列名组织的结果行列表
     */
    public List<Map<String, Object>> queryForList(String sql, Object... args) { return jdbc.queryForList(sql, args); }
    /**
     * 读取单列数据并转换为指定类型，供主键或名称查询使用。
     *
     * @param <T> 单列查询结果类型
     * @param sql 由业务层构造的参数化SQL
     * @param type 单列查询的目标类型
     * @param args 与SQL占位符顺序一致的绑定值
     * @return 按查询顺序返回的列值
     */
    public <T> List<T> queryForList(String sql, Class<T> type, Object... args) { return jdbc.queryForList(sql, type, args); }
    /**
     * 读取唯一标量，供计数、版本和摘要查询使用。
     *
     * @param <T> 单列查询结果类型
     * @param sql 由业务层构造的参数化SQL
     * @param type 单列查询的目标类型
     * @param args 与SQL占位符顺序一致的绑定值
     * @return 转换为指定类型的单个结果
     */
    public <T> T queryForObject(String sql, Class<T> type, Object... args) { return jdbc.queryForObject(sql, type, args); }
    /**
     * 执行已经过业务授权的台账写入语句。
     *
     * @param sql 由业务层构造的参数化SQL
     * @param args 与SQL占位符顺序一致的绑定值
     * @return 受影响的记录数
     */
    public int update(String sql, Object... args) { return jdbc.update(sql, args); }
    /**
     * 在台账查询中插入当前用户对应的可见性约束。
     *
     * @param table 台账业务表名
     * @param alias 查询中使用的表别名
     * @return 已用括号包裹的权限谓词
     */
    public String visible(String table, String alias) { return "(" + policy.predicate(table, alias) + ")"; }
    /**
     * 筛选草稿时同时限制草稿所属账户和目标范围。
     *
     * @param alias 查询中使用的表别名
     * @return 可与文章行条件组合的草稿谓词
     */
    public String visibleDraft(String alias) { return policy.ledgerDraftPredicate(alias); }
    /**
     * 对允许的台账表按主键查询单条可见记录，写入前可加锁，素材二进制列转换为字节数组。
     *
     * @param table 台账业务表名
     * @param id 待查记录的主键
     * @param lock 是否在当前事务内加行锁
     * @return 规范化后的记录，不可见或不存在时拒绝访问
     */
    public Map<String, Object> one(String table, long id, boolean lock) {
        if (!TABLES.contains(table)) throw new IllegalArgumentException("无效台账资源");
        var rows = jdbc.queryForList("SELECT item.* FROM " + table + " item WHERE item.id = ? AND " + visible(table, "item") + (lock ? " FOR UPDATE" : ""), id);
        if (rows.isEmpty()) throw new ConsoleAccessDeniedException("内容不存在或无访问权限");
        var row = normalize(rows.get(0));
        for (String key : List.of("raw_content", "content")) {
            if (row.get(key) instanceof java.sql.Blob blob) {
                try { row.put(key, blob.getBytes(1, Math.toIntExact(blob.length()))); }
                catch (java.sql.SQLException error) { throw new IllegalStateException("素材内容读取失败", error); }
            }
        }
        return row;
    }
    /**
     * 按位置绑定插入参数并读取数据库生成的主键，未生成时视为写入失败。
     *
     * @param sql 插入语句
     * @param values 按列顺序传入的字段值
     * @return 新建记录的台账主键
     */
    public long insert(String sql, Object... values) {
        var key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(sql, new String[]{"id"});
            for (int index = 0; index < values.length; index++) statement.setObject(index + 1, values[index]);
            return statement;
        }, key);
        if (key.getKey() == null) throw new IllegalStateException("未生成台账记录 ID");
        return key.getKey().longValue();
    }
    /**
     * 复用同一筛选条件统计总数并读取当前页，单页限制在 1 至 100 条。
     *
     * @param columns 需要返回的列
     * @param fromWhere 已含可见性约束的来源表及筛选片段
     * @param order 业务层确定的排序表达式
     * @param args 与SQL占位符顺序一致的绑定值
     * @param pageNum 从1开始的页码
     * @param pageSize 每页记录数，最大100条
     * @return 含总条数和当前页记录的分页对象
     */
    public Page<Map<String, Object>> page(String columns, String fromWhere, String order, List<Object> args, int pageNum, int pageSize) {
        int page = Math.max(1, pageNum), size = Math.max(1, Math.min(100, pageSize));
        Long total = jdbc.queryForObject("SELECT COUNT(*) " + fromWhere, Long.class, args.toArray());
        var parameters = new java.util.ArrayList<>(args); parameters.add(size); parameters.add((long) (page - 1) * size);
        var rows = jdbc.queryForList("SELECT " + columns + " " + fromWhere + " ORDER BY " + order + " LIMIT ? OFFSET ?", parameters.toArray()).stream().map(this::normalize).toList();
        return new Page<Map<String, Object>>(page, size, total == null ? 0 : total).setRecords(rows);
    }
    /**
     * 删除或改范围前同时检查发布修订和草稿的引用。
     *
     * @param type 事件素材或分类的引用类型
     * @param id 被引用资源的主键
     * @return 是否仍有任一引用
     */
    public boolean referenced(String type, long id) {
        Long count = jdbc.queryForObject("SELECT (SELECT COUNT(*) FROM rule_ledger_revision_reference WHERE ref_type = ? AND ref_id = ?) + (SELECT COUNT(*) FROM rule_ledger_draft_reference WHERE ref_type = ? AND ref_id = ?)", Long.class, type, id, type, id);
        return count != null && count > 0;
    }
    /**
     * 为台账展示补充项目名称，项目记录缺失时显示主键提示。
     *
     * @param id 台账记录中的项目主键
     * @return 项目名称或后备标签，非项目范围为空
     */
    public String projectName(Object id) {
        long project = LedgerAccess.number(id);
        if (project <= 0) return null;
        var names = jdbc.queryForList("SELECT project_name FROM rule_project WHERE id=?", String.class, project);
        return names.isEmpty() ? "项目 #" + project : names.get(0);
    }
    /**
     * 将查询行中的 JDBC 时间戳统一转换为本地时间。
     *
     * @param row 数据库返回的原始行
     * @return 原地转换后的结果映射
     */
    private Map<String, Object> normalize(Map<String, Object> row) {
        row.replaceAll((key, value) -> value instanceof java.sql.Timestamp timestamp ? timestamp.toLocalDateTime() : value);
        return row;
    }
}
