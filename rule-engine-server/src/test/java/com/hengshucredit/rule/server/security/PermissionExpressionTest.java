package com.hengshucredit.rule.server.security;

import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Table;
import org.junit.Test;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** 批量迁移时反复读取治理行，不能复用其他账户、别名、读写动作或已发布依赖的权限。 */
public class PermissionExpressionTest {
    @Test public void repeatedGovernanceReadsKeepIndependentTreesAndUseCurrentPermissions() throws Exception {
        var scope = new AtomicReference<>(new ConsoleProjectAccess.Scope(7L, Set.of(11L),
                Set.of("variable:view", "variable:create", "rule:view", "billing:view")));
        var handler = new ConsoleDataPermissionHandler(new ConsoleProjectAccess() {
            @Override public Scope current() { return scope.get(); }
        });
        String mapper = "com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper.selectById";
        var table = new Table("governed_resource_version");
        var first = handler.getSqlSegment(table, null, mapper);
        var second = handler.getSqlSegment(table, null, mapper);
        assertNotSame(first, second);
        assertEquals(first.toString(), second.toString());
        assertTrue(first.toString().contains("actor_user_id = 7"));
        var published = PublishedDependencyRead.readPublished(() -> handler.getSqlSegment(table, null, mapper));
        assertFalse(published.toString().contains("actor_user_id = 7"));
        assertEquals(first.toString(), handler.getSqlSegment(table, null, mapper).toString());

        scope.set(new ConsoleProjectAccess.Scope(19L, Set.of(45L), Set.of("variable:view")));
        var changed = handler.getSqlSegment(table, null, mapper);
        assertTrue(changed.toString().contains("actor_user_id = 19"));
        assertFalse(changed.toString().contains("actor_user_id = 7"));
        var write = handler.forMutation(() -> handler.getSqlSegment(table, null, mapper));
        assertNotEquals(changed.toString(), write.toString());
        table.setAlias(new net.sf.jsqlparser.expression.Alias("check_version"));
        var aliased = handler.getSqlSegment(table, null, mapper);
        assertTrue(aliased.toString().contains("check_version.actor_user_id = 19"));
        assertEquals(CCJSqlParserUtil.parseCondExpression("(" + handler.predicate("governed_resource_version",
                "check_version") + ")").toString(), aliased.toString());
        scope.set(new ConsoleProjectAccess.Scope(19L, Set.of(), Set.of("variable:view"), true, true, Map.of()));
        assertNotEquals(aliased.toString(), handler.getSqlSegment(table, null, mapper).toString());
    }
}
