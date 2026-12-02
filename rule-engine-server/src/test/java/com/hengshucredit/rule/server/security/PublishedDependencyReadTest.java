package com.hengshucredit.rule.server.security;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.sf.jsqlparser.schema.Table;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.Assert.*;

public class PublishedDependencyReadTest {
    @Test public void resolvedDependencyUsesItsProjectWhileHistoryKeepsItsAuthor() {
        var db = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1","sa",""));
        db.execute("CREATE TABLE rule_model(id BIGINT, project_id BIGINT, scope VARCHAR(16))");
        db.execute("CREATE TABLE rule_model_version(id BIGINT,model_id BIGINT,actor_user_id BIGINT)");
        db.update("INSERT INTO rule_model VALUES (8,9,'PROJECT'),(12,10,'PROJECT')");
        db.update("INSERT INTO rule_model_version VALUES (535,8,41),(536,12,41)");
        assertEquals(List.of(535L),versions(db,41,Set.of("model:view"),false));
        assertTrue(versions(db,42,Set.of("model:view"),false).isEmpty());
        assertEquals(List.of(535L),versions(db,42,Set.of("model:view"),true));
        assertTrue(versions(db,42,Set.of("rule:edit"),true).isEmpty());
        assertTrue(versions(db,42,Set.of("model:view"),false).isEmpty());
    }

    private List<Long> versions(JdbcTemplate db, long actor, Set<String> grants, boolean dependency) {
        var handler = new ConsoleDataPermissionHandler(new ConsoleProjectAccess() {
            @Override public Scope current() { return new Scope(actor,Set.of(9L),grants); }
        });
        java.util.function.Supplier<String> sql = () -> handler.getSqlSegment(new Table("rule_model_version"),null,
                "com.hengshucredit.rule.server.mapper.RuleModelVersionMapper.selectById").toString();
        String predicate = dependency ? PublishedDependencyRead.readPublished(sql) : sql.get();
        return db.queryForList("SELECT id FROM rule_model_version WHERE " + predicate + " ORDER BY id",Long.class);
    }
}
