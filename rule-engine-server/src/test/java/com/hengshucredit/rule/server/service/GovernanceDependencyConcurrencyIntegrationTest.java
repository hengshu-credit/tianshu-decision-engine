package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;
import com.hengshucredit.rule.server.governance.GovernanceDependencyService;
import com.hengshucredit.rule.server.governance.GovernancePreflightReport;
import com.hengshucredit.rule.server.mapper.GovernanceDependencySnapshotMapper;
import org.junit.Assume;
import org.junit.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class GovernanceDependencyConcurrencyIntegrationTest {
    @Test(timeout = 60000)
    public void unrelatedRequestsReplaceDependenciesAndRollbackDraftTogether() throws Exception {
        Assume.assumeTrue(Boolean.getBoolean("governanceDependency.integration"));
        var admin = (DriverManagerDataSource) BillingSummaryCurrencyIntegrationTest.localDataSource();
        var control = new JdbcTemplate(admin);
        String database = "qa_governance_" + UUID.randomUUID().toString().replace("-", "");
        control.execute("CREATE DATABASE " + database);
        try {
            String url = admin.getUrl();
            int query = url.indexOf('?');
            var source = new DriverManagerDataSource(url.substring(0, url.lastIndexOf('/', query) + 1)
                    + database + url.substring(query), admin.getUsername(), admin.getPassword());
            var db = new JdbcTemplate(source);
            db.execute("CREATE TABLE governance_approval_request(id BIGINT PRIMARY KEY, draft INT NOT NULL)");
            db.execute("CREATE TABLE governed_resource_version(id BIGINT PRIMARY KEY)");
            String schema = new ClassPathResource("sql/schema.sql").getContentAsString(StandardCharsets.UTF_8);
            int start = schema.indexOf("CREATE TABLE IF NOT EXISTS `governance_dependency_snapshot`");
            db.execute(schema.substring(start, schema.indexOf(';', start) + 1));
            db.update("INSERT INTO governance_approval_request VALUES(101,0),(102,0)");
            var configuration = new MybatisConfiguration();
            configuration.setMapUnderscoreToCamelCase(true);
            var plugins = new com.hengshucredit.rule.server.config.MybatisPlusConfig();
            ReflectionTestUtils.setField(plugins, "consoleDataPermissionHandler",
                    new com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler(
                            new com.hengshucredit.rule.server.security.ConsoleProjectAccess()));
            configuration.addInterceptor(plugins.mybatisPlusInterceptor());
            var factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(source);
            factory.setConfiguration(configuration);
            factory.setGlobalConfig(new com.baomidou.mybatisplus.core.config.GlobalConfig().setMetaObjectHandler(plugins.metaObjectHandler()));
            factory.setTransactionFactory(new SpringManagedTransactionFactory());
            var sessions = factory.getObject();
            sessions.getConfiguration().addMapper(GovernanceDependencySnapshotMapper.class);
            var mapper = new SqlSessionTemplate(sessions).getMapper(GovernanceDependencySnapshotMapper.class);
            var barrier = new CyclicBarrier(2);
            ThreadLocal<Boolean> firstWrite = new ThreadLocal<>();
            var synchronizedMapper = Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{GovernanceDependencySnapshotMapper.class}, (proxy, method, args) -> {
                try {
                    Object result = method.invoke(mapper, args);
                    if (Boolean.TRUE.equals(firstWrite.get())) {
                        firstWrite.remove();
                        barrier.await(5, TimeUnit.SECONDS);
                    }
                    return result;
                } catch (InvocationTargetException error) { throw error.getCause(); }
            });
            var service = new GovernanceDependencyService();
            ReflectionTestUtils.setField(service, "dependencySnapshotMapper", synchronizedMapper);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
            tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            var workers = Executors.newFixedThreadPool(2);
            try {
                for (int value : List.of(1, 2)) {
                    var futures = List.of(101L, 102L).stream().map(id -> workers.submit(() ->
                            tx.executeWithoutResult(status -> {
                                firstWrite.set(true);
                                save(db, service, id, value);
                            }))).toList();
                    for (var saved : futures) saved.get(10, TimeUnit.SECONDS);
                    assertEquals(List.of((long) value, (long) value), db.queryForList(
                            "SELECT target_resource_id FROM governance_dependency_snapshot ORDER BY request_id", Long.class));
                }
                assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
                    save(db, service, 101L, 3);
                    throw new IllegalStateException("保存失败");
                }));
                assertEquals(2, db.queryForObject("SELECT draft FROM governance_approval_request WHERE id=101", Integer.class).intValue());
                assertEquals(2L, db.queryForObject("SELECT target_resource_id FROM governance_dependency_snapshot WHERE request_id=101", Long.class).longValue());
                tx.executeWithoutResult(status -> save(db, service, 101L, 3));
                tx.executeWithoutResult(status -> save(db, service, 101L, 3));
                assertEquals(List.of(3L, 2L), db.queryForList("SELECT target_resource_id FROM governance_dependency_snapshot ORDER BY request_id", Long.class));
                tx.executeWithoutResult(status -> save(db, service, 101L, 0));
                assertEquals(List.of(102L), db.queryForList("SELECT request_id FROM governance_dependency_snapshot", Long.class));
            } finally { workers.shutdownNow(); }
        } finally { control.execute("DROP DATABASE " + database); }
    }

    private void save(JdbcTemplate db, GovernanceDependencyService service, long id, int value) {
        db.update("UPDATE governance_approval_request SET draft=? WHERE id=?", value, id);
        var request = new GovernanceApprovalRequest();
        request.setId(id);
        request.setResourceType(id == 101 ? "RULE" : "MODEL");
        request.setResourceId(id);
        var dep = new GovernancePreflightReport.ResolvedDependency("VARIABLE", (long) value, null, null,
                "$.input", "REFERENCES", true, "RESOLVED", null, null, null);
        service.persist(request, new GovernancePreflightReport(true, List.of(), List.of(),
                value == 0 ? List.of() : List.of(dep), null), null);
    }
}
