package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.RuleDbDatasource;
import com.hengshucredit.rule.core.engine.ExecutionCapacityException;
import com.hengshucredit.rule.server.mapper.RuleDbDatasourceMapper;
import com.hengshucredit.rule.core.util.MissingValueSemantics;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLDataException;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 复用外部数据库连接池并按配置变化清理旧连接，避免每次变量取值重复创建连接池。 */
@Service
public class DBConnectPools implements DisposableBean {

    @Resource
    private RuleDbDatasourceMapper datasourceMapper;

    private final ConcurrentMap<Long, PoolSlot> pools = new ConcurrentHashMap<>();
    private final Object poolLifecycle = new Object();
    private volatile boolean closed;
    private final ScheduledThreadPoolExecutor deadlineExecutor;
    private final Semaphore queryPermits;
    private final int queryConcurrencyLimit;
    private final AtomicLong queryRejected = new AtomicLong();

    /** 使用默认配置完成数据库连接池的初始化。 */
    public DBConnectPools() {
        this(128);
    }

    /**
     * 初始化数据库连接池的运行参数。
     *
     * @param maxConcurrentQueries 最大并发查询
     * @throws IllegalArgumentException 数据库查询并发上限必须大于 0
     */
    @Autowired
    public DBConnectPools(@Value("${rule-engine.database.max-concurrent-queries:128}") int maxConcurrentQueries) {
        if (maxConcurrentQueries <= 0) {
            throw new IllegalArgumentException("数据库查询并发上限必须大于 0");
        }
        queryConcurrencyLimit = maxConcurrentQueries;
        queryPermits = new Semaphore(maxConcurrentQueries, true);
        deadlineExecutor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "database-query-deadline");
            thread.setDaemon(true);
            return thread;
        });
        deadlineExecutor.setRemoveOnCancelPolicy(true);
    }

    /**
     * 取得指定外部数据库可用的数据源。调用入口见 {@code queryInternal}。
     *
     * @param datasourceId 数据源主键
     * @return 数据源
     * @throws IllegalArgumentException 数据源ID不能为空
     */
    public HikariDataSource getDataSource(Long datasourceId) {
        if (datasourceId == null) {
            throw new IllegalArgumentException("数据源ID不能为空");
        }
        while (true) {
            ensureOpen();
            PoolSlot slot = pools.get(datasourceId);
            boolean initialize = false;
            if (slot == null) {
                // 这里只登记加载槽位；慢数据库和 SSH 初始化不持有全局锁。
                synchronized (poolLifecycle) {
                    ensureOpen();
                    slot = pools.get(datasourceId);
                    if (slot == null) {
                        slot = new PoolSlot(datasourceId);
                        pools.put(datasourceId, slot);
                        initialize = true;
                    }
                }
            }
            if (initialize) initializePool(datasourceId, slot);
            DbPoolHolder holder = slot.awaitActive();
            if (!holder.isClosed()) return holder.dataSource;
            if (pools.remove(datasourceId, slot)) {
                closeQuietly(slot.retire(new IllegalStateException("数据库连接池已失效")));
            }
        }
    }

    /**
     * 根据数据库配置初始化连接池。供 {@code getDataSource} 使用。
     *
     * @param datasourceId 数据源主键
     * @param slot 槽位
     */
    private void initializePool(Long datasourceId, PoolSlot slot) {
        try {
            slot.ensureActive();
            RuleDbDatasource datasource = datasourceMapper.selectById(datasourceId);
            if (datasource == null) throw new IllegalArgumentException("数据库数据源不存在");
            if (datasource.getStatus() == null || datasource.getStatus() != 1) {
                throw new IllegalArgumentException("数据库数据源未启用");
            }
            DbPoolHolder created;
            try {
                slot.ensureActive();
                created = buildPool(datasource);
            } catch (Exception e) {
                throw new IllegalStateException("创建数据库连接池失败：" + e.getMessage(), e);
            }
            if (!slot.publish(created)) {
                closeQuietly(created);
                throw new IllegalStateException("数据库连接池已刷新或关闭，请重试");
            }
        } catch (RuntimeException | Error failure) {
            pools.remove(datasourceId, slot);
            closeQuietly(slot.retire(failure));
            throw failure;
        }
    }

    /**
     * 配置变化时重新建立数据源的连接池。调用入口见 {@code RuleDbDatasourceService.deleteDatasource}。
     *
     * @param datasourceId 数据源主键
     */
    public void refresh(Long datasourceId) {
        PoolSlot previous;
        synchronized (poolLifecycle) {
            previous = pools.remove(datasourceId);
        }
        if (previous != null) {
            closeQuietly(previous.retire(new IllegalStateException("数据库连接池已刷新，请重试")));
        }
    }

    /**
     * 确认当前连接池管理器尚未关闭。
     *
     * @throws IllegalStateException 数据库连接池已关闭
     */
    private void ensureOpen() {
        if (closed) throw new IllegalStateException("数据库连接池已关闭");
    }

    /**
     * 汇总已创建连接池的使用状态。
     *
     * @return 已创建连接池的使用状态
     */
    public Map<String, Object> snapshot() {
        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, Map<String, Object>> poolDetails = new LinkedHashMap<>();
        long active = 0;
        long idle = 0;
        long total = 0;
        long pending = 0;
        for (Map.Entry<Long, PoolSlot> entry : pools.entrySet()) {
            DbPoolHolder holder = entry.getValue().currentHolder();
            if (holder == null || holder.isClosed()) continue;
            var bean = holder.dataSource.getHikariPoolMXBean();
            if (bean == null) continue;
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("active", bean.getActiveConnections());
            detail.put("idle", bean.getIdleConnections());
            detail.put("total", bean.getTotalConnections());
            detail.put("pending", bean.getThreadsAwaitingConnection());
            poolDetails.put(String.valueOf(entry.getKey()), detail);
            active += bean.getActiveConnections();
            idle += bean.getIdleConnections();
            total += bean.getTotalConnections();
            pending += bean.getThreadsAwaitingConnection();
        }
        result.put("poolCount", poolDetails.size());
        result.put("active", active);
        result.put("idle", idle);
        result.put("total", total);
        result.put("pending", pending);
        result.put("queryConcurrencyLimit", queryConcurrencyLimit);
        result.put("queryConcurrencyActive", queryActiveCount());
        result.put("queryRejected", queryRejected.get());
        result.put("pools", poolDetails);
        return result;
    }

    /**
     * 收集连接池存在的配置或运行问题。调用入口见 {@code testConnection}。
     *
     * @param datasource 数据库连接与查询配置
     * @return 包含{@code maxPoolSize}、{@code minIdle}、{@code connectionTimeoutMs}字段的映射
     */
    public static Map<String, String> poolIssues(RuleDbDatasource datasource) {
        Map<String, String> issues = new LinkedHashMap<>();
        int max = datasource.getMaxPoolSize() == null ? 5 : datasource.getMaxPoolSize();
        int idle = datasource.getMinIdle() == null ? 1 : datasource.getMinIdle();
        if (max < 1) issues.put("maxPoolSize", "最大连接数至少为 1");
        if (idle < 0 || idle > max) issues.put("minIdle", "最小空闲连接数应在 0 和最大连接数之间");
        Integer timeout = datasource.getConnectionTimeoutMs();
        if (timeout != null && timeout < 250) issues.put("connectionTimeoutMs", "连接超时至少为 250 毫秒");
        return issues;
    }

    /**
     * 验证外部数据库当前配置能否建立连接。
     *
     * @param datasource 数据库连接与查询配置
     * @throws Exception 建立连接、配置超时或执行查询失败
     */
    public void testConnection(RuleDbDatasource datasource) throws Exception {
        ensureOpen();
        Map<String, String> issues = poolIssues(datasource);
        if (!issues.isEmpty()) throw new IllegalArgumentException(String.join("，", issues.values()));
        String validationQuery = hasText(datasource.getValidationQuery())
                ? datasource.getValidationQuery()
                : "SELECT 1";
        String executableValidationQuery = validationSql(validationQuery);
        DbPoolHolder testPool = buildPool(datasource);
        try (Connection connection = testPool.dataSource.getConnection()) {
            try (PreparedStatement statement = connection.prepareStatement(executableValidationQuery)) {
                statement.execute();
            }
        } finally {
            closeQuietly(testPool);
        }
    }

    /**
     * 按条件查询数据库连接池。调用入口见 {@code DataObjectSourceResolver.load}。
     *
     * @param datasourceId 数据源主键
     * @param sql 待执行或检查的SQL语句
     * @param params 参数集合
     * @param maxRows 最大记录
     * @return 查询得到的行列表，每行以结果列名为键
     * @throws Exception 建立连接、配置超时或执行查询失败
     */
    public List<Map<String, Object>> query(Long datasourceId, String sql, List<Object> params, int maxRows) throws Exception {
        return query(datasourceId, sql, params, maxRows, 0);
    }

    /**
     * 按条件查询数据库连接池。调用入口见 {@code DataObjectSourceResolver.load}。
     *
     * @param datasourceId 数据源主键
     * @param sql 待执行或检查的SQL语句
     * @param params 参数集合
     * @param maxRows 最大记录
     * @param queryTimeoutSeconds 查询超时，单位为秒
     * @return 查询得到的行列表，每行以结果列名为键
     * @throws Exception 建立连接、配置超时或执行查询失败
     */
    public List<Map<String, Object>> query(Long datasourceId, String sql, List<Object> params,
                                           int maxRows, int queryTimeoutSeconds) throws Exception {
        return queryInternal(datasourceId, sql, params, maxRows, queryTimeoutSeconds, 0, null);
    }

    /**
     * 按条件查询数据库连接池。调用入口见 {@code DataObjectSourceResolver.load}。
     *
     * @param datasourceId 数据源主键
     * @param sql 待执行或检查的SQL语句
     * @param params 参数集合
     * @param maxRows 最大记录
     * @param queryTimeoutSeconds 查询超时，单位为秒
     * @param maxContentBytes 内容最大字节数
     * @return 查询得到的行列表，每行以结果列名为键
     * @throws Exception 建立连接、配置超时或执行查询失败
     */
    public List<Map<String, Object>> query(Long datasourceId, String sql, List<Object> params,
                                           int maxRows, int queryTimeoutSeconds,
                                           int maxContentBytes) throws Exception {
        if (maxContentBytes == 0) {
            return query(datasourceId, sql, params, maxRows, queryTimeoutSeconds);
        }
        return queryInternal(datasourceId, sql, params, maxRows, queryTimeoutSeconds, maxContentBytes, null);
    }

    /** 指定版本连接单次隔离，不能复用相同数据源 ID 当前生产的连接池。 */
    public List<Map<String, Object>> querySelected(Long id, RuleDbDatasource selected, String sql,
            List<Object> params, int maxRows, int timeout, int maxBytes) throws Exception {
        if (selected == null) return query(id, sql, params, maxRows, timeout, maxBytes);
        if (!id.equals(selected.getId()) || !Integer.valueOf(1).equals(selected.getStatus()))
            throw new IllegalArgumentException("数据库版本未启用或不属于所选数据源");
        return queryInternal(id, sql, params, maxRows, timeout, maxBytes, selected);
    }

    /**
     * 在指定连接预算内执行查询并收集返回行。供 {@code query} 使用。
     *
     * @param datasourceId 数据源主键
     * @param sql 待执行或检查的SQL语句
     * @param params 参数集合
     * @param maxRows 最大记录
     * @param queryTimeoutSeconds 查询超时，单位为秒
     * @param maxContentBytes 内容最大字节数
     * @return 查询得到的行列表，每行以结果列名为键
     * @throws SQLDataException 查询结果超过内容大小限制
     * @throws SQLTimeoutException 数据库查询超过项目请求剩余时间预算
     */
    private List<Map<String, Object>> queryInternal(Long datasourceId, String sql, List<Object> params,
                                                    int maxRows, int queryTimeoutSeconds,
                                                    int maxContentBytes, RuleDbDatasource selected) throws Exception {
        DatabaseQueryOptions options = new DatabaseQueryOptions(maxRows, queryTimeoutSeconds, maxContentBytes);
        SqlQuerySupport.Analysis analysis = SqlQuerySupport.analyze(sql);
        if (!isReadOnlySelectSql(sql)) {
            throw new IllegalArgumentException("只允许执行 SELECT 查询");
        }
        int actualParams = params == null ? 0 : params.size();
        if (analysis.placeholderCount() != actualParams) {
            throw new IllegalArgumentException("SQL 需要 " + analysis.placeholderCount()
                    + " 个参数，当前配置了 " + actualParams + " 个，请核对参数顺序和数量");
        }
        acquireQueryPermit();
        List<Map<String, Object>> rows = new ArrayList<>();
        long contentBytes = 0L;
        DbPoolHolder isolated = null;
        try (QueryDeadline ignored = new QueryDeadline()) {
            if (selected != null) isolated = buildPool(selected);
            HikariDataSource dataSource = isolated == null ? getDataSource(datasourceId) : isolated.dataSource;
            checkQueryBudget();
            try (Connection connection = dataSource.getConnection();
                 NetworkTimeoutBudget network = new NetworkTimeoutBudget(connection)) {
                network.applyRemaining();
                try (PreparedStatement statement = connection.prepareStatement(SqlQuerySupport.executableSql(sql))) {
                    statement.setMaxRows(options.maxRows());
                    if (params != null) {
                        for (int i = 0; i < params.size(); i++) {
                            checkQueryBudget();
                            statement.setObject(i + 1, MissingValueSemantics.normalize(params.get(i)));
                        }
                    }
                    int remaining = checkQueryBudget();
                    statement.setQueryTimeout(RequestDeadlineContext.capture() == null
                            ? options.queryTimeoutSeconds() : options.timeoutWithinBudget(remaining));
                    network.applyRemaining();
                    try (ResultSet resultSet = statement.executeQuery()) {
                        checkQueryBudget();
                        ResultSetMetaData metaData = resultSet.getMetaData();
                        int columnCount = metaData.getColumnCount();
                        while (true) {
                            network.applyRemaining();
                            boolean hasNext = resultSet.next();
                            checkQueryBudget();
                            if (!hasNext) break;
                            Map<String, Object> row = new LinkedHashMap<>();
                            for (int i = 1; i <= columnCount; i++) {
                                network.applyRemaining();
                                String columnLabel = metaData.getColumnLabel(i);
                                Object value = MissingValueSemantics.normalize(resultSet.getObject(i));
                                contentBytes += contentBytes(columnLabel) + contentBytes(value);
                                if (options.maxContentBytes() > 0 && contentBytes > options.maxContentBytes()) {
                                    throw new SQLDataException("查询结果超过内容大小限制: " + options.maxContentBytes() + " 字节");
                                }
                                row.put(columnLabel, value);
                                checkQueryBudget();
                            }
                            rows.add(row);
                        }
                    }
                }
            }
        } catch (Exception failure) {
            if (RequestDeadlineContext.remainingMillis() == 0 && !(failure instanceof SQLTimeoutException)) {
                throw new SQLTimeoutException("数据库查询超过项目请求剩余时间预算", "HYT00", failure);
            }
            throw failure;
        } finally {
            try { closeQuietly(isolated); } finally { queryPermits.release(); }
        }
        checkQueryBudget();
        return rows;
    }

    /**
     * 申请一次查询的并发许可。供 {@code queryInternal} 使用。
     *
     * @throws SQLException 等待数据库查询并发许可时被中断
     * @throws ExecutionCapacityException 数据库查询并发已达上限，请稍后重试
     */
    private void acquireQueryPermit() throws SQLException {
        boolean acquired;
        try {
            int remaining = RequestDeadlineContext.remainingMillis();
            acquired = remaining == Integer.MAX_VALUE
                    ? queryPermits.tryAcquire()
                    : queryPermits.tryAcquire(Math.max(1, remaining), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SQLException("等待数据库查询并发许可时被中断", "HY008", interrupted);
        }
        if (!acquired) {
            queryRejected.incrementAndGet();
            throw new ExecutionCapacityException(ExecutionCapacityException.Resource.DATABASE_QUERY,
                    "数据库查询并发已达上限，请稍后重试");
        }
    }

    /**
     * 统计当前正在执行的外部查询。
     *
     * @return 在途查询数量
     */
    private int queryActiveCount() {
        return queryConcurrencyLimit - queryPermits.availablePermits();
    }

    /**
     * 计算查询返回内容占用的字节数。供 {@code queryInternal} 使用。
     *
     * @param value 待处理的原值
     * @return 查询返回内容占用的字节数
     */
    private long contentBytes(Object value) {
        return value == null ? 4L : String.valueOf(value).getBytes(StandardCharsets.UTF_8).length;
    }

    /**
     * 检查查询是否超过行数、数据量或时间限制。供 {@code QueryDeadline} 使用。
     *
     * @return 当前查询剩余的执行预算
     * @throws SQLTimeoutException 数据库查询超过项目请求剩余时间预算
     * @throws SQLException 数据库查询被中断
     */
    private static int checkQueryBudget() throws SQLException {
        int remaining = RequestDeadlineContext.remainingMillis();
        if (remaining == 0) throw new SQLTimeoutException("数据库查询超过项目请求剩余时间预算", "HYT00");
        if (Thread.currentThread().isInterrupted()) throw new SQLException("数据库查询被中断", "HY008");
        return remaining;
    }

    /** 只中断请求线程以终止 Hikari 的可中断等待，不让 JDBC cancel 阻塞调度线程。 */
    private final class QueryDeadline implements AutoCloseable {
        private final Thread owner = Thread.currentThread();
        private final ScheduledFuture<?> timeoutTask;
        private boolean closed;

        /**
         * 构造查询截止时间，供数据库连接池使用。
         *
         * @throws SQLException 建立连接、配置超时或执行查询失败
         */
        private QueryDeadline() throws SQLException {
            int remaining = checkQueryBudget();
            timeoutTask = RequestDeadlineContext.capture() == null ? null : deadlineExecutor.schedule(() -> {
                synchronized (this) {
                    if (!closed) owner.interrupt();
                }
            }, remaining, TimeUnit.MILLISECONDS);
        }

        /** 结束数据库连接池的使用，释放本次调用占用的资源。 */
        @Override
        public synchronized void close() {
            closed = true;
            if (timeoutTask != null) timeoutTask.cancel(false);
        }
    }

    /** JDBC 网络超时可能不被驱动支持；语句超时和总预算检查仍然生效。 */
    private static final class NetworkTimeoutBudget implements AutoCloseable {
        private final Connection connection;
        private int originalTimeout;
        private int currentTimeout;
        private boolean supported;
        private boolean changed;

        /**
         * 构造网络超时预算，供数据库连接池使用。
         *
         * @param connection 当前操作使用的连接
         * @throws SQLException 建立连接、配置超时或执行查询失败
         */
        private NetworkTimeoutBudget(Connection connection) throws SQLException {
            this.connection = connection;
            checkQueryBudget();
            if (RequestDeadlineContext.capture() != null) {
                try {
                    originalTimeout = connection.getNetworkTimeout();
                    currentTimeout = originalTimeout;
                    supported = true;
                } catch (SQLFeatureNotSupportedException ignored) {
                    // 可选 JDBC 能力，不能因此破坏已有数据库接入。
                }
            }
        }

        /**
         * 按剩余等待时间设置本次查询超时。
         *
         * @throws SQLException 建立连接、配置超时或执行查询失败
         */
        private void applyRemaining() throws SQLException {
            int remaining = checkQueryBudget();
            if (!supported) return;
            int timeout = originalTimeout > 0 ? Math.min(originalTimeout, remaining) : remaining;
            if (timeout == currentTimeout) return;
            try {
                connection.setNetworkTimeout(Runnable::run, timeout);
                currentTimeout = timeout;
                changed = true;
            } catch (SQLFeatureNotSupportedException ignored) {
                supported = false;
            }
        }

        /**
         * 结束数据库连接池的使用，释放本次调用占用的资源。
         *
         * @throws SQLException 建立连接、配置超时或执行查询失败
         */
        @Override
        public void close() throws SQLException {
            if (changed && !connection.isClosed()) connection.setNetworkTimeout(Runnable::run, originalTimeout);
        }
    }

    /**
     * 判断是否为只读查询SQL。
     *
     * @param sql 待执行或检查的SQL语句
     * @return 是否为只读查询SQL
     */
    static boolean isReadOnlySelectSql(String sql) {
        return SqlQuerySupport.isReadOnlySelect(sql);
    }

    /**
     * 为目标数据库选择连接验证语句。调用入口见 {@code buildPool}。
     *
     * @param sql 待执行或检查的SQL语句
     * @return 校验SQL
     * @throws IllegalArgumentException 校验 SQL 只允许单条只读 SELECT 查询，请检查配置
     */
    static String validationSql(String sql) {
        if (!isReadOnlySelectSql(sql)) {
            throw new IllegalArgumentException("校验 SQL 只允许单条只读 SELECT 查询，请检查配置");
        }
        return SqlQuerySupport.executableSql(sql).trim();
    }

    /**
     * 建立指定数据源的连接池。供 {@code initializePool} 使用。
     *
     * @param datasource 数据库连接与查询配置
     * @return 数据库连接池句柄
     * @throws Exception 建立连接、配置超时或执行查询失败
     */
    private DbPoolHolder buildPool(RuleDbDatasource datasource) throws Exception {
        String jdbcUrl = resolveJdbcUrl(datasource);
        Session sshSession = null;
        if (isSshTunnel(datasource)) {
            validateSshTunnel(datasource);
            sshSession = openSshSession(datasource);
            int localPort = sshSession.setPortForwardingL(0, datasource.getHost(), defaultPort(datasource));
            jdbcUrl = buildTunnelJdbcUrl(datasource, localPort);
        }
        HikariConfig config = new HikariConfig();
        config.setPoolName("rule-db-" + nullToDefault(datasource.getDatasourceCode(), "draft") + "-" + nullToDefault(datasource.getId(), "0"));
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(datasource.getUsername());
        config.setPassword(datasource.getPassword());
        if (hasText(datasource.getDriverClassName())) {
            config.setDriverClassName(datasource.getDriverClassName());
        }
        config.setMaximumPoolSize(defaultInt(datasource.getMaxPoolSize(), 5));
        config.setMinimumIdle(datasource.getMinIdle() == null ? 1 : Math.max(0, datasource.getMinIdle()));
        config.setConnectionTimeout(defaultInt(datasource.getConnectionTimeoutMs(), 3000));
        config.setIdleTimeout(defaultInt(datasource.getIdleTimeoutMs(), 600000));
        if (hasText(datasource.getValidationQuery())) {
            config.setConnectionTestQuery(validationSql(datasource.getValidationQuery()));
        }
        try {
            return new DbPoolHolder(new HikariDataSource(config), sshSession);
        } catch (RuntimeException e) {
            closeSessionQuietly(sshSession);
            throw e;
        }
    }

    /**
     * 在给定的连接地址和驱动配置之间选择实际JDBC地址。供 {@code buildPool} 使用。
     *
     * @param datasource 数据库连接与查询配置
     * @return JDBC地址
     * @throws IllegalArgumentException JDBC URL不能为空
     */
    private String resolveJdbcUrl(RuleDbDatasource datasource) {
        if (hasText(datasource.getJdbcUrl())) {
            return datasource.getJdbcUrl().trim();
        }
        String jdbcUrl = buildJdbcUrl(datasource, datasource.getHost(), defaultPort(datasource));
        if (!hasText(jdbcUrl)) {
            throw new IllegalArgumentException("JDBC URL不能为空");
        }
        return jdbcUrl;
    }

    /**
     * 按数据库驱动和主机参数构造JDBC连接地址。调用入口见 {@code resolveJdbcUrl}。
     *
     * @param datasource 数据库连接与查询配置
     * @param host 主机
     * @param port 端口
     * @return JDBC地址，无可用值时返回 null
     */
    static String buildJdbcUrl(RuleDbDatasource datasource, String host, int port) {
        if (datasource == null || !hasText(host)) {
            return null;
        }
        String dbType = trimToDefault(datasource.getDbType(), "MYSQL").toUpperCase();
        String databaseName = trimToNull(datasource.getDatabaseName());
        String params = trimToNull(datasource.getJdbcParams());
        if ("MYSQL".equals(dbType)) {
            if (!hasText(databaseName)) return null;
            return appendQuestionParams("jdbc:mysql://" + host + ":" + port + "/" + databaseName, params);
        }
        if ("POSTGRESQL".equals(dbType)) {
            if (!hasText(databaseName)) return null;
            return appendQuestionParams("jdbc:postgresql://" + host + ":" + port + "/" + databaseName, params);
        }
        if ("ORACLE".equals(dbType)) {
            if (!hasText(databaseName)) return null;
            String url = "jdbc:oracle:thin:@//" + host + ":" + port + "/" + databaseName;
            return appendQuestionParams(url, params);
        }
        if ("SQLSERVER".equals(dbType)) {
            StringBuilder sb = new StringBuilder("jdbc:sqlserver://").append(host).append(":").append(port);
            if (hasText(databaseName)) {
                sb.append(";databaseName=").append(databaseName);
            }
            if (hasText(params)) {
                String normalized = params.startsWith(";") ? params.substring(1) : params;
                if (normalized.startsWith("?")) {
                    normalized = normalized.substring(1);
                }
                sb.append(";").append(normalized);
            }
            return sb.toString();
        }
        return null;
    }

    /**
     * 按数据库驱动和主机参数构造JDBC连接地址。调用入口见 {@code resolveJdbcUrl}。
     *
     * @param datasource 数据库连接与查询配置
     * @return JDBC地址
     */
    static String buildJdbcUrl(RuleDbDatasource datasource) {
        return datasource == null ? null : buildJdbcUrl(datasource, datasource.getHost(), defaultPort(datasource));
    }

    /**
     * 将JDBC连接地址指向本地隧道端口。调用入口见 {@code buildPool}。
     *
     * @param datasource 数据库连接与查询配置
     * @param localPort 本地端口
     * @return 经过隧道访问数据库的JDBC地址
     */
    static String buildTunnelJdbcUrl(RuleDbDatasource datasource, int localPort) {
        String generated = buildJdbcUrl(datasource, "127.0.0.1", localPort);
        if (hasText(generated)) {
            return generated;
        }
        String rewritten = rewriteJdbcHostPort(datasource.getJdbcUrl(), datasource.getDbType(), "127.0.0.1", localPort);
        if (hasText(rewritten)) {
            return rewritten;
        }
        throw new IllegalArgumentException("SSH隧道模式下需填写数据库主机、端口和库名，或使用可解析的MySQL/PostgreSQL/SQLServer JDBC URL");
    }

    /**
     * 保留数据库路径和连接参数，仅替换目标主机和端口。调用入口见 {@code buildTunnelJdbcUrl}。
     *
     * @param jdbcUrl JDBC地址
     * @param dbType 数据库类型
     * @param host 主机
     * @param port 端口
     * @return 替换目标地址后的JDBC连接串
     */
    static String rewriteJdbcHostPort(String jdbcUrl, String dbType, String host, int port) {
        if (!hasText(jdbcUrl)) {
            return null;
        }
        String type = trimToDefault(dbType, "").toUpperCase();
        if ("MYSQL".equals(type) || "POSTGRESQL".equals(type)) {
            Pattern pattern = Pattern.compile("^(jdbc:(?:mysql|postgresql)://)(\\[[^]]+]|[^:/?]+)(?::\\d+)?(.*)$", Pattern.CASE_INSENSITIVE);
            Matcher matcher = pattern.matcher(jdbcUrl);
            return matcher.matches() ? matcher.group(1) + host + ":" + port + matcher.group(3) : null;
        }
        if ("SQLSERVER".equals(type)) {
            Pattern pattern = Pattern.compile("^(jdbc:sqlserver://)(\\[[^]]+]|[^:;]+)(?::\\d+)?(.*)$", Pattern.CASE_INSENSITIVE);
            Matcher matcher = pattern.matcher(jdbcUrl);
            return matcher.matches() ? matcher.group(1) + host + ":" + port + matcher.group(3) : null;
        }
        return null;
    }

    /**
     * 建立数据库访问所需的SSH会话。供 {@code buildPool} 使用。
     *
     * @param datasource 数据库连接与查询配置
     * @return 会话
     * @throws Exception 建立连接、配置超时或执行查询失败
     */
    private Session openSshSession(RuleDbDatasource datasource) throws Exception {
        JSch jsch = new JSch();
        if (hasText(datasource.getSshPrivateKey())) {
            byte[] privateKey = datasource.getSshPrivateKey().getBytes(StandardCharsets.UTF_8);
            byte[] passphrase = hasText(datasource.getSshPassphrase())
                    ? datasource.getSshPassphrase().getBytes(StandardCharsets.UTF_8)
                    : null;
            jsch.addIdentity("rule-db-" + nullToDefault(datasource.getDatasourceCode(), "draft"), privateKey, null, passphrase);
        }
        Session session = jsch.getSession(datasource.getSshUsername(), datasource.getSshHost(), datasource.getSshPort() == null ? 22 : datasource.getSshPort());
        if (hasText(datasource.getSshPassword())) {
            session.setPassword(datasource.getSshPassword());
        }
        Properties config = new Properties();
        config.put("StrictHostKeyChecking", "no");
        session.setConfig(config);
        session.connect(defaultInt(datasource.getSshTimeoutMs(), 10000));
        return session;
    }

    /**
     * 检查开启SSH隧道所需的参数。供 {@code buildPool} 使用。
     *
     * @param datasource 数据库连接与查询配置
     */
    private void validateSshTunnel(RuleDbDatasource datasource) {
        if (!hasText(datasource.getHost())) {
            throw new IllegalArgumentException("SSH隧道模式下数据库主机不能为空");
        }
        if (!hasText(datasource.getSshHost())) {
            throw new IllegalArgumentException("SSH隧道模式下SSH主机不能为空");
        }
        if (!hasText(datasource.getSshUsername())) {
            throw new IllegalArgumentException("SSH隧道模式下SSH用户名不能为空");
        }
        if (!hasText(datasource.getSshPassword()) && !hasText(datasource.getSshPrivateKey())) {
            throw new IllegalArgumentException("SSH隧道模式下SSH密码或私钥不能为空");
        }
    }

    /**
     * 判断该连接是否需要经过SSH转发。
     *
     * @param datasource 数据库连接与查询配置
     * @return 该连接是否需要经过SSH转发
     */
    private boolean isSshTunnel(RuleDbDatasource datasource) {
        return datasource != null && "SSH_TUNNEL".equalsIgnoreCase(trimToDefault(datasource.getConnectionMode(), "DIRECT"));
    }

    /**
     * 读取整型配置，未提供时沿用默认值。供 {@code buildPool} 使用。
     *
     * @param value 待处理的数值
     * @param defaultValue 未指定时采用的默认值
     * @return 整型配置
     */
    private int defaultInt(Integer value, int defaultValue) {
        return value == null || value <= 0 ? defaultValue : value;
    }

    /**
     * 按数据库类型选择默认端口。调用入口见 {@code buildPool}。
     *
     * @param datasource 数据库连接与查询配置
     * @return 默认端口
     */
    static int defaultPort(RuleDbDatasource datasource) {
        if (datasource != null && datasource.getPort() != null && datasource.getPort() > 0) {
            return datasource.getPort();
        }
        String dbType = datasource == null ? "MYSQL" : trimToDefault(datasource.getDbType(), "MYSQL").toUpperCase();
        if ("POSTGRESQL".equals(dbType)) return 5432;
        if ("ORACLE".equals(dbType)) return 1521;
        if ("SQLSERVER".equals(dbType)) return 1433;
        return 3306;
    }

    /**
     * 向连接地址追加查询参数。供 {@code buildJdbcUrl} 使用。
     *
     * @param url 地址
     * @param params 待处理的业务参数
     * @return 附带查询参数的连接地址
     */
    private static String appendQuestionParams(String url, String params) {
        if (!hasText(params)) {
            return url;
        }
        String normalized = params.trim();
        if (normalized.startsWith("?") || normalized.startsWith("&")) {
            normalized = normalized.substring(1);
        }
        return url + (url.contains("?") ? "&" : "?") + normalized;
    }

    /**
     * 整理文本配置，空白时使用备用值。供 {@code defaultPort} 使用。
     *
     * @param value 待处理的原值
     * @param defaultValue 未指定时采用的默认值
     * @return 有效的配置文本或缺省值
     */
    private static String trimToDefault(String value, String defaultValue) {
        String trimmed = trimToNull(value);
        return trimmed == null ? defaultValue : trimmed;
    }

    /**
     * 去掉首尾空白，空字符串按缺失值处理。
     *
     * @param value 待检查的文本，可为 null
     * @return 去除首尾空白的文本，空白值返回null
     */
    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 在配置值为空时取默认值。供 {@code buildPool} 使用。
     *
     * @param value 待处理的原值
     * @param defaultValue 未指定时采用的默认值
     * @return 有效的配置文本或缺省值
     */
    private static String nullToDefault(Object value, String defaultValue) {
        return value == null ? defaultValue : String.valueOf(value);
    }

    /**
     * 判断文本是否包含非空白字符。
     *
     * @param value 待检查的文本，可为 null
     * @return 文本非空且含有非空白字符时返回true
     */
    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /**
     * 在清理流程中尝试关闭连接资源。供 {@code destroy} 使用。
     *
     * @param holder 保存当前状态的对象
     */
    private void closeQuietly(DbPoolHolder holder) {
        if (holder == null) {
            return;
        }
        if (holder.dataSource != null && !holder.dataSource.isClosed()) {
            holder.dataSource.close();
        }
        closeSessionQuietly(holder.sshSession);
    }

    /**
     * 尝试关闭隧道会话，避免清理异常覆盖原始失败。供 {@code buildPool} 使用。
     *
     * @param session 本次操作使用的会话
     */
    private void closeSessionQuietly(Session session) {
        if (session != null && session.isConnected()) {
            session.disconnect();
        }
    }

    /** 销毁外部数据库的连接池和隧道。 */
    @Override
    public void destroy() {
        List<PoolSlot> retired;
        synchronized (poolLifecycle) {
            if (closed) return;
            closed = true;
            retired = new ArrayList<>(pools.values());
            pools.clear();
        }
        deadlineExecutor.shutdownNow();
        List<DbPoolHolder> holders = new ArrayList<>();
        for (PoolSlot slot : retired) {
            holders.add(slot.retire(new IllegalStateException("数据库连接池已关闭")));
        }
        for (DbPoolHolder holder : holders) closeQuietly(holder);
    }

    /** 记录目标数据源的池实例与初始化进度，供并发借用方等待。 */
    private final class PoolSlot {
        private final Long datasourceId;
        private final CompletableFuture<DbPoolHolder> ready = new CompletableFuture<>();
        private DbPoolHolder holder;
        private boolean retired;

        /**
         * 构造连接池占位记录，供数据库连接池使用。
         *
         * @param datasourceId 数据源主键
         */
        private PoolSlot(Long datasourceId) {
            this.datasourceId = datasourceId;
        }

        /**
         * 发布数据库连接池。
         *
         * @param created 新建的记录
         * @return 本次操作是否成功
         */
        private synchronized boolean publish(DbPoolHolder created) {
            if (retired || closed || pools.get(datasourceId) != this) return false;
            holder = created;
            ready.complete(created);
            return true;
        }

        /**
         * 等待新连接池完成初始化。
         *
         * @return 数据库连接池句柄
         */
        private DbPoolHolder awaitActive() {
            try {
                ready.get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("等待数据库连接池初始化时被中断", interrupted);
            } catch (ExecutionException failed) {
                Throwable cause = failed.getCause();
                if (cause instanceof RuntimeException runtime) throw runtime;
                if (cause instanceof Error error) throw error;
                throw new IllegalStateException("创建数据库连接池失败", cause);
            }
            synchronized (this) {
                ensureActive();
                return holder;
            }
        }

        /**
         * 确认当前连接池可继续借用。
         *
         * @throws IllegalStateException 数据库连接池已刷新或关闭，请重试
         */
        private synchronized void ensureActive() {
            if (retired || closed || pools.get(datasourceId) != this) {
                throw new IllegalStateException("数据库连接池已刷新或关闭，请重试");
            }
        }

        /**
         * 取得当前仍可分配连接的池实例。
         *
         * @return 数据库连接池句柄
         */
        private synchronized DbPoolHolder currentHolder() {
            return retired ? null : holder;
        }

        /**
         * 停止分配旧连接并安排回收。
         *
         * @param reason 本次处理的原因
         * @return 数据库连接池句柄
         */
        private synchronized DbPoolHolder retire(Throwable reason) {
            retired = true;
            ready.completeExceptionally(reason);
            DbPoolHolder previous = holder;
            holder = null;
            return previous;
        }
    }

    /** 数据库连接池使用的数据库连接池句柄。 */
    private static class DbPoolHolder {
        private final HikariDataSource dataSource;
        private final Session sshSession;

        /**
         * 构造数据库连接池句柄，供数据库连接池使用。
         *
         * @param dataSource 数据源
         * @param sshSession SSH会话
         */
        private DbPoolHolder(HikariDataSource dataSource, Session sshSession) {
            this.dataSource = dataSource;
            this.sshSession = sshSession;
        }

        /**
         * 判断连接池是否已经关闭。
         *
         * @return 连接池是否已经关闭
         */
        private boolean isClosed() {
            return dataSource == null || dataSource.isClosed() || (sshSession != null && !sshSession.isConnected());
        }
    }
}
