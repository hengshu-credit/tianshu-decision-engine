package com.hengshucredit.rule.server.billing;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.SQLException;

/** 拒绝时主事务仍持有连接。单行审计使用独立的限量连接，避免并发拒绝耗尽业务连接池。 */
@Service
public class BillingRejections implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(BillingRejections.class);
    private final HikariDataSource pool;
    private final Counter failures;

    /**
     * 初始化计费拒绝记录所需的协作组件。
     *
     * @param primary 优先采用的值
     * @param meters 指标注册表
     * @throws SQLException 建立拒绝事件的专用连接失败
     */
    public BillingRejections(DataSource primary, MeterRegistry meters) throws SQLException {
        var config = new HikariConfig();
        primary.unwrap(HikariDataSource.class).copyStateTo(config);
        config.setPoolName("billing-rejections");
        config.setMaximumPoolSize(2);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(1000);
        config.setValidationTimeout(500);
        config.setInitializationFailTimeout(-1);
        config.setRegisterMbeans(false);
        config.setAutoCommit(true);
        if (config.getConnectionInitSql() == null)
            config.setConnectionInitSql("SET SESSION innodb_lock_wait_timeout=2, SESSION lock_wait_timeout=2");
        failures = meters.counter("rule.engine.billing.rejection.failures");
        pool = new HikariDataSource(config);
    }

    /**
     * 在独立的受限连接上记录订单被拒绝的原因。调用入口见 {@code BillingEngine.accept}。
     *
     * @param trace 当前追踪信息
     * @param authId 鉴权账户主键
     * @param projectId 业务所属项目的主键
     * @param productType 产品类型
     * @param productId 计费产品主键
     * @param requestNo 请求流水号
     * @param reason 本次处理的原因
     */
    public void record(String trace, Long authId, long projectId, String productType, long productId,
                       String requestNo, String reason) {
        // 直接使用独立连接并立即归还，不注册到外层事务同步器。
        try (var connection = pool.getConnection();
             var statement = connection.prepareStatement("""
                     INSERT INTO rule_billing_rejection(trace_id,auth_id,project_id,product_type,product_id,
                                                        request_no,reason,occur_time)
                     VALUES (?,?,?,?,?,?,?,DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 8 HOUR))
                     """)) {
            statement.setQueryTimeout(2);
            statement.setString(1, trace);
            statement.setObject(2, authId);
            statement.setLong(3, projectId);
            statement.setString(4, productType);
            statement.setLong(5, productId);
            statement.setString(6, requestNo);
            statement.setString(7, reason);
            statement.executeUpdate();
        } catch (SQLException | RuntimeException failure) {
            failures.increment();
            LOG.error("客户请求拦截记录写入失败，追踪号 {}，错误类型 {}", trace, failure.getClass().getSimpleName());
        }
    }

    /** 关闭拒绝审计使用的专用连接资源。 */
    @PreDestroy
    @Override public void close() { pool.close(); }
}
